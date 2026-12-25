package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What an update finds of the failed ones before it that were not undone. */
class DeployedTemplateTest {

    @Test
    void whatFailedUpdatesLeftCountsBesideThePreviousProperties() {
        JsonNode previous = json("""
                {"Name": "a", "Tags": [{"Key": "team", "Value": "blue"}], "Zones": ["1"],
                 "Role": {"Ref": "Before"}}""");
        JsonNode left = json("""
                {"Name": "b", "Tags": [{"Key": "team", "Value": "red"}, {"Key": "cost", "Value": "7"}],
                 "Zones": ["1", "2"], "Role": {"Ref": "After"}, "Encryption": {"Algorithm": "aws:kms"}}""");

        JsonNode both = DeployedTemplate.withLeft(previous, left);

        assertEquals(json("""
                {"Name": "a", "Tags": [{"Key": "team", "Value": "blue"}, {"Key": "cost", "Value": "7"}],
                 "Zones": ["1", "2"], "Role": {"Ref": "Before"}, "Encryption": {"Algorithm": "aws:kms"}}"""), both);
        assertEquals(left, DeployedTemplate.withLeft(null, left));
        assertEquals(previous, DeployedTemplate.withLeft(previous, json("{}").path("none")));
    }

    private static JsonNode json(String text) {
        return JacksonConfig.jsonMapper().readTree(text);
    }
}
