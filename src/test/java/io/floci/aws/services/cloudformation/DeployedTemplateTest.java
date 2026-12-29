package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;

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

    /** What {@code Fn::Base64} encodes has its reference resolved first, so the function has to stay for that. */
    @Test
    void aReferenceThatIsEncodedStaysOneToResolve() {
        ObjectNode definitions = ComparedTemplate.definitions(json("""
                {"Resources": {"Other": {"Type": "AWS::SQS::Queue"}, "One": {"Type": "AWS::SNS::Topic", "Properties": {
                  "Text": {"Fn::Base64": {"Ref": "Stage"}},
                  "Encoded": {"Fn::Base64": {"Fn::Sub": "{{resolve:ssm:/a}} ${Stage}"}},
                  "Joined": {"Fn::Join": [",", [{"Ref": "Stage"}, {"Fn::Base64": "{{resolve:ssm:/a}}"}]]},
                  "Reading": {"Fn::Base64": {"Fn::Sub": "{{resolve:ssm:/a}} ${Stage} ${Other}"}}}}}}"""),
                JacksonConfig.jsonMapper(), engine(Map.of("Stage", "prod"), Map.of()), Map.of());

        assertEquals(properties("{\"Fn::Base64\": {\"Fn::Sub\": \"{{resolve:ssm:/a}} prod ${Other}\"}}"),
                definitions.path("One").path("Properties"));
        assertEquals(properties("{\"Fn::Base64\": \"{{resolve:ssm:/a}} prod before\"}"),
                DeployedTemplate.of(json("{}"), definitions, definitions, Map.of("One", false),
                        engine(Map.of(), Map.of("Other", "before")), engine(Map.of(), Map.of("Other", "after")))
                        .path("Resources").path("One").path("Properties"));
    }

    private static JsonNode properties(String reading) {
        return json("""
                {"Text": "cHJvZA==", "Encoded": {"Fn::Base64": "{{resolve:ssm:/a}} prod"},
                 "Joined": {"Fn::Join": [",", ["prod", {"Fn::Base64": "{{resolve:ssm:/a}}"}]]},
                 "Reading": %s}""".formatted(reading));
    }

    private static CloudFormationTemplateEngine engine(Map<String, String> parameters,
                                                       Map<String, String> physicalIds) {
        return new CloudFormationTemplateEngine("000000000000", "us-east-1", "stack", "stack-id", parameters,
                physicalIds, Map.of(), Map.of(), Map.of(), JacksonConfig.jsonMapper(), name -> null);
    }

    private static JsonNode json(String text) {
        return JacksonConfig.jsonMapper().readTree(text);
    }
}
