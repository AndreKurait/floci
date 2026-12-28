package io.floci.aws.services.batch;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/** The EFS volumes that RegisterJobDefinition takes, for a container and for the nodes of a multi-node job. */
class BatchEfsVolumesTest {

    private static final String REGION = "us-east-1";
    private static final String ROLE = "\"jobRoleArn\":\"arn:aws:iam::000000000000:role/job\",";

    private BatchService batch;

    @BeforeEach
    void open() {
        batch = new BatchService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new RegionResolver(REGION, "000000000000"),
                mock(EmulatorConfig.class), JacksonConfig.jsonMapper(), mock(BatchDockerRunner.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"fileSystemId\":\"fs-1\"}",
            "{\"fileSystemId\":\"fs-1\",\"rootDirectory\":\"/data\",\"transitEncryption\":\"DISABLED\"}",
            "{\"fileSystemId\":\"fs-1\",\"rootDirectory\":\"/\",\"transitEncryption\":\"ENABLED\","
                    + "\"transitEncryptionPort\":2999,\"authorizationConfig\":{\"accessPointId\":\"fsap-1\","
                    + "\"iam\":\"ENABLED\"}}",
            "{\"fileSystemId\":\"fs-1\",\"authorizationConfig\":{\"iam\":\"DISABLED\"}}"})
    void aVolumeAsThePageHasItIsStored(String efs) {
        String definition = register(container(ROLE, efs)).path("jobDefinitionArn").asString();

        JsonNode stored = batch.describeJobDefinitions(json("{\"jobDefinitions\":[\"" + definition + "\"]}"))
                .path("jobDefinitions").path(0);
        assertEquals(json(efs), stored.path("containerProperties").path("volumes").path(0)
                .path("efsVolumeConfiguration"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            "\"fs-1\"",
            "{\"fileSystemId\":\"fs-1\",\"authorizationConfig\":{\"accessPointId\":\"fsap-1\"}}",
            "{\"fileSystemId\":\"fs-1\",\"transitEncryption\":\"DISABLED\","
                    + "\"authorizationConfig\":{\"iam\":\"ENABLED\"}}",
            "{\"fileSystemId\":\"fs-1\",\"transitEncryption\":\"ENABLED\","
                    + "\"authorizationConfig\":{\"iam\":\"ENABLED\"}}",
            "{\"fileSystemId\":\"fs-1\",\"rootDirectory\":\"/data\",\"transitEncryption\":\"ENABLED\","
                    + "\"authorizationConfig\":{\"accessPointId\":\"fsap-1\"}}"})
    void aVolumeAgainstThePageIsRefused(String efs) {
        String container = container("", efs);
        for (String definition : List.of(container, "\"type\":\"multinode\",\"nodeProperties\":{\"numNodes\":1,"
                + "\"mainNode\":0,\"nodeRangeProperties\":[{\"targetNodes\":\"0:0\",\"container\":"
                + container.substring(container.indexOf('{')) + "}]}")) {
            AwsException refused = assertThrows(AwsException.class, () -> register(definition));
            assertEquals("ClientException", refused.getErrorCode());
        }
    }

    private static String container(String role, String efs) {
        return "\"type\":\"container\",\"containerProperties\":{" + role + "\"image\":\"job:latest\","
                + "\"volumes\":[{\"name\":\"files\",\"efsVolumeConfiguration\":" + efs + "}]}";
    }

    private JsonNode register(String members) {
        return batch.registerJobDefinition(json("{\"jobDefinitionName\":\"job\"," + members + "}"), REGION);
    }

    private static JsonNode json(String text) {
        return JacksonConfig.jsonMapper().readTree(text);
    }
}
