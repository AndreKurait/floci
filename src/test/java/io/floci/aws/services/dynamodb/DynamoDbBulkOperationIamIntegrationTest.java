package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.StepFunctionsTestClient;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.BulkOperationDescription;
import software.amazon.awssdk.services.dynamodb.model.BulkOperationInputFormat;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.OutputTypeEnum;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.StepFunctionsTestClient.STATES_TRUST;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * StartBulkPutItems reads its input and writes its output "with the credentials of the IAM principal that calls" it,
 * whose policies and the bucket's own decide together. A refusal is the operation's failure.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class DynamoDbBulkOperationIamIntegrationTest extends DynamoDbS3IamTestSupport {

    private static final List<String> ACTIONS =
            List.of("s3:ListBucket", "s3:GetObject", "s3:PutObject", "s3:AbortMultipartUpload");
    private static final String S3 = allow(ACTIONS);

    private String table;

    @BeforeEach
    void createTable() {
        table = "bulk-" + suffix();
        dynamoDb(root(ACCOUNT), db -> db.createTable(r -> r.tableName(table).billingMode(BillingMode.PAY_PER_REQUEST)
                .keySchema(k -> k.attributeName("pk").keyType(KeyType.HASH))
                .attributeDefinitions(a -> a.attributeName("pk").attributeType(ScalarAttributeType.S))));
        cleanup.register(() -> dynamoDb(root(ACCOUNT), db -> db.deleteTable(r -> r.tableName(table))));
    }

    @Test
    void aCallerWithTheS3PermissionsLoadsTheTable() {
        String output = emptyBucket(ACCOUNT);
        assertLoaded(load(user(DYNAMODB, S3), input(ACCOUNT), null, output, null));
        assertEquals(1, keys(ACCOUNT, output).size());
    }

    @ParameterizedTest
    @CsvSource({"s3:ListBucket,0", "s3:GetObject,0", "s3:PutObject,1", "s3:AbortMultipartUpload,1"})
    void aCallerWithoutOneOfTheActionsFails(String missing, int loaded) {
        List<String> others = new ArrayList<>(ACTIONS);
        others.remove(missing);
        String output = emptyBucket(ACCOUNT);

        assertRefused(load(user(DYNAMODB, allow(others)), input(ACCOUNT), null, output, null), missing + " on resource");

        assertEquals(loaded, items());
        assertEquals(List.of(), keys(ACCOUNT, output));
    }

    @Test
    void theBucketsPoliciesGrantAndDeny() {
        AwsCredentials stranger = user(DYNAMODB);
        String input = input(ACCOUNT);
        String output = emptyBucket(ACCOUNT);
        bucketPolicy(ACCOUNT, input, reads(stranger, input));
        bucketPolicy(ACCOUNT, output, writes(stranger, output));
        assertLoaded(load(stranger, input, null, output, null));

        AwsCredentials caller = user(DYNAMODB, S3);
        bucketPolicy(ACCOUNT, input, grant(caller, "Deny", "s3:GetObject", input));
        assertRefused(load(caller, input, null, output, null), "s3:GetObject on resource");
    }

    @Test
    void anotherAccountsBucketsNeedBothPoliciesAndTheirOwnersName() {
        AwsCredentials caller = user(DYNAMODB, S3);
        String input = input(OTHER_ACCOUNT);
        String output = emptyBucket(OTHER_ACCOUNT);
        assertRefused(load(caller, input, OTHER_ACCOUNT, output, OTHER_ACCOUNT), "");
        bucketPolicy(OTHER_ACCOUNT, input, reads(caller, input));
        assertRefused(load(caller, input, null, output, OTHER_ACCOUNT), "");
        assertEquals(0, items());
        assertRefused(load(caller, input, OTHER_ACCOUNT, output, OTHER_ACCOUNT), "Manifest is not available.");
        bucketPolicy(OTHER_ACCOUNT, output, writes(caller, output));
        assertRefused(load(caller, input, OTHER_ACCOUNT, output, null), "Manifest is not available.");
        assertEquals(List.of(), keys(OTHER_ACCOUNT, output));

        assertLoaded(load(caller, input, OTHER_ACCOUNT, output, OTHER_ACCOUNT));
        assertEquals(1, keys(OTHER_ACCOUNT, output).size());
    }

    @Test
    void theOutputBucketsKeyIsUsedByTheCaller() {
        String output = emptyBucket(ACCOUNT);
        String key = kmsKey();
        s3(ACCOUNT, s3 -> s3.putBucketEncryption(r -> r.bucket(output).serverSideEncryptionConfiguration(
                c -> c.rules(rule -> rule.applyServerSideEncryptionByDefault(
                        d -> d.sseAlgorithm(ServerSideEncryption.AWS_KMS).kmsMasterKeyID(key))))));
        String input = input(ACCOUNT);

        assertRefused(load(user(DYNAMODB, S3), input, null, output, null), "kms:GenerateDataKey");
        assertLoaded(load(user(DYNAMODB, S3, statement("Allow", "kms:GenerateDataKey", key)), input, null, output, null));
    }

    @Test
    void aStateMachinesRoleNeedsTheBucketsToo() throws Exception {
        StepFunctionsTestClient states = new StepFunctionsTestClient(endpoint.getPort(), cleanup);
        assertRefused(loadedBy(states, policy(DYNAMODB, statement("Allow", "s3:ListBucket", "*"))),
                "s3:GetObject on resource");
        assertLoaded(loadedBy(states, policy(DYNAMODB, S3)));
    }

    /** The finished operation a state machine starts with a role of {@code policy}. */
    private BulkOperationDescription loadedBy(StepFunctionsTestClient states, String policy) throws Exception {
        String role = states.role(ACCOUNT, "bulk-task-", STATES_TRUST, policy);
        String machine = states.machine(ACCOUNT, "bulk-", Map.of("Type", "Task", "Resource",
                "arn:aws:states:::aws-sdk:dynamodb:startBulkPutItems", "Parameters", Map.of("TableName", table,
                        "InputS3Configuration", Map.of("S3Bucket", input(ACCOUNT), "InputFormat", "DYNAMODB_JSON"),
                        "OutputS3Configuration", Map.of("S3Bucket", emptyBucket(ACCOUNT), "OutputType",
                                List.of("ERROR"))),
                "OutputPath", "$.BulkOperationDescription.BulkOperationArn", "End", true), role);
        Response execution = states.terminal(ACCOUNT, states.start(ACCOUNT, machine, "{}"), 20);
        assertEquals("SUCCEEDED", execution.jsonPath().getString("status"), execution.asString());
        return awaitDone(execution.jsonPath().getString("output").replace("\"", ""));
    }

    private void assertLoaded(BulkOperationDescription done) {
        assertEquals("COMPLETED", done.bulkOperationStatusAsString(), done.failureMessage());
        assertEquals(1, items());
    }

    private static void assertRefused(BulkOperationDescription done, String message) {
        assertEquals("FAILED", done.bulkOperationStatusAsString());
        assertEquals("S3AccessDenied", done.failureCode());
        assertThat(done.failureMessage(), containsString(message));
    }

    private BulkOperationDescription load(AwsCredentials caller, String input, String inputOwner, String output,
                                          String outputOwner) {
        return awaitDone(dynamoDb(caller, db -> db.startBulkPutItems(r -> r.tableName(table)
                .inputS3Configuration(c -> c.s3Bucket(input).s3BucketOwner(inputOwner)
                        .inputFormat(BulkOperationInputFormat.DYNAMODB_JSON))
                .outputS3Configuration(c -> c.s3Bucket(output).s3BucketOwner(outputOwner)
                        .outputType(OutputTypeEnum.ERROR))))
                .bulkOperationDescription().bulkOperationArn());
    }

    private BulkOperationDescription awaitDone(String arn) {
        return await().atMost(Duration.ofSeconds(20)).until(
                () -> dynamoDb(root(ACCOUNT), db -> db.describeBulkOperation(r -> r.bulkOperationArn(arn))
                        .bulkOperationDescription()),
                description -> !"IN_PROGRESS".equals(description.bulkOperationStatusAsString()));
    }

    private int items() {
        return dynamoDb(root(ACCOUNT), db -> db.scan(r -> r.tableName(table))).count();
    }

    /** A bucket of {@code account} with one record. */
    private String input(String account) {
        String bucket = emptyBucket(account);
        s3(account, s3 -> s3.putObject(r -> r.bucket(bucket).key("data.json"),
                RequestBody.fromString("{\"Item\":{\"pk\":{\"S\":\"1\"}}}\n")));
        return bucket;
    }

    private String reads(AwsCredentials caller, String bucket) {
        return grant(caller, "Allow", "s3:ListBucket", bucket) + "," + grant(caller, "Allow", "s3:GetObject", bucket);
    }

    private String writes(AwsCredentials caller, String bucket) {
        return grant(caller, "Allow", "s3:PutObject", bucket) + ","
                + grant(caller, "Allow", "s3:AbortMultipartUpload", bucket);
    }

    private static String allow(List<String> actions) {
        return "{\"Effect\":\"Allow\",\"Action\":[\"" + String.join("\",\"", actions) + "\"],\"Resource\":\"*\"}";
    }
}
