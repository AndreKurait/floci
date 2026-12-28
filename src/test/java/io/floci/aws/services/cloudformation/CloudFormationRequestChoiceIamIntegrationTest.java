package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;

/** Where one of several requests changes a property, a stack needs the right to the one it makes, and to no other. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationRequestChoiceIamIntegrationTest extends CloudFormationEnforcementFixture {

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::RDS::DBInstance | "DBInstanceIdentifier": "NAME", "DBInstanceClass": "db.t3.micro", "Engine": "postgres", "AllocatedStorage": "20", "MasterUsername": "administrator", "MasterUserPassword": "password123" | "BackupRetentionPeriod": 1 | "BackupRetentionPeriod": 2 | rds:ModifyDBInstance | rds:PromoteReadReplica
            AWS::RDS::DBInstance | "DBInstanceIdentifier": "NAME", "DBInstanceClass": "db.t3.micro", "Engine": "postgres", "AllocatedStorage": "20", "MasterUsername": "administrator", "MasterUserPassword": "password123" | "PreferredBackupWindow": "03:00-04:00" | "PreferredBackupWindow": "05:00-06:00" | rds:ModifyDBInstance | rds:PromoteReadReplica
            AWS::Kinesis::Stream | "Name": "NAME", "StreamModeDetails": {"StreamMode": "ON_DEMAND"} | "WarmThroughputMiBps": 100 | "WarmThroughputMiBps": 200 | kinesis:UpdateStreamWarmThroughput | kinesis:UpdateStreamMode
            AWS::RedshiftServerless::Namespace | "NamespaceName": "NAME" | "SnapshotCopyConfigurations": [{"DestinationRegion": "us-west-2", "SnapshotRetentionPeriod": 1}] | "SnapshotCopyConfigurations": [{"DestinationRegion": "us-west-2", "SnapshotRetentionPeriod": 2}] | redshift-serverless:UpdateSnapshotCopyConfiguration | redshift-serverless:CreateSnapshotCopyConfiguration
            AWS::RedshiftServerless::Namespace | "NamespaceName": "NAME" | "SnapshotCopyConfigurations": [{"DestinationRegion": "us-west-2", "SnapshotRetentionPeriod": 1}] | "SnapshotCopyConfigurations": [{"DestinationRegion": "eu-west-1", "SnapshotRetentionPeriod": 1}] | redshift-serverless:CreateSnapshotCopyConfiguration | redshift-serverless:UpdateSnapshotCopyConfiguration
            AWS::APS::Workspace | "Alias": "NAME" | "AlertManagerDefinition": "alertmanager_config: \\"{route: {receiver: red}, receivers: [{name: red}]}\\"" | "AlertManagerDefinition": "alertmanager_config: \\"{route: {receiver: blue}, receivers: [{name: blue}]}\\"" | aps:PutAlertManagerDefinition | aps:CreateAlertManagerDefinition
            AWS::OpenSearchService::Domain | "DomainName": "NAME" | "AdvancedOptions": {"rest.action.multi.allow_explicit_index": "false"} | "AdvancedOptions": {"rest.action.multi.allow_explicit_index": "true"} | es:UpdateDomainConfig | es:UpgradeDomain
            AWS::MSK::Cluster | "ClusterName": "NAME", "KafkaVersion": "3.6.0", "NumberOfBrokerNodes": 2, "BrokerNodeGroupInfo": {"InstanceType": "kafka.m5.large", "ClientSubnets": ["subnet-aaa", "subnet-bbb"]} | "ConfigurationInfo": {"Arn": {"Ref": "First"}, "Revision": 1} | "ConfigurationInfo": {"Arn": {"Ref": "Second"}, "Revision": 1} | kafka:UpdateClusterConfiguration | kafka:UpdateClusterKafkaVersion
            AWS::DSQL::Cluster | "DeletionProtectionEnabled": false | "MultiRegionProperties": {"WitnessRegion": "us-west-2"} | "MultiRegionProperties": {"WitnessRegion": "us-east-2"} | dsql:UpdateCluster | sns:Publish
            AWS::DSQL::Cluster | "DeletionProtectionEnabled": false | "MultiRegionProperties": {"WitnessRegion": "us-west-2"} | "MultiRegionProperties": {"WitnessRegion": "us-east-2"} | dsql:PutMultiRegionProperties | sns:Publish
            """)
    void anUpdateNeedsTheRequestItMakes(String type, String properties, String before, String after, String needed,
                                        String other) {
        deploy("CreateStack", root, template(type, properties, before), "CREATE_COMPLETE");

        assertRefused(template(type, properties, after), needed);

        deploy("UpdateStack", caller(allow("*"), statement("Deny", other, "*")), template(type, properties, after),
                "UPDATE_COMPLETE");
        deleteStack(root);
    }

    /** What the update does and what its rollback does are different requests, each asked for as it is made. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::Kinesis::Stream | "Name": "NAME" | "RetentionPeriodHours": 24 | "RetentionPeriodHours": 48 | kinesis:IncreaseStreamRetentionPeriod | kinesis:DecreaseStreamRetentionPeriod
            AWS::Kinesis::Stream | "Name": "NAME" | "RetentionPeriodHours": 48 | "RetentionPeriodHours": 24 | kinesis:DecreaseStreamRetentionPeriod | kinesis:IncreaseStreamRetentionPeriod
            AWS::APS::Workspace | "Alias": "NAME" | "Tags": [] | "AlertManagerDefinition": "alertmanager_config: \\"{route: {receiver: red}, receivers: [{name: red}]}\\"" | aps:CreateAlertManagerDefinition | aps:DeleteAlertManagerDefinition
            AWS::RedshiftServerless::Namespace | "NamespaceName": "NAME" | "SnapshotCopyConfigurations": [] | "SnapshotCopyConfigurations": [{"DestinationRegion": "us-west-2", "SnapshotRetentionPeriod": 1}] | redshift-serverless:CreateSnapshotCopyConfiguration | redshift-serverless:DeleteSnapshotCopyConfiguration
            """)
    void aRollbackNeedsTheRequestThatUndoesIt(String type, String properties, String before, String after,
                                              String needed, String undo) {
        deploy("CreateStack", root, template(type, properties, before), "CREATE_COMPLETE");
        assertRefused(template(type, properties, after), needed);
        Map<String, String> mayNotUndo = caller(allow("*"), statement("Deny", undo, "*"),
                statement("Deny", "sns:CreateTopic", "*"));

        assertUndoRefused(mayNotUndo, template(type, properties, after), undo);
        continueRollback(caller(allow("*"), statement("Deny", needed, "*")), "UPDATE_ROLLBACK_COMPLETE");

        deploy("UpdateStack", caller(allow("*"), statement("Deny", undo, "*")), template(type, properties, after),
                "UPDATE_COMPLETE");
        deleteStack(root);
    }

    private void assertRefused(String template, String needed) {
        deploy("UpdateStack", caller(allow("*"), statement("Deny", needed, "*")), template,
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + needed));
    }

    /** The resource with {@code properties} and {@code more}, beside two configurations of a cluster. */
    private String template(String type, String properties, String more) {
        String made = resource(type, (properties + ", " + more).replace("NAME", stack));
        if (!type.startsWith("AWS::MSK")) {
            return made;
        }
        String configuration = "\"%s\": {\"Type\": \"AWS::MSK::Configuration\", \"Properties\": {\"Name\": \"%s-%1$s\", "
                + "\"ServerProperties\": \"auto.create.topics.enable=true\"}}, ";
        return made.replaceFirst("\"Resources\":\\{", "\"Resources\":{" + configuration.formatted("First", stack)
                + configuration.formatted("Second", stack));
    }
}
