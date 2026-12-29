package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.RdsMockEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;

/** Where one of several requests changes a property, a stack needs the right to the one it makes, and to no other. */
@QuarkusTest
@TestProfile(RdsMockEnforcementProfile.class)
class CloudFormationRequestChoiceIamIntegrationTest extends CloudFormationEnforcementFixture {

    /**
     * The type, the property, what the resource has beside it, what it has before and after the update, the actions of
     * the requests that the update makes, and those of the ones that undo it. {@link CfnRequestChoiceTest} looks here
     * for the actions of each property that several may write.
     */
    static final String CASES = """
            AWS::APS::Workspace | AlertManagerDefinition | "Alias": "NAME" | | "AlertManagerDefinition": "alertmanager_config: \\"{route: {receiver: red}, receivers: [{name: red}]}\\"" | aps:CreateAlertManagerDefinition | aps:DeleteAlertManagerDefinition
            AWS::APS::Workspace | AlertManagerDefinition | "Alias": "NAME" | "AlertManagerDefinition": "alertmanager_config: \\"{route: {receiver: red}, receivers: [{name: red}]}\\"" | "AlertManagerDefinition": "alertmanager_config: \\"{route: {receiver: blue}, receivers: [{name: blue}]}\\"" | aps:PutAlertManagerDefinition | aps:PutAlertManagerDefinition
            AWS::APS::Workspace | LoggingConfiguration | "Alias": "NAME" | | "LoggingConfiguration": {"LogGroupArn": {"Fn::GetAtt": ["First", "Arn"]}} | aps:CreateLoggingConfiguration logs:CreateLogDelivery | aps:DeleteLoggingConfiguration logs:DeleteLogDelivery
            AWS::APS::Workspace | LoggingConfiguration | "Alias": "NAME" | "LoggingConfiguration": {"LogGroupArn": {"Fn::GetAtt": ["First", "Arn"]}} | "LoggingConfiguration": {"LogGroupArn": {"Fn::GetAtt": ["Second", "Arn"]}} | aps:UpdateLoggingConfiguration logs:UpdateLogDelivery | aps:UpdateLoggingConfiguration logs:UpdateLogDelivery
            AWS::APS::Workspace | LoggingConfiguration | "Alias": "NAME" | "LoggingConfiguration": {"LogGroupArn": {"Fn::GetAtt": ["First", "Arn"]}} | | aps:DeleteLoggingConfiguration logs:DeleteLogDelivery | aps:CreateLoggingConfiguration logs:CreateLogDelivery
            AWS::APS::Workspace | QueryLoggingConfiguration | "Alias": "NAME" | | "QueryLoggingConfiguration": {"Destinations": [{"CloudWatchLogs": {"LogGroupArn": {"Fn::GetAtt": ["First", "Arn"]}}, "Filters": {"QspThreshold": 100}}]} | aps:CreateQueryLoggingConfiguration logs:CreateLogDelivery | aps:DeleteQueryLoggingConfiguration logs:DeleteLogDelivery
            AWS::APS::Workspace | QueryLoggingConfiguration | "Alias": "NAME" | "QueryLoggingConfiguration": {"Destinations": [{"CloudWatchLogs": {"LogGroupArn": {"Fn::GetAtt": ["First", "Arn"]}}, "Filters": {"QspThreshold": 100}}]} | "QueryLoggingConfiguration": {"Destinations": [{"CloudWatchLogs": {"LogGroupArn": {"Fn::GetAtt": ["Second", "Arn"]}}, "Filters": {"QspThreshold": 100}}]} | aps:UpdateQueryLoggingConfiguration logs:UpdateLogDelivery | aps:UpdateQueryLoggingConfiguration logs:UpdateLogDelivery
            AWS::APS::Workspace | QueryLoggingConfiguration | "Alias": "NAME" | "QueryLoggingConfiguration": {"Destinations": [{"CloudWatchLogs": {"LogGroupArn": {"Fn::GetAtt": ["First", "Arn"]}}, "Filters": {"QspThreshold": 100}}]} | | aps:DeleteQueryLoggingConfiguration logs:DeleteLogDelivery | aps:CreateQueryLoggingConfiguration logs:CreateLogDelivery
            AWS::CloudWatch::Alarm | ActionConfiguration | "AlarmName": "NAME", "Namespace": "App", "MetricName": "Errors", "Statistic": "Sum", "Period": 60, "EvaluationPeriods": 1, "Threshold": 1, "ComparisonOperator": "GreaterThanThreshold" | | "ActionConfiguration": {"AlarmTagsPropagation": {"Enabled": true}} | cloudwatch:PutMetricAlarm cloudwatch:ListTagsForResource | cloudwatch:PutMetricAlarm
            AWS::CloudWatch::Alarm | ActionConfiguration | "AlarmName": "NAME", "Namespace": "App", "MetricName": "Errors", "Statistic": "Sum", "Period": 60, "EvaluationPeriods": 1, "Threshold": 1, "ComparisonOperator": "GreaterThanThreshold" | "ActionConfiguration": {"AlarmTagsPropagation": {"Enabled": true}} | "ActionConfiguration": {"AlarmTagsPropagation": {"Enabled": false}} | cloudwatch:PutMetricAlarm | cloudwatch:PutMetricAlarm cloudwatch:ListTagsForResource
            AWS::CloudWatch::Alarm | ActionConfiguration | "AlarmName": "NAME", "Namespace": "App", "MetricName": "Errors", "Statistic": "Sum", "Period": 60, "EvaluationPeriods": 1, "Threshold": 1, "ComparisonOperator": "GreaterThanThreshold" | "ActionConfiguration": {"AlarmTagsPropagation": {"Enabled": true}} | "ActionConfiguration": {"AlarmTagsPropagation": {"Enabled": true}}, "AlarmDescription": "two" | cloudwatch:PutMetricAlarm cloudwatch:ListTagsForResource | cloudwatch:PutMetricAlarm cloudwatch:ListTagsForResource
            AWS::CloudWatch::CompositeAlarm | ActionConfiguration | "AlarmName": "NAME", "AlarmRule": "FALSE" | | "ActionConfiguration": {"AlarmTagsPropagation": {"Enabled": true}} | cloudwatch:PutCompositeAlarm cloudwatch:ListTagsForResource | cloudwatch:PutCompositeAlarm
            AWS::CloudWatch::CompositeAlarm | ActionConfiguration | "AlarmName": "NAME", "AlarmRule": "FALSE" | "ActionConfiguration": {"AlarmTagsPropagation": {"Enabled": true}} | "ActionConfiguration": {"AlarmTagsPropagation": {"Enabled": false}} | cloudwatch:PutCompositeAlarm | cloudwatch:PutCompositeAlarm cloudwatch:ListTagsForResource
            AWS::CloudWatch::CompositeAlarm | ActionConfiguration | "AlarmName": "NAME", "AlarmRule": "FALSE" | "ActionConfiguration": {"AlarmTagsPropagation": {"Enabled": true}} | "ActionConfiguration": {"AlarmTagsPropagation": {"Enabled": true}}, "AlarmDescription": "two" | cloudwatch:PutCompositeAlarm cloudwatch:ListTagsForResource | cloudwatch:PutCompositeAlarm cloudwatch:ListTagsForResource
            AWS::Cognito::UserPool | MfaConfiguration | "UserPoolName": "NAME" | "MfaConfiguration": "OFF" | "MfaConfiguration": "OPTIONAL" | cognito-idp:UpdateUserPool | cognito-idp:UpdateUserPool
            AWS::Cognito::UserPool | MfaConfiguration | "UserPoolName": "NAME" | "MfaConfiguration": "OPTIONAL", "EnabledMfas": ["SOFTWARE_TOKEN_MFA"] | "MfaConfiguration": "ON", "EnabledMfas": ["SOFTWARE_TOKEN_MFA"] | cognito-idp:SetUserPoolMfaConfig | cognito-idp:UpdateUserPool cognito-idp:SetUserPoolMfaConfig
            AWS::Cognito::UserPool | MfaConfiguration | "UserPoolName": "NAME" | "MfaConfiguration": "ON", "EnabledMfas": ["SOFTWARE_TOKEN_MFA"] | "MfaConfiguration": "OPTIONAL", "EnabledMfas": ["SOFTWARE_TOKEN_MFA"] | cognito-idp:UpdateUserPool cognito-idp:SetUserPoolMfaConfig | cognito-idp:SetUserPoolMfaConfig
            AWS::DSQL::Cluster | MultiRegionProperties | "DeletionProtectionEnabled": false | "MultiRegionProperties": {"WitnessRegion": "us-west-2"} | "MultiRegionProperties": {"WitnessRegion": "us-east-2"} | dsql:UpdateCluster dsql:PutMultiRegionProperties dsql:PutWitnessRegion | dsql:UpdateCluster dsql:PutMultiRegionProperties dsql:PutWitnessRegion
            AWS::DSQL::Cluster | MultiRegionProperties | "DeletionProtectionEnabled": false | "MultiRegionProperties": {"WitnessRegion": "us-west-2"} | "MultiRegionProperties": {"WitnessRegion": "us-west-2", "Clusters": ["arn:aws:dsql:us-east-2:ACCOUNT:cluster/peerpeerpeerpeerpeerpeer01"]} | dsql:UpdateCluster dsql:PutMultiRegionProperties dsql:PutWitnessRegion dsql:AddPeerCluster | dsql:UpdateCluster dsql:PutMultiRegionProperties dsql:PutWitnessRegion dsql:RemovePeerCluster
            AWS::DSQL::Cluster | MultiRegionProperties | "DeletionProtectionEnabled": false | "MultiRegionProperties": {"Clusters": ["arn:aws:dsql:us-east-2:ACCOUNT:cluster/peerpeerpeerpeerpeerpeer01", "arn:aws:dsql:us-west-2:ACCOUNT:cluster/peerpeerpeerpeerpeerpeer02"]} | "MultiRegionProperties": {"Clusters": ["arn:aws:dsql:us-east-2:ACCOUNT:cluster/peerpeerpeerpeerpeerpeer01"]} | dsql:UpdateCluster dsql:PutMultiRegionProperties dsql:AddPeerCluster dsql:RemovePeerCluster | dsql:UpdateCluster dsql:PutMultiRegionProperties dsql:AddPeerCluster
            AWS::DSQL::Cluster | RecoveryPeriodInDays | "DeletionProtectionEnabled": false | "RecoveryPeriodInDays": 7 | "RecoveryPeriodInDays": 14 | dsql:UpdateCluster dsql:UpdateClusterRecoveryConfiguration | dsql:UpdateCluster dsql:UpdateClusterRecoveryConfiguration
            AWS::DynamoDB::Table | KinesisStreamSpecification | "TableName": "NAME", "AttributeDefinitions": [{"AttributeName": "id", "AttributeType": "S"}], "KeySchema": [{"AttributeName": "id", "KeyType": "HASH"}], "BillingMode": "PAY_PER_REQUEST" | | "KinesisStreamSpecification": {"StreamArn": {"Fn::GetAtt": ["First", "Arn"]}, "ApproximateCreationDateTimePrecision": "MILLISECOND"} | dynamodb:EnableKinesisStreamingDestination iam:CreateServiceLinkedRole | dynamodb:DisableKinesisStreamingDestination
            AWS::DynamoDB::Table | KinesisStreamSpecification | "TableName": "NAME", "AttributeDefinitions": [{"AttributeName": "id", "AttributeType": "S"}], "KeySchema": [{"AttributeName": "id", "KeyType": "HASH"}], "BillingMode": "PAY_PER_REQUEST" | "KinesisStreamSpecification": {"StreamArn": {"Fn::GetAtt": ["First", "Arn"]}, "ApproximateCreationDateTimePrecision": "MILLISECOND"} | "KinesisStreamSpecification": {"StreamArn": {"Fn::GetAtt": ["First", "Arn"]}, "ApproximateCreationDateTimePrecision": "MICROSECOND"} | dynamodb:UpdateKinesisStreamingDestination | dynamodb:UpdateKinesisStreamingDestination
            AWS::DynamoDB::Table | KinesisStreamSpecification | "TableName": "NAME", "AttributeDefinitions": [{"AttributeName": "id", "AttributeType": "S"}], "KeySchema": [{"AttributeName": "id", "KeyType": "HASH"}], "BillingMode": "PAY_PER_REQUEST" | "KinesisStreamSpecification": {"StreamArn": {"Fn::GetAtt": ["First", "Arn"]}, "ApproximateCreationDateTimePrecision": "MILLISECOND"} | "KinesisStreamSpecification": {"StreamArn": {"Fn::GetAtt": ["Second", "Arn"]}, "ApproximateCreationDateTimePrecision": "MILLISECOND"} | dynamodb:EnableKinesisStreamingDestination dynamodb:DisableKinesisStreamingDestination | dynamodb:EnableKinesisStreamingDestination dynamodb:DisableKinesisStreamingDestination
            AWS::DynamoDB::GlobalTable | Replicas[Region]/KinesisStreamSpecification | "TableName": "NAME", "AttributeDefinitions": [{"AttributeName": "id", "AttributeType": "S"}], "KeySchema": [{"AttributeName": "id", "KeyType": "HASH"}], "BillingMode": "PAY_PER_REQUEST" | "Replicas": [{"Region": "us-east-1"}] | "Replicas": [{"Region": "us-east-1", "KinesisStreamSpecification": {"StreamArn": {"Fn::GetAtt": ["First", "Arn"]}, "ApproximateCreationDateTimePrecision": "MILLISECOND"}}] | dynamodb:EnableKinesisStreamingDestination iam:CreateServiceLinkedRole | dynamodb:DisableKinesisStreamingDestination
            AWS::DynamoDB::GlobalTable | Replicas[Region]/KinesisStreamSpecification | "TableName": "NAME", "AttributeDefinitions": [{"AttributeName": "id", "AttributeType": "S"}], "KeySchema": [{"AttributeName": "id", "KeyType": "HASH"}], "BillingMode": "PAY_PER_REQUEST" | "Replicas": [{"Region": "us-east-1", "KinesisStreamSpecification": {"StreamArn": {"Fn::GetAtt": ["First", "Arn"]}, "ApproximateCreationDateTimePrecision": "MILLISECOND"}}] | "Replicas": [{"Region": "us-east-1", "KinesisStreamSpecification": {"StreamArn": {"Fn::GetAtt": ["First", "Arn"]}, "ApproximateCreationDateTimePrecision": "MICROSECOND"}}] | dynamodb:UpdateKinesisStreamingDestination | dynamodb:UpdateKinesisStreamingDestination
            AWS::DynamoDB::GlobalTable | Replicas[Region]/KinesisStreamSpecification | "TableName": "NAME", "AttributeDefinitions": [{"AttributeName": "id", "AttributeType": "S"}], "KeySchema": [{"AttributeName": "id", "KeyType": "HASH"}], "BillingMode": "PAY_PER_REQUEST" | "Replicas": [{"Region": "us-east-1", "KinesisStreamSpecification": {"StreamArn": {"Fn::GetAtt": ["First", "Arn"]}, "ApproximateCreationDateTimePrecision": "MILLISECOND"}}] | "Replicas": [{"Region": "us-east-1", "KinesisStreamSpecification": {"StreamArn": {"Fn::GetAtt": ["Second", "Arn"]}, "ApproximateCreationDateTimePrecision": "MILLISECOND"}}] | dynamodb:EnableKinesisStreamingDestination dynamodb:DisableKinesisStreamingDestination | dynamodb:EnableKinesisStreamingDestination dynamodb:DisableKinesisStreamingDestination
            AWS::DynamoDB::GlobalTable | GlobalSecondaryIndexes | "TableName": "NAME", "AttributeDefinitions": [{"AttributeName": "id", "AttributeType": "S"}], "KeySchema": [{"AttributeName": "id", "KeyType": "HASH"}], "BillingMode": "PAY_PER_REQUEST", "Replicas": [{"Region": "us-east-1"}] | "GlobalSecondaryIndexes": [] | "GlobalSecondaryIndexes": [{"IndexName": "all", "KeySchema": [{"AttributeName": "id", "KeyType": "HASH"}], "Projection": {"ProjectionType": "ALL"}}] | dynamodb:UpdateTable | dynamodb:UpdateTable
            AWS::IAM::Role | Description | "RoleName": "NAME", "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Principal": {"Service": "ec2.amazonaws.com"}, "Action": "sts:AssumeRole"}]} | "Description": "one" | "Description": "two" | iam:UpdateRole | iam:UpdateRole
            AWS::IAM::User | LoginProfile | "UserName": "NAME" | "Path": "/" | "LoginProfile": {"Password": "first-Passw0rd!"} | iam:CreateLoginProfile | iam:DeleteLoginProfile
            AWS::IAM::User | LoginProfile | "UserName": "NAME" | "LoginProfile": {"Password": "first-Passw0rd!"} | "LoginProfile": {"Password": "second-Passw0rd!"} | iam:UpdateLoginProfile | iam:UpdateLoginProfile
            AWS::Kinesis::Stream | RetentionPeriodHours | "Name": "NAME" | "RetentionPeriodHours": 24 | "RetentionPeriodHours": 48 | kinesis:IncreaseStreamRetentionPeriod | kinesis:DecreaseStreamRetentionPeriod
            AWS::Kinesis::Stream | RetentionPeriodHours | "Name": "NAME" | "RetentionPeriodHours": 48 | "RetentionPeriodHours": 24 | kinesis:DecreaseStreamRetentionPeriod | kinesis:IncreaseStreamRetentionPeriod
            AWS::Kinesis::Stream | WarmThroughputMiBps | "Name": "NAME", "StreamModeDetails": {"StreamMode": "ON_DEMAND"} | "WarmThroughputMiBps": 100 | "WarmThroughputMiBps": 200 | kinesis:UpdateStreamWarmThroughput | kinesis:UpdateStreamWarmThroughput
            AWS::MSK::Cluster | ConfigurationInfo | "ClusterName": "NAME", "KafkaVersion": "3.6.0", "NumberOfBrokerNodes": 2, "BrokerNodeGroupInfo": {"InstanceType": "kafka.m5.large", "ClientSubnets": ["subnet-aaa", "subnet-bbb"]} | "ConfigurationInfo": {"Arn": {"Ref": "First"}, "Revision": 1} | "ConfigurationInfo": {"Arn": {"Ref": "Second"}, "Revision": 1} | kafka:UpdateClusterConfiguration | kafka:UpdateClusterConfiguration
            AWS::OpenSearchService::Domain | AdvancedOptions | "DomainName": "NAME" | "AdvancedOptions": {"rest.action.multi.allow_explicit_index": "false"} | "AdvancedOptions": {"rest.action.multi.allow_explicit_index": "true"} | es:UpdateDomainConfig | es:UpdateDomainConfig
            AWS::OpenSearchService::Domain | DeploymentStrategyOptions | "DomainName": "NAME" | "DeploymentStrategyOptions": {"DeploymentStrategy": "Default"} | "DeploymentStrategyOptions": {"DeploymentStrategy": "CapacityOptimized"} | es:UpdateDomainConfig | es:UpdateDomainConfig
            AWS::RDS::DBCluster | EnableHttpEndpoint | "DBClusterIdentifier": "NAME", "Engine": "aurora-postgresql", "MasterUsername": "administrator", "MasterUserPassword": "password123" | "EnableHttpEndpoint": false | "EnableHttpEndpoint": true | rds:EnableHttpEndpoint | rds:DisableHttpEndpoint
            AWS::RDS::DBCluster | EnableHttpEndpoint | "DBClusterIdentifier": "NAME", "Engine": "aurora-postgresql", "MasterUsername": "administrator", "MasterUserPassword": "password123" | "EnableHttpEndpoint": true | "EnableHttpEndpoint": false | rds:DisableHttpEndpoint | rds:EnableHttpEndpoint
            AWS::RDS::DBCluster | EnableHttpEndpoint | "DBClusterIdentifier": "NAME", "Engine": "aurora-postgresql", "MasterUsername": "administrator", "MasterUserPassword": "password123", "EngineMode": "serverless" | "EnableHttpEndpoint": false | "EnableHttpEndpoint": true | rds:ModifyDBCluster | rds:ModifyDBCluster
            AWS::RDS::DBInstance | BackupRetentionPeriod | "DBInstanceIdentifier": "NAME", "DBInstanceClass": "db.t3.micro", "Engine": "postgres", "AllocatedStorage": "20", "MasterUsername": "administrator", "MasterUserPassword": "password123" | "BackupRetentionPeriod": 1 | "BackupRetentionPeriod": 2 | rds:ModifyDBInstance | rds:ModifyDBInstance
            AWS::RDS::DBInstance | PreferredBackupWindow | "DBInstanceIdentifier": "NAME", "DBInstanceClass": "db.t3.micro", "Engine": "postgres", "AllocatedStorage": "20", "MasterUsername": "administrator", "MasterUserPassword": "password123" | "PreferredBackupWindow": "03:00-04:00" | "PreferredBackupWindow": "05:00-06:00" | rds:ModifyDBInstance | rds:ModifyDBInstance
            AWS::RedshiftServerless::Namespace | SnapshotCopyConfigurations | "NamespaceName": "NAME" | "SnapshotCopyConfigurations": [] | "SnapshotCopyConfigurations": [{"DestinationRegion": "us-west-2", "SnapshotRetentionPeriod": 1}] | redshift-serverless:CreateSnapshotCopyConfiguration | redshift-serverless:DeleteSnapshotCopyConfiguration
            AWS::RedshiftServerless::Namespace | SnapshotCopyConfigurations | "NamespaceName": "NAME" | "SnapshotCopyConfigurations": [{"DestinationRegion": "us-west-2", "SnapshotRetentionPeriod": 1}] | "SnapshotCopyConfigurations": [{"DestinationRegion": "us-west-2", "SnapshotRetentionPeriod": 2}] | redshift-serverless:UpdateSnapshotCopyConfiguration | redshift-serverless:UpdateSnapshotCopyConfiguration
            AWS::RedshiftServerless::Namespace | SnapshotCopyConfigurations | "NamespaceName": "NAME" | "SnapshotCopyConfigurations": [{"DestinationRegion": "us-west-2", "SnapshotRetentionPeriod": 1}] | "SnapshotCopyConfigurations": [{"DestinationRegion": "eu-west-1", "SnapshotRetentionPeriod": 1}] | redshift-serverless:CreateSnapshotCopyConfiguration redshift-serverless:DeleteSnapshotCopyConfiguration | redshift-serverless:CreateSnapshotCopyConfiguration redshift-serverless:DeleteSnapshotCopyConfiguration
            AWS::ServiceCatalog::CloudFormationProduct | Description | "Name": "NAME", "Owner": "team", "ProvisioningArtifactParameters": [{"Name": "v1", "DisableTemplateValidation": true, "Info": {"LoadTemplateFromURL": "https://bucket.s3.amazonaws.com/one.json"}}] | "Description": "one" | "Description": "two" | servicecatalog:UpdateProduct | servicecatalog:UpdateProduct
            AWS::ServiceCatalog::CloudFormationProduct | Name | "Owner": "team", "ProvisioningArtifactParameters": [{"Name": "v1", "DisableTemplateValidation": true, "Info": {"LoadTemplateFromURL": "https://bucket.s3.amazonaws.com/one.json"}}] | "Name": "NAME-one" | "Name": "NAME-two" | servicecatalog:UpdateProduct | servicecatalog:UpdateProduct
            """;

    private static final String CLUSTER = "AWS::DSQL::Cluster";
    private static final String UNPROTECTED = "\"DeletionProtectionEnabled\": false";

    /** What the template has twice, as {@code First} and {@code Second}, for a resource of the service to name. */
    private static final Map<String, String> BESIDE = Map.of(
            "AWS::APS", "\"AWS::Logs::LogGroup\", \"Properties\": {\"LogGroupName\": ",
            "AWS::MSK", "\"AWS::MSK::Configuration\", \"Properties\": {"
                    + "\"ServerProperties\": \"auto.create.topics.enable=true\", \"Name\": ",
            "AWS::DynamoDB", "\"AWS::Kinesis::Stream\", \"Properties\": {\"Name\": ");

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = CASES)
    void anUpdateAndItsRollbackNeedTheRequestsTheyMake(String type, String property, String properties, String before,
                                                       String after, String needed, String undoing) {
        List<String> makes = List.of(needed.split(" "));
        String changed = template(type, properties, after);
        deploy("CreateStack", root, template(type, properties, before), "CREATE_COMPLETE");
        for (String action : makes) {
            deploy("UpdateStack", caller(allow("*"), statement("Deny", action, "*")), changed,
                    "UPDATE_ROLLBACK_COMPLETE");
            assertThat(stackEvents(), containsString("is not authorized to perform: " + action));
        }
        Map<String, String> updates = caller(STACKS_ONLY, allow(needed.split(" ")));
        List<String> undoes = List.of(undoing.split(" "));
        for (String lacks : undoes.stream().filter(action -> !makes.contains(action)).toList()) {
            String[] others = Stream.concat(makes.stream(), undoes.stream()).filter(action -> !action.equals(lacks))
                    .toArray(String[]::new);
            assertUndoRefused(caller(STACKS_ONLY, allow(others)), changed, lacks);
            continueRollback(caller(STACKS_ONLY, allow(undoing.split(" "))), "UPDATE_ROLLBACK_COMPLETE");
        }
        if (makes.containsAll(undoes)) {
            deploy("UpdateStack", updates, failingAfter("Resource", changed), "UPDATE_ROLLBACK_COMPLETE");
            assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                    containsString("is not authorized to perform: sns:CreateTopic"));
        }

        deploy("UpdateStack", updates, changed, "UPDATE_COMPLETE");
        deploy("UpdateStack", caller(allow("*")), template(type, properties, before), "UPDATE_COMPLETE");
        deploy("UpdateStack", caller(allow("*")), changed, "UPDATE_COMPLETE");
        deleteStack(root);
    }

    /** The update makes the alarm again that was deleted outside the stack, and its rollback puts the former one. */
    @Test
    void theRollbackOfAnAlarmMadeAgainNeedsTheRequestItMakes() {
        String type = "AWS::CloudWatch::Alarm";
        String properties = """
                "AlarmName": "NAME", "Namespace": "App", "MetricName": "Errors", "Statistic": "Sum", "Period": 60,
                "EvaluationPeriods": 1, "Threshold": 1, "ComparisonOperator": "GreaterThanThreshold"
                """;
        String propagates = "\"ActionConfiguration\": {\"AlarmTagsPropagation\": {\"Enabled\": true}}";
        deploy("CreateStack", root, template(type, properties, propagates), "CREATE_COMPLETE");
        EnforcementFixtures.query(port(), auth(account, "monitoring"), "DeleteAlarms", "AlarmNames.member.1", stack)
                .statusCode(200);

        assertUndoRefused(caller(STACKS_ONLY, allow("cloudwatch:PutMetricAlarm")), template(type, properties, null),
                "cloudwatch:ListTagsForResource");
        continueRollback(caller(STACKS_ONLY, allow("cloudwatch:PutMetricAlarm", "cloudwatch:ListTagsForResource")),
                "UPDATE_ROLLBACK_COMPLETE");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::CloudWatch::Alarm | "AlarmName": "NAME", "Namespace": "App", "MetricName": "Errors", "Statistic": "Sum", "Period": 60, "EvaluationPeriods": 1, "Threshold": 1, "ComparisonOperator": "GreaterThanThreshold" | "ActionConfiguration": {"AlarmTagsPropagation": {"Enabled": true}} | cloudwatch:ListTagsForResource
            AWS::CloudWatch::CompositeAlarm | "AlarmName": "NAME", "AlarmRule": "FALSE" | "ActionConfiguration": {"AlarmTagsPropagation": {"Enabled": true}} | cloudwatch:ListTagsForResource
            AWS::DSQL::Cluster | "DeletionProtectionEnabled": false | "RecoveryPeriodInDays": 7 | dsql:UpdateClusterRecoveryConfiguration
            AWS::DSQL::Cluster | "DeletionProtectionEnabled": false | "MultiRegionProperties": {"WitnessRegion": "us-west-2"} | dsql:PutMultiRegionProperties
            AWS::DSQL::Cluster | "DeletionProtectionEnabled": false | "MultiRegionProperties": {"Clusters": ["arn:aws:dsql:us-east-2:ACCOUNT:cluster/peerpeerpeerpeerpeerpeer01"]} | dsql:AddPeerCluster
            """)
    void aCreateNeedsTheActionOfWhatItGives(String type, String properties, String more, String needed) {
        String template = template(type, properties, more);
        deploy("CreateStack", caller(allow("*"), statement("Deny", needed, "*")), template, "ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + needed));
        deleteStack(root);

        deploy("CreateStack", caller(allow("*")), template, "CREATE_COMPLETE");
        deleteStack(root);
    }

    @ParameterizedTest
    @ValueSource(strings = {"""
            {"Effect": "Allow", "Action": "dsql:*", "Resource": "*",
             "Condition": {"StringEquals": {"aws:RequestTag/team": "red"}}}
            """, """
            {"Effect": "Allow", "Action": "dsql:*", "Resource": "*"},
            {"Effect": "Deny", "Action": "dsql:CreateCluster", "Resource": "*",
             "Condition": {"Null": {"aws:RequestTag/team": "true"}}}
            """})
    void aCreateIsAskedForWithTheTagsItGives(String statements) {
        Map<String, String> creates = caller(STACKS_ONLY, statements);
        deploy("CreateStack", creates, template(CLUSTER, UNPROTECTED, """
                "Tags": [{"Key": "team", "Value": "red"}]
                """), "CREATE_COMPLETE");
        deleteStack(root);

        assertCreateRefused(creates, template(CLUSTER, UNPROTECTED, null), "dsql:CreateCluster", "");
        deleteStack(root);
    }

    private String template(String type, String properties, String more) {
        String made = resource(type, (more == null ? properties : properties + ", " + more).replace("NAME", stack)
                .replace("ACCOUNT", account));
        String beside = BESIDE.get(type.substring(0, type.lastIndexOf("::")));
        if (beside == null) {
            return made;
        }
        String named = "\"%s\": {\"Type\": " + beside + "\"%s-%1$s\"}}, ";
        return made.replaceFirst("\"Resources\":\\{", "\"Resources\":{" + named.formatted("First", stack)
                + named.formatted("Second", stack));
    }
}
