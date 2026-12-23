package io.floci.aws.services.dynamodb;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.KeysAndAttributes;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;
import software.amazon.awssdk.services.dynamodb.model.SSEDescription;
import software.amazon.awssdk.services.dynamodb.model.SSESpecification;
import software.amazon.awssdk.services.dynamodb.model.SSEType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.WriteRequest;
import software.amazon.awssdk.services.kms.KmsClient;

import java.net.URI;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A caller needs AWS KMS permissions on the key of the table it uses, as the DynamoDB developer guide says: one that
 * selects a customer managed key "must have the permissions on the KMS key that DynamoDB requires", and "when you access
 * an encrypted DynamoDB table ... DynamoDB sends a Decrypt request to AWS KMS", whose "user is the principal in your AWS
 * account who is accessing the table". Each request has {@code kms:ViaService} {@code dynamodb.<Region>.amazonaws.com}
 * and, but for {@code kms:DescribeKey}, the table's name and account as its encryption context.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class DynamoDbKmsIamIntegrationTest {

    private static final String DYNAMODB = "{\"Effect\":\"Allow\",\"Action\":\"dynamodb:*\",\"Resource\":\"*\"}";
    private static final String ALLOWED = policy(DYNAMODB, allowed("kms:*", "*"));
    private static final String ACCOUNT = "000000000000";
    private static final String VIA = "\"kms:ViaService\":\"dynamodb.us-east-1.amazonaws.com\"";
    private static final String CONTEXT = "\"kms:EncryptionContext:aws:dynamodb:";

    /** The account holding a key that another account's table names. */
    private static final String OWNER = "000000004814";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    IamService iam;

    @ParameterizedTest
    @ValueSource(strings = {"kms:Encrypt", "kms:Decrypt", "kms:ReEncryptFrom", "kms:ReEncryptTo", "kms:GenerateDataKey",
            "kms:GenerateDataKeyWithoutPlaintext", "kms:DescribeKey", "kms:CreateGrant"})
    void choosingATablesKeyNeedsEachPermissionDynamoDbRequires(String action) throws Exception {
        String key = key();
        String plain = table(null);
        String refused = name();
        asUser(denied(action, key), user -> {
            assertDenied(action, () -> create(user, refused, key));
            assertDenied(action, () -> user.updateTable(r -> r.tableName(plain).sseSpecification(encryption(key))));
        });
        asAdmin(admin -> {
            assertThrows(ResourceNotFoundException.class, () -> keyOf(admin, refused));
            assertEquals(null, keyOf(admin, plain));
        });
    }

    @Test
    void aCallerWithEachPermissionChoosesTheKey() throws Exception {
        String key = key();
        String plain = table(null);
        String created = name();
        asUser(policy(DYNAMODB), user -> assertDenied("kms:", () -> create(user, created, key)));
        asUser(ALLOWED, user -> {
            create(user, created, key);
            assertEquals(key, keyOf(user, created));
            user.updateTable(r -> r.tableName(plain).sseSpecification(encryption(key)));
            assertEquals(key, keyOf(user, plain));
        });
    }

    @Test
    void accessingAnEncryptedTableNeedsDecryptOnItsKey() throws Exception {
        String key = key();
        String table = table(key);
        String plain = table(null);
        for (String policy : List.of(denied("kms:Decrypt", key), policy(DYNAMODB))) {
            asUser(policy, user -> {
                accesses(user, table).forEach((name, call) -> assertDenied("kms:Decrypt", call));
                user.describeTable(r -> r.tableName(table));
                accesses(user, plain).forEach((name, call) -> assertDoesNotThrow(call::run, name));
            });
        }
        asUser(policy(DYNAMODB, allowed("kms:Decrypt", key)), user ->
                accesses(user, table).forEach((name, call) -> assertDoesNotThrow(call::run, name)));
    }

    /** A batch, a transaction or a statement batch reads each table it names under that table's own key. */
    @Test
    void aCallOnSeveralTablesNeedsTheKeyOfEach() throws Exception {
        String key = key();
        String other = key();
        String table = table(key);
        String second = table(other);
        asUser(denied("kms:Decrypt", other), user -> {
            user.getItem(r -> r.tableName(table).key(item("1")));
            assertDenied(other, () -> user.batchGetItem(r -> r.requestItems(Map.of(table, keys(), second, keys()))));
            assertDenied(other, () -> user.batchWriteItem(r -> r.requestItems(Map.of(table, puts(), second, puts()))));
            assertDenied(other, () -> user.transactGetItems(r -> r.transactItems(
                    g -> g.get(get -> get.tableName(table).key(item("1"))),
                    g -> g.get(get -> get.tableName(second).key(item("1"))))));
            assertDenied(other, () -> user.executeTransaction(r -> r.transactStatements(
                    s -> s.statement("SELECT * FROM \"" + table + "\" WHERE pk='1'"),
                    s -> s.statement("SELECT * FROM \"" + second + "\" WHERE pk='1'"))));
        });
    }

    @Test
    void anExportNeedsDecryptOnTheTablesKey() throws Exception {
        String key = key();
        String table = table(key);
        String arn = "arn:aws:dynamodb:us-east-1:" + ACCOUNT + ":table/" + table;
        asUser(denied("kms:Decrypt", key), user -> assertDenied("kms:Decrypt", () -> user.exportTableToPointInTime(
                r -> r.tableArn(arn).s3Bucket("exports"))));
        // Past the key, the table has no point-in-time recovery to export from.
        asUser(ALLOWED, user -> assertEquals("PointInTimeRecoveryUnavailableException",
                assertThrows(DynamoDbException.class, () -> user.exportTableToPointInTime(
                        r -> r.tableArn(arn).s3Bucket("exports"))).awsErrorDetails().errorCode()));
    }

    @Test
    void theRequestsNameTheTableItsAccountAndDynamoDb() throws Exception {
        String key = key();
        String table = table(key);
        String other = table(key);
        String name = name();
        String names = VIA + "," + CONTEXT + "subscriberId\":\"" + ACCOUNT + "\"," + CONTEXT + "tableName\":";
        asUser(policy(DYNAMODB, allowed("kms:Decrypt", key, names + "\"" + table
                + "\",\"aws:CalledViaLast\":\"dynamodb.amazonaws.com\"")), user -> {
            user.getItem(r -> r.tableName(table).key(item("1")));
            assertDenied("kms:Decrypt", () -> user.getItem(r -> r.tableName(other).key(item("1"))));
        });
        // Every request choosing a key carries the context but DescribeKey's.
        asUser(policy(DYNAMODB, allowed("kms:DescribeKey", key, VIA), allowed("kms:*", key, names + "\"" + name + "\"")),
                user -> {
                    assertDenied("kms:", () -> create(user, name(), key));
                    create(user, name, key);
                });
        asUser(policy(DYNAMODB, allowed("kms:*", key, "\"kms:ViaService\":\"s3.us-east-1.amazonaws.com\"")), user -> {
            assertDenied("kms:Decrypt", () -> user.getItem(r -> r.tableName(table).key(item("1"))));
            assertDenied("kms:", () -> create(user, name(), key));
        });
    }

    /** The grant is DynamoDB's, for the operations and the table it gives, so a policy allowing no other holds. */
    @Test
    void theGrantIsForDynamoDbOnTheTable() throws Exception {
        String key = key();
        String rest = "{\"Effect\":\"Allow\",\"NotAction\":\"kms:CreateGrant\",\"Resource\":\"*\"}";
        asUser(policy(rest, "{\"Effect\":\"Allow\",\"Action\":\"kms:CreateGrant\",\"Resource\":\"" + key
                + "\",\"Condition\":{\"Bool\":{\"kms:GrantIsForAWSResource\":\"true\"},\"StringEquals\":{"
                + "\"kms:GranteePrincipal\":\"dynamodb.us-east-1.amazonaws.com\","
                + "\"kms:GrantConstraintType\":\"EncryptionContextSubset\"}}}"), user -> create(user, name(), key));
        asUser(policy(rest, allowed("kms:CreateGrant", key,
                "\"kms:GranteePrincipal\":\"ec2.us-east-1.amazonaws.com\"")), user ->
                assertDenied("kms:CreateGrant", () -> create(user, name(), key)));
    }

    /** "DynamoDB resolves the alias to the underlying KMS key ID at the time you set it". */
    @Test
    void anAliasIsStoredAsTheKeyItNames() throws Exception {
        String key = key();
        String later = key();
        String alias = "alias/" + UUID.randomUUID();
        kms(kms -> kms.createAlias(r -> r.aliasName(alias).targetKeyId(key)));
        String table = name();
        asUser(denied("kms:DescribeKey", key), user -> assertDenied("kms:DescribeKey",
                () -> create(user, table, alias)));
        asUser(ALLOWED, user -> {
            create(user, table, alias);
            assertEquals(key, keyOf(user, table));
            String byId = name();
            create(user, byId, key.substring(key.lastIndexOf('/') + 1));
            assertEquals(key, keyOf(user, byId));
        });
        kms(kms -> kms.updateAlias(r -> r.aliasName(alias).targetKeyId(later)));
        asUser(denied("kms:Decrypt", key), user -> assertDenied("kms:Decrypt",
                () -> user.getItem(r -> r.tableName(table).key(item("1")))));
        asUser(denied("kms:Decrypt", later), user -> user.getItem(r -> r.tableName(table).key(item("1"))));
    }

    @Test
    void aTableMovedToAnotherKeyNeedsThatKey() throws Exception {
        String first = key();
        String second = key();
        String table = table(first);
        asAdmin(admin -> admin.updateTable(r -> r.tableName(table).sseSpecification(encryption(second))));
        asUser(denied("kms:Decrypt", second), user -> assertDenied("kms:Decrypt",
                () -> user.getItem(r -> r.tableName(table).key(item("1")))));
        asUser(denied("kms:Decrypt", first), user -> user.getItem(r -> r.tableName(table).key(item("1"))));
        asAdmin(admin -> admin.updateTable(r -> r.tableName(table)
                .sseSpecification(SSESpecification.builder().enabled(false).build())));
        asUser(policy(DYNAMODB), user -> user.getItem(r -> r.tableName(table).key(item("1"))));
    }

    /** A key in another account needs its own policy to allow the caller's account as well as the caller's policies. */
    @Test
    void anotherAccountsKeyNeedsItsPolicyToAllowTheCaller() throws Exception {
        AccessKey owner = SignedIamUsers.createUser(iam, cleanup, OWNER,
                "dynamodb-kms-owner-" + UUID.randomUUID().toString().substring(0, 8), "p", ALLOWED);
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), owner.getAccessKeyId(),
                owner.getSecretAccessKey(), Region.US_EAST_1, endpoint)) {
            String key = kms.createKey(r -> r.policy(keyPolicy(OWNER))).keyMetadata().arn();
            String table = name();
            asUser(ALLOWED, user -> assertDenied("kms:", () -> create(user, table, key)));

            kms.putKeyPolicy(r -> r.keyId(key).policy(keyPolicy(OWNER, ACCOUNT)));
            asUser(ALLOWED, user -> {
                create(user, table, key);
                user.putItem(r -> r.tableName(table).item(item("1")));
            });
            asUser(policy(DYNAMODB), user -> assertDenied("kms:Decrypt",
                    () -> user.getItem(r -> r.tableName(table).key(item("1")))));

            kms.putKeyPolicy(r -> r.keyId(key).policy(keyPolicy(OWNER)));
            asUser(ALLOWED, user -> accesses(user, table).forEach((name, call) -> assertDenied("kms:Decrypt", call)));
        }
    }

    /**
     * The AWS managed key's policy "allows account users" to use it through DynamoDB, so its table needs no policy of
     * the caller's, and "when DynamoDB uses the AWS managed key ... it does so on behalf of the user who is accessing
     * the DynamoDB resource", whom a policy can still refuse it.
     */
    @Test
    void theAwsManagedKeyNeedsNoPolicyAndADenyOnItHolds() throws Exception {
        SSESpecification managed = SSESpecification.builder().enabled(true).sseType(SSEType.KMS).build();
        String table = name();
        asUser(policy(DYNAMODB), user -> {
            create(user, table, managed);
            user.putItem(r -> r.tableName(table).item(item("1")));
            assertEquals(1, user.scan(r -> r.tableName(table)).count());
        });
        asUser(denied("kms:Decrypt", "*"), user -> assertDenied("kms:Decrypt",
                () -> user.getItem(r -> r.tableName(table).key(item("1")))));
        asUser(denied("kms:CreateGrant", "*"), user -> assertDenied("kms:CreateGrant",
                () -> create(user, name(), managed)));
    }

    /**
     * "Setting the state of the customer managed key to disabled or scheduling it for deletion prevents all users and
     * the DynamoDB service from being able to encrypt or decrypt data and to perform read and write operations on the
     * table."
     */
    @Test
    void anUnusableKeyRefusesEveryAccessAndChoosingIt() throws Exception {
        String key = key();
        String table = table(key);
        String other = key();
        asUser(ALLOWED, user -> {
            kms(kms -> kms.disableKey(r -> r.keyId(key)));
            accesses(user, table).forEach((name, call) -> assertDenied("disabled", call));
            // "AWS will still need the original key to decrypt the data before encrypting it with the new key."
            assertDenied("disabled", () -> user.updateTable(r -> r.tableName(table)
                    .sseSpecification(encryption(other))));
            assertInvalid(() -> create(user, name(), key));
            assertInvalid(() -> create(user, name(), key.substring(0, key.lastIndexOf('/') + 1) + UUID.randomUUID()));
            assertInvalid(() -> create(user, name(), "alias/" + UUID.randomUUID()));
            assertInvalid(() -> create(user, name(), key.replace("us-east-1", "eu-west-1")));

            kms(kms -> kms.enableKey(r -> r.keyId(key)));
            accesses(user, table).forEach((name, call) -> assertDoesNotThrow(call::run, name));

            kms(kms -> kms.scheduleKeyDeletion(r -> r.keyId(key).pendingWindowInDays(7)));
            accesses(user, table).forEach((name, call) -> assertDenied("pending deletion", call));
        });
    }

    /** "You will need that same key to restore those backups", which the new table keeps unless given another. */
    @Test
    void aRestoreNeedsTheKeyItsTableTakes() throws Exception {
        String key = key();
        String other = key();
        String table = table(key);
        String[] backup = new String[1];
        asAdmin(admin -> {
            backup[0] = admin.createBackup(r -> r.tableName(table).backupName("before")).backupDetails().backupArn();
            admin.updateContinuousBackups(r -> r.tableName(table)
                    .pointInTimeRecoverySpecification(p -> p.pointInTimeRecoveryEnabled(true)));
            // What the table is encrypted with now is not what its backup was.
            admin.updateTable(r -> r.tableName(table).sseSpecification(encryption(other)));
        });
        cleanup.register(() -> asAdmin(admin -> admin.deleteBackup(r -> r.backupArn(backup[0]))));

        asUser(denied("kms:CreateGrant", key), user -> assertDenied("kms:CreateGrant",
                () -> restoreBackup(user, backup[0], name(), null)));
        asUser(denied("kms:CreateGrant", other), user -> {
            assertDenied("kms:CreateGrant", () -> restoreBackup(user, backup[0], name(), other));
            assertDenied("kms:CreateGrant", () -> restoreNow(user, table, name(), null));
            String same = name();
            restoreBackup(user, backup[0], same, null);
            assertEquals(key, keyOf(user, same));
        });
        asUser(ALLOWED, user -> {
            String overridden = name();
            restoreBackup(user, backup[0], overridden, other);
            assertEquals(other, keyOf(user, overridden));
            String now = name();
            restoreNow(user, table, now, null);
            assertEquals(other, keyOf(user, now));

            kms(kms -> kms.disableKey(r -> r.keyId(key)));
            assertDenied("disabled", () -> restoreBackup(user, backup[0], name(), null));
            assertDenied("disabled", () -> restoreBackup(user, backup[0], name(), other));
        });
    }

    /** Each way an SDK client reads or writes the items of {@code table}, by the operation it calls. */
    private static Map<String, Runnable> accesses(DynamoDbClient user, String table) {
        Map<String, Runnable> calls = new LinkedHashMap<>();
        calls.put("PutItem", () -> user.putItem(r -> r.tableName(table).item(item("1"))));
        calls.put("GetItem", () -> user.getItem(r -> r.tableName(table).key(item("1"))));
        calls.put("UpdateItem", () -> user.updateItem(r -> r.tableName(table).key(item("1"))
                .updateExpression("SET v = :v").expressionAttributeValues(Map.of(":v", AttributeValue.fromS("x")))));
        calls.put("DeleteItem", () -> user.deleteItem(r -> r.tableName(table).key(item("2"))));
        calls.put("Query", () -> user.query(r -> r.tableName(table).keyConditionExpression("pk = :pk")
                .expressionAttributeValues(Map.of(":pk", AttributeValue.fromS("1")))));
        calls.put("Scan", () -> user.scan(r -> r.tableName(table)));
        calls.put("BatchGetItem", () -> user.batchGetItem(r -> r.requestItems(Map.of(table, keys()))));
        calls.put("BatchWriteItem", () -> user.batchWriteItem(r -> r.requestItems(Map.of(table, puts()))));
        calls.put("TransactGetItems", () -> user.transactGetItems(r -> r.transactItems(
                g -> g.get(get -> get.tableName(table).key(item("1"))))));
        calls.put("TransactWriteItems", () -> user.transactWriteItems(r -> r.transactItems(
                w -> w.put(put -> put.tableName(table).item(item("1"))))));
        String select = "SELECT * FROM \"" + table + "\" WHERE pk='1'";
        calls.put("ExecuteStatement", () -> user.executeStatement(r -> r.statement(select)));
        calls.put("BatchExecuteStatement", () -> user.batchExecuteStatement(r -> r.statements(s -> s.statement(select))));
        calls.put("ExecuteTransaction", () -> user.executeTransaction(r -> r.transactStatements(
                s -> s.statement(select))));
        return calls;
    }

    private static Map<String, AttributeValue> item(String key) {
        return Map.of("pk", AttributeValue.fromS(key));
    }

    private static KeysAndAttributes keys() {
        return KeysAndAttributes.builder().keys(item("1")).build();
    }

    private static List<WriteRequest> puts() {
        return List.of(WriteRequest.builder().putRequest(p -> p.item(item("1"))).build());
    }

    private static void assertDenied(String said, Runnable call) {
        DynamoDbException refused = assertThrows(DynamoDbException.class, call::run);
        assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode(), refused.getMessage());
        assertTrue(refused.getMessage().contains(said), refused.getMessage());
    }

    private static void assertInvalid(Runnable call) {
        DynamoDbException refused = assertThrows(DynamoDbException.class, call::run);
        assertEquals("ValidationException", refused.awsErrorDetails().errorCode(), refused.getMessage());
    }

    private static SSESpecification encryption(String key) {
        return key == null ? null
                : SSESpecification.builder().enabled(true).sseType(SSEType.KMS).kmsMasterKeyId(key).build();
    }

    private void create(DynamoDbClient user, String name, String key) {
        create(user, name, encryption(key));
    }

    private void create(DynamoDbClient user, String name, SSESpecification encryption) {
        user.createTable(r -> r.tableName(name).billingMode(BillingMode.PAY_PER_REQUEST).sseSpecification(encryption)
                .keySchema(k -> k.attributeName("pk").keyType(KeyType.HASH))
                .attributeDefinitions(a -> a.attributeName("pk").attributeType(ScalarAttributeType.S)));
        dropAtEnd(name);
    }

    private void restoreBackup(DynamoDbClient user, String backup, String name, String key) {
        user.restoreTableFromBackup(r -> r.backupArn(backup).targetTableName(name)
                .sseSpecificationOverride(encryption(key)));
        dropAtEnd(name);
    }

    private void restoreNow(DynamoDbClient user, String table, String name, String key) {
        user.restoreTableToPointInTime(r -> r.sourceTableName(table).targetTableName(name)
                .restoreDateTime(Instant.now()).sseSpecificationOverride(encryption(key)));
        dropAtEnd(name);
    }

    private void dropAtEnd(String table) {
        cleanup.register(() -> asAdmin(admin -> admin.deleteTable(r -> r.tableName(table))));
    }

    /** The ARN of the KMS key a table reports; null for one encrypted with a key DynamoDB owns. */
    private static String keyOf(DynamoDbClient user, String table) {
        SSEDescription encryption = user.describeTable(r -> r.tableName(table)).table().sseDescription();
        return encryption == null ? null : encryption.kmsMasterKeyArn();
    }

    private static String policy(String... statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
    }

    private static String allowed(String action, String key) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"" + key + "\"}";
    }

    private static String allowed(String action, String key, String conditions) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"" + key
                + "\",\"Condition\":{\"StringEquals\":{" + conditions + "}}}";
    }

    /** A policy allowing every DynamoDB and KMS action, and denying {@code action} on {@code key}. */
    private static String denied(String action, String key) {
        return policy(DYNAMODB, allowed("kms:*", "*"), "{\"Effect\":\"Deny\",\"Action\":\"" + action
                + "\",\"Resource\":\"" + key + "\"}");
    }

    private static String keyPolicy(String... accounts) {
        return policy("{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":[" + String.join(",", List.of(accounts).stream()
                .map(account -> "\"arn:aws:iam::" + account + ":root\"").toList())
                + "]},\"Action\":\"kms:*\",\"Resource\":\"*\"}");
    }

    private void asUser(String policy, Consumer<DynamoDbClient> body) throws Exception {
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "dynamodb-kms-", "p", policy);
                DynamoDbClient client = AwsTestClients.create(DynamoDbClient.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            body.accept(client);
        }
    }

    private void asAdmin(Consumer<DynamoDbClient> body) {
        try (DynamoDbClient admin = AwsTestClients.create(DynamoDbClient.builder(), "test", Region.US_EAST_1,
                endpoint)) {
            body.accept(admin);
        }
    }

    private void kms(Consumer<KmsClient> body) {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "test", Region.US_EAST_1, endpoint)) {
            body.accept(kms);
        }
    }

    private String key() {
        String[] key = new String[1];
        kms(kms -> key[0] = kms.createKey(r -> r.policy(keyPolicy(ACCOUNT))).keyMetadata().arn());
        return key[0];
    }

    private static String name() {
        return "kms-" + UUID.randomUUID();
    }

    /** A table keyed by {@code pk}, encrypted with {@code key}, or as DynamoDB does by default for null. */
    private String table(String key) {
        String table = name();
        asAdmin(admin -> create(admin, table, key));
        return table;
    }
}
