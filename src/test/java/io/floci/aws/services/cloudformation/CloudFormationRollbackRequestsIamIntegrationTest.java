package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CostAndUsageReportFixtures;
import io.floci.aws.testing.DataExportFixtures;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.RdsMockEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.path.xml.XmlPath;
import io.restassured.specification.RequestSpecification;
import org.hamcrest.Matcher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.refusalOf;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The rollback of an update makes the opposite requests, so it needs the right to those and not to the update's. */
@QuarkusTest
@TestProfile(RdsMockEnforcementProfile.class)
class CloudFormationRollbackRequestsIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String ALL = statement("Allow", "*", "*");
    private static final String NO_TOPIC = statement("Deny", "sns:CreateTopic", "*");

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            s3tables:PutTableBucketEncryption | s3tables:DeleteTableBucketEncryption | "EncryptionConfiguration": {"SSEAlgorithm": "AES256"}
            s3tables:PutTableBucketMetricsConfiguration | s3tables:DeleteTableBucketMetricsConfiguration | "MetricsConfiguration": {"Status": "Enabled"}
            s3tables:TagResource | s3tables:UntagResource | "Tags": [{"Key": "team", "Value": "red"}]
            """)
    void aTableBucketIsPutBackOnlyByWhoMay(String give, String take, String setting) {
        assertUndoneOnlyByWhoMay(give, take,
                resource("AWS::S3Tables::TableBucket", "\"TableBucketName\": \"" + stack + "\""),
                resource("AWS::S3Tables::TableBucket", "\"TableBucketName\": \"" + stack + "\", " + setting));
    }

    @Test
    void aTableIsPutBackOnlyByWhoMay() {
        String one = table("one", "");
        String two = table("two", "");
        deploy("CreateStack", root, one, "CREATE_COMPLETE");
        assertUndoRefused(caller(ALL, NO_TOPIC, noRename("two")), "Table", two, "s3tables:RenameTable");
        continueRollback(caller(ALL, noRename("one")), "UPDATE_ROLLBACK_COMPLETE");

        String tagged = table("one", ", \"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}]");
        String untag = "s3tables:UntagResource";
        assertUndoRefused(caller(ALL, NO_TOPIC, statement("Deny", untag, "*")), "Table", tagged, untag);
        continueRollback(caller(ALL, statement("Deny", "s3tables:TagResource", "*")), "UPDATE_ROLLBACK_COMPLETE");
        deleteStack(root);
    }

    private static String noRename(String name) {
        return """
                {"Effect": "Deny", "Action": "s3tables:RenameTable", "Resource": "*",
                 "Condition": {"StringEquals": {"s3tables:tableName": "%s"}}}""".formatted(name);
    }

    private String table(String name, String more) {
        return """
                {"Resources": {
                  "Bucket": {"Type": "AWS::S3Tables::TableBucket", "Properties": {"TableBucketName": "%s"}},
                  "Space": {"Type": "AWS::S3Tables::Namespace", "Properties": {
                    "TableBucketARN": {"Ref": "Bucket"}, "Namespace": "space"}},
                  "Table": {"Type": "AWS::S3Tables::Table", "DependsOn": "Space", "Properties": {
                    "TableBucketARN": {"Ref": "Bucket"}, "Namespace": "space", "TableName": "%s",
                    "OpenTableFormat": "ICEBERG"%s}}}}""".formatted(stack, name, more);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::WAFv2::IPSet | "IPAddressVersion": "IPV4", "Addresses": []
            AWS::WAFv2::RegexPatternSet | "RegularExpressionList": ["a"]
            AWS::WAFv2::RuleGroup | "Capacity": 1, "VisibilityConfig": {"CloudWatchMetricsEnabled": false, "MetricName": "m", "SampledRequestsEnabled": false}
            AWS::WAFv2::WebACL | "DefaultAction": {"Allow": {}}, "VisibilityConfig": {"CloudWatchMetricsEnabled": false, "MetricName": "m", "SampledRequestsEnabled": false}
            """)
    void theTagsOfAWafResourceArePutBackOnlyByWhoMay(String type, String properties) {
        String set = "\"Name\": \"" + stack + "\", \"Scope\": \"REGIONAL\", " + properties;
        assertUndoneOnlyByWhoMay("wafv2:TagResource", "wafv2:UntagResource", resource(type, set),
                resource(type, set + ", \"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}]"));
    }

    /** The move writes the secret it leaves, too, and so does its rollback. */
    @Test
    void anAttachmentLeavesASecretOnlyForWhoMayWriteIt() {
        deploy("CreateStack", root, attachedTo("One"), "CREATE_COMPLETE");
        assertThat(secret("one"), containsString("dbInstanceIdentifier"));
        String write = "secretsmanager:PutSecretValue";

        deploy("UpdateStack", caller(ALL, statement("Deny", write, "arn:aws:secretsmanager:*:*:secret:" + stack
                + "-one-*")), attachedTo("Two"), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString(refusalOf(write)));
        assertThat(secret("one"), containsString("dbInstanceIdentifier"));
        assertThat(secret("two"), not(containsString("dbInstanceIdentifier")));

        deploy("UpdateStack", caller(ALL, NO_TOPIC), failingAfter("Resource", attachedTo("Two")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(secret("one"), containsString("dbInstanceIdentifier"));
        assertThat(secret("two"), not(containsString("dbInstanceIdentifier")));
        deleteStack(root);
    }

    private String attachedTo(String secret) {
        return """
                {"Resources": {
                  "Database": {"Type": "AWS::RDS::DBInstance", "Properties": {"Engine": "postgres",
                    "MasterUsername": "dbadmin", "MasterUserPassword": "database-password",
                    "DBInstanceClass": "db.t3.micro", "AllocatedStorage": 20}},
                  "One": {"Type": "AWS::SecretsManager::Secret", "Properties": {"Name": "%1$s-one",
                    "SecretString": "{\\"username\\":\\"one\\",\\"password\\":\\"own\\"}"}},
                  "Two": {"Type": "AWS::SecretsManager::Secret", "Properties": {"Name": "%1$s-two",
                    "SecretString": "{\\"username\\":\\"two\\",\\"password\\":\\"own\\"}"}},
                  "Resource": {"Type": "AWS::SecretsManager::SecretTargetAttachment", "Properties": {
                    "SecretId": {"Ref": "%2$s"}, "TargetType": "AWS::RDS::DBInstance",
                    "TargetId": {"Ref": "Database"}}}}}""".formatted(stack, secret);
    }

    private String secret(String name) {
        return read("secretsmanager secretsmanager.GetSecretValue {\"SecretId\":\"" + stack + "-" + name + "\"}");
    }

    @Test
    void theSubscriptionsOfATopicArePutBackOnlyByWhoMay() {
        String topic = "\"TopicName\": \"" + stack + "\", \"Subscription\": [{\"Protocol\": \"email\", "
                + "\"Endpoint\": \"a@example.com\"}%s]";
        assertUndoneOnlyByWhoMay("sns:Subscribe", "sns:Unsubscribe", resource("AWS::SNS::Topic", topic.formatted("")),
                resource("AWS::SNS::Topic",
                        topic.formatted(", {\"Protocol\": \"email\", \"Endpoint\": \"b@example.com\"}")));
    }

    @Test
    void theInstancesOfAStackSetArePutBackOnlyByWhoMay() {
        EnforcementFixtures.createStackSetRoles(cleanup, port(), account, policyOf(ALL));
        assertUndoneOnlyByWhoMay("cloudformation:CreateStackInstances", "cloudformation:DeleteStackInstances",
                stackSet("[\"us-east-1\"]"), stackSet("[\"us-east-1\", \"eu-west-1\"]"));
    }

    /** The instances alone are put back without an update of the stack set, and its tags are not. */
    @Test
    void aStackSetIsPutBackOnlyByWhoMayUpdateIt() {
        EnforcementFixtures.createStackSetRoles(cleanup, port(), account, policyOf(ALL));
        String update = "cloudformation:UpdateStackSet";
        String untag = "cloudformation:UntagResource";
        String one = stackSet("[\"us-east-1\"]");
        deploy("CreateStack", root, one, "CREATE_COMPLETE");

        assertUndoRefused(caller(ALL, NO_TOPIC, statement("Deny", "cloudformation:DeleteStackInstances", "*")),
                stackSet("[\"us-east-1\", \"eu-west-1\"]"), "cloudformation:DeleteStackInstances");
        continueRollback(caller(ALL, statement("Deny", update, "*")), "UPDATE_ROLLBACK_COMPLETE");

        assertUndoRefused(caller(ALL, NO_TOPIC, statement("Deny", untag, "*")), one.replace("\"PermissionModel\"",
                "\"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}], \"PermissionModel\""), untag);
        continueRollback(caller(ALL, statement("Deny", update, "*")), "UPDATE_ROLLBACK_FAILED");
        assertThat(stackEvents(), containsString(refusalOf(update)));
        continueRollback(root, "UPDATE_ROLLBACK_COMPLETE");
        deleteStack(root);
    }

    /** The handler of the type puts the tags back with the whole update. */
    @Test
    void theTagsOfAnAmplifyAppArePutBackOnlyByWhoMayUpdateIt() {
        String app = "\"Name\": \"" + stack + "\"";
        String update = "amplify:UpdateApp";
        String untag = "amplify:UntagResource";
        deploy("CreateStack", root, resource("AWS::Amplify::App", app), "CREATE_COMPLETE");

        assertUndoRefused(caller(ALL, NO_TOPIC, statement("Deny", untag, "*")), resource("AWS::Amplify::App", app
                + ", \"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}]"), untag);
        continueRollback(caller(ALL, statement("Deny", update, "*")), "UPDATE_ROLLBACK_FAILED");
        assertThat(stackEvents(), containsString(refusalOf(update)));
        continueRollback(root, "UPDATE_ROLLBACK_COMPLETE");
        deleteStack(root);
    }

    /** A sampling rule stands for the types that {@code InPlaceCfnLifecycle} changes. */
    @Test
    void aSamplingRuleStaysWhereItsTagsArePutBack() {
        changeBeforeTheTagsArePutBack("AWS::XRay::SamplingRule", """
                "SamplingRule": {"RuleName": "undo-%s", "Priority": 10, "FixedRate": 0.1, "ReservoirSize": 1,
                 "ServiceName": "*", "ServiceType": "*", "Host": "*", "HTTPMethod": "*", "URLPath": "*",
                 "ResourceARN": "*", "Version": 1}""".formatted(suffix), "xray", "UpdateSamplingRule",
                "{\"SamplingRuleUpdate\": {\"RuleName\": \"undo-" + suffix + "\", \"FixedRate\": 0.5}}");

        assertThat(call("xray", "GetSamplingRules", "{}"), containsString("\"FixedRate\":0.5"));
        deleteStack(root);
    }

    @Test
    void theLoggingOfAVectorBucketStaysWhereItsTagsArePutBack() {
        String target = "target-" + suffix;
        EnforcementFixtures.createVersionedBucket(cleanup, port(), auth(account, "s3"), target);

        changeBeforeTheTagsArePutBack("AWS::S3Vectors::VectorBucket", """
                "VectorBucketName": "undo-%s", "LoggingConfiguration": {"TargetBucket": "%s", "TargetPrefix": "first/",
                 "TargetObjectKeyFormat": {"PartitionedPrefix": {"PartitionDateSource": "EventTime"}}}"""
                .formatted(suffix, target), "s3vectors", "PutVectorBucketLogging", """
                {"vectorBucketName": "undo-%s", "vectorBucketLoggingStatus": {"loggingEnabled": {
                 "targetBucket": "%s", "targetPrefix": "by-hand/", "targetObjectKeyFormat":
                 {"partitionedPrefix": {"partitionDateSource": "EventTime"}}}}}""".formatted(suffix, target));

        assertThat(call("s3vectors", "GetVectorBucketLogging", "{\"vectorBucketName\": \"undo-" + suffix + "\"}"),
                containsString("by-hand/"));
        deleteStack(root);
    }

    @Test
    void theTextSearchOfAVectorIndexStaysWhereItsTagsArePutBack() {
        String bucket = "\"vectorBucketName\": \"undo-" + suffix + "\"";
        call("s3vectors", "CreateVectorBucket", "{" + bucket + "}");
        String index = "{" + bucket + ", \"indexName\": \"index\"";

        changeBeforeTheTagsArePutBack("AWS::S3Vectors::Index", """
                "VectorBucketName": "undo-%s", "IndexName": "index", "DataType": "float32", "Dimension": 3,
                "DistanceMetric": "cosine",
                "MetadataConfiguration": {"TextSearchConfigurations": [{"MetadataKey": "title"}]}""".formatted(suffix),
                "s3vectors", "UpdateMetadataConfiguration",
                index + ", \"add\": {\"textSearchConfigurations\": [{\"metadataKey\": \"by-hand\"}]}}");

        assertThat(call("s3vectors", "GetIndex", index + "}"), containsString("by-hand"));
        deleteStack(root);
        call("s3vectors", "DeleteVectorBucket", "{" + bucket + "}");
    }

    /**
     * An update of the tags alone could not be undone, and {@code change} is made by {@code operation} before that is
     * continued by somebody without the right to it, who only puts the tags back.
     */
    private void changeBeforeTheTagsArePutBack(String type, String properties, String service, String operation,
                                               String change) {
        String untag = service + ":UntagResource";
        deploy("CreateStack", root, resource(type, properties), "CREATE_COMPLETE");
        assertUndoRefused(caller(ALL, NO_TOPIC, statement("Deny", untag, "*")), resource(type, properties
                + ", \"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}]"), untag);
        call(service, operation, change);

        continueRollback(caller(ALL, statement("Deny", service + ":" + operation, "*")), "UPDATE_ROLLBACK_COMPLETE");
    }

    private String call(String service, String operation, String body) {
        return given().header("Authorization", auth(account, service)).contentType("application/json").body(body)
                .post("/" + operation).then().statusCode(200).extract().asString();
    }

    private String stackSet(String regions) {
        return resource("AWS::CloudFormation::StackSet", """
                "StackSetName": "set-%s", "PermissionModel": "SELF_MANAGED",
                "TemplateBody": "{\\"Resources\\": {\\"Made\\": {\\"Type\\": \\"AWS::SQS::Queue\\"}}}",
                "StackInstancesGroup": [{"DeploymentTargets": {"Accounts": ["%s"]}, "Regions": %s}]"""
                .formatted(suffix, account, regions));
    }

    /** A report is put back as it was, whatever the policy of the bucket it had says by then. */
    @Test
    void aCostReportIsPutBackAlthoughItsBucketsPolicyIsGone() {
        String owner = auth(account, "s3");
        for (String bucket : List.of(stack + "-one", stack + "-two")) {
            EnforcementFixtures.createBucketWithPolicy(cleanup, port(), owner, bucket,
                    CostAndUsageReportFixtures.bucketPolicy(bucket, account));
        }
        deploy("CreateStack", root, report(stack + "-one"), "CREATE_COMPLETE");
        given().header("Authorization", owner).queryParam("policy", "").delete("/" + stack + "-one")
                .then().statusCode(204);

        send("UpdateStack", caller(ALL, NO_TOPIC), failingAfter("Resource", report(stack + "-two")), null);
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));

        given().header("Authorization", auth(account, "cur"))
                .header("X-Amz-Target", "AWSOrigamiServiceGatewayService.DescribeReportDefinitions")
                .contentType("application/x-amz-json-1.1").body("{}").post("/")
                .then().statusCode(200).body("ReportDefinitions.S3Bucket", contains(stack + "-one"));
        deleteStack(root);
    }

    private String report(String bucket) {
        return resource("AWS::CUR::ReportDefinition", """
                "ReportName": "%s", "TimeUnit": "DAILY", "S3Region": "us-east-1", "S3Bucket": "%s", "S3Prefix": "p",
                "ReportVersioning": "CREATE_NEW_REPORT", "Compression": "Parquet", "Format": "Parquet",
                "RefreshClosedReports": false""".formatted(stack, bucket));
    }

    /** Another caller may continue the rollback, who needs the action of CUR that an export of its table takes too. */
    @Test
    void aDataExportIsPutBackOnlyByWhoMay() {
        String put = "cur:PutReportDefinition";
        String tag = "bcm-data-exports:TagResource";
        EnforcementFixtures.createBucketWithPolicy(cleanup, port(), auth(account, "s3"), stack + "-exports",
                DataExportFixtures.bucketPolicy(stack + "-exports", account));
        deploy("CreateStack", root, export("a", ", \"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}]"),
                "CREATE_COMPLETE");
        assertUndoRefused(caller(ALL, NO_TOPIC, statement("Deny", tag, "*")), export("b", ""), tag);

        continueRollback(caller(ALL, statement("Deny", put, "*")), "UPDATE_ROLLBACK_FAILED");
        continueRollback(root, "UPDATE_ROLLBACK_COMPLETE");
        deleteStack(root);
    }

    private String export(String description, String more) {
        return resource("AWS::BCMDataExports::Export", """
                "Export": {"Name": "%1$s", "Description": "%2$s",
                  "DataQuery": {"QueryStatement": "SELECT line_item_usage_amount FROM COST_AND_USAGE_REPORT"},
                  "RefreshCadence": {"Frequency": "SYNCHRONOUS"}, "DestinationConfigurations": {"S3Destination": {
                    "S3Bucket": "%1$s-exports", "S3Prefix": "p", "S3Region": "us-east-1", "S3OutputConfigurations": {
                      "Compression": "PARQUET", "Format": "PARQUET", "OutputType": "CUSTOM",
                      "Overwrite": "OVERWRITE_REPORT"}}}}%3$s""".formatted(stack, description, more));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            kms:EnableKey | kms:DisableKey | AWS::KMS::Key | "Enabled": false | "Enabled": true
            kms:EnableKeyRotation | kms:DisableKeyRotation | AWS::KMS::Key | "EnableKeyRotation": false | "EnableKeyRotation": true
            events:PutTargets | events:RemoveTargets | AWS::Events::Rule | "ScheduleExpression": "rate(1 day)", "Targets": [{"Id": "a", "Arn": "arn:aws:sqs:us-east-1:000000000000:a"}] | "ScheduleExpression": "rate(1 day)", "Targets": [{"Id": "a", "Arn": "arn:aws:sqs:us-east-1:000000000000:a"}, {"Id": "b", "Arn": "arn:aws:sqs:us-east-1:000000000000:b"}]
            elasticloadbalancing:EnableAvailabilityZonesForLoadBalancer | elasticloadbalancing:DisableAvailabilityZonesForLoadBalancer | AWS::ElasticLoadBalancing::LoadBalancer | "Listeners": [{"LoadBalancerPort": "80", "InstancePort": "80", "Protocol": "HTTP"}], "AvailabilityZones": ["us-east-1a"] | "Listeners": [{"LoadBalancerPort": "80", "InstancePort": "80", "Protocol": "HTTP"}], "AvailabilityZones": ["us-east-1a", "us-east-1b"]
            """)
    void aPropertyIsPutBackOnlyByWhoMay(String give, String take, String type, String without, String with) {
        assertUndoneOnlyByWhoMay(give, take, resource(type, without), resource(type, with));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            kms:TagResource | kms:UntagResource | AWS::KMS::Key | "Description": "k" | "Tags": [{"Key": "team", "Value": "red"}]
            logs:PutRetentionPolicy | logs:DeleteRetentionPolicy | AWS::Logs::LogGroup | "LogGroupClass": "STANDARD" | "RetentionInDays": 7
            s3:PutBucketWebsite | s3:DeleteBucketWebsite | AWS::S3::Bucket | "BucketEncryption": {"ServerSideEncryptionConfiguration": [{"ServerSideEncryptionByDefault": {"SSEAlgorithm": "AES256"}}]} | "WebsiteConfiguration": {"IndexDocument": "index.html"}
            backup:PutBackupVaultAccessPolicy | backup:DeleteBackupVaultAccessPolicy | AWS::Backup::BackupVault | "BackupVaultName": "v" | "AccessPolicy": {"Version": "2012-10-17", "Statement": [{"Effect": "Deny", "Principal": "*", "Action": "backup:DeleteRecoveryPoint", "Resource": "*"}]}
            """)
    void aPropertyThatWasTakenAwayIsGivenBackOnlyByWhoMay(String give, String take, String type, String kept,
                                                          String taken) {
        deploy("CreateStack", root, resource(type, kept + ", " + taken), "CREATE_COMPLETE");
        assertUndoRefused(caller(ALL, NO_TOPIC, statement("Deny", give, "*")), resource(type, kept), give);
        continueRollback(caller(ALL, statement("Deny", take, "*")), "UPDATE_ROLLBACK_COMPLETE");
        deleteStack(root);
    }

    /** Who may write the property alone can neither remove it nor have an update undone that added it. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            logs:PutRetentionPolicy | logs:DeleteRetentionPolicy | AWS::Logs::LogGroup | "LogGroupClass": "STANDARD" | "RetentionInDays": 7
            kms:EnableKeyRotation | kms:DisableKeyRotation | AWS::KMS::Key | "Description": "k" | "EnableKeyRotation": true
            s3:PutBucketWebsite | s3:DeleteBucketWebsite | AWS::S3::Bucket | "AccessControl": "Private" | "WebsiteConfiguration": {"IndexDocument": "index.html"}
            elasticfilesystem:PutFileSystemPolicy | elasticfilesystem:DeleteFileSystemPolicy | AWS::EFS::FileSystem | "PerformanceMode": "generalPurpose" | "FileSystemPolicy": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Principal": {"AWS": "*"}, "Action": "elasticfilesystem:ClientMount"}]}
            kms:TagResource | kms:UntagResource | AWS::KMS::Key | "Description": "k" | "Tags": [{"Key": "team", "Value": "red"}]
            sqs:TagQueue | sqs:UntagQueue | AWS::SQS::Queue | "VisibilityTimeout": 30 | "Tags": [{"Key": "team", "Value": "red"}]
            backup:PutBackupVaultAccessPolicy | backup:DeleteBackupVaultAccessPolicy | AWS::Backup::BackupVault | "BackupVaultName": "v" | "AccessPolicy": {"Version": "2012-10-17", "Statement": [{"Effect": "Deny", "Principal": "*", "Action": "backup:DeleteRecoveryPoint", "Resource": "*"}]}
            dynamodb:PutResourcePolicy | dynamodb:DeleteResourcePolicy | AWS::DynamoDB::Table | "BillingMode": "PAY_PER_REQUEST", "AttributeDefinitions": [{"AttributeName": "id", "AttributeType": "S"}], "KeySchema": [{"AttributeName": "id", "KeyType": "HASH"}] | "ResourcePolicy": {"PolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Deny", "Principal": "*", "Action": "dynamodb:PutItem", "Resource": "*"}]}}
            codeartifact:PutDomainPermissionsPolicy | codeartifact:DeleteDomainPermissionsPolicy | AWS::CodeArtifact::Domain | "DomainName": "removals" | "PermissionsPolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Principal": "*", "Action": "codeartifact:DescribeDomain", "Resource": "*"}]}
            """)
    void aPropertyIsTakenAwayOnlyByWhoMay(String give, String take, String type, String kept, String removed) {
        String without = resource(type, kept);
        String with = resource(type, kept + ", " + removed);
        deploy("CreateStack", root, with, "CREATE_COMPLETE");
        deploy("UpdateStack", caller(ALL, statement("Deny", take, "*")), without, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString(refusalOf(take)));
        deploy("UpdateStack", caller(ALL, statement("Deny", give, "*")), without, "UPDATE_COMPLETE");

        assertUndoRefused(caller(ALL, NO_TOPIC, statement("Deny", take, "*")), with, take);
        continueRollback(caller(ALL, statement("Deny", give, "*")), "UPDATE_ROLLBACK_COMPLETE");
        deleteStack(root);
    }

    /** Nothing was written, so nothing is undone, and who may not undo it gets the stack back as it was. */
    @Test
    void anUpdateThatNeverReachedTheResourceIsRolledBackByWhoMayNotUndoIt() {
        String enable = "kms:EnableKey";
        String describe = "kms:UpdateKeyDescription";
        String type = "AWS::KMS::Key";
        String disabled = resource(type, "\"Description\": \"b\", \"Enabled\": false");
        deploy("CreateStack", root, resource(type, "\"Description\": \"a\", \"Enabled\": true"), "CREATE_COMPLETE");

        // One of the two actions the update of the key needs is refused.
        deploy("UpdateStack", caller(ALL, statement("Deny", enable, "*"), statement("Deny", describe, "*")), disabled,
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString(refusalOf(describe)));
        // Another resource fails before the key's turn.
        deploy("UpdateStack", caller(ALL, NO_TOPIC, statement("Deny", enable, "*")), disabled.replace(
                "\"Resources\":{\"Resource\":{", "\"Resources\":{\"Before\":{\"Type\":\"AWS::SNS::Topic\"},"
                        + "\"Resource\":{\"DependsOn\":\"Before\","), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(stackEvents(), containsString(refusalOf("sns:CreateTopic")));
        assertThat(stackEvents(), not(containsString(refusalOf(enable))));
        deleteStack(root);
    }

    /** The storage class is refused after the encryption is written, which the update of the bucket then undoes. */
    @Test
    void anUpdateThatFailsHalfWayIsUndoneOnlyByWhoMay() {
        String type = "AWS::S3Tables::TableBucket";
        String take = "s3tables:DeleteTableBucketEncryption";
        String name = "\"TableBucketName\": \"" + stack + "\"";
        String halfWay = resource(type, name + ", \"EncryptionConfiguration\": {\"SSEAlgorithm\": \"aws:kms\", "
                + "\"KMSKeyArn\": \"" + key() + "\"}, "
                + "\"StorageClassConfiguration\": {\"StorageClass\": \"NONE\"}");
        Map<String, String> mayNot = caller(ALL, statement("Deny", take, "*"));
        deploy("CreateStack", root, resource(type, name), "CREATE_COMPLETE");

        deploy("UpdateStack", mayNot, halfWay, "UPDATE_ROLLBACK_FAILED");
        assertThat(stackEvents(), containsString(refusalOf(take)));
        assertEquals("aws:kms", encryption());
        continueRollback(mayNot, "UPDATE_ROLLBACK_FAILED");
        assertEquals("aws:kms", encryption());
        continueRollback(root, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("AES256", encryption());
        deploy("UpdateStack", root, halfWay, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("AES256", encryption());
        deleteStack(root);
    }

    /** The replacement is there when a setting of it is refused, and is deleted by the next update where it stays. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            s3:DeleteBucket | AWS::S3::Bucket | "BucketName": "%s" | "VersioningConfiguration": {"Status": "Enabled"} | "LoggingConfiguration": {"DestinationBucketName": "no-such-bucket-here"}
            logs:DeleteLogGroup | AWS::Logs::LogGroup | "LogGroupName": "%s" | "RetentionInDays": 7 | "LogGroupClass": "INFREQUENT_ACCESS", "FieldIndexPolicies": [{"Fields": ["a"]}]
            backup:DeleteBackupVault | AWS::Backup::BackupVault | "BackupVaultName": "%s" | "BackupVaultTags": {"team": "red"} | "LockConfiguration": {"MinRetentionDays": 10, "MaxRetentionDays": 5}
            ec2:DeleteSecurityGroup | AWS::EC2::SecurityGroup | "GroupDescription": "%s" | "Tags": [{"Key": "team", "Value": "red"}] | "SecurityGroupIngress": [{"IpProtocol": "tcp", "FromPort": 80, "ToPort": 80, "SourceSecurityGroupId": "sg-0123456789abcdef0"}]
            """)
    void aReplacementThatFailedIsDeletedOnlyByWhoMay(String delete, String type, String name, String setting,
                                                     String refused) {
        String before = name.formatted(stack + "-a");
        String half = resource(type, name.formatted(stack + "-b") + ", " + setting + ", " + refused);
        deploy("CreateStack", root, resource(type, before), "CREATE_COMPLETE");

        deploy("UpdateStack", root, half, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(stackEvents(), not(containsString("DELETE_FAILED")));

        deploy("UpdateStack", caller(ALL, statement("Deny", delete, "*")), half, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString("DELETE_FAILED"));
        assertThat(stackEvents(), containsString(refusalOf(delete)));
        // What failed the update comes first, the delete it led to after it.
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), not(containsString(delete)));
        assertThat(stackEvents(), not(containsString("DELETE_COMPLETE")));

        deploy("UpdateStack", root, resource(type, before + ", " + setting), "UPDATE_COMPLETE");
        assertThat(stackEvents(), containsString("DELETE_COMPLETE"));
        deleteStack(root);
    }

    /** A rule that a rollback left is taken back by the next update, which clears it of what the failed one gave. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            events:UntagResource | "Tags": [{"Key": "failed", "Value": "x"}]
            events:RemoveTargets | "Targets": [{"Id": "failed", "Arn": "arn:aws:sqs:us-east-1:000000000000:orders"}]
            """)
    void aRuleTakenBackIsClearedOnlyByWhoMay(String take, String setting) {
        String type = "AWS::Events::Rule";
        String rule = "\"ScheduleExpression\": \"rate(1 day)\", \"State\": \"DISABLED\", \"Name\": \"" + stack;
        String cleared = resource(type, rule + "-b\"");
        deploy("CreateStack", root, resource(type, rule + "-a\""), "CREATE_COMPLETE");
        deploy("UpdateStack", caller(ALL, NO_TOPIC, statement("Deny", "events:DeleteRule", "*")),
                failingAfter("Resource", resource(type, rule + "-b\", " + setting)), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(tagsAndTargets(stack + "-b"), containsString("failed"));

        deploy("UpdateStack", caller(ALL, statement("Deny", take, "*")), cleared, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString(refusalOf(take)));
        assertThat(tagsAndTargets(stack + "-b"), containsString("failed"));

        deploy("UpdateStack", root, cleared, "UPDATE_COMPLETE");
        assertThat(tagsAndTargets(stack + "-b"), not(containsString("failed")));
        deleteStack(root);
    }

    private String tagsAndTargets(String rule) {
        return events("ListTagsForResource", "{\"ResourceARN\": \"arn:aws:events:us-east-1:" + account + ":rule/" + rule
                + "\"}") + events("ListTargetsByRule", "{\"Rule\": \"" + rule + "\"}");
    }

    private String events(String operation, String body) {
        return given().header("Authorization", auth(account, "events")).header("X-Amz-Target", "AWSEvents." + operation)
                .contentType("application/x-amz-json-1.1").body(body)
                .when().post("/").then().statusCode(200).extract().asString();
    }

    /** With rollback disabled the half that is there stays too where it may not be undone, until an operation may. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anUpdateThatFailedHalfWayAndWasNotUndoneIsWrittenWholeByTheNext(boolean rollback) {
        String type = "AWS::S3Tables::TableBucket";
        String take = "s3tables:DeleteTableBucketEncryption";
        String name = "\"TableBucketName\": \"" + stack + "\"";
        Map<String, String> mayNot = caller(ALL, statement("Deny", take, "*"));
        deploy("CreateStack", root, resource(type, name), "CREATE_COMPLETE");

        updateWithoutRollback(mayNot, resource(type, name
                + ", \"EncryptionConfiguration\": {\"SSEAlgorithm\": \"aws:kms\", "
                + "\"KMSKeyArn\": \"" + key() + "\"}, "
                + "\"StorageClassConfiguration\": {\"StorageClass\": \"NONE\"}"), "UPDATE_FAILED");
        assertThat(stackEvents(), containsString(refusalOf(take)));
        assertEquals("aws:kms", encryption());
        updateWithoutRollback(mayNot, resource(type, name), "UPDATE_FAILED");
        assertEquals("aws:kms", encryption());

        if (rollback) {
            cfn("RollbackStack", root).when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));
        } else {
            updateWithoutRollback(root, resource(type, name), "UPDATE_COMPLETE");
        }
        assertEquals("AES256", encryption());
        deleteStack(root);
    }

    /** The next template has the encryption as the one before the failed update, which took it away. */
    @Test
    void whatAnUpdateThatWasNotUndoneTookAwayIsGivenAgainByTheNext() {
        String type = "AWS::S3Tables::TableBucket";
        String give = "s3tables:PutTableBucketEncryption";
        String name = "\"TableBucketName\": \"" + stack + "\"";
        String encrypted = resource(type, name + ", \"EncryptionConfiguration\": {\"SSEAlgorithm\": \"aws:kms\", "
                + "\"KMSKeyArn\": \"" + key() + "\"}");
        Map<String, String> mayNot = caller(ALL, statement("Deny", give, "*"));
        deploy("CreateStack", root, encrypted, "CREATE_COMPLETE");

        updateWithoutRollback(mayNot, resource(type, name
                + ", \"StorageClassConfiguration\": {\"StorageClass\": \"NONE\"}"), "UPDATE_FAILED");
        assertThat(stackEvents(), containsString(refusalOf(give)));
        assertEquals("AES256", encryption());
        updateWithoutRollback(mayNot, encrypted, "UPDATE_FAILED");
        assertEquals("AES256", encryption());

        updateWithoutRollback(root, encrypted, "UPDATE_COMPLETE");
        assertEquals("aws:kms", encryption());
        deleteStack(root);
    }

    /** Nothing tells how far the failed update of a rule came, so the next one asks for all that undoing it takes. */
    @ParameterizedTest
    @ValueSource(strings = {"xray:UpdateSamplingRule", "xray:TagResource", "xray:UntagResource"})
    void whatAFailedUpdateMayHaveChangedIsWrittenOnlyByWhoMay(String action) {
        String type = "AWS::XRay::SamplingRule";
        String before = resource(type, samplingRule("0.5") + tags("red"));
        deploy("CreateStack", root, before, "CREATE_COMPLETE");
        updateWithoutRollback(root, resource(type, samplingRule("2") + tags("blue", "more")), "UPDATE_FAILED");
        assertThat(stackEvents(), not(containsString("is not authorized to perform")));

        updateWithoutRollback(caller(ALL, statement("Deny", action, "*")), before, "UPDATE_FAILED");
        assertThat(stackEvents(), containsString(refusalOf(action)));

        updateWithoutRollback(root, before, "UPDATE_COMPLETE");
        deleteStack(root);
    }

    /** Who may not take a tag away can give the queue one but not undo that, so it is left to the next update. */
    @ParameterizedTest
    @ValueSource(strings = {"sqs:SetQueueAttributes", "sqs:TagQueue", "sqs:UntagQueue"})
    void whatAFailedUpdateLeftIsUndoneOnlyByWhoMay(String action) {
        String type = "AWS::SQS::Queue";
        String before = resource(type, "\"VisibilityTimeout\": 40" + tags("red"));
        deploy("CreateStack", root, before, "CREATE_COMPLETE");
        updateWithoutRollback(caller(ALL, statement("Deny", "sqs:UntagQueue", "*")),
                resource(type, "\"VisibilityTimeout\": 99999" + tags("blue", "more")), "UPDATE_FAILED");
        assertThat(stackEvents(), containsString(refusalOf("sqs:UntagQueue")));
        String refused = refusalOf(action);
        int refusals = stackEvents().split(refused, -1).length;

        updateWithoutRollback(caller(ALL, statement("Deny", action, "*")), before, "UPDATE_FAILED");
        assertThat(stackEvents().split(refused, -1).length, greaterThan(refusals));

        updateWithoutRollback(root, before, "UPDATE_COMPLETE");
        deleteStack(root);
    }

    /** These types have no action that changes a resource. An update makes it again, and so does its rollback. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            glue:CreateSecurityConfiguration | AWS::Glue::SecurityConfiguration | "EncryptionConfiguration": {"S3Encryptions": [{"S3EncryptionMode": "%s"}]} | SSE-S3 | DISABLED
            glue:DeleteSecurityConfiguration | AWS::Glue::SecurityConfiguration | "EncryptionConfiguration": {"S3Encryptions": [{"S3EncryptionMode": "%s"}]} | SSE-S3 | DISABLED
            glue:CreateCustomEntityType | AWS::Glue::CustomEntityType | "RegexString": "%s" | a+ | b+
            glue:DeleteCustomEntityType | AWS::Glue::CustomEntityType | "RegexString": "%s" | a+ | b+
            cloudfront:CreateMonitoringSubscription | AWS::CloudFront::MonitoringSubscription | "DistributionId": {"Ref": "Site"}, "MonitoringSubscription": {"RealtimeMetricsSubscriptionConfig": {"RealtimeMetricsSubscriptionStatus": "%s"}} | Enabled | Disabled
            """)
    void whatAnUpdateMadeAgainIsPutBackOnlyByWhoMayMakeIt(String action, String type, String properties, String one,
                                                          String two) {
        String template = site(resource(type, (type.contains("Glue") ? "\"Name\": \"" + stack + "\", " : "")
                + properties));
        deploy("CreateStack", root, template.formatted(one), "CREATE_COMPLETE");
        updateWithoutRollback(caller(ALL, NO_TOPIC), failingAfter("Resource", template.formatted(two)),
                "UPDATE_FAILED");
        assertThat(stackEvents(), containsString(refusalOf("sns:CreateTopic")));

        cfn("RollbackStack", caller(ALL, statement("Deny", action, "*"))).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_FAILED", root.get("Authorization"));
        assertThat(stackEvents(), containsString(refusalOf(action)));

        continueRollback(root, "UPDATE_ROLLBACK_COMPLETE");
        deleteStack(root);
    }

    /**
     * The rollback of an update makes nothing again that was deleted since, as nobody was asked for the right to make
     * it. It fails until the resource is there again or is skipped, see "Continue rolling back an update" in the
     * CloudFormation user guide. Whoever may not update the resource hears that, and not that it is gone.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::Glue::Classifier | "JsonClassifier": {"Name": "gone", "JsonPath": "$.%s"} | glue AWSGlue.%sClassifier | {"Name": "gone"} | {"JsonClassifier": {"Name": "gone", "JsonPath": "$.%s"}} | glue:UpdateClassifier
            AWS::Athena::PreparedStatement | "StatementName": "gone", "WorkGroup": "primary", "QueryStatement": "SELECT '%s'" | athena AmazonAthena.%sPreparedStatement | {"StatementName": "gone", "WorkGroup": "primary"} | {"StatementName": "gone", "WorkGroup": "primary", "QueryStatement": "SELECT '%s'"} | athena:UpdatePreparedStatement
            """)
    void theRollbackOfWhatIsGoneFailsUntilItIsThereAgain(String type, String properties, String call, String named,
                                                         String made, String update) {
        String get = call.formatted("Get") + " " + named;
        String delete = call.formatted("Delete") + " " + named;
        String changed = failingAfter("Resource", resource(type, properties.formatted("second")));
        deploy("CreateStack", root, resource(type, properties.formatted("first")), "CREATE_COMPLETE");

        updateWithoutRollback(caller(ALL, NO_TOPIC), changed, "UPDATE_FAILED");
        assertThat(read(get), containsString("second"));
        read(delete);
        cfn("RollbackStack", caller(ALL, statement("Deny", update, "*"))).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_FAILED", root.get("Authorization"));
        String refused = refusalOf(update);
        assertThat(stackEvents(), containsString(refused));
        int refusals = stackEvents().split(refused, -1).length;
        continueRollback(root, "UPDATE_ROLLBACK_FAILED");
        assertEquals(refusals, stackEvents().split(refused, -1).length);
        assertThat(read(get), not(containsString("first")));

        read(call.formatted("Create") + " " + made.formatted("third"));
        assertThat(read(get), containsString("third"));
        continueRollback(root, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(read(get), containsString("first"));

        updateWithoutRollback(caller(ALL, NO_TOPIC), changed, "UPDATE_FAILED");
        read(delete);
        cfn("RollbackStack", root).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_FAILED", root.get("Authorization"));
        CfnStackWaits.continueUpdateRollback(stack, root.get("Authorization"), "Resource");
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));
        assertThat(read(get), not(containsString("first")));
        deleteStack(root);
    }

    private static String site(String template) {
        return template.replace("{\"Resources\":{", """
                {"Resources": {"Site": {"Type": "AWS::CloudFront::Distribution", "Properties": {"DistributionConfig": {
                  "Enabled": true, "DefaultCacheBehavior": {"TargetOriginId": "site",
                    "ViewerProtocolPolicy": "allow-all", "ForwardedValues": {"QueryString": false}},
                  "Origins": [{"Id": "site", "DomainName": "site.s3.us-east-1.amazonaws.com", "S3OriginConfig": {}}]}}},
                """);
    }

    /** A queue tells what it had, so it has that again at once, and the next update has nothing to give it. */
    @Test
    void aQueueWhoseUpdateFailedIsPutBackByWhoUpdatedIt() {
        String type = "AWS::SQS::Queue";
        String before = resource(type, "\"VisibilityTimeout\": 40" + tags("red"));
        deploy("CreateStack", root, before, "CREATE_COMPLETE");
        updateWithoutRollback(root, resource(type, "\"VisibilityTimeout\": 99999" + tags("blue", "more")),
                "UPDATE_FAILED");

        updateWithoutRollback(caller(ALL, statement("Deny", "sqs:SetQueueAttributes", "*"),
                statement("Deny", "sqs:TagQueue", "*"), statement("Deny", "sqs:UntagQueue", "*")), before,
                "UPDATE_COMPLETE");
        deleteStack(root);
    }

    private String samplingRule(String fixedRate) {
        return "\"SamplingRule\": {\"RuleName\": \"" + suffix + "\", \"Priority\": 1, \"ReservoirSize\": 1, "
                + "\"ServiceName\": \"*\", \"ServiceType\": \"*\", \"Host\": \"*\", \"HTTPMethod\": \"*\", "
                + "\"URLPath\": \"*\", \"ResourceARN\": \"*\", \"Version\": 1, \"FixedRate\": " + fixedRate + "}";
    }

    private static String tags(String team, String... more) {
        return ", \"Tags\": [{\"Key\": \"team\", \"Value\": \"" + team + "\"}" + Arrays.stream(more)
                .map(key -> ", {\"Key\": \"" + key + "\", \"Value\": \"x\"}").collect(Collectors.joining()) + "]";
    }

    private void updateWithoutRollback(Map<String, String> caller, String template, String expectedStatus) {
        cfn("UpdateStack", caller).formParam("TemplateBody", template).formParam("DisableRollback", "true")
                .when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, expectedStatus, root.get("Authorization"));
    }

    /** The rate is refused before anything is written, so there is nothing to undo and no action is asked for. */
    @Test
    void anUpdateThatFailsBeforeItWritesIsRolledBackByWhoMayNotUndoIt() {
        String type = "AWS::XRay::SamplingRule";
        deploy("CreateStack", root, resource(type, samplingRule("0.5")), "CREATE_COMPLETE");

        deploy("UpdateStack", caller(ALL, statement("Deny", "xray:UntagResource", "*")),
                resource(type, samplingRule("2") + tags("red")), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(stackEvents(), containsString("FixedRate"));
        assertThat(stackEvents(), not(containsString("is not authorized to perform")));
        deleteStack(root);
    }

    /**
     * The rollback of the update before it was refused the undo, and skipped the resource. This one is refused before
     * it writes the resource, for its tag or for what it asks for. Its rollback makes up for that undo where the
     * caller may, and else the stack says what is left.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::ECR::Repository | "RepositoryName": "NAME" | "RepositoryPolicyText": {"Version": "2012-10-17", "Statement": [{"Sid": "red", "Effect": "Allow", "Principal": "*", "Action": "ecr:BatchGetImage"}]} | ecr:DeleteRepositoryPolicy | "Tags": [{"Key": "team", "Value": "a"}] | ecr:TagResource | ecr AmazonEC2ContainerRegistry_V20150921.GetRepositoryPolicy {"repositoryName": "NAME"}
            AWS::ECR::Repository | "RepositoryName": "NAME" | "RepositoryPolicyText": {"Version": "2012-10-17", "Statement": [{"Sid": "red", "Effect": "Allow", "Principal": "*", "Action": "ecr:BatchGetImage"}]} | ecr:DeleteRepositoryPolicy | "Tags": [{"Key": "aws:team", "Value": "a"}] | sns:Publish | ecr AmazonEC2ContainerRegistry_V20150921.GetRepositoryPolicy {"repositoryName": "NAME"}
            AWS::IAM::Role | "RoleName": "NAME", "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Principal": {"Service": "ec2.amazonaws.com"}, "Action": "sts:AssumeRole"}]} | "Policies": [{"PolicyName": "red", "PolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "s3:GetObject", "Resource": "*"}]}}] | iam:DeleteRolePolicy | "ManagedPolicyArns": ["arn:aws:iam::ACCOUNT:policy/none"] | sns:Publish | iam Action=ListRolePolicies&RoleName=PHYSICAL&Version=2010-05-08
            AWS::IAM::User | "UserName": "NAME" | "Policies": [{"PolicyName": "red", "PolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "s3:GetObject", "Resource": "*"}]}}] | iam:DeleteUserPolicy | "ManagedPolicyArns": ["arn:aws:iam::ACCOUNT:policy/none"] | sns:Publish | iam Action=ListUserPolicies&UserName=PHYSICAL&Version=2010-05-08
            AWS::IAM::Group | "GroupName": "NAME" | "Policies": [{"PolicyName": "red", "PolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "s3:GetObject", "Resource": "*"}]}}] | iam:DeleteGroupPolicy | "ManagedPolicyArns": ["arn:aws:iam::ACCOUNT:policy/none"] | sns:Publish | iam Action=ListGroupPolicies&GroupName=PHYSICAL&Version=2010-05-08
            AWS::ECR::Repository | "RepositoryName": "NAME" | "Tags": [{"Key": "team", "Value": "red"}] | ecr:UntagResource | "ImageScanningConfiguration": {"ScanOnPush": true} | ecr:PutImageScanningConfiguration | ecr AmazonEC2ContainerRegistry_V20150921.ListTagsForResource {"resourceArn": "arn:aws:ecr:us-east-1:ACCOUNT:repository/NAME"}
            AWS::Logs::LogGroup | "LogGroupName": "NAME" | "Tags": [{"Key": "team", "Value": "red"}] | logs:UntagResource | "RetentionInDays": 7 | logs:PutRetentionPolicy | logs Logs_20140328.ListTagsForResource {"resourceArn": "arn:aws:logs:us-east-1:ACCOUNT:log-group:NAME"}
            AWS::SSM::Parameter | "Name": "NAME", "Type": "String", "Value": "a" | "Tags": {"team": "red"} | ssm:RemoveTagsFromResource | "Description": "b" | ssm:PutParameter | ssm AmazonSSM.ListTagsForResource {"ResourceType": "Parameter", "ResourceId": "NAME"}
            AWS::SSM::PatchBaseline | "Name": "NAME" | "Tags": [{"Key": "team", "Value": "red"}] | ssm:RemoveTagsFromResource | "Description": "b" | ssm:UpdatePatchBaseline | ssm AmazonSSM.ListTagsForResource {"ResourceType": "PatchBaseline", "ResourceId": "PHYSICAL"}
            AWS::Events::EventBus | "Name": "NAME" | "Tags": [{"Key": "team", "Value": "red"}] | events:UntagResource | "Description": "b" | events:UpdateEventBus | events AWSEvents.ListTagsForResource {"ResourceARN": "arn:aws:events:us-east-1:ACCOUNT:event-bus/NAME"}
            AWS::ACMPCA::CertificateAuthority | "Type": "ROOT", "KeyAlgorithm": "RSA_2048", "SigningAlgorithm": "SHA256WITHRSA", "Subject": {"CommonName": "NAME"} | "Tags": [{"Key": "team", "Value": "red"}] | acm-pca:UntagCertificateAuthority | "RevocationConfiguration": {"CrlConfiguration": {"Enabled": false}} | acm-pca:UpdateCertificateAuthority | acm-pca ACMPrivateCA.ListTags {"CertificateAuthorityArn": "PHYSICAL"}
            AWS::CloudWatch::CompositeAlarm | "AlarmName": "NAME", "AlarmRule": "FALSE" | "Tags": [{"Key": "team", "Value": "red"}] | cloudwatch:UntagResource | "AlarmDescription": "b" | cloudwatch:PutCompositeAlarm | monitoring Action=ListTagsForResource&ResourceARN=arn:aws:cloudwatch:us-east-1:ACCOUNT:alarm:NAME&Version=2010-08-01
            AWS::SQS::Queue | "QueueName": "NAME" | "Tags": [{"Key": "team", "Value": "red"}] | sqs:UntagQueue | "FifoQueue": true | sns:Publish | sqs AmazonSQS.ListQueueTags {"QueueUrl": "PHYSICAL"}
            AWS::ServiceDiscovery::PublicDnsNamespace | "Name": "NAME.example.com" | "Tags": [{"Key": "team", "Value": "red"}] | servicediscovery:UntagResource | "Properties": {"DnsProperties": {"SOA": {"TTL": "x"}}} | sns:Publish | servicediscovery Route53AutoNaming_v20170314.ListTagsForResource {"ResourceARN": "arn:aws:servicediscovery:us-east-1:ACCOUNT:namespace/PHYSICAL"}
            AWS::RDS::DBInstance | "DBInstanceIdentifier": "NAME", "DBInstanceClass": "db.t3.micro", "Engine": "postgres", "AllocatedStorage": "20", "MasterUsername": "administrator", "MasterUserPassword": "password123" | "Tags": [{"Key": "team", "Value": "red"}] | rds:RemoveTagsFromResource | "StorageEncrypted": true | sns:Publish | rds Action=ListTagsForResource&ResourceName=arn:aws:rds:us-east-1:ACCOUNT:db:NAME&Version=2014-10-31
            AWS::SQS::Queue | "QueueName": "NAME" | "Tags": [{"Key": "team", "Value": "red"}] | sqs:UntagQueue | "VisibilityTimeout": 40 | sqs:SetQueueAttributes | sqs AmazonSQS.ListQueueTags {"QueueUrl": "PHYSICAL"}
            AWS::ServiceDiscovery::PublicDnsNamespace | "Name": "NAME.example.com" | "Tags": [{"Key": "team", "Value": "red"}] | servicediscovery:UntagResource | "Description": "b" | servicediscovery:UpdatePublicDnsNamespace | servicediscovery Route53AutoNaming_v20170314.ListTagsForResource {"ResourceARN": "arn:aws:servicediscovery:us-east-1:ACCOUNT:namespace/PHYSICAL"}
            AWS::RDS::DBInstance | "DBInstanceIdentifier": "NAME", "DBInstanceClass": "db.t3.micro", "Engine": "postgres", "AllocatedStorage": "20", "MasterUsername": "administrator", "MasterUserPassword": "password123" | "Tags": [{"Key": "team", "Value": "red"}] | rds:RemoveTagsFromResource | "CopyTagsToSnapshot": true | rds:ModifyDBInstance | rds Action=ListTagsForResource&ResourceName=arn:aws:rds:us-east-1:ACCOUNT:db:NAME&Version=2014-10-31
            AWS::ElastiCache::User | "UserId": "NAME", "UserName": "NAME", "Engine": "redis", "NoPasswordRequired": true | "Tags": [{"Key": "team", "Value": "red"}] | elasticache:RemoveTagsFromResource | "AuthenticationMode": {"Type": "x"} | sns:Publish | elasticache Action=ListTagsForResource&ResourceName=arn:aws:elasticache:us-east-1:ACCOUNT:user:NAME&Version=2015-02-02
            AWS::StepFunctions::StateMachine | "StateMachineName": "NAME", "RoleArn": "arn:aws:iam::ACCOUNT:role/none", "DefinitionString": "{\\"StartAt\\":\\"A\\",\\"States\\":{\\"A\\":{\\"Type\\":\\"Succeed\\"}}}" | "Tags": [{"Key": "team", "Value": "red"}] | states:UntagResource | "StateMachineType": "EXPRESS" | sns:Publish | states AWSStepFunctions.ListTagsForResource {"resourceArn": "PHYSICAL"}
            AWS::ApiGatewayV2::DomainName | "DomainName": "NAME.example.com", "DomainNameConfigurations": [{"EndpointType": "REGIONAL"}] | "Tags": {"team": "red"} | apigateway:DELETE | "RoutingMode": "x" | sns:Publish | apigateway /v2/domainnames/NAME.example.com
            AWS::SNS::Topic | "TopicName": "NAME" | "Tags": [{"Key": "team", "Value": "red"}] | sns:UntagResource | "DisplayName": "xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx" | sns:Publish | sns Action=ListTagsForResource&ResourceArn=PHYSICAL&Version=2010-03-31
            AWS::Batch::JobQueue | "JobQueueName": "NAME", "Priority": 1 | "Tags": {"team": "red"} | batch:UntagResource | "State": "DISABLED" | batch:UpdateJobQueue | batch /v1/tags/arn:aws:batch:us-east-1:ACCOUNT:job-queue%2FNAME
            AWS::ApiGateway::UsagePlan | "UsagePlanName": "NAME" | "Tags": [{"Key": "team", "Value": "red"}] | apigateway:DELETE | "Quota": {"Limit": 10, "Period": "x"} | sns:Publish | apigateway /usageplans/PHYSICAL
            AWS::ApiGateway::UsagePlan | "UsagePlanName": "NAME" | "Tags": [{"Key": "team", "Value": "red"}] | apigateway:DELETE | "Description": "b" | apigateway:PATCH | apigateway /usageplans/PHYSICAL
            AWS::Lambda::NetworkConnector | "Name": "NAME", "OperatorRole": "arn:aws:iam::ACCOUNT:role/none", "Configuration": {"VpcEgressConfiguration": {"AssociatedComputeResourceTypes": ["MicroVm"], "SubnetIds": ["subnet-1"], "SecurityGroupIds": ["sg-1"], "NetworkProtocol": "IPv4"}} | "Tags": [{"Key": "team", "Value": "red"}] | lambda:UntagResource | "Tags": [{"Key": "aws:team", "Value": "a"}] | sns:Publish | lambda /2017-03-31/tags/PHYSICAL
            AWS::Kinesis::Stream | "Name": "NAME", "ShardCount": 1 | "Tags": [{"Key": "team", "Value": "red"}] | kinesis:RemoveTagsFromStream,kinesis:UntagResource | "RetentionPeriodHours": 48 | kinesis:IncreaseStreamRetentionPeriod | kinesis Kinesis_20131202.ListTagsForStream {"StreamName": "NAME"}
            AWS::ApiGateway::RestApi | "Name": "NAME" | "Tags": [{"Key": "team", "Value": "red"}] | apigateway:DELETE | "Description": "b" | apigateway:PATCH | apigateway /restapis/PHYSICAL
            AWS::Cognito::UserPool | "UserPoolName": "NAME" | "UserPoolTags": {"team": "red"} | cognito-idp:UntagResource | "AutoVerifiedAttributes": ["email"] | cognito-idp:UpdateUserPool | cognito-idp AWSCognitoIdentityProviderService.ListTagsForResource {"ResourceArn": "arn:aws:cognito-idp:us-east-1:ACCOUNT:userpool/PHYSICAL"}
            """)
    void theRollbackOfAnUpdateThatWroteNothingUndoesTheOneBeforeOnlyForWhoMay(
            String type, String properties, String left, String undo, String more, String refused, String read) {
        String before = named(properties);
        String mayNotUndo = statement("Deny", List.of(undo.split(",")), "*");
        skipTheUndo(type, before, left, undo);
        String request = named(read).replace("PHYSICAL",
                CfnRequests.physicalId(stack, "Resource", root.get("Authorization")));
        assertThat(read(request), word("red"));
        String next = resource(type, before + ", " + named(more));
        String mayNotWrite = statement("Deny", refused, "*");

        deploy("UpdateStack", caller(ALL, mayNotWrite, mayNotUndo), next, "UPDATE_ROLLBACK_COMPLETE");

        assertThat(read(request), word("red"));
        String reason = CfnStackWaits.awaitTerminal(stack, root.get("Authorization")).reason();
        assertThat(reason,
                startsWith("The following resource(s) are still as an earlier update left them: [Resource]."));
        assertThat(reason, containsString(refusalOf(undo.split(",")[0])));

        deploy("UpdateStack", caller(ALL, mayNotWrite), next, "UPDATE_ROLLBACK_COMPLETE");

        assertThat(read(request), not(word("red")));
        assertEquals("", CfnStackWaits.awaitTerminal(stack, root.get("Authorization")).reason());
    }

    /** These types keep no record of an update, so the stack says what is left until the next one goes through. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::EC2::VPC | "CidrBlock": "10.0.0.0/16" | "Tags": [{"Key": "team", "Value": "red"}] | ec2:DeleteTags | "EnableDnsHostnames": true | ec2:ModifyVpcAttribute | ec2 Action=DescribeTags&Filter.1.Name=resource-id&Filter.1.Value.1=PHYSICAL&Version=2016-11-15
            AWS::CodeArtifact::Domain | "DomainName": "NAME" | "Tags": [{"Key": "team", "Value": "red"}] | codeartifact:UntagResource | "PermissionsPolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Principal": {"AWS": "ACCOUNT"}, "Action": "codeartifact:ReadFromRepository", "Resource": "*"}]} | codeartifact:PutDomainPermissionsPolicy | codeartifact /v1/tags?resourceArn=PHYSICAL {}
            """)
    void theStackSaysWhatASkippedUndoLeftWhereTheTypeKeepsNoRecord(
            String type, String properties, String left, String undo, String more, String refused, String read) {
        String before = named(properties);
        skipTheUndo(type, before, left, undo);
        String request = named(read).replace("PHYSICAL",
                CfnRequests.physicalId(stack, "Resource", root.get("Authorization")));
        assertThat(read(request), word("red"));
        String next = resource(type, before + ", " + named(more));
        Map<String, String> mayNotWrite = caller(ALL, statement("Deny", refused, "*"));

        for (int attempt = 0; attempt < 2; attempt++) {
            deploy("UpdateStack", mayNotWrite, next, "UPDATE_ROLLBACK_COMPLETE");
            assertThat(read(request), word("red"));
            assertEquals("The following resource(s) are still as an earlier update left them: [Resource]. "
                    + "Only an update of Resource can undo it.",
                    CfnStackWaits.awaitTerminal(stack, root.get("Authorization")).reason());
        }

        deploy("UpdateStack", root, next, "UPDATE_COMPLETE");
        deploy("UpdateStack", root, resource(type, before + ", \"Tags\": [{\"Key\": \"aws:team\", \"Value\": \"a\"}]"),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("", CfnStackWaits.awaitTerminal(stack, root.get("Authorization")).reason());
    }

    /** What the skipped undo would have taken away is for the user to look after, and no reason to fail the update. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::CloudWatch::CompositeAlarm | "AlarmName": "NAME", "AlarmRule": "FALSE" | cloudwatch:UntagResource | "AlarmDescription": "b"
            AWS::CloudWatch::InsightRule | "RuleName": "NAME", "RuleState": "ENABLED", "RuleBody": "{\\"Schema\\":{\\"Name\\":\\"CloudWatchLogRule\\",\\"Version\\":1},\\"LogGroupNames\\":[\\"/g\\"],\\"LogFormat\\":\\"JSON\\",\\"Contribution\\":{\\"Keys\\":[\\"$.k\\"],\\"Filters\\":[]},\\"AggregateOn\\":\\"Count\\"}" | cloudwatch:UntagResource | "ApplyOnTransformedLogs": false
            AWS::ACMPCA::CertificateAuthority | "Type": "ROOT", "KeyAlgorithm": "RSA_2048", "SigningAlgorithm": "SHA256WITHRSA", "Subject": {"CommonName": "NAME"} | acm-pca:UntagCertificateAuthority | "RevocationConfiguration": {"CrlConfiguration": {"Enabled": false}}
            AWS::Events::EventBus | "Name": "NAME" | events:UntagResource | "Description": "b"
            AWS::SSM::PatchBaseline | "Name": "NAME" | ssm:RemoveTagsFromResource | "Description": "b"
            """)
    void theUpdateAfterASkippedUndoGoesThrough(String type, String properties, String undo, String more) {
        String before = properties.replace("NAME", stack);
        skipTheUndo(type, before, "\"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}]", undo);

        deploy("UpdateStack", root, resource(type, before + ", " + more), "UPDATE_COMPLETE");

        deleteStack(root);
    }

    /**
     * The next update leaves what the skipped undo left and it does not change, as nobody asks for the right to. An
     * update that changes it takes it away, and needs the right to.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::Logs::LogGroup | "LogGroupName": "NAME" | "RetentionInDays": 7 | logs:DeleteRetentionPolicy | "DeletionProtectionEnabled": true | "RetentionInDays": 14 | logs:PutRetentionPolicy | "retentionInDays":7 | logs Logs_20140328.DescribeLogGroups {"logGroupNamePrefix": "NAME"}
            AWS::ElasticLoadBalancingV2::TargetGroup | "Protocol": "HTTP", "Port": 80, "TargetType": "ip", "VpcId": "DEFAULT_VPC", "TargetGroupAttributes": [{"Key": "deregistration_delay.timeout_seconds", "Value": "0"}] | "Targets": [{"Id": "172.31.0.10"}] | elasticloadbalancing:DeregisterTargets | "HealthCheckPath": "/b" | "Targets": [{"Id": "172.31.0.11"}] | elasticloadbalancing:DeregisterTargets | 172.31.0.10 | elasticloadbalancing Action=DescribeTargetHealth&TargetGroupArn=PHYSICAL&Version=2015-12-01
            AWS::SNS::Topic | "TopicName": "NAME" | "Subscription": [{"Protocol": "email", "Endpoint": "red@example.com"}] | sns:Unsubscribe | "DisplayName": "b" | "Subscription": [{"Protocol": "email", "Endpoint": "blue@example.com"}] | sns:Unsubscribe | red@example.com | sns Action=ListSubscriptionsByTopic&TopicArn=PHYSICAL&Version=2010-03-31
            AWS::SNS::Topic | "TopicName": "NAME" | "Tags": [{"Key": "team", "Value": "red"}] | sns:UntagResource | "DisplayName": "b" | "Tags": [{"Key": "cost", "Value": "blue"}] | sns:UntagResource | red | sns Action=ListTagsForResource&ResourceArn=PHYSICAL&Version=2010-03-31
            AWS::EC2::VPC | "CidrBlock": "10.0.0.0/16" | "Tags": [{"Key": "team", "Value": "red"}] | ec2:DeleteTags | "EnableDnsHostnames": true | "Tags": [{"Key": "cost", "Value": "blue"}] | ec2:DeleteTags | red | ec2 Action=DescribeTags&Filter.1.Name=resource-id&Filter.1.Value.1=PHYSICAL&Version=2016-11-15
            AWS::IAM::Role | "RoleName": "NAME", "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Principal": {"Service": "ec2.amazonaws.com"}, "Action": "sts:AssumeRole"}]} | "Tags": [{"Key": "team", "Value": "red"}] | iam:UntagRole | "Description": "b" | "Tags": [{"Key": "cost", "Value": "blue"}] | iam:UntagRole | red | iam Action=ListRoleTags&RoleName=PHYSICAL&Version=2010-05-08
            AWS::CodeArtifact::Domain | "DomainName": "NAME" | "Tags": [{"Key": "team", "Value": "red"}] | codeartifact:UntagResource | "PermissionsPolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Principal": {"AWS": "ACCOUNT"}, "Action": "codeartifact:ReadFromRepository", "Resource": "*"}]} | "Tags": [{"Key": "cost", "Value": "blue"}] | codeartifact:UntagResource | red | codeartifact /v1/tags?resourceArn=PHYSICAL {}
            AWS::SSM::PatchBaseline | "Name": "NAME" | "Tags": [{"Key": "team", "Value": "red"}] | ssm:RemoveTagsFromResource | "Description": "b" | "Tags": [{"Key": "cost", "Value": "blue"}] | ssm:RemoveTagsFromResource | red | ssm AmazonSSM.ListTagsForResource {"ResourceType": "PatchBaseline", "ResourceId": "PHYSICAL"}
            AWS::SSM::PatchBaseline | "Name": "NAME" | "PatchGroups": ["red"] | ssm:DeregisterPatchBaselineForPatchGroup | "Description": "b" | "PatchGroups": ["blue"] | ssm:DeregisterPatchBaselineForPatchGroup | red | ssm AmazonSSM.GetPatchBaseline {"BaselineId": "PHYSICAL"}
            AWS::SES::EmailIdentity | "EmailIdentity": "NAME.example.com" | "Tags": [{"Key": "team", "Value": "red"}] | ses:UntagResource | "FeedbackAttributes": {"EmailForwardingEnabled": false} | "Tags": [{"Key": "cost", "Value": "blue"}] | ses:UntagResource | red | ses /v2/email/identities/PHYSICAL
            AWS::SES::ConfigurationSet | "Name": "NAME" | "Tags": [{"Key": "team", "Value": "red"}] | ses:UntagResource | "SendingOptions": {"SendingEnabled": false} | "Tags": [{"Key": "cost", "Value": "blue"}] | ses:UntagResource | red | ses /v2/email/configuration-sets/PHYSICAL
            AWS::RDS::DBParameterGroup | "DBParameterGroupName": "NAME", "Family": "postgres16", "Description": "a" | "Tags": [{"Key": "team", "Value": "red"}] | rds:RemoveTagsFromResource | "Parameters": {"log_statement": "all"} | "Tags": [{"Key": "cost", "Value": "blue"}] | rds:RemoveTagsFromResource | red | rds Action=ListTagsForResource&ResourceName=arn:aws:rds:us-east-1:ACCOUNT:pg:NAME&Version=2014-10-31
            AWS::DynamoDB::GlobalTable | "TableName": "NAME", "BillingMode": "PAY_PER_REQUEST", "AttributeDefinitions": [{"AttributeName": "id", "AttributeType": "S"}], "KeySchema": [{"AttributeName": "id", "KeyType": "HASH"}], "Replicas": [{"Region": "us-east-1"}] | "Replicas": [{"Region": "us-east-1", "ResourcePolicy": {"PolicyDocument": {"Version": "2012-10-17", "Statement": [{"Sid": "red", "Effect": "Allow", "Principal": {"AWS": "ACCOUNT"}, "Action": "dynamodb:GetItem", "Resource": "*"}]}}}] | dynamodb:DeleteResourcePolicy | "TimeToLiveSpecification": {"Enabled": true, "AttributeName": "end"} | "Replicas": [{"Region": "us-east-1", "PointInTimeRecoverySpecification": {"PointInTimeRecoveryEnabled": true}}] | dynamodb:DeleteResourcePolicy | red | dynamodb DynamoDB_20120810.GetResourcePolicy {"ResourceArn": "arn:aws:dynamodb:us-east-1:ACCOUNT:table/NAME"}
            """)
    void theUpdateAfterASkippedUndoLeavesWhatItDoesNotChange(String type, String properties, String left, String undo,
                                                             String more, String then, String taking, String mark,
                                                             String read) {
        String before = named(properties);
        skipTheUndo(type, before, named(left), undo);
        String next = before + ", " + named(more);

        deploy("UpdateStack", caller(ALL, statement("Deny", undo, "*")), resource(type, next), "UPDATE_COMPLETE");

        String request = named(read).replace("PHYSICAL",
                CfnRequests.physicalId(stack, "Resource", root.get("Authorization")));
        assertThat(read(request), word(mark));

        String last = resource(type, next + ", " + then);
        deploy("UpdateStack", caller(ALL, statement("Deny", taking, "*")), last, "UPDATE_ROLLBACK_COMPLETE");

        assertThat(read(request), word(mark));

        deploy("UpdateStack", root, last, "UPDATE_COMPLETE");

        assertThat(read(request), not(word(mark)));
    }

    /** The instance that the skipped undo would have deleted is not made anew, and nobody asks for the right to. */
    @Test
    void theUpdateAfterASkippedUndoLeavesTheInstanceOfAStackSet() {
        EnforcementFixtures.createStackSetRoles(cleanup, port(), account, policyOf(ALL));
        String delete = "cloudformation:DeleteStackInstances";
        deploy("CreateStack", root, stackSet("[\"us-east-1\"]"), "CREATE_COMPLETE");
        String both = stackSet("[\"us-east-1\", \"eu-west-1\"]");
        assertUndoRefused(caller(ALL, NO_TOPIC, statement("Deny", delete, "*")), both, delete);
        CfnStackWaits.continueUpdateRollback(stack, root.get("Authorization"), "Resource");
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));
        String instance = instance("eu-west-1");

        deploy("UpdateStack", caller(ALL, statement("Deny", delete, "*")),
                both.replace("\"PermissionModel\"", "\"Description\": \"third\", \"PermissionModel\""),
                "UPDATE_COMPLETE");

        assertEquals(instance, instance("eu-west-1"));
        deleteStack(root);
    }

    /** The ID of the stack that the stack set has in {@code region}. */
    private String instance(String region) {
        return XmlPath.from(read("cloudformation Action=DescribeStackInstance&Version=2010-05-15&StackSetName=set-"
                + suffix + "&StackInstanceAccount=" + account + "&StackInstanceRegion=" + region))
                .getString("**.find { it.name() == 'StackId' }");
    }

    /** The update in between leaves the targets, and its rollback leaves the record of them. */
    @Test
    void aTargetTheSkippedUndoLeftIsDeregisteredAfterARolledBackUpdateToo() {
        String type = "AWS::ElasticLoadBalancingV2::TargetGroup";
        String group = named("""
                "Protocol": "HTTP", "Port": 80, "TargetType": "ip", "VpcId": "DEFAULT_VPC",
                "TargetGroupAttributes": [{"Key": "deregistration_delay.timeout_seconds", "Value": "0"}]""");
        skipTheUndo(type, group, "\"Targets\": [{\"Id\": \"172.31.0.10\"}]", "elasticloadbalancing:DeregisterTargets");
        group += ", \"HealthCheckPath\": \"/b\"";

        deploy("UpdateStack", caller(ALL, NO_TOPIC), failingAfter("Resource", resource(type, group)),
                "UPDATE_ROLLBACK_COMPLETE");

        String targets = "elasticloadbalancing Action=DescribeTargetHealth&Version=2015-12-01&TargetGroupArn="
                + CfnRequests.physicalId(stack, "Resource", root.get("Authorization"));
        assertThat(read(targets), containsString("172.31.0.10"));

        deploy("UpdateStack", root, resource(type, group + ", \"Targets\": [{\"Id\": \"172.31.0.11\"}]"),
                "UPDATE_COMPLETE");

        assertThat(read(targets), allOf(containsString("172.31.0.11"), not(containsString("172.31.0.10"))));
    }

    @Test
    void theUpdateAfterASkippedUndoLeavesTheKeyOfAUser() {
        String server = JsonPath.from(answer("transfer", "TransferService.CreateServer", "{}")).getString("ServerId");
        cleanup.register(() -> answer("transfer", "TransferService.DeleteServer",
                "{\"ServerId\": \"" + server + "\"}"));
        String key = "\"SshPublicKeys\": [\"ssh-ed25519 "
                + "AAAAC3NzaC1lZDI1NTE5AAAAICfp1F7DhdWZdqkYAUGCzcBsLmJeu9izpIyGpmmg7eCz red\"]";
        String other = "\"SshPublicKeys\": [\"ssh-ed25519 "
                + "AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl blue\"]";

        theUpdateAfterASkippedUndoLeavesWhatItDoesNotChange("AWS::Transfer::User", "\"ServerId\": \"" + server
                + "\", \"UserName\": \"NAME\", \"Role\": \"arn:aws:iam::ACCOUNT:role/r\"", key,
                "transfer:DeleteSshPublicKey", "\"HomeDirectory\": \"/b\"", other, "transfer:DeleteSshPublicKey",
                "red", "transfer TransferService.DescribeUser {\"ServerId\": \"" + server
                        + "\", \"UserName\": \"NAME\"}");
        deleteStack(root);
    }

    /** A policy or group that the skipped undo left stays until an update changes the list, which takes it off. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::IAM::Role | "RoleName": "NAME", "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Principal": {"Service": "ec2.amazonaws.com"}, "Action": "sts:AssumeRole"}]} | "ManagedPolicyArns": ["arn:aws:iam::aws:policy/ReadOnlyAccess"] | iam:DetachRolePolicy | "Description": "b" | "ManagedPolicyArns": ["arn:aws:iam::aws:policy/job-function/ViewOnlyAccess"] | policy/ReadOnlyAccess | iam Action=ListAttachedRolePolicies&RoleName=PHYSICAL&Version=2010-05-08
            AWS::IAM::Role | "RoleName": "NAME", "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Principal": {"Service": "ec2.amazonaws.com"}, "Action": "sts:AssumeRole"}]} | "Policies": [{"PolicyName": "red", "PolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "s3:GetObject", "Resource": "*"}]}}] | iam:DeleteRolePolicy | "Description": "b" | "Policies": [{"PolicyName": "blue", "PolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "s3:GetObject", "Resource": "*"}]}}] | red | iam Action=ListRolePolicies&RoleName=PHYSICAL&Version=2010-05-08
            AWS::IAM::User | "UserName": "NAME" | "ManagedPolicyArns": ["arn:aws:iam::aws:policy/ReadOnlyAccess"] | iam:DetachUserPolicy | "Path": "/b/" | "ManagedPolicyArns": ["arn:aws:iam::aws:policy/job-function/ViewOnlyAccess"] | policy/ReadOnlyAccess | iam Action=ListAttachedUserPolicies&UserName=PHYSICAL&Version=2010-05-08
            AWS::IAM::User | "UserName": "NAME" | "Policies": [{"PolicyName": "red", "PolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "s3:GetObject", "Resource": "*"}]}}] | iam:DeleteUserPolicy | "Path": "/b/" | "Policies": [{"PolicyName": "blue", "PolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "s3:GetObject", "Resource": "*"}]}}] | red | iam Action=ListUserPolicies&UserName=PHYSICAL&Version=2010-05-08
            AWS::IAM::Group | "GroupName": "NAME" | "ManagedPolicyArns": ["arn:aws:iam::aws:policy/ReadOnlyAccess"] | iam:DetachGroupPolicy | "Path": "/b/" | "ManagedPolicyArns": ["arn:aws:iam::aws:policy/job-function/ViewOnlyAccess"] | policy/ReadOnlyAccess | iam Action=ListAttachedGroupPolicies&GroupName=PHYSICAL&Version=2010-05-08
            AWS::IAM::Group | "GroupName": "NAME" | "Policies": [{"PolicyName": "red", "PolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "s3:GetObject", "Resource": "*"}]}}] | iam:DeleteGroupPolicy | "Path": "/b/" | "Policies": [{"PolicyName": "blue", "PolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "s3:GetObject", "Resource": "*"}]}}] | red | iam Action=ListGroupPolicies&GroupName=PHYSICAL&Version=2010-05-08
            AWS::IAM::User | "UserName": "NAME" | "Groups": ["NAME-red"] | iam:RemoveUserFromGroup | "Path": "/b/" | "Groups": ["NAME-blue"] | NAME-red | iam Action=ListGroupsForUser&UserName=PHYSICAL&Version=2010-05-08
            """)
    void anUpdateOfTheListTakesOffWhatTheSkippedUndoLeft(String type, String properties, String left, String undo,
                                                         String more, String then, String mark, String read) {
        for (String group : new String[] {stack + "-red", stack + "-blue"}) {
            read("iam Action=CreateGroup&Version=2010-05-08&GroupName=" + group);
            cleanup.register(() -> read("iam Action=DeleteGroup&Version=2010-05-08&GroupName=" + group));
        }
        String before = named(properties);
        skipTheUndo(type, before, named(left), undo);
        String request = named(read).replace("PHYSICAL",
                CfnRequests.physicalId(stack, "Resource", root.get("Authorization")));

        deploy("UpdateStack", caller(ALL, statement("Deny", undo, "*")), resource(type, before + ", " + more),
                "UPDATE_COMPLETE");

        assertThat(read(request), word(named(mark)));

        deploy("UpdateStack", root, resource(type, before + ", " + more + ", " + named(then)), "UPDATE_COMPLETE");

        assertThat(read(request), not(word(named(mark))));
        deleteStack(root);
    }

    /** The skipped undo would have put the policy back. The next update of the replica does, as it writes all of it. */
    @Test
    void thePolicyThatASkippedUndoOwedAReplicaIsGivenOnlyByWhoMay() {
        String type = "AWS::DynamoDB::GlobalTable";
        String table = named("""
                "TableName": "NAME", "BillingMode": "PAY_PER_REQUEST",
                "AttributeDefinitions": [{"AttributeName": "id", "AttributeType": "S"}],
                "KeySchema": [{"AttributeName": "id", "KeyType": "HASH"}]""");
        String policy = named("""
                "ResourcePolicy": {"PolicyDocument": {"Version": "2012-10-17", "Statement": [{"Sid": "red",
                "Effect": "Allow", "Principal": {"AWS": "ACCOUNT"}, "Action": "dynamodb:GetItem",
                "Resource": "*"}]}}""");
        String replica = ", \"Replicas\": [{\"Region\": \"us-east-1\"";
        String put = "dynamodb:PutResourcePolicy";
        deploy("CreateStack", root, resource(type, table + replica + ", " + policy + "}]"), "CREATE_COMPLETE");
        assertUndoRefused(caller(ALL, NO_TOPIC, statement("Deny", put, "*")), resource(type, table + replica + "}]"),
                put);
        CfnStackWaits.continueUpdateRollback(stack, root.get("Authorization"), "Resource");
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));
        String request = named("dynamodb DynamoDB_20120810.GetResourcePolicy "
                + "{\"ResourceArn\": \"arn:aws:dynamodb:us-east-1:ACCOUNT:table/NAME\"}");
        String next = resource(type, table + replica + ", " + policy
                + ", \"PointInTimeRecoverySpecification\": {\"PointInTimeRecoveryEnabled\": true}}]");

        deploy("UpdateStack", caller(ALL, statement("Deny", put, "*")), next, "UPDATE_ROLLBACK_COMPLETE");

        assertThat(read(request), containsString("PolicyNotFound"));

        deploy("UpdateStack", root, next, "UPDATE_COMPLETE");

        assertThat(read(request), word("red"));
        deleteStack(root);
    }

    /** The set got its tag before the domain was refused, and the next update takes back what that one gave. */
    @Test
    void whatAFailedUpdateGaveAConfigurationSetIsTakenBackByTheNext() {
        String type = "AWS::SES::ConfigurationSet";
        String before = "\"Name\": \"" + stack + "\"";
        deploy("CreateStack", root, resource(type, before), "CREATE_COMPLETE");
        deploy("UpdateStack", caller(ALL, statement("Deny", "ses:UntagResource", "*")), resource(type, before
                + tags("red") + ", \"TrackingOptions\": {\"CustomRedirectDomain\": \"unverified.example.com\"}"),
                "UPDATE_ROLLBACK_FAILED");
        CfnStackWaits.continueUpdateRollback(stack, root.get("Authorization"), "Resource");
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));
        String set = "ses /v2/email/configuration-sets/" + stack;
        assertThat(read(set), word("red"));

        deploy("UpdateStack", root, resource(type, before + ", \"SendingOptions\": {\"SendingEnabled\": false}"),
                "UPDATE_COMPLETE");

        assertThat(read(set), not(word("red")));
        deleteStack(root);
    }

    /** Making or deleting the baseline is no right to join it to a patch group or to take it off one. */
    @Test
    void aPatchBaselineJoinsAndLeavesItsGroupsOnlyByWhoMayDoThat() {
        String grouped = resource("AWS::SSM::PatchBaseline", "\"Name\": \"" + stack + "\", \"PatchGroups\": [\""
                + stack + "\"]");
        String join = "ssm:RegisterPatchBaselineForPatchGroup";
        String leave = "ssm:DeregisterPatchBaselineForPatchGroup";
        assertCreateRefused(caller(ALL, statement("Deny", join, "*")), grouped, join, "");
        deleteStack(root);
        deploy("CreateStack", root, grouped, "CREATE_COMPLETE");

        cfn("DeleteStack", caller(ALL, statement("Deny", leave, "*"))).when().post("/").then().statusCode(200);

        assertEquals("DELETE_FAILED", terminal());
        assertThat(stackEvents(), containsString(refusalOf(leave)));
        deleteStack(root);
    }

    /** The first group was given before the second was refused, so the baseline stays the stack's until it may go. */
    @Test
    void aPatchBaselineWhoseCreateMayNotBeUndoneIsDeletedWithTheStackByWhoMay() {
        String type = "AWS::SSM::PatchBaseline";
        String other = JsonPath.from(answer("ssm", "AmazonSSM.CreatePatchBaseline", "{\"Name\": \"" + stack + "\"}"))
                .getString("BaselineId");
        String ofOther = "{\"BaselineId\": \"" + other + "\"";
        cleanup.register(() -> answer("ssm", "AmazonSSM.DeletePatchBaseline", ofOther + "}"));
        String taken = ofOther + ", \"PatchGroup\": \"" + stack + "-taken\"}";
        answer("ssm", "AmazonSSM.RegisterPatchBaselineForPatchGroup", taken);
        cleanup.register(() -> answer("ssm", "AmazonSSM.DeregisterPatchBaselineForPatchGroup", taken));
        String leave = "ssm:DeregisterPatchBaselineForPatchGroup";

        deploy("CreateStack", caller(ALL, statement("Deny", leave, "*")), resource(type, "\"Name\": \"" + stack
                + "\", \"PatchGroups\": [\"" + stack + "\", \"" + stack + "-taken\"]"), "ROLLBACK_FAILED");

        assertThat(stackEvents(), containsString(refusalOf(leave)));
        String baseline = "ssm AmazonSSM.GetPatchBaseline {\"BaselineId\": \""
                + CfnRequests.physicalId(stack, "Resource", root.get("Authorization")) + "\"}";
        assertEquals(List.of(stack), JsonPath.from(read(baseline)).getList("PatchGroups"));
        deleteStack(root);
        assertThat(read(baseline), containsString("DoesNotExistException"));
    }

    /** A group taken off outside the stack comes back with the next change of the list, which needs the right to. */
    @Test
    void aPatchGroupTakenOffOutsideTheStackComesBackOnlyByWhoMayGiveIt() {
        String type = "AWS::SSM::PatchBaseline";
        String kept = "\"Name\": \"" + stack + "\", \"PatchGroups\": [\"" + stack + "\"";
        deploy("CreateStack", root, resource(type, kept + ", \"" + stack + "-dropped\"]"), "CREATE_COMPLETE");
        String baseline = "{\"BaselineId\": \""
                + CfnRequests.physicalId(stack, "Resource", root.get("Authorization")) + "\"";
        answer("ssm", "AmazonSSM.DeregisterPatchBaselineForPatchGroup",
                baseline + ", \"PatchGroup\": \"" + stack + "\"}");
        String next = resource(type, kept + "]");

        deploy("UpdateStack", caller(ALL, statement("Deny", "ssm:RegisterPatchBaselineForPatchGroup", "*")), next,
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: ssm:RegisterPatchBaselineForPatchGroup"));
        deploy("UpdateStack", root, next, "UPDATE_COMPLETE");

        assertEquals(List.of(stack), JsonPath.from(answer("ssm", "AmazonSSM.GetPatchBaseline", baseline + "}"))
                .getList("PatchGroups"));
        deleteStack(root);
    }

    /** The first group was registered before the second was refused, and the next update takes back what that one gave. */
    @Test
    void whatAFailedUpdateGaveAPatchBaselineIsTakenBackByTheNext() {
        String type = "AWS::SSM::PatchBaseline";
        String before = "\"Name\": \"" + stack + "\"";
        String other = JsonPath.from(answer("ssm", "AmazonSSM.CreatePatchBaseline", "{\"Name\": \"" + stack + "\"}"))
                .getString("BaselineId");
        String ofOther = "{\"BaselineId\": \"" + other + "\"";
        cleanup.register(() -> answer("ssm", "AmazonSSM.DeletePatchBaseline", ofOther + "}"));
        String taken = ofOther + ", \"PatchGroup\": \"" + stack + "-taken\"}";
        answer("ssm", "AmazonSSM.RegisterPatchBaselineForPatchGroup", taken);
        cleanup.register(() -> answer("ssm", "AmazonSSM.DeregisterPatchBaselineForPatchGroup", taken));
        deploy("CreateStack", root, resource(type, before), "CREATE_COMPLETE");
        deploy("UpdateStack", caller(ALL, statement("Deny", "ssm:DeregisterPatchBaselineForPatchGroup", "*")),
                resource(type, before + ", \"PatchGroups\": [\"red\", \"" + stack + "-taken\"]"),
                "UPDATE_ROLLBACK_FAILED");
        CfnStackWaits.continueUpdateRollback(stack, root.get("Authorization"), "Resource");
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));
        String baseline = "ssm AmazonSSM.GetPatchBaseline {\"BaselineId\": \""
                + CfnRequests.physicalId(stack, "Resource", root.get("Authorization")) + "\"}";
        assertThat(read(baseline), word("red"));

        deploy("UpdateStack", root, resource(type, before + ", \"Description\": \"b\""), "UPDATE_COMPLETE");

        assertThat(read(baseline), not(word("red")));
        deleteStack(root);
    }

    /** The update attached a managed policy, was refused the inline one and could not detach the first again. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Role | , "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Principal": {"Service": "ec2.amazonaws.com"}, "Action": "sts:AssumeRole"}]} | "Description": "b"
            User | '' | "Path": "/b/"
            Group | '' | "Path": "/b/"
            """)
    void aPolicyThatAFailedUpdateCouldNotDetachIsTakenOffByTheNext(String kind, String required, String more) {
        String type = "AWS::IAM::" + kind;
        String before = "\"" + kind + "Name\": \"" + stack + "\"" + required;
        String policies = "iam Action=ListAttached" + kind + "Policies&Version=2010-05-08&" + kind + "Name=" + stack;
        deploy("CreateStack", root, resource(type, before), "CREATE_COMPLETE");
        deploy("UpdateStack", caller(ALL, statement("Deny", "iam:Put" + kind + "Policy", "*"),
                statement("Deny", "iam:Detach" + kind + "Policy", "*")), resource(type, before
                + ", \"ManagedPolicyArns\": [\"arn:aws:iam::aws:policy/ReadOnlyAccess\"], \"Policies\": [{"
                + "\"PolicyName\": \"red\", \"PolicyDocument\": {\"Version\": \"2012-10-17\", \"Statement\": [{"
                + "\"Effect\": \"Allow\", \"Action\": \"s3:ListBucket\", \"Resource\": \"*\"}]}}]"),
                "UPDATE_ROLLBACK_FAILED");
        CfnStackWaits.continueUpdateRollback(stack, root.get("Authorization"), "Resource");
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));
        assertThat(read(policies), containsString("ReadOnlyAccess"));

        deploy("UpdateStack", root, resource(type, before + ", " + more), "UPDATE_COMPLETE");

        assertThat(read(policies), not(containsString("ReadOnlyAccess")));
        deleteStack(root);
    }

    /**
     * The next update changes something else and is rolled back. That takes nothing of what the skipped undo left from
     * who may not undo it, whether the stack then says so or leaves it.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::StepFunctions::StateMachine | "StateMachineName": "NAME", "RoleArn": "arn:aws:iam::ACCOUNT:role/r", "DefinitionString": "{\\"StartAt\\": \\"a\\", \\"States\\": {\\"a\\": {\\"Type\\": \\"Pass\\", \\"End\\": true}}}" | "Tags": [{"Key": "team", "Value": "red"}] | states:UntagResource | "TracingConfiguration": {"Enabled": true} | states AWSStepFunctions.ListTagsForResource {"resourceArn": "PHYSICAL"}
            AWS::IAM::Role | "RoleName": "NAME", "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Principal": {"Service": "ec2.amazonaws.com"}, "Action": "sts:AssumeRole"}]} | "Policies": [{"PolicyName": "red", "PolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "s3:GetObject", "Resource": "*"}]}}] | iam:DeleteRolePolicy | "Description": "b" | iam Action=ListRolePolicies&RoleName=PHYSICAL&Version=2010-05-08
            AWS::ElasticLoadBalancingV2::TargetGroup | "TargetType": "lambda" | "Tags": [{"Key": "team", "Value": "red"}] | elasticloadbalancing:RemoveTags | "TargetGroupAttributes": [{"Key": "lambda.multi_value_headers.enabled", "Value": "true"}] | elasticloadbalancing Action=DescribeTags&ResourceArns.member.1=PHYSICAL&Version=2015-12-01
            AWS::SNS::Topic | "TopicName": "NAME" | "Tags": [{"Key": "team", "Value": "red"}] | sns:UntagResource | "DisplayName": "b" | sns Action=ListTagsForResource&ResourceArn=PHYSICAL&Version=2010-03-31
            AWS::SQS::Queue | "QueueName": "NAME" | "Tags": [{"Key": "team", "Value": "red"}] | sqs:UntagQueue | "VisibilityTimeout": 40 | sqs AmazonSQS.ListQueueTags {"QueueUrl": "PHYSICAL"}
            AWS::ECS::Cluster | "ClusterName": "NAME" | "Tags": [{"Key": "team", "Value": "red"}] | ecs:UntagResource | "ClusterSettings": [{"Name": "containerInsights", "Value": "enabled"}] | ecs AmazonEC2ContainerServiceV20141113.ListTagsForResource {"resourceArn": "arn:aws:ecs:us-east-1:ACCOUNT:cluster/NAME"}
            AWS::EC2::VPC | "CidrBlock": "10.0.0.0/16" | "Tags": [{"Key": "team", "Value": "red"}] | ec2:DeleteTags | "EnableDnsHostnames": true | ec2 Action=DescribeTags&Filter.1.Name=resource-id&Filter.1.Value.1=PHYSICAL&Version=2016-11-15
            AWS::EC2::Subnet | "VpcId": "DEFAULT_VPC", "CidrBlock": "172.31.128.0/24" | "Tags": [{"Key": "team", "Value": "red"}] | ec2:DeleteTags | "MapPublicIpOnLaunch": true | ec2 Action=DescribeTags&Filter.1.Name=resource-id&Filter.1.Value.1=PHYSICAL&Version=2016-11-15
            AWS::EC2::PrefixList | "PrefixListName": "NAME", "AddressFamily": "IPv4", "MaxEntries": 5 | "Tags": [{"Key": "team", "Value": "red"}] | ec2:DeleteTags | "Entries": [{"Cidr": "10.0.0.0/8"}] | ec2 Action=DescribeTags&Filter.1.Name=resource-id&Filter.1.Value.1=PHYSICAL&Version=2016-11-15
            AWS::EC2::SecurityGroup | "GroupDescription": "NAME" | "Tags": [{"Key": "team", "Value": "red"}] | ec2:DeleteTags | "SecurityGroupIngress": [{"IpProtocol": "tcp", "FromPort": 80, "ToPort": 80, "CidrIp": "10.0.0.0/8"}] | ec2 Action=DescribeTags&Filter.1.Name=resource-id&Filter.1.Value.1=PHYSICAL&Version=2016-11-15
            AWS::KMS::Key | "Enabled": true | "Tags": [{"Key": "team", "Value": "red"}] | kms:UntagResource | "Description": "b" | kms TrentService.ListResourceTags {"KeyId": "PHYSICAL"}
            AWS::ApiGatewayV2::Api | "Name": "NAME", "ProtocolType": "HTTP" | "Tags": {"team": "red"} | apigateway:DELETE | "Description": "b" | apigateway /v2/apis/PHYSICAL
            AWS::ApiGateway::RestApi | "Name": "NAME" | "Tags": [{"Key": "team", "Value": "red"}] | apigateway:DELETE | "Description": "b" | apigateway /restapis/PHYSICAL
            AWS::Cognito::UserPool | "UserPoolName": "NAME" | "UserPoolTags": {"team": "red"} | cognito-idp:UntagResource | "AutoVerifiedAttributes": ["email"] | cognito-idp AWSCognitoIdentityProviderService.ListTagsForResource {"ResourceArn": "arn:aws:cognito-idp:us-east-1:ACCOUNT:userpool/PHYSICAL"}
            AWS::DynamoDB::Table | "TableName": "NAME", "BillingMode": "PAY_PER_REQUEST", "AttributeDefinitions": [{"AttributeName": "k", "AttributeType": "S"}], "KeySchema": [{"AttributeName": "k", "KeyType": "HASH"}] | "Tags": [{"Key": "team", "Value": "red"}] | dynamodb:UntagResource | "PointInTimeRecoverySpecification": {"PointInTimeRecoveryEnabled": true} | dynamodb DynamoDB_20120810.ListTagsOfResource {"ResourceArn": "arn:aws:dynamodb:us-east-1:ACCOUNT:table/NAME"}
            AWS::ServiceDiscovery::HttpNamespace | "Name": "NAME" | "Tags": [{"Key": "team", "Value": "red"}] | servicediscovery:UntagResource | "Description": "b" | servicediscovery Route53AutoNaming_v20170314.ListTagsForResource {"ResourceARN": "arn:aws:servicediscovery:us-east-1:ACCOUNT:namespace/PHYSICAL"}
            """)
    void theRollbackOfTheUpdateAfterASkippedUndoTakesNoMoreThanTheCallerMay(
            String type, String properties, String left, String undo, String more, String read) {
        String before = named(properties);
        skipTheUndo(type, before, left, undo);
        String request = named(read).replace("PHYSICAL",
                CfnRequests.physicalId(stack, "Resource", root.get("Authorization")));
        assertThat(read(request), word("red"));

        send("UpdateStack", caller(ALL, NO_TOPIC, statement("Deny", undo, "*")),
                failingAfter("Resource", resource(type, before + ", " + more)), null);

        assertThat(terminal(), startsWith("UPDATE_ROLLBACK_"));
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: "));
        assertThat(read(request), word("red"));
    }

    /** Finds the mark only where it stands alone: the random name of the stack may hold the letters of a short one. */
    private static Matcher<String> word(String mark) {
        return matchesPattern("(?s).*(?<!\\w)" + Pattern.quote(mark) + "(?!\\w).*");
    }

    private String named(String text) {
        String named = text.replace("NAME", stack).replace("ACCOUNT", account);
        return named.contains("DEFAULT_VPC") ? named.replace("DEFAULT_VPC", XmlPath.from(
                read("ec2 Action=DescribeVpcs&Version=2016-11-15")).getString("DescribeVpcsResponse.vpcSet.item.vpcId"))
                : named;
    }

    /**
     * @param request the service, and the action of a query, the path of a GET, or of a POST with its body, or the
     *                target and the body
     */
    private String read(String request) {
        String[] parts = request.split(" ", 3);
        String token = auth(account, parts[0]);
        if (parts[1].startsWith("Action=")) {
            return given().header("Authorization", token).contentType("application/x-www-form-urlencoded")
                    .body(parts[1]).post("/").asString();
        }
        if (parts[1].startsWith("/")) {
            RequestSpecification call = given().urlEncodingEnabled(false).header("Authorization", token);
            return parts.length == 2 ? call.get(parts[1]).asString()
                    : call.contentType("application/json").body(parts[2]).post(parts[1]).asString();
        }
        return answer(parts);
    }

    /** The rollback of an update that leaves the tags leaves them too, as nobody asks for the right to change them. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::ECR::Repository | "RepositoryName": "NAME" | "LifecyclePolicy": {"LifecyclePolicyText": "{\\"rules\\":[{\\"rulePriority\\":1,\\"selection\\":{\\"tagStatus\\":\\"any\\",\\"countType\\":\\"imageCountMoreThan\\",\\"countNumber\\":5},\\"action\\":{\\"type\\":\\"expire\\"}}]}"} | ecr:DeleteLifecyclePolicy | ecr AmazonEC2ContainerRegistry_V20150921.TagResource {"resourceArn": "arn:aws:ecr:us-east-1:ACCOUNT:repository/NAME", "tags": [{"Key": "team", "Value": "outside"}]} | ecr AmazonEC2ContainerRegistry_V20150921.ListTagsForResource {"resourceArn": "arn:aws:ecr:us-east-1:ACCOUNT:repository/NAME"}
            AWS::CodeArtifact::Domain | "DomainName": "NAME" | "PermissionsPolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Principal": {"AWS": "ACCOUNT"}, "Action": "codeartifact:ReadFromRepository", "Resource": "*"}]} | codeartifact:DeleteDomainPermissionsPolicy | codeartifact /v1/tag?resourceArn=PHYSICAL {"tags": [{"key": "team", "value": "outside"}]} | codeartifact /v1/tags?resourceArn=PHYSICAL {}
            """)
    void theContinuedRollbackLeavesTheTagsThatTheUpdateLeft(String type, String properties, String given, String undo,
                                                            String tag, String read) {
        String before = named(properties) + ", \"Tags\": [{\"Key\": \"team\", \"Value\": \"stack\"}]";
        deploy("CreateStack", root, resource(type, before), "CREATE_COMPLETE");
        assertUndoRefused(caller(ALL, NO_TOPIC, statement("Deny", undo, "*")),
                resource(type, before + ", " + named(given)), undo);
        String physicalId = CfnRequests.physicalId(stack, "Resource", root.get("Authorization"));
        read(named(tag).replace("PHYSICAL", physicalId));

        continueRollback(root, "UPDATE_ROLLBACK_COMPLETE");

        assertThat(read(named(read).replace("PHYSICAL", physicalId)), containsString("outside"));
    }

    /**
     * The rollback of an update that is refused before it reaches the resource leaves what the one before it did, also
     * where another one was rolled back in between.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::SQS::Queue | "QueueName": "NAME" | "VisibilityTimeout": 47 | "Tags": [{"Key": "team", "Value": "red"}] | sqs:TagQueue | sqs AmazonSQS.GetQueueAttributes {"QueueUrl": "PHYSICAL", "AttributeNames": ["VisibilityTimeout"]} | 47
            AWS::Events::EventBus | "Name": "NAME" | "Description": "kept" | "Tags": [{"Key": "team", "Value": "red"}] | events:TagResource | events AWSEvents.DescribeEventBus {"Name": "NAME"} | kept
            AWS::Batch::JobQueue | "JobQueueName": "NAME", "Priority": 1 | "State": "DISABLED" | "Tags": {"team": "red"} | batch:TagResource | batch /v1/describejobqueues {"jobQueues": ["NAME"]} | DISABLED
            AWS::SNS::Topic | "TopicName": "NAME" | "DisplayName": "kept" | "Tags": [{"Key": "team", "Value": "red"}] | sns:TagResource | sns Action=GetTopicAttributes&TopicArn=PHYSICAL&Version=2010-03-31 | kept
            AWS::SQS::Queue | "QueueName": "NAME" | "Tags": [{"Key": "team", "Value": "red"}] | "VisibilityTimeout": 40 | sqs:SetQueueAttributes | sqs AmazonSQS.ListQueueTags {"QueueUrl": "PHYSICAL"} | red
            AWS::ServiceDiscovery::PublicDnsNamespace | "Name": "NAME.example.com" | "Tags": [{"Key": "team", "Value": "red"}] | "Description": "b" | servicediscovery:UpdatePublicDnsNamespace | servicediscovery Route53AutoNaming_v20170314.ListTagsForResource {"ResourceARN": "arn:aws:servicediscovery:us-east-1:ACCOUNT:namespace/PHYSICAL"} | red
            AWS::ElastiCache::User | "UserId": "NAME", "UserName": "NAME", "Engine": "redis", "NoPasswordRequired": true | "Tags": [{"Key": "team", "Value": "red"}] | "AccessString": "on ~* +@all" | elasticache:ModifyUser | elasticache Action=ListTagsForResource&ResourceName=arn:aws:elasticache:us-east-1:ACCOUNT:user:NAME&Version=2015-02-02 | red
            AWS::ApiGatewayV2::DomainName | "DomainName": "NAME.example.com", "DomainNameConfigurations": [{"EndpointType": "REGIONAL"}] | "Tags": {"team": "red"} | "RoutingMode": "API_MAPPING_ONLY" | apigateway:PATCH | apigateway /v2/domainnames/NAME.example.com | red
            AWS::ApiGateway::UsagePlan | "UsagePlanName": "NAME" | "Tags": [{"Key": "team", "Value": "red"}] | "Description": "b" | apigateway:PATCH | apigateway /usageplans/PHYSICAL | red
            AWS::ApiGateway::RestApi | "Name": "NAME" | "Tags": [{"Key": "team", "Value": "red"}] | "Description": "b" | apigateway:PATCH | apigateway /restapis/PHYSICAL | red
            AWS::Kinesis::Stream | "Name": "NAME", "ShardCount": 1 | "Tags": [{"Key": "team", "Value": "red"}] | "RetentionPeriodHours": 48 | kinesis:IncreaseStreamRetentionPeriod | kinesis Kinesis_20131202.ListTagsForStream {"StreamName": "NAME"} | red
            """)
    void theRollbackOfARefusedUpdateLeavesWhatTheOneBeforeItDid(String type, String properties, String done,
                                                                String more, String refused, String read, String kept) {
        String before = named(properties);
        deploy("CreateStack", root, resource(type, before), "CREATE_COMPLETE");
        deploy("UpdateStack", root, resource(type, before + ", " + named(done)), "UPDATE_COMPLETE");
        String request = named(read).replace("PHYSICAL",
                CfnRequests.physicalId(stack, "Resource", root.get("Authorization")));
        String next = resource(type, before + ", " + named(done) + ", " + named(more));
        Map<String, String> mayNotWrite = caller(ALL, statement("Deny", refused, "*"));

        deploy("UpdateStack", mayNotWrite, next, "UPDATE_ROLLBACK_COMPLETE");

        assertThat(stackEvents(), containsString(refusalOf(refused)));
        assertThat(read(request), containsString(kept));

        deploy("UpdateStack", caller(ALL, NO_TOPIC), failingAfter("Resource", next), "UPDATE_ROLLBACK_COMPLETE");
        deploy("UpdateStack", mayNotWrite, next, "UPDATE_ROLLBACK_COMPLETE");

        assertThat(read(request), containsString(kept));
        deleteStack(root);
    }

    /**
     * An update that is done, and one that is refused the queue and kept: the first one stays. One that changes the
     * queue is kept, too, and its rollback is skipped. It stays, too, until an update changes the same setting.
     */
    @Test
    void aQueueKeepsTheUpdateThatIsDoneAndTheOneWhoseRollbackIsSkipped() {
        String type = "AWS::SQS::Queue";
        String name = "\"QueueName\": \"" + stack + "\", \"VisibilityTimeout\": ";
        String read = "sqs AmazonSQS.GetQueueAttributes {\"QueueUrl\": \"PHYSICAL\", \"AttributeNames\": [\"All\"]}";
        Map<String, String> mayNotWrite = caller(ALL, statement("Deny", "sqs:SetQueueAttributes", "*"));
        deploy("CreateStack", root, resource(type, name + 30), "CREATE_COMPLETE");
        String request = read.replace("PHYSICAL", CfnRequests.physicalId(stack, "Resource", root.get("Authorization")));
        deploy("UpdateStack", root, resource(type, name + 47), "UPDATE_COMPLETE");
        updateWithoutRollback(mayNotWrite, resource(type, name + 60), "UPDATE_FAILED");
        rollbackStack(mayNotWrite, "UPDATE_ROLLBACK_COMPLETE");
        deploy("UpdateStack", mayNotWrite, resource(type, name + 60), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(read(request), containsString("\"VisibilityTimeout\":\"47\""));

        updateWithoutRollback(caller(ALL, NO_TOPIC), failingAfter("Resource", resource(type, name + 60)),
                "UPDATE_FAILED");
        rollbackStack(mayNotWrite, "UPDATE_ROLLBACK_FAILED");
        CfnStackWaits.continueUpdateRollback(stack, root.get("Authorization"), "Resource");
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));
        deploy("UpdateStack", mayNotWrite, resource(type, name + 70), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(read(request), containsString("\"VisibilityTimeout\":\"60\""));
        assertEquals("The following resource(s) are still as an earlier update left them: [Resource]. "
                + "Only an update of Resource can undo it.",
                CfnStackWaits.awaitTerminal(stack, root.get("Authorization")).reason());

        deploy("UpdateStack", root, resource(type, name + 48), "UPDATE_COMPLETE");

        assertThat(read(request), containsString("\"VisibilityTimeout\":\"48\""));
        deleteStack(root);
    }

    private void rollbackStack(Map<String, String> caller, String expectedStatus) {
        cfn("RollbackStack", caller).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, expectedStatus, root.get("Authorization"));
    }

    /**
     * The rollback of an update leaves the settings the update left, which may have been changed outside the stack since
     * and which its caller may have no right to change.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::KMS::Key | "Enabled": true | "EnableKeyRotation": true | kms:DisableKeyRotation | kms:UpdateKeyDescription | kms TrentService.UpdateKeyDescription {"KeyId": "PHYSICAL", "Description": "outside"} | kms TrentService.DescribeKey {"KeyId": "PHYSICAL"}
            AWS::KMS::Key | "Enabled": true | "EnableKeyRotation": true | kms:DisableKeyRotation | kms:PutKeyPolicy | kms TrentService.PutKeyPolicy {"KeyId": "PHYSICAL", "PolicyName": "default", "Policy": "{\\"Version\\":\\"2012-10-17\\",\\"Statement\\":[{\\"Sid\\":\\"outside\\",\\"Effect\\":\\"Allow\\",\\"Principal\\":{\\"AWS\\":\\"arn:aws:iam::ACCOUNT:root\\"},\\"Action\\":\\"kms:*\\",\\"Resource\\":\\"*\\"}]}"} | kms TrentService.GetKeyPolicy {"KeyId": "PHYSICAL", "PolicyName": "default"}
            AWS::Events::Rule | "Name": "NAME", "ScheduleExpression": "rate(1 day)" | "Targets": [{"Id": "a", "Arn": "arn:aws:sqs:us-east-1:ACCOUNT:NAME"}] | events:RemoveTargets | events:PutRule | events AWSEvents.PutRule {"Name": "NAME", "ScheduleExpression": "rate(1 day)", "Description": "outside"} | events AWSEvents.DescribeRule {"Name": "NAME"}
            AWS::ECR::Repository | "RepositoryName": "NAME" | "LifecyclePolicy": {"LifecyclePolicyText": "{\\"rules\\":[{\\"rulePriority\\":1,\\"selection\\":{\\"tagStatus\\":\\"any\\",\\"countType\\":\\"imageCountMoreThan\\",\\"countNumber\\":5},\\"action\\":{\\"type\\":\\"expire\\"}}]}"} | ecr:DeleteLifecyclePolicy | ecr:DeleteRepositoryPolicy | ecr AmazonEC2ContainerRegistry_V20150921.SetRepositoryPolicy {"repositoryName": "NAME", "policyText": "{\\"Version\\":\\"2012-10-17\\",\\"Statement\\":[{\\"Sid\\":\\"outside\\",\\"Effect\\":\\"Allow\\",\\"Principal\\":{\\"AWS\\":\\"ACCOUNT\\"},\\"Action\\":\\"ecr:BatchGetImage\\"}]}"} | ecr AmazonEC2ContainerRegistry_V20150921.GetRepositoryPolicy {"repositoryName": "NAME"}
            AWS::DynamoDB::Table | "TableName": "NAME", "BillingMode": "PAY_PER_REQUEST", "AttributeDefinitions": [{"AttributeName": "k", "AttributeType": "S"}], "KeySchema": [{"AttributeName": "k", "KeyType": "HASH"}] | "ResourcePolicy": {"PolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Principal": {"AWS": "ACCOUNT"}, "Action": "dynamodb:GetItem", "Resource": "arn:aws:dynamodb:us-east-1:ACCOUNT:table/NAME"}]}} | dynamodb:DeleteResourcePolicy | dynamodb:UpdateTimeToLive | dynamodb DynamoDB_20120810.UpdateTimeToLive {"TableName": "NAME", "TimeToLiveSpecification": {"AttributeName": "outside", "Enabled": true}} | dynamodb DynamoDB_20120810.DescribeTimeToLive {"TableName": "NAME"}
            """)
    void theContinuedRollbackLeavesTheSettingsThatTheUpdateLeft(String type, String properties, String given,
                                                                String undo, String left, String setting, String read) {
        String before = named(properties);
        deploy("CreateStack", root, resource(type, before), "CREATE_COMPLETE");
        assertUndoRefused(caller(ALL, NO_TOPIC, statement("Deny", undo, "*")),
                resource(type, before + ", " + named(given)), undo);
        String physicalId = CfnRequests.physicalId(stack, "Resource", root.get("Authorization"));
        read(named(setting).replace("PHYSICAL", physicalId));
        String request = named(read).replace("PHYSICAL", physicalId);
        assertThat(read(request), containsString("outside"));

        continueRollback(caller(ALL, statement("Deny", left, "*")), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(read(request), containsString("outside"));
    }

    /** AWS's handler takes every tag of a log group that the template does not have, once an update changes them. */
    @Test
    void aTagGivenALogGroupOutsideTheStackIsTakenOnlyByWhoMay() {
        String target = "logs Logs_20140328.";
        String arn = named("{\"resourceArn\": \"arn:aws:logs:us-east-1:ACCOUNT:log-group:NAME\"");
        String template = resource("AWS::Logs::LogGroup", named("\"LogGroupName\": \"NAME\", ")
                + "\"Tags\": [{\"Key\": \"team\", \"Value\": \"%s\"}]");
        deploy("CreateStack", root, template.formatted("red"), "CREATE_COMPLETE");
        read(target + "TagResource " + arn + ", \"tags\": {\"owner\": \"outside\"}}");

        deploy("UpdateStack", caller(ALL, statement("Deny", "logs:UntagResource", "*")), template.formatted("blue"),
                "UPDATE_ROLLBACK_COMPLETE");

        assertThat(stackEvents(), containsString("is not authorized to perform: logs:UntagResource"));
        String list = target + "ListTagsForResource " + arn + "}";
        assertThat(read(list), allOf(containsString("outside"), word("red")));
        deploy("UpdateStack", caller(ALL, NO_TOPIC), failingAfter("Resource", template.formatted("blue")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(read(list), allOf(containsString("outside"), word("red")));
        deploy("UpdateStack", root, template.formatted("blue"), "UPDATE_COMPLETE");
        assertThat(read(list), allOf(not(containsString("outside")), containsString("blue")));
        deleteStack(root);
    }

    /** What was changed outside the stack since the skipped undo is left, as in any other update. */
    @Test
    void theUpdateAfterASkippedUndoLeavesTheNamespaceItsAdministrator() {
        String type = "AWS::RedshiftServerless::Namespace";
        String name = "\"NamespaceName\": \"" + stack + "\"";
        skipTheUndo(type, name, "\"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}]",
                "redshift-serverless:UntagResource");
        String namespace = "{\"namespaceName\": \"" + stack + "\"";
        answer("redshift-serverless", "RedshiftServerless.UpdateNamespace", namespace
                + ", \"adminUsername\": \"outside\", \"adminUserPassword\": \"Outside123\"}");
        assertThat(answer("redshift-serverless", "RedshiftServerless.GetNamespace", namespace + "}"),
                containsString("\"outside\""));

        deploy("UpdateStack", root, resource(type, name + ", \"LogExports\": [\"userlog\"]"), "UPDATE_COMPLETE");

        assertThat(answer("redshift-serverless", "RedshiftServerless.GetNamespace", namespace + "}"),
                allOf(containsString("\"outside\""), containsString("userlog")));
        deleteStack(root);
    }

    /**
     * Leaves the resource as an update made it whose caller may not undo it.
     *
     * @param undo the actions of which one is needed for the undo, with commas between them
     */
    private void skipTheUndo(String type, String properties, String given, String undo) {
        List<String> actions = List.of(undo.split(","));
        deploy("CreateStack", root, resource(type, properties), "CREATE_COMPLETE");
        assertUndoRefused(caller(ALL, NO_TOPIC, statement("Deny", actions, "*")),
                resource(type, properties + ", " + given), actions.getFirst());
        CfnStackWaits.continueUpdateRollback(stack, root.get("Authorization"), "Resource");
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));
    }

    private static final Set<String> JSON_1_0 = Set.of("dynamodb", "sqs", "states");

    /** @param request the service, the target and the body */
    private String answer(String... request) {
        return given().header("Authorization", auth(account, request[0])).header("X-Amz-Target", request[1])
                .contentType("application/x-amz-json-" + (JSON_1_0.contains(request[0]) ? "1.0" : "1.1"))
                .body(request[2]).post("/").asString();
    }

    /** The first declared rule replaces the default one, which the group asks for before it writes anything. */
    @Test
    void anUpdateOfASecurityGroupThatIsRefusedARuleIsRolledBackByWhoMayNotUndoIt() {
        String type = "AWS::EC2::SecurityGroup";
        String group = "\"GroupDescription\": \"" + suffix + "\"";
        String revoke = "ec2:RevokeSecurityGroupEgress";
        deploy("CreateStack", root, resource(type, group), "CREATE_COMPLETE");

        deploy("UpdateStack", caller(ALL, statement("Deny", "ec2:DeleteTags", "*"), statement("Deny", revoke, "*")),
                resource(type, group + ", \"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}], "
                        + "\"SecurityGroupEgress\": [{\"IpProtocol\": \"tcp\", \"FromPort\": 80, \"ToPort\": 80, "
                        + "\"CidrIp\": \"10.0.0.0/8\"}]"), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(stackEvents(), containsString(refusalOf(revoke)));
        assertThat(stackEvents(), not(containsString("ec2:DeleteTags")));
        deleteStack(root);
    }

    /** A new key of the stack's account. */
    private String key() {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1)) {
            return kms.createKey().keyMetadata().arn();
        }
    }

    private String encryption() {
        String bucket = "arn:aws:s3tables:us-east-1:" + account + ":bucket/" + stack;
        return given().header("Authorization", auth(account, "s3tables")).urlEncodingEnabled(false)
                .get("/buckets/" + URLEncoder.encode(bucket, StandardCharsets.UTF_8) + "/encryption").then()
                .statusCode(200).extract().path("encryptionConfiguration.sseAlgorithm");
    }

    /** The request that updates the template gives its policy back, so the action for that alone is not enough. */
    @Test
    void thePolicyOfARepositoryCreationTemplateIsPutBackOnlyByWhoMayChangeTheTemplate() {
        String type = "AWS::ECR::RepositoryCreationTemplate";
        String set = "ecr:SetRepositoryPolicy";
        String update = "ecr:UpdateRepositoryCreationTemplate";
        String without = "\"Prefix\": \"" + stack + "\", \"AppliedFor\": [\"REPLICATION\"]";
        String with = without + """
                , "RepositoryPolicy": "{\\"Version\\": \\"2012-10-17\\", \\"Statement\\": [{\\"Effect\\": \\"Allow\\", \
                \\"Principal\\": \\"*\\", \\"Action\\": \\"ecr:BatchGetImage\\"}]}\"""";
        deploy("CreateStack", root, resource(type, with), "CREATE_COMPLETE");

        assertUndoRefused(caller(ALL, NO_TOPIC, statement("Deny", set, "*")), resource(type, without), set);
        continueRollback(caller(ALL, statement("Deny", update, "*")), "UPDATE_ROLLBACK_FAILED");
        assertThat(stackEvents(), containsString(refusalOf(update)));
        continueRollback(root, "UPDATE_ROLLBACK_COMPLETE");
        deleteStack(root);
    }

    @Test
    void theLockOfAVaultIsPutBackOnlyByWhoMay() {
        String vault = "\"BackupVaultName\": \"" + stack + "\"";
        assertUndoneOnlyByWhoMay("backup:PutBackupVaultLockConfiguration", "backup:DeleteBackupVaultLockConfiguration",
                resource("AWS::Backup::BackupVault", vault), resource("AWS::Backup::BackupVault", vault
                        + ", \"LockConfiguration\": {\"MinRetentionDays\": 7}"));
    }

    @Test
    void theNotificationsOfAVaultArePutBackOnlyByWhoMay() {
        String vault = "\"BackupVaultName\": \"" + stack + "\"";
        assertUndoneOnlyByWhoMay("backup:PutBackupVaultNotifications", "backup:DeleteBackupVaultNotifications",
                resource("AWS::Backup::BackupVault", vault), resource("AWS::Backup::BackupVault", vault
                        + ", \"Notifications\": {\"SNSTopicArn\": \"arn:aws:sns:us-east-1:" + account
                        + ":jobs\", \"BackupVaultEvents\": [\"BACKUP_JOB_COMPLETED\"]}"));
    }

    /** The policy says who may use the domain, and stays until someone continues the rollback who may change it. */
    @Test
    void theAccessPolicyThatADomainGotIsTakenAwayOnlyByWhoMay() {
        String type = "AWS::OpenSearchService::Domain";
        String name = "\"DomainName\": \"undo-" + suffix + "\"";
        String with = resource(type, name + """
                , "Tags": [{"Key": "team", "Value": "red"}], "AccessPolicies": {"Version": "2012-10-17", "Statement": [
                  {"Effect": "Allow", "Principal": {"AWS": "*"}, "Action": "es:ESHttpGet", "Resource": "*"}]}""");
        deploy("CreateStack", root, resource(type, name), "CREATE_COMPLETE");
        assertNull(accessPolicy());

        String untag = "es:RemoveTags";
        assertUndoRefused(caller(ALL, NO_TOPIC, statement("Deny", untag, "*")), with, untag);
        assertThat(accessPolicy(), containsString("es:ESHttpGet"));
        String update = "es:UpdateDomainConfig";
        continueRollback(caller(ALL, statement("Deny", update, "*")), "UPDATE_ROLLBACK_FAILED");
        assertThat(stackEvents(), containsString(refusalOf(update)));
        assertThat(accessPolicy(), containsString("es:ESHttpGet"));

        continueRollback(caller(ALL, statement("Deny", "es:AddTags", "*")), "UPDATE_ROLLBACK_COMPLETE");
        assertNull(accessPolicy());
        deleteStack(root);
    }

    private String accessPolicy() {
        return given().header("Authorization", auth(account, "es")).get("/2021-01-01/opensearch/domain/undo-" + suffix)
                .then().statusCode(200).extract().path("DomainStatus.AccessPolicies");
    }

    private void assertUndoneOnlyByWhoMay(String give, String take, String without, String with) {
        deploy("CreateStack", root, without, "CREATE_COMPLETE");
        assertUndoRefused(caller(ALL, NO_TOPIC, statement("Deny", take, "*")), with, take);
        continueRollback(caller(ALL, statement("Deny", give, "*")), "UPDATE_ROLLBACK_COMPLETE");

        deploy("UpdateStack", root, with, "UPDATE_COMPLETE");
        assertUndoRefused(caller(ALL, NO_TOPIC, statement("Deny", give, "*")), without, give);
        continueRollback(caller(ALL, statement("Deny", take, "*")), "UPDATE_ROLLBACK_COMPLETE");
        deleteStack(root);
    }
}
