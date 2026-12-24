package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.CloudWatchLogsException;
import software.amazon.awssdk.services.cloudwatchlogs.model.QueryStatus;
import software.amazon.awssdk.services.cloudwatchlogs.model.ResourceNotFoundException;

import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A Logs Insights query is checked on the log groups it reads, as the Service Authorization Reference lists
 * {@code log-group} for it: GetQueryResults, which names the query alone, on those its StartQuery named.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudWatchLogsQueryIamEnforcementIntegrationTest {

    private static final String ACCOUNT = "731000000221";
    private static final String GROUP_ARN = "arn:aws:logs:us-east-1:" + ACCOUNT + ":log-group:";
    private static final String RESULTS = "logs:GetQueryResults";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aDenyOnALogGroupRefusesTheResultsOfEachQueryReadingIt() {
        try (CloudWatchLogsClient root = client(ACCOUNT)) {
            String denied = group(root);
            String allowed = group(root);
            String ofDenied = query(root, denied);
            String ofBoth = query(root, allowed, denied);
            String ofAllowed = query(root, allowed);
            for (String form : List.of("", ":*")) {
                try (CloudWatchLogsClient user = userWith(
                        IamTestPolicies.allowAllBut(RESULTS, GROUP_ARN + denied + form))) {
                    assertRefused(RESULTS, denied, () -> user.getQueryResults(r -> r.queryId(ofDenied)));
                    assertRefused(RESULTS, denied, () -> user.getQueryResults(r -> r.queryId(ofBoth)));
                    assertEquals(QueryStatus.COMPLETE, user.getQueryResults(r -> r.queryId(ofAllowed)).status());
                }
            }
        }
    }

    @Test
    void aGrantOnALogGroupGivesTheResultsOfAQueryReadingItAlone() {
        try (CloudWatchLogsClient root = client(ACCOUNT)) {
            String granted = group(root);
            String other = group(root);
            String ofGranted = query(root, granted);
            String ofBoth = query(root, granted, other);
            for (String form : List.of("", ":*")) {
                try (CloudWatchLogsClient user = userWith(
                        IamTestPolicies.allow("\"" + RESULTS + "\"", GROUP_ARN + granted + form))) {
                    assertEquals(QueryStatus.COMPLETE, user.getQueryResults(r -> r.queryId(ofGranted)).status());
                    assertRefused(RESULTS, other, () -> user.getQueryResults(r -> r.queryId(ofBoth)));
                }
            }
        }
    }

    @Test
    void theResultsStayCheckedOnALogGroupDeletedSince() {
        try (CloudWatchLogsClient root = client(ACCOUNT)) {
            String group = group(root);
            String query = query(root, group);
            root.deleteLogGroup(r -> r.logGroupName(group));
            try (CloudWatchLogsClient user = userWith(IamTestPolicies.allowAllBut(RESULTS, GROUP_ARN + group))) {
                assertRefused(RESULTS, group, () -> user.getQueryResults(r -> r.queryId(query)));
            }
        }
    }

    @Test
    void aQueryIdNamingNoQueryIsCheckedOnEveryResource() {
        try (CloudWatchLogsClient root = client(ACCOUNT)) {
            String group = group(root);
            String unknown = UUID.randomUUID().toString();
            try (CloudWatchLogsClient user = userWith(IamTestPolicies.allowAllBut(RESULTS, GROUP_ARN + group))) {
                assertThrows(ResourceNotFoundException.class, () -> user.getQueryResults(r -> r.queryId(unknown)));
            }
            try (CloudWatchLogsClient user = userWith(
                    IamTestPolicies.allow("\"" + RESULTS + "\"", GROUP_ARN + group))) {
                assertAccessDenied(RESULTS, "*", () -> user.getQueryResults(r -> r.queryId(unknown)));
            }
        }
    }

    private CloudWatchLogsClient userWith(String policy) {
        String userName = "logs-query-iam-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                cleanup, RestAssured.port, auth(ACCOUNT, "iam"), userName);
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), userName, "p", policy);
        return client(credentials.accessKeyId());
    }

    private static CloudWatchLogsClient client(String accessKey) {
        return AwsTestClients.create(CloudWatchLogsClient.builder(), accessKey, Region.US_EAST_1);
    }

    private static String group(CloudWatchLogsClient logs) {
        String name = "/query-iam/" + UUID.randomUUID();
        logs.createLogGroup(r -> r.logGroupName(name));
        return name;
    }

    private static String query(CloudWatchLogsClient logs, String... groups) {
        return logs.startQuery(r -> r.logGroupNames(groups).startTime(0L).endTime(1L)
                .queryString("fields @message")).queryId();
    }

    private static void assertRefused(String action, String group, Executable call) {
        assertAccessDenied(action, GROUP_ARN + group, call);
    }

    private static void assertAccessDenied(String action, String resource, Executable call) {
        CloudWatchLogsException error = assertThrows(CloudWatchLogsException.class, call);
        assertEquals("AccessDeniedException", error.awsErrorDetails().errorCode());
        assertTrue(error.awsErrorDetails().errorMessage().contains(
                "is not authorized to perform: " + action + " on resource: " + resource + " "),
                error.awsErrorDetails().errorMessage());
    }
}
