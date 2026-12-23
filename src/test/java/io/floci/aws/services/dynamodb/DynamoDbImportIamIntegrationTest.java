package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.StepFunctionsTestClient;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.ImportStatus;
import software.amazon.awssdk.services.dynamodb.model.ImportTableDescription;
import software.amazon.awssdk.services.dynamodb.model.InputFormat;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.StepFunctionsTestClient.STATES_TRUST;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * ImportTable reads the bucket with its caller's permissions: {@code s3:ListBucket} on it and {@code s3:GetObject} on
 * its objects, decided together with the bucket's own policy. "The Import workflow checks some permissions after
 * accepting the request", so a refusal is the import's failure. A stack's table is imported with the permissions of its
 * role, or of the operation's caller without one.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class DynamoDbImportIamIntegrationTest {

    private static final String ACCOUNT = "741681410061";
    private static final String OTHER_ACCOUNT = "741681410062";
    private static final Region REGION = Region.US_EAST_1;
    private static final String FIRST = "in/a.json";
    private static final String SECOND = "in/b.json";
    private static final String DYNAMODB = statement("Allow", "dynamodb:*", "*");
    private static final String LIST = statement("Allow", "s3:ListBucket", "*");
    private static final String READ = statement("Allow", "s3:GetObject", "*");
    private static final String STACKS = statement("Allow", "cloudformation:*", "*");

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aCallerWhoMayReadTheBucketImportsIt() {
        assertImported(user(DYNAMODB, LIST, READ), bucket(ACCOUNT), null);
    }

    @Test
    void aCallerWithoutImportTableIsRefusedBeforeTheTableExists() {
        String table = "import-" + suffix();
        AwsCredentials caller = user(LIST, READ);
        String bucket = bucket(ACCOUNT);

        DynamoDbException refusal = assertThrows(DynamoDbException.class, () -> start(caller, bucket, null, table));

        assertEquals("AccessDeniedException", refusal.awsErrorDetails().errorCode());
        assertThat(refusal.getMessage(), containsString("dynamodb:ImportTable"));
        assertFalse(dynamoDb(root(ACCOUNT), db -> db.listTables().tableNames()).contains(table));
    }

    @Test
    void aCallerWhoMayNotListTheBucketFails() {
        assertRefused(user(DYNAMODB, READ), bucket(ACCOUNT), null, "s3:ListBucket on resource");
    }

    @Test
    void aCallerWhoMayNotReadAnObjectFails() {
        assertRefused(user(DYNAMODB, LIST), bucket(ACCOUNT), null, "s3:GetObject on resource");
        String bucket = bucket(ACCOUNT);
        assertRefused(user(DYNAMODB, LIST, READ, statement("Deny", "s3:GetObject", object(bucket, SECOND))), bucket,
                null, "s3:GetObject on resource: \"" + object(bucket, SECOND));
    }

    @Test
    void aListGrantOfThePrefixIsEnough() {
        String listed = "{\"Effect\":\"Allow\",\"Action\":\"s3:ListBucket\",\"Resource\":\"*\",\"Condition\":"
                + "{\"StringEquals\":{\"s3:prefix\":\"%s\"}}}";
        assertImported(user(DYNAMODB, READ, listed.formatted("in/")), bucket(ACCOUNT), null);
        assertRefused(user(DYNAMODB, READ, listed.formatted("other/")), bucket(ACCOUNT), null,
                "s3:ListBucket on resource");
    }

    @Test
    void theBucketsPolicyGrantsAndDenies() {
        AwsCredentials caller = user(DYNAMODB);
        String granted = bucket(ACCOUNT);
        bucketPolicy(ACCOUNT, granted, grants(caller, "Allow", granted));
        assertImported(caller, granted, null);

        AwsCredentials reader = user(DYNAMODB, LIST, READ);
        for (String action : List.of("s3:ListBucket", "s3:GetObject")) {
            String denied = bucket(ACCOUNT);
            bucketPolicy(ACCOUNT, denied, grant(reader, "Deny", action, denied));
            assertRefused(reader, denied, null, action + " on resource");
        }
    }

    @Test
    void anotherAccountsBucketNeedsBothPoliciesAndItsOwnersName() {
        AwsCredentials caller = user(DYNAMODB, LIST, READ);
        String bucket = bucket(OTHER_ACCOUNT);
        assertRefused(caller, bucket, OTHER_ACCOUNT, "");

        AwsCredentials stranger = user(DYNAMODB);
        bucketPolicy(OTHER_ACCOUNT, bucket, grants(caller, "Allow", bucket), grants(stranger, "Allow", bucket));
        assertImported(caller, bucket, OTHER_ACCOUNT);
        assertRefused(stranger, bucket, OTHER_ACCOUNT, "");
        // The owner parameter defaults to the caller's account.
        assertRefused(caller, bucket, null, "");
        assertRefused(caller, bucket(ACCOUNT), OTHER_ACCOUNT, "");
    }

    @ParameterizedTest
    @ValueSource(strings = {"s3:ListBucket", "s3:GetObject"})
    void anotherAccountsBucketPolicyHasToGrantBothActions(String granted) {
        AwsCredentials caller = user(DYNAMODB, LIST, READ);
        String bucket = bucket(OTHER_ACCOUNT);
        bucketPolicy(OTHER_ACCOUNT, bucket, grant(caller, "Allow", granted, bucket));
        assertRefused(caller, bucket, OTHER_ACCOUNT, "");
    }

    @Test
    void anObjectsKeyIsUsedByTheCaller() {
        String bucket = bucket(ACCOUNT);
        String key;
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), ACCOUNT, REGION, endpoint)) {
            key = kms.createKey(r -> r.description("import key")).keyMetadata().arn();
        }
        s3(ACCOUNT, s3 -> s3.putObject(r -> r.bucket(bucket).key(SECOND)
                .serverSideEncryption(ServerSideEncryption.AWS_KMS).ssekmsKeyId(key), line("2")));

        assertRefused(user(DYNAMODB, LIST, READ), bucket, null, "kms:Decrypt");
        assertImported(user(DYNAMODB, LIST, READ, statement("Allow", "kms:Decrypt", key)), bucket, null);
    }

    @Test
    void aSessionsOwnPolicyLimitsTheRead() {
        String role = EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/",
                "import-session-" + suffix(), policy(DYNAMODB, LIST, READ));
        assertImported(session(role, policy(DYNAMODB, LIST, READ)), bucket(ACCOUNT), null);
        assertRefused(session(role, policy(DYNAMODB, LIST)), bucket(ACCOUNT), null, "s3:GetObject on resource");
    }

    @Test
    void aStateMachinesRoleNeedsTheBucketToo() throws Exception {
        StepFunctionsTestClient states = new StepFunctionsTestClient(endpoint.getPort(), cleanup);
        ImportTableDescription refused = importedBy(states, policy(DYNAMODB, LIST));
        assertEquals(ImportStatus.FAILED, refused.importStatus());
        assertEquals("S3AccessDenied", refused.failureCode());
        assertThat(refused.failureMessage(), containsString("s3:GetObject on resource"));

        ImportTableDescription imported = importedBy(states, policy(DYNAMODB, LIST, READ));
        assertEquals(ImportStatus.COMPLETED, imported.importStatus(), imported.failureMessage());
        assertEquals(2, imported.importedItemCount());
    }

    @Test
    void aStacksCallerNeedsWhatImportTableNeeds() {
        String bucket = bucket(ACCOUNT);
        assertStackImports(user(STACKS, DYNAMODB, LIST, READ), null, bucket, ACCOUNT);
        assertStackRefused(user(STACKS, DYNAMODB, LIST, READ, statement("Deny", "dynamodb:ImportTable", "*")), null,
                bucket, ACCOUNT, "dynamodb:ImportTable on resource");
        assertStackRefused(user(STACKS, DYNAMODB, READ), null, bucket, ACCOUNT, "s3:ListBucket on resource");
        assertStackRefused(user(STACKS, DYNAMODB, LIST), null, bucket, ACCOUNT, "s3:GetObject on resource");
    }

    @Test
    void aStacksRoleIsAskedInPlaceOfItsCaller() {
        String bucket = bucket(ACCOUNT);
        AwsCredentials caller = user(STACKS, DYNAMODB, LIST, READ, statement("Allow", "iam:PassRole", "*"));
        assertStackRefused(caller, stackRole(DYNAMODB, LIST), bucket, ACCOUNT, "s3:GetObject on resource");
        assertStackRefused(caller, stackRole(LIST, READ, statement("Allow", "dynamodb:DescribeTable", "*")), bucket,
                ACCOUNT, "dynamodb:ImportTable on resource");
        assertStackImports(user(STACKS, statement("Allow", "iam:PassRole", "*")), stackRole(DYNAMODB, LIST, READ),
                bucket, ACCOUNT);
    }

    @Test
    void aStackImportsAnotherAccountsBucketByItsPolicy() {
        String bucket = bucket(OTHER_ACCOUNT);
        AwsCredentials caller = user(STACKS, DYNAMODB, LIST, READ);
        assertStackRefused(caller, null, bucket, OTHER_ACCOUNT, "S3AccessDenied");
        bucketPolicy(OTHER_ACCOUNT, bucket, grants(caller, "Allow", bucket));
        assertStackImports(caller, null, bucket, OTHER_ACCOUNT);
    }

    private void assertStackImports(AwsCredentials caller, String role, String bucket, String owner) {
        String table = createStack(caller, role, bucket, owner, "CREATE_COMPLETE");
        assertEquals(2, dynamoDb(root(ACCOUNT), db -> db.scan(r -> r.tableName(table))).count());
    }

    private void assertStackRefused(AwsCredentials caller, String role, String bucket, String owner, String reason) {
        String stack = createStack(caller, role, bucket, owner, "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, auth(ACCOUNT, REGION.id(), "cloudformation")),
                containsString(reason));
        assertFalse(dynamoDb(root(ACCOUNT), db -> db.listTables().tableNames()).contains(stack));
    }

    /** Creates a stack with one table, both of the name returned. */
    private String createStack(AwsCredentials caller, String role, String bucket, String owner, String status) {
        String stack = "import-stack-" + suffix();
        String template = """
                {"Resources": {"Table": {"Type": "AWS::DynamoDB::Table", "Properties": {"TableName": "%s",
                  "BillingMode": "PAY_PER_REQUEST", "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                  "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                  "ImportSourceSpecification": {"InputFormat": "DYNAMODB_JSON", "S3BucketSource":
                    {"S3Bucket": "%s", "S3KeyPrefix": "in/", "S3BucketOwner": "%s"}}}}}}
                """.formatted(stack, bucket, owner);
        cleanup.register(() -> {
            try (CloudFormationClient root = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, REGION,
                    endpoint)) {
                CfnStackWaits.deleteStack(root, stack);
            }
        });
        try (CloudFormationClient client = AwsTestClients.create(CloudFormationClient.builder(), caller, REGION,
                endpoint)) {
            client.createStack(r -> r.stackName(stack).templateBody(template).roleARN(role));
            CfnStackWaits.awaitStatus(client, stack, status);
        }
        return stack;
    }

    /** A role CloudFormation assumes for a stack of the account. */
    private String stackRole(String... statements) {
        return EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", "import-stack-" + suffix(),
                policy("{\"Effect\":\"Allow\",\"Principal\":{\"Service\":\"cloudformation.amazonaws.com\"},"
                        + "\"Action\":\"sts:AssumeRole\"}"), policy(statements));
    }

    /** The finished import a state machine starts with a role of {@code policy}. */
    private ImportTableDescription importedBy(StepFunctionsTestClient states, String policy) throws Exception {
        String table = "import-" + suffix();
        String role = states.role(ACCOUNT, "import-task-", STATES_TRUST, policy);
        String machine = states.machine(ACCOUNT, "import-", Map.of("Type", "Task", "Resource",
                "arn:aws:states:::aws-sdk:dynamodb:importTable", "Parameters", Map.of(
                        "S3BucketSource", Map.of("S3Bucket", bucket(ACCOUNT), "S3KeyPrefix", "in/"),
                        "InputFormat", "DYNAMODB_JSON",
                        "TableCreationParameters", Map.of("TableName", table, "BillingMode", "PAY_PER_REQUEST",
                                "KeySchema", List.of(Map.of("AttributeName", "pk", "KeyType", "HASH")),
                                "AttributeDefinitions", List.of(Map.of("AttributeName", "pk",
                                        "AttributeType", "S")))),
                "OutputPath", "$.ImportTableDescription.ImportArn", "End", true), role);
        Response execution = states.terminal(ACCOUNT, states.start(ACCOUNT, machine, "{}"), 20);
        assertEquals("SUCCEEDED", execution.jsonPath().getString("status"), execution.asString());
        deleteAfterwards(table);
        return awaitDone(execution.jsonPath().getString("output").replace("\"", ""));
    }

    private void assertImported(AwsCredentials caller, String bucket, String owner) {
        ImportTableDescription done = runImport(caller, bucket, owner);
        assertEquals(ImportStatus.COMPLETED, done.importStatus(), done.failureMessage());
        assertEquals(2, done.importedItemCount());
        assertEquals(0, done.errorCount());
    }

    private void assertRefused(AwsCredentials caller, String bucket, String owner, String message) {
        ImportTableDescription done = runImport(caller, bucket, owner);
        assertEquals(ImportStatus.FAILED, done.importStatus());
        assertEquals("S3AccessDenied", done.failureCode());
        assertThat(done.failureMessage(), containsString(message));
    }

    private ImportTableDescription runImport(AwsCredentials caller, String bucket, String owner) {
        String table = "import-" + suffix();
        String arn = start(caller, bucket, owner, table);
        deleteAfterwards(table);
        return awaitDone(arn);
    }

    private String start(AwsCredentials caller, String bucket, String owner, String table) {
        return dynamoDb(caller, db -> db.importTable(r -> r.inputFormat(InputFormat.DYNAMODB_JSON)
                .s3BucketSource(s -> s.s3Bucket(bucket).s3KeyPrefix("in/").s3BucketOwner(owner))
                .tableCreationParameters(t -> t.tableName(table).billingMode(BillingMode.PAY_PER_REQUEST)
                        .keySchema(k -> k.attributeName("pk").keyType(KeyType.HASH))
                        .attributeDefinitions(a -> a.attributeName("pk").attributeType(ScalarAttributeType.S))))
                .importTableDescription().importArn());
    }

    private ImportTableDescription awaitDone(String arn) {
        return await().atMost(Duration.ofSeconds(20)).until(
                () -> dynamoDb(root(ACCOUNT), db -> db.describeImport(r -> r.importArn(arn)).importTableDescription()),
                description -> description.importStatus() != ImportStatus.IN_PROGRESS);
    }

    private void deleteAfterwards(String table) {
        cleanup.register(() -> dynamoDb(root(ACCOUNT), db -> db.deleteTable(r -> r.tableName(table))));
    }

    /** A bucket of {@code account} with one item in each of two objects. */
    private String bucket(String account) {
        String bucket = "table-import-" + suffix();
        s3(account, s3 -> {
            s3.createBucket(r -> r.bucket(bucket));
            cleanup.register(() -> EnforcementFixtures.removeBucket(endpoint.getPort(), auth(account, "s3"), bucket));
            s3.putObject(r -> r.bucket(bucket).key(FIRST), line("1"));
            return s3.putObject(r -> r.bucket(bucket).key(SECOND), line("2"));
        });
        return bucket;
    }

    private static RequestBody line(String pk) {
        return RequestBody.fromString("{\"Item\":{\"pk\":{\"S\":\"" + pk + "\"}}}\n");
    }

    private void bucketPolicy(String account, String bucket, String... statements) {
        s3(account, s3 -> s3.putBucketPolicy(r -> r.bucket(bucket).policy(policy(statements))));
    }

    /** Statements on listing {@code bucket} and on reading its objects. */
    private String grants(AwsCredentials caller, String effect, String bucket) {
        return grant(caller, effect, "s3:ListBucket", bucket) + "," + grant(caller, effect, "s3:GetObject", bucket);
    }

    private String grant(AwsCredentials caller, String effect, String action, String bucket) {
        String resource = "s3:ListBucket".equals(action) ? "arn:aws:s3:::" + bucket : object(bucket, "*");
        return "{\"Effect\":\"" + effect + "\",\"Principal\":{\"AWS\":\"" + arn(caller) + "\"},\"Action\":\"" + action
                + "\",\"Resource\":\"" + resource + "\"}";
    }

    private static String object(String bucket, String key) {
        return "arn:aws:s3:::" + bucket + "/" + key;
    }

    private AwsCredentials user(String... statements) {
        String name = "importer-" + suffix();
        String authorization = auth(ACCOUNT, REGION.id(), "iam");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "p", policy(statements));
        return AwsBasicCredentials.create(credentials.accessKeyId(), credentials.secretAccessKey());
    }

    private AwsCredentials session(String role, String policy) {
        try (StsClient sts = AwsTestClients.create(StsClient.builder(), ACCOUNT, REGION, endpoint)) {
            Credentials session = sts.assumeRole(r -> r.roleArn(role).roleSessionName("importer").policy(policy))
                    .credentials();
            return AwsSessionCredentials.create(session.accessKeyId(), session.secretAccessKey(),
                    session.sessionToken());
        }
    }

    private String arn(AwsCredentials caller) {
        try (StsClient sts = AwsTestClients.create(StsClient.builder(), caller, REGION, endpoint)) {
            return sts.getCallerIdentity().arn();
        }
    }

    private static AwsCredentials root(String account) {
        return AwsBasicCredentials.create(account, "secret");
    }

    private <T> T dynamoDb(AwsCredentials caller, Function<DynamoDbClient, T> body) {
        try (DynamoDbClient db = AwsTestClients.create(DynamoDbClient.builder(), caller, REGION, endpoint)) {
            return body.apply(db);
        }
    }

    private <T> T s3(String account, Function<S3Client, T> body) {
        try (S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), account, REGION, endpoint)) {
            return body.apply(s3);
        }
    }

    private static String policy(String... statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
    }
}
