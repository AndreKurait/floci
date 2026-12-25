package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DataProtectionPolicies;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.CloudWatchLogsException;
import software.amazon.awssdk.services.cloudwatchlogs.model.GetQueryResultsResponse;
import software.amazon.awssdk.services.cloudwatchlogs.model.QueryStatus;

import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Only who may {@code logs:Unmask} a log group reads what its data protection policy masks. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudWatchLogsUnmaskIamIntegrationTest {

    private static final String ACCOUNT = "555566668192";
    private static final String GROUP_ARN = "arn:aws:logs:us-east-1:" + ACCOUNT + ":log-group:";
    private static final String STREAM = "stream";
    private static final String UNMASK = "logs:Unmask";
    private static final String UNMASKING = "fields unmask(@message)";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String group = "/unmask/" + UUID.randomUUID();
    private final long now = System.currentTimeMillis();
    private CloudWatchLogsClient root;

    @BeforeEach
    void createProtectedGroup() {
        root = client(ACCOUNT);
        cleanup.register(root::close);
        root.createLogGroup(request -> request.logGroupName(group));
        cleanup.register(() -> root.deleteLogGroup(request -> request.logGroupName(group)));
        root.createLogStream(request -> request.logGroupName(group).logStreamName(STREAM));
        root.putDataProtectionPolicy(request -> request.logGroupIdentifier(group)
                .policyDocument(DataProtectionPolicies.masking("EmailAddress")));
        root.putLogEvents(request -> request.logGroupName(group).logStreamName(STREAM)
                .logEvents(event -> event.timestamp(now).message("a@b.com")));
    }

    @Test
    void whoMayReadTheEventsReadsThemMaskedAndIsRefusedTheData() {
        String query = query(root, UNMASKING);
        for (String form : List.of("", ":*")) {
            try (CloudWatchLogsClient reader = userWith(IamTestPolicies.allowAllBut(UNMASK, GROUP_ARN + group + form,
                    "logs:*"))) {
                assertEquals("*******", read(reader, false));
                assertEquals("*******", reader.filterLogEvents(request -> request.logGroupName(group)).events()
                        .getFirst().message());
                assertEquals("*******", result(reader, query(reader, "fields @message")));

                assertRefused(() -> reader.filterLogEvents(request -> request.logGroupName(group).unmask(true)));
                assertRefused(() -> reader.filterLogEvents(request -> request
                        .logGroupIdentifier(GROUP_ARN + group).unmask(true)));
                assertRefused(() -> query(reader, UNMASKING));
                assertRefused(() -> query(reader, "fields @timestamp | display UNMASK( @message )"));
                assertRefused(() -> query(reader, "fields unmask(@message) as plain | stats count(*) by plain"));
                assertRefused(() -> query(reader, "fields @timestamp | sort unmask(@message)"));
                for (String use : List.of("filter plain like /a@b/", "sort plain", "dedup plain")) {
                    assertRefused(() -> query(reader, "fields unmask(@message) as plain | " + use
                            + " | fields @timestamp as plain"));
                }
                assertRefused(() -> reader.getQueryResults(request -> request.queryId(query)));
            }
        }
    }

    /** AWS asks for a stream's data on the group's streams, naming none. */
    @Test
    void theDataOfAStreamIsAskedOnTheStreamsOfTheGroup() {
        String read = "\"logs:GetLogEvents\",\"logs:FilterLogEvents\"";
        try (CloudWatchLogsClient reader = userWith(twoStatements(read, GROUP_ARN + group + "*",
                "\"" + UNMASK + "\"", GROUP_ARN + group))) {
            assertEquals("a@b.com", reader.filterLogEvents(request -> request.logGroupName(group).unmask(true))
                    .events().getFirst().message());
            String refusal = assertRefused(() -> read(reader, true));
            assertTrue(refusal.contains(" on resource: " + GROUP_ARN + group + ":log-stream: because "), refusal);
        }
        try (CloudWatchLogsClient reader = userWith(twoStatements(read, GROUP_ARN + group + "*",
                "\"" + UNMASK + "\"", GROUP_ARN + group + ":log-stream:*"))) {
            assertEquals("a@b.com", read(reader, true));
            assertRefused(() -> reader.filterLogEvents(request -> request.logGroupName(group).unmask(true)));
        }
        try (CloudWatchLogsClient reader = userWith(IamTestPolicies.allowAllBut(UNMASK, GROUP_ARN + group + ":*",
                "logs:*"))) {
            assertRefused(() -> read(reader, true));
        }
    }

    private static String twoStatements(String actions, String resource, String moreActions, String moreResource) {
        String statement = "{\"Effect\":\"Allow\",\"Action\":[%s],\"Resource\":\"%s\"}";
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + statement.formatted(actions, resource) + ","
                + statement.formatted(moreActions, moreResource) + "]}";
    }

    @Test
    void theDataOfNoGroupIsAskedOfNobody() {
        CloudWatchLogsException error = assertThrows(CloudWatchLogsException.class,
                () -> root.getLogEvents(request -> request.logStreamName(STREAM).unmask(true)));
        assertEquals("ResourceNotFoundException", error.awsErrorDetails().errorCode());
    }

    @Test
    void whoMayUnmaskTheGroupReadsTheData() {
        try (CloudWatchLogsClient reader = userWith(IamTestPolicies.allow("[\"logs:GetLogEvents\","
                + "\"logs:FilterLogEvents\",\"logs:StartQuery\",\"logs:GetQueryResults\",\"" + UNMASK + "\"]",
                GROUP_ARN + group + "*"))) {
            assertEquals("a@b.com", read(reader, true));
            assertEquals("a@b.com", reader.filterLogEvents(request -> request.logGroupName(group).unmask(true))
                    .events().getFirst().message());
            assertEquals("a@b.com", result(reader, query(reader, UNMASKING)));
        }
    }

    private String read(CloudWatchLogsClient logs, boolean unmask) {
        return logs.getLogEvents(request -> request.logGroupName(group).logStreamName(STREAM).unmask(unmask))
                .events().getFirst().message();
    }

    private String query(CloudWatchLogsClient logs, String query) {
        return logs.startQuery(request -> request.logGroupName(group).startTime(now / 1000 - 60)
                .endTime(now / 1000 + 60).queryString(query)).queryId();
    }

    private static String result(CloudWatchLogsClient logs, String query) {
        GetQueryResultsResponse results = logs.getQueryResults(request -> request.queryId(query));
        assertEquals(QueryStatus.COMPLETE, results.status());
        return results.results().getFirst().getFirst().value();
    }

    private String assertRefused(Executable call) {
        CloudWatchLogsException error = assertThrows(CloudWatchLogsException.class, call);
        assertEquals("AccessDeniedException", error.awsErrorDetails().errorCode());
        // The refusal of the request itself quotes the resource, the one of a query it starts does not.
        String message = error.awsErrorDetails().errorMessage().replace("\"", "");
        assertTrue(message.contains("is not authorized to perform: " + UNMASK + " on resource: " + GROUP_ARN + group),
                message);
        return message;
    }

    private CloudWatchLogsClient userWith(String policy) {
        String name = "unmask-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port,
                auth(ACCOUNT, "iam"), name);
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), name, "p", policy);
        return client(credentials.accessKeyId());
    }

    private static CloudWatchLogsClient client(String accessKey) {
        return AwsTestClients.create(CloudWatchLogsClient.builder(), accessKey, Region.US_EAST_1);
    }
}
