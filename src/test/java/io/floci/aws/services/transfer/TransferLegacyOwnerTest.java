package io.floci.aws.services.transfer;

import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.transfer.model.Server;
import io.floci.aws.services.transfer.model.User;
import io.floci.aws.testing.LegacyOwnerContract;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Servers and users saved before stores kept accounts apart sit under bare keys, and the tags kept for them, which
 * name no account, under bare keys of their own. A server or user goes to the account its ARN names, and its tags go
 * with it. A server or user that names no usable account, and tags that follow nothing, are the default account's.
 */
class TransferLegacyOwnerTest extends LegacyOwnerContract {

    private static final String SERVERS = "transfer-servers.json";
    private static final String USERS = "transfer-users.json";
    private static final String TAGS = "transfer-tags.json";
    private static final String SERVER_ID = "s-0123456789abcdef0";
    private static final String USER_NAME = "legacy-user";
    private static final String SERVER_RESOURCE = "server/" + SERVER_ID;
    private static final String USER_RESOURCE = "user/" + SERVER_ID + "/" + USER_NAME;

    private TransferService service;

    @Override
    protected List<Saved> saved() {
        return List.of(
                Saved.byArn(SERVERS, REGION + "/" + SERVER_ID, "transfer", SERVER_RESOURCE,
                        TransferLegacyOwnerTest::server),
                Saved.byArn(USERS, REGION + "/" + SERVER_ID + "/" + USER_NAME, "transfer", USER_RESOURCE,
                        TransferLegacyOwnerTest::user));
    }

    @Override
    protected List<Follower> followers() {
        return List.of(new Follower(TAGS, REGION + "/" + SERVER_RESOURCE, tags()));
    }

    @Override
    protected void start(StorageFactory stores) {
        service = new TransferService(stores, null, regions, null);
    }

    @Test
    void theOwnerOfALegacyServerAndUserFindsThemWithTheirTagsAfterTheStart() {
        raw(SERVERS).put(REGION + "/" + SERVER_ID, server(arn(OWNER, SERVER_RESOURCE)));
        raw(USERS).put(REGION + "/" + SERVER_ID + "/" + USER_NAME, user(arn(OWNER, USER_RESOURCE)));
        raw(TAGS).put(REGION + "/" + SERVER_RESOURCE, tags());
        raw(TAGS).put(REGION + "/" + USER_RESOURCE, tags());

        start();

        as(OWNER, () -> assertAll(
                () -> assertEquals(Optional.of(true), service.holds(arn(OWNER, SERVER_RESOURCE))),
                () -> assertEquals(Optional.of(true), service.holds(arn(OWNER, USER_RESOURCE))),
                () -> assertEquals(tags(), service.listTagsForResource(arn(OWNER, SERVER_RESOURCE))),
                () -> assertEquals(tags(), service.listTagsForResource(arn(OWNER, USER_RESOURCE)))));
        as(OTHER, () -> assertAll(
                () -> assertEquals(Optional.empty(), service.holds(arn(OWNER, SERVER_RESOURCE))),
                () -> assertEquals(Optional.empty(), service.holds(arn(OWNER, USER_RESOURCE)))));
    }

    @ParameterizedTest
    @CsvSource({
            "transfer-servers.json, us-east-1/s-1, us-east-1/server/s-1",
            "transfer-servers.json, us-east-1/s-1, server/s-1",
            "transfer-servers.json, s-1, server/s-1",
            "transfer-servers.json, s-1, us-east-1/server/s-1",
            "transfer-users.json, us-east-1/s-1/bob, us-east-1/user/s-1/bob",
            "transfer-users.json, us-east-1/s-1/bob, user/s-1/bob",
            "transfer-users.json, s-1/bob, user/s-1/bob",
            "transfer-users.json, s-1/bob, us-east-1/user/s-1/bob"})
    void theTagsOfALegacyRecordGoToItsOwnerInTheLayoutTheyWereSavedIn(String file, String recordKey, String tagKey) {
        boolean isServer = SERVERS.equals(file);
        raw(file).put(recordKey, isServer ? server(arn(OWNER, "server/s-1")) : user(arn(OWNER, "user/s-1/bob")));
        raw(TAGS).put(tagKey, tags());

        start();

        assertAll(
                () -> assertEquals(Set.of(OWNER + "/" + recordKey), raw(file).keys()),
                () -> assertEquals(Set.of(OWNER + "/" + tagKey), raw(TAGS).keys()));
    }

    @Test
    void tagsOfAServerAreNotGivenToAUserWhoseKeyEndsTheSame() {
        raw(USERS).put(REGION + "/s-1/bob", user(arn(OWNER, "user/s-1/bob")));
        raw(TAGS).put(REGION + "/server/s-1/bob", tags());

        start();

        assertEquals(Set.of(DEFAULT_ACCOUNT + "/" + REGION + "/server/s-1/bob"), raw(TAGS).keys());
    }

    private static String arn(String account, String resource) {
        return "arn:aws:transfer:" + REGION + ":" + account + ":" + resource;
    }

    private static Server server(String arn) {
        Server server = new Server();
        server.setServerId(SERVER_ID);
        server.setArn(arn);
        return server;
    }

    private static User user(String arn) {
        User user = new User();
        user.setUserName(USER_NAME);
        user.setArn(arn);
        return user;
    }

    private static Map<String, String> tags() {
        return new HashMap<>(Map.of("legacy", "tag"));
    }
}
