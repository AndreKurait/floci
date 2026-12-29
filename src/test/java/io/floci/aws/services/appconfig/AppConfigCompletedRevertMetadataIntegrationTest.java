package io.floci.aws.services.appconfig;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.awscore.AwsResponse;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.appconfig.model.AppConfigException;
import software.amazon.awssdk.services.appconfig.model.DeploymentEvent;
import software.amazon.awssdk.services.appconfig.model.DeploymentSummary;
import software.amazon.awssdk.services.appconfig.model.GetConfigurationResponse;
import software.amazon.awssdk.services.appconfig.model.GetDeploymentResponse;
import software.amazon.awssdk.services.appconfig.model.StopDeploymentResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@QuarkusTest
@Timeout(60)
class AppConfigCompletedRevertMetadataIntegrationTest extends AppConfigOwnedApplicationFixture {
    private static final Outcome REFUSED = new Outcome(400, "BadRequestException");

    @BeforeEach
    void createVersionedApplication() {
        createApplication(false);
        createBinaryVersion(profile, "baseline");
        createBinaryVersion(profile, "candidate");
        createBinaryVersion(independent, "independent");
        start(independent, "1");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void completedRevertRetainsTimestampsAndPrependsTheUserEvent(boolean hasPrevious) {
        if (hasPrevious) {
            start("1");
        }
        int selected = start("2").deploymentNumber();
        GetDeploymentResponse completed = getDeployment(selected);
        List<DeploymentSummary> summaries = deployments();
        Map<String, AwsResponse> before = unaffected(selected);
        Active independentBefore = active(independent);

        Instant lowerBound = Instant.now();
        StopDeploymentResponse direct = stop(selected, true);
        Instant upperBound = Instant.now();
        JsonNode directBody = withoutActionInvocations();
        GetDeploymentResponse fetched = getDeployment(selected);
        assertEquals(directBody, withoutActionInvocations());

        assertEquals(202, direct.sdkHttpResponse().statusCode());
        assertEquals("REVERTED", direct.stateAsString());
        assertEquals(0.0f, direct.percentageComplete());
        assertEquals(completed.startedAt(), direct.startedAt());
        assertEquals(completed.completedAt(), direct.completedAt());
        assertEquals(completed.startedAt(), fetched.startedAt());
        assertEquals(completed.completedAt(), fetched.completedAt());
        List<DeploymentEvent> expected = new ArrayList<>(completed.eventLog());
        expected.addFirst(DeploymentEvent.builder().eventType("REVERT_COMPLETED")
                .description("Deployment reverted by user request").triggeredBy("USER").build());
        assertEquals(untimed(expected), untimed(direct.eventLog()));
        Instant reverted = direct.eventLog().getFirst().occurredAt();
        assertFalse(reverted.isBefore(lowerBound) || reverted.isAfter(upperBound));

        List<DeploymentSummary> after = deployments();
        assertEquals(summaries.size(), after.size());
        for (int i = 0; i < summaries.size(); i++) {
            DeploymentSummary summary = summaries.get(i);
            if (summary.deploymentNumber() == selected) {
                assertEquals(summary.startedAt(), after.get(i).startedAt());
                assertEquals(summary.completedAt(), after.get(i).completedAt());
            } else {
                assertEquals(summary, after.get(i));
            }
        }
        assertEquals(before, unaffected(selected));
        assertEquals(hasPrevious ? new Active(200, "1", "application/octet-stream", content("baseline"))
                : new Active(400, "BadRequestException", null, null), active(profile));
        assertEquals(independentBefore, active(independent));
    }

    @Test
    void completedWithoutAllowRevertAndRepeatedRevertRefuseWithoutChangingWholeState() {
        start("1");
        int selected = start("2").deploymentNumber();
        assertRefused(selected, false);
        stop(selected, true);
        assertRefused(selected, true);
    }

    private void createBinaryVersion(String selected, String value) {
        client.createHostedConfigurationVersion(request -> request.applicationId(application)
                .configurationProfileId(selected).contentType("application/octet-stream").content(content(value)));
    }

    private static SdkBytes content(String value) {
        return SdkBytes.fromUtf8String("\u0000" + value + " caf\u00e9 \u03bb\u00ff");
    }

    private void assertRefused(int number, boolean allowRevert) {
        Map<String, AwsResponse> before = snapshot();
        List<Active> served = List.of(active(profile), active(independent));
        assertEquals(REFUSED, attempt(() -> stop(number, allowRevert)));
        assertEquals(before, snapshot());
        assertEquals(served, List.of(active(profile), active(independent)));
    }

    private StopDeploymentResponse stop(int number, boolean allowRevert) {
        return client.stopDeployment(request -> request.applicationId(application).environmentId(environment)
                .deploymentNumber(number).allowRevert(allowRevert));
    }

    private List<DeploymentSummary> deployments() {
        return client.listDeployments(request -> request.applicationId(application).environmentId(environment)).items();
    }

    /** What a revert of the deployment {@code number} leaves as it is. */
    private Map<String, AwsResponse> unaffected(int number) {
        return snapshotWithout("deployments", "deployment/" + number, "environment", "environments");
    }

    private static List<DeploymentEvent> untimed(List<DeploymentEvent> events) {
        return events.stream().map(event -> event.toBuilder().occurredAt(null).build()).toList();
    }

    /** The last answer as it came, without a member that only one of the two operations gives. */
    private JsonNode withoutActionInvocations() {
        ObjectNode deployment = (ObjectNode) wire.lastResponse();
        for (JsonNode event : deployment.path("EventLog")) {
            ((ObjectNode) event).remove("ActionInvocations");
        }
        return deployment;
    }

    /** What the environment serves of {@code selected}, or the refusal's status and code. */
    private Active active(String selected) {
        try {
            GetConfigurationResponse response = client.getConfiguration(request -> request.application(application)
                    .environment(environment).configuration(selected).clientId("completed-revert-client"));
            return new Active(response.sdkHttpResponse().statusCode(), response.configurationVersion(),
                    response.contentType(), response.content());
        } catch (AppConfigException error) {
            return new Active(error.statusCode(), error.awsErrorDetails().errorCode(), null, null);
        }
    }

    private record Active(int status, String versionOrCode, String contentType, SdkBytes content) {}
}
