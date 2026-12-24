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
 * A read of log events is checked on the log groups it reads, as the Service Authorization Reference lists
 * {@code log-group} for it, by whichever member the request names them: GetQueryResults, which names the query alone,
 * on those its StartQuery named.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudWatchLogsQueryIamEnforcementIntegrationTest {

    private static final String ACCOUNT = "731000000221";
    private static final String GROUP_ARN = "arn:aws:logs:us-east-1:" + ACCOUNT + ":log-group:";
    private static final String RESULTS = "logs:GetQueryResults";
    private static final String START = "logs:StartQuery";
    private static final String STREAM = "stream";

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

    @Test
    void aDenyOnALogGroupHoldsByEachMemberARequestMayNameItWith() {
        try (CloudWatchLogsClient root = client(ACCOUNT)) {
            String denied = group(root);
            String allowed = group(root);
            for (String name : List.of(denied, allowed)) {
                root.createLogStream(r -> r.logGroupName(name).logStreamName(STREAM));
            }
            for (String form : List.of("", ":*")) {
                try (CloudWatchLogsClient user = userWith(IamTestPolicies.allowAllBut("logs:*",
                        GROUP_ARN + denied + form))) {
                    assertRefused(START, denied, () -> query(user, allowed, denied));
                    query(user, allowed);
                    for (String suffix : List.of("", ":*")) {
                        String arn = GROUP_ARN + denied + suffix;
                        assertRefused(START, denied, () -> queryIdentified(user, GROUP_ARN + allowed, arn));
                        assertRefused("logs:FilterLogEvents", denied,
                                () -> user.filterLogEvents(r -> r.logGroupIdentifier(arn)));
                        assertRefused("logs:DescribeLogStreams", denied,
                                () -> user.describeLogStreams(r -> r.logGroupIdentifier(arn)));
                        assertRefused("logs:DisassociateKmsKey", denied,
                                () -> user.disassociateKmsKey(r -> r.resourceIdentifier(arn)));
                    }
                    assertRefused(START, denied, () -> queryIdentified(user, denied));
                    assertRefused(START, denied, () -> queryIdentified(user, GROUP_ARN + denied + ":"));
                    assertRefused("logs:FilterLogEvents", denied,
                            () -> user.filterLogEvents(r -> r.logGroupIdentifier(denied)));
                    queryIdentified(user, GROUP_ARN + allowed);
                    user.filterLogEvents(r -> r.logGroupIdentifier(GROUP_ARN + allowed));
                    user.describeLogStreams(r -> r.logGroupIdentifier(allowed));
                }
            }
        }
    }

    @Test
    void aDenyOnALogGroupsStreamsHoldsForAGroupGivenByItsArn() {
        try (CloudWatchLogsClient root = client(ACCOUNT)) {
            String denied = group(root);
            String allowed = group(root);
            for (String name : List.of(denied, allowed)) {
                root.createLogStream(r -> r.logGroupName(name).logStreamName(STREAM));
            }
            String stream = denied + ":log-stream:" + STREAM;
            try (CloudWatchLogsClient user = userWith(IamTestPolicies.allowAllBut("logs:*", GROUP_ARN + stream))) {
                for (String identifier : List.of(denied, GROUP_ARN + denied, GROUP_ARN + denied + ":*")) {
                    assertRefused("logs:GetLogEvents", stream,
                            () -> user.getLogEvents(r -> r.logGroupIdentifier(identifier).logStreamName(STREAM)));
                }
                assertRefused("logs:PutLogEvents", stream,
                        () -> user.putLogEvents(r -> r.logGroupName(GROUP_ARN + denied).logStreamName(STREAM)
                                .logEvents(e -> e.timestamp(System.currentTimeMillis()).message("m"))));
                user.getLogEvents(r -> r.logGroupIdentifier(GROUP_ARN + allowed).logStreamName(STREAM));
            }
        }
    }

    @Test
    void aGrantOnALogGroupReachesItByEachMemberARequestMayNameItWith() {
        try (CloudWatchLogsClient root = client(ACCOUNT)) {
            String granted = group(root);
            String other = group(root);
            root.createLogStream(r -> r.logGroupName(granted).logStreamName(STREAM));
            for (String form : List.of("", ":*")) {
                try (CloudWatchLogsClient user = userWith(IamTestPolicies.allow(
                        "[\"" + START + "\",\"logs:FilterLogEvents\"]", GROUP_ARN + granted + form))) {
                    query(user, granted);
                    queryIdentified(user, granted);
                    queryIdentified(user, GROUP_ARN + granted);
                    user.filterLogEvents(r -> r.logGroupIdentifier(GROUP_ARN + granted));
                    assertRefused(START, other, () -> query(user, granted, other));
                    assertRefused(START, other, () -> queryIdentified(user, GROUP_ARN + other));
                    assertRefused("logs:FilterLogEvents", other,
                            () -> user.filterLogEvents(r -> r.logGroupIdentifier(other)));
                }
            }
        }
    }

    @Test
    void aNameHoldingAnotherLogGroupsNameIsNotThatLogGroup() {
        try (CloudWatchLogsClient root = client(ACCOUNT)) {
            String denied = group(root);
            root.createLogStream(r -> r.logGroupName(denied).logStreamName(STREAM));
            try (CloudWatchLogsClient user = userWith(
                    IamTestPolicies.allowAllBut("logs:*", GROUP_ARN + denied + "*"))) {
                for (String name : List.of("any:log-group:" + denied, "arn::logs:us-east-1:" + ACCOUNT + ":log-group:"
                        + denied)) {
                    assertThrows(ResourceNotFoundException.class, () -> query(user, name));
                    assertThrows(ResourceNotFoundException.class, () -> queryIdentified(user, name));
                    assertThrows(ResourceNotFoundException.class,
                            () -> user.filterLogEvents(r -> r.logGroupName(name)));
                    assertThrows(ResourceNotFoundException.class,
                            () -> user.getLogEvents(r -> r.logGroupIdentifier(name).logStreamName(STREAM)));
                }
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

    private static void queryIdentified(CloudWatchLogsClient logs, String... identifiers) {
        logs.startQuery(r -> r.logGroupIdentifiers(identifiers).startTime(0L).endTime(1L)
                .queryString("fields @message"));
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
