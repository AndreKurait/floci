package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudwatch.dashboards.CloudWatchDashboardsService;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.AlarmEvaluation;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.StubbedMocks;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.RestAssured;
import io.restassured.config.EncoderConfig;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatcher;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.services.cloudformation.CloudFormationCloudWatchAlarmIntegrationTest.ROLLBACK_TEMPLATE;
import static io.floci.aws.testing.CfnRequests.cfn;
import static io.floci.aws.testing.CfnRequests.physicalIdUnauthenticated;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * A stack whose update rollback failed sits in UPDATE_ROLLBACK_FAILED. AWS refuses to update it;
 * the ways out are ContinueUpdateRollback, optionally skipping the resources that cannot roll
 * back, and DeleteStack. Each test reaches that state as a real deploy does: an update changes a
 * Kinesis stream, whose restore is refused, then adds a log group whose name collides with one made
 * outside the stack.
 *
 * <p>The test module has no AWS SDK CloudFormation client, so the Query protocol is driven with
 * form POSTs, as the other CloudFormation integration tests do.
 */
@QuarkusTest
class CloudFormationContinueUpdateRollbackIntegrationTest {

    private static final String SKIPPED = "Resource skipped during UpdateRollback";
    private static final String USER_INITIATED = "User Initiated";
    /** The group made outside the stack; its name comes from the stream, so no validation sees the collision first. */
    private static final String OUTSIDE_GROUP = "/outside/${Stream}";
    private static final String FORCED = "One or more resources were skipped during UpdateRollback."
            + " These resources were not rolled back and may have drifted from the template."
            + " Run drift detection (DetectStackDrift) to review their current state before your next update.";
    private static final String STACK_NAME_PATTERN = "[a-zA-Z][-a-zA-Z0-9]*|arn:[-a-zA-Z0-9:/._+]*";
    private static final String SKIP_PATTERN = "[a-zA-Z0-9]+|[a-zA-Z][-a-zA-Z0-9]*\\.[a-zA-Z0-9]+";
    private static final String NULL_STACK_NAME =
            "Value null at 'stackName' failed to satisfy constraint: Member must not be null";
    private static final String CW_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260908/us-east-1/monitoring/aws4_request";

    @Inject
    CloudFormationService service;

    @InjectSpy
    CloudWatchDashboardsService dashboardsService;

    @InjectSpy
    CloudWatchMetricsService metricsService;

    @InjectSpy
    KinesisService kinesisService;

    @BeforeEach
    void refuseToRestoreAStream() {
        kinesisService = StubbedMocks.installSpy(KinesisService.class, kinesisService, spy ->
                doThrow(new AwsException("LimitExceededException", "The stream cannot be restored", 400))
                        .when(spy).restoreStreamSettings(any(), anyString()));
    }

    @Test
    void updateAndChangeSetAreRefusedWhileDeleteStillWorks() {
        RollbackFailedStack stack = rollbackFailedStack("cur-refuse-");
        try {
            cfn("UpdateStack", stack.name())
                .formParam("Capabilities.member.1", "CAPABILITY_NAMED_IAM")
                .formParam("TemplateBody", template(stack, 14, false))
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body(containsString("<Code>ValidationError</Code>"))
                .body(containsString("<Message>Stack:" + stack.id()
                        + " is in UPDATE_ROLLBACK_FAILED state and can not be updated.</Message>"));

            cfn("CreateChangeSet", stack.name())
                .formParam("ChangeSetName", "cur-refuse-cs")
                .formParam("ChangeSetType", "UPDATE")
                .formParam("Capabilities.member.1", "CAPABILITY_NAMED_IAM")
                .formParam("TemplateBody", template(stack, 14, false))
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body(containsString("<Code>ValidationError</Code>"))
                .body(containsString("<Message>Stack:" + stack.id()
                        + " is in UPDATE_ROLLBACK_FAILED state and can not be updated.</Message>"));

            assertEquals("UPDATE_ROLLBACK_FAILED", CfnStackWaits.awaitTerminal(stack.name()).status());

            cfn("DeleteStack", stack.name()).when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStackDeleted(stack.name());
        } finally {
            cleanUp(stack);
        }
    }

    /** The stream still cannot be restored, so retrying the rollback fails the same way again. */
    @Test
    void continueUpdateRollbackWithoutSkipsFailsAgain() {
        RollbackFailedStack stack = rollbackFailedStack("cur-retry-");
        try {
            cfn("ContinueUpdateRollback", stack.name())
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body(containsString("<ContinueUpdateRollbackResponse"
                        + " xmlns=\"http://cloudformation.amazonaws.com/doc/2010-05-15/\">"
                        + "<ContinueUpdateRollbackResult/><ResponseMetadata><RequestId>"));

            CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stack.name());
            assertEquals("UPDATE_ROLLBACK_FAILED", state.status(), state.reason());
            assertTrue(state.reason().contains("Stream"), state.reason());
            assertEquals("UPDATE_FAILED", resourceStatuses(stack.name()).get("Stream"));

            List<Map<String, String>> events = events(stack.id());
            List<Map<String, String>> rollbacks = events.stream()
                    .filter(event -> stack.name().equals(event.get("LogicalResourceId"))
                            && "UPDATE_ROLLBACK_IN_PROGRESS".equals(event.get("ResourceStatus")))
                    .toList();
            assertEquals(2, rollbacks.size(), events.toString());
            assertEquals(USER_INITIATED, rollbacks.get(0).get("ResourceStatusReason"), events.toString());

            // The retry restores nothing it could not restore the first time, so the failed
            // template stays.
            getTemplate(stack.name()).then().statusCode(200).body(containsString(OUTSIDE_GROUP));
        } finally {
            cleanUp(stack);
        }
    }

    @Test
    void skippingTheStreamCompletesTheRollbackAndUnblocksUpdates() {
        RollbackFailedStack stack = rollbackFailedStack("cur-skip-");
        try {
            cfn("ContinueUpdateRollback", stack.id())
                .formParam("ResourcesToSkip.member.1", "Stream")
                .formParam("RoleARN", "arn:aws:iam::000000000000:role/ignored")
                .formParam("ClientRequestToken", "cur-skip-token")
            .when()
                .post("/")
            .then()
                .statusCode(200);

            CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stack.name());
            assertEquals("UPDATE_ROLLBACK_COMPLETE", state.status(), state.reason());
            cfn("DescribeStackResource", stack.name())
                .formParam("LogicalResourceId", "Stream")
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body(containsString("<ResourceStatus>UPDATE_COMPLETE</ResourceStatus>"))
                .body(containsString("<ResourceStatusReason>" + SKIPPED + "</ResourceStatusReason>"));

            // Newest first: the skipped resource's UPDATE_COMPLETE follows the second rollback start.
            List<Map<String, String>> events = events(stack.id());
            boolean skipped = false;
            for (Map<String, String> event : events) {
                assertEquals("cur-skip-token", event.get("ClientRequestToken"), event.toString());
                if (stack.name().equals(event.get("LogicalResourceId"))
                        && "UPDATE_ROLLBACK_IN_PROGRESS".equals(event.get("ResourceStatus"))) {
                    assertEquals(USER_INITIATED, event.get("ResourceStatusReason"), event.toString());
                    break;
                }
                if ("Stream".equals(event.get("LogicalResourceId"))
                        && "UPDATE_COMPLETE".equals(event.get("ResourceStatus"))
                        && SKIPPED.equals(event.get("ResourceStatusReason"))
                        && stack.streamName().equals(event.get("PhysicalResourceId"))) {
                    skipped = true;
                }
            }
            assertTrue(skipped, "no skipped UPDATE_COMPLETE event for Stream in " + events);

            // The completed rollback restores the template from before the failed update.
            getTemplate(stack.name()).then().statusCode(200).body(not(containsString(OUTSIDE_GROUP)));

            // The stack is no longer UPDATE_ROLLBACK_FAILED, so a second call is refused.
            assertContinueRefused(stack.name());

            cfn("UpdateStack", stack.name())
                .formParam("Capabilities.member.1", "CAPABILITY_NAMED_IAM")
                .formParam("TemplateBody", template(stack, 14, false))
            .when()
                .post("/")
            .then()
                .statusCode(200);
            assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stack.name()).status());
        } finally {
            cleanUp(stack);
        }
    }

    @Test
    void continueUpdateRollbackIsRefusedOnAStackInAnotherState() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cur-state-" + suffix;
        String group = "/cur-state/" + suffix;
        try {
            cfn("CreateStack", stackName)
                .formParam("TemplateBody", "{\"Resources\":{\"LogGroup\":{\"Type\":\"AWS::Logs::LogGroup\","
                        + "\"Properties\":{\"LogGroupName\":\"" + group + "\"}}}}")
            .when().post("/").then().statusCode(200);
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());

            assertContinueRefused(stackName);

            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());
        } finally {
            cfn("DeleteStack", stackName).when().post("/");
            logs("DeleteLogGroup", "{\"logGroupName\":\"" + group + "\"}");
        }
    }

    /**
     * AWS accepts a call with a bad skip and fails the rollback again with the reason, touching no
     * resource. What the retry needs is kept, so a later call with a good skip still finishes it.
     */
    @Test
    void aBadSkipFailsTheRollbackAgainWithoutTouchingAResource() {
        RollbackFailedStack stack = rollbackFailedStack("cur-badskip-");
        try {
            assertSkipFails(stack, "Missing",
                    "Resources with logicalIds [Missing] do not belong to stack " + stack.name());
            assertSkipFails(stack, "Stable", "Only the resources in UPDATE_FAILED state are allowed to be skipped");
            assertSkipFails(stack, "Nested.Stream", "Stack [Nested] does not exist");

            Map<String, String> statuses = resourceStatuses(stack.name());
            assertEquals("UPDATE_FAILED", statuses.get("Stream"), statuses.toString());
            assertEquals("CREATE_COMPLETE", statuses.get("Stable"), statuses.toString());

            cfn("ContinueUpdateRollback", stack.name())
                .formParam("ResourcesToSkip.member.1", "Stream")
            .when()
                .post("/")
            .then()
                .statusCode(200);
            CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stack.name());
            assertEquals("UPDATE_ROLLBACK_COMPLETE", state.status(), state.reason());
            getTemplate(stack.name()).then().statusCode(200).body(not(containsString(OUTSIDE_GROUP)));
        } finally {
            cleanUp(stack);
        }
    }

    /**
     * ContinueUpdateRollback is a real retry: it runs the restore of a resource still owed one
     * again. A dashboard keeps its update snapshot until its restore succeeds, so a restore that
     * fails once is put right by the retry.
     */
    @Test
    void continueUpdateRollbackRetriesARestorationThatThrew() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cur-dashboard-retry-" + suffix;
        String dashboardName = "cur-dashboard-retry-" + suffix;
        try {
            cfn("CreateStack", stackName)
                .formParam("TemplateBody", dashboardTemplate(dashboardName, "Before", false))
            .when().post("/").then().statusCode(200);
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());

            // The create wrote the pre-update body too; the new spy counts only the restores below.
            ArgumentMatcher<String> preUpdateBody = body -> body != null && body.contains("Before");
            dashboardsService = StubbedMocks.installSpy(CloudWatchDashboardsService.class, dashboardsService, spy ->
                    doThrow(new IllegalStateException("simulated restore failure"))
                            .doCallRealMethod()
                            .when(spy).putDashboard(eq(dashboardName), argThat(preUpdateBody), anyMap(), anyString()));

            cfn("UpdateStack", stackName)
                .formParam("TemplateBody", dashboardTemplate(dashboardName, "After", true))
            .when().post("/").then().statusCode(200);
            CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stackName);
            assertEquals("UPDATE_ROLLBACK_FAILED", state.status(), state.reason());
            assertEquals("UPDATE_FAILED", resourceStatuses(stackName).get("Dashboard"));

            cfn("ContinueUpdateRollback", stackName).when().post("/").then().statusCode(200);
            state = CfnStackWaits.awaitTerminal(stackName);
            assertEquals("UPDATE_ROLLBACK_COMPLETE", state.status(), state.reason());
            assertEquals("CREATE_COMPLETE", resourceStatuses(stackName).get("Dashboard"));
            verify(dashboardsService, times(2))
                    .putDashboard(eq(dashboardName), argThat(preUpdateBody), anyMap(), anyString());

            String body = given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", CW_AUTH)
                .formParam("Action", "GetDashboard")
                .formParam("DashboardName", dashboardName)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract().path("GetDashboardResponse.GetDashboardResult.DashboardBody");
            assertTrue(body.contains("Before") && !body.contains("After"), body);
        } finally {
            cfn("DeleteStack", stackName).when().post("/");
        }
    }

    /** A delete accepted during a continued rollback waits for the last rollback event and keeps its own token. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deleteWaitsForTheContinuedRollbackAndKeepsItsOwnToken(boolean restoreFailsAgain) throws Exception {
        String stackName = "cur-deferred-delete-" + Long.toString(System.nanoTime(), 36);
        CountDownLatch restoring = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ArgumentMatcher<String> preUpdateBody = body -> body != null && body.contains("Before");
        try {
            String stackId = XmlParser.extractFirst(cfn("CreateStack", stackName)
                    .formParam("TemplateBody", dashboardTemplate(stackName, "Before", false))
                    .when().post("/").then().statusCode(200).extract().asString(), "StackId", null);
            CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
            dashboardsService = StubbedMocks.installSpy(CloudWatchDashboardsService.class, dashboardsService, spy ->
                    doThrow(new IllegalStateException("first restore fails"))
                            .doAnswer(invocation -> {
                                restoring.countDown();
                                assertTrue(release.await(10, TimeUnit.SECONDS), "the test never released the restore");
                                if (restoreFailsAgain) {
                                    throw new IllegalStateException("continued restore also fails");
                                }
                                return invocation.callRealMethod();
                            })
                            .when(spy).putDashboard(eq(stackName), argThat(preUpdateBody), anyMap(), anyString()));
            cfn("UpdateStack", stackName).formParam("TemplateBody", dashboardTemplate(stackName, "After", true))
                    .when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_FAILED");
            int before = events(stackId).size();

            cfn("ContinueUpdateRollback", stackName).formParam("ClientRequestToken", "continued-rollback-token")
                    .when().post("/").then().statusCode(200);
            assertTrue(restoring.await(10, TimeUnit.SECONDS), "the continued rollback never reached the restore");
            cfn("DeleteStack", stackName).formParam("ClientRequestToken", "deferred-delete-token")
                    .when().post("/").then().statusCode(200);
            // DescribeStacks reports a delete once it is accepted. The stack itself still rolls back.
            CfnStackWaits.awaitStatus(stackId, "DELETE_IN_PROGRESS");
            Stack stack = service.describeStacks(stackId, "us-east-1").getFirst();
            assertEquals("UPDATE_ROLLBACK_IN_PROGRESS", stack.getStatus());
            assertEquals("continued-rollback-token", stack.getClientRequestToken());
            assertTrue(events(stackId).stream()
                    .noneMatch(event -> "deferred-delete-token".equals(event.get("ClientRequestToken"))));

            release.countDown();
            CfnStackWaits.awaitStatus(stackId, "DELETE_COMPLETE");
            List<Map<String, String>> events = events(stackId);
            events = events.subList(0, events.size() - before).reversed();
            List<String> statuses = events.stream().map(event -> event.get("ResourceStatus")).toList();
            int rolledBack = statuses.indexOf(
                    restoreFailsAgain ? "UPDATE_ROLLBACK_FAILED" : "UPDATE_ROLLBACK_COMPLETE");
            assertTrue(rolledBack >= 0 && rolledBack < statuses.indexOf("DELETE_IN_PROGRESS"), events.toString());
            for (Map<String, String> event : events) {
                assertEquals(event.get("ResourceStatus").startsWith("DELETE_")
                        ? "deferred-delete-token" : "continued-rollback-token", event.get("ClientRequestToken"));
            }
            assertTrue(events.stream().anyMatch(event -> "Dashboard".equals(event.get("LogicalResourceId"))
                    && "DELETE_COMPLETE".equals(event.get("ResourceStatus"))));
        } finally {
            release.countDown();
            cfn("DeleteStack", stackName).when().post("/");
        }
    }

    @ParameterizedTest(name = "parameterOnly={0}")
    @ValueSource(booleans = {false, true})
    void continueUpdateRollbackRetriesAnAlarmRestoreWithPreviousProperties(boolean parameterOnly) {
        String stackName = "cur-alarm-retry-" + Long.toString(System.nanoTime(), 36);
        String restoreFailure = "simulated alarm restore failure";
        String retryFailure = "simulated alarm restore retry failure";
        String createTemplate = parameterOnly ? parameterizedAlarmTemplate(stackName)
                : ROLLBACK_TEMPLATE.formatted(stackName, 10, "", "");
        String updateTemplate = parameterOnly ? createTemplate : ROLLBACK_TEMPLATE.formatted(stackName, 20, "",
                CfnStackWaits.failingResourceAfter("Alarm"));
        try (CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), "test", Region.US_EAST_1)) {
            cfn("CreateStack", stackName)
                .formParam("TemplateBody", createTemplate)
                .when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
            String physicalId = physicalIdUnauthenticated(stackName, "Alarm");
            ArgumentMatcher<MetricAlarm> previousAlarm = alarm -> alarm != null
                    && stackName.equals(alarm.getAlarmName()) && alarm.getThreshold() == 10.0;
            // The first rollback's restore and its retry, then the second rollback's with two retries.
            metricsService = StubbedMocks.installSpy(CloudWatchMetricsService.class, metricsService, spy ->
                    doThrow(new IllegalStateException(restoreFailure))
                            .doCallRealMethod()
                            .doThrow(new IllegalStateException(restoreFailure), new IllegalStateException(retryFailure))
                            .doCallRealMethod()
                            .when(spy).putMetricAlarm(argThat(previousAlarm), anyString(), any(AlarmEvaluation.class)));

            updateAlarmAndAwaitFailedRollback(stackName, updateTemplate, parameterOnly);
            assertEquals(restoreFailure, alarmStatusReason(stackName));
            assertEquals(20.0, cloudWatch.describeAlarms(request -> request.alarmNames(physicalId))
                    .metricAlarms().getFirst().threshold());

            cfn("ContinueUpdateRollback", stackName).when().post("/").then().statusCode(200);
            CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stackName);
            String alarmStatus = resourceStatuses(stackName).get("Alarm");
            assertEquals("UPDATE_ROLLBACK_COMPLETE", state.status(),
                    () -> state.reason() + " Alarm " + alarmStatus + ": " + alarmStatusReason(stackName));
            assertEquals("UPDATE_COMPLETE", alarmStatus);
            assertEquals(physicalId, physicalIdUnauthenticated(stackName, "Alarm"));
            assertEquals(10.0, cloudWatch.describeAlarms(request -> request.alarmNames(physicalId))
                    .metricAlarms().getFirst().threshold());
            verify(metricsService, times(2)).putMetricAlarm(argThat(previousAlarm), anyString(), any(AlarmEvaluation.class));

            if (parameterOnly) {
                return;
            }
            updateAlarmAndAwaitFailedRollback(stackName, updateTemplate, false);
            cfn("ContinueUpdateRollback", stackName).when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_FAILED");
            assertEquals("UPDATE_FAILED", resourceStatuses(stackName).get("Alarm"));
            assertEquals(retryFailure, alarmStatusReason(stackName));

            cfn("ContinueUpdateRollback", stackName).when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");
        } finally {
            cfn("DeleteStack", stackName).when().post("/");
        }
    }

    @Test
    void aMissingStackNameIsAValidationError() {
        assertValidationError(cfn("ContinueUpdateRollback", null),
                "1 validation error detected: " + NULL_STACK_NAME);
    }

    @Test
    void anEmptyStackNameFailsBothItsLengthAndItsPattern() {
        assertValidationError(cfn("ContinueUpdateRollback", ""),
                "2 validation errors detected: Value '' at 'stackName' failed to satisfy constraint:"
                        + " Member must have length greater than or equal to 1; Value '' at 'stackName' failed"
                        + " to satisfy constraint: Member must satisfy regular expression pattern: "
                        + STACK_NAME_PATTERN);
    }

    @Test
    void aStackNameOutsideThePatternIsAValidationError() {
        assertValidationError(cfn("ContinueUpdateRollback", "bad_stack!"),
                "1 validation error detected: Value 'bad_stack!' at 'stackName' failed to satisfy constraint:"
                        + " Member must satisfy regular expression pattern: " + STACK_NAME_PATTERN);
    }

    /** One bad member rejects the whole list, before the stack, which does not exist, is looked up. */
    @Test
    void aSkipOutsideThePatternRejectsTheWholeList() {
        assertValidationError(cfn("ContinueUpdateRollback", "cur-no-such-stack")
                        .formParam("ResourcesToSkip.member.1", "CrA")
                        .formParam("ResourcesToSkip.member.2", "bad_id"),
                "1 validation error detected: " + badSkips("[CrA, bad_id]"));
    }

    @Test
    void aMissingStackNameAndABadSkipAreBothReportedStackNameFirst() {
        assertValidationError(cfn("ContinueUpdateRollback", null)
                        .formParam("ResourcesToSkip.member.1", "bad_id"),
                "2 validation errors detected: " + NULL_STACK_NAME + "; " + badSkips("[bad_id]"));
    }

    @Test
    void forceRollbackWithSkipsIsRefusedWithoutTouchingTheStack() {
        RollbackFailedStack stack = rollbackFailedStack("cur-force-skip-");
        try {
            List<Map<String, String>> eventsBefore = events(stack.id());

            assertValidationError(cfn("ContinueUpdateRollback", stack.name())
                            .formParam("ForceRollback", "true")
                            .formParam("ResourcesToSkip.member.1", "Stream"),
                    "ForceRollback and ResourcesToSkip are mutually exclusive");

            assertEquals("UPDATE_ROLLBACK_FAILED", CfnStackWaits.awaitTerminal(stack.name()).status());
            assertEquals(eventsBefore, events(stack.id()));
        } finally {
            cleanUp(stack);
        }
    }

    @Test
    void aStackThatDoesNotExistIsNamedAsGiven() {
        String stackName = "cur-missing-" + Long.toString(System.nanoTime(), 36);
        assertValidationError(cfn("ContinueUpdateRollback", stackName), "Stack: " + stackName + " does not exist");
    }

    /**
     * ForceRollback skips every UPDATE_FAILED resource, reporting each as a ResourcesToSkip skip
     * is, and the completed rollback says in the stack's reason that resources were skipped.
     */
    @Test
    void forceRollbackSkipsTheFailedResourcesAndUnblocksUpdates() {
        RollbackFailedStack stack = rollbackFailedStack("cur-force-");
        try {
            cfn("ContinueUpdateRollback", stack.name())
                .formParam("ForceRollback", "true")
            .when()
                .post("/")
            .then()
                .statusCode(200);

            CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stack.name());
            assertEquals("UPDATE_ROLLBACK_COMPLETE", state.status(), state.reason());
            assertEquals(FORCED, state.reason());
            assertEquals("UPDATE_COMPLETE", resourceStatuses(stack.name()).get("Stream"));
            cfn("DescribeStackResource", stack.name())
                .formParam("LogicalResourceId", "Stream")
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body(containsString("<ResourceStatus>UPDATE_COMPLETE</ResourceStatus>"))
                .body(containsString("<ResourceStatusReason>" + SKIPPED + "</ResourceStatusReason>"));

            // Newest first: the completion, then the skipped stream.
            List<Map<String, String>> events = events(stack.id());
            Map<String, String> completed = events.get(0);
            assertEquals(stack.name(), completed.get("LogicalResourceId"), events.toString());
            assertEquals("UPDATE_ROLLBACK_COMPLETE", completed.get("ResourceStatus"), events.toString());
            assertEquals(FORCED, completed.get("ResourceStatusReason"), events.toString());
            Map<String, String> skipped = events.get(1);
            assertEquals("Stream", skipped.get("LogicalResourceId"), events.toString());
            assertEquals("UPDATE_COMPLETE", skipped.get("ResourceStatus"), events.toString());
            assertEquals(SKIPPED, skipped.get("ResourceStatusReason"), events.toString());

            getTemplate(stack.name()).then().statusCode(200).body(not(containsString(OUTSIDE_GROUP)));

            cfn("UpdateStack", stack.name())
                .formParam("Capabilities.member.1", "CAPABILITY_NAMED_IAM")
                .formParam("TemplateBody", template(stack, 14, false))
            .when()
                .post("/")
            .then()
                .statusCode(200);
            assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stack.name()).status());
        } finally {
            cleanUp(stack);
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static String badSkips(String list) {
        return "Value '" + list + "' at 'resourcesToSkip' failed to satisfy constraint: Member must satisfy"
                + " constraint: [Member must satisfy regular expression pattern: " + SKIP_PATTERN + "]";
    }

    /** AWS rejects a malformed request with ValidationError before it looks the stack up. */
    private static void assertValidationError(RequestSpecification request, String message) {
        String body = request.when().post("/").then().statusCode(400).extract().asString();
        assertEquals("ValidationError", XmlParser.extractFirst(body, "Code", null), body);
        assertEquals(message, XmlParser.extractFirst(body, "Message", null), body);
    }

    private record RollbackFailedStack(String name, String id, String streamName, String stableGroup,
                                       String outsideGroup) {
    }

    /**
     * Creates a stack, then updates it so the Kinesis stream changes and an added log group collides
     * with one created outside the stack. The update fails, the stream is not restored, and the
     * stack settles in UPDATE_ROLLBACK_FAILED with the stream UPDATE_FAILED.
     */
    private static RollbackFailedStack rollbackFailedStack(String prefix) {
        String suffix = Long.toString(System.nanoTime(), 36);
        String name = prefix + suffix;
        String streamName = prefix + suffix + "-stream";
        String outsideGroup = OUTSIDE_GROUP.replace("${Stream}", streamName);
        logs("CreateLogGroup", "{\"logGroupName\":\"" + outsideGroup + "\"}").then().statusCode(200);

        RollbackFailedStack stack = new RollbackFailedStack(name, null, streamName, "/" + prefix + suffix + "/stable",
                outsideGroup);
        String id = XmlParser.extractFirst(
                cfn("CreateStack", name)
                    .formParam("Capabilities.member.1", "CAPABILITY_NAMED_IAM")
                    .formParam("TemplateBody", template(stack, null, false))
                .when().post("/").then().statusCode(200).extract().asString(),
                "StackId", null);
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(name).status());

        cfn("UpdateStack", name)
            .formParam("Capabilities.member.1", "CAPABILITY_NAMED_IAM")
            .formParam("TemplateBody", template(stack, 7, true))
        .when()
            .post("/")
        .then()
            .statusCode(200);
        CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(name);
        assertEquals("UPDATE_ROLLBACK_FAILED", state.status(), state.reason());
        Map<String, String> statuses = resourceStatuses(name);
        assertEquals("UPDATE_FAILED", statuses.get("Stream"), statuses.toString());
        assertEquals("CREATE_COMPLETE", statuses.get("Stable"), statuses.toString());
        return new RollbackFailedStack(name, id, streamName, stack.stableGroup(), outsideGroup);
    }

    /**
     * {@code Stable} never changes. {@code Stream} keeps its records {@code revision} hours beyond the 24
     * of a new stream when {@code revision} is set, and {@code Dup}, which depends on it, claims the name of
     * the group made outside the stack.
     */
    private static String template(RollbackFailedStack stack, Integer revision, boolean collide) {
        int retention = revision == null ? 24 : 24 + revision;
        String dup = !collide ? "" : """
                ,
                "Dup": {
                  "Type": "AWS::Logs::LogGroup",
                  "DependsOn": "Stream",
                  "Properties": {"LogGroupName": {"Fn::Sub": "%s"}}
                }""".formatted(OUTSIDE_GROUP);
        return """
                {
                  "Resources": {
                    "Stable": {
                      "Type": "AWS::Logs::LogGroup",
                      "Properties": {"LogGroupName": "%s"}
                    },
                    "Stream": {
                      "Type": "AWS::Kinesis::Stream",
                      "Properties": {"Name": "%s", "RetentionPeriodHours": %d}
                    }%s
                  }
                }
                """.formatted(stack.stableGroup(), stack.streamName(), retention, dup);
    }

    /** AWS validates the skips after accepting the call, and reports a bad one as the failure. */
    private static void assertSkipFails(RollbackFailedStack stack, String skip, String reason) {
        cfn("ContinueUpdateRollback", stack.name())
            .formParam("ResourcesToSkip.member.1", skip)
        .when()
            .post("/")
        .then()
            .statusCode(200);
        CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stack.name());
        assertEquals("UPDATE_ROLLBACK_FAILED", state.status(), state.reason());
        assertEquals(reason, state.reason());

        List<Map<String, String>> events = events(stack.id());
        Map<String, String> failed = events.get(0);
        Map<String, String> started = events.get(1);
        assertEquals(stack.name(), failed.get("LogicalResourceId"), events.toString());
        assertEquals("UPDATE_ROLLBACK_FAILED", failed.get("ResourceStatus"), events.toString());
        assertEquals(reason, failed.get("ResourceStatusReason"), events.toString());
        assertEquals("UPDATE_ROLLBACK_IN_PROGRESS", started.get("ResourceStatus"), events.toString());
        assertEquals(USER_INITIATED, started.get("ResourceStatusReason"), events.toString());
    }

    private static void assertContinueRefused(String stackName) {
        cfn("ContinueUpdateRollback", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body(containsString("<Code>ValidationError</Code>"))
            .body(containsString(
                    "<Message>RollbackUpdatedStack cannot be called from current stack status</Message>"));
    }

    /** A text dashboard titled {@code title}, joined when {@code failing} by a resource that cannot provision. */
    private static String dashboardTemplate(String dashboardName, String title, boolean failing) {
        String fail = !failing ? "" : """
                ,
                "ZFail": {"Type": "AWS::CloudFormation::Stack", "DependsOn": "Dashboard", "Properties": {}}""";
        return """
                {
                  "Resources": {
                    "Dashboard": {
                      "Type": "AWS::CloudWatch::Dashboard",
                      "Properties": {
                        "DashboardName": "%s",
                        "DashboardBody": "{\\"widgets\\":[{\\"type\\":\\"text\\",\\"properties\\":{\\"markdown\\":\\"%s\\"}}]}"
                      }
                    }%s
                  }
                }
                """.formatted(dashboardName, title, fail);
    }

    private static String parameterizedAlarmTemplate(String stackName) {
        String later = CfnStackWaits.failingResourceAfter("Alarm")
                .replace("\"Later\": {", "\"Later\": {\"Condition\": \"FailUpdate\", ");
        return ROLLBACK_TEMPLATE.replace("Threshold\": %d", "Threshold\": %s")
                .formatted(stackName, "{\"Ref\": \"AlarmThreshold\"}", "", later)
                .replace("{\"Resources\":", """
                        {"Parameters": {"AlarmThreshold": {"Type": "Number", "Default": 10}},
                         "Conditions": {"FailUpdate": {"Fn::Equals": [{"Ref": "AlarmThreshold"}, "20"]}},
                         "Resources":""");
    }

    private static void updateAlarmAndAwaitFailedRollback(String stackName, String template, boolean parameterOnly) {
        RequestSpecification request = cfn("UpdateStack", stackName).formParam("TemplateBody", template);
        if (parameterOnly) {
            request.formParam("Parameters.member.1.ParameterKey", "AlarmThreshold")
                    .formParam("Parameters.member.1.ParameterValue", "20");
        }
        request.when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_FAILED");
        assertEquals("UPDATE_FAILED", resourceStatuses(stackName).get("Alarm"));
    }

    private static String alarmStatusReason(String stackName) {
        return cfn("DescribeStackResource", stackName).formParam("LogicalResourceId", "Alarm")
                .when().post("/").then().statusCode(200).extract()
                .path("DescribeStackResourceResponse.DescribeStackResourceResult.StackResourceDetail.ResourceStatusReason");
    }

    private static Map<String, String> resourceStatuses(String stackName) {
        String body = cfn("DescribeStackResources", stackName).when().post("/")
                .then().statusCode(200).extract().asString();
        return XmlParser.extractPairs(body, "StackResources", "LogicalResourceId", "ResourceStatus");
    }

    private static List<Map<String, String>> events(String stackId) {
        return XmlParser.extractGroups(
                cfn("DescribeStackEvents", stackId).when().post("/").then().statusCode(200).extract().asString(),
                "member");
    }

    private static Response getTemplate(String stackName) {
        return cfn("GetTemplate", stackName).when().post("/");
    }

    /** Best effort and unchecked, so a failed assertion above is not masked. */
    private static void cleanUp(RollbackFailedStack stack) {
        cfn("DeleteStack", stack.name()).when().post("/");
        logs("DeleteLogGroup", "{\"logGroupName\":\"" + stack.stableGroup() + "\"}");
        logs("DeleteLogGroup", "{\"logGroupName\":\"" + stack.outsideGroup() + "\"}");
    }

    private static Response logs(String target, String body) {
        return given()
            .config(RestAssured.config().encoderConfig(EncoderConfig.encoderConfig()
                    .encodeContentTypeAs("application/x-amz-json-1.1", ContentType.TEXT)))
            .header("X-Amz-Target", "Logs_20140328." + target)
            .contentType("application/x-amz-json-1.1")
            .body(body)
        .when()
            .post("/");
    }
}
