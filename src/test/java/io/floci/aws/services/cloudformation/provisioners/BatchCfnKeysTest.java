package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BatchCfnKeysTest {

    private JsonNode json(String text) {
        return JacksonConfig.jsonMapper().readTree(text);
    }

    @Test
    void aSingleLeadingCapitalIsLowered() {
        assertEquals("vcpus", BatchCfnKeys.camelCase("Vcpus"));
        assertEquals("image", BatchCfnKeys.camelCase("Image"));
        assertEquals("taskProperties", BatchCfnKeys.camelCase("TaskProperties"));
    }

    @Test
    void aLeadingRunOfCapitalsIsLoweredUpToTheWordThatFollows() {
        assertEquals("efsVolumeConfiguration", BatchCfnKeys.camelCase("EFSVolumeConfiguration"));
        assertEquals("iam", BatchCfnKeys.camelCase("IAM"));
        assertEquals("iam", BatchCfnKeys.camelCase("Iam"));
    }

    @Test
    void theOneMemberWhoseApiNameIsIrregularKeepsItsApiSpelling() {
        assertEquals("s3filesVolumeConfiguration", BatchCfnKeys.camelCase("S3FilesVolumeConfiguration"));
    }

    @Test
    void aNameAlreadyInCamelCaseIsLeftAlone() {
        assertEquals("podProperties", BatchCfnKeys.camelCase("podProperties"));
        assertEquals("", BatchCfnKeys.camelCase(""));
    }

    @Test
    void nestedMembersAreConvertedThroughObjectsAndLists() {
        JsonNode converted = BatchCfnKeys.camelCased(json(
                "{\"TaskProperties\":[{\"Containers\":[{\"Image\":\"busybox\","
                        + "\"MountPoints\":[{\"ContainerPath\":\"/data\"}]}]}]}"));

        JsonNode container = converted.path("taskProperties").path(0).path("containers").path(0);
        assertEquals("busybox", container.path("image").stringValue());
        assertEquals("/data", container.path("mountPoints").path(0).path("containerPath").stringValue());
    }

    @Test
    void keysUnderTheMapsAnAuthorNamesAreKeptAsWritten() {
        JsonNode converted = BatchCfnKeys.camelCased(json(
                "{\"Metadata\":{\"Labels\":{\"Team\":\"ml\"},\"Annotations\":{\"Owner\":\"me\"}},"
                        + "\"Resources\":{\"Limits\":{\"cpu\":\"1\"},\"Requests\":{\"Memory\":\"1Gi\"}},"
                        + "\"LogConfiguration\":{\"LogDriver\":\"awslogs\",\"Options\":{\"Awslogs-Group\":\"g\"}},"
                        + "\"Parameters\":{\"InputKey\":\"v\"}}"));

        assertEquals("ml", converted.path("metadata").path("labels").path("Team").stringValue());
        assertEquals("me", converted.path("metadata").path("annotations").path("Owner").stringValue());
        assertEquals("1", converted.path("resources").path("limits").path("cpu").stringValue());
        assertEquals("1Gi", converted.path("resources").path("requests").path("Memory").stringValue());
        assertEquals("awslogs", converted.path("logConfiguration").path("logDriver").stringValue());
        assertEquals("g", converted.path("logConfiguration").path("options").path("Awslogs-Group").stringValue());
        assertEquals("v", converted.path("parameters").path("InputKey").stringValue());
    }

    @Test
    void scalarsPassThroughAsTheyAre() {
        JsonNode converted = BatchCfnKeys.camelCased(json("{\"Quantity\":3,\"Essential\":true,\"Name\":null}"));

        assertEquals(3, converted.path("quantity").intValue());
        assertTrue(converted.path("essential").booleanValue());
        assertTrue(converted.path("name").isNull());
    }
}
