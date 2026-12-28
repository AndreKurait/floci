package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The role, the alias and the events of an {@code AWS::Serverless::StateMachine}. */
class SamStateMachineTest {

    private static final String INTEGRATION = "x-amazon-apigateway-integration";
    private static final String DOCUMENT = "{'Statement':[{'Effect':'Allow','Action':'s3:*','Resource':'*'}]}";
    private static final String TAGS = "[{'Key':'stateMachine:createdBy','Value':'SAM'},{'Key':'team','Value':'a'}]";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final SamTransformProcessor processor = new SamTransformProcessor(mapper);

    @Test
    void aStateMachineWithoutARoleGetsOne() throws Exception {
        JsonNode resources = expand("'Policies':['AmazonS3ReadOnlyAccess',%s,".formatted(DOCUMENT)
                + "{'SQSSendMessagePolicy':{'QueueName':'q'}}],'RolePath':'/team/',"
                + "'PermissionsBoundary':{'Ref':'Limit'},'Tracing':{'Enabled':true},'Tags':{'team':'a'}");
        assertEquals(json("{'Fn::GetAtt':['SmRole','Arn']}"), resources.at("/Sm/Properties/RoleArn"));
        assertEquals(json(TAGS), resources.at("/Sm/Properties/Tags"));
        assertEquals("AWS::IAM::Role", resources.at("/SmRole/Type").asString());
        JsonNode role = resources.at("/SmRole/Properties");
        assertEquals(json(trust("states")), role.path("AssumeRolePolicyDocument"));
        assertEquals(json("[%s,%s]".formatted(managed("AmazonS3ReadOnlyAccess"), managed("AWSXrayWriteOnlyAccess"))),
                role.path("ManagedPolicyArns"));
        assertEquals("SmRolePolicy1", role.at("/Policies/0/PolicyName").asString());
        assertEquals(json(DOCUMENT), role.at("/Policies/0/PolicyDocument"));
        assertEquals("SmRolePolicy2", role.at("/Policies/1/PolicyName").asString());
        assertEquals("/team/", role.path("Path").asString());
        assertEquals(json("{'Ref':'Limit'}"), role.path("PermissionsBoundary"));
        assertEquals(json(TAGS), role.path("Tags"));
        assertFalse(expand("'Tracing':{'Enabled':false}").at("/SmRole/Properties").has("ManagedPolicyArns"));
        assertFalse(expand("'Role':'arn:r'").has("SmRole"));
    }

    @Test
    void theAliasLeadsToAVersionThatIsKept() throws Exception {
        JsonNode resources = expand("'AutoPublishAlias':{'Ref':'Live'}");
        JsonNode version = resources.path("SmVersion");
        assertEquals("AWS::StepFunctions::StateMachineVersion", version.path("Type").asString());
        assertEquals(json("{'StateMachineArn':{'Ref':'Sm'},"
                + "'StateMachineRevisionId':{'Fn::GetAtt':['Sm','StateMachineRevisionId']}}"),
                version.path("Properties"));
        assertEquals("Retain", version.path("DeletionPolicy").asString());
        assertEquals("Retain", version.path("UpdateReplacePolicy").asString());
        JsonNode alias = resources.path("SmAliaslive");
        assertEquals("AWS::StepFunctions::StateMachineAlias", alias.path("Type").asString());
        assertEquals(json("{'Name':'live','DeploymentPreference':"
                + "{'Type':'ALL_AT_ONCE','StateMachineVersionArn':{'Ref':'SmVersion'}}}"), alias.path("Properties"));
        assertFalse(alias.has("DeletionPolicy"));

        JsonNode own = expandWith("'DeletionPolicy':'Delete','Condition':'C',", "'AutoPublishAlias':'live',"
                + "'DeploymentPreference':{'Type':'CANARY','Percentage':10,'Interval':5}", "").path("Resources");
        assertEquals("Delete", own.at("/SmVersion/DeletionPolicy").asString());
        assertEquals("Retain", own.at("/SmVersion/UpdateReplacePolicy").asString());
        assertEquals("C", own.at("/SmVersion/Condition").asString());
        assertEquals("C", own.at("/SmAliaslive/Condition").asString());
        assertEquals("C", own.at("/SmRole/Condition").asString());
        assertEquals(json("{'Type':'CANARY','Percentage':10,'Interval':5,"
                        + "'StateMachineVersionArn':{'Ref':'SmVersion'}}"),
                own.at("/SmAliaslive/Properties/DeploymentPreference"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            'Role':'arn:r','Policies':['AWSLambdaRole'] | Specify either 'Role' or 'Policies'
            'Policies':[{'NoSuchTemplate':{}}] | Policy at index 0 in the 'Policies' property is not valid
            'DeploymentPreference':{'Type':'ALL_AT_ONCE'} | 'DeploymentPreference' requires 'AutoPublishAlias' property
            'UseAliasAsEventTarget':true | 'UseAliasAsEventTarget' requires 'AutoPublishAlias' property
            'AutoPublishAlias':{'Fn::Sub':'a'} | 'AutoPublishAlias' must be a string
            'Events':{'E':{'Type':'SQS','Properties':{'Queue':'arn:q'}}} | Event Type is: SQS
            'Events':{'E':{'Type':'HttpApi'}} | Event Type is: HttpApi
            'Events':{'E':{'Type':'EventBridgeRule','Properties':{'Enabled':true}}} | property Enabled not defined
            'Events':{'E':{'Type':'Schedule','Properties':{'Input':'{}'}}} | Missing required property 'Schedule'
            'Events':{'E':{'Type':'Api','Properties':{'Path':'/'}}} | Property 'Method' is required
            """)
    void whatSamRefusesIsRefused(String properties, String reason) {
        String message = assertThrows(AwsException.class, () -> expand(properties)).getMessage();
        assertTrue(message.contains(" is invalid. ") && message.contains(reason), message);
    }

    @Test
    void aRuleStartsTheStateMachineWithARoleOfItsOwn() throws Exception {
        JsonNode resources = expand("'PermissionsBoundary':{'Ref':'Limit'},'Events':{"
                + "'Night':{'Type':'Schedule','Properties':{'Schedule':'rate(1 day)','Enabled':false,'Input':'{}',"
                + "'Target':{'Id':'Mine'},'RetryPolicy':{'MaximumRetryAttempts':2},'DeadLetterConfig':{'Type':'SQS'}}},"
                + "'Match':{'Type':'EventBridgeRule','Properties':{'Pattern':{'source':['s']},'InputPath':'$.detail'}},"
                + "'Given':{'Type':'Schedule','Properties':{'Schedule':'rate(1 day)','RoleArn':'arn:r'}}}");
        assertEquals(json("{'ScheduleExpression':'rate(1 day)','State':'DISABLED','Targets':[{'Arn':{'Ref':'Sm'},"
                + "'Id':'Mine','Input':'{}','RetryPolicy':{'MaximumRetryAttempts':2},"
                + "'DeadLetterConfig':{'Arn':{'Fn::GetAtt':['SmNightQueue','Arn']}},"
                + "'RoleArn':{'Fn::GetAtt':['SmNightRole','Arn']}}]}"), resources.at("/SmNight/Properties"));
        assertEquals(json("{'AssumeRolePolicyDocument':%s,'PermissionsBoundary':{'Ref':'Limit'},'Policies':[%s]}"
                .formatted(trust("events"), start("SmNightRole", "Sm"))), resources.at("/SmNightRole/Properties"));
        assertEquals("AWS::SQS::QueuePolicy", resources.at("/SmNightQueuePolicy/Type").asString());

        JsonNode target = resources.at("/SmMatch/Properties/Targets/0");
        assertEquals("SmMatchStepFunctionsTarget", target.path("Id").asString());
        assertEquals("$.detail", target.path("InputPath").asString());
        assertEquals(json("{'source':['s']}"), resources.at("/SmMatch/Properties/EventPattern"));
        assertTrue(resources.has("SmMatchRole"));

        assertEquals("arn:r", resources.at("/SmGiven/Properties/Targets/0/RoleArn").asString());
        assertFalse(resources.has("SmGivenRole"));
        assertFalse(resources.valueStream().anyMatch(
                resource -> "AWS::Lambda::Permission".equals(resource.path("Type").asString())));
    }

    @Test
    void aScheduleHasTheBoundaryOfTheEvent() throws Exception {
        JsonNode resources = expand("'PermissionsBoundary':'arn:sm','Events':{'Plan':{'Type':'ScheduleV2',"
                + "'Properties':{'ScheduleExpression':'rate(1 day)','PermissionsBoundary':'arn:event'}}}");
        assertEquals(json("{'ScheduleExpression':'rate(1 day)','Name':'SmPlan','FlexibleTimeWindow':{'Mode':'OFF'},"
                + "'Target':{'Arn':{'Ref':'Sm'},'RoleArn':{'Fn::GetAtt':['SmPlanRole','Arn']}}}"),
                resources.at("/SmPlan/Properties"));
        assertEquals(json("{'AssumeRolePolicyDocument':%s,'PermissionsBoundary':'arn:event','Policies':[%s]}"
                .formatted(trust("scheduler"), start("SmPlan", "Sm"))), resources.at("/SmPlanRole/Properties"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void eventsStartTheAliasOnlyWhenAskedTo(boolean alias) throws Exception {
        JsonNode resources = expand("'AutoPublishAlias':'live','UseAliasAsEventTarget':%s,'Events':{".formatted(alias)
                + "'Match':{'Type':'CloudWatchEvent','Properties':{'Pattern':{'source':['s']}}},"
                + "'Call':{'Type':'Api','Properties':{'Path':'/a','Method':'POST'}}}");
        String target = alias ? "SmAliaslive" : "Sm";
        assertEquals(target, resources.at("/SmMatch/Properties/Targets/0/Arn/Ref").asString());
        for (String role : new String[] {"SmMatchRole", "SmCallRole"}) {
            assertEquals(json(start(role, target)), resources.path(role).at("/Properties/Policies/0"));
        }
        assertTrue(resources.at("/ServerlessRestApi/Properties/Body/paths/~1a/post/" + INTEGRATION
                + "/requestTemplates/application~1json/Fn::Sub").asString().contains("${" + target + "}"));
    }

    @Test
    void anApiStartsTheStateMachineWithTheRoleOfTheEvent() throws Exception {
        JsonNode resources = expandWith("'Condition':'C',", "'Tags':{'team':'a'},'PropagateTags':true,'Events':{"
                + "'Call':{'Type':'Api','Properties':{'Path':'/a','Method':'post',"
                + "'Auth':{'ApiKeyRequired':true}}}}", "")
                .path("Resources");
        assertEquals(json(trust("apigateway")), resources.at("/SmCallRole/Properties/AssumeRolePolicyDocument"));
        assertEquals("C", resources.at("/ServerlessRestApi/Condition").asString());
        for (String id : new String[] {"ServerlessRestApi", "SmCallRole"}) {
            assertEquals(json("[{'Key':'team','Value':'a'}]"), resources.path(id).at("/Properties/Tags"), id);
        }
        JsonNode choice = resources.at("/ServerlessRestApi/Properties/Body/paths/~1a/post/Fn::If");
        assertEquals("C", choice.path(0).asString());
        JsonNode operation = choice.path(1);
        assertEquals(json("[{'api_key':[]}]"), operation.path("security"));
        assertEquals(json("{'200':{'description':'OK'},'400':{'description':'Bad Request'}}"),
                operation.path("responses"));
        assertEquals(mapper.readTree("""
                {"type":"aws","httpMethod":"POST",
                 "uri":{"Fn::Sub":"arn:${AWS::Partition}:apigateway:${AWS::Region}:states:action/StartExecution"},
                 "credentials":{"Fn::GetAtt":["SmCallRole","Arn"]},
                 "responses":{"200":{"statusCode":"200"},"400":{"statusCode":"400"}},
                 "requestTemplates":{"application/json":{"Fn::Sub":"{\\"input\\": \
                \\"$util.escapeJavaScript($input.json('$'))\\", \\"stateMachineArn\\": \\"${Sm}\\"}"}}}
                """), operation.path(INTEGRATION));
        assertFalse(resources.valueStream().anyMatch(
                resource -> "AWS::Lambda::Permission".equals(resource.path("Type").asString())));
    }

    @Test
    void theInputKeepsItsSingleQuotesWhenAskedTo() throws Exception {
        JsonNode resources = expandWith("", "'Events':{'Call':{'Type':'Api','Properties':{'Path':'/a','Method':'any',"
                + "'RestApiId':{'Ref':'Api'},'UnescapeMappingTemplate':true}}}",
                ",'Api':{'Type':'AWS::Serverless::Api','Properties':{'StageName':'live'}}").path("Resources");
        assertEquals("{\"input\": \"$util.escapeJavaScript($input.json('$')).replaceAll(\"\\\\'\",\"'\")\", "
                        + "\"stateMachineArn\": \"${Sm}\"}",
                resources.at("/Api/Properties/Body/paths/~1a/x-amazon-apigateway-any-method/" + INTEGRATION
                        + "/requestTemplates/application~1json/Fn::Sub").asString());
        assertFalse(resources.has("ServerlessRestApi"));
    }

    @Test
    void tagsReachTheRolesOfTheEventsWhenAskedTo() throws Exception {
        String machine = "'Tags':{'team':'a'},'Events':{'Match':{'Type':'EventBridgeRule','Properties':"
                + "{'Pattern':{'source':['s']},'DeadLetterConfig':{'Type':'SQS'}}}}";
        assertFalse(expand(machine).at("/SmMatchRole/Properties").has("Tags"));
        JsonNode resources = processor.expandSamTemplate(json("""
                {'Transform':'AWS::Serverless-2016-10-31','Globals':{'StateMachine':{'PropagateTags':true}},
                 'Resources':{'Sm':{'Type':'AWS::Serverless::StateMachine',
                   'Properties':{'DefinitionUri':'s3://b/k',%s}}}}
                """.formatted(machine))).path("Resources");
        for (String id : new String[] {"SmMatchRole", "SmMatchQueue"}) {
            assertEquals(json("[{'Key':'team','Value':'a'}]"), resources.path(id).at("/Properties/Tags"), id);
        }
        assertEquals(json(TAGS), resources.at("/SmRole/Properties/Tags"));
    }

    @Test
    void aGeneratedResourceReplacesNoneOfTheTemplate() {
        String message = assertThrows(AwsException.class, () -> expandWith("", "'Tags':{}",
                ",'SmRole':{'Type':'AWS::IAM::Role'}")).getMessage();
        assertTrue(message.contains("attempts to create a new resource with id [SmRole]"), message);
    }

    private static String managed(String policy) {
        return "{'Fn::Sub':'arn:${AWS::Partition}:iam::aws:policy/" + policy + "'}";
    }

    private static String trust(String service) {
        return "{'Version':'2012-10-17','Statement':[{'Effect':'Allow','Action':['sts:AssumeRole'],"
                + "'Principal':{'Service':['" + service + ".amazonaws.com']}}]}";
    }

    private static String start(String name, String target) {
        return "{'PolicyName':'" + name + "StartExecutionPolicy','PolicyDocument':{'Statement':[{'Effect':'Allow',"
                + "'Action':'states:StartExecution','Resource':{'Ref':'" + target + "'}}]}}";
    }

    private JsonNode expand(String properties) throws Exception {
        return expandWith("", properties, "").path("Resources");
    }

    private JsonNode expandWith(String attributes, String properties, String resources) throws Exception {
        return processor.expandSamTemplate(json("""
                {'Transform':'AWS::Serverless-2016-10-31','Conditions':{'C':{'Fn::Equals':['a','a']}},
                 'Parameters':{'Live':{'Type':'String','Default':'live'}},
                 'Resources':{'Sm':{'Type':'AWS::Serverless::StateMachine',%s
                   'Properties':{'DefinitionUri':'s3://b/k',%s}}%s}}
                """.formatted(attributes, properties, resources)));
    }

    private JsonNode json(String text) throws Exception {
        return mapper.readTree(text.replace('\'', '"'));
    }
}
