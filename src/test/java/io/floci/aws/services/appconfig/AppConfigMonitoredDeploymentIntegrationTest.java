package io.floci.aws.services.appconfig;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.awscore.AwsResponse;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appconfig.model.DeploymentEvent;
import software.amazon.awssdk.services.appconfig.model.GetDeploymentResponse;
import software.amazon.awssdk.services.appconfig.model.StartDeploymentResponse;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An alarm of the environment restores the configuration that was deployed before. */
@QuarkusTest
class AppConfigMonitoredDeploymentIntegrationTest extends AppConfigMonitorFixture {
    private String alarmArn;

    @ParameterizedTest
    @ValueSource(strings = {"LINEAR", "EXPONENTIAL"})
    void nonzeroDurationStartsDeploymentBeforeTheBakeWindow(String growth) {
        prepare();
        StartDeploymentResponse started = deployCandidate(client, createStrategy(1, 1, growth, 20f));
        assertAll(
                () -> assertEquals("DEPLOYING", started.stateAsString()),
                () -> assertEquals(0f, started.percentageComplete()),
                () -> assertEquals(1, started.deploymentDurationInMinutes()),
                () -> assertEquals(1, started.finalBakeTimeInMinutes()),
                () -> assertEquals(growth, started.growthTypeAsString()));
    }

    @ParameterizedTest
    @CsvSource({
            "us-east-1,ALARM",
            "us-west-2,INSUFFICIENT_DATA",
            "us-gov-west-1,ALARM",
            "cn-north-1,INSUFFICIENT_DATA"
    })
    void enabledAlarmRestoresConfigurationWithoutDeploymentReads(String region, String alarmState) {
        openClients(Region.of(region));
        prepare();
        StartDeploymentResponse started = deployCandidate(client, createBakingStrategy());
        assertEquals("BAKING", started.stateAsString());
        assertEquals(CANDIDATE, content());
        setAlarm(alarmState);

        await().atMost(Duration.ofSeconds(8)).pollInterval(Duration.ofMillis(250))
                .untilAsserted(() -> assertEquals(ORIGINAL, content()));

        GetDeploymentResponse rolledBack = getDeployment(started.deploymentNumber());
        List<DeploymentEvent> events = rolledBack.eventLog().stream()
                .filter(event -> event.eventTypeAsString().startsWith("ROLLBACK_")).toList();
        assertAll(
                () -> assertEquals("ROLLED_BACK", rolledBack.stateAsString()),
                () -> assertEquals(0f, rolledBack.percentageComplete()),
                () -> assertNotNull(rolledBack.completedAt()),
                () -> assertEquals("1", active().configurationVersion()),
                () -> assertEquals(List.of("ROLLBACK_COMPLETED", "ROLLBACK_STARTED"),
                        events.stream().map(DeploymentEvent::eventTypeAsString).toList()),
                () -> assertTrue(events.stream().allMatch(event ->
                        "CLOUDWATCH_ALARM".equals(event.triggeredByAsString())
                                && event.description().contains(alarmArn)
                                && event.description().contains(alarmState)), events.toString()));
    }

    @Test
    void disabledAlarmActionsPreserveTheCandidate() {
        prepare();
        StartDeploymentResponse started = deployCandidate(client, createBakingStrategy());
        putAlarm(alarm, false);
        setAlarm("ALARM");
        assertCandidateStays();
        assertEquals("BAKING", getDeployment(started.deploymentNumber()).stateAsString());
    }

    @Test
    void completedDeploymentDoesNotResumeAlarmMonitoring() {
        prepare();
        StartDeploymentResponse completed = deployCandidate(client, strategy);
        assertEquals("COMPLETE", completed.stateAsString());
        setAlarm("ALARM");
        assertCandidateStays();
        assertEquals("COMPLETE", getDeployment(completed.deploymentNumber()).stateAsString());
    }

    @Test
    void missingMonitorRefusesStartBeforeChangingDeploymentsOrActiveContent() {
        prepare();
        String baking = createBakingStrategy();
        metrics.deleteAlarms(request -> request.alarmNames(alarm));
        Map<String, AwsResponse> before = snapshot();
        assertEquals(new Outcome(400, "BadRequestException"), attempt(() -> deployCandidate(client, baking)));
        assertEquals(before, snapshot());
        assertEquals(ORIGINAL, content());
    }

    @Test
    void explicitStopStillRestoresContentWhenTheMonitorDisappears() {
        prepare();
        StartDeploymentResponse started = deployCandidate(client, createBakingStrategy());
        metrics.deleteAlarms(request -> request.alarmNames(alarm));
        assertEquals("ROLLED_BACK", client.stopDeployment(request -> request.applicationId(application)
                .environmentId(environment).deploymentNumber(started.deploymentNumber()).allowRevert(true))
                .stateAsString());
        assertEquals(ORIGINAL, content());
    }

    private void prepare() {
        createMonitorRole();
        alarmArn = watch(alarm);
        deployOriginal();
    }

    private void assertCandidateStays() {
        await().during(Duration.ofMillis(1250)).atMost(Duration.ofSeconds(4)).pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> assertEquals(CANDIDATE, content()));
    }
}
