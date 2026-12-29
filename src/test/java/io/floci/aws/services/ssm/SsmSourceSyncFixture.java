package io.floci.aws.services.ssm;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.common.http.TestHTTPResource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ResourceDataSyncItem;
import software.amazon.awssdk.services.ssm.model.ResourceDataSyncSource;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The source syncs of one account and Region, which its root and a user with the test's grants call. */
abstract class SsmSourceSyncFixture {
    static final String SOURCE = "SyncFromSource";
    private static final String USER = "source-sync";

    @TestHTTPResource("/")
    URI endpoint;
    @RegisterExtension
    final TestAccount account = new TestAccount();
    private String arnPrefix;
    String region;
    IamClient iam;
    SsmClient root;
    SsmClient user;

    void open(String owner, String region, String partition) {
        this.region = region;
        arnPrefix = "arn:" + partition + ":ssm:" + region + ":" + owner + ":resource-data-sync/";
        iam = AwsTestClients.create(IamClient.builder(), owner,
                Region.of("aws-us-gov".equals(partition) ? "us-gov-west-1" : "us-east-1"));
        root = client(AwsBasicCredentials.create(owner, "test"));
        iam.createUser(request -> request.userName(USER));
        AccessKey key = iam.createAccessKey(request -> request.userName(USER)).accessKey();
        user = client(AwsBasicCredentials.create(key.accessKeyId(), key.secretAccessKey()));
    }

    SsmClient client(AwsCredentials credentials) {
        return AwsTestClients.create(SsmClient.builder(), credentials, Region.of(region), endpoint);
    }

    @AfterEach
    void closeClients() {
        iam.close();
        root.close();
        user.close();
    }

    String arn(String name) {
        return arnPrefix + name;
    }

    /** Gives the user {@code statements} in place of what it was allowed before. */
    void grant(String statements) {
        iam.putUserPolicy(request -> request.userName(USER).policyName("grants").policyDocument(policyOf(statements)));
    }

    static ResourceDataSyncSource source(String region) {
        return ResourceDataSyncSource.builder().sourceType("SingleAccountMultiRegions")
                .sourceRegions(region).includeFutureRegions(false).enableAllOpsDataSources(false).build();
    }

    void create(SsmClient caller, String name) {
        caller.createResourceDataSync(request -> request.syncName(name).syncType(SOURCE).syncSource(source(region)));
    }

    static void update(SsmClient caller, String name, String region) {
        caller.updateResourceDataSync(request -> request.syncName(name).syncType(SOURCE).syncSource(source(region)));
    }

    static void delete(SsmClient caller, String name) {
        caller.deleteResourceDataSync(request -> request.syncName(name).syncType(SOURCE));
    }

    /** The syncs {@code caller} sees, by name. */
    static Map<String, ResourceDataSyncItem> syncs(SsmClient caller) {
        return caller.listResourceDataSync(request -> request.syncType(SOURCE).maxResults(50)).resourceDataSyncItems()
                .stream().collect(Collectors.toMap(ResourceDataSyncItem::syncName, row -> row));
    }

    /** The user can't create {@code created}, nor change or delete {@code existing}, and no sync changes. */
    void assertMutationsDenied(String created, String existing, String otherRegion) {
        Map<String, ResourceDataSyncItem> before = syncs(root);
        for (Executable mutation : List.<Executable>of(() -> create(user, created),
                () -> update(user, existing, otherRegion), () -> delete(user, existing))) {
            assertDenied(mutation);
            assertEquals(before, syncs(root));
        }
    }

    static void assertDenied(Executable call) {
        assertAwsError("AccessDeniedException", 400, call);
    }

    /** A grant for one named sync covers each operation on it and nothing on another one. */
    void verifyExactGrants(String region, String partition) {
        String replacement = "aws-us-gov".equals(partition) ? "us-gov-east-1" : "us-west-2";
        open(account.id(), region, partition);
        grant("""
                {"Effect":"Allow","Action":["ssm:CreateResourceDataSync","ssm:UpdateResourceDataSync",
                  "ssm:DeleteResourceDataSync"],"Resource":"%s"},""".formatted(arn("allowed"))
                + EnforcementFixtures.statement("Allow", "ssm:ListResourceDataSync", "*"));
        create(user, "allowed");
        create(root, "sibling");
        Map<String, ResourceDataSyncItem> before = syncs(root);
        assertMutationsDenied("denied", "sibling", replacement);
        assertEquals(before, syncs(user));

        update(user, "allowed", replacement);
        Map<String, ResourceDataSyncItem> after = syncs(root);
        assertEquals(List.of(replacement), after.get("allowed").syncSource().sourceRegions());
        assertEquals(before.get("allowed").syncCreatedTime(), after.get("allowed").syncCreatedTime());
        assertEquals(before.get("sibling"), after.get("sibling"));
        delete(user, "allowed");
        assertEquals(Map.of("sibling", before.get("sibling")), syncs(root));
    }
}
