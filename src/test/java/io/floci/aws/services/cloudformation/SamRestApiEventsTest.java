package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the {@code Api} events of functions add to the {@code AWS::Serverless::Api} they name. */
class SamRestApiEventsTest {

    private static final String INTEGRATION = "x-amazon-apigateway-integration";
    private static final String BODY = "\"DefinitionBody\":{\"swagger\":\"2.0\",\"paths\":{\"/a\":{\"get\":{"
            + "\"summary\":\"a\",\"" + INTEGRATION + "\":{\"type\":\"mock\"}}}}}";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final SamTransformProcessor processor = new SamTransformProcessor(mapper);

    @Test
    void theEventsAreTheDefinitionOfAnApiWithoutOne() throws Exception {
        JsonNode resources = expand("\"StageName\":\"live\"", """
                "A":%s,"B":%s""".formatted(event("/a/{id}/", "GET", """
                ,"TimeoutInMillis":900,"RequestParameters":["method.request.header.X-Id",
                  {"method.request.querystring.q":{"Required":true,"Caching":true}}]"""),
                event("/b", "any", ",\"ResponseTransferMode\":\"RESPONSE_STREAM\"")));

        JsonNode body = resources.at("/Api/Properties/Body");
        assertEquals("2.0", body.path("swagger").asString());
        assertEquals("AWS::StackName", body.at("/info/title/Ref").asString());
        JsonNode operation = body.path("paths").path("/a/{id}/").path("get");
        assertEquals("{}", operation.path("responses").toString());
        assertEquals(mapper.readTree("""
                [{"in":"header","name":"X-Id","type":"string","required":false},
                 {"in":"query","name":"q","type":"string","required":true}]"""), operation.path("parameters"));
        JsonNode integration = operation.path(INTEGRATION);
        assertEquals("aws_proxy", integration.path("type").asString());
        assertEquals("POST", integration.path("httpMethod").asString());
        assertEquals(900, integration.path("timeoutInMillis").asInt());
        assertEquals("[\"method.request.querystring.q\"]", integration.path("cacheKeyParameters").toString());
        assertEquals("Fn", integration.at("/uri/Fn::Sub/1/FnArn/Fn::GetAtt/0").asString());
        assertFalse(integration.has("credentials"));
        assertFalse(operation.has("security"));

        JsonNode stream = body.path("paths").path("/b").path("x-amazon-apigateway-any-method").path(INTEGRATION);
        assertEquals("STREAM", stream.path("responseTransferMode").asString());
        assertTrue(stream.at("/uri/Fn::Sub/0").asString().endsWith("/response-streaming-invocations"));

        assertTrue(resources.at("/FnApiPermissionApi/Properties/SourceArn/Fn::Sub/0").asString()
                .endsWith(":${__ApiId__}/*/GET/a/*"));
        assertTrue(resources.at("/FnApiPermissionApi2/Properties/SourceArn/Fn::Sub/0").asString()
                .endsWith(":${__ApiId__}/*/*/b"));
        assertFalse(resources.has("ServerlessRestApi"));
    }

    @Test
    void aDefinitionInTheTemplateKeepsItsOperationsUnlessTheEventsAreMerged() throws Exception {
        String events = "\"A\":" + event("/a", "get", ",\"Auth\":{\"ApiKeyRequired\":true}") + ",\"B\":"
                + event("/b", "get", "");

        JsonNode own = expand(BODY, events);
        assertEquals(mapper.readTree("{" + BODY + "}").path("DefinitionBody"), own.at("/Api/Properties/Body"));
        assertTrue(own.has("FnApiPermissionApi2"));

        JsonNode paths = expand(BODY + ",\"MergeDefinitions\":true", events).at("/Api/Properties/Body/paths");
        assertEquals("a", paths.at("/~1a/get/summary").asString());
        assertEquals("aws_proxy", paths.at("/~1a/get").path(INTEGRATION).path("type").asString());
        assertEquals("[{\"api_key\":[]}]", paths.at("/~1a/get/security").toString());
        assertEquals("aws_proxy", paths.at("/~1b/get").path(INTEGRATION).path("type").asString());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "`` | [{\"AWS_IAM\":[]},{\"api_key\":[]}]",
        "`,\"Auth\":{\"Authorizer\":\"NONE\"}` | [{\"api_key\":[]}]",
        "`,\"Auth\":{\"ApiKeyRequired\":false}` | [{\"AWS_IAM\":[]}]",
        "`,\"Auth\":{\"Authorizer\":\"NONE\",\"ApiKeyRequired\":false}` | []",
        "`,\"Auth\":{\"Authorizer\":\"AWS_IAM\",\"ApiKeyRequired\":true}` | [{\"AWS_IAM\":[]},{\"api_key\":[]}]",
    })
    void anEventLeavesOutOnlyTheDefaultItNames(String auth, String security) throws Exception {
        String api = "\"Auth\":{\"DefaultAuthorizer\":\"AWS_IAM\",\"ApiKeyRequired\":true}";
        JsonNode generated = expand(api, "\"A\":" + event("/a", "get", auth)).at("/Api/Properties/Body");
        assertEquals(security, generated.at("/paths/~1a/get/security").toString());
        assertTrue(generated.at("/securityDefinitions").has("AWS_IAM"));

        if (!auth.isEmpty()) {
            String override = auth.replace("{\"A", "{\"OverrideApiAuth\":true,\"A");
            boolean overrides = auth.contains("Authorizer");
            JsonNode own = expand(BODY + "," + api, "\"A\":" + event("/a", "get", overrides ? override : auth))
                    .at("/Api/Properties/Body/paths/~1a/get");
            assertEquals(overrides ? security : "[{\"AWS_IAM\":[]},{\"api_key\":[]}]",
                    own.path("security").toString());
            assertEquals("mock", own.path(INTEGRATION).path("type").asString());
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "\"DefaultAuthorizer\":\"AWS_IAM\" | `` | {\"Fn::Sub\":\"arn:${AWS::Partition}:iam::*:user/*\"}",
        "\"DefaultAuthorizer\":\"AWS_IAM\",\"InvokeRole\":\"arn:r\" | `` | \"arn:r\"",
        "\"InvokeRole\":\"arn:r\" | `,\"Auth\":{\"Authorizer\":\"AWS_IAM\"}` | \"arn:r\"",
        "\"InvokeRole\":\"arn:r\" | `,\"Auth\":{\"Authorizer\":\"AWS_IAM\",\"InvokeRole\":\"NONE\"}` | ``",
        "\"DefaultAuthorizer\":\"AWS_IAM\" | `,\"Auth\":{\"Authorizer\":\"NONE\"}` | ``",
    })
    void anIamOperationCallsTheFunctionWithTheCallersCredentialsOrTheInvokeRole(String api, String auth,
                                                                               String credentials) throws Exception {
        JsonNode integration = expand("\"Auth\":{" + api + "}", "\"A\":" + event("/a", "get", auth))
                .at("/Api/Properties/Body/paths/~1a/get").path(INTEGRATION);
        assertEquals(credentials, integration.has("credentials") ? integration.path("credentials").toString() : "");
    }

    @Test
    void aResourcePolicyOfAnEventIsForItsPathAndStage() throws Exception {
        JsonNode body = expand("\"StageName\":\"live\"", "\"A\":" + event("/a", "get",
                ",\"Auth\":{\"ResourcePolicy\":{\"AwsAccountBlacklist\":[\"111122223333\"]}}") + ",\"B\":"
                + event("/b", "get", "")).at("/Api/Properties/Body");

        JsonNode statement = body.at("/x-amazon-apigateway-policy/Statement");
        assertEquals("Deny", statement.path("Effect").asString());
        assertEquals("[{\"Fn::Sub\":[\"execute-api:/${__Stage__}/GET/a\",{\"__Stage__\":\"live\"}]}]",
                statement.path("Resource").toString());
    }

    @Test
    void theOperationOfAConditionalFunctionDependsOnItsCondition() throws Exception {
        JsonNode resources = expandAll("""
                "Api":{"Type":"AWS::Serverless::Api","Condition":"Live","Properties":{%s,"MergeDefinitions":true}},
                "Fn":{"Type":"AWS::Serverless::Function","Condition":"On","Properties":{"Events":{"A":%s,"B":%s}}}"""
                .formatted(BODY, event("/a", "get", ""), event("/b", "get", "")));

        JsonNode paths = resources.at("/Api/Properties/Body/paths");
        JsonNode merged = paths.at("/~1a/get/Fn::If");
        assertEquals("On", merged.path(0).asString());
        assertEquals("aws_proxy", merged.path(1).path(INTEGRATION).path("type").asString());
        assertEquals("mock", merged.path(2).path(INTEGRATION).path("type").asString());
        assertEquals("{\"Ref\":\"AWS::NoValue\"}", paths.at("/~1b/get/Fn::If/2").toString());
        String both = resources.at("/FnApiPermissionApi/Condition").asString();
        assertTrue(both.startsWith("OnANDLive") || both.startsWith("LiveANDOn"), both);
    }

    @Test
    void anEventOpensAnOperationOnlyWhereItsFunctionExists() throws Exception {
        String resources = """
                "Api":{"Type":"AWS::Serverless::Api","Properties":{"Auth":{"DefaultAuthorizer":"AWS_IAM"},%s}},
                "Fn":{"Type":"AWS::Serverless::Function","Condition":"On","Properties":{"Events":{"A":%s}}}""";
        String event = event("/a", "get", ",\"Auth\":{\"OverrideApiAuth\":true,\"Authorizer\":\"NONE\"}");
        JsonNode choice = expandAll(resources.formatted(BODY, event))
                .at("/Api/Properties/Body/paths/~1a/get/Fn::If");
        assertEquals("On", choice.path(0).asString());
        assertEquals("[]", choice.path(1).path("security").toString());
        assertEquals("[{\"AWS_IAM\":[]}]", choice.path(2).path("security").toString());

        String scopes = resources.replace("\"Auth\":{\"DefaultAuthorizer\":\"AWS_IAM\"}", "\"Auth\":{\"Authorizers\":"
                + "{\"Pool\":{\"UserPoolArn\":\"arn:p\",\"AuthorizationScopes\":[\"write\"]}},"
                + "\"DefaultAuthorizer\":\"Pool\"}");
        choice = expandAll(scopes.formatted(BODY, event.replace("\"NONE\"", "\"Pool\",\"AuthorizationScopes\":[]")))
                .at("/Api/Properties/Body/paths/~1a/get/Fn::If");
        assertEquals("[{\"Pool\":[]}]", choice.path(1).path("security").toString());
        assertEquals("[{\"Pool\":[\"write\"]}]", choice.path(2).path("security").toString());

        String conditional = "\"DefinitionBody\":{\"swagger\":\"2.0\",\"paths\":{\"/a\":{\"get\":{\"Fn::If\":"
                + "[\"Live\",{},{}]}}}}";
        assertRefused(() -> expandAll(resources.formatted(conditional, event)), "cannot leave out a default");
    }

    @Test
    void eventsWithoutAnApiShareOneThatFollowsTheGlobals() throws Exception {
        String shared = event("/b", "get", ",\"Auth\":{\"ApiKeyRequired\":true,\"ResourcePolicy\":"
                + "{\"AwsAccountBlacklist\":[\"111122223333\"]}}").replace("\"Api\"}", "\"ServerlessRestApi\"}");
        JsonNode resources = expandImplicit("""
                "DisableExecuteApiEndpoint":true,"StageName":"other","Auth":{"DefaultAuthorizer":"AWS_IAM",
                "InvokeRole":"NONE"}""", "\"A\":" + event("/a", "get", "").replace("\"RestApiId\":{\"Ref\":\"Api\"},", "")
                + ",\"B\":" + shared);

        JsonNode api = resources.at("/ServerlessRestApi/Properties");
        assertTrue(api.path("DisableExecuteApiEndpoint").asBoolean());
        JsonNode paths = api.at("/Body/paths");
        assertEquals("[{\"AWS_IAM\":[]}]", paths.at("/~1a/get/security").toString());
        assertFalse(paths.at("/~1a/get").path(INTEGRATION).has("credentials"));
        assertEquals("[{\"api_key\":[]},{\"AWS_IAM\":[]}]", paths.at("/~1b/get/security").toString());
        assertEquals("Deny", api.at("/Body/x-amazon-apigateway-policy/Statement/Effect").asString());
        assertEquals("Prod", resources.at("/ServerlessRestApiProdStage/Properties/StageName").asString());
        assertTrue(resources.at("/FnApiPermissionServerlessRestApi/Properties/SourceArn/Fn::Sub/0").asString()
                .endsWith("/*/GET/a"));
    }

    @Test
    void theSharedApiHasTheConditionAndTagsOfItsFunctions() throws Exception {
        JsonNode resources = expandAll("""
                "Fn":{"Type":"AWS::Serverless::Function","Condition":"On","DeletionPolicy":"Retain","Properties":{
                  "Tags":{"team":"a"},"PropagateTags":true,"Events":{"A":%s}}}"""
                .formatted(event("/a", "get", "").replace("\"Api\"}", "\"ServerlessRestApi\"}")));
        for (String id : new String[] {"ServerlessRestApi", "ServerlessRestApiProdStage"}) {
            assertEquals("On", resources.path(id).path("Condition").asString(), id);
            assertEquals("Retain", resources.path(id).path("DeletionPolicy").asString(), id);
            assertEquals("[{\"Key\":\"team\",\"Value\":\"a\"}]",
                    resources.path(id).at("/Properties/Tags").toString(), id);
        }
    }

    @Test
    void anotherResourceWithTheIdOfTheSharedApiIsKept() throws Exception {
        JsonNode resources = expandAll("""
                "ServerlessRestApi":{"Type":"AWS::SNS::Topic"},
                "Fn":{"Type":"AWS::Serverless::Function","Properties":{"Events":{"A":%s}}}"""
                .formatted(event("/a", "get", "").replace("\"RestApiId\":{\"Ref\":\"Api\"},", "")));
        assertEquals("AWS::SNS::Topic", resources.at("/ServerlessRestApi/Type").asString());
        assertTrue(resources.at("/ServerlessRestApi2/Properties/Body/paths/~1a").has("get"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "\"DefinitionUri\":\"s3://b/k\",\"MergeDefinitions\":true | `` | Cannot set 'MergeDefinitions'",
        "\"DefinitionBody\":{\"Ref\":\"Name\"},\"MergeDefinitions\":true | `` | need a 'DefinitionBody' with a map",
        "\"Name\":\"a\" | ,\"Auth\":{\"Authorizer\":\"Jwt\"} | because it wasn't defined in the API's Authorizers",
        "\"Name\":\"a\" | ,\"Auth\":{\"Authorizer\":\"NONE\"} | 'NONE' is only a valid value",
        "\"Name\":\"a\" | ,\"Auth\":{\"authorizer\":\"AWS_IAM\"} | Unsupported Auth property: authorizer",
        "\"Name\":\"a\" | ,\"Auth\":{\"ApiKeyRequired\":false} | Unable to set ApiKeyRequired [False]",
        "\"Name\":\"a\" | ,\"Auth\":{\"AuthorizationScopes\":[\"s\"]} | works only when Authorizer is set",
        "\"Name\":\"a\" | ,\"Auth\":\"AWS_IAM\" | Property 'Auth' should be a map",
        "\"Name\":\"a\" | ,\"RequestParameters\":[\"header.X\"] | Invalid value for 'RequestParameters'",
        "\"DefinitionBody\":{\"swagger\":\"2.0\",\"paths\":{}} | "
                + ",\"Auth\":{\"OverrideApiAuth\":true,\"Authorizer\":\"AWS_IAM\"} | has no operation get /a",
        "\"DefinitionBody\":{\"swagger\":\"2.0\",\"paths\":{}} | ,\"Auth\":{\"OverrideApiAuth\":true} "
                + "| Must define one of: Authorizer",
        "\"DefinitionBody\":{\"swagger\":\"2.0\",\"paths\":{\"/a\":{\"Fn::If\":[\"On\",{},{}]}}},"
                + "\"MergeDefinitions\":true | `` | 'DefinitionBody.paths./a' should be a map",
    })
    void whatSamCannotApplyIsRefused(String api, String event, String message) {
        assertRefused(() -> expand(api, "\"A\":" + event("/a", "get", event == null ? "" : event)), message);
    }

    @Test
    void twoEventsForOneOperationAndAnUnknownApiAreRefused() {
        assertRefused(() -> expand("\"Name\":\"a\"", "\"A\":" + event("/a", "get", "") + ",\"B\":"
                + event("/a", "GET", "")), "API method \"get\" defined multiple times for path \"/a\"");
        assertRefused(() -> expand("\"Name\":\"a\"", "\"A\":" + event("/a", "get", "").replace("Api\"}", "Other\"}")),
                "RestApiId must be a valid reference to an 'AWS::Serverless::Api'");
    }

    private static void assertRefused(Executable expansion, String message) {
        AwsException refused = assertThrows(AwsException.class, expansion);
        assertEquals("ValidationError", refused.getErrorCode());
        assertTrue(refused.getMessage().contains(message), refused.getMessage());
    }

    private static String event(String path, String method, String more) {
        return "{\"Type\":\"Api\",\"Properties\":{\"RestApiId\":{\"Ref\":\"Api\"},\"Path\":\"" + path
                + "\",\"Method\":\"" + method + "\"" + more + "}}";
    }

    private JsonNode expand(String api, String events) throws Exception {
        return expandAll("""
                "Api":{"Type":"AWS::Serverless::Api","Properties":{%s}},
                "Fn":{"Type":"AWS::Serverless::Function","Properties":{"Events":{%s}}}""".formatted(api, events));
    }

    private JsonNode expandImplicit(String globals, String events) throws Exception {
        return processor.expandSamTemplate(mapper.readTree("""
                {"Transform":"AWS::Serverless-2016-10-31","Globals":{"Api":{%s}},"Resources":{
                  "Fn":{"Type":"AWS::Serverless::Function","Properties":{"Events":{%s}}}}}
                """.formatted(globals, events))).path("Resources");
    }

    private JsonNode expandAll(String resources) throws Exception {
        return processor.expandSamTemplate(mapper.readTree("""
                {"Transform":"AWS::Serverless-2016-10-31","Parameters":{"Name":{"Type":"String"}},
                 "Conditions":{"On":{"Fn::Equals":["a","a"]},"Live":{"Fn::Equals":["a","a"]}},"Resources":{%s}}
                """.formatted(resources)), Map.of("Name", "live")).path("Resources");
    }
}
