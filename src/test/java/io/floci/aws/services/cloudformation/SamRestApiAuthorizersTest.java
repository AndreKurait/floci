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

/** The {@code Auth.Authorizers} of an {@code AWS::Serverless::Api}, and the operations they guard. */
class SamRestApiAuthorizersTest {

    private static final String COGNITO = "\"Pool\":{\"UserPoolArn\":\"arn:pool\",\"AuthorizationScopes\":[\"read\"]}";
    private static final String TOKEN = "\"Token\":{\"FunctionArn\":\"arn:fn\"}";
    private static final String OPERATION = "{\"x-amazon-apigateway-integration\":{\"type\":\"mock\"}%s}";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final SamTransformProcessor processor = new SamTransformProcessor(mapper);

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "{\"UserPoolArn\":\"arn:pool\"} | Authorization | cognito_user_pools "
                + "| {\"type\":\"cognito_user_pools\",\"providerARNs\":[\"arn:pool\"]}",
        "{\"UserPoolArn\":[\"arn:a\",{\"Fn::GetAtt\":[\"P\",\"Arn\"]}],\"Identity\":{\"Header\":\"X-Id\","
                + "\"ValidationExpression\":\"app-.*\"}} | X-Id | cognito_user_pools "
                + "| {\"type\":\"cognito_user_pools\",\"providerARNs\":[\"arn:a\",{\"Fn::GetAtt\":[\"P\",\"Arn\"]}],"
                + "\"identityValidationExpression\":\"app-.*\"}",
        "{\"FunctionArn\":\"arn:fn\",\"FunctionInvokeRole\":\"NONE\"} | Authorization | custom "
                + "| {\"type\":\"token\",\"authorizerUri\":URI}",
        "{\"FunctionArn\":\"arn:fn\",\"FunctionPayloadType\":\"TOKEN\",\"FunctionInvokeRole\":\"arn:role\","
                + "\"Identity\":{\"Header\":\"X-Id\",\"ReauthorizeEvery\":20,\"ValidationExpression\":\"Bearer .*\"}} "
                + "| X-Id | custom | {\"type\":\"token\",\"authorizerUri\":URI,\"authorizerCredentials\":\"arn:role\","
                + "\"authorizerResultTtlInSeconds\":20,\"identityValidationExpression\":\"Bearer .*\"}",
        "{\"FunctionArn\":\"arn:fn\",\"FunctionPayloadType\":{\"Ref\":\"Kind\"},\"Identity\":{\"Headers\":[\"X-A\"],"
                + "\"QueryStrings\":[\"q\"],\"StageVariables\":[\"v\"],\"Context\":[\"path\"]}} | Unused | custom "
                + "| {\"type\":\"request\",\"authorizerUri\":URI,\"identitySource\":\"method.request.header.X-A, "
                + "method.request.querystring.q, stageVariables.v, context.path\"}",
        "{\"FunctionArn\":\"arn:fn\",\"FunctionPayloadType\":\"REQUEST\",\"Identity\":{\"ReauthorizeEvery\":0}} "
                + "| Unused | custom | {\"type\":\"request\",\"authorizerUri\":URI,\"authorizerResultTtlInSeconds\":0}",
    })
    void anAuthorizerIsASchemeOfTheDefinition(String authorizer, String header, String authType, String definition)
            throws Exception {
        String uri = "{\"Fn::Sub\":[\"arn:${AWS::Partition}:apigateway:${AWS::Region}:lambda:path/2015-03-31/functions/"
                + "${AuthorizerArn}/invocations\",{\"AuthorizerArn\":\"arn:fn\"}]}";
        JsonNode scheme = expand("\"Authorizers\":{\"Custom\":" + authorizer + "}", "", "")
                .at("/Api/Properties/Body/securityDefinitions/Custom");
        assertEquals(mapper.readTree("""
                {"type":"apiKey","in":"header","name":"%s","x-amazon-apigateway-authtype":"%s",
                 "x-amazon-apigateway-authorizer":%s}
                """.formatted(header, authType, definition.replace("URI", uri))), scheme);
    }

    @Test
    void apiGatewayMayCallTheFunctionUnlessTheAuthorizerSaysOtherwise() throws Exception {
        JsonNode resources = expand("\"Authorizers\":{" + COGNITO + "," + TOKEN
                + ",\"Quiet\":{\"FunctionArn\":\"arn:q\",\"DisableFunctionDefaultPermissions\":true}}", "", "");
        JsonNode permission = resources.path("ApiTokenAuthorizerPermission");
        assertEquals("AWS::Lambda::Permission", permission.path("Type").asString());
        assertEquals("On", permission.path("Condition").asString());
        assertEquals("arn:fn", permission.at("/Properties/FunctionName").asString());
        assertTrue(permission.at("/Properties/SourceArn/Fn::Sub/0").asString().endsWith(":${__ApiId__}/authorizers/*"));
        assertFalse(resources.has("ApiPoolAuthorizerPermission"));
        assertFalse(resources.has("ApiQuietAuthorizerPermission"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "Pool | `` | [{\"Pool\":[\"read\"]}]",
        "Pool | `,\"Auth\":{\"AuthorizationScopes\":[\"write\"],\"Authorizer\":\"Pool\"}` | [{\"Pool\":[\"write\"]}]",
        "Pool | `,\"Auth\":{\"Authorizer\":\"Pool\",\"AuthorizationScopes\":[]}` | [{\"Pool\":[]}]",
        "Pool | `,\"Auth\":{\"Authorizer\":\"Token\"}` | [{\"Token\":[]}]",
        "Pool | `,\"Auth\":{\"Authorizer\":\"AWS_IAM\"}` | [{\"AWS_IAM\":[]}]",
        "Pool | `,\"Auth\":{\"Authorizer\":\"NONE\"}` | []",
        "Token | `,\"Auth\":{\"ApiKeyRequired\":true}` | [{\"api_key\":[]},{\"Token\":[]}]",
        "AWS_IAM | `,\"Auth\":{\"Authorizer\":\"Pool\"}` | [{\"Pool\":[\"read\"]}]",
        "`` | `,\"Auth\":{\"Authorizer\":\"Pool\"}` | [{\"Pool\":[\"read\"]}]",
    })
    void anOperationHasTheAuthorizerItsEventNamesOrElseTheDefault(String defaultAuthorizer, String event,
                                                                  String security) throws Exception {
        String auth = "\"Authorizers\":{" + COGNITO + "," + TOKEN + "}"
                + (defaultAuthorizer.isEmpty() ? "" : ",\"DefaultAuthorizer\":\"" + defaultAuthorizer + "\"");
        JsonNode body = expand(auth, "", event).at("/Api/Properties/Body");
        assertEquals(security, body.at("/paths/~1a/get/security").toString());
        assertTrue(body.at("/securityDefinitions").has("Pool"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "`` | [{\"Token\":[]},{\"api_key\":[]}]",
        ",\"AddDefaultAuthorizerToCorsPreflight\":false | [{\"api_key\":[]}]",
        ",\"AddApiKeyRequiredToCorsPreflight\":false | [{\"Token\":[]}]",
        ",\"AddDefaultAuthorizerToCorsPreflight\":false,\"AddApiKeyRequiredToCorsPreflight\":false | ``",
    })
    void onlyOptionsCanGoWithoutTheDefaults(String flags, String options) throws Exception {
        String auth = "\"Authorizers\":{" + TOKEN + "},\"DefaultAuthorizer\":\"Token\",\"ApiKeyRequired\":true" + flags;
        JsonNode paths = expand(auth, definition("\"swagger\":\"2.0\"", ""), "")
                .at("/Api/Properties/Body/paths/~1a");
        assertEquals(options, paths.path("options").has("security")
                ? paths.at("/options/security").toString() : "");
        assertEquals("[{\"Token\":[]},{\"api_key\":[]}]", paths.at("/get/security").toString());
    }

    @Test
    void anAuthorizerReplacesASchemeOfItsNameInTheDefinition() throws Exception {
        String schemes = ",\"components\":{\"securitySchemes\":{\"Token\":{\"type\":\"apiKey\",\"in\":\"header\","
                + "\"name\":\"x-api-key\"}}}";
        JsonNode body = expand("\"Authorizers\":{" + TOKEN + "}", definition("\"openapi\":\"3.0.1\"" + schemes,
                ",\"security\":[{\"Token\":[]}]"), "").at("/Api/Properties/Body");
        assertEquals("custom", body.at("/components/securitySchemes/Token/x-amazon-apigateway-authtype").asString());
        assertFalse(body.has("securityDefinitions"));
        assertEquals("[{\"Token\":[]}]", body.at("/paths/~1a/get/security").toString());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        ",\"security\":[{\"own\":[]}] | ``",
        "`` | ,\"security\":[{\"own\":[]}]",
    })
    void anOperationThatWouldLoseItsOnlyAuthorizerIsRefused(String operation, String root) {
        String schemes = "\"openapi\":\"3.0.1\",\"components\":{\"securitySchemes\":{\"own\":{\"type\":\"apiKey\","
                + "\"in\":\"header\",\"name\":\"Authorization\",\"x-amazon-apigateway-authorizer\":"
                + "{\"type\":\"token\",\"authorizerUri\":\"arn:fn\"}}}}" + root;
        assertRefused("\"Authorizers\":{" + TOKEN + "}", definition(schemes, operation),
                "replace those in components.securitySchemes");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        // An API key is no authorizer.
        "\"ApiKeyRequired\":true | \"own\":%s | %s | no authorizer is left to guard a get operation",
        "\"ApiKeyRequired\":true | \"own\":{\"Fn::If\":[\"On\",{},{}]} | %s | no authorizer is left",
        "\"Authorizers\":{%s},\"DefaultAuthorizer\":\"Token\" | \"own\":%s | %s | ``",
        "\"DefaultAuthorizer\":\"AWS_IAM\" | \"own\":%s | %s | ``",
        // A key may give way to another guard, and a scheme that only documents guards nothing.
        "\"ApiKeyRequired\":true | \"own\":{\"type\":\"apiKey\",\"in\":\"header\",\"name\":\"X-API-Key\"} | %s | ``",
        "\"ApiKeyRequired\":true | \"own\":{\"type\":\"http\",\"scheme\":\"bearer\"} | %s | ``",
        "\"ApiKeyRequired\":true | \"own\":%s | {\"Fn::If\":[\"On\",{\"Fn::If\":[\"On\",%s,{}]},{}]} "
                + "| hides which of them",
        "\"ApiKeyRequired\":true | \"Fn::If\":[\"On\",{\"own\":%s},{}] | %s | must be written inline",
    })
    void aReplacedAuthorizerLeavesNoOperationToAnApiKey(String auth, String scheme, String get, String message)
            throws Exception {
        String own = "{\"type\":\"apiKey\",\"in\":\"header\",\"name\":\"Authorization\","
                + "\"x-amazon-apigateway-authorizer\":{\"type\":\"token\",\"authorizerUri\":\"arn:fn\"}}";
        String definition = "\"DefinitionBody\":{\"openapi\":\"3.0.1\",\"components\":{\"securitySchemes\":{"
                + scheme.replace("%s", own) + "}},\"paths\":{\"/a\":{\"get\":"
                + get.replace("%s", OPERATION.formatted(",\"security\":[{\"own\":[]}]")) + "}}},";
        if (message.isEmpty()) {
            JsonNode body = expand(auth.replace("%s", TOKEN), definition, "").at("/Api/Properties/Body");
            assertFalse(body.at("/components/securitySchemes").has("own"), body.toString());
        } else {
            assertRefused(auth, definition, message);
        }
    }

    @Test
    void anIntrinsicFunctionCannotHideALostRequirement() {
        String schemes = "\"openapi\":\"3.0.1\",\"components\":{\"securitySchemes\":{\"own\":{\"type\":\"apiKey\","
                + "\"in\":\"header\",\"name\":\"Authorization\",\"x-amazon-apigateway-authtype\":\"custom\"}}},"
                + "\"securityDefinitions\":{\"other\":{\"type\":\"apiKey\",\"in\":\"header\",\"name\":\"x-api-key\"}}";
        for (String security : new String[] {"{\"Fn::If\":[\"On\",[{\"own\":[]}],[]]}",
            "[{\"Fn::If\":[\"On\",{\"own\":[]},{\"Ref\":\"AWS::NoValue\"}]}]"}) {
            assertRefused("", definition(schemes, ",\"security\":" + security), "hides which of them");
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "[] , \"DefaultAuthorizer\":\"A\" | DefaultAuthorizer because 'A' was not defined",
        "[\"A\"] | Auth.Authorizers must be a map",
        "{\"A\":\"arn:fn\"} | Auth.Authorizers.A must be a map",
        "{\"A\":{\"Identity\":{}}} | must define either UserPoolArn or FunctionArn",
        "{\"A\":{\"UserPoolArn\":\"p\",\"FunctionArn\":\"f\"}} | must define either UserPoolArn or FunctionArn",
        "{\"NONE\":{\"FunctionArn\":\"f\"}} | cannot define an authorizer called NONE",
        "{\"AWS_IAM\":{\"FunctionArn\":\"f\"}} | cannot define an authorizer called AWS_IAM",
        "{\"A\":{\"UserPoolArn\":\"p\",\"FunctionInvokeRole\":\"r\"}} | Authorizers.A property: FunctionInvokeRole",
        "{\"A\":{\"FunctionArn\":\"f\",\"FunctionPayloadType\":\"JWT\"}} | invalid 'FunctionPayloadType'",
        "{\"A\":{\"FunctionArn\":\"f\",\"FunctionPayloadType\":\"REQUEST\"}} | must specify Identity",
        "{\"A\":{\"FunctionArn\":\"f\",\"FunctionPayloadType\":\"REQUEST\",\"Identity\":{\"ReauthorizeEvery\":5}}} "
                + "| must specify Identity",
        "{\"A\":{\"FunctionArn\":\"f\",\"FunctionPayloadType\":\"REQUEST\",\"Identity\":{\"Headers\":[\"H\"],"
                + "\"ValidationExpression\":\"x\"}}} | Authorizers.A.Identity property: ValidationExpression",
        "{\"A\":{\"FunctionArn\":\"f\",\"Identity\":{\"Headers\":[\"H\"]}}} | Authorizers.A.Identity property: Headers",
        "{\"A\":{\"FunctionArn\":\"f\",\"FunctionPayloadType\":\"REQUEST\",\"Identity\":{\"Headers\":\"H\"}}} "
                + "| Identity.Headers must be a list",
        "{\"A\":{\"UserPoolArn\":\"p\",\"AuthorizationScopes\":\"s\"}} | AuthorizationScopes must be a list",
        "{\"A\":{\"FunctionArn\":\"f\",\"DisableFunctionDefaultPermissions\":\"true\"}} | must be a boolean",
    })
    void whatSamRefusesOrDropsFromAnAuthorizerIsRefused(String authorizers, String message) {
        assertRefused("\"Authorizers\":" + authorizers, "", message);
    }

    private void assertRefused(String auth, String definition, String message) {
        AwsException refused = assertThrows(AwsException.class, () -> expand(auth, definition, ""));
        assertEquals("ValidationError", refused.getErrorCode());
        assertTrue(refused.getMessage().contains(message), refused.getMessage());
    }

    private static String definition(String document, String get) {
        return "\"DefinitionBody\":{" + document + ",\"paths\":{\"/a\":{\"get\":" + OPERATION.formatted(get)
                + ",\"options\":" + OPERATION.formatted("") + "}}},";
    }

    private JsonNode expand(String auth, String definition, String event) throws Exception {
        return processor.expandSamTemplate(mapper.readTree("""
                {"Transform":"AWS::Serverless-2016-10-31","Parameters":{"Kind":{"Type":"String"}},
                 "Conditions":{"On":{"Fn::Equals":["a","a"]}},"Resources":{
                  "Api":{"Type":"AWS::Serverless::Api","Condition":"On","Properties":{%s"Auth":{%s}}},
                  "Fn":{"Type":"AWS::Serverless::Function","Properties":{"Events":{"A":{"Type":"Api",
                    "Properties":{"RestApiId":{"Ref":"Api"},"Path":"/a","Method":"get"%s}}}}}}}
                """.formatted(definition, auth, event)), Map.of("Kind", "REQUEST")).path("Resources");
    }
}
