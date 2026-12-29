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

/** The role generated for an {@code AWS::Serverless::Function}, and the properties the function itself takes. */
class SamFunctionRoleTest {

    private static final String BASIC = "service-role/AWSLambdaBasicExecutionRole";
    private static final String DOCUMENT = "{'Version':'2012-10-17','Statement':[{'Effect':'Allow','Action':'s3:*',"
            + "'Resource':'*'}]}";
    private static final String NO_VALUE = "{'Ref':'AWS::NoValue'}";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final SamTransformProcessor processor = new SamTransformProcessor(mapper);

    @Test
    void namesAndArnsOfManagedPoliciesAreAttachedOnce() throws Exception {
        assertEquals(json("[%s,%s,'arn:aws:iam::123456789012:policy/mine',{'Ref':'Given'},'NoSuchPolicy']"
                        .formatted(managed(BASIC), managed("AmazonS3ReadOnlyAccess"))),
                role("'Policies':['AmazonS3ReadOnlyAccess','arn:aws:iam::123456789012:policy/mine',{'Ref':'Given'},"
                        + "'AWSLambdaBasicExecutionRole','arn:aws:iam::aws:policy/AmazonS3ReadOnlyAccess',"
                        + "'NoSuchPolicy',{'Ref':'Given'}]").path("ManagedPolicyArns"));
        assertEquals(json("[%s,%s]".formatted(managed(BASIC), managed("service-role/AWSLambdaRole"))),
                role("'Policies':'AWSLambdaRole'").path("ManagedPolicyArns"));
        assertFalse(role("'Policies':[]").has("Policies"));
    }

    @Test
    void aPolicyDocumentKeepsItsPlaceInTheName() throws Exception {
        assertEquals(json("[{'PolicyName':'FnRolePolicy1','PolicyDocument':%s}]".formatted(DOCUMENT)),
                role("'Policies':['AWSLambdaRole',%s]".formatted(DOCUMENT)).path("Policies"));
        assertEquals("FnRolePolicy0", role("'Policies':" + DOCUMENT).at("/Policies/0/PolicyName").asString());
    }

    @Test
    void aPolicyTemplateTakesTheValuesOfItsParameters() throws Exception {
        JsonNode policy = role("'Policies':[{'SQSSendMessagePolicy':{'QueueName':{'Fn::GetAtt':['Q','QueueName']},"
                + "'Unknown':1}}]").at("/Policies/0");
        assertEquals("FnRolePolicy0", policy.path("PolicyName").asString());
        assertEquals(json("{'Statement':[{'Effect':'Allow','Action':['sqs:SendMessage*'],'Resource':{'Fn::Sub':["
                + "'arn:${AWS::Partition}:sqs:${AWS::Region}:${AWS::AccountId}:${queueName}',"
                + "{'queueName':{'Fn::GetAtt':['Q','QueueName']}}]}}]}"), policy.path("PolicyDocument"));
        assertTrue(role("'Policies':{'AMIDescribePolicy':{}}").at("/Policies/0/PolicyDocument/Statement/0").has("Action"));
    }

    @Test
    void theBranchesOfAChoiceHoldOneKindOfPolicy() throws Exception {
        assertEquals(json("{'Fn::If':['C',{'PolicyName':'FnRolePolicy0','PolicyDocument':%s},%s]}"
                        .formatted(DOCUMENT, NO_VALUE)),
                role("'Policies':[{'Fn::If':['C',%s,%s]}]".formatted(DOCUMENT, NO_VALUE)).at("/Policies/0"));
        assertEquals(json("{'Fn::If':['C',%s,'arn:p']}".formatted(managed("service-role/AWSLambdaRole"))),
                role("'Policies':[{'Fn::If':['C','AWSLambdaRole','arn:p']}]").at("/ManagedPolicyArns/1"));
        JsonNode template = role("'Policies':[{'Fn::If':['C',%s,{'AMIDescribePolicy':{}}]}]".formatted(NO_VALUE))
                .at("/Policies/0/Fn::If");
        assertEquals(json(NO_VALUE), template.get(1));
        assertEquals("FnRolePolicy0", template.get(2).path("PolicyName").asString());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            'Policies':[{'NoSuchTemplate':{}}] | Policy at index 0 in the 'Policies' property is not valid
            'Policies':['AWSLambdaRole',7] | Policy at index 1 in the 'Policies' property is not valid
            'Policies':[{'SQSSendMessagePolicy':{}}] | parameters of policy template 'SQSSendMessagePolicy' don't have values: [QueueName]
            'Policies':[{'SQSSendMessagePolicy':'q'}] | Must specify valid parameter values for policy template 'SQSSendMessagePolicy'
            'Policies':[{'Fn::If':['C','AWSLambdaRole',{'Statement':[]}]}] | Different policy types within the same Fn::If
            'Policies':[{'Fn::If':['C','AWSLambdaRole']}] | Fn::If requires 3 arguments
            'DeadLetterQueue':{'Type':'SQS'} | 'DeadLetterQueue' requires Type and TargetArn properties to be specified.
            'DeadLetterQueue':{'Type':'S3','TargetArn':'arn:q'} | 'DeadLetterQueue' requires Type of ['SQS', 'SNS']
            'Tags':{'lambda:createdBy':'me'} | lambda:createdBy is a reserved Tag key name
            """)
    void whatSamRefusesIsRefused(String properties, String reason) {
        String message = assertThrows(AwsException.class, () -> role(properties)).getMessage();
        assertTrue(message.contains("Resource with id [Fn] is invalid. ") && message.contains(reason), message);
    }

    @Test
    void theRoleTakesItsPropertiesFromTheFunction() throws Exception {
        JsonNode role = role("'AssumeRolePolicyDocument':%s,'RolePath':'/team/','PermissionsBoundary':{'Ref':'Limit'},"
                .formatted(DOCUMENT) + "'Tags':{'team':'data'},'Tracing':'Active','VpcConfig':{'SubnetIds':['s']},"
                + "'DeadLetterQueue':{'Type':'SNS','TargetArn':{'Ref':'Topic'}}");
        assertEquals(json(DOCUMENT), role.path("AssumeRolePolicyDocument"));
        assertEquals("/team/", role.path("Path").asString());
        assertEquals(json("{'Ref':'Limit'}"), role.path("PermissionsBoundary"));
        assertEquals(json("[{'Key':'lambda:createdBy','Value':'SAM'},{'Key':'team','Value':'data'}]"),
                role.path("Tags"));
        assertEquals(json("[%s,%s,%s]".formatted(managed(BASIC), managed("AWSXrayWriteOnlyAccess"),
                managed("service-role/AWSLambdaVPCAccessExecutionRole"))), role.path("ManagedPolicyArns"));
        assertEquals(json("[{'PolicyDocument':{'Version':'2012-10-17','Statement':[{'Action':'sns:Publish',"
                + "'Effect':'Allow','Resource':{'Ref':'Topic'}}]},'PolicyName':'DeadLetterQueuePolicy'}]"),
                role.path("Policies"));
        assertEquals(json("[%s]".formatted(managed(BASIC))), role("'Tracing':'Disabled'").path("ManagedPolicyArns"));
    }

    @Test
    void theFunctionTakesTheRestOfItsProperties() throws Exception {
        String same = "'KmsKeyArn':'arn:k','CodeSigningConfigArn':'arn:c','SnapStart':{'ApplyOn':'PublishedVersions'},"
                + "'RuntimeManagementConfig':{'UpdateRuntimeOn':'Auto'},'RecursiveLoop':'Allow',"
                + "'TenancyConfig':{'TenantIsolationMode':'PER_TENANT'},'PublishToLatestPublished':true";
        JsonNode function = expand(same + ",'SourceKMSKeyArn':'arn:s','Tracing':'PassThrough',"
                + "'CapacityProviderConfig':{'Arn':'arn:p','PerExecutionEnvironmentMaxConcurrency':2},"
                + "'DeadLetterQueue':{'Type':'SQS','TargetArn':'arn:q'}").at("/Fn/Properties");
        json("{" + same + "}").properties().forEach(entry ->
                assertEquals(entry.getValue(), function.path(entry.getKey()), entry.getKey()));
        assertEquals("arn:s", function.at("/Code/SourceKMSKeyArn").asString());
        assertEquals("PassThrough", function.at("/TracingConfig/Mode").asString());
        assertEquals("arn:q", function.at("/DeadLetterConfig/TargetArn").asString());
        assertEquals(json("{'LambdaManagedInstancesCapacityProviderConfig':{'CapacityProviderArn':'arn:p',"
                + "'PerExecutionEnvironmentMaxConcurrency':2}}"), function.path("CapacityProviderConfig"));
        assertFalse(expand("'Tracing':'Disabled'").at("/Fn/Properties").has("TracingConfig"));
    }

    @Test
    void aRoleGivenInOneBranchIsGeneratedForTheOther() throws Exception {
        JsonNode generatedFirst = template("'Role':{'Fn::If':['C',%s,'arn:r']}".formatted(NO_VALUE), "");
        assertEquals(json("{'Fn::If':['C',{'Fn::GetAtt':['FnRole','Arn']},'arn:r']}"),
                generatedFirst.at("/Resources/Fn/Properties/Role"));
        assertEquals("C", generatedFirst.at("/Resources/FnRole/Condition").asString());

        JsonNode generatedSecond = template("'Role':{'Fn::If':['C','arn:r',%s]}".formatted(NO_VALUE), "");
        assertEquals(json("{'Fn::If':['C','arn:r',{'Fn::GetAtt':['FnRole','Arn']}]}"),
                generatedSecond.at("/Resources/Fn/Properties/Role"));
        String condition = generatedSecond.at("/Resources/FnRole/Condition").asString();
        assertEquals(json("{'Fn::Not':[{'Condition':'C'}]}"), generatedSecond.path("Conditions").path(condition));

        assertFalse(expand("'Role':{'Fn::If':['C','arn:r','arn:s']},'Policies':['AWSLambdaRole']").has("FnRole"));
    }

    @Test
    void aRoleOfTheTemplateIsLeftAsItIs() throws Exception {
        String own = ",'FnRole':{'Type':'AWS::IAM::Role','Properties':{'Path':'/own/'}}";
        JsonNode resources = template("'Role':{'Fn::GetAtt':['FnRole','Arn']},'Policies':['AWSLambdaRole'],"
                + "'Events':{'E':{'Type':'SQS','Properties':{'Queue':'arn:q'}}}", own).path("Resources");
        assertEquals(json("{'Path':'/own/'}"), resources.at("/FnRole/Properties"));

        String message = assertThrows(AwsException.class, () -> template("", own)).getMessage();
        assertTrue(message.contains("attempts to create a new resource with id [FnRole]"), message);
    }

    @Test
    void theTagsReachWhatTheFunctionGeneratesWhenAskedTo() throws Exception {
        String queue = "'Tags':{'team':'data'},'EventInvokeConfig':{'DestinationConfig':{'OnFailure':{'Type':'SQS'}}},"
                + "'PropagateTags':";
        JsonNode tagged = expand(queue + "true");
        String id = tagged.propertyNames().stream().filter(name -> name.contains("OnFailure")).findFirst().orElseThrow();
        assertEquals(json("[{'Key':'team','Value':'data'}]"), tagged.path(id).at("/Properties/Tags"));
        assertFalse(expand(queue + "false").path(id).path("Properties").has("Tags"));
    }

    private static String managed(String policy) {
        return "{'Fn::Sub':'arn:${AWS::Partition}:iam::aws:policy/" + policy + "'}";
    }

    private JsonNode role(String properties) throws Exception {
        return expand(properties).at("/FnRole/Properties");
    }

    private JsonNode expand(String properties) throws Exception {
        return template(properties, "").path("Resources");
    }

    private JsonNode template(String properties, String resources) throws Exception {
        return processor.expandSamTemplate(json("""
                {'Transform':'AWS::Serverless-2016-10-31','Conditions':{'C':{'Fn::Equals':['a','a']}},
                 'Resources':{'Fn':{'Type':'AWS::Serverless::Function','Properties':{'Runtime':'python3.12',
                   'Handler':'index.handler','InlineCode':'x'%s}}%s}}
                """.formatted(properties.isEmpty() ? "" : "," + properties, resources)), Map.of(), "aws");
    }

    private JsonNode json(String text) throws Exception {
        return mapper.readTree(text.replace('\'', '"'));
    }
}
