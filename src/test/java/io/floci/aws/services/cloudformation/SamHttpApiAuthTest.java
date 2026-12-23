package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What guards the routes SAM makes of an {@code AWS::Serverless::HttpApi} and the events bound to it. */
class SamHttpApiAuthTest {

    private static final String JWT = """
            "Jwt":{"IdentitySource":["$request.header.Authorization"],"AuthorizationScopes":["read"],
              "JwtConfiguration":{"Issuer":"https://issuer.example.com","audience":["client"]}}""";
    private static final String LAMBDA = """
            "Lambda":{"FunctionArn":{"Fn::GetAtt":["Guard","Arn"]},"AuthorizerPayloadFormatVersion":2.0,
              "FunctionInvokeRole":{"Fn::GetAtt":["Role","Arn"]},"EnableSimpleResponses":true,
              "EnableFunctionDefaultPermissions":true,"Identity":{"Headers":["X-Token"],"QueryStrings":["t"],
              "StageVariables":["v"],"Context":["identity.sourceIp"],"ReauthorizeEvery":60}}""";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final SamTransformProcessor processor = new SamTransformProcessor(mapper);

    @Test
    void aRouteAsksForTheAuthorizerItsEventNames() throws Exception {
        JsonNode resources = expand("""
                "Auth":{"Authorizers":{%s,%s},"EnableIamAuthorizer":true}""".formatted(JWT, LAMBDA),
                event("Own", "/own", "{\"Authorizer\":\"Jwt\"}"),
                event("Scoped", "/scoped", "{\"Authorizer\":\"Jwt\",\"AuthorizationScopes\":[\"write\"]}"),
                event("Iam", "/iam", "{\"Authorizer\":\"AWS_IAM\"}"),
                event("Custom", "/custom", "{\"Authorizer\":\"Lambda\"}"),
                event("Open", "/open", null));

        JsonNode own = route(resources, "GET /own");
        assertEquals("JWT", own.path("AuthorizationType").asString());
        assertEquals("ApiJwtAuthorizer", own.path("AuthorizerId").path("Ref").asString());
        assertEquals("[\"read\"]", own.path("AuthorizationScopes").toString());
        assertEquals("[\"write\"]", route(resources, "GET /scoped").path("AuthorizationScopes").toString());
        assertEquals("AWS_IAM", route(resources, "GET /iam").path("AuthorizationType").asString());
        assertFalse(route(resources, "GET /iam").has("AuthorizerId"));
        assertEquals("CUSTOM", route(resources, "GET /custom").path("AuthorizationType").asString());
        assertEquals("ApiLambdaAuthorizer",
                route(resources, "GET /custom").path("AuthorizerId").path("Ref").asString());
        assertEquals("NONE", route(resources, "GET /open").path("AuthorizationType").asString());
    }

    @Test
    void aRouteWithoutItsOwnAuthorizerAsksForTheDefaultAndItsScopes() throws Exception {
        JsonNode resources = expand("""
                "Auth":{"Authorizers":{%s},"DefaultAuthorizer":{"Ref":"Name"}}""".formatted(JWT),
                event("Plain", "/plain", null),
                event("Scoped", "/scoped", "{\"AuthorizationScopes\":[\"write\"]}"),
                event("Open", "/open", "{\"Authorizer\":\"NONE\"}"),
                event("Preflight", "/plain", null).replace("\"GET\"", "\"options\""));

        assertEquals("JWT", route(resources, "GET /plain").path("AuthorizationType").asString());
        assertEquals("[\"read\"]", route(resources, "GET /plain").path("AuthorizationScopes").toString());
        assertEquals("[\"write\"]", route(resources, "GET /scoped").path("AuthorizationScopes").toString());
        assertEquals("NONE", route(resources, "GET /open").path("AuthorizationType").asString());
        assertEquals("NONE", route(resources, "OPTIONS /plain").path("AuthorizationType").asString());
    }

    @Test
    void aLambdaAuthorizerKeepsItsSettings() throws Exception {
        JsonNode resources = expand("\"Auth\":{\"Authorizers\":{" + LAMBDA + "}}");

        JsonNode authorizer = resources.at("/ApiLambdaAuthorizer/Properties");
        assertEquals("REQUEST", authorizer.path("AuthorizerType").asString());
        assertEquals("Guard", authorizer.at("/AuthorizerUri/Fn::Sub/1/AuthorizerArn/Fn::GetAtt/0").asString());
        assertEquals("2.0", authorizer.path("AuthorizerPayloadFormatVersion").asString());
        assertTrue(authorizer.path("AuthorizerPayloadFormatVersion").isString());
        assertEquals("Role", authorizer.at("/AuthorizerCredentialsArn/Fn::GetAtt/0").asString());
        assertTrue(authorizer.path("EnableSimpleResponses").asBoolean());
        assertEquals("[\"$request.header.X-Token\",\"$request.querystring.t\",\"$stageVariables.v\","
                + "\"$context.identity.sourceIp\"]", authorizer.path("IdentitySource").toString());
        assertEquals(60, authorizer.path("AuthorizerResultTtlInSeconds").asInt());

        JsonNode permission = resources.at("/ApiLambdaAuthorizerPermission/Properties");
        assertEquals("Guard", permission.at("/FunctionName/Fn::GetAtt/0").asString());
        assertEquals("arn:${AWS::Partition}:execute-api:${AWS::Region}:${AWS::AccountId}:${__ApiId__}/authorizers/*",
                permission.at("/SourceArn/Fn::Sub/0").asString());
    }

    @Test
    void aFunctionMayBeInvokedForItsOwnRoutesOnly() throws Exception {
        JsonNode resources = expand("\"Name\":\"api\"",
                event("Item", "/items/{id}/{proxy+}", null), event("Any", "/all/", null).replace("\"GET\"", "\"any\""));

        String arn = "arn:${AWS::Partition}:execute-api:${AWS::Region}:${AWS::AccountId}:${__ApiId__}";
        assertEquals(arn + "/*/GET/items/*/*",
                resources.at("/FnHttpApiPermissionApi/Properties/SourceArn/Fn::Sub/0").asString());
        assertEquals("Api",
                resources.at("/FnHttpApiPermissionApi/Properties/SourceArn/Fn::Sub/1/__ApiId__/Ref").asString());
        assertEquals(arn + "/*/*/all",
                resources.at("/FnHttpApiPermissionApi2/Properties/SourceArn/Fn::Sub/0").asString());
    }

    @Test
    void everyOperationOfADefinitionBodyAsksForTheDefaultAuthorizer() throws Exception {
        String integration = "\"x-amazon-apigateway-integration\":{\"type\":\"http_proxy\",\"uri\":\"https://a.test\"}";
        JsonNode resources = expand("""
                "Auth":{"Authorizers":{%s,%s},"EnableIamAuthorizer":true,"DefaultAuthorizer":"AWS_IAM"},
                "DefinitionBody":{"openapi":"3.0.1","paths":{
                  "/a":{"summary":"a","get":{%s},"options":{%s},"post":{"security":[{"Jwt":["x"]}],%s}},
                  "/b":{"Fn::If":["On",{"get":{%s}},{"get":{"Fn::If":["Off",{"security":[],%s},
                    {"Ref":"AWS::NoValue"}]}}]},
                  "/named":{"get":{}},"/open":{"get":{}},"/documented":{"get":{}}}}"""
                .formatted(JWT, LAMBDA, integration, integration, integration, integration, integration),
                event("Named", "/named", "{\"Authorizer\":\"Lambda\"}"),
                event("Open", "/open", "{\"Authorizer\":\"NONE\"}"),
                event("Outside", "/outside", "{\"Authorizer\":\"Jwt\"}"));

        JsonNode body = resources.at("/Api/Properties/Body");
        assertEquals("[{\"AWS_IAM\":[]}]", body.at("/paths/~1a/get/security").toString());
        assertFalse(body.at("/paths/~1a/options").has("security"));
        assertEquals("[{\"Jwt\":[\"x\"]}]", body.at("/paths/~1a/post/security").toString());
        assertEquals("[{\"AWS_IAM\":[]}]", body.at("/paths/~1b/Fn::If/1/get/security").toString());
        assertEquals("[{\"AWS_IAM\":[]}]", body.at("/paths/~1b/Fn::If/2/get/Fn::If/1/security").toString());
        assertEquals("[{\"Lambda\":[]}]", body.at("/paths/~1named/get/security").toString());
        assertEquals("[]", body.at("/paths/~1open/get/security").toString());
        assertFalse(body.at("/paths/~1documented/get").has("security"));

        JsonNode schemes = body.at("/components/securitySchemes");
        assertEquals("awsSigv4", schemes.at("/AWS_IAM/x-amazon-apigateway-authtype").asString());
        JsonNode lambda = schemes.at("/Lambda/x-amazon-apigateway-authorizer");
        assertEquals("request", lambda.path("type").asString());
        assertEquals("2.0", lambda.path("authorizerPayloadFormatVersion").asString());
        assertEquals("Role", lambda.at("/authorizerCredentials/Fn::GetAtt/0").asString());
        assertEquals("$request.header.X-Token", lambda.at("/identitySource/0").asString());
        // Only the route outside the document needs an authorizer besides the document's own.
        assertEquals("ApiJwtAuthorizer", route(resources, "GET /outside").path("AuthorizerId").path("Ref").asString());
        assertFalse(resources.has("ApiLambdaAuthorizer"));
    }

    @Test
    void everyFormOfAConditionalOperationAsksForTheAuthorizerItsEventNames() throws Exception {
        JsonNode resources = expand("""
                "Auth":{"Authorizers":{%s}},
                "DefinitionBody":{"openapi":"3.0.1","paths":{
                  "/operation":{"get":{"Fn::If":["On",{"summary":"on","security":[{}]},{"summary":"off"}]}},
                  "/path":{"Fn::If":["On",{"GET":{"summary":"on"}},{"post":{}}]},
                  "/absent":{"get":{"Fn::If":["On",{"summary":"on"},{"Ref":"AWS::NoValue"}]}}}}""".formatted(JWT),
                event("Operation", "/operation", "{\"Authorizer\":\"Jwt\"}"),
                event("Path", "/path", "{\"Authorizer\":\"Jwt\"}"),
                event("Absent", "/absent", "{\"Authorizer\":\"Jwt\"}"));

        JsonNode paths = resources.at("/Api/Properties/Body/paths");
        for (String form : List.of("/~1operation/get/Fn::If/1", "/~1operation/get/Fn::If/2", "/~1path/Fn::If/1/GET",
                "/~1path/Fn::If/2/get", "/~1absent/get/Fn::If/1")) {
            assertEquals("[{\"Jwt\":[\"read\"]}]", paths.at(form + "/security").toString(), form);
            assertEquals("aws_proxy", paths.at(form + "/x-amazon-apigateway-integration/type").asString(), form);
        }
        assertEquals(List.of("Fn::If"), List.copyOf(paths.at("/~1operation/get").propertyNames()));
        assertEquals("AWS::NoValue", paths.at("/~1absent/get/Fn::If/2/Ref").asString());
        resources.forEach(resource -> assertNotEquals("AWS::ApiGatewayV2::Route", resource.path("Type").asString()));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', nullValues = "null", value = {
        "null | {\"Authorizer\":\"NONE\"}", "{\"Authorizer\":\"NONE\"} | null",
        "{\"Authorizer\":\"Jwt\"} | {\"Authorizer\":\"NONE\"}",
    })
    void anEventMayNotOpenAnOperationForAnother(String first, String second) {
        AwsException refused = assertThrows(AwsException.class, () -> expand("""
                "Auth":{"Authorizers":{%s},"DefaultAuthorizer":"Jwt"},
                "DefinitionBody":{"openapi":"3.0.1","paths":{"/a":{"get":{}}}}""".formatted(JWT),
                event("First", "/a", first), event("Second", "/a", second)));
        assertTrue(refused.getMessage().contains("Event with id [Second] is invalid. Authorizer 'NONE' would open"),
                refused.getMessage());
    }

    @Test
    void anEventOnAnOperationThatIsNotWrittenInlineIsRefused() {
        AwsException refused = assertThrows(AwsException.class, () -> expand("""
                "Auth":{"Authorizers":{%s}},"DefinitionBody":{"openapi":"3.0.1","paths":{
                  "/a":{"get":{"Fn::FindInMap":["Operations","a","get"]}}}}""".formatted(JWT),
                event("A", "/a", "{\"Authorizer\":\"Jwt\"}")));
        assertEquals("ValidationError", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("does not write every path and operation inline"),
                refused.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "{\"DefaultAuthorizer\":\"AWS_IAM\"} | | 'AWS_IAM' was not defined in 'Authorizers'",
        "{\"DefaultAuthorizer\":\"Missing\",\"Authorizers\":{@}} | | 'Missing' was not defined",
        "{\"DefaultAuthorizer\":{\"Fn::If\":[\"On\",\"Jwt\",\"Jwt\"]},\"Authorizers\":{@}} | | should be a string",
        "{\"DefaultAuthoriser\":\"Jwt\",\"Authorizers\":{@}} | | Invalid value for 'Auth' property",
        "{\"Authorizers\":{\"A\":{\"FunctionArn\":\"arn\"}}} | | must define 'AuthorizerPayloadFormatVersion'",
        "{\"Authorizers\":{\"A\":{\"FunctionArn\":\"arn\",\"AuthorizerPayloadFormatVersion\":\"2.0\","
                + "\"AuthorizationScopes\":[\"a\"]}}} | | AuthorizationScopes is only supported for OAuth2",
        "{\"Authorizers\":{\"A\":{\"FunctionArn\":\"arn\",\"AuthorizerPayloadFormatVersion\":\"2.0\","
                + "\"Identity\":{\"Headers\":\"X\"}}}} | | Identity.Headers' should be a list of strings",
        "{\"Authorizers\":{@}} | {\"Authorizer\":\"Other\"} | Authorizer [Other] because it wasn't defined",
        "{\"Authorizers\":{@}} | {\"Authorizer\":\"AWS_IAM\"} | Authorizer [AWS_IAM] because it wasn't defined",
        "{\"Authorizers\":{@}} | {\"Authorizer\":\"NONE\"} | 'NONE' is only a valid value when",
        "{\"Authorizers\":{@}} | {\"AuthorizationScopes\":[\"a\"]} | 'Auth' section requires either",
        "{\"Authorizers\":{@}} | {\"Authorizer\":\"Jwt\",\"AuthorizationScopes\":\"a\"} | must be a list of strings",
        "{\"Authorizers\":{\"A\":{\"FunctionArn\":\"arn\",\"AuthorizerPayloadFormatVersion\":\"2.0\"}}} | "
                + "{\"Authorizer\":\"A\",\"AuthorizationScopes\":[\"a\"]} | "
                + "AuthorizationScopes is only supported for OAuth2",
        "{\"Authorizers\":{@}} | {\"Authorizer\":{\"Fn::If\":[\"On\",\"Jwt\",\"Jwt\"]}} | must be a string",
        "{} | {\"Authorizer\":\"Jwt\"} | Authorizer [Jwt] because it wasn't defined",
    })
    void anAuthorizerThatIsNotDefinedIsRefused(String auth, String eventAuth, String message) {
        AwsException refused = assertThrows(AwsException.class,
                () -> expand("\"Auth\":" + auth.replace("@", JWT), event("E", "/e", eventAuth)));
        assertEquals("ValidationError", refused.getErrorCode());
        assertTrue(refused.getMessage().contains(message), refused.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "\"DefinitionUri\":\"s3://bucket/api.yaml\" | Auth works only with inline OpenApi",
        "\"DefinitionBody\":{\"paths\":{}} | does not contain a valid OpenApi definition",
        "\"DefinitionBody\":{\"Fn::If\":[\"On\",{\"openapi\":\"3.0.1\",\"paths\":{}},{}]} | does not contain a valid",
        "\"DefinitionBody\":{\"openapi\":\"3.0.1\",\"paths\":{\"Fn::If\":[\"On\",{},{}]}} | does not contain a valid",
        "\"DefinitionBody\":{\"openapi\":\"3.0.1\",\"paths\":{\"/a\":{\"Fn::If\":[\"On\",{\"Fn::If\":[\"Off\",{},{}]},"
                + "{}]}}} | does not write every path and operation inline",
    })
    void aDefinitionThatTheAuthorizersCannotReachIsRefused(String definition, String message) {
        AwsException refused = assertThrows(AwsException.class, () -> expand(
                "\"Auth\":{\"DefaultAuthorizer\":\"Jwt\",\"Authorizers\":{" + JWT + "}}," + definition));
        assertEquals("ValidationError", refused.getErrorCode());
        assertTrue(refused.getMessage().contains(message), refused.getMessage());
    }

    private static String event(String id, String path, String auth) {
        return "\"" + id + "\":{\"Type\":\"HttpApi\",\"Properties\":{\"ApiId\":{\"Ref\":\"Api\"},\"Path\":\"" + path
                + "\",\"Method\":\"GET\"" + (auth == null ? "" : ",\"Auth\":" + auth) + "}}";
    }

    private JsonNode expand(String apiProperties, String... events) throws Exception {
        ObjectNode template = (ObjectNode) mapper.readTree("""
                {"Transform":"AWS::Serverless-2016-10-31","Parameters":{"Name":{"Type":"String"}},"Resources":{
                  "Api":{"Type":"AWS::Serverless::HttpApi","Properties":{%s}},
                  "Fn":{"Type":"AWS::Serverless::Function","Properties":{"Runtime":"python3.12",
                    "Handler":"index.handler","InlineCode":"def handler(e,c): return {}","Events":{%s}}}}}
                """.formatted(apiProperties, String.join(",", events)));
        return processor.expandSamTemplate(template, Map.of("Name", "Jwt")).path("Resources");
    }

    private static JsonNode route(JsonNode resources, String key) {
        for (JsonNode resource : resources) {
            if (key.equals(resource.at("/Properties/RouteKey").asString(""))) {
                return resource.path("Properties");
            }
        }
        throw new AssertionError("No route " + key + " in " + resources);
    }
}
