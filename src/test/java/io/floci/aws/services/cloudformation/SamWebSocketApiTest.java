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

/** What an {@code AWS::Serverless::WebSocketApi} expands into. */
class SamWebSocketApiTest {

    private static final String ROUTES = "'Routes':{'$connect':{'FunctionArn':'arn:c'},"
            + "'sendMessage':{'FunctionArn':{'Fn::GetAtt':['Send','Arn']},'IntegrationTimeout':5000,"
            + "'OperationName':'Send'}}";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final SamTransformProcessor processor = new SamTransformProcessor(mapper);

    @Test
    void eachRouteGetsItsIntegrationAndAPermissionForItselfOnly() throws Exception {
        JsonNode resources = expand(ROUTES + ",'Tags':{'team':'data'},'Description':'d'");

        assertEquals(json("{'ProtocolType':'WEBSOCKET','Name':'Api','RouteSelectionExpression':'$request.body.action',"
                + "'Description':'d','Tags':{'team':'data','websocketapi:createdBy':'SAM'}}"),
                resources.at("/Api/Properties"));
        assertEquals(json("{'RouteKey':'sendMessage','ApiId':{'Ref':'Api'},'OperationName':'Send',"
                + "'Target':{'Fn::Join':['/',['integrations',{'Ref':'ApiSendmessageIntegration'}]]}}"),
                resources.at("/ApiSendmessageRoute/Properties"));
        assertEquals(5000, resources.at("/ApiSendmessageIntegration/Properties/TimeoutInMillis").asInt());
        assertEquals(json("{'Action':'lambda:InvokeFunction','Principal':'apigateway.amazonaws.com',"
                + "'FunctionName':'arn:c','SourceArn':{'Fn::Sub':['arn:${AWS::Partition}:execute-api:${AWS::Region}:"
                + "${AWS::AccountId}:${__ApiId__}/${__StageName__}/$connect',"
                + "{'__ApiId__':{'Ref':'Api'},'__StageName__':'default'}]}}"),
                resources.at("/ApiConnectPermission/Properties"));
        assertFalse(resources.at("/ApiConnectRoute/Properties").has("AuthorizationType"));
        assertEquals(json("{'AutoDeploy':true,'ApiId':{'Ref':'Api'},'StageName':'default',"
                + "'Tags':{'websocketapi:createdBy':'SAM'}}"), resources.at("/ApiDefaultStage/Properties"));
        assertEquals("ApiDefaultStage", resources.at("/UsesStage/Properties/DisplayName/Ref").asString());
    }

    @Test
    void theAuthorizerGuardsOnlyTheConnectRouteAndMayBeInvoked() throws Exception {
        JsonNode resources = expand(ROUTES + ",'Auth':{'AuthType':'CUSTOM','AuthArn':'arn:a',"
                + "'IdentitySource':['route.request.header.X']}");

        assertEquals("CUSTOM", resources.at("/ApiConnectRoute/Properties/AuthorizationType").asString());
        assertEquals("ApiConnectAuthorizer", resources.at("/ApiConnectRoute/Properties/AuthorizerId/Ref").asString());
        assertFalse(resources.at("/ApiSendmessageRoute/Properties").has("AuthorizationType"));
        JsonNode authorizer = resources.at("/ApiConnectAuthorizer/Properties");
        assertEquals("REQUEST", authorizer.path("AuthorizerType").asString());
        assertEquals(json("['route.request.header.X']"), authorizer.path("IdentitySource"));
        assertEquals("arn:a", resources.at("/ApiAuthorizerPermission/Properties/FunctionName").asString());
        assertTrue(resources.at("/ApiAuthorizerPermission/Properties/SourceArn/Fn::Sub/0").asString()
                .endsWith(":${__ApiId__}/authorizers/*"));

        JsonNode withRole = expand(ROUTES + ",'Auth':{'AuthType':'CUSTOM','AuthArn':'arn:a','InvokeRole':'arn:r'}");
        assertEquals("arn:r", withRole.at("/ApiConnectAuthorizer/Properties/AuthorizerCredentialsArn").asString());
        assertFalse(withRole.has("ApiAuthorizerPermission"));

        assertEquals("AWS_IAM", expand(ROUTES + ",'Auth':{'AuthType':'AWS_IAM'}")
                .at("/ApiConnectRoute/Properties/AuthorizationType").asString());
    }

    @Test
    void theStageTakesItsSettingsAndTheDomainMapsToIt() throws Exception {
        JsonNode resources = expand(ROUTES + ",'StageName':'prod','RouteSettings':{'sendMessage':"
                + "{'ThrottlingBurstLimit':5}},'PropagateTags':true,'Tags':{'team':'data'},"
                + "'Domain':{'DomainName':'ws.example.com','CertificateArn':'arn:cert','BasePath':['v1']}");

        JsonNode stage = resources.path("ApiprodStage");
        assertEquals(json("['ApiConnectRoute','ApiSendmessageRoute']"), stage.path("DependsOn"));
        assertEquals(5, stage.at("/Properties/RouteSettings/sendMessage/ThrottlingBurstLimit").asInt());
        assertEquals("data", stage.at("/Properties/Tags/team").asString());
        JsonNode mapping = resources.at("/Apiv1ApiMapping/Properties");
        assertEquals("ApiprodStage", mapping.at("/Stage/Ref").asString());
        assertEquals(json("{'websocketapi:createdBy':'SAM','team':'data'}"),
                resources.path(mapping.at("/DomainName/Ref").asString()).at("/Properties/Tags"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            'Routes':{} | WebSocket API must have at least one route.
            'Routes':{'send':{}} | Route must have associated function.
            'Routes':{'a-b':{'FunctionArn':'f'}} | Route key 'a-b' must be alphanumeric.
            'Routes':{'ab':{'FunctionArn':'f'},'AB':{'FunctionArn':'f'}} | [ApiAbRoute]
            'Routes':{'a':{'FunctionArn':'f','RequestParameters':{'x':{}}}} | only supported for the $connect route
            'Routes':{'a':{'FunctionArn':'f'}},'Auth':{'AuthType':'AWS_IAM'} | only available if there is a
            'Routes':{'$connect':{'FunctionArn':'f','Auth':{'AuthType':'AWS_IAM'}}} | has no property 'Auth'
            'Routes':{'$connect':{'FunctionArn':'f','AuthorizationType':'AWS_IAM'}} | no property 'AuthorizationType'
            'auth':{'AuthType':'AWS_IAM'} | property auth not defined for resource of type AWS::Serverless::WebSocketApi
            'Auth':null | Property 'Auth' should be a map.
            'Auth':'AWS_IAM' | Property 'Auth' should be a map.
            'Auth':{'AuthArn':'arn:a'} | AuthType must be specified
            'Auth':{'AuthType':'JWT'} | AuthType 'JWT' is not one of AWS_IAM, CUSTOM or NONE.
            'Auth':{'AuthType':'CUSTOM'} | AuthArn must be specified if AuthType is CUSTOM.
            'Auth':{'AuthType':'NONE','AuthArn':'arn:a'} | No additional configurations supported for AuthType NONE.
            'Auth':{'Fn::If':['Wanted',{'AuthType':'AWS_IAM'},{'AuthType':'NONE'}]} | AuthType must be specified
            'StageName':'$default' | Stages cannot be named $default for WebSocket APIs.
            'IpAddressType':'ipv6' | IpAddressType must be 'ipv4' or 'dualstack'.
            'Domain':{'DomainName':'a','CertificateArn':'c','MutualTlsAuthentication':{'x':1}} | Mutual TLS
            """)
    void anApiThatSamRefusesFailsTheTemplate(String properties, String reason) {
        String message = assertThrows(AwsException.class, () -> expand(
                properties.startsWith("'Routes'") ? properties : ROUTES + "," + properties)).getMessage();
        assertTrue(message.contains(reason), message);
    }

    private JsonNode expand(String properties) throws Exception {
        return processor.expandSamTemplate(json("""
                {'Transform':'AWS::Serverless-2016-10-31','Conditions':{'Wanted':{'Fn::Equals':['a','a']}},
                 'Globals':{'WebSocketApi':{'RouteSelectionExpression':'$request.body.action'}},
                 'Resources':{
                   'Api':{'Type':'AWS::Serverless::WebSocketApi','Properties':{%s}},
                   'UsesStage':{'Type':'AWS::SNS::Topic','Properties':{'DisplayName':{'Ref':'Api.Stage'}}}}}
                """.formatted(properties)), Map.of()).path("Resources");
    }

    private JsonNode json(String text) throws Exception {
        return mapper.readTree(text.replace('\'', '"'));
    }
}
