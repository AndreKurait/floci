package io.floci.aws.services.batch;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BatchComputeEnvironmentSettingsTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private JsonNode json(String text) {
        return mapper.readTree(text);
    }

    private void assertRefused(Runnable call) {
        AwsException e = assertThrows(AwsException.class, call::run);
        assertEquals("ClientException", e.getErrorCode());
    }

    @Test
    void aContextIsAStringOrAbsent() {
        assertNull(BatchComputeEnvironmentSettings.context(null));
        assertNull(BatchComputeEnvironmentSettings.context(json("null")));
        assertEquals("team-a", BatchComputeEnvironmentSettings.context(json("\"team-a\"")));

        assertRefused(() -> BatchComputeEnvironmentSettings.context(json("5")));
        assertRefused(() -> BatchComputeEnvironmentSettings.context(json("{}")));
    }

    @Test
    void unmanagedvCpusIsANonNegativeIntegerOrAbsent() {
        assertNull(BatchComputeEnvironmentSettings.unmanagedvCpus(null));
        assertEquals(0, BatchComputeEnvironmentSettings.unmanagedvCpus(json("0")));
        assertEquals(16, BatchComputeEnvironmentSettings.unmanagedvCpus(json("\"16\"")));

        assertRefused(() -> BatchComputeEnvironmentSettings.unmanagedvCpus(json("-1")));
        assertRefused(() -> BatchComputeEnvironmentSettings.unmanagedvCpus(json("\"many\"")));
        assertRefused(() -> BatchComputeEnvironmentSettings.unmanagedvCpus(json("true")));
    }

    @Test
    void ecsSettingsTakeOneOfTheThreeContainerInsightsModes() {
        assertEquals("ENHANCED", BatchComputeEnvironmentSettings
                .ecsSettings(json("{\"containerInsights\":\"ENHANCED\"}")).get("containerInsights"));
        assertEquals(Map.of(), BatchComputeEnvironmentSettings.ecsSettings(json("{}")));

        assertRefused(() -> BatchComputeEnvironmentSettings.ecsSettings(json("{\"containerInsights\":\"ON\"}")));
        assertRefused(() -> BatchComputeEnvironmentSettings.ecsSettings(json("[]")));
    }

    @Test
    void anEksConfigurationNeedsItsClusterAndNamespaceAndChecksItsAccessEntry() {
        Map<String, Object> eks = BatchComputeEnvironmentSettings.eksConfiguration(json(
                "{\"eksClusterArn\":\"arn\",\"kubernetesNamespace\":\"batch\","
                        + "\"accessEntry\":{\"desiredState\":\"DISABLED\"}}"));

        assertEquals("arn", eks.get("eksClusterArn"));
        assertEquals("batch", eks.get("kubernetesNamespace"));
        assertEquals(Map.of("desiredState", "DISABLED"), eks.get("accessEntry"));

        assertRefused(() -> BatchComputeEnvironmentSettings.eksConfiguration(json(
                "{\"kubernetesNamespace\":\"batch\"}")));
        assertRefused(() -> BatchComputeEnvironmentSettings.eksConfiguration(json(
                "{\"eksClusterArn\":\"arn\",\"kubernetesNamespace\":\" \"}")));
        assertRefused(() -> BatchComputeEnvironmentSettings.eksConfiguration(json(
                "{\"eksClusterArn\":\"arn\",\"kubernetesNamespace\":\"batch\","
                        + "\"accessEntry\":{\"desiredState\":\"SOMETIMES\"}}")));
    }

    @Test
    void anUpdateReadsOnlyTheAccessEntryOfAnEksConfiguration() {
        BatchComputeEnvironmentSettings.requireUpdatableEksConfiguration(json("{}"));
        assertEquals(Map.of("desiredState", "ENABLED"), BatchComputeEnvironmentSettings.accessEntry(json(
                "{\"accessEntry\":{\"desiredState\":\"ENABLED\"}}")));
        assertNull(BatchComputeEnvironmentSettings.accessEntry(json("{\"eksClusterArn\":\"arn\"}")));

        assertRefused(() -> BatchComputeEnvironmentSettings.requireUpdatableEksConfiguration(json("[]")));
        assertRefused(() -> BatchComputeEnvironmentSettings.requireUpdatableEksConfiguration(json(
                "{\"accessEntry\":{\"desiredState\":\"x\"}}")));
    }

    @Test
    void anUpdatePolicyKeepsItsFlagAndItsTimeoutWithinOneAndThreeHundredSixtyMinutes() {
        Map<String, Object> policy = BatchComputeEnvironmentSettings.updatePolicy(json(
                "{\"terminateJobsOnUpdate\":\"true\",\"jobExecutionTimeoutMinutes\":\"45\"}"));

        assertEquals(Boolean.TRUE, policy.get("terminateJobsOnUpdate"));
        assertEquals(45L, policy.get("jobExecutionTimeoutMinutes"));
        assertEquals(1L, BatchComputeEnvironmentSettings
                .updatePolicy(json("{\"jobExecutionTimeoutMinutes\":1}")).get("jobExecutionTimeoutMinutes"));
        assertEquals(360L, BatchComputeEnvironmentSettings
                .updatePolicy(json("{\"jobExecutionTimeoutMinutes\":360}")).get("jobExecutionTimeoutMinutes"));

        assertRefused(() -> BatchComputeEnvironmentSettings.updatePolicy(json("{\"jobExecutionTimeoutMinutes\":0}")));
        assertRefused(() -> BatchComputeEnvironmentSettings.updatePolicy(json("{\"jobExecutionTimeoutMinutes\":361}")));
        assertRefused(() -> BatchComputeEnvironmentSettings.updatePolicy(json("{\"terminateJobsOnUpdate\":1}")));
        assertRefused(() -> BatchComputeEnvironmentSettings.updatePolicy(json("true")));
    }
}
