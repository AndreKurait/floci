package io.floci.aws.services.cloudtrail;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.CloudTrailLogFiles;
import io.floci.aws.testing.CloudTrailRequests;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.LogsAuthorizationFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.trustPolicy;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CloudTrail sends a trail's events to its CloudWatch Logs log group as the trail's role, which has to let it "create a
 * CloudWatch Logs log stream in the log group you specify and ... deliver CloudTrail events to that log stream"
 * (CloudTrail user guide, "Sending events to CloudWatch Logs").
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class TrailLogGroupIntegrationTest {

    private static final String ACCOUNT = "661100000631";
    private static final String NO_ROLE = "InvalidCloudWatchLogsRoleArnException";
    private static final String NO_GROUP = "InvalidCloudWatchLogsLogGroupArnException";
    private static final String NOT_TRUSTED =
            "Access denied. Verify in IAM that the role has adequate trust relationships.";
    private static final String NOT_THERE = "You must specify an existing log group.";
    private static final String BOTH = "You must specify a log group and a role ARN.";

    @TestHTTPResource("/")
    URI baseUri;

    @Inject
    CloudTrailLogWriter writer;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String trail = "trail-logs-" + System.nanoTime();
    private final String group = groupArn(ACCOUNT, trail);

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createTheTrailAndTheLogGroup() {
        EnforcementFixtures.createBucket(cleanup, baseUri.getPort(), auth(ACCOUNT, "s3"), trail);
        CloudTrailRequests.acceptLogFiles(
                given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "s3")), trail);
        cloudTrail("CreateTrail", Map.of("Name", trail, "S3BucketName", trail)).statusCode(200);
        cleanup.register(() -> cloudTrail("DeleteTrail", Map.of("Name", trail)).statusCode(200));
        logs("CreateLogGroup", Map.of("logGroupName", trail)).statusCode(200);
        cleanup.register(() -> logs("DeleteLogGroup", Map.of("logGroupName", trail)).statusCode(200));
    }

    @Test
    void aTrailTakesOnlyALogGroupThatIsThereAndARoleThatTrustsCloudTrail() {
        String role = role("cloudtrail", IamTestPolicies.EMPTY_POLICY_DOCUMENT);
        String missing = groupArn(ACCOUNT, trail + "-none");

        update(group, role + "-none").statusCode(400).body("__type", endsWith(NO_ROLE))
                .body("message", equalTo(NOT_TRUSTED));
        update(missing, role + "-none").statusCode(400).body("__type", endsWith(NO_ROLE));
        update(group, role("config", IamTestPolicies.EMPTY_POLICY_DOCUMENT)).statusCode(400)
                .body("__type", endsWith(NO_ROLE)).body("message", equalTo(NOT_TRUSTED));

        update(missing, role).statusCode(400).body("__type", endsWith(NO_GROUP)).body("message", equalTo(NOT_THERE));
        update(groupArn("661100000632", trail), role).statusCode(400).body("__type", endsWith(NO_GROUP))
                .body("message", equalTo(NOT_THERE));
        update("not-an-arn", role).statusCode(400).body("__type", endsWith(NO_GROUP))
                .body("message", equalTo("CloudTrail cannot validate the specified log group ARN."));

        update(group, "").statusCode(400).body("__type", endsWith(NO_ROLE)).body("message", equalTo(BOTH));
        update("", role).statusCode(400).body("__type", endsWith(NO_GROUP)).body("message", equalTo(BOTH));
        cloudTrail("GetTrail", Map.of("Name", trail)).statusCode(200)
                .body("Trail.CloudWatchLogsLogGroupArn", nullValue())
                .body("Trail.CloudWatchLogsRoleArn", nullValue());

        Map<String, String> other = Map.of("Name", trail + "-other", "S3BucketName", trail,
                "CloudWatchLogsLogGroupArn", missing, "CloudWatchLogsRoleArn", role);
        cloudTrail("CreateTrail", other).statusCode(400).body("__type", endsWith(NO_GROUP));
        cloudTrail("GetTrail", Map.of("Name", trail + "-other")).statusCode(400)
                .body("__type", endsWith("TrailNotFoundException"));

        update(group, role).statusCode(200).body("CloudWatchLogsLogGroupArn", equalTo(group))
                .body("CloudWatchLogsRoleArn", equalTo(role));
    }

    /** The bucket gets each event once, whatever becomes of the log group's. */
    @Test
    void eventsReachTheLogGroupOnlyWhileTheRoleMayPutThemThere() throws IOException {
        String role = role("cloudtrail", IamTestPolicies.EMPTY_POLICY_DOCUMENT);
        update(group, role).statusCode(200);
        cloudTrail("StartLogging", Map.of("Name", trail)).statusCode(200);

        allow(role, "logs:DescribeLogGroups");
        writer.flushNow();
        status().body("LatestCloudWatchLogsDeliveryError", containsString("logs:CreateLogStream"))
                .body("LatestCloudWatchLogsDeliveryTime", nullValue())
                .body("LatestDeliveryError", nullValue())
                .body("LatestDeliveryTime", notNullValue());
        logs("DescribeLogStreams", Map.of("logGroupName", trail)).statusCode(200)
                .body("logStreams", equalTo(List.of()));

        allow(role, "logs:CreateLogStream");
        writer.flushNow();
        status().body("LatestCloudWatchLogsDeliveryError", startsWith("AccessDeniedException"))
                .body("LatestCloudWatchLogsDeliveryError", containsString("logs:PutLogEvents"));
        assertEquals(List.of(), policyEvents());

        allow(role, "logs:CreateLogStream", "logs:PutLogEvents");
        writer.flushNow();
        status().body("LatestCloudWatchLogsDeliveryError", nullValue())
                .body("LatestCloudWatchLogsDeliveryTime", notNullValue());
        assertEquals(3, policyEvents().size());
        assertEquals(3, CloudTrailLogFiles.records(trail, auth(ACCOUNT, "s3")).stream()
                .filter(TrailLogGroupIntegrationTest::isPutRolePolicy).count());

        allow(role, "logs:CreateLogStream");
        writer.flushNow();
        status().body("LatestCloudWatchLogsDeliveryError", containsString("logs:PutLogEvents"));
        assertEquals(3, policyEvents().size());
    }

    /** The PutRolePolicy events in the trail's log stream, each logged at the time it happened. */
    private List<JsonNode> policyEvents() {
        List<Map<String, Object>> events = logs("GetLogEvents", Map.of("logGroupName", trail,
                "logStreamName", ACCOUNT + "_CloudTrail_us-east-1", "startFromHead", true)).statusCode(200)
                .extract().jsonPath().getList("events");
        return events.stream().map(event -> {
            JsonNode message = JacksonConfig.jsonMapper().readTree((String) event.get("message"));
            assertEquals(Instant.parse(message.path("eventTime").asString()).toEpochMilli(),
                    ((Number) event.get("timestamp")).longValue());
            return message;
        }).filter(TrailLogGroupIntegrationTest::isPutRolePolicy).toList();
    }

    private static boolean isPutRolePolicy(JsonNode event) {
        return "PutRolePolicy".equals(event.path("eventName").asString());
    }

    private String role(String service, String policy) {
        return EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", trail + "-" + service,
                trustPolicy("{\"Service\":\"" + service + ".amazonaws.com\"}"), policy);
    }

    /** Lets the role do {@code actions} on the log streams the user guide's policy names, and nothing else. */
    private void allow(String role, String... actions) {
        given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "iam"))
                .formParam("Action", "PutRolePolicy")
                .formParam("RoleName", role.substring(role.lastIndexOf('/') + 1)).formParam("PolicyName", "p")
                .formParam("PolicyDocument", policyOf(statement("Allow", List.of(actions), "arn:aws:logs:us-east-1:"
                        + ACCOUNT + ":log-group:" + trail + ":log-stream:" + ACCOUNT + "_CloudTrail_us-east-1*")))
                .when().post("/").then().statusCode(200);
    }

    private ValidatableResponse update(String logGroupArn, String roleArn) {
        return cloudTrail("UpdateTrail", Map.of("Name", trail, "CloudWatchLogsLogGroupArn", logGroupArn,
                "CloudWatchLogsRoleArn", roleArn));
    }

    private ValidatableResponse status() {
        return cloudTrail("GetTrailStatus", Map.of("Name", trail)).statusCode(200);
    }

    private static ValidatableResponse cloudTrail(String action, Map<String, String> request) {
        return CloudTrailRequests.invokeCloudTrail(auth(ACCOUNT, "cloudtrail"), action,
                JacksonConfig.jsonMapper().writeValueAsString(request)).then();
    }

    private ValidatableResponse logs(String action, Map<String, ?> request) {
        return LogsAuthorizationFixtures.call(baseUri.getPort(), ACCOUNT, "us-east-1", action, request).then();
    }

    private static String groupArn(String account, String name) {
        return "arn:aws:logs:us-east-1:" + account + ":log-group:" + name + ":*";
    }
}
