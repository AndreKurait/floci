package io.floci.aws.services.appconfig;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.http.apache.ApacheHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appconfig.AppConfigClient;
import software.amazon.awssdk.services.appconfig.model.GetEnvironmentResponse;
import software.amazon.awssdk.services.appconfig.model.UpdateDeploymentStrategyRequest;
import software.amazon.awssdk.services.appconfig.model.UpdateEnvironmentRequest;
import software.amazon.awssdk.services.appconfig.model.UpdateEnvironmentResponse;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.function.Consumer;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class AppConfigNativeUpdateSdkIntegrationTest extends AppConfigNativeUpdateFixture {

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "cn-north-1"})
    void partialPatchesHaveStoredNativeReadbacksAndPreserveSiblings(String region) {
        openClients(Region.of(region));
        createPairs();
        ObjectNode expected = environment(environment);
        ObjectNode other = environment(sibling);
        assertPatched(expected.put("Name", "renamed"), patch -> patch.name("renamed"));
        expected.put("Description", "").putArray("Monitors");
        assertPatched(expected, patch -> patch.description("").monitors(List.of()));
        assertEquals(other, environment(sibling));
        assertAwsError("BadRequestException", 400, () -> client.updateEnvironment(request -> request
                .applicationId(application).environmentId(environment).name("").description("must-not-store")));
        assertEquals(expected, environment(environment));

        ObjectNode growth = strategy(gradual);
        ObjectNode otherStrategy = strategy(otherGradual);
        assertEquals(10, growth.path("DeploymentDurationInMinutes").asInt());
        assertEquals(2, growth.path("FinalBakeTimeInMinutes").asInt());
        assertStrategyPatched(growth.put("GrowthFactor", 40.0), patch -> patch.growthFactor(40f));
        assertStrategyPatched(growth.put("Description", "").put("FinalBakeTimeInMinutes", 0),
                patch -> patch.description("").finalBakeTimeInMinutes(0));
        assertEquals(otherStrategy, strategy(otherGradual));
        assertAwsError("BadRequestException", 400, () -> client.updateDeploymentStrategy(request -> request
                .deploymentStrategyId(gradual).growthFactor(101f).description("must-not-store")));
        assertEquals(growth, strategy(gradual));
        assertEquals(0, client.listDeploymentStrategies(request -> { }).items().stream().filter(row -> row.id().equals(gradual))
                .findFirst().orElseThrow().finalBakeTimeInMinutes());
    }

    @Test
    void environmentResponsesKeepDeploymentStateAfterTheMonitorIsDeleted() {
        createPairs();
        createVersion(profile, null, LABELED);
        client.startDeployment(request -> request.applicationId(application).environmentId(environment)
                .configurationProfileId(profile).configurationVersion("1").deploymentStrategyId(gradual));
        assertEquals("Deploying", update(patch -> patch.description("deploying")).stateAsString());
        metrics.deleteAlarms(request -> request.alarmNames(alarm));

        GetEnvironmentResponse before = client.getEnvironment(request -> request.applicationId(application)
                .environmentId(environment));
        assertEquals("Deploying", before.stateAsString());
        assertEquals("Deploying", client.listEnvironments(request -> request.applicationId(application)).items().stream()
                .filter(value -> environment.equals(value.id())).findFirst().orElseThrow().stateAsString());
        UpdateEnvironmentResponse updated = update(patch -> patch.name("renamed"));
        assertEquals("Deploying", updated.stateAsString());
        assertEquals("deploying", updated.description());
        assertEquals(before.monitors(), updated.monitors());
        assertEquals(wire.lastResponse(), environment(environment));
        assertEquals("ReadyForDeployment", environment(sibling).path("State").asString());
    }

    @Test
    void wrongParentForeignScopeAndPredefinedStrategyRefusalsLeaveOwnedStateIntact() {
        createPairs();
        ObjectNode before = environment(environment);
        String otherApplication = client.createApplication(request -> request.name(marker + "-other")).id();
        assertNotFound(() -> client.updateEnvironment(request -> request.applicationId(otherApplication)
                .environmentId(environment).description("no")));
        try (AppConfigClient foreign = AwsTestClients.create(AppConfigClient.builder(), "741686000094",
                Region.US_EAST_1, ApacheHttpClient.builder());
             AppConfigClient west = AwsTestClients.create(AppConfigClient.builder(), account.id(),
                     Region.US_WEST_2, ApacheHttpClient.builder())) {
            for (AppConfigClient caller : List.of(foreign, west)) {
                assertNotFound(() -> caller.updateEnvironment(request -> request.applicationId(application)
                        .environmentId(environment).description("no")));
                assertNotFound(() -> caller.updateDeploymentStrategy(request -> request
                        .deploymentStrategyId(gradual).growthFactor(50f)));
            }
        }
        assertAwsError("BadRequestException", 400, () -> client.updateDeploymentStrategy(request -> request
                .deploymentStrategyId("AppConfig.AllAtOnce").growthFactor(20f)));
        assertEquals(before, environment(environment));
        assertEquals(20.0, strategy(gradual).path("GrowthFactor").asDouble());
    }

    private ObjectNode environment(String id) {
        client.getEnvironment(request -> request.applicationId(application).environmentId(id));
        return (ObjectNode) wire.lastResponse();
    }

    private ObjectNode strategy(String id) {
        client.getDeploymentStrategy(request -> request.deploymentStrategyId(id));
        return (ObjectNode) wire.lastResponse();
    }

    private UpdateEnvironmentResponse update(Consumer<UpdateEnvironmentRequest.Builder> patch) {
        return client.updateEnvironment(request -> patch.accept(
                request.applicationId(application).environmentId(environment)));
    }

    /** The update answers {@code expected}, and so does a later read. */
    private void assertPatched(ObjectNode expected, Consumer<UpdateEnvironmentRequest.Builder> patch) {
        update(patch);
        assertEquals(expected, wire.lastResponse());
        assertEquals(expected, environment(environment));
    }

    private void assertStrategyPatched(ObjectNode expected, Consumer<UpdateDeploymentStrategyRequest.Builder> patch) {
        client.updateDeploymentStrategy(request -> patch.accept(request.deploymentStrategyId(gradual)));
        assertEquals(expected, wire.lastResponse());
        assertEquals(expected, strategy(gradual));
    }

    private static void assertNotFound(Executable call) {
        assertAwsError("ResourceNotFoundException", 404, call);
    }
}
