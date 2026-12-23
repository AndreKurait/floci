package io.floci.aws.services.glue.model;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DynamoDBTargetTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final JsonNode SENT = MAPPER.readTree("""
            {"Path": "events", "scanAll": false, "scanRate": 0.5}""");

    @Test
    void theScanSettingsHaveTheNamesOfTheApi() {
        assertEquals(SENT, answered(SENT));
    }

    @Test
    void theNamesOfATemplateAndOfFormerStateAreRead() {
        assertEquals(SENT, answered(MAPPER.readTree("""
                {"Path": "events", "ScanAll": false, "ScanRate": 0.5}""")));
    }

    private static JsonNode answered(JsonNode target) {
        return MAPPER.valueToTree(MAPPER.treeToValue(target, DynamoDBTarget.class));
    }
}
