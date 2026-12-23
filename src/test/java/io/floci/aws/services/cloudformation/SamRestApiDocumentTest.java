package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What {@code Cors}, {@code GatewayResponses}, {@code Models} and {@code RequestModel} add to a REST API. */
class SamRestApiDocumentTest {

    private static final String VALUES = "/x-amazon-apigateway-integration/responses/default/responseParameters";
    private static final String ALLOW = "method.response.header.Access-Control-Allow-";
    private static final String MODELS = "\"Models\":{\"User\":{\"type\":\"object\"}}";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final SamTransformProcessor processor = new SamTransformProcessor(mapper);

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "\"'https://a.test'\" | {\"Origin\":\"'https://a.test'\",\"Methods\":\"'GET,OPTIONS'\"}",
        "{\"Ref\":\"Origin\"} | {\"Origin\":\"'https://live.test'\",\"Methods\":\"'GET,OPTIONS'\"}",
        "{\"Fn::Sub\":\"'https://${AWS::Region}.test'\"} "
                + "| {\"Origin\":{\"Fn::Sub\":\"'https://${AWS::Region}.test'\"},\"Methods\":\"'GET,OPTIONS'\"}",
        "{\"AllowHeaders\":\"'X-A'\",\"AllowMethods\":\"'GET'\"} "
                + "| {\"Origin\":\"'*'\",\"Headers\":\"'X-A'\",\"Methods\":\"'GET'\"}",
        "{\"AllowOrigin\":\"'https://a.test'\",\"AllowCredentials\":true} | {\"Origin\":\"'https://a.test'\","
                + "\"Methods\":\"'GET,OPTIONS'\",\"Credentials\":\"'true'\"}",
    })
    void everyPathAnswersOptionsWithTheCorsHeaders(String cors, String headers) throws Exception {
        JsonNode options = expand("\"Cors\":" + cors, "").at("/paths/~1a/options");
        JsonNode values = options.at(VALUES);
        JsonNode expected = mapper.readTree(headers);
        assertEquals(expected.size(), values.size(), values.toString());
        expected.properties().forEach(header -> assertEquals(header.getValue(), values.path(ALLOW + header.getKey())));
        assertEquals(values.size(), options.at("/responses/200/headers").size());
        assertEquals("mock", options.at("/x-amazon-apigateway-integration/type").asString());
        assertFalse(options.has("security"));
    }

    @Test
    void aPathKeepsItsOwnOptionsAndOneResourceHasOnlyOne() throws Exception {
        JsonNode paths = expand("\"Cors\":{\"MaxAge\":\"'600'\"}," + definition("\"openapi\":\"3.0.1\"", """
                "/own":{"options":{"summary":"own"}},"/b":{"x-amazon-apigateway-any-method":{}},"/b/":{"get":{}},
                "/c":{"Fn::If":["On",{"get":{}},{"Ref":"AWS::NoValue"}]}"""), "").path("paths");
        assertEquals("{\"summary\":\"own\"}", paths.at("/~1own/options").toString());
        JsonNode any = paths.at("/~1b/options");
        assertEquals("'DELETE,GET,HEAD,OPTIONS,PATCH,POST,PUT'", any.at(VALUES).path(ALLOW + "Methods").asString());
        assertEquals("'600'", any.at(VALUES).path("method.response.header.Access-Control-Max-Age").asString());
        assertFalse(any.has("consumes"));
        assertEquals("integer", any.at("/responses/200/headers/Access-Control-Max-Age/schema/type").asString());
        assertFalse(paths.at("/~1b~1").has("options"));
        assertTrue(paths.at("/~1c/Fn::If/1").has("options"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "`` | [{\"AWS_IAM\":[]}]", ",\"AddDefaultAuthorizerToCorsPreflight\":false | ``",
    })
    void theDefaultAuthorizerGuardsTheCorsAnswerUnlessTheApiSaysOtherwise(String flag, String security)
            throws Exception {
        JsonNode options = expand("\"Cors\":\"'*'\",\"Auth\":{\"DefaultAuthorizer\":\"AWS_IAM\"" + flag + "}", "")
                .at("/paths/~1a/options");
        assertEquals(security, options.has("security") ? options.path("security").toString() : "");
    }

    @Test
    void gatewayResponsesReachTheDefinition() throws Exception {
        JsonNode responses = expand("""
                "GatewayResponses":{"DEFAULT_4XX":{"StatusCode":"418","ResponseTemplates":{"text/plain":"no"},
                  "ResponseParameters":{"Headers":{"X-A":"'a'"},"Paths":{"p":"'b'"},"QueryStrings":{"q":"'c'"}}},
                  "THROTTLED":{}}""", "").path("x-amazon-apigateway-gateway-responses");
        assertEquals(mapper.readTree("""
                {"DEFAULT_4XX":{"statusCode":"418","responseTemplates":{"text/plain":"no"},"responseParameters":{
                  "gatewayresponse.header.X-A":"'a'","gatewayresponse.path.p":"'b'",
                  "gatewayresponse.querystring.q":"'c'"}},
                 "THROTTLED":{"responseTemplates":{},"responseParameters":{}}}"""), responses);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "`` | ``",
        ",\"ValidateBody\":true | body-only",
        ",\"ValidateParameters\":true | params-only",
        ",\"ValidateBody\":true,\"ValidateParameters\":true | body-and-params",
        ",\"ValidateBody\":false | no-validation",
    })
    void anEventTakesAModelOfTheApi(String settings, String validator) throws Exception {
        String model = ",\"RequestModel\":{\"Model\":\"User\",\"Required\":true" + settings + "}";
        JsonNode swagger = expand(MODELS, model);
        assertEquals("object", swagger.at("/definitions/user/type").asString());
        assertEquals("[{\"in\":\"body\",\"name\":\"user\",\"schema\":{\"$ref\":\"#/definitions/user\"},"
                + "\"required\":true}]", swagger.at("/paths/~1a/get/parameters").toString());
        JsonNode openApi = expand(MODELS + ",\"MergeDefinitions\":true,"
                + definition("\"openapi\":\"3.0.1\",\"components\":{\"schemas\":{\"Own\":{}}}", ""), model);
        assertEquals("#/components/schemas/user", openApi.at("/paths/~1a/get/requestBody/content")
                .path("application/json").at("/schema/$ref").asString());
        assertTrue(openApi.at("/components/schemas").has("user"));
        assertTrue(openApi.at("/components/schemas").has("Own"));
        for (JsonNode document : new JsonNode[] {swagger, openApi}) {
            assertEquals(validator, document.at("/paths/~1a/get/x-amazon-apigateway-request-validator").asString(""));
            JsonNode declared = document.path("x-amazon-apigateway-request-validators").path(validator);
            assertEquals(settings.contains("Body\":true"), declared.path("validateRequestBody").asBoolean(false));
            assertEquals(settings.contains("Parameters\":true"),
                    declared.path("validateRequestParameters").asBoolean(false));
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "\"Cors\":{\"AllowCredentials\":true} | `` | 'AllowCredentials' can not be true",
        "\"Cors\":{\"AllowOrigins\":\"'*'\"} | `` | Invalid property 'AllowOrigins' in 'Cors'",
        "\"Cors\":{\"AllowOrigin\":\"\"} | `` | AllowedOrigins is required",
        "\"Cors\":[\"'*'\"] | `` | Invalid value for 'Cors' property",
        "\"Cors\":\"'*'\",\"DefinitionUri\":\"s3://b/k\" | `` | Cors works only with inline Swagger",
        "\"GatewayResponses\":{\"THROTTLED\":{\"Status\":1}} | `` | Invalid property 'Status'",
        "\"GatewayResponses\":{\"THROTTLED\":{\"StatusCode\":\"4xx\"}} | `` | 'StatusCode' must be numeric",
        "\"GatewayResponses\":{\"THROTTLED\":{\"Ref\":\"X\"}} | `` | 'GatewayResponses.THROTTLED' should be a map",
        "\"GatewayResponses\":{\"THROTTLED\":{\"ResponseParameters\":{\"Header\":{}}}} | `` | property 'Header'",
        "\"Models\":{\"User\":{}} | `` | 'Models' schema is missing 'type'",
        "\"Models\":{\"User\":{\"type\":\"object\"}} | \"RequestModel\":{\"Model\":\"Other\"} | wasn't defined",
        "\"Models\":{\"User\":{\"type\":\"object\"}} | \"RequestModel\":{\"ValidateBody\":true} | is required",
        "\"Models\":{\"User\":{\"type\":\"object\"}} | \"RequestModel\":{\"Model\":\"User\",\"ValidateBody\":\"true\"} "
                + "| must be a boolean type",
        "\"Name\":\"a\" | \"RequestModel\":{\"Model\":\"User\"} | wasn't defined in the API's Models",
    })
    void whatSamRefusesIsRefused(String api, String event, String message) {
        AwsException refused = assertThrows(AwsException.class,
                () -> expand(api, event.isEmpty() ? "" : "," + event));
        assertEquals("ValidationError", refused.getErrorCode());
        assertTrue(refused.getMessage().contains(message), refused.getMessage());
    }

    private static String definition(String document, String paths) {
        return "\"DefinitionBody\":{" + document + ",\"paths\":{" + paths + "}}";
    }

    private JsonNode expand(String api, String event) throws Exception {
        return processor.expandSamTemplate(mapper.readTree("""
                {"Transform":"AWS::Serverless-2016-10-31","Parameters":{"Origin":{"Type":"String"}},
                 "Conditions":{"On":{"Fn::Equals":["a","a"]}},"Resources":{
                  "Api":{"Type":"AWS::Serverless::Api","Properties":{%s}},
                  "Fn":{"Type":"AWS::Serverless::Function","Properties":{"Events":{"A":{"Type":"Api",
                    "Properties":{"RestApiId":{"Ref":"Api"},"Path":"/a","Method":"get"%s}}}}}}}
                """.formatted(api, event)), Map.of("Origin", "'https://live.test'"))
                .at("/Resources/Api/Properties/Body");
    }
}
