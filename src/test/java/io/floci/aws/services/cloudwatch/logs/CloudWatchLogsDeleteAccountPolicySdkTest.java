package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.AccountPolicy;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;

import java.util.List;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** DeleteAccountPolicy removes the one policy of its account, Region and type, for a caller who may do both actions. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
@Timeout(120)
class CloudWatchLogsDeleteAccountPolicySdkTest {
    private static final String NAME = "example";
    private static final String TRANSFORMER = "TRANSFORMER_POLICY";
    private static final String FIELD_INDEX = "FIELD_INDEX_POLICY";

    @RegisterExtension
    final TestAccount account = new TestAccount();
    @RegisterExtension
    final TestAccount otherAccount = new TestAccount();

    private final CloudWatchLogsClient logs = account.client(CloudWatchLogsClient.builder());
    private final IamClient iam = account.client(IamClient.builder());
    private AccountPolicy before;

    @BeforeEach
    void putTransformer() {
        put(logs, TRANSFORMER, transformer("first"));
        before = policy(logs, TRANSFORMER);
    }

    @Test
    void putDescribeDeleteAndRecreateUseTheSamePolicyIdentity() {
        assertEquals(200, logs.deleteAccountPolicy(request -> request.policyName(NAME).policyType(TRANSFORMER))
                .sdkHttpResponse().statusCode());
        assertMissing(logs, TRANSFORMER);
        put(logs, TRANSFORMER, transformer("second"));
        AccountPolicy recreated = policy(logs, TRANSFORMER);
        assertEquals(List.of(NAME, account.id(), "ALL", transformer("second")), List.of(recreated.policyName(),
                recreated.accountId(), recreated.scopeAsString(), recreated.policyDocument()));
        assertNotNull(recreated.lastUpdatedTime());
        delete(logs, NAME, TRANSFORMER);
        assertMissing(logs, TRANSFORMER);
    }

    @Test
    void missingWrongTypeAndInvalidTypeLeaveTheCompletePolicyUnchanged() {
        assertAwsError("ResourceNotFoundException", 400, () -> delete(logs, NAME, FIELD_INDEX));
        assertEquals(before, policy(logs, TRANSFORMER));
        assertAwsError("ResourceNotFoundException", 400, () -> delete(logs, NAME + "-missing", TRANSFORMER));
        assertEquals(before, policy(logs, TRANSFORMER));
        assertAwsError("InvalidParameterException", 400, () -> delete(logs, NAME, "UNKNOWN_POLICY"));
        assertEquals(before, policy(logs, TRANSFORMER));
    }

    @Test
    void deletingOneAccountAndRegionPreservesBothOtherPolicies() {
        CloudWatchLogsClient foreign = otherAccount.client(CloudWatchLogsClient.builder());
        CloudWatchLogsClient regional = account.client(CloudWatchLogsClient.builder(), Region.US_WEST_2);
        put(foreign, TRANSFORMER, transformer("otherAccount"));
        put(regional, TRANSFORMER, transformer("otherRegion"));
        AccountPolicy foreignPolicy = policy(foreign, TRANSFORMER);
        AccountPolicy regionalPolicy = policy(regional, TRANSFORMER);
        delete(logs, NAME, TRANSFORMER);
        assertMissing(logs, TRANSFORMER);
        assertEquals(foreignPolicy, policy(foreign, TRANSFORMER));
        assertEquals(regionalPolicy, policy(regional, TRANSFORMER));
    }

    @Test
    void fieldIndexPolicyDeletionLeavesTheTransformerPolicyUnchanged() {
        put(logs, FIELD_INDEX, "{\"Fields\":[\"requestId\"]}");
        assertNotNull(policy(logs, FIELD_INDEX));
        delete(logs, NAME, FIELD_INDEX);
        assertMissing(logs, FIELD_INDEX);
        assertEquals(before, policy(logs, TRANSFORMER));
    }

    @ParameterizedTest
    @CsvSource({
            "DATA_PROTECTION_POLICY, DeleteDataProtectionPolicy",
            "SUBSCRIPTION_FILTER_POLICY, DeleteSubscriptionFilter",
            "TRANSFORMER_POLICY, DeleteTransformer",
            "FIELD_INDEX_POLICY, DeleteIndexPolicy"})
    void deletionRequiresBothThePrimaryAndDocumentedTypePermission(String type, String typeAction) {
        try (CloudWatchLogsClient user = user()) {
            permissions(allow("DeleteAccountPolicy"));
            assertDenied(user, type, typeAction);
            permissions(allow(typeAction));
            assertDenied(user, type, "DeleteAccountPolicy");
            permissions(allow("DeleteAccountPolicy") + "," + allow(typeAction) + """
                    ,{"Effect":"Deny","Action":"logs:%s","Resource":"*",
                    "Condition":{"StringEquals":{"aws:RequestedRegion":"us-east-1"}}}
                    """.formatted(typeAction));
            assertDenied(user, type, typeAction);
            permissions(allow("DeleteAccountPolicy") + "," + allow(typeAction));
            if (TRANSFORMER.equals(type)) {
                delete(user, NAME, type);
                assertMissing(logs, TRANSFORMER);
            } else {
                // Authorization succeeds before the exact typed lookup reports this policy type absent.
                assertAwsError("ResourceNotFoundException", 400, () -> delete(user, NAME, type));
                assertEquals(before, policy(logs, TRANSFORMER));
            }
        }
    }

    @Test
    void metricExtractionMissingPolicyNeedsNoUndocumentedSecondaryPermission() {
        try (CloudWatchLogsClient user = user()) {
            permissions(allow("DeleteAccountPolicy"));
            assertAwsError("ResourceNotFoundException", 400, () -> delete(user, NAME, "METRIC_EXTRACTION_POLICY"));
            assertEquals(before, policy(logs, TRANSFORMER));
        }
    }

    private void assertDenied(CloudWatchLogsClient user, String type, String requiredAction) {
        assertTrue(assertAwsError("AccessDeniedException", 400, () -> delete(user, NAME, type))
                .awsErrorDetails().errorMessage().contains("logs:" + requiredAction));
        assertEquals(before, policy(logs, TRANSFORMER));
    }

    private static void put(CloudWatchLogsClient client, String type, String document) {
        client.putAccountPolicy(request -> request.policyName(NAME).policyType(type)
                .policyDocument(document).scope("ALL"));
    }

    private static void delete(CloudWatchLogsClient client, String name, String type) {
        client.deleteAccountPolicy(request -> request.policyName(name).policyType(type));
    }

    private static AccountPolicy policy(CloudWatchLogsClient client, String type) {
        List<AccountPolicy> policies = client.describeAccountPolicies(
                request -> request.policyName(NAME).policyType(type)).accountPolicies();
        assertEquals(1, policies.size());
        return policies.getFirst();
    }

    private static void assertMissing(CloudWatchLogsClient client, String type) {
        assertAwsError("ResourceNotFoundException", 400, () -> policy(client, type));
    }

    private CloudWatchLogsClient user() {
        iam.createUser(request -> request.userName(NAME));
        AccessKey key = iam.createAccessKey(request -> request.userName(NAME)).accessKey();
        return AwsTestClients.create(CloudWatchLogsClient.builder(), key.accessKeyId(), key.secretAccessKey(),
                Region.US_EAST_1);
    }

    private void permissions(String statements) {
        iam.putUserPolicy(request -> request.userName(NAME).policyName("delete-policy")
                .policyDocument("{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}"));
    }

    private static String transformer(String destination) {
        return "[{\"parseJSON\":{\"destination\":\"" + destination + "\"}}]";
    }

    private static String allow(String action) {
        return "{\"Effect\":\"Allow\",\"Action\":\"logs:" + action + "\",\"Resource\":\"*\"}";
    }
}
