package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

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
