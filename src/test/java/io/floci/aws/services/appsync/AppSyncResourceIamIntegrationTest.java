package io.floci.aws.services.appsync;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appsync.AppSyncClient;
import software.amazon.awssdk.services.appsync.model.AppSyncException;
import software.amazon.awssdk.services.appsync.model.AuthenticationType;
import software.amazon.awssdk.services.appsync.model.GraphqlApi;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An API key or an association of APIs is checked on the API the request's path names. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AppSyncResourceIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    private final String user = "appsync-" + UUID.randomUUID().toString().substring(0, 8);
    private AppSyncClient admin;
    private AppSyncClient caller;
    private GraphqlApi own;
    private GraphqlApi other;

    @BeforeEach
    void createAUserAndTwoApis() {
        admin = AwsTestClients.create(AppSyncClient.builder(), ACCOUNT, Region.EU_CENTRAL_1, endpoint);
        UserCredentials key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam(), user);
        caller = AwsTestClients.create(AppSyncClient.builder(), key.accessKeyId(), key.secretAccessKey(),
                Region.EU_CENTRAL_1, endpoint);
        own = api("own");
        other = api("other");
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam(), user, "appsync",
                policyOf(statement("Allow", "appsync:*", own.arn())));
    }

    @Test
    void anApiKeyIsCheckedOnItsApi() {
        String otherKey = admin.createApiKey(r -> r.apiId(other.apiId())).apiKey().id();
        refused(other, () -> caller.createApiKey(r -> r.apiId(other.apiId())));
        refused(other, () -> caller.listApiKeys(r -> r.apiId(other.apiId())));
        refused(other, () -> caller.updateApiKey(r -> r.apiId(other.apiId()).id(otherKey).description("mine")));
        refused(other, () -> caller.deleteApiKey(r -> r.apiId(other.apiId()).id(otherKey)));
        assertEquals(1, admin.listApiKeys(r -> r.apiId(other.apiId())).apiKeys().size());

        String ownKey = caller.createApiKey(r -> r.apiId(own.apiId())).apiKey().id();
        caller.updateApiKey(r -> r.apiId(own.apiId()).id(ownKey).description("mine"));
        caller.deleteApiKey(r -> r.apiId(own.apiId()).id(ownKey));
        assertEquals(0, caller.listApiKeys(r -> r.apiId(own.apiId())).apiKeys().size());
    }

    @Test
    void anAssociationIsCheckedOnTheApiOfItsPath() {
        refused(other, () -> caller.associateMergedGraphqlApi(r -> r.sourceApiIdentifier(other.apiId())
                .mergedApiIdentifier(own.apiId())));
        refused(other, () -> caller.associateSourceGraphqlApi(r -> r.mergedApiIdentifier(other.apiId())
                .sourceApiIdentifier(own.apiId())));
        assertTrue(admin.listSourceApiAssociations(r -> r.apiId(own.apiId())).sourceApiAssociationSummaries().isEmpty());

        String association = caller.associateMergedGraphqlApi(r -> r.sourceApiIdentifier(own.apiId())
                .mergedApiIdentifier(other.apiId())).sourceApiAssociation().associationId();
        admin.disassociateMergedGraphqlApi(r -> r.sourceApiIdentifier(own.apiId()).associationId(association));
    }

    private GraphqlApi api(String name) {
        GraphqlApi api = admin.createGraphqlApi(r -> r.name(name).authenticationType(AuthenticationType.API_KEY))
                .graphqlApi();
        cleanup.register(() -> admin.deleteGraphqlApi(r -> r.apiId(api.apiId())));
        return api;
    }

    private static void refused(GraphqlApi api, Executable call) {
        AppSyncException refusal = assertThrows(AppSyncException.class, call);
        assertEquals(403, refusal.statusCode());
        assertTrue(refusal.getMessage().contains(api.arn()), refusal.getMessage());
    }

    private static String iam() {
        return EnforcementFixtures.auth(ACCOUNT, "iam");
    }
}
