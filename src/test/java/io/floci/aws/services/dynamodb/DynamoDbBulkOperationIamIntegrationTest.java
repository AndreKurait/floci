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
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.OutputS3Configuration;
import software.amazon.awssdk.services.dynamodb.model.OutputTypeEnum;
import software.amazon.awssdk.services.dynamodb.model.S3SseAlgorithm;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.StepFunctionsTestClient.STATES_TRUST;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
    private static final String OPERATIONS = "arn:aws:dynamodb:" + REGION + ":" + ACCOUNT + ":bulk-operation/*";
    private static final String START = statement("Allow", "dynamodb:StartBulkOperation", OPERATIONS);

    private String table;

    @BeforeEach
    void createTable() {
        table = "bulk-" + suffix();
        dynamoDb(root(ACCOUNT), db -> db.createTable(r -> r.tableName(table).billingMode(BillingMode.PAY_PER_REQUEST)
                .keySchema(k -> k.attributeName("pk").keyType(KeyType.HASH))
                .attributeDefinitions(a -> a.attributeName("pk").attributeType(ScalarAttributeType.S))));
        cleanup.register(() -> dynamoDb(root(ACCOUNT), db -> db.deleteTable(r -> r.tableName(table))));
    }

    /**
     * The policy of the guide: StartBulkOperation "on bulk-operation/*", BulkPutItems on "the target table" and the S3
     * actions (https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/BulkPutItems.Considerations.html).
     */
    @Test
    void aCallerWithTheGuidesPolicyLoadsTheTable() {
        String output = emptyBucket(ACCOUNT);
        assertLoaded(load(user(START, putItems(), S3), input(ACCOUNT), null, output, null));
        assertEquals(1, keys(ACCOUNT, output).size());
    }

    @Test
    void aCallerWithoutBothActionsStartsNoOperation() {
        String start = "dynamodb:StartBulkOperation on resource: " + OPERATIONS;
        String write = "dynamodb:BulkPutItems on resource: " + tableArn();
        assertNotStarted(user(putItems(), S3), start);
        assertNotStarted(user(putItems(), statement("Allow", "dynamodb:StartBulkOperation", tableArn()), S3), start);
        assertNotStarted(user(START, S3), write);
        assertNotStarted(user(START, statement("Allow", "dynamodb:BulkPutItems", tableArn() + "-other"), S3), write);
        assertNotStarted(user(statement("Allow", "dynamodb:StartBulkPutItems", "*"), S3), "dynamodb:");
    }

    /** "The start call also evaluates the target table's tags and resource-based policy." */
    @Test
    void theTablesTagsAndPolicyDecideTheStart() {
        String tagged = "{\"Effect\":\"Allow\",\"Action\":\"dynamodb:BulkPutItems\",\"Resource\":\"*\",\"Condition\":"
                + "{\"StringEquals\":{\"aws:ResourceTag/team\":\"blue\"}}}";
        String write = "dynamodb:BulkPutItems on resource: " + tableArn();
        AwsCredentials byTag = user(START, tagged, S3);
        assertNotStarted(byTag, write);
        dynamoDb(root(ACCOUNT), db -> db.tagResource(r -> r.resourceArn(tableArn())
                .tags(t -> t.key("team").value("blue"))));
        assertLoaded(load(byTag, input(ACCOUNT), null, emptyBucket(ACCOUNT), null));

        AwsCredentials byPolicy = user(START, S3);
        tablePolicy(byPolicy, "Allow");
        assertLoaded(load(byPolicy, input(ACCOUNT), null, emptyBucket(ACCOUNT), null));
        tablePolicy(byTag, "Deny");
        assertNotStarted(byTag, write);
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

        assertRefused(load(user(DYNAMODB, S3), input, null, output, null), "KmsAccessDeniedException",
                "kms:GenerateDataKey");
        assertLoaded(load(user(DYNAMODB, S3, statement("Allow", "kms:GenerateDataKey", key)), input, null, output, null));
    }

    @Test
    void aBucketPolicyCanAskForTheOutputsEncryption() {
        String output = emptyBucket(ACCOUNT);
        String input = input(ACCOUNT);
        AwsCredentials caller = user(DYNAMODB, S3, statement("Allow", "kms:GenerateDataKey", "*"));
        bucketPolicy(ACCOUNT, output, requires(output, "s3:x-amz-server-side-encryption", "AES256"));
        assertRefused(load(caller, input, null, output, null), "s3:PutObject on resource");
        assertEquals(List.of(), keys(ACCOUNT, output));
        assertLoaded(load(caller, input, output, S3SseAlgorithm.AES256, null));

        String key = kmsKey();
        bucketPolicy(ACCOUNT, output, requires(output, "s3:x-amz-server-side-encryption", "aws:kms"),
                requires(output, "s3:x-amz-server-side-encryption-aws-kms-key-id", key));
        assertRefused(load(caller, input, output, S3SseAlgorithm.AES256, null), "s3:PutObject on resource");
        assertRefused(load(caller, input, output, S3SseAlgorithm.KMS, kmsKey()), "s3:PutObject on resource");
        assertLoaded(load(caller, input, output, S3SseAlgorithm.KMS, key));
        assertLoaded(load(caller, input, output, S3SseAlgorithm.KMS, key.substring(key.lastIndexOf('/') + 1)));
    }

    @Test
    void aStateMachinesRoleNeedsTheBucketsToo() throws Exception {
        StepFunctionsTestClient states = new StepFunctionsTestClient(endpoint.getPort(), cleanup);
        assertRefused(loadedBy(states, policy(START, putItems(), statement("Allow", "s3:ListBucket", "*"))),
                "s3:GetObject on resource");
        assertLoaded(loadedBy(states, policy(START, putItems(), S3)));
    }

    @Test
    void aStateMachinesRoleNeedsBothActions() throws Exception {
        StepFunctionsTestClient states = new StepFunctionsTestClient(endpoint.getPort(), cleanup);
        for (Map.Entry<String, String> missing : Map.of("dynamodb:StartBulkOperation", policy(putItems(), S3),
                "dynamodb:BulkPutItems", policy(START, S3)).entrySet()) {
            Response execution = startedBy(states, missing.getValue());
            assertEquals("FAILED", execution.jsonPath().getString("status"), execution.asString());
            assertThat(execution.jsonPath().getString("cause"), containsString(missing.getKey() + " on resource"));
        }
    }

    /** The finished operation a state machine starts with a role of {@code policy}. */
    private BulkOperationDescription loadedBy(StepFunctionsTestClient states, String policy) throws Exception {
        Response execution = startedBy(states, policy);
        assertEquals("SUCCEEDED", execution.jsonPath().getString("status"), execution.asString());
        return awaitDone(execution.jsonPath().getString("output").replace("\"", ""));
    }

    /** The ended execution of a state machine that starts an operation with a role of {@code policy}. */
    private Response startedBy(StepFunctionsTestClient states, String policy) throws Exception {
        String role = states.role(ACCOUNT, "bulk-task-", STATES_TRUST, policy);
        String machine = states.machine(ACCOUNT, "bulk-", Map.of("Type", "Task", "Resource",
                "arn:aws:states:::aws-sdk:dynamodb:startBulkPutItems", "Parameters", Map.of("TableName", table,
                        "InputS3Configuration", Map.of("S3Bucket", input(ACCOUNT), "InputFormat", "DYNAMODB_JSON"),
                        "OutputS3Configuration", Map.of("S3Bucket", emptyBucket(ACCOUNT), "OutputType",
                                List.of("ERROR"))),
                "OutputPath", "$.BulkOperationDescription.BulkOperationArn", "End", true), role);
        return states.terminal(ACCOUNT, states.start(ACCOUNT, machine, "{}"), 20);
    }

    private String tableArn() {
        return "arn:aws:dynamodb:" + REGION + ":" + ACCOUNT + ":table/" + table;
    }

    /** What the guide's policy grants on the target table. */
    private String putItems() {
        return statement("Allow", "dynamodb:BulkPutItems", tableArn());
    }

    private void tablePolicy(AwsCredentials caller, String effect) {
        String policy = policy("{\"Effect\":\"" + effect + "\",\"Principal\":{\"AWS\":\"" + arn(caller)
                + "\"},\"Action\":\"dynamodb:BulkPutItems\",\"Resource\":\"" + tableArn() + "\"}");
        dynamoDb(root(ACCOUNT), db -> db.putResourcePolicy(r -> r.resourceArn(tableArn()).policy(policy)));
    }

    /** The start itself is refused, naming {@code message}. */
    private void assertNotStarted(AwsCredentials caller, String message) {
        DynamoDbException refusal = assertThrows(DynamoDbException.class,
                () -> load(caller, "input", null, "output", null));
        assertEquals("AccessDeniedException", refusal.awsErrorDetails().errorCode());
        assertThat(refusal.getMessage(), containsString("is not authorized to perform: " + message));
    }

    private void assertLoaded(BulkOperationDescription done) {
        assertEquals("COMPLETED", done.bulkOperationStatusAsString(), done.failureMessage());
        assertEquals(1, items());
    }

    private static void assertRefused(BulkOperationDescription done, String message) {
        assertRefused(done, "S3AccessDenied", message);
    }

    private static void assertRefused(BulkOperationDescription done, String code, String message) {
        assertEquals("FAILED", done.bulkOperationStatusAsString());
        assertEquals(code, done.failureCode());
        assertThat(done.failureMessage(), containsString(message));
    }

    private BulkOperationDescription load(AwsCredentials caller, String input, String inputOwner, String output,
                                          String outputOwner) {
        return load(caller, input, inputOwner, c -> c.s3Bucket(output).s3BucketOwner(outputOwner));
    }

    private BulkOperationDescription load(AwsCredentials caller, String input, String output, S3SseAlgorithm algorithm,
                                          String key) {
        return load(caller, input, null, c -> c.s3Bucket(output).s3SseAlgorithm(algorithm).s3SseKmsKeyId(key));
    }

    private BulkOperationDescription load(AwsCredentials caller, String input, String inputOwner,
                                          Consumer<OutputS3Configuration.Builder> output) {
        return awaitDone(dynamoDb(caller, db -> db.startBulkPutItems(r -> r.tableName(table)
                .inputS3Configuration(c -> c.s3Bucket(input).s3BucketOwner(inputOwner)
                        .inputFormat(BulkOperationInputFormat.DYNAMODB_JSON))
                .outputS3Configuration(output.andThen(c -> c.outputType(OutputTypeEnum.ERROR)))))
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
