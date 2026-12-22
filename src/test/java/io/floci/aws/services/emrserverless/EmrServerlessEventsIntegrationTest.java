package io.floci.aws.services.emrserverless;

import io.floci.aws.testing.EmrServerlessRequests;
import io.floci.aws.testing.EventRuleQueue;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.EmrServerlessRequests.emrServerless;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The "EMR Serverless Job Run State Change" events reach an EventBridge rule's target as StartJobRun moves a run
 * through its states. The rule matches the test's own application alone.
 */
@QuarkusTest
class EmrServerlessEventsIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String ROLE = "arn:aws:iam::000000000000:role/emr-serverless-job";
    /** A Region no other EMR Serverless test uses, so a rule on its default bus sees only this class's runs. */
    private static final String EVENTS_REGION = "eu-south-2";
    private static final String EVENTS = "{\"source\":[\"aws.emr-serverless\"],"
            + "\"detail-type\":[\"EMR Serverless Job Run State Change\"]}";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aJobRunsStatesReachARuleOnTheDefaultBus() throws Exception {
        String applicationId = EmrServerlessRequests.createSparkApplication(REGION, "emr-7.5.0");
        String pattern = "{\"source\":[\"aws.emr-serverless\"],\"detail\":{\"applicationId\":[\"" + applicationId
                + "\"]}}";
        try (EventRuleQueue queue = EventRuleQueue.route(REGION, "emr-serverless-events-" + applicationId, pattern)) {
            String jobRunId = EmrServerlessRequests.startJobRun(REGION, applicationId, """
                    {"clientToken": "%s", "executionRoleArn": "%s",
                     "jobDriver": {"sparkSubmit": {"entryPoint": "s3://bucket/jobs/app.jar"}}}
                    """.formatted(UUID.randomUUID(), ROLE));
            JsonPath run = EmrServerlessRequests.awaitJobRun(REGION, applicationId, jobRunId).jsonPath();

            List<JsonNode> events = drain(queue, 3);
            assertThat(events.stream().map(event -> event.path("detail").path("previousState").asString("") + ">"
                    + event.path("detail").path("state").asString()).toList(),
                    containsInAnyOrder(">SUBMITTED", "SUBMITTED>RUNNING", "RUNNING>SUCCESS"));
            for (JsonNode event : events) {
                assertEquals("aws.emr-serverless", event.path("source").asString());
                assertEquals("EMR Serverless Job Run State Change", event.path("detail-type").asString());
                assertEquals(ACCOUNT, event.path("account").asString());
                assertEquals(REGION, event.path("region").asString());
                assertEquals(0, event.path("resources").size());
                JsonNode detail = event.path("detail");
                assertEquals(jobRunId, detail.path("jobRunId").asString());
                assertEquals(run.getString("jobRun.arn"), detail.path("arn").asString());
                assertEquals("emr-7.5.0", detail.path("releaseLabel").asString());
                assertEquals(run.getString("jobRun.createdBy"), detail.path("createdBy").asString());
                assertFalse(detail.path("createdAt").asString().isEmpty());
                assertFalse(detail.has("flexEnabled"));
            }
        } finally {
            EmrServerlessRequests.deleteApplication(REGION, applicationId);
        }
    }

    @Test
    void aBatchRunAndACancelledStreamingRunReportEachStateTheyEnter() throws Exception {
        try (EventRuleQueue queue = EventRuleQueue.route(EVENTS_REGION, "emr-serverless-job-run-events", EVENTS)) {
            String applicationId = EmrServerlessRequests.createSparkApplication(EVENTS_REGION, "emr-7.5.0");
            String batch = EmrServerlessRequests.startJobRun(EVENTS_REGION, applicationId, run(""));
            String streaming = EmrServerlessRequests.startJobRun(EVENTS_REGION, applicationId,
                    run(", \"mode\": \"STREAMING\""));
            emrServerless(EVENTS_REGION).when().delete("/applications/" + applicationId + "/jobruns/" + streaming)
                    .then().statusCode(200);

            List<JsonNode> events = drain(queue, 6);
            assertThat(events.stream().map(EmrServerlessEventsIntegrationTest::transition).toList(),
                    containsInAnyOrder(batch + " SUBMITTED<-", batch + " RUNNING<-SUBMITTED",
                            batch + " SUCCESS<-RUNNING", streaming + " SUBMITTED<-",
                            streaming + " RUNNING<-SUBMITTED", streaming + " CANCELLED<-RUNNING"));
            for (JsonNode event : events) {
                assertEquals("aws.emr-serverless", event.path("source").asString());
                assertEquals("EMR Serverless Job Run State Change", event.path("detail-type").asString());
                assertEquals(ACCOUNT, event.path("account").asString());
                assertEquals(EVENTS_REGION, event.path("region").asString());
                assertEquals(0, event.path("resources").size());
                JsonNode detail = event.path("detail");
                String jobRunId = detail.path("jobRunId").asString();
                assertEquals(applicationId, detail.path("applicationId").asString());
                assertEquals("arn:aws:emr-serverless:" + EVENTS_REGION + ":" + ACCOUNT + ":/applications/" + applicationId
                        + "/jobruns/" + jobRunId, detail.path("arn").asString());
                assertEquals("emr-7.5.0", detail.path("releaseLabel").asString());
                assertEquals("arn:aws:iam::" + ACCOUNT + ":root", detail.path("createdBy").asString());
            }
            assertEquals(List.of(), drain(queue, 0));
        }
    }

    @Test
    void aFinishedRunReportsUsedResourcesAndMinimumWorkerBilling() {
        // A Region of its own, whose events no rule of the other test can see.
        String region = "eu-central-2";
        String applicationId = EmrServerlessRequests.createSparkApplication(region, "emr-7.5.0");
        String succeeded = EmrServerlessRequests.startJobRun(region, applicationId, run(""));
        String cancelled = EmrServerlessRequests.startJobRun(region, applicationId, run(", \"mode\": \"STREAMING\""));
        jobRun(region, applicationId, cancelled).body("jobRun.state", equalTo("RUNNING"))
                .body("jobRun.billedResourceUtilization", nullValue());
        emrServerless(region).when().delete("/applications/" + applicationId + "/jobruns/" + cancelled)
                .then().statusCode(200);

        for (String jobRunId : List.of(succeeded, cancelled)) {
            ValidatableResponse finished = jobRun(region, applicationId, jobRunId);
            // Four default Spark workers each have 4 vCPUs, 16 GB memory and 20 GB included disk.
            finished.body("jobRun.billedResourceUtilization.vCPUHour", greaterThanOrEqualTo(16.0f / 60))
                    .body("jobRun.billedResourceUtilization.memoryGBHour", greaterThanOrEqualTo(64.0f / 60))
                    .body("jobRun.billedResourceUtilization.storageGBHour", equalTo(0.0f));
            for (String resource : List.of("vCPUHour", "memoryGBHour", "storageGBHour")) {
                float used = finished.extract().path("jobRun.totalResourceUtilization." + resource);
                assertThat(used, greaterThanOrEqualTo(0.0f));
                if (!"storageGBHour".equals(resource)) {
                    finished.body("jobRun.billedResourceUtilization." + resource, greaterThanOrEqualTo(used));
                }
            }
            if (jobRunId.equals(succeeded)) {
                finished.body("jobRun.totalResourceUtilization.vCPUHour", equalTo(0.0f))
                        .body("jobRun.totalResourceUtilization.memoryGBHour", equalTo(0.0f))
                        .body("jobRun.totalResourceUtilization.storageGBHour", equalTo(0.0f));
            }
        }
    }

    private static ValidatableResponse jobRun(String region, String applicationId, String jobRunId) {
        return emrServerless(region).when().get("/applications/" + applicationId + "/jobruns/" + jobRunId)
                .then().statusCode(200);
    }

    private static String run(String extra) {
        return """
                {"clientToken": "%s", "executionRoleArn": "%s",
                 "jobDriver": {"sparkSubmit": {"entryPoint": "s3://bucket/jobs/app.jar"}}%s}
                """.formatted(UUID.randomUUID(), ROLE, extra);
    }

    /**
     * The events on the queue once {@code expected} of them have arrived, and then any that follow within a
     * second: EMR Serverless sends them after the calls that made the changes.
     */
    private static List<JsonNode> drain(EventRuleQueue queue, int expected) throws Exception {
        List<JsonNode> events = new ArrayList<>();
        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(100)).until(() -> {
            events.addAll(queue.drain());
            return events.size() >= expected;
        });
        Thread.sleep(1000);
        events.addAll(queue.drain());
        return events;
    }

    // The run's id, the state the event reports and the state before it: "<id> SUBMITTED<-" for a run just submitted.
    private static String transition(JsonNode event) {
        JsonNode detail = event.path("detail");
        return detail.path("jobRunId").asString() + " " + detail.path("state").asString() + "<-"
                + detail.path("previousState").asString();
    }
}
