package io.floci.aws.services.transfer;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.transfer.model.PosixProfile;
import io.floci.aws.services.transfer.model.User;
import io.floci.aws.testing.InMemoryStorageFactory;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The session policy and POSIX profile of a Transfer user: stored with it, returned, replaced, refused when invalid. */
class TransferUserSettingsTest {

    private static final String POLICY = "{\"Version\":\"2012-10-17\"}";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private TransferService service;
    private TransferHandler handler;
    private String serverId;

    @BeforeEach
    void setUp() {
        service = new TransferService(new InMemoryStorageFactory("000000000000"), null,
                new RegionResolver("us-east-1", "000000000000"), null);
        handler = new TransferHandler(service, mapper);
        JsonNode created = (JsonNode) handler.handle("CreateServer", mapper.createObjectNode(), "us-east-1")
                .getEntity();
        serverId = created.path("ServerId").asString("");
    }

    @Test
    void createStoresThePolicyAndPosixProfileAndDescribeReturnsThem() {
        ObjectNode request = userRequest("alice");
        request.put("Policy", POLICY);
        ObjectNode posix = request.putObject("PosixProfile");
        posix.put("Uid", 1000);
        posix.put("Gid", 4294967295L);
        posix.putArray("SecondaryGids").add(2000).add(2001);

        assertEquals(200, handler.handle("CreateUser", request, "us-east-1").getStatus());

        JsonNode user = describe("alice");
        assertEquals(POLICY, user.path("Policy").asString(""));
        assertEquals(1000L, user.path("PosixProfile").path("Uid").longValue());
        assertEquals(4294967295L, user.path("PosixProfile").path("Gid").longValue());
        assertEquals(2, user.path("PosixProfile").path("SecondaryGids").size());
        assertEquals(2001L, user.path("PosixProfile").path("SecondaryGids").get(1).longValue());
    }

    @Test
    void settingsThatAreNotGivenAreNotReturned() {
        handler.handle("CreateUser", userRequest("alice"), "us-east-1");

        JsonNode user = describe("alice");
        assertFalse(user.has("Policy"));
        assertFalse(user.has("PosixProfile"));
    }

    @Test
    void updateReplacesTheGivenSettingsAndKeepsTheOnesNotGiven() {
        ObjectNode request = userRequest("alice");
        request.put("Policy", POLICY);
        request.putObject("PosixProfile").put("Uid", 1).put("Gid", 2);
        handler.handle("CreateUser", request, "us-east-1");

        ObjectNode update = userRequest("alice");
        update.putObject("PosixProfile").put("Uid", 7).put("Gid", 8);
        assertEquals(200, handler.handle("UpdateUser", update, "us-east-1").getStatus());

        JsonNode user = describe("alice");
        assertEquals(POLICY, user.path("Policy").asString(""));
        assertEquals(7L, user.path("PosixProfile").path("Uid").longValue());
        assertFalse(user.path("PosixProfile").has("SecondaryGids"));
    }

    @Test
    void anEmptyPolicyOnUpdateClearsIt() {
        ObjectNode request = userRequest("alice");
        request.put("Policy", POLICY);
        handler.handle("CreateUser", request, "us-east-1");

        ObjectNode update = userRequest("alice");
        update.put("Policy", "");
        handler.handle("UpdateUser", update, "us-east-1");

        assertFalse(describe("alice").has("Policy"));
    }

    @Test
    void restoreUserSettingsPutsBackExactlyWhatWasThereIncludingNone() {
        service.createUser(serverId, "us-east-1", "alice", "role", null, null, null, null, null, null);
        service.updateUser(serverId, "alice", null, null, null, null, POLICY, new PosixProfile(1L, 2L, List.of(3L)));

        service.restoreUserSettings(serverId, "alice", null, null);

        User user = service.getUser(serverId, "alice");
        assertNull(user.getPolicy());
        assertNull(user.getPosixProfile());
    }

    @Test
    void anInvalidSettingOverTheApiIsRefusedAndNothingIsStored() {
        ObjectNode request = userRequest("alice");
        request.putObject("PosixProfile").put("Uid", 1);

        Response response = handler.handle("CreateUser", request, "us-east-1");

        assertEquals(400, response.getStatus());
        assertTrue(response.getEntity().toString().contains("PosixProfile.Gid is required"),
                response.getEntity().toString());
        assertEquals(404, handler.handle("DescribeUser", userRequest("alice"), "us-east-1").getStatus());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidSettings")
    void invalidSettingsAreRefusedOnCreateAndUpdateAndTheStoredOnesStay(String name, String policy,
                                                                        PosixProfile posixProfile, String message) {
        AwsException onCreate = assertThrows(AwsException.class, () -> service.createUser(serverId, "us-east-1",
                "bob", "role", null, null, null, null, policy, posixProfile));
        assertEquals("InvalidRequestException", onCreate.getErrorCode());
        assertTrue(onCreate.getMessage().contains(message), onCreate.getMessage());
        assertThrows(AwsException.class, () -> service.getUser(serverId, "bob"));

        PosixProfile stored = new PosixProfile(1L, 2L, List.of(3L));
        service.createUser(serverId, "us-east-1", "alice", "role", null, null, null, null, POLICY, stored);
        AwsException onUpdate = assertThrows(AwsException.class, () -> service.updateUser(serverId, "alice",
                "other-role", null, null, null, policy, posixProfile));
        assertTrue(onUpdate.getMessage().contains(message), onUpdate.getMessage());
        User user = service.getUser(serverId, "alice");
        assertEquals("role", user.getRole());
        assertEquals(POLICY, user.getPolicy());
        assertEquals(stored, user.getPosixProfile());
    }

    static Stream<Arguments> invalidSettings() {
        List<Long> seventeen = new ArrayList<>();
        for (long gid = 0; gid < 17; gid++) {
            seventeen.add(gid);
        }
        List<Long> withNumberMissing = new ArrayList<>();
        withNumberMissing.add(null);
        return Stream.of(
                Arguments.of("policyTooLong", "x".repeat(2049), null, "Policy must be at most 2048"),
                Arguments.of("policyWithAWideCharacter", "p\u0100", null, "Policy contains a character"),
                Arguments.of("uidMissing", null, new PosixProfile(null, 1L, null), "PosixProfile.Uid is required"),
                Arguments.of("gidNegative", null, new PosixProfile(1L, -1L, null), "PosixProfile.Gid must be between"),
                Arguments.of("uidTooLarge", null, new PosixProfile(4294967296L, 1L, null),
                        "PosixProfile.Uid must be between"),
                Arguments.of("tooManySecondaryGids", null, new PosixProfile(1L, 1L, seventeen),
                        "SecondaryGids must have at most 16"),
                Arguments.of("secondaryGidNotANumber", null, new PosixProfile(1L, 1L, withNumberMissing),
                        "SecondaryGids must hold numbers"),
                Arguments.of("secondaryGidTooLarge", null, new PosixProfile(1L, 1L, List.of(4294967296L)),
                        "SecondaryGids must be between"));
    }

    private ObjectNode userRequest(String userName) {
        ObjectNode request = mapper.createObjectNode();
        request.put("ServerId", serverId);
        request.put("UserName", userName);
        request.put("Role", "role");
        return request;
    }

    private JsonNode describe(String userName) {
        ObjectNode request = mapper.createObjectNode();
        request.put("ServerId", serverId);
        request.put("UserName", userName);
        JsonNode response = (JsonNode) handler.handle("DescribeUser", request, "us-east-1").getEntity();
        return response.path("User");
    }
}
