package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.testing.LogsRequests;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.Map;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;

/** A member of a CloudWatch Logs request that is sent as null is one left out. */
@QuarkusTest
class CloudWatchLogsNullMembersIntegrationTest {

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeEach
    void createGroupWithTwoEvents() {
        createGroup("\"logGroupName\": \"nulls-events\"", "nulls-events");
        logs("CreateLogStream", "{\"logGroupName\": \"nulls-events\", \"logStreamName\": \"app\"}");
        long now = Instant.now().toEpochMilli();
        logs("PutLogEvents", """
                {"logGroupName": "nulls-events", "logStreamName": "app", "logEvents": [
                  {"timestamp": %d, "message": "first"}, {"timestamp": %d, "message": "second"}]}
                """.formatted(now - 1, now));
    }

    @Test
    void theEventsOfAStreamAreReadWithNullMembers() {
        logs("GetLogEvents", """
                {"logGroupName": "nulls-events", "logGroupIdentifier": null, "logStreamName": "app", "startTime": null,
                 "endTime": null, "limit": null, "nextToken": null, "startFromHead": null}""")
                .body("events.message", contains("first", "second"));
    }

    @Test
    void theEventsOfAGroupAreFilteredWithNullMembers() {
        logs("FilterLogEvents", """
                {"logGroupName": "nulls-events", "logGroupIdentifier": null, "logStreamNames": null,
                 "logStreamNamePrefix": null, "startTime": null, "endTime": null, "filterPattern": null,
                 "limit": null, "nextToken": null}""")
                .body("events.message", contains("first", "second"));
    }

    @Test
    void aGroupCreatedWithNullsIsTheOneWithoutThem() {
        createGroup("""
                "logGroupName": "nulls-defaults", "retentionInDays": null, "kmsKeyId": null, "logGroupClass": null,
                "deletionProtectionEnabled": null, "tags": null""", "nulls-defaults");

        logs("DescribeLogGroups", "{\"logGroupNamePrefix\": \"nulls-defaults\"}")
                .body("logGroups.logGroupName", contains("nulls-defaults"))
                .body("logGroups.logGroupClass", contains("STANDARD"))
                .body("logGroups[0]", not(hasKey("retentionInDays"))).body("logGroups[0]", not(hasKey("kmsKeyId")));
    }

    @Test
    void aTagWithANullValueKeepsItsKey() {
        createGroup("\"logGroupName\": \"nulls-tagged\", \"tags\": {\"team\": null, \"stage\": \"test\"}",
                "nulls-tagged");
        logs("TagLogGroup", "{\"logGroupName\": \"nulls-tagged\", \"tags\": {\"owner\": null}}");

        logs("ListTagsLogGroup", "{\"logGroupName\": \"nulls-tagged\"}")
                .body("tags", equalTo(Map.of("team", "", "stage", "test", "owner", "")));
    }

    @Test
    void aQueryTakesTheOneWayOfNamingItsGroupThatIsNotNull() {
        logs("StartQuery", """
                {"logGroupName": "nulls-events", "logGroupNames": null, "logGroupIdentifiers": null, "limit": null,
                 "startTime": 0, "endTime": 1, "queryString": "fields @message"}""").body("$", hasKey("queryId"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"CreateLogGroup", "DeleteLogGroup"})
    void aNullIsNoNameForAGroup(String action) {
        send(action, "{\"logGroupName\": null}").statusCode(400)
                .body("__type", containsString("InvalidParameterException"));
    }

    private void createGroup(String members, String name) {
        logs("CreateLogGroup", "{" + members + "}");
        cleanup.register(() -> logs("DeleteLogGroup", "{\"logGroupName\": \"" + name + "\"}"));
    }

    private static ValidatableResponse logs(String action, String body) {
        return send(action, body).statusCode(200);
    }

    private static ValidatableResponse send(String action, String body) {
        return LogsRequests.logs(action, body).then();
    }
}
