package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * With IAM enforcement on, a template gives a resource a role only as far as the stack's service role, or without one
 * the caller of the operation, may pass it to the resource's service.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationPassedRoleEnforcementIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String JSON_1_1 = "application/x-amz-json-1.1";
    private static final String HANDLE = ",\"Handle\":{\"Type\":\"AWS::CloudFormation::WaitConditionHandle\"}";
    private static final String PASSES_NONE = """
            {"Effect": "Allow", "NotAction": "iam:*", "Resource": "*"}""";
    private static final String PASSES_NO_CONNECTOR = """
            {"Effect": "Allow", "NotAction": "lambda:PassNetworkConnector", "Resource": "*"}""";
    private static final String MANAGED_EGRESS =
            "arn:aws:lambda:us-east-1:aws:network-connector:aws-network-connector:INTERNET_EGRESS";

    /** Each type, the service its role is passed to, and its properties: the role's name, the account, the role's ARN. */
    private enum Passing {
        FUNCTION("AWS::Lambda::Function", "lambda", """
                "Runtime":"nodejs22.x","Handler":"index.handler","Role":"%3$s",
                "Code":{"ZipFile":"exports.handler = async () => 1;"}"""),
        TASK_DEFINITION("AWS::ECS::TaskDefinition", "ecs-tasks", """
                "TaskRoleArn":"%1$s","ContainerDefinitions":[{"Name":"web","Image":"nginx","Memory":128}]"""),
        SERVICE("AWS::ECS::Service", "ecs-tasks", """
                "TaskDefinition":"%1$s","DesiredCount":0"""),
        INSTANCE("AWS::EC2::Instance", "ec2", """
                "ImageId":"ami-12345678","InstanceType":"t3.micro","IamInstanceProfile":"%1$s\""""),
        LAUNCH_TEMPLATE("AWS::EC2::LaunchTemplate", "ec2", """
                "LaunchTemplateData":{"IamInstanceProfile":{"Name":"%1$s"}}"""),
        STATE_MACHINE("AWS::StepFunctions::StateMachine", "states", """
                "RoleArn":"%3$s","DefinitionString":
                "{\\"StartAt\\":\\"Done\\",\\"States\\":{\\"Done\\":{\\"Type\\":\\"Pass\\",\\"End\\":true}}}\""""),
        RULE("AWS::Events::Rule", "events", """
                "ScheduleExpression":"rate(1 day)","RoleArn":"%3$s\""""),
        RULE_TARGET("AWS::Events::Rule", "events", """
                "ScheduleExpression":"rate(1 day)","State":"DISABLED","Targets":[{"Id":"run","RoleArn":"%3$s",
                "Arn":"arn:aws:states:us-east-1:%2$s:stateMachine:run"}]"""),
        PIPE("AWS::Pipes::Pipe", "pipes", """
                "RoleArn":"%3$s","DesiredState":"STOPPED","Source":"arn:aws:sqs:us-east-1:%2$s:source",
                "Target":"arn:aws:sqs:us-east-1:%2$s:target\""""),
        PROJECT("AWS::CodeBuild::Project", "codebuild", """
                "ServiceRole":"%3$s","Artifacts":{"Type":"NO_ARTIFACTS"},
                "Source":{"Type":"NO_SOURCE","BuildSpec":"version: 0.2"},"Environment":{"Type":"LINUX_CONTAINER",
                "ComputeType":"BUILD_GENERAL1_SMALL","Image":"aws/codebuild/standard:7.0"}"""),
        PIPELINE("AWS::CodePipeline::Pipeline", "codepipeline", """
                "RoleArn":"%3$s","ArtifactStore":{"Type":"S3","Location":"artifacts"},"Stages":[
                {"Name":"Gate","Actions":[{"Name":"Gate","ActionTypeId":{"Category":"Approval","Owner":"AWS",
                "Provider":"Manual","Version":"1"}}]},
                {"Name":"Release","Actions":[{"Name":"Release","ActionTypeId":{"Category":"Approval","Owner":"AWS",
                "Provider":"Manual","Version":"1"}}]}]"""),
        STREAM("AWS::KinesisFirehose::DeliveryStream", "firehose", """
                "ExtendedS3DestinationConfiguration":{"BucketARN":"arn:aws:s3:::delivered","RoleARN":"%3$s"}"""),
        STREAM_WITH_A_BACKUP("AWS::KinesisFirehose::DeliveryStream", "firehose", """
                "ExtendedS3DestinationConfiguration":{"BucketARN":"arn:aws:s3:::delivered","S3BackupMode":"Enabled",
                "S3BackupConfiguration":{"BucketARN":"arn:aws:s3:::backup","RoleARN":"%3$s"}}"""),
        STREAM_WITH_A_TRANSFORM("AWS::KinesisFirehose::DeliveryStream", "firehose", """
                "ExtendedS3DestinationConfiguration":{"BucketARN":"arn:aws:s3:::delivered",
                "ProcessingConfiguration":{"Enabled":true,"Processors":[{"Type":"Lambda","Parameters":[
                {"ParameterName":"LambdaArn","ParameterValue":"arn:aws:lambda:us-east-1:%2$s:function:transform"},
                {"ParameterName":"RoleArn","ParameterValue":"%3$s"}]}]}}"""),
        STREAM_OF_A_KINESIS_STREAM("AWS::KinesisFirehose::DeliveryStream", "firehose", """
                "DeliveryStreamType":"KinesisStreamAsSource","KinesisStreamSourceConfiguration":{"RoleARN":"%3$s",
                "KinesisStreamARN":"arn:aws:kinesis:us-east-1:%2$s:stream/source"},
                "ExtendedS3DestinationConfiguration":{"BucketARN":"arn:aws:s3:::delivered"}"""),
        HTTP_STREAM("AWS::KinesisFirehose::DeliveryStream", "firehose", """
                "HttpEndpointDestinationConfiguration":{"EndpointConfiguration":{"Url":"https://one.example.com"},
                "S3Configuration":{"BucketARN":"arn:aws:s3:::backup","RoleARN":"%3$s"}}"""),
        REDSHIFT_STREAM("AWS::KinesisFirehose::DeliveryStream", "firehose", """
                "RedshiftDestinationConfiguration":{"RoleARN":"%3$s","CopyCommand":{"DataTableName":"events"},
                "ClusterJDBCURL":"jdbc:redshift://one.abc123.us-east-1.redshift.amazonaws.com:5439/dev",
                "Username":"loader","Password":"Loader-Passw0rd",
                "S3Configuration":{"BucketARN":"arn:aws:s3:::staging","RoleARN":"%3$s"}}"""),
        FILE_SYSTEM("AWS::EFS::FileSystem", "elasticfilesystem", """
                "ReplicationConfiguration":{"Destinations":[{"Region":"us-west-2","RoleArn":"%3$s"}]}"""),
        SCHEDULE("AWS::Scheduler::Schedule", "scheduler", """
                "ScheduleExpression":"rate(1 day)","FlexibleTimeWindow":{"Mode":"OFF"},"Target":{"RoleArn":"%3$s",
                "Arn":"arn:aws:sqs:us-east-1:%2$s:target"}"""),
        TRANSFER_SERVER("AWS::Transfer::Server", "transfer", """
                "LoggingRole":"%3$s\""""),
        TRANSFER_SERVER_WORKFLOW("AWS::Transfer::Server", "transfer", """
                "WorkflowDetails":{"OnUpload":[{"WorkflowId":"w-1","ExecutionRole":"%3$s"}]}"""),
        TOPIC("AWS::SNS::Topic", "sns", """
                "DeliveryStatusLogging":[{"Protocol":"sqs","SuccessFeedbackRoleArn":"%3$s"}]"""),
        TOPIC_RULE("AWS::IoT::TopicRule", "iot", """
                "TopicRulePayload":{"Sql":"SELECT * FROM 'a'","Actions":[{"Sqs":{"RoleArn":"%3$s",
                "QueueUrl":"http://localhost:4566/%2$s/queue"}}]}"""),
        JOB_DEFINITION("AWS::Batch::JobDefinition", "ecs-tasks", """
                "Type":"container","ContainerProperties":{"Image":"busybox","JobRoleArn":"%3$s",
                "ResourceRequirements":[{"Type":"VCPU","Value":"1"},{"Type":"MEMORY","Value":"512"}]}"""),
        LAUNCH_CONFIGURATION("AWS::AutoScaling::LaunchConfiguration", "ec2", """
                "ImageId":"ami-12345678","InstanceType":"t3.micro","IamInstanceProfile":"%1$s\""""),
        RUNBOOK("AWS::SSM::Document", "ssm", """
                "DocumentType":"Automation","UpdateMethod":"NewVersion","Content":{"schemaVersion":"0.3",
                "assumeRole":"%3$s","mainSteps":[{"name":"wait","action":"aws:sleep",
                "inputs":{"Duration":"PT1S"}}]}"""),
        REST_API("AWS::ApiGateway::RestApi", "apigateway", """
                "Body":{"swagger":"2.0","info":{"title":"api","version":"1"},"paths":{"/":{"get":{"responses":{},
                "x-amazon-apigateway-integration":{"type":"aws","httpMethod":"POST","credentials":"%3$s",
                "uri":"arn:aws:apigateway:us-east-1:sqs:path/%2$s/queue"}}}}}"""),
        HTTP_API("AWS::ApiGatewayV2::Api", "apigateway", """
                "Body":{"openapi":"3.0.1","info":{"title":"api","version":"1"},"paths":{"/":{"get":{
                "x-amazon-apigateway-integration":{"type":"aws_proxy","credentials":"%3$s",
                "payloadFormatVersion":"2.0","uri":"arn:aws:lambda:us-east-1:%2$s:function:handler"}}}}}""");

        private final String type;
        private final String service;
        private final String properties;

        Passing(String type, String service, String properties) {
            this.type = type;
            this.service = service;
            this.properties = properties;
        }
    }

    private String first;
    private String second;

    /** Two roles any service may take, each held by an instance profile and a task definition of its name. */
    @BeforeEach
    void makeTheRoles() {
        first = role("first");
        second = role("second");
    }

    @ParameterizedTest
    @EnumSource
    void aRoleIsGivenToAResourceOnlyByWhoMayPassIt(Passing passing) {
        Map<String, String> passesToAnother = caller(PASSES_NONE, pass(first, "glue"));
        Map<String, String> passesTheFirst = caller(PASSES_NONE, pass(first, passing.service));
        Map<String, String> passesNone = caller(PASSES_NONE);

        assertCreateRefused(passesToAnother, template(passing, "first", ""), "iam:PassRole", first);
        deleteStack(root);
        deploy("CreateStack", passesTheFirst, template(passing, "first", ""), "CREATE_COMPLETE");
        // Floci provisions the unchanged resource again, which hands out no role anew.
        deploy("UpdateStack", passesNone, template(passing, "first", HANDLE), "UPDATE_COMPLETE");
        deploy("UpdateStack", passesTheFirst, template(passing, "second", HANDLE), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), containsString(second));
        deploy("UpdateStack", caller(PASSES_NONE, pass(second, passing.service)), template(passing, "second", HANDLE),
                "UPDATE_COMPLETE");
    }

    /** Code of another's choosing would run as the role as well, so a change needs the role to be passed again. */
    @Test
    void aChangeThatKeepsTheRoleNeedsItPassedAgain() {
        String task = template(Passing.TASK_DEFINITION, "first", "");
        deploy("CreateStack", root, task, "CREATE_COMPLETE");

        deploy("UpdateStack", caller(PASSES_NONE), task.replace("nginx", "attacker"), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), containsString(first));
    }

    /** A new name on an instance launches nothing, so its profile is not passed again. */
    @Test
    void aChangeOfAnInstanceThatKeepsItsProfilePassesNoRole() {
        String instance = template(Passing.INSTANCE, "first", "");
        deploy("CreateStack", root, instance, "CREATE_COMPLETE");

        deploy("UpdateStack", caller(PASSES_NONE), instance.replace("\"ImageId\"",
                "\"Tags\":[{\"Key\":\"Name\",\"Value\":\"web\"}],\"ImageId\""), "UPDATE_COMPLETE");
    }

    @Test
    void anInstanceIsGivenTheProfileOfItsLaunchTemplateOnlyByWhoMayPassItsRole() {
        String name = "template-" + suffix;
        EnforcementFixtures.query(port(), auth(account, "ec2"), "CreateLaunchTemplate", "Version", "2016-11-15",
                "LaunchTemplateName", name, "LaunchTemplateData.IamInstanceProfile.Name", "first-" + suffix)
                .statusCode(200);
        String instance = resource("AWS::EC2::Instance", "\"ImageId\":\"ami-12345678\",\"InstanceType\":\"t3.micro\","
                + "\"LaunchTemplate\":{\"LaunchTemplateName\":\"" + name + "\",\"Version\":\"1\"}");

        assertCreateRefused(caller(PASSES_NONE), instance, "iam:PassRole", first);
        deleteStack(root);
        deploy("CreateStack", caller(PASSES_NONE, pass(first, "ec2")), instance, "CREATE_COMPLETE");
    }

    /**
     * The delivery role of a flow log goes to the flow log service, and a stack creating one is asked for it. Its
     * cross-account role is assumed from the source account and passed to nobody, as CreateFlowLogs has it.
     */
    @Test
    void aFlowLogIsGivenItsDeliveryRoleOnlyByWhoMayPassIt() {
        String flowLog = resource("AWS::EC2::FlowLog", "\"ResourceId\":\"vpc-12345678\",\"ResourceType\":\"VPC\","
                + "\"TrafficType\":\"ALL\",\"LogDestinationType\":\"cloud-watch-logs\",\"LogGroupName\":\"flow-"
                + suffix + "\",\"DeliverLogsPermissionArn\":\"" + first + "\","
                + "\"DeliverCrossAccountRole\":\"" + second + "\"");

        assertCreateRefused(caller(PASSES_NONE, pass(first, "glue")), flowLog, "iam:PassRole", first);
        deleteStack(root);
        deploy("CreateStack", caller(PASSES_NONE, pass(first, "vpc-flow-logs")), flowLog, "CREATE_COMPLETE");
    }

    @Test
    void aMicrovmImageIsBuiltOnlyByWhoMayPassItsNetworkConnector() {
        String image = resource("AWS::Lambda::MicrovmImage", """
                "Name":"image-%s","BuildRoleArn":"%s","CodeArtifact":{"Uri":"s3://code/app.zip"},
                "BaseImageArn":"arn:aws:lambda:us-east-1:aws:microvm-image:al2023-1\""""
                .formatted(suffix, first));

        assertCreateRefused(caller(PASSES_NO_CONNECTOR), image, "lambda:PassNetworkConnector", MANAGED_EGRESS);
        deleteStack(root);
        deploy("CreateStack", caller(PASSES_NO_CONNECTOR, passConnector(MANAGED_EGRESS)), image, "CREATE_COMPLETE");
    }

    @Test
    void anImageThatNamesAConnectorIsBuiltOnlyByWhoMayPassThatOne() {
        String connector = "arn:aws:lambda:us-east-1:" + account + ":network-connector:nc-0123456789abcdef0";
        String image = resource("AWS::Lambda::MicrovmImage", """
                "Name":"named-%s","BuildRoleArn":"%s","CodeArtifact":{"Uri":"s3://code/app.zip"},
                "BaseImageArn":"arn:aws:lambda:us-east-1:aws:microvm-image:al2023-1",
                "EgressNetworkConnectors":["%s"]"""
                .formatted(suffix, first, connector));

        assertCreateRefused(caller(PASSES_NO_CONNECTOR, passConnector(MANAGED_EGRESS)), image,
                "lambda:PassNetworkConnector", connector);
        deleteStack(root);
        deploy("CreateStack", caller(PASSES_NO_CONNECTOR, passConnector(connector)), image, "CREATE_COMPLETE");
    }

    /** The function does not exist, which is said only once the connector may be passed. */
    @Test
    void aWebFunctionRevisionIsGivenItsNetworkConnectorOnlyByWhoMayPassIt() {
        String connector = "arn:aws:lambda:us-east-1:" + account + ":network-connector:nc-0123456789abcdef0:1";
        String revision = resource("AWS::Lambda::WebFunctionRevision", """
                "FunctionName":"missing","BuildConfig":{"CodeConfig":{"S3Object":{"Bucket":"code","Key":"app.zip"}},
                "RuntimeConfig":{"Runtime":"nodejs24.x"}},
                "ServiceConfig":{"ExecutionRoleArn":"%s","EgressNetworkConnectorArn":"%s"}"""
                .formatted(first, connector));

        assertCreateRefused(caller(PASSES_NO_CONNECTOR), revision, "lambda:PassNetworkConnector", connector);
        deleteStack(root);
        deploy("CreateStack", caller(PASSES_NO_CONNECTOR, passConnector(connector)), revision, "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                not(containsString("is not authorized to perform")));
    }

    @Test
    void theStacksServiceRolePassesTheRole() {
        String able = serviceRole("able", PASSES_NONE + "," + pass(first, "states"));
        Map<String, String> caller = caller(PASSES_NONE, pass(able, "cloudformation"));

        createAs(caller, template(Passing.STATE_MACHINE, "first", ""), able);
        assertEquals("CREATE_COMPLETE", terminal());

        send("UpdateStack", root, template(Passing.STATE_MACHINE, "second", ""), able);
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("assumed-role/able-" + suffix + "/AWSCloudFormation"));
    }

    /**
     * The import puts the account in the place of its variable, so the role it gives the method is not the text the
     * document holds.
     */
    @Test
    void aRoleARestApisDocumentNamesIndirectlyIsAskedFor() {
        String indirect = resource("AWS::ApiGateway::RestApi", """
                "Body":{"swagger":"2.0","info":{"title":"api","version":"1"},"paths":{
                "/a":{"get":{"responses":{},"x-amazon-apigateway-integration":{"type":"aws","httpMethod":"POST",
                "credentials":"%s","uri":"arn:aws:apigateway:us-east-1:sqs:path/%s/queue"}}}}}"""
                .formatted(first.replace(account, "${AWS::AccountId}"), account));

        assertCreateRefused(caller(PASSES_NONE), indirect, "iam:PassRole", first);
        deleteStack(root);
        deploy("CreateStack", caller(PASSES_NONE, pass(first, "apigateway")), indirect, "CREATE_COMPLETE");
    }

    /** The unchanged template names a parameter that now holds another role. */
    @Test
    void anotherRoleBehindAnUnchangedTemplateIsAskedFor() {
        parameter(first);
        String template = template(Passing.STATE_MACHINE, "first", "")
                .replace(first, "{{resolve:ssm:/role-" + suffix + "}}");
        String withHandle = template(Passing.STATE_MACHINE, "first", HANDLE)
                .replace(first, "{{resolve:ssm:/role-" + suffix + "}}");
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        parameter(second);

        deploy("UpdateStack", caller(PASSES_NONE), withHandle,
                "UPDATE_ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), containsString(second));
    }

    /** What a rollback puts back is what the resource had, which its stack was allowed before. */
    @Test
    void aRollbackPutsTheEarlierRoleBackWithoutAskingForIt() {
        deploy("CreateStack", root, template(Passing.STATE_MACHINE, "first", ""), "CREATE_COMPLETE");
        String failing = ",\"Fails\":{\"Type\":\"AWS::SQS::Queue\",\"DependsOn\":\"Resource\","
                + "\"Properties\":{\"MessageRetentionPeriod\":1}}";

        deploy("UpdateStack", caller(PASSES_NONE, pass(second, "states")),
                template(Passing.STATE_MACHINE, "second", failing), "UPDATE_ROLLBACK_COMPLETE");

        String described = given().header("Authorization", auth(account, "states"))
                .header("X-Amz-Target", "AWSStepFunctions.DescribeStateMachine")
                .contentType("application/x-amz-json-1.0").body("{\"stateMachineArn\":\"" + physicalId() + "\"}")
                .when().post("/").then().statusCode(200).extract().asString();
        assertThat(described, containsString(first));
    }

    /** As above, for a type whose previous properties are written again and a role that came from a parameter. */
    @Test
    void aRollbackPutsTheEarlierRoleOfAParameterThatMovedBackWithoutAskingForIt() {
        String reference = "{{resolve:ssm:/role-" + suffix + "}}";
        parameter(first);
        deploy("CreateStack", root, template(Passing.FUNCTION, "first", "").replace(first, reference),
                "CREATE_COMPLETE");
        parameter(second);
        String failing = ",\"Fails\":{\"Type\":\"AWS::SQS::Queue\",\"DependsOn\":\"Resource\","
                + "\"Properties\":{\"MessageRetentionPeriod\":1}}";

        deploy("UpdateStack", caller(PASSES_NONE, pass(second, "lambda")),
                template(Passing.FUNCTION, "first", failing).replace(first, reference), "UPDATE_ROLLBACK_COMPLETE");

        given().header("Authorization", auth(account, "lambda"))
                .when().get("/2015-03-31/functions/" + physicalId() + "/configuration").then().statusCode(200)
                .body("Role", equalTo(first));
    }

    private String physicalId() {
        return cfn("DescribeStackResource", root).formParam("LogicalResourceId", "Resource").when().post("/")
                .then().statusCode(200).extract().xmlPath().getString("**.find { it.name() == 'PhysicalResourceId' }");
    }

    private String role(String name) {
        String trust = TRUST_EC2.replace("\"ec2.amazonaws.com\"", "[\"ec2.amazonaws.com\",\"lambda.amazonaws.com\","
                + "\"states.amazonaws.com\",\"ecs-tasks.amazonaws.com\",\"scheduler.amazonaws.com\","
                + "\"pipes.amazonaws.com\",\"events.amazonaws.com\",\"codebuild.amazonaws.com\","
                + "\"codepipeline.amazonaws.com\",\"firehose.amazonaws.com\",\"sns.amazonaws.com\","
                + "\"iot.amazonaws.com\",\"ssm.amazonaws.com\",\"apigateway.amazonaws.com\",\"transfer.amazonaws.com\","
                + "\"elasticfilesystem.amazonaws.com\",\"vpc-flow-logs.amazonaws.com\"]");
        String named = name + "-" + suffix;
        String arn = EnforcementFixtures.createRole(cleanup, port(), account, "/", named, trust, NOTHING);
        iam("CreateInstanceProfile", "InstanceProfileName", named).statusCode(200);
        iam("AddRoleToInstanceProfile", "InstanceProfileName", named, "RoleName", named).statusCode(200);
        cleanup.register(() -> {
            iam("RemoveRoleFromInstanceProfile", "InstanceProfileName", named, "RoleName", named);
            iam("DeleteInstanceProfile", "InstanceProfileName", named);
        });
        ecs("RegisterTaskDefinition", "{\"family\":\"" + named + "\",\"taskRoleArn\":\"" + arn
                + "\",\"containerDefinitions\":[{\"name\":\"web\",\"image\":\"nginx\",\"memory\":128}]}");
        ecs("CreateCluster", "{\"clusterName\":\"default\"}");
        return arn;
    }

    private void ecs(String action, String body) {
        given().header("Authorization", auth(account, "ecs")).contentType(JSON_1_1).body(body)
                .header("X-Amz-Target", "AmazonEC2ContainerServiceV20141113." + action)
                .when().post("/").then().statusCode(200);
    }

    private void parameter(String value) {
        given().header("Authorization", auth(account, "ssm")).contentType(JSON_1_1)
                .header("X-Amz-Target", "AmazonSSM.PutParameter").body("{\"Name\":\"/role-" + suffix
                        + "\",\"Type\":\"String\",\"Overwrite\":true,\"Value\":\"" + value + "\"}")
                .when().post("/").then().statusCode(200);
    }

    private static String pass(String role, String service) {
        return "{\"Effect\":\"Allow\",\"Action\":\"iam:PassRole\",\"Resource\":\"" + role
                + "\",\"Condition\":{\"StringEquals\":{\"iam:PassedToService\":\"" + service + ".amazonaws.com\"}}}";
    }

    private static String passConnector(String connector) {
        return statement("Allow", "lambda:PassNetworkConnector", connector);
    }

    private String template(Passing passing, String role, String more) {
        String properties = passing.properties.formatted(role + "-" + suffix, account, List.of(first, second)
                .get("first".equals(role) ? 0 : 1));
        String template = resource(passing.type, properties);
        return template.substring(0, template.length() - 2) + more + "}}";
    }
}
