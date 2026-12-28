package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.StepFunctionsTestClient;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.ExportDescription;
import software.amazon.awssdk.services.dynamodb.model.ExportStatus;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.S3SseAlgorithm;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.StepFunctionsTestClient.STATES_TRUST;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * ExportTableToPointInTime writes the bucket with its caller's permissions, the three actions the developer guide
 * names, decided together with the bucket's own policy. A refusal is the export's failure.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class DynamoDbExportIamIntegrationTest extends DynamoDbS3IamTestSupport {

    private static final List<String> ACTIONS =
            List.of("s3:PutObject", "s3:AbortMultipartUpload", "s3:PutObjectAcl");
    private static final String WRITE = "{\"Effect\":\"Allow\",\"Action\":[\"s3:PutObject\","
            + "\"s3:AbortMultipartUpload\",\"s3:PutObjectAcl\"],\"Resource\":\"*\"}";

    private String table;
    private String tableArn;

    @BeforeEach
    void createTable() {
        table = "export-" + suffix();
        tableArn = "arn:aws:dynamodb:" + REGION.id() + ":" + ACCOUNT + ":table/" + table;
        dynamoDb(root(ACCOUNT), db -> {
            db.createTable(r -> r.tableName(table).billingMode(BillingMode.PAY_PER_REQUEST)
                    .keySchema(k -> k.attributeName("pk").keyType(KeyType.HASH))
                    .attributeDefinitions(a -> a.attributeName("pk").attributeType(ScalarAttributeType.S)));
            cleanup.register(() -> dynamoDb(root(ACCOUNT), root -> root.deleteTable(r -> r.tableName(table))));
            db.updateContinuousBackups(r -> r.tableName(table)
                    .pointInTimeRecoverySpecification(p -> p.pointInTimeRecoveryEnabled(true)));
            return db.putItem(r -> r.tableName(table).item(Map.of("pk", AttributeValue.fromS("1"))));
        });
    }

    @Test
    void aCallerWhoMayWriteTheBucketExportsToIt() {
        assertExported(user(DYNAMODB, WRITE), emptyBucket(ACCOUNT), null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"s3:PutObject", "s3:AbortMultipartUpload", "s3:PutObjectAcl"})
    void aCallerWithoutOneOfTheActionsWritesNothing(String missing) {
        String others = ACTIONS.stream().filter(action -> !action.equals(missing))
                .map(action -> statement("Allow", action, "*")).collect(Collectors.joining(","));
        assertNothingWritten(user(DYNAMODB, others), emptyBucket(ACCOUNT), null, missing + " on resource");
    }

    @Test
    void anExportEndsAtTheFirstObjectTheCallerMayNotWrite() {
        String bucket = emptyBucket(ACCOUNT);
        AwsCredentials caller = user(DYNAMODB, WRITE,
                statement("Deny", "s3:PutObject", object(bucket, "out/AWSDynamoDB/*/data/*")));

        assertRefused(export(caller, bucket, null), "s3:PutObject on resource");

        List<String> written = keys(ACCOUNT, bucket);
        assertEquals(1, written.size(), written.toString());
        assertThat(written.getFirst(), containsString("_started"));
    }

    @Test
    void theBucketsPolicyGrantsAndDenies() {
        AwsCredentials stranger = user(DYNAMODB);
        String granted = emptyBucket(ACCOUNT);
        bucketPolicy(ACCOUNT, granted, grants(stranger, granted));
        assertExported(stranger, granted, null);

        AwsCredentials writer = user(DYNAMODB, WRITE);
        String denied = emptyBucket(ACCOUNT);
        bucketPolicy(ACCOUNT, denied, grant(writer, "Deny", "s3:PutObject", denied));
        assertNothingWritten(writer, denied, null, "s3:PutObject on resource");
    }

    @Test
    void anotherAccountsBucketNeedsBothPoliciesAndItsOwnersName() {
        AwsCredentials caller = user(DYNAMODB, WRITE);
        String bucket = emptyBucket(OTHER_ACCOUNT);
        assertRefused(export(caller, bucket, OTHER_ACCOUNT), "");
        assertEquals(List.of(), keys(OTHER_ACCOUNT, bucket));

        AwsCredentials stranger = user(DYNAMODB);
        bucketPolicy(OTHER_ACCOUNT, bucket, grants(caller, bucket), grants(stranger, bucket));
        assertRefused(export(stranger, bucket, OTHER_ACCOUNT), "");
        // "S3BucketOwner is a required parameter when exporting to a S3 bucket in another account."
        assertRefused(export(caller, bucket, null), "");
        assertEquals(List.of(), keys(OTHER_ACCOUNT, bucket));
        assertNothingWritten(caller, emptyBucket(ACCOUNT), OTHER_ACCOUNT, "");

        assertEquals(ExportStatus.COMPLETED, export(caller, bucket, OTHER_ACCOUNT).exportStatus());
    }

    @Test
    void theBucketsKeyIsUsedByTheCaller() {
        String bucket = emptyBucket(ACCOUNT);
        String key = kmsKey();
        encryptByDefault(bucket, key);

        assertNothingWritten(user(DYNAMODB, WRITE), bucket, null, "kms:GenerateDataKey");
        assertExported(user(DYNAMODB, WRITE, statement("Allow", "kms:GenerateDataKey", key),
                statement("Allow", "kms:Decrypt", key)), bucket, null);
    }

    @Test
    void theEncryptionTheRequestNamesComesBeforeTheBuckets() {
        String key = kmsKey();
        String plain = emptyBucket(ACCOUNT);
        AwsCredentials writer = user(DYNAMODB, WRITE);
        assertRefused(export(writer, plain, null, S3SseAlgorithm.KMS, key), "kms:GenerateDataKey");
        assertEquals(List.of(), keys(ACCOUNT, plain));

        AwsCredentials keyUser = user(DYNAMODB, WRITE, statement("Allow", "kms:GenerateDataKey", key),
                statement("Allow", "kms:Decrypt", key));
        assertEquals(ExportStatus.COMPLETED, export(keyUser, plain, null, S3SseAlgorithm.KMS, key).exportStatus());
        assertEquals(Set.of("aws:kms " + key), encryption(plain));

        String encrypted = emptyBucket(ACCOUNT);
        encryptByDefault(encrypted, key);
        assertEquals(ExportStatus.COMPLETED,
                export(writer, encrypted, null, S3SseAlgorithm.AES256, null).exportStatus());
        assertEquals(Set.of("AES256 null"), encryption(encrypted));
    }

    @Test
    void aBucketPolicyCanAskForTheEncryption() {
        String bucket = emptyBucket(ACCOUNT);
        String key = kmsKey();
        AwsCredentials caller = user(DYNAMODB, WRITE, statement("Allow", "kms:GenerateDataKey", key),
                statement("Allow", "kms:Decrypt", key));
        bucketPolicy(ACCOUNT, bucket, requires(bucket, "s3:x-amz-server-side-encryption", "aws:kms"),
                requires(bucket, "s3:x-amz-server-side-encryption-aws-kms-key-id", key));

        assertNothingWritten(caller, bucket, null, "s3:PutObject on resource");
        assertRefused(export(caller, bucket, null, S3SseAlgorithm.AES256, null), "s3:PutObject on resource");
        assertEquals(List.of(), keys(ACCOUNT, bucket));
        ExportDescription done = export(caller, bucket, null, S3SseAlgorithm.KMS, key);
        assertEquals(ExportStatus.COMPLETED, done.exportStatus(), done.failureMessage());
    }

    private Set<String> encryption(String bucket) {
        return s3(ACCOUNT, s3 -> keys(ACCOUNT, bucket).stream()
                .map(key -> s3.headObject(r -> r.bucket(bucket).key(key)))
                .map(head -> head.serverSideEncryptionAsString() + " " + head.ssekmsKeyId())
                .collect(Collectors.toSet()));
    }

    private void encryptByDefault(String bucket, String key) {
        s3(ACCOUNT, s3 -> s3.putBucketEncryption(r -> r.bucket(bucket).serverSideEncryptionConfiguration(
                c -> c.rules(rule -> rule.applyServerSideEncryptionByDefault(
                        d -> d.sseAlgorithm(ServerSideEncryption.AWS_KMS).kmsMasterKeyID(key))))));
    }

    @Test
    void aStateMachinesRoleNeedsTheBucketToo() throws Exception {
        StepFunctionsTestClient states = new StepFunctionsTestClient(endpoint.getPort(), cleanup);
        String bucket = emptyBucket(ACCOUNT);
        // An export asks for each S3 action of its guide's page, in the page's order.
        assertRefused(exportedBy(states, policy(DYNAMODB), bucket), "s3:AbortMultipartUpload on resource");
        assertEquals(List.of(), keys(ACCOUNT, bucket));

        ExportDescription exported = exportedBy(states, policy(DYNAMODB, WRITE), bucket);
        assertEquals(ExportStatus.COMPLETED, exported.exportStatus(), exported.failureMessage());
    }

    /** The finished export a state machine starts with a role of {@code policy}. */
    private ExportDescription exportedBy(StepFunctionsTestClient states, String policy, String bucket) throws Exception {
        String role = states.role(ACCOUNT, "export-task-", STATES_TRUST, policy);
        String machine = states.machine(ACCOUNT, "export-", Map.of("Type", "Task", "Resource",
                "arn:aws:states:::aws-sdk:dynamodb:exportTableToPointInTime", "Parameters",
                Map.of("TableArn", tableArn, "S3Bucket", bucket),
                "OutputPath", "$.ExportDescription.ExportArn", "End", true), role);
        Response execution = states.terminal(ACCOUNT, states.start(ACCOUNT, machine, "{}"), 20);
        assertEquals("SUCCEEDED", execution.jsonPath().getString("status"), execution.asString());
        return awaitDone(execution.jsonPath().getString("output").replace("\"", ""));
    }

    private void assertExported(AwsCredentials caller, String bucket, String owner) {
        ExportDescription done = export(caller, bucket, owner);
        assertEquals(ExportStatus.COMPLETED, done.exportStatus(), done.failureMessage());
        assertEquals(1, done.itemCount());
    }

    private void assertNothingWritten(AwsCredentials caller, String bucket, String owner, String message) {
        assertRefused(export(caller, bucket, owner), message);
        assertEquals(List.of(), keys(ACCOUNT, bucket));
    }

    private static void assertRefused(ExportDescription done, String message) {
        assertEquals(ExportStatus.FAILED, done.exportStatus());
        assertEquals("S3AccessDenied", done.failureCode());
        assertThat(done.failureMessage(), containsString(message));
    }

    private ExportDescription export(AwsCredentials caller, String bucket, String owner) {
        return export(caller, bucket, owner, null, null);
    }

    private ExportDescription export(AwsCredentials caller, String bucket, String owner, S3SseAlgorithm algorithm,
                                     String key) {
        return awaitDone(dynamoDb(caller, db -> db.exportTableToPointInTime(r -> r.tableArn(tableArn).s3Bucket(bucket)
                .s3Prefix("out").s3BucketOwner(owner).s3SseAlgorithm(algorithm).s3SseKmsKeyId(key)))
                .exportDescription().exportArn());
    }

    private ExportDescription awaitDone(String arn) {
        return await().atMost(Duration.ofSeconds(20)).until(
                () -> dynamoDb(root(ACCOUNT), db -> db.describeExport(r -> r.exportArn(arn)).exportDescription()),
                description -> description.exportStatus() != ExportStatus.IN_PROGRESS);
    }

    private String grants(AwsCredentials caller, String bucket) {
        return ACTIONS.stream().map(action -> grant(caller, "Allow", action, bucket)).collect(Collectors.joining(","));
    }
}
