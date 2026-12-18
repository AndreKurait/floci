package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestShapeModel;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/** The conversion of template values to their schema's types, as it is made before an update is compared. */
class CfnPropertyCoercionTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static final RequestShapeModel MODEL = RequestShapeModel.parse(json("""
            {
              "operations": {"AWS::Test::Thing": "AWS::Test::Thing"},
              "shapes": {
                "AWS::Test::Thing": {"type": "structure", "members": {
                  "Count": "Integer", "Enabled": "Boolean", "Name": "String", "Ratio": "Double", "Free": "Json",
                  "Nested": "AWS::Test::Thing/Nested", "Items": "AWS::Test::Thing.Items",
                  "Labels": "AWS::Test::Thing.Labels"}},
                "AWS::Test::Thing/Nested": {"type": "structure", "members": {"Percent": "Integer", "Flag": "Boolean"}},
                "AWS::Test::Thing.Items": {"type": "list", "member": "AWS::Test::Thing/Nested"},
                "AWS::Test::Thing.Labels": {"type": "map", "value": "Integer"},
                "String": {"type": "string"},
                "Integer": {"type": "integer"},
                "Boolean": {"type": "boolean"},
                "Double": {"type": "double"},
                "Json": {"type": "json"}
              }
            }
            """));

    @Test
    void anIntegerAndABooleanWrittenAsTextAreTheValuesTheyNameAtEveryDepth() {
        JsonNode props = json("""
                {"Count": "25", "Enabled": "True", "Nested": {"Percent": "-3", "Flag": "FALSE"},
                 "Items": [{"Percent": "1"}, {"Flag": "true"}], "Labels": {"a": "7", "b": 8}}""");

        assertEquals(json("""
                {"Count": 25, "Enabled": true, "Nested": {"Percent": -3, "Flag": false},
                 "Items": [{"Percent": 1}, {"Flag": true}], "Labels": {"a": 7, "b": 8}}"""),
                CfnPropertyCoercion.coerce(MODEL, "AWS::Test::Thing", props));
    }

    @Test
    void aValueTheConversionDoesNotAcceptIsLeftAsWritten() {
        JsonNode props = json("""
                {"Count": "25.0", "Enabled": "yes", "Nested": {"Percent": "2147483648", "Flag": " true"},
                 "Items": [{"Percent": "+1"}, {"Percent": ""}], "Labels": {"a": "1e3"}}""");

        assertEquals(props, CfnPropertyCoercion.coerce(MODEL, "AWS::Test::Thing", props));
    }

    @Test
    void textWhereTextIsExpectedAndWhatTheSchemaLeavesFreeAreNotConverted() {
        JsonNode props = json("{\"Name\": \"25\", \"Ratio\": \"0.5\", \"Free\": {\"Count\": \"25\", \"On\": \"true\"}}");

        assertEquals(props, CfnPropertyCoercion.coerce(MODEL, "AWS::Test::Thing", props));
    }

    @Test
    void anIntrinsicAndAMemberTheSchemaDoesNotKnowAreLeftAlone() {
        JsonNode props = json("""
                {"Count": {"Ref": "Param"}, "Nested": {"Fn::If": ["C", {"Percent": "1"}, {"Percent": "2"}]},
                 "Unknown": "25", "Items": [{"Percent": {"Fn::GetAtt": ["R", "A"]}, "Other": "true"}]}""");

        assertEquals(props, CfnPropertyCoercion.coerce(MODEL, "AWS::Test::Thing", props));
    }

    @Test
    void aTypeTheModelLacksIsReturnedAsItIsAndTheInputIsNeverChanged() {
        JsonNode other = json("{\"Count\": \"25\"}");
        assertSame(other, CfnPropertyCoercion.coerce(MODEL, "AWS::Other::Thing", other));

        JsonNode props = json("{\"Count\": \"25\", \"Nested\": {\"Percent\": \"1\"}}");
        JsonNode before = props.deepCopy();
        CfnPropertyCoercion.coerce(MODEL, "AWS::Test::Thing", props);
        assertEquals(before, props);
    }

    @Test
    void theVendoredSchemaOfADeploymentConfigConvertsItsPercentages() {
        JsonNode quoted = json("""
                {"ComputePlatform": "Lambda", "TrafficRoutingConfig": {"Type": "TimeBasedCanary",
                 "TimeBasedCanary": {"CanaryPercentage": "25", "CanaryInterval": 5}}}""");

        assertEquals(json("""
                {"ComputePlatform": "Lambda", "TrafficRoutingConfig": {"Type": "TimeBasedCanary",
                 "TimeBasedCanary": {"CanaryPercentage": 25, "CanaryInterval": 5}}}"""),
                CfnPropertyCoercion.coerce("AWS::CodeDeploy::DeploymentConfig", quoted));
    }

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }
}
