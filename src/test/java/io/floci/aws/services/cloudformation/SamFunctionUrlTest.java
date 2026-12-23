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

/** The {@code FunctionUrlConfig} of an {@code AWS::Serverless::Function}. */
class SamFunctionUrlTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final SamTransformProcessor processor = new SamTransformProcessor(mapper);

    @Test
    void anOpenUrlIsAllowedToEveryone() throws Exception {
        JsonNode resources = expand("'FunctionUrlConfig':{'AuthType':'NONE','InvokeMode':'RESPONSE_STREAM',"
                + "'Cors':{'AllowOrigins':['*'],'MaxAge':5}}");
        assertEquals(json("{'Type':'AWS::Lambda::Url','Condition':'C','Properties':{'AuthType':'NONE',"
                + "'TargetFunctionArn':{'Ref':'Fn'},'Cors':{'AllowOrigins':['*'],'MaxAge':5},"
                + "'InvokeMode':'RESPONSE_STREAM'}}"), resources.path("FnUrl"));
        assertEquals(json("{'Type':'AWS::Lambda::Permission','Condition':'C','Properties':{"
                + "'Action':'lambda:InvokeFunctionUrl','FunctionName':{'Ref':'Fn'},'Principal':'*',"
                + "'FunctionUrlAuthType':'NONE'}}"), resources.path("FnUrlPublicPermissions"));
        assertEquals(json("{'Type':'AWS::Lambda::Permission','Condition':'C','Properties':{"
                + "'Action':'lambda:InvokeFunction','FunctionName':{'Ref':'Fn'},'Principal':'*',"
                + "'InvokedViaFunctionUrl':true}}"), resources.path("FnURLInvokeAllowPublicAccess"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', textBlock = """
            'AWS_IAM'
            {'Ref':'Auth'}
            """)
    void anyOtherAuthTypeAllowsNobody(String authType) throws Exception {
        JsonNode resources = expand("'FunctionUrlConfig':{'AuthType':%s},'AutoPublishAlias':'live'".formatted(authType));
        assertEquals(json("{'AuthType':%s,'TargetFunctionArn':{'Ref':'FnAliaslive'}}".formatted(authType)),
                resources.at("/FnUrl/Properties"));
        assertFalse(resources.has("FnUrlPublicPermissions"));
        assertFalse(resources.has("FnURLInvokeAllowPublicAccess"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', textBlock = """
            {'InvokeMode':'BUFFERED'} | AuthType is required to configure function property `FunctionUrlConfig`.
            {'AuthType':'none'} | Please provide either AWS_IAM or NONE.
            {'AuthType':'AWS_IAM','Cors':{'Origins':[]}} | Origins is not a valid property for configuring Cors.
            {'AuthType':'AWS_IAM','Cors':{'AllowOrigins':'*'}} | AllowOrigins must be of type list.
            {'AuthType':'AWS_IAM','Cors':{'AllowCredentials':'true'}} | AllowCredentials must be of type bool.
            """)
    void whatSamRefusesIsRefused(String config, String reason) {
        String message = assertThrows(AwsException.class, () -> expand("'FunctionUrlConfig':" + config)).getMessage();
        assertTrue(message.contains(reason), message);
    }

    private JsonNode expand(String properties) throws Exception {
        return processor.expandSamTemplate(json("""
                {'Transform':'AWS::Serverless-2016-10-31','Conditions':{'C':{'Fn::Equals':['a','a']}},
                 'Parameters':{'Auth':{'Type':'String','Default':'NONE'}},
                 'Resources':{'Fn':{'Type':'AWS::Serverless::Function','Condition':'C','Properties':{
                   'Runtime':'python3.12','Handler':'index.handler','InlineCode':'x',%s}}}}
                """.formatted(properties)), Map.of()).path("Resources");
    }

    private JsonNode json(String text) throws Exception {
        return mapper.readTree(text.replace('\'', '"'));
    }
}
