package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;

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
