package io.floci.aws.services.batch;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BatchJobDefinitionSettingsTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private JsonNode json(String text) {
        return mapper.readTree(text);
    }

    private void assertRefused(Runnable call) {
        AwsException e = assertThrows(AwsException.class, call::run);
        assertEquals("ClientException", e.getErrorCode());
    }

    @Test
    void ecsPropertiesAreKeptAsTheNestedStructureTheRequestCarried() {
        Map<String, Object> ecs = BatchJobDefinitionSettings.ecsProperties(json(
                "{\"taskProperties\":[{\"executionRoleArn\":\"role\",\"containers\":"
                        + "[{\"name\":\"main\",\"image\":\"busybox\"}]}]}"));

        List<?> tasks = (List<?>) ecs.get("taskProperties");
        Map<?, ?> task = (Map<?, ?>) tasks.get(0);
        assertEquals("role", task.get("executionRoleArn"));
        Map<?, ?> container = (Map<?, ?>) ((List<?>) task.get("containers")).get(0);
        assertEquals("busybox", container.get("image"));
    }

    @Test
    void ecsPropertiesWithoutATaskOrWithAnImagelessContainerAreRefused() {
        assertRefused(() -> BatchJobDefinitionSettings.ecsProperties(json("{}")));
        assertRefused(() -> BatchJobDefinitionSettings.ecsProperties(json("{\"taskProperties\":[]}")));
        assertRefused(() -> BatchJobDefinitionSettings.ecsProperties(json("[]")));
        assertRefused(() -> BatchJobDefinitionSettings.ecsProperties(json(
                "{\"taskProperties\":[{\"containers\":[{\"name\":\"main\"}]}]}")));
        assertRefused(() -> BatchJobDefinitionSettings.ecsProperties(json(
                "{\"taskProperties\":[{\"containers\":[{\"image\":\" \"}]}]}")));
    }

    @Test
    void eksPropertiesNeedOnlyAnImagePerContainerWhenTheyListContainers() {
        Map<String, Object> eks = BatchJobDefinitionSettings.eksProperties(json(
                "{\"podProperties\":{\"containers\":[{\"image\":\"busybox\"}],"
                        + "\"initContainers\":[{\"image\":\"init\"}]}}"));
        assertEquals(1, eks.size());
        BatchJobDefinitionSettings.eksProperties(json("{}"));

        assertRefused(() -> BatchJobDefinitionSettings.eksProperties(json(
                "{\"podProperties\":{\"containers\":[{\"name\":\"main\"}]}}")));
        assertRefused(() -> BatchJobDefinitionSettings.eksProperties(json(
                "{\"podProperties\":{\"initContainers\":[{}]}}")));
        assertRefused(() -> BatchJobDefinitionSettings.eksProperties(json("{\"podProperties\":[]}")));
    }

    @Test
    void consumableResourcesKeepTheirNameAndQuantityAsANumber() {
        Map<String, Object> resources = BatchJobDefinitionSettings.consumableResourceProperties(json(
                "{\"consumableResourceList\":[{\"consumableResource\":\"licenses\",\"quantity\":\"3\"}]}"));

        Map<?, ?> entry = (Map<?, ?>) ((List<?>) resources.get("consumableResourceList")).get(0);
        assertEquals("licenses", entry.get("consumableResource"));
        assertEquals(3L, entry.get("quantity"));
    }

    @Test
    void consumableResourcesNeedAListAndEachNeedsANameAndAQuantity() {
        assertRefused(() -> BatchJobDefinitionSettings.consumableResourceProperties(json("{}")));
        assertRefused(() -> BatchJobDefinitionSettings.consumableResourceProperties(json(
                "{\"consumableResourceList\":[]}")));
        assertRefused(() -> BatchJobDefinitionSettings.consumableResourceProperties(json(
                "{\"consumableResourceList\":[{\"quantity\":1}]}")));
        assertRefused(() -> BatchJobDefinitionSettings.consumableResourceProperties(json(
                "{\"consumableResourceList\":[{\"consumableResource\":\"licenses\"}]}")));
        assertRefused(() -> BatchJobDefinitionSettings.consumableResourceProperties(json(
                "{\"consumableResourceList\":[{\"consumableResource\":\"licenses\",\"quantity\":\"many\"}]}")));
    }

    @Test
    void aSchedulingPriorityIsKeptWithinZeroAndNineThousandNineHundredNinetyNine() {
        assertNull(BatchJobDefinitionSettings.schedulingPriority(null));
        assertNull(BatchJobDefinitionSettings.schedulingPriority(json("null")));
        assertEquals(0, BatchJobDefinitionSettings.schedulingPriority(json("0")));
        assertEquals(9999, BatchJobDefinitionSettings.schedulingPriority(json("9999")));
        assertEquals(12, BatchJobDefinitionSettings.schedulingPriority(json("\"12\"")));

        assertRefused(() -> BatchJobDefinitionSettings.schedulingPriority(json("-1")));
        assertRefused(() -> BatchJobDefinitionSettings.schedulingPriority(json("10000")));
        assertRefused(() -> BatchJobDefinitionSettings.schedulingPriority(json("\"high\"")));
        assertRefused(() -> BatchJobDefinitionSettings.schedulingPriority(json("true")));
    }

    @Test
    void tagPropagationIsABooleanOrItsTextAndNothingElse() {
        assertNull(BatchJobDefinitionSettings.propagateTags(null));
        assertNull(BatchJobDefinitionSettings.propagateTags(json("null")));
        assertEquals(Boolean.TRUE, BatchJobDefinitionSettings.propagateTags(json("true")));
        assertEquals(Boolean.FALSE, BatchJobDefinitionSettings.propagateTags(json("false")));
        assertEquals(Boolean.TRUE, BatchJobDefinitionSettings.propagateTags(json("\"true\"")));
        assertEquals(Boolean.FALSE, BatchJobDefinitionSettings.propagateTags(json("\" false \"")));

        assertRefused(() -> BatchJobDefinitionSettings.propagateTags(json("1")));
        assertRefused(() -> BatchJobDefinitionSettings.propagateTags(json("\"yes\"")));
    }
}
