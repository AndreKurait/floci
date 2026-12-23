package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.StreamSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the settings of an {@code AWS::Serverless::HttpApi} and of the events bound to it expand into. */
class SamHttpApiTransformTest {

    private static final String CODE = "\"Runtime\":\"python3.12\",\"Handler\":\"index.handler\","
            + "\"InlineCode\":\"def handler(e,c): return {}\",";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final SamTransformProcessor processor = new SamTransformProcessor(mapper);

    @Test
    void settingsReachTheApiAndItsStage() throws Exception {
        JsonNode resources = expand("""
                "StageName":{"Ref":"Name"},"StageVariables":{"table":{"Ref":"Name"}},
                "AccessLogSettings":{"DestinationArn":"arn","Format":"$context.requestId"},
                "DefaultRouteSettings":{"ThrottlingBurstLimit":5},"FailOnWarnings":true,
                "RouteSettings":{"GET /a":{"ThrottlingBurstLimit":1,"ThrottlingRateLimit":2}},
                "DisableExecuteApiEndpoint":true,"Tags":{"team":"api"},
                "CorsConfiguration":{"AllowOrigins":["https://a.test"],"MaxAge":9}""", """
                "A":{"Type":"HttpApi","Properties":{"ApiId":{"Ref":"Api"},"Path":"/a","Method":"get",
                  "TimeoutInMillis":900,"PayloadFormatVersion":1.0,"RouteSettings":{"ThrottlingBurstLimit":3}}},
                "Rest":{"Type":"HttpApi","Properties":{"ApiId":{"Ref":"Api"},
                  "RouteSettings":{"DetailedMetricsEnabled":true}}}""");

        JsonNode api = resources.at("/Api/Properties");
        assertTrue(api.path("DisableExecuteApiEndpoint").asBoolean());
        assertTrue(api.path("FailOnWarnings").asBoolean());
        assertEquals("{\"team\":\"api\",\"httpapi:createdBy\":\"SAM\"}", api.path("Tags").toString());
        assertEquals("{\"AllowOrigins\":[\"https://a.test\"],\"MaxAge\":9}", api.path("CorsConfiguration").toString());

        JsonNode stage = resources.at("/ApiApiDefaultStage/Properties");
        assertEquals("{\"Ref\":\"Name\"}", stage.path("StageName").toString());
        assertEquals("{\"table\":{\"Ref\":\"Name\"}}", stage.path("StageVariables").toString());
        assertEquals("$context.requestId", stage.at("/AccessLogSettings/Format").asString());
        assertEquals(5, stage.at("/DefaultRouteSettings/ThrottlingBurstLimit").asInt());
        assertEquals("{\"GET /a\":{\"ThrottlingBurstLimit\":3,\"ThrottlingRateLimit\":2},"
                + "\"$default\":{\"DetailedMetricsEnabled\":true}}", stage.path("RouteSettings").toString());
        assertEquals(api.path("Tags"), stage.path("Tags"));

        assertEquals(900, resources.at("/ApiIntegrationFn/Properties/TimeoutInMillis").asInt());
        assertEquals("\"1.0\"", resources.at("/ApiIntegrationFn/Properties/PayloadFormatVersion").toString());
        assertEquals("\"2.0\"", resources.at("/ApiIntegrationFn2/Properties/PayloadFormatVersion").toString());
        assertEquals("GET /a", resources.at("/ApiRouteFnA/Properties/RouteKey").asString());
        assertEquals("$default", resources.at("/ApiRouteFnDefault/Properties/RouteKey").asString());
        assertTrue(resources.at("/FnHttpApiPermissionApi2/Properties/SourceArn/Fn::Sub/0").asString()
                .endsWith("${__ApiId__}/*/*"));
    }

    @Test
    void anApiWithoutSettingsKeepsTheDefaultStage() throws Exception {
        JsonNode resources = expand("\"Name\":\"api\"", "");

        JsonNode stage = resources.at("/ApiApiDefaultStage/Properties");
        assertEquals("$default", stage.path("StageName").asString());
        assertEquals("[\"ApiId\",\"StageName\",\"AutoDeploy\",\"Tags\"]",
                mapper.valueToTree(stage.propertyNames()).toString());
        assertEquals("{\"httpapi:createdBy\":\"SAM\"}", resources.at("/Api/Properties/Tags").toString());
        assertFalse(resources.at("/Api/Properties").has("CorsConfiguration"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "\"StageName\":\"prod\" | ApiprodStage",
        "\"StageName\":{\"Ref\":\"Name\"} | ApiliveStage",
        "\"StageName\":\"my-stage\" | ApiStagea9d64949ee",
        "\"StageName\":{\"Fn::Sub\":\"${AWS::StackName}\"} | ApiStage",
        "\"Name\":\"api\" | ApiApiGatewayDefaultStage",
    })
    void theStageAnswersToTheNamesSamGivesIt(String properties, String samId) throws Exception {
        JsonNode resources = processor.expandSamTemplate(mapper.readTree("""
                {"Transform":"AWS::Serverless-2016-10-31","Parameters":{"Name":{"Type":"String"}},"Resources":{
                  "Api":{"Type":"AWS::Serverless::HttpApi","Properties":{%s}},
                  "Mapping":{"Type":"AWS::ApiGatewayV2::ApiMapping","DependsOn":"%s","Properties":{
                    "Stage":{"Ref":"Api.Stage"},"ApiMappingKey":{"Ref":"%s"}}}}}
                """.formatted(properties, samId, samId)), Map.of("Name", "live")).path("Resources");

        assertEquals("ApiApiDefaultStage", resources.at("/Mapping/DependsOn").asString());
        assertEquals("ApiApiDefaultStage", resources.at("/Mapping/Properties/Stage/Ref").asString());
        assertEquals("ApiApiDefaultStage", resources.at("/Mapping/Properties/ApiMappingKey/Ref").asString());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "true | {\"AllowOrigins\":[\"*\"]}",
        "\"https://a.test\" | {\"AllowOrigins\":[\"https://a.test\"]}",
        "{\"Ref\":\"Name\"} | {\"AllowOrigins\":[{\"Ref\":\"Name\"}]}",
        "{\"Fn::If\":[\"On\",{\"MaxAge\":1},{\"MaxAge\":2}]} | {\"Fn::If\":[\"On\",{\"MaxAge\":1},{\"MaxAge\":2}]}",
    })
    void corsTakesTheShortForms(String cors, String expected) throws Exception {
        assertEquals(expected, expand("\"CorsConfiguration\":" + cors, "")
                .at("/Api/Properties/CorsConfiguration").toString());
    }

    @Test
    void anEventSetsWhatItAsksForOnTheOperationItIsMergedInto() throws Exception {
        JsonNode resources = expand("""
                "DefinitionBody":{"openapi":"3.0.1","paths":{"/a":{"get":{}},
                  "$default":{"x-amazon-apigateway-any-method":{}}}}""", """
                "A":{"Type":"HttpApi","Properties":{"ApiId":{"Ref":"Api"},"Path":"/a","Method":"GET",
                  "TimeoutInMillis":{"Ref":"Name"},"PayloadFormatVersion":"1.0"}},
                "Rest":{"Type":"HttpApi","Properties":{"ApiId":{"Ref":"Api"}}}""");

        JsonNode paths = resources.at("/Api/Properties/Body/paths");
        JsonNode integration = paths.at("/~1a/get/x-amazon-apigateway-integration");
        assertEquals("Name", integration.at("/timeoutInMillis/Ref").asString());
        assertEquals("1.0", integration.path("payloadFormatVersion").asString());
        assertEquals("aws_proxy", paths.path("$default").path("x-amazon-apigateway-any-method")
                .path("x-amazon-apigateway-integration").path("type").asString());
        assertFalse(resources.has("ApiRouteFnDefault"));
    }

    @Test
    void whatAConditionalApiExpandsIntoSharesItsConditionAndPolicies() throws Exception {
        JsonNode template = expandAll("""
                "Api":{"Type":"AWS::Serverless::HttpApi","Condition":"Live","DeletionPolicy":"Retain",
                  "UpdateReplacePolicy":"Delete","Properties":{"Auth":{"Authorizers":{"Jwt":{
                    "IdentitySource":"$request.header.A","JwtConfiguration":{"issuer":"i","audience":["a"]}}}}}},
                "Fn":{"Type":"AWS::Serverless::Function","Condition":"On","Properties":{%1$s"Events":{
                  "A":{"Type":"HttpApi","Properties":{"ApiId":{"Ref":"Api"},"Path":"/a","Method":"GET"}}}}},
                "Other":{"Type":"AWS::Serverless::Function","Properties":{%1$s"Events":{
                  "B":{"Type":"HttpApi","Properties":{"ApiId":{"Ref":"Api"},"Path":"/b","Method":"GET"}}}}}"""
                .formatted(CODE));

        JsonNode resources = template.path("Resources");
        String both = resources.at("/ApiRouteFnA/Condition").asString();
        assertEquals("{\"Fn::And\":[{\"Condition\":\"On\"},{\"Condition\":\"Live\"}]}",
                template.path("Conditions").path(both).toString());
        for (String ofBoth : List.of("ApiIntegrationFn", "FnHttpApiPermissionApi")) {
            assertEquals(both, resources.path(ofBoth).path("Condition").asString(), ofBoth);
        }
        for (String ofTheApi : List.of("Api", "ApiApiDefaultStage", "ApiJwtAuthorizer", "ApiIntegrationOther",
                "ApiRouteOtherB", "OtherHttpApiPermissionApi")) {
            assertEquals("Live", resources.path(ofTheApi).path("Condition").asString(), ofTheApi);
            assertEquals("Retain", resources.path(ofTheApi).path("DeletionPolicy").asString(), ofTheApi);
            assertEquals("Delete", resources.path(ofTheApi).path("UpdateReplacePolicy").asString(), ofTheApi);
        }
    }

    @Test
    void whatAConditionalFunctionAddsToTheApiIsLeftOutWithIt() throws Exception {
        JsonNode resources = expandAll("""
                "Api":{"Type":"AWS::Serverless::HttpApi","Properties":{
                  "RouteSettings":{"GET /a":{"ThrottlingRateLimit":2}},
                  "DefinitionBody":{"openapi":"3.0.1","paths":{"/a":{"get":{}}}}}},
                "Blue":{"Type":"AWS::Serverless::Function","Condition":"On","Properties":{%1$s"Events":{
                  "A":{"Type":"HttpApi","Properties":{"ApiId":{"Ref":"Api"},"Path":"/a","Method":"GET",
                    "RouteSettings":{"ThrottlingBurstLimit":3}}}}}},
                "Green":{"Type":"AWS::Serverless::Function","Condition":"Live","Properties":{%1$s"Events":{
                  "A":{"Type":"HttpApi","Properties":{"ApiId":{"Ref":"Api"},"Path":"/a","Method":"GET"}}}}}"""
                .formatted(CODE)).path("Resources");

        assertEquals("{\"Fn::If\":[\"On\",{\"ThrottlingRateLimit\":2,\"ThrottlingBurstLimit\":3},"
                + "{\"ThrottlingRateLimit\":2}]}",
                resources.at("/ApiApiDefaultStage/Properties/RouteSettings/GET ~1a").toString());
        JsonNode operation = resources.at("/Api/Properties/Body/paths/~1a/get");
        JsonNode integration = operation.at("/x-amazon-apigateway-integration/Fn::If");
        assertEquals("Live", integration.path(0).asString());
        assertTrue(integration.path(1).path("uri").toString().contains("Green"), integration.toString());
        assertEquals("On", integration.path(2).path("Fn::If").path(0).asString());
        assertTrue(integration.path(2).path("Fn::If").path(1).path("uri").toString().contains("Blue"));
        assertEquals("{\"Ref\":\"AWS::NoValue\"}", integration.path(2).path("Fn::If").path(2).toString());
        assertEquals("On", resources.at("/BlueHttpApiPermissionApi/Condition").asString());
    }

    @Test
    void anOperationKeepsItsOwnIntegrationWithoutTheConditionalFunction() throws Exception {
        String own = "{\"type\":\"http_proxy\",\"uri\":\"https://a.test\",\"timeoutInMillis\":1000}";
        JsonNode resources = expandAll("""
                "Api":{"Type":"AWS::Serverless::HttpApi","Properties":{"DefinitionBody":{"openapi":"3.0.1","paths":{
                  "/a":{"get":{"x-amazon-apigateway-integration":%2$s}}}}}},
                "Fn":{"Type":"AWS::Serverless::Function","Condition":"On","Properties":{%1$s"Events":{
                  "A":{"Type":"HttpApi","Properties":{"ApiId":{"Ref":"Api"},"Path":"/a","Method":"GET",
                    "TimeoutInMillis":2000}}}}}""".formatted(CODE, own)).path("Resources");

        JsonNode integration = resources.at(
                "/Api/Properties/Body/paths/~1a/get/x-amazon-apigateway-integration/Fn::If");
        assertEquals("On", integration.path(0).asString());
        assertEquals(own.replace("1000", "2000"), integration.path(1).toString());
        assertEquals(own, integration.path(2).toString());
    }

    @Test
    void anOperationThatAConditionalFunctionOpensHasNoIntegrationWithoutIt() throws Exception {
        String event = """
                "Events":{"A":{"Type":"HttpApi","Properties":{"ApiId":{"Ref":"Api"},"Path":"/a","Method":"GET",
                  "Auth":{"Authorizer":"NONE"}}}}}}""";
        JsonNode operation = expandAll("""
                "Api":{"Type":"AWS::Serverless::HttpApi","Properties":{
                  "Auth":{"EnableIamAuthorizer":true,"DefaultAuthorizer":"AWS_IAM"},
                  "DefinitionBody":{"openapi":"3.0.1","paths":{"/a":{"get":{"security":[{"AWS_IAM":[]}],
                    "x-amazon-apigateway-integration":{"type":"http_proxy","uri":"https://a.test"}}}}}}},
                "Fn":{"Type":"AWS::Serverless::Function","Condition":"On","Properties":{%1$s%2$s,
                "Other":{"Type":"AWS::Serverless::Function","Condition":"Live","Properties":{%1$s%2$s"""
                .formatted(CODE, event)).at("/Resources/Api/Properties/Body/paths/~1a/get");

        assertEquals("[]", operation.path("security").toString());
        JsonNode other = operation.at("/x-amazon-apigateway-integration/Fn::If");
        assertEquals("Live", other.path(0).asString());
        assertEquals("On", other.at("/2/Fn::If/0").asString());
        assertEquals("https://a.test", other.at("/2/Fn::If/1/uri").asString());
        assertEquals("{\"Ref\":\"AWS::NoValue\"}", other.at("/2/Fn::If/2").toString());
    }

    @Test
    void eventsWithoutAnApiShareOne() throws Exception {
        JsonNode resources = expandAll("""
                "One":{"Type":"AWS::Serverless::Function","Properties":{%1$s"PropagateTags":true,"Tags":{"team":"api"},
                  "Events":{"A":{"Type":"HttpApi","Properties":{"Path":"/a","Method":"GET"}}}}},
                "Two":{"Type":"AWS::Serverless::Function","Condition":"On","DeletionPolicy":"Retain",
                  "Properties":{%1$s"Tags":{"two":"2"},"Events":{"Rest":{"Type":"HttpApi"}}}}"""
                .formatted(CODE)).path("Resources");

        JsonNode api = resources.path("ServerlessHttpApi");
        assertEquals("AWS::ApiGatewayV2::Api", api.path("Type").asString());
        assertEquals("AWS::StackName", api.at("/Properties/Name/Ref").asString());
        assertEquals("{\"team\":\"api\",\"httpapi:createdBy\":\"SAM\"}", api.at("/Properties/Tags").toString());
        assertFalse(api.has("Condition"));
        assertEquals("Retain", api.path("DeletionPolicy").asString());
        assertEquals("GET /a", resources.at("/ServerlessHttpApiRouteOneA/Properties/RouteKey").asString());
        assertEquals("$default", resources.at("/ServerlessHttpApiRouteTwoDefault/Properties/RouteKey").asString());
        assertEquals("On", resources.at("/ServerlessHttpApiRouteTwoDefault/Condition").asString());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', nullValues = "null", value = {
        "On | On | On | null",
        "On | Live | ServerlessHttpApiCondition | {\"Fn::Or\":[{\"Condition\":\"Live\"},{\"Condition\":\"On\"}]}",
    })
    void anApiThatOnlyConditionalFunctionsShareIsConditional(String first, String second, String condition,
                                                             String definition) throws Exception {
        JsonNode template = expandAll("""
                "One":{"Type":"AWS::Serverless::Function","Condition":"%2$s","Properties":{%1$s
                  "Events":{"A":{"Type":"HttpApi","Properties":{"Path":"/a","Method":"GET"}}}}},
                "Two":{"Type":"AWS::Serverless::Function","Condition":"%3$s","Properties":{%1$s
                  "Events":{"B":{"Type":"HttpApi","Properties":{"Path":"/b","Method":"GET"}}}}}"""
                .formatted(CODE, first, second));

        assertEquals(condition, template.at("/Resources/ServerlessHttpApi/Condition").asString());
        assertEquals(condition, template.at("/Resources/ServerlessHttpApiApiDefaultStage/Condition").asString());
        assertEquals(definition == null, template.path("Conditions").path(condition).has("Fn::Equals"));
        if (definition != null) {
            assertEquals(definition, template.path("Conditions").path(condition).toString());
        }
    }

    @Test
    void aDomainExpandsIntoItsNameMappingsAndRecords() throws Exception {
        JsonNode resources = expandAll("""
                "Api":{"Type":"AWS::Serverless::HttpApi","Condition":"On","Properties":{"StageName":"live","Domain":{
                  "DomainName":{"Ref":"Name"},"CertificateArn":"arn:c","OwnershipVerificationCertificateArn":"arn:o",
                  "SecurityPolicy":"TLS_1_2","BasePath":["/orders/v1/","a-b"],
                  "MutualTlsAuthentication":{"TruststoreUri":"s3://b/k","TruststoreVersion":"3"},
                  "Route53":{"HostedZoneId":"Z1","IpV6":true,"EvaluateTargetHealth":false,"Region":"eu-west-1",
                    "SetIdentifier":"one"}}}},
                "Second":{"Type":"AWS::Serverless::HttpApi","Properties":{"Domain":{"DomainName":"two.test",
                  "CertificateArn":"arn:c","Route53":{"HostedZoneId":"Z1"}}}},
                "Reader":{"Type":"AWS::SSM::Parameter","Properties":{"Value":{"Ref":"Api.DomainName"}}}""")
                .path("Resources");

        String domainId = "ApiGatewayDomainNameV2" + Digests.sha1Hex("live").substring(0, 10);
        assertEquals("""
                {"Type":"AWS::ApiGatewayV2::DomainName","Properties":{"DomainName":{"Ref":"Name"},\
                "DomainNameConfigurations":[{"CertificateArn":"arn:c","EndpointType":"REGIONAL",\
                "OwnershipVerificationCertificateArn":"arn:o","SecurityPolicy":"TLS_1_2"}],\
                "MutualTlsAuthentication":{"TruststoreUri":"s3://b/k","TruststoreVersion":"3"},\
                "Tags":{"httpapi:createdBy":"SAM"}},"Condition":"On"}""", resources.path(domainId).toString());
        assertEquals(domainId, resources.at("/Reader/Properties/Value/Ref").asString());
        assertEquals("""
                {"Type":"AWS::ApiGatewayV2::ApiMapping","Properties":{"DomainName":{"Ref":"%s"},"ApiId":{"Ref":"Api"},\
                "Stage":{"Ref":"ApiApiDefaultStage"},"ApiMappingKey":"orders/v1"},"Condition":"On"}"""
                .formatted(domainId), resources.path("Apiordersv1ApiMapping").toString());
        assertEquals("a-b", resources.at("/ApiabApiMapping/Properties/ApiMappingKey").asString());
        assertFalse(resources.at("/SecondApiMapping/Properties").has("ApiMappingKey"));

        JsonNode group = resources.path("RecordSetGroup" + Digests.sha1Hex("Z1").substring(0, 10)).path("Properties");
        assertEquals("Z1", group.path("HostedZoneId").asString());
        assertEquals("[\"A\",\"AAAA\",\"A\"]", mapper.valueToTree(group.findValuesAsString("Type")).toString());
        assertEquals("""
                {"Name":{"Ref":"Name"},"Type":"AAAA","AliasTarget":{"EvaluateTargetHealth":false,\
                "HostedZoneId":{"Fn::GetAtt":["%1$s","RegionalHostedZoneId"]},\
                "DNSName":{"Fn::GetAtt":["%1$s","RegionalDomainName"]}},"Region":"eu-west-1","SetIdentifier":"one"}"""
                .formatted(domainId), group.at("/RecordSets/1").toString());
        assertEquals("two.test", group.at("/RecordSets/2/Name").asString());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "\"DomainName\":\"a.test\" | Custom Domains only works if both DomainName and CertificateArn",
        "\"CertificateArn\":\"c\" | Custom Domains only works if both DomainName and CertificateArn",
        "%s,\"EndpointConfiguration\":\"EDGE\" | must be one of ['REGIONAL']",
        "%s,\"MutualTlsAuthentication\":{\"Truststore\":\"s3://b/k\"} | Available MutualTlsAuthentication fields are",
        "%s,\"MutualTlsAuthentication\":\"s3://b/k\" | MutualTlsAuthentication must be a map",
        "%s,\"BasePath\":\"a b\" | Invalid Basepath name provided",
        "%s,\"BasePath\":[{\"Fn::Sub\":\"a\"}] | Basepath must be a string",
        "%s,\"Route53\":{\"IpV6\":true} | HostedZoneId or HostedZoneName is required",
        "%s,\"Route53\":\"Z1\" | Property 'Domain.Route53' should be a map",
    })
    void aDomainThatSamCannotExpandIsRefused(String domain, String message) {
        AwsException refused = assertThrows(AwsException.class, () -> expand("\"Domain\":{"
                + domain.formatted("\"DomainName\":\"a.test\",\"CertificateArn\":\"c\"") + "}", ""));
        assertTrue(refused.getMessage().contains(message), refused.getMessage());
    }

    @Test
    void anyOfMoreConditionsThanOneFunctionTakesIsNested() {
        ObjectNode template = mapper.createObjectNode();
        new SamConditions(mapper, template).any("Any", IntStream.range(0, 25).mapToObj(i -> "C" + i).toList());

        assertTrue(mostOperands(template.at("/Conditions/Any")) <= 10, template.toString());
        assertEquals(25, template.findValues("Condition").size());
    }

    private static int mostOperands(JsonNode condition) {
        JsonNode operands = condition.path("Fn::Or");
        return StreamSupport.stream(operands.spliterator(), false).mapToInt(SamHttpApiTransformTest::mostOperands)
                .reduce(operands.size(), Math::max);
    }

    @Test
    void anEventWithoutAnApiUsesTheOneTheTemplateDeclaresUnderItsName() throws Exception {
        JsonNode resources = expandAll("""
                "ServerlessHttpApi":{"Type":"AWS::Serverless::HttpApi","Properties":{"Name":"own",
                  "Auth":{"EnableIamAuthorizer":true,"DefaultAuthorizer":"AWS_IAM"}}},
                "Fn":{"Type":"AWS::Serverless::Function","Properties":{%s"Events":{
                  "A":{"Type":"HttpApi","Properties":{"Path":"/a","Method":"GET"}}}}}"""
                .formatted(CODE)).path("Resources");

        assertEquals("own", resources.at("/ServerlessHttpApi/Properties/Name").asString());
        assertEquals("AWS_IAM", resources.at("/ServerlessHttpApiRouteFnA/Properties/AuthorizationType").asString());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "\"Description\":\"d\" | {\"Ref\":\"AWS::StackName\"}",
        "\"DefinitionBody\":{\"info\":{\"title\":\"doc\"}} | \"doc\"",
        "\"DefinitionBody\":{\"info\":{\"title\":\"doc\"}},\"Name\":\"own\" | \"own\"",
    })
    void anApiWithoutANameTakesTheTitleOfItsDefinition(String properties, String name) throws Exception {
        assertEquals(name, expand(properties, "").at("/Api/Properties/Name").toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"Ref\":\"Native\"}", "{\"Ref\":\"Missing\"}", "\"abc123\"",
        "{\"Fn::ImportValue\":\"api\"}"})
    void anEventOfAnApiThatIsNotInTheTemplateIsRefused(String apiId) {
        AwsException refused = assertThrows(AwsException.class, () -> expandAll("""
                "Native":{"Type":"AWS::ApiGatewayV2::Api","Properties":{"Name":"n","ProtocolType":"HTTP"}},
                "Fn":{"Type":"AWS::Serverless::Function","Properties":{%s"Events":{
                  "A":{"Type":"HttpApi","Properties":{"ApiId":%s,"Path":"/a","Method":"GET"}}}}}"""
                .formatted(CODE, apiId)));
        assertTrue(refused.getMessage().contains("ApiId must be a valid reference to an 'AWS::Serverless::HttpApi'"),
                refused.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "\"DefinitionUri\":\"s3://b/k\",\"CorsConfiguration\":true | | CorsConfiguration works only with inline",
        "\"DefinitionUri\":\"s3://b/k\",\"Tags\":{\"a\":\"b\"} | | Tags works only with inline",
        "\"DefinitionUri\":\"s3://b/k\",\"DisableExecuteApiEndpoint\":true | | DisableExecuteApiEndpoint works only",
        "\"CorsConfiguration\":{\"AllowOrigin\":\"*\"} | | Invalid key 'AllowOrigin' for 'Cors'",
        "\"CorsConfiguration\":[\"*\"] | | Invalid value for 'Cors'",
        "\"CorsConfiguration\":{\"AllowOrigins\":[\"*\"],\"AllowCredentials\":true} | | 'AllowCredentials' can not be",
        "\"RouteSettings\":{\"Fn::If\":[\"On\",{},{}]} | \"RouteSettings\":{\"ThrottlingBurstLimit\":1} "
                + "| Property 'RouteSettings' should be a map",
        "\"Name\":\"a\" | \"RouteSettings\":\"none\" | [E] is invalid. Property 'RouteSettings' should be a map",
        "\"Name\":\"a\" | \"Path\":{\"Fn::Sub\":\"/${AWS::Region}\"} | [E] is invalid. Property 'Path' should be a",
    })
    void whatSamCannotApplyIsRefused(String api, String event, String message) {
        String properties = event == null ? "\"Path\":\"/e\"" : event.contains("Path") ? event
                : "\"Path\":\"/e\"," + event;
        AwsException refused = assertThrows(AwsException.class, () -> expand(api,
                "\"E\":{\"Type\":\"HttpApi\",\"Properties\":{\"ApiId\":{\"Ref\":\"Api\"},\"Method\":\"GET\","
                        + properties + "}}"));
        assertEquals("ValidationError", refused.getErrorCode());
        assertTrue(refused.getMessage().contains(message), refused.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "{\"Fn::If\":[\"On\",{\"Type\":\"HttpApi\"},{\"Type\":\"HttpApi\"}]} "
                + "| invalid value for key Type. Event Type is: None",
        "\"HttpApi\" | invalid value for key Type. Event Type is: None",
        "{\"Type\":\"httpApi\"} | Event Type is: httpApi",
        "{\"Type\":\"HttpApi\",\"Properties\":null} | [E] is invalid. Properties should be a map",
        "{\"Type\":\"HttpApi\",\"Properties\":{\"Fn::If\":[\"On\",{\"Path\":\"/a\",\"Method\":\"GET\"},{}]}} "
                + "| id [FnE] is invalid. property Fn::If not defined for resource of type HttpApi",
        "{\"Type\":\"HttpApi\",\"Properties\":{\"Path\":\"/a\",\"Method\":\"GET\",\"auth\":{\"Authorizer\":\"Jwt\"}}} "
                + "| property auth not defined for resource of type HttpApi",
        "{\"Type\":\"HttpApi\",\"Properties\":{\"Path\":\"/a\"}} | [E] is invalid. Property 'Method' is required",
        "{\"Type\":\"HttpApi\",\"Properties\":{\"Method\":\"GET\"}} | [E] is invalid. Property 'Path' is required",
        "{\"Type\":\"HttpApi\",\"Properties\":{\"Path\":\"/a\",\"Method\":{\"Fn::Sub\":\"GET\"}}} "
                + "| [E] is invalid. Property 'Method' should be a string",
        "{\"Type\":\"Api\",\"Properties\":{\"Path\":\"/a\",\"Method\":\"GET\",\"auth\":{\"Authorizer\":\"AWS_IAM\"}}} "
                + "| property auth not defined for resource of type Api",
    })
    void anEventThatSamDoesNotKnowIsRefused(String event, String message) {
        AwsException refused = assertThrows(AwsException.class, () -> expand("\"Name\":\"a\"", "\"E\":" + event));
        assertEquals("ValidationError", refused.getErrorCode());
        assertTrue(refused.getMessage().contains(message), refused.getMessage());
    }

    @Test
    void eventsWrittenAsAnIntrinsicAreRefused() {
        AwsException refused = assertThrows(AwsException.class, () -> expandAll("""
                "Fn":{"Type":"AWS::Serverless::Function","Properties":{%s"Events":{"Fn::If":["On",
                  {"E":{"Type":"HttpApi"}},{"Ref":"AWS::NoValue"}]}}}""".formatted(CODE)));
        assertTrue(refused.getMessage().contains("Event with id [Fn::If] is invalid"), refused.getMessage());
    }

    private JsonNode expand(String apiProperties, String events) throws Exception {
        return expandAll("""
                "Api":{"Type":"AWS::Serverless::HttpApi","Properties":{%s}},
                "Fn":{"Type":"AWS::Serverless::Function","Properties":{%s"Events":{%s}}}"""
                .formatted(apiProperties, CODE, events)).path("Resources");
    }

    private JsonNode expandAll(String resources) throws Exception {
        return processor.expandSamTemplate(mapper.readTree("""
                {"Transform":"AWS::Serverless-2016-10-31","Parameters":{"Name":{"Type":"String"}},
                 "Conditions":{"On":{"Fn::Equals":["a","a"]},"Live":{"Fn::Equals":["a","a"]}},"Resources":{%s}}
                """.formatted(resources)), Map.of("Name", "live"));
    }
}
