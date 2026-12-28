package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The rollback of an update makes the opposite requests, so it needs the right to those and not to the update's. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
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
        EnforcementFixtures.createRole(cleanup, port(), account, "/", "AWSCloudFormationStackSetExecutionRole",
                policyOf(ALL));
        assertUndoneOnlyByWhoMay("cloudformation:CreateStackInstances", "cloudformation:DeleteStackInstances",
                stackSet("[\"us-east-1\"]"), stackSet("[\"us-east-1\", \"eu-west-1\"]"));
    }

    private String stackSet(String regions) {
        return resource("AWS::CloudFormation::StackSet", """
                "StackSetName": "set-%s", "PermissionModel": "SELF_MANAGED",
                "TemplateBody": "{\\"Resources\\": {\\"Made\\": {\\"Type\\": \\"AWS::SQS::Queue\\"}}}",
                "StackInstancesGroup": [{"DeploymentTargets": {"Accounts": ["%s"]}, "Regions": %s}]"""
                .formatted(suffix, account, regions));
    }

    /** Another caller may continue the rollback, who needs the action of CUR that an export of its table takes too. */
    @Test
    void aDataExportIsPutBackOnlyByWhoMay() {
        String put = "cur:PutReportDefinition";
        String tag = "bcm-data-exports:TagResource";
        deploy("CreateStack", root, export("a", ", \"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}]"),
                "CREATE_COMPLETE");
        assertUndoRefused(caller(ALL, NO_TOPIC, statement("Deny", tag, "*")), export("b", ""), tag);

        continueRollback(caller(ALL, statement("Deny", put, "*")), "UPDATE_ROLLBACK_FAILED");
        continueRollback(root, "UPDATE_ROLLBACK_COMPLETE");
        deleteStack(root);
    }

    private String export(String description, String more) {
        return resource("AWS::BCMDataExports::Export", """
                "Export": {"Name": "%s", "Description": "%s",
                  "DataQuery": {"QueryStatement": "SELECT line_item_usage_amount FROM COST_AND_USAGE_REPORT"},
                  "RefreshCadence": {"Frequency": "SYNCHRONOUS"}, "DestinationConfigurations": {"S3Destination": {
                    "S3Bucket": "reports", "S3Prefix": "p", "S3Region": "us-east-1", "S3OutputConfigurations": {
                      "Compression": "PARQUET", "Format": "PARQUET", "OutputType": "CUSTOM",
                      "Overwrite": "OVERWRITE_REPORT"}}}}%s""".formatted(stack, description, more));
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
            codeartifact:PutDomainPermissionsPolicy | codeartifact:DeleteDomainPermissionsPolicy | AWS::CodeArtifact::Domain | "DomainName": "removals" | "PermissionsPolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Principal": "*", "Action": "codeartifact:DescribeDomain", "Resource": "*"}]}
            """)
    void aPropertyIsTakenAwayOnlyByWhoMay(String give, String take, String type, String kept, String removed) {
        String without = resource(type, kept);
        String with = resource(type, kept + ", " + removed);
        deploy("CreateStack", root, with, "CREATE_COMPLETE");
        deploy("UpdateStack", caller(ALL, statement("Deny", take, "*")), without, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + take));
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
        assertThat(stackEvents(), containsString("is not authorized to perform: " + describe));
        // Another resource fails before the key's turn.
        deploy("UpdateStack", caller(ALL, NO_TOPIC, statement("Deny", enable, "*")), disabled.replace(
                "\"Resources\":{\"Resource\":{", "\"Resources\":{\"Before\":{\"Type\":\"AWS::SNS::Topic\"},"
                        + "\"Resource\":{\"DependsOn\":\"Before\","), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(stackEvents(), containsString("is not authorized to perform: sns:CreateTopic"));
        assertThat(stackEvents(), not(containsString("is not authorized to perform: " + enable)));
        deleteStack(root);
    }

    /** The storage class is refused after the encryption is written, which the update of the bucket then undoes. */
    @Test
    void anUpdateThatFailsHalfWayIsUndoneOnlyByWhoMay() {
        String type = "AWS::S3Tables::TableBucket";
        String take = "s3tables:DeleteTableBucketEncryption";
        String name = "\"TableBucketName\": \"" + stack + "\"";
        String halfWay = resource(type, name + ", \"EncryptionConfiguration\": {\"SSEAlgorithm\": \"aws:kms\", "
                + "\"KMSKeyArn\": \"arn:aws:kms:us-east-1:" + account + ":key/1234abcd-12ab-34cd-56ef-1234567890ab\"}, "
                + "\"StorageClassConfiguration\": {\"StorageClass\": \"NONE\"}");
        Map<String, String> mayNot = caller(ALL, statement("Deny", take, "*"));
        deploy("CreateStack", root, resource(type, name), "CREATE_COMPLETE");

        deploy("UpdateStack", mayNot, halfWay, "UPDATE_ROLLBACK_FAILED");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + take));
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
        assertThat(stackEvents(), containsString("is not authorized to perform: " + delete));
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
        assertThat(stackEvents(), containsString("is not authorized to perform: " + take));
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
                + "\"KMSKeyArn\": \"arn:aws:kms:us-east-1:" + account + ":key/1234abcd-12ab-34cd-56ef-1234567890ab\"}, "
                + "\"StorageClassConfiguration\": {\"StorageClass\": \"NONE\"}"), "UPDATE_FAILED");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + take));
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
                + "\"KMSKeyArn\": \"arn:aws:kms:us-east-1:" + account + ":key/1234abcd-12ab-34cd-56ef-1234567890ab\"}");
        Map<String, String> mayNot = caller(ALL, statement("Deny", give, "*"));
        deploy("CreateStack", root, encrypted, "CREATE_COMPLETE");

        updateWithoutRollback(mayNot, resource(type, name
                + ", \"StorageClassConfiguration\": {\"StorageClass\": \"NONE\"}"), "UPDATE_FAILED");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + give));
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
        assertThat(stackEvents(), containsString("is not authorized to perform: " + action));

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
        String refused = "is not authorized to perform: ";
        assertThat(stackEvents(), containsString(refused + "sqs:UntagQueue"));
        int refusals = stackEvents().split(refused + action, -1).length;

        updateWithoutRollback(caller(ALL, statement("Deny", action, "*")), before, "UPDATE_FAILED");
        assertThat(stackEvents().split(refused + action, -1).length, greaterThan(refusals));

        updateWithoutRollback(root, before, "UPDATE_COMPLETE");
        deleteStack(root);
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

    /** The first declared rule replaces the default one, which the group asks for before it writes anything. */
    /** Its rollback has nothing to undo, and not the update before it, whose undo was refused and skipped. */
    @ParameterizedTest
    @ValueSource(strings = {"team", "aws:team"})
    void anUpdateRefusedBeforeItWritesUndoesNothingOfTheOneBefore(String tag) {
        String name = "\"RepositoryName\": \"" + stack + "\"";
        String repository = resource("AWS::ECR::Repository", name);
        String keep = statement("Deny", "ecr:DeleteRepositoryPolicy", "*");
        deploy("CreateStack", root, repository, "CREATE_COMPLETE");
        assertUndoRefused(caller(ALL, NO_TOPIC, keep), resource("AWS::ECR::Repository", name + """
                , "RepositoryPolicyText": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                    "Principal": "*", "Action": "ecr:BatchGetImage"}]}"""), "ecr:DeleteRepositoryPolicy");
        CfnStackWaits.continueUpdateRollback(stack, root.get("Authorization"), "Resource");
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));
        String left = repositoryPolicy();

        deploy("UpdateStack", caller(ALL, keep, statement("Deny", "ecr:TagResource", "*")),
                resource("AWS::ECR::Repository", name + ", \"Tags\": [{\"Key\": \"" + tag
                        + "\", \"Value\": \"red\"}]"), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(left, repositoryPolicy());
    }

    private String repositoryPolicy() {
        return given().header("Authorization", auth(account, "ecr"))
                .header("X-Amz-Target", "AmazonEC2ContainerRegistry_V20150921.GetRepositoryPolicy")
                .contentType("application/x-amz-json-1.1").body("{\"repositoryName\": \"" + stack + "\"}")
                .post("/").then().statusCode(200).extract().path("policyText");
    }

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

        assertThat(stackEvents(), containsString("is not authorized to perform: " + revoke));
        assertThat(stackEvents(), not(containsString("ec2:DeleteTags")));
        deleteStack(root);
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
        assertThat(stackEvents(), containsString("is not authorized to perform: " + update));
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
        assertThat(stackEvents(), containsString("is not authorized to perform: " + update));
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
