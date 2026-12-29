package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ManualClock;
import io.restassured.path.xml.XmlPath;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/** The status filter and the pages of the stack set listings, refused as AWS's public evaluation suite records it. */
class StackSetListingTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String TEMPLATE = "{\"Resources\":{}}";

    private RegionResolver regions;
    private ManualClock clock;
    private StackSetService service;
    private CloudFormationQueryHandler handler;

    @BeforeEach
    void setUp() {
        CloudFormationService stacks = mock(CloudFormationService.class);
        when(stacks.deletedStackRetention()).thenReturn(Duration.ofSeconds(30));
        when(stacks.executeChangeSet(anyString(), anyString(), anyString(), anyString(), anyBoolean()))
                .thenReturn(CompletableFuture.completedFuture(null));
        Stack deployed = new Stack();
        deployed.setStackId("stack-id");
        deployed.setStatus("CREATE_COMPLETE");
        when(stacks.describeStacks(anyString(), anyString(), anyString())).thenReturn(List.of(deployed));
        regions = spy(new RegionResolver(REGION, ACCOUNT));
        clock = new ManualClock(Instant.parse("2031-05-06T07:08:09Z"));
        service = new StackSetService(stacks, new InMemoryStorageFactory(ACCOUNT), null,
                regions, clock);
        handler = new CloudFormationQueryHandler(stacks, service);
    }

    @Test
    void aStackSetIsListedByItsStatusAndStillAfterItsDeletion() {
        String kept = create("kept");
        String first = create("reused");
        service.deleteStackSet("reused");
        String second = create("reused");

        assertNotEquals(first, second);
        assertEquals(sorted(kept, second), ids("ACTIVE"));
        assertEquals(List.of(first), ids("DELETED"));
        assertEquals(sorted(kept, first, second), ids(null));
        XmlPath deleted = list("ListStackSets", "Status", "DELETED");
        assertEquals("DELETED", deleted.getString("**.find { it.name() == 'Status' }"));
        assertEquals("SELF_MANAGED", deleted.getString("**.find { it.name() == 'PermissionModel' }"));
        assertEquals("of reused", deleted.getString("**.find { it.name() == 'Description' }"));

        clock.advance(Duration.ofSeconds(30));
        assertEquals(List.of(), ids("DELETED"));
        assertEquals(sorted(kept, second), ids(null));
    }

    @Test
    void aDeletedStackSetIsListedInItsOwnAccountAndRegion() {
        String id = create("gone");
        service.deleteStackSet("gone");

        assertEquals(List.of(id), ids("DELETED"));
        doReturn("eu-west-1").when(regions).getRegion();
        assertEquals(List.of(), ids("DELETED"));
        doReturn(REGION).when(regions).getRegion();
        doReturn("111111111111").when(regions).getAccountId();
        assertEquals(List.of(), ids("DELETED"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"PAUSED", "active"})
    void anotherStatusIsRefused(String status) {
        assertRefused("ListStackSets", "1 validation error detected: Value '" + status + "' at 'status' failed to "
                + "satisfy constraint: Member must satisfy enum value set: [ACTIVE, DELETED]", "Status", status);
    }

    @ParameterizedTest
    @CsvSource({"0,greater than or equal to 1", "101,less than or equal to 100"})
    void aPageOutsideItsBoundsIsRefused(String size, String bound) {
        create("paged");
        for (String action : List.of("ListStackSets", "ListStackInstances", "ListStackSetOperations")) {
            assertRefused(action, "1 validation error detected: Value '" + size + "' at 'maxResults' failed to "
                    + "satisfy constraint: Member must have value " + bound, "MaxResults", size);
        }
    }

    @Test
    void theTokensOfAListingReachEachOfItsMembersOnce() {
        for (String name : List.of("one", "two", "three")) {
            create(name);
        }
        assertEquals(ids("ACTIVE"), pages("ListStackSets", "StackSetId", "Status", "ACTIVE"));

        create("paged");
        List<String> accounts = List.of("111111111111", "222222222222", "333333333333");
        service.createStackInstances("paged", accounts.reversed(), List.of(REGION));
        assertEquals(accounts, pages("ListStackInstances", "Account"));

        List<String> operations = new ArrayList<>();
        operations.add(service.listStackSetOperations("paged").getFirst().getOperationId());
        for (int i = 0; i < 3; i++) {
            clock.advance(Duration.ofMillis(1));
            operations.addFirst(service.updateStackSet("paged", null, null, null, null, "update " + i)
                    .getOperationId());
        }
        assertEquals(operations, pages("ListStackSetOperations", "OperationId"));
    }

    @Test
    void aTokenOfAnotherListingIsRefused() {
        for (String name : List.of("one", "two", "paged")) {
            create(name);
        }
        String token = list("ListStackSets", "MaxResults", "1").getString("**.find { it.name() == 'NextToken' }");

        assertRefused("ListStackSetOperations", "Invalid NextToken.", "NextToken", token);
        assertRefused("ListStackSets", "Invalid NextToken.", "NextToken", token, "Status", "ACTIVE");
        assertRefused("ListStackSets", "Invalid NextToken.", "NextToken", "none");
    }

    private String create(String name) {
        return service.createStackSet(name, TEMPLATE, null, null, null, "of " + name).getStackSetId();
    }

    private static List<String> sorted(String... ids) {
        return List.of(ids).stream().sorted().toList();
    }

    private List<String> ids(String status) {
        XmlPath listed = status == null ? list("ListStackSets") : list("ListStackSets", "Status", status);
        return listed.getList("**.findAll { it.name() == 'StackSetId' }", String.class);
    }

    /** What {@code member} is in each page of one, the last of which has no token. */
    private List<String> pages(String action, String member, String... params) {
        List<String> members = new ArrayList<>();
        List<String> request = new ArrayList<>(List.of(params));
        request.addAll(List.of("MaxResults", "1"));
        String token;
        do {
            XmlPath page = list(action, request.toArray(String[]::new));
            List<String> found = page.getList("**.findAll { it.name() == '" + member + "' }", String.class);
            assertEquals(1, found.size());
            members.addAll(found);
            token = page.getString("**.find { it.name() == 'NextToken' }");
            request = new ArrayList<>(List.of(params));
            request.addAll(List.of("MaxResults", "1", "NextToken", token == null ? "" : token));
        } while (token != null && !token.isEmpty());
        return members;
    }

    private XmlPath list(String action, String... params) {
        try (Response response = handler.handle(action, form(params), REGION)) {
            assertEquals(200, response.getStatus(), () -> action + " answered " + response.getEntity());
            return XmlPath.from((String) response.getEntity());
        }
    }

    private void assertRefused(String action, String message, String... params) {
        try (Response response = handler.handle(action, form(params), REGION)) {
            assertTrue(response.getStatus() == 400, () -> action + " answered " + response.getStatus());
            XmlPath refusal = XmlPath.from((String) response.getEntity());
            assertEquals("ValidationError", refusal.getString("**.find { it.name() == 'Code' }"));
            assertEquals(message, refusal.getString("**.find { it.name() == 'Message' }"));
        }
    }

    private static MultivaluedMap<String, String> form(String... params) {
        MultivaluedMap<String, String> form = new MultivaluedHashMap<>();
        form.putSingle("StackSetName", "paged");
        for (int i = 0; i < params.length; i += 2) {
            form.putSingle(params[i], params[i + 1]);
        }
        return form;
    }
}
