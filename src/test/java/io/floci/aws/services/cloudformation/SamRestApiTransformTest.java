package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What an {@code AWS::Serverless::Api} expands into. */
class SamRestApiTransformTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final SamTransformProcessor processor = new SamTransformProcessor(mapper);

    @Test
    void settingsReachTheApi() throws Exception {
        String settings = """
                "ApiKeySourceType":"AUTHORIZER","BinaryMediaTypes":["image/png"],"DisableExecuteApiEndpoint":true,
                "EndpointAccessMode":"BASIC","FailOnWarnings":true,"MinimumCompressionSize":0,"Mode":"merge",
                "Policy":{"Statement":[]},"SecurityPolicy":"TLS_1_2\"""";
        JsonNode properties = expand(settings + ",\"StageName\":\"live\"").at("/Api/Properties");

        JsonNode expected = mapper.readTree("{" + settings + "}");
        for (String name : expected.propertyNames()) {
            assertEquals(expected.path(name), properties.path(name), name);
        }
        assertFalse(properties.has("EndpointConfiguration"));
        assertFalse(properties.has("Tags"));
    }

    @Test
    void aMediaTypeMayEscapeItsSlash() throws Exception {
        assertEquals(mapper.readTree("[\"image/png\",{\"Fn::If\":[\"On\",\"a/b\",\"c/d\"]}]"), expand("""
                "BinaryMediaTypes":["image~1png",{"Fn::If":["On","a~1b","c/d"]}]""")
                .at("/Api/Properties/BinaryMediaTypes"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "\"PRIVATE\" | {\"Types\":[\"PRIVATE\"]}",
        "{\"Ref\":\"Type\"} | {\"Types\":[{\"Ref\":\"Type\"}]}",
        "{\"Type\":\"PRIVATE\",\"VPCEndpointIds\":[\"vpce-1\"]} "
                + "| {\"Types\":[\"PRIVATE\"],\"VpcEndpointIds\":[\"vpce-1\"]}",
        "{\"Type\":\"REGIONAL\",\"IpAddressType\":\"dualstack\"} "
                + "| {\"Types\":[\"REGIONAL\"],\"IpAddressType\":\"dualstack\"}",
    })
    void theEndpointTakesTheNamesOfTheNativeType(String endpoint, String expected) throws Exception {
        assertEquals(mapper.readTree(expected), expand("\"EndpointConfiguration\":" + endpoint)
                .at("/Api/Properties/EndpointConfiguration"));
    }

    @Test
    void theStageHasTheTagsAndTheApiOnlyWhenTheyPropagate() throws Exception {
        JsonNode tags = mapper.readTree("[{\"Key\":\"team\",\"Value\":\"api\"}]");

        JsonNode kept = expand("\"Tags\":{\"team\":\"api\"}");
        assertEquals(tags, kept.at("/ApiStage/Properties/Tags"));
        assertFalse(kept.at("/Api/Properties").has("Tags"));

        JsonNode propagated = expand("\"Tags\":{\"team\":\"api\"},\"PropagateTags\":true");
        assertEquals(tags, propagated.at("/ApiStage/Properties/Tags"));
        assertEquals(tags, propagated.at("/Api/Properties/Tags"));
    }

    @Test
    void theDeploymentAndTheStageShareTheConditionAndPoliciesOfTheApi() throws Exception {
        JsonNode resources = processor.expandSamTemplate(mapper.readTree("""
                {"Transform":"AWS::Serverless-2016-10-31","Resources":{"Api":{"Type":"AWS::Serverless::Api",
                  "Condition":"Live","DeletionPolicy":"Retain","UpdateReplacePolicy":"Delete",
                  "Properties":{"StageName":"live"}}}}"""), Map.of()).path("Resources");

        for (String id : List.of("Api", "ApiDeployment", "ApiStage")) {
            assertEquals("Live", resources.path(id).path("Condition").asString(), id);
            assertEquals("Retain", resources.path(id).path("DeletionPolicy").asString(), id);
            assertEquals("Delete", resources.path(id).path("UpdateReplacePolicy").asString(), id);
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "\"DisableExecuteApiEndpoint\":true,\"DefinitionUri\":\"s3://bucket/api.yaml\" | works only within",
        "\"EndpointConfiguration\":{\"Type\":\"PRIVATE\",\"VPCEndpointIds\":[],\"VpcEndpointIds\":[]} "
                + "| cannot be used together",
    })
    void whatSamCannotApplyIsRefused(String properties, String message) {
        AwsException refused = assertThrows(AwsException.class, () -> expand(properties));
        assertEquals("ValidationError", refused.getErrorCode());
        assertTrue(refused.getMessage().contains(message), refused.getMessage());
    }

    private JsonNode expand(String properties) throws Exception {
        return processor.expandSamTemplate(mapper.readTree("""
                {"Transform":"AWS::Serverless-2016-10-31","Resources":{
                  "Api":{"Type":"AWS::Serverless::Api","Properties":{%s}}}}""".formatted(properties)), Map.of())
                .path("Resources");
    }
}
