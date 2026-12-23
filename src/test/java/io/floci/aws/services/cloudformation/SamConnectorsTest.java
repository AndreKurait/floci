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

class SamConnectorsTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final SamTransformProcessor processor = new SamTransformProcessor(mapper);

    @Test
    void aFunctionsConnectorGivesItsRoleThePolicyOfTheReference() throws Exception {
        JsonNode resources = expand("'Connectors':{'Conn':{'Condition':'Wanted','Properties':{"
                + "'Destination':{'Id':'Table'},'Permissions':['Write','Write']}}}", "");

        assertFalse(resources.path("Fn").has("Connectors"));
        JsonNode policy = resources.path("FnConnPolicy");
        assertEquals("AWS::IAM::ManagedPolicy", policy.path("Type").asString());
        assertEquals("Wanted", policy.path("Condition").asString());
        assertEquals(json("[{'Ref':'FnRole'}]"), policy.at("/Properties/Roles"));
        JsonNode statement = policy.at("/Properties/PolicyDocument/Statement/0");
        assertEquals("dynamodb:PutItem", statement.at("/Action/0").asString());
        assertEquals(json("[{'Fn::GetAtt':['Table','Arn']},{'Fn::Sub':['${DestinationArn}/index/*',"
                + "{'DestinationArn':{'Fn::GetAtt':['Table','Arn']}}]}]"), statement.path("Resource"));
        assertEquals(1, policy.at("/Properties/PolicyDocument/Statement").size());
        assertEquals(json("{'Source':{'Type':'AWS::Serverless::Function'},"
                        + "'Destination':{'Type':'AWS::Serverless::SimpleTable'}}"),
                policy.path("Metadata").path("aws:sam:connectors").path("FnConn"));
    }

    @Test
    void aListOfDestinationsNumbersWhatEachOneGetsAndDependenciesFollow() throws Exception {
        JsonNode resources = expand("", """
                ,'C':{'Type':'AWS::Serverless::Connector','DependsOn':'Table','Properties':{'Source':{'Id':'Topic'},
                  'Destination':[{'Id':'Queue'},{'Id':'Fn'}],'Permissions':['Write']}},
                'After':{'Type':'AWS::SNS::Topic','DependsOn':['Queue','C']}""");

        assertFalse(resources.has("C"));
        assertEquals(json("[{'Ref':'Queue'}]"), resources.at("/CQueuePolicyDestination0/Properties/Queues"));
        assertEquals(json("{'Ref':'Topic'}"), resources.at(
                "/CQueuePolicyDestination0/Properties/PolicyDocument/Statement/0/Condition/ArnEquals/aws:SourceArn"));
        assertEquals(json("{'Action':'lambda:InvokeFunction','Principal':'sns.amazonaws.com',"
                        + "'SourceArn':{'Ref':'Topic'},'FunctionName':{'Fn::GetAtt':['Fn','Arn']}}"),
                resources.at("/CWriteLambdaPermissionDestination1/Properties"));
        assertEquals("Table", resources.at("/CWriteLambdaPermissionDestination1/DependsOn").asString());
        assertEquals(json("['Queue','CQueuePolicyDestination0','CWriteLambdaPermissionDestination1']"),
                resources.at("/After/DependsOn"));
    }

    @Test
    void anApiCallsTheFunctionOnlyForTheQualifierAndAMappingWaitsForThePolicy() throws Exception {
        JsonNode resources = expand("'Connectors':{}", """
                ,'Api':{'Type':'AWS::ApiGateway::RestApi','Properties':{'Name':'a'},'Connectors':{'ToFn':{'Properties':{
                  'SourceReference':{'Qualifier':'Prod/GET/orders'},'Destination':{'Id':'Fn'},
                  'Permissions':['Write']}}}},
                'Poll':{'Type':'AWS::Serverless::Connector','Properties':{'Source':{'Id':'Queue'},
                  'Destination':{'Id':'Fn'},'Permissions':['Read','Write']}},
                'Mapping':{'Type':'AWS::Lambda::EventSourceMapping','Properties':{'FunctionName':{'Ref':'Fn'},
                  'EventSourceArn':{'Fn::GetAtt':'Queue.Arn'}}}""");

        assertEquals(json("{'Fn::Sub':['arn:${AWS::Partition}:execute-api:${AWS::Region}:${AWS::AccountId}:"
                        + "${SourceResourceId}/${SourceQualifier}',{'SourceResourceId':{'Ref':'Api'},"
                        + "'SourceQualifier':'Prod/GET/orders'}]}"),
                resources.at("/ApiToFnWriteLambdaPermission/Properties/SourceArn"));
        assertEquals(json("[{'Ref':'FnRole'}]"), resources.at("/PollPolicy/Properties/Roles"));
        assertEquals(json("['PollPolicy']"), resources.at("/Mapping/DependsOn"));
    }

    @Test
    void resourcesOutsideTheTemplateAreNamedByTheirProperties() throws Exception {
        JsonNode resources = expand("", """
                ,'C':{'Type':'AWS::Serverless::Connector','Properties':{
                  'Source':{'Type':'AWS::Serverless::Function','RoleName':'other-role'},
                  'Destination':{'Type':'AWS::SQS::Queue','Arn':'arn:q'},'Permissions':['Read']}}""");

        assertEquals(json("['other-role']"), resources.at("/CPolicy/Properties/Roles"));
        assertEquals(json("['arn:q']"), resources.at("/CPolicy/Properties/PolicyDocument/Statement/0/Resource"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {'Id':'Fn'} | {'Id':'Table'} | [] | 'Permissions' cannot be empty; valid values are: Read, Write.
            {'Id':'Fn'} | {'Id':'Table'} | ['Admin'] | Unsupported 'Permissions' provided for connector
            {'Id':'Queue'} | {'Id':'Fn'} | ['Read'] | valid combinations are: Read + Write.
            {'Id':'Table'} | {'Id':'Queue'} | ['Write'] | Unable to create connector from AWS::DynamoDB::Table
            {'Id':'Fn'} | {'Id':'Gone'} | ['Read'] | Unable to find resource with logical ID 'Gone'.
            {'Id':'Fn'} | [] | ['Read'] | 'Destination' is an empty list
            {'Id':'Fn','Arn':'a'} | {'Id':'Table'} | ['Read'] | Must provide 'Id' (with optional 'Qualifier')
            {'Arn':'a'} | {'Id':'Table'} | ['Read'] | 'Type' is missing or not a string.
            {'Id':'Given'} | {'Id':'Table'} | ['Read'] | Unable to get IAM role name from 'Source' resource.
            {'Type':'AWS::SNS::Topic'} | {'Id':'Queue'} | ['Write'] | Source.Arn is missing.
            """)
    void aConnectorThatSamDoesNotHaveIsRefused(String source, String destination, String permissions, String reason) {
        String message = assertThrows(AwsException.class, () -> expand("", """
                ,'Given':{'Type':'AWS::Lambda::Function','Properties':{'Role':'arn:aws:iam::1:role/r'}},
                'C':{'Type':'AWS::Serverless::Connector','Properties':{'Source':%s,'Destination':%s,
                  'Permissions':%s}}""".formatted(source, destination, permissions))).getMessage();
        assertTrue(message.contains(reason), message);
    }

    @Test
    void aConnectorCanDependOnAnother() throws Exception {
        // Catches: a dependency on a connector that is gone, for the one listed before as for the one listed after.
        String connector = "{'Type':'AWS::Serverless::Connector','DependsOn':%s,'Properties':{"
                + "'Source':{'Id':'Fn'},'Destination':{'Id':'Table'},'Permissions':['Read']}}";
        JsonNode resources = expand("", ",'First':" + connector.formatted("'Last'")
                + ",'Middle':" + connector.formatted("['First','Queue']") + ",'Last':" + connector.formatted("'Queue'"));

        assertEquals(json("['LastPolicy']"), resources.at("/FirstPolicy/DependsOn"));
        assertEquals(json("['Queue','FirstPolicy']"), resources.at("/MiddlePolicy/DependsOn"));
        assertEquals("Queue", resources.at("/LastPolicy/DependsOn").asString());
    }

    @Test
    void aConnectorNeverReplacesAResource() {
        String message = assertThrows(AwsException.class, () -> expand("'Connectors':{'Conn':{'Properties':{"
                        + "'Destination':{'Id':'Table'},'Permissions':['Read']}}}",
                ",'FnConnPolicy':{'Type':'AWS::SNS::Topic'}")).getMessage();
        assertTrue(message.contains("[FnConnPolicy]"), message);
    }

    private JsonNode expand(String attribute, String others) throws Exception {
        return processor.expandSamTemplate(json("""
                {'Transform':'AWS::Serverless-2016-10-31','Conditions':{'Wanted':{'Fn::Equals':['a','a']}},
                 'Resources':{
                   'Fn':{'Type':'AWS::Serverless::Function',%s'Properties':{'Handler':'i.h','Runtime':'nodejs22.x',
                     'InlineCode':'x'}},
                   'Table':{'Type':'AWS::Serverless::SimpleTable'},'Queue':{'Type':'AWS::SQS::Queue'},
                   'Topic':{'Type':'AWS::SNS::Topic'}%s}}
                """.formatted(attribute.isEmpty() ? "" : attribute + ",", others)), Map.of()).path("Resources");
    }

    private JsonNode json(String text) throws Exception {
        return mapper.readTree(text.replace('\'', '"'));
    }
}
