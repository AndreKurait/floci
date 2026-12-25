package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Capability;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Every type whose names are looked up before a stack is provisioned finds the one an earlier stack made, and its
 * service refuses that name where the lookup is off.
 */
@QuarkusTest
class CloudFormationNameConflictTypesIntegrationTest {

    private static final String ROLE = "'arn:aws:iam::000000000000:role/{S}'";
    private static final String BUS = "'arn:aws:events:us-east-1:000000000000:event-bus/default'";
    private static final String TABLE = "'TableName': '{S}', 'BillingMode': 'PAY_PER_REQUEST', 'AttributeDefinitions':"
            + " [{'AttributeName': 'id', 'AttributeType': 'S'}], 'KeySchema': [{'AttributeName': 'id', 'KeyType':"
            + " 'HASH'}]";
    private static final String TRUST = "{'Version': '2012-10-17', 'Statement': [{'Effect': 'Allow', 'Action':"
            + " 'sts:AssumeRole', 'Principal': {'Service': 'ec2.amazonaws.com'}}]}";
    private static final String APPROVAL = "{'Name': '%1$s', 'Actions': [{'Name': '%1$s', 'ActionTypeId': {'Category':"
            + " 'Approval', 'Owner': 'AWS', 'Provider': 'Manual', 'Version': '1'}}]}";

    @RegisterExtension
    final CfnTestStack fixture = new CfnTestStack("cfn-taken");

    /**
     * {@code {S}} stands for the name.
     *
     * @param needed the resources that have to be there first
     */
    private record Named(String type, String identifier, String properties, String... needed) {
        @Override
        public String toString() {
            return type;
        }
    }

    static Stream<Named> named() {
        return Stream.of(
                new Named("AWS::S3::Bucket", "{S}", "'BucketName': '{S}'"),
                new Named("AWS::DynamoDB::Table", "{S}", TABLE),
                new Named("AWS::DynamoDB::GlobalTable", "{S}", TABLE + ", 'Replicas': [{'Region': 'us-east-1'}],"
                        + " 'StreamSpecification': {'StreamViewType': 'NEW_IMAGE'}"),
                new Named("AWS::Logs::LogGroup", "/{S}", "'LogGroupName': '/{S}'"),
                new Named("AWS::IAM::Role", "{S}", "'RoleName': '{S}', 'AssumeRolePolicyDocument': " + TRUST),
                new Named("AWS::IAM::User", "{S}", "'UserName': '{S}'"),
                new Named("AWS::IAM::Group", "{S}", "'GroupName': '{S}'"),
                new Named("AWS::IAM::InstanceProfile", "{S}", "'InstanceProfileName': '{S}', 'Roles':"
                        + " [{'Ref': 'Role'}]", "'Role': {'Type': 'AWS::IAM::Role', 'Properties':"
                        + " {'AssumeRolePolicyDocument': " + TRUST + "}}"),
                new Named("AWS::CloudWatch::Alarm", "{S}", "'AlarmName': '{S}', 'Namespace': 'n', 'MetricName': 'm',"
                        + " 'Statistic': 'Sum', 'Period': 60, 'EvaluationPeriods': 1, 'Threshold': 1,"
                        + " 'ComparisonOperator': 'GreaterThanThreshold'"),
                new Named("AWS::CloudWatch::CompositeAlarm", "{S}", "'AlarmName': '{S}', 'AlarmRule': 'FALSE'"),
                new Named("AWS::CloudWatch::Dashboard", "{S}", "'DashboardName': '{S}', 'DashboardBody':"
                        + " {'widgets': [{'type': 'text', 'properties': {'markdown': 'a'}}]}"),
                new Named("AWS::CloudWatch::MetricStream", "{S}", "'Name': '{S}', 'OutputFormat': 'json', 'RoleArn': "
                        + ROLE + ", 'FirehoseArn': 'arn:aws:firehose:us-east-1:000000000000:deliverystream/metrics'"),
                new Named("AWS::Lambda::Function", "{S}", "'FunctionName': '{S}', 'Runtime': 'python3.12', 'Handler':"
                        + " 'index.handler', 'Role': " + ROLE + ", 'Code': {'ZipFile': 'def handler(e, c): return 1'}"),
                new Named("AWS::ECR::RepositoryCreationTemplate", "{S}", "'Prefix': '{S}', 'AppliedFor':"
                        + " ['REPLICATION']"),
                new Named("AWS::ECR::PullThroughCacheRule", "{S}", "'EcrRepositoryPrefix': '{S}',"
                        + " 'UpstreamRegistryUrl': 'public.ecr.aws'"),
                new Named("AWS::ECR::PullTimeUpdateExclusion", ROLE.replace("'", ""), "'PrincipalArn': " + ROLE),
                new Named("AWS::SNS::Topic", "arn:aws:sns:us-east-1:000000000000:{S}", "'TopicName': '{S}'"),
                new Named("AWS::Events::EventBus", "{S}", "'Name': '{S}'"),
                new Named("AWS::Events::Connection", "{S}", "'Name': '{S}', 'AuthorizationType': 'API_KEY',"
                        + " 'AuthParameters': {'ApiKeyAuthParameters': {'ApiKeyName': 'k', 'ApiKeyValue': 'v'}}"),
                new Named("AWS::Events::ApiDestination", "{S}", "'Name': '{S}', 'HttpMethod': 'POST',"
                        + " 'InvocationEndpoint': 'https://api.example.com/orders', 'ConnectionArn': {'Fn::GetAtt':"
                        + " ['Connection', 'Arn']}", "'Connection': {'Type': 'AWS::Events::Connection', 'Properties':"
                        + " {'AuthorizationType': 'API_KEY', 'AuthParameters': {'ApiKeyAuthParameters':"
                        + " {'ApiKeyName': 'k', 'ApiKeyValue': 'v'}}}}"),
                new Named("AWS::Events::Archive", "{S}", "'ArchiveName': '{S}', 'SourceArn': " + BUS),
                new Named("AWS::SSM::Parameter", "/{S}/a", "'Name': '/{S}/a', 'Type': 'String', 'Value': 'a'"),
                new Named("AWS::SSM::Document", "{S}", "'Name': '{S}', 'DocumentType': 'Command', 'Content':"
                        + " {'schemaVersion': '2.2', 'description': 'd', 'mainSteps': [{'name': 'run', 'action':"
                        + " 'aws:runShellScript', 'inputs': {'runCommand': ['true']}}]}"),
                new Named("AWS::Scheduler::Schedule", "{S}", "'Name': '{S}', 'ScheduleExpression': 'rate(1 day)',"
                        + " 'FlexibleTimeWindow': {'Mode': 'OFF'}, 'Target': {'RoleArn': " + ROLE
                        + ", 'Arn': {'Fn::GetAtt': ['Queue', 'Arn']}}", "'Queue': {'Type': 'AWS::SQS::Queue'}"),
                new Named("AWS::Scheduler::ScheduleGroup", "{S}", "'Name': '{S}'"),
                new Named("AWS::ECS::Cluster", "{S}", "'ClusterName': '{S}'"),
                new Named("AWS::ECS::CapacityProvider", "{S}", "'Name': '{S}', 'AutoScalingGroupProvider':"
                        + " {'AutoScalingGroupArn': 'arn:aws:autoscaling:us-east-1:000000000000:autoScalingGroup:x:"
                        + "autoScalingGroupName/{S}'}"),
                new Named("AWS::EKS::Cluster", "{S}", "'Name': '{S}', 'RoleArn': " + ROLE),
                new Named("AWS::KMS::Alias", "alias/{S}", "'AliasName': 'alias/{S}', 'TargetKeyId': {'Ref': 'Key'}",
                        "'Key': {'Type': 'AWS::KMS::Key'}"),
                new Named("AWS::CodeDeploy::Application", "{S}", "'ApplicationName': '{S}'"),
                new Named("AWS::CodeDeploy::DeploymentConfig", "{S}", "'DeploymentConfigName': '{S}',"
                        + " 'MinimumHealthyHosts': {'Type': 'HOST_COUNT', 'Value': 1}"),
                new Named("AWS::CodeDeploy::DeploymentGroup", "{S}-app|{S}", "'ApplicationName': '{S}-app',"
                        + " 'DeploymentGroupName': '{S}', 'ServiceRoleArn': " + ROLE, "'App': {'Type':"
                        + " 'AWS::CodeDeploy::Application', 'Properties': {'ApplicationName': '{S}-app'}}"),
                new Named("AWS::CodePipeline::Pipeline", "{S}", "'Name': '{S}', 'RoleArn': " + ROLE
                        + ", 'ArtifactStore': {'Type': 'S3', 'Location': 'artifacts'}, 'Stages': ["
                        + APPROVAL.formatted("Gate") + ", " + APPROVAL.formatted("Release") + "]"),
                new Named("AWS::CodeBuild::Project", "{S}", "'Name': '{S}', 'ServiceRole': " + ROLE
                        + ", 'Artifacts': {'Type': 'NO_ARTIFACTS'}, 'Source': {'Type': 'NO_SOURCE', 'BuildSpec':"
                        + " 'version: 0.2'}, 'Environment': {'Type': 'LINUX_CONTAINER', 'ComputeType':"
                        + " 'BUILD_GENERAL1_SMALL', 'Image': 'aws/codebuild/standard:7.0'}"),
                new Named("AWS::Config::ConfigRule", "{S}", "'ConfigRuleName': '{S}', 'Source': {'Owner': 'AWS',"
                        + " 'SourceIdentifier': 'S3_BUCKET_VERSIONING_ENABLED'}"),
                new Named("AWS::AutoScaling::AutoScalingGroup", "{S}", "'AutoScalingGroupName': '{S}', 'MinSize': '0',"
                        + " 'MaxSize': '1', 'AvailabilityZones': ['us-east-1a'], 'LaunchConfigurationName':"
                        + " {'Ref': 'Launch'}", "'Launch': {'Type': 'AWS::AutoScaling::LaunchConfiguration',"
                        + " 'Properties': {'ImageId': 'ami-12345678', 'InstanceType': 'm5.large'}}"),
                new Named("AWS::AutoScaling::LaunchConfiguration", "{S}", "'LaunchConfigurationName': '{S}',"
                        + " 'ImageId': 'ami-12345678', 'InstanceType': 'm5.large'"),
                new Named("AWS::EC2::KeyPair", "{S}", "'KeyName': '{S}'"),
                new Named("AWS::ElastiCache::User", "{S}", "'UserId': '{S}', 'UserName': 'app', 'Engine': 'redis',"
                        + " 'AccessString': 'off -@all', 'NoPasswordRequired': true"),
                new Named("AWS::ElastiCache::UserGroup", "{S}", "'UserGroupId': '{S}', 'Engine': 'redis', 'UserIds':"
                        + " ['{S}-default']", "'User': {'Type': 'AWS::ElastiCache::User', 'Properties': {'UserId':"
                        + " '{S}-default', 'UserName': 'default', 'Engine': 'redis', 'AccessString': 'off -@all',"
                        + " 'NoPasswordRequired': true}}"),
                new Named("AWS::ElastiCache::SubnetGroup", "{S}", "'CacheSubnetGroupName': '{S}', 'Description': 'd',"
                        + " 'SubnetIds': [{'Ref': 'Subnet'}]", "'Vpc': {'Type': 'AWS::EC2::VPC', 'Properties':"
                        + " {'CidrBlock': '10.97.0.0/16'}}", "'Subnet': {'Type': 'AWS::EC2::Subnet', 'Properties':"
                        + " {'VpcId': {'Ref': 'Vpc'}, 'CidrBlock': '10.97.1.0/24'}}"),
                new Named("AWS::Kinesis::Stream", "{S}", "'Name': '{S}', 'ShardCount': 1"),
                new Named("AWS::KinesisFirehose::DeliveryStream", "{S}", "'DeliveryStreamName': '{S}',"
                        + " 'ExtendedS3DestinationConfiguration': {'BucketARN': 'arn:aws:s3:::delivered', 'RoleARN': "
                        + ROLE + "}"),
                new Named("AWS::ResourceGroups::Group", "{S}", "'Name': '{S}', 'ResourceQuery': {'Type':"
                        + " 'TAG_FILTERS_1_0', 'Query': {'ResourceTypeFilters': ['AWS::SQS::Queue'], 'TagFilters':"
                        + " [{'Key': 'env', 'Values': ['dev']}]}}"),
                new Named("AWS::Rekognition::Collection", "{S}", "'CollectionId': '{S}'"),
                new Named("AWS::IoT::JobTemplate", "{S}", "'JobTemplateId': '{S}', 'Description': 'd', 'Document':"
                        + " '{}'"),
                new Named("AWS::LakeFormation::Tag", "{S}", "'TagKey': '{S}', 'TagValues': ['a']"));
    }

    @ParameterizedTest
    @MethodSource("named")
    void aSecondStackOfTheTemplateIsRefused(Named named) {
        CloudFormationClient cfn = fixture.client(CloudFormationClient.builder());
        String name = fixture.name();
        String template = template(named, name, List.of(named.needed()));
        String second = name + "-second";
        String unvalidated = name + "-unvalidated";
        try {
            create(cfn, name, template, false, "CREATE_COMPLETE");
            create(cfn, unvalidated, template(named, name, Stream.of(named.needed())
                    .filter(one -> !one.contains("{S}")).toList()), true, "ROLLBACK_COMPLETE");
            assertEquals(List.of("Named"), cfn.describeStackEvents(request -> request.stackName(unvalidated))
                    .stackEvents().stream().filter(event -> "CREATE_FAILED".equals(event.resourceStatusAsString()))
                    .map(StackEvent::logicalResourceId).toList());
            // Its rollback and its delete leave what the first stack made, which the second one still finds.
            CfnStackWaits.deleteStack(unvalidated);
            create(cfn, second, template, false, "ROLLBACK_COMPLETE");

            assertEquals(List.of("Named NAME_CONFLICT_VALIDATION Resource of type '" + named.type()
                            + "' with identifier '" + named.identifier().replace("{S}", name) + "' already exists."),
                    cfn.describeEvents(request -> request.stackName(second)).operationEvents().stream()
                            .filter(event -> "VALIDATION_ERROR".equals(event.eventTypeAsString())
                                    && "Named".equals(event.logicalResourceId()))
                            .map(event -> event.logicalResourceId() + " " + event.validationName() + " "
                                    + event.validationStatusReason()).toList());
        } finally {
            CfnStackWaits.deleteStack(unvalidated);
            CfnStackWaits.deleteStack(second);
            CfnStackWaits.deleteStack(name);
        }
    }

    private static String template(Named named, String name, List<String> needed) {
        String first = needed.stream().map(one -> one + ", ").collect(Collectors.joining());
        String after = needed.stream().map(one -> one.substring(0, one.indexOf(':'))).collect(Collectors.joining(", "));
        return ("{'Resources': {" + first + "'Named': {'Type': '" + named.type() + "', 'DependsOn': [" + after
                + "], 'Properties': {" + named.properties() + "}}}}").replace("{S}", name).replace('\'', '"');
    }

    private static void create(CloudFormationClient cfn, String stack, String template, boolean unvalidated,
                               String status) {
        cfn.createStack(request -> request.stackName(stack).templateBody(template).disableValidation(unvalidated)
                .capabilities(Capability.CAPABILITY_NAMED_IAM));
        CfnStackWaits.awaitStatus(cfn, stack, status);
    }
}
