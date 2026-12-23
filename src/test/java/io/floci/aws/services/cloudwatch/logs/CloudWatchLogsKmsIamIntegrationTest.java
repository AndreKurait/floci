package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.CloudWatchLogsException;
import software.amazon.awssdk.services.cloudwatchlogs.model.InputLogEvent;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KeySpec;
import software.amazon.awssdk.services.kms.model.KeyUsageType;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A log group's customer managed key is checked for the caller and for CloudWatch Logs itself, as the CloudWatch Logs
 * user guide says: "The IAM principal that calls CreateLogGroup with a kmsKeyId parameter, or calls AssociateKmsKey,
 * must have kms:DescribeKey permission", one that reads or writes encrypted log data "needs additional AWS KMS
 * permissions", and "CloudWatch Logs must have permissions for the KMS key whenever encrypted data is requested". Each
 * request made for the caller has {@code kms:ViaService} {@code logs.<Region>.amazonaws.com}, and those on the data the
 * log group's ARN as {@code kms:EncryptionContext:aws:logs:arn}.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class CloudWatchLogsKmsIamIntegrationTest {

    private static final String LOGS = "{\"Effect\":\"Allow\",\"Action\":\"logs:*\",\"Resource\":\"*\"}";
    private static final String ALLOWED = policy(LOGS, allowed("kms:*", "*"));
    private static final String ACCOUNT = "000000000000";
    private static final String GROUP_ARN = "arn:aws:logs:us-east-1:" + ACCOUNT + ":log-group:";
    /** What the guide's key policy allows CloudWatch Logs. */
    private static final String USE = "\"kms:Encrypt\",\"kms:Decrypt\",\"kms:ReEncrypt*\",\"kms:GenerateDataKey*\","
            + "\"kms:Describe*\"";

    /** The account holding a key that another account's log group names. */
    private static final String OWNER = "000000004813";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    IamService iam;

    @Inject
    ContainerLogStreamer containerLogs;

    @Test
    void associatingAKeyNeedsDescribeKeyOnIt() throws Exception {
        String key = key();
        String group = group(null);
        String created = name();
        for (String policy : List.of(policy(LOGS), denied("kms:DescribeKey", key))) {
            asUser(policy, user -> {
                assertDenied("kms:DescribeKey", () -> user.createLogGroup(r -> r.logGroupName(created).kmsKeyId(key)));
                assertDenied("kms:DescribeKey", () -> user.associateKmsKey(r -> r.logGroupName(group).kmsKeyId(key)));
                assertDenied("kms:DescribeKey",
                        () -> user.associateKmsKey(r -> r.resourceIdentifier(GROUP_ARN + group).kmsKeyId(key)));
                assertTrue(user.describeLogGroups(r -> r.logGroupNamePrefix(created)).logGroups().isEmpty());
                assertEquals(null, keyOf(user, group));
            });
        }
        asUser(policy(LOGS, allowed("kms:DescribeKey", key)), user -> {
            user.createLogGroup(r -> r.logGroupName(created).kmsKeyId(key));
            user.associateKmsKey(r -> r.logGroupName(group).kmsKeyId(key));
            assertEquals(key, keyOf(user, created));
            assertEquals(key, keyOf(user, group));
        });
    }

    @Test
    void readingEncryptedEventsNeedsDecryptOnTheKey() throws Exception {
        String key = key();
        String group = group(key);
        store(group, "secret");
        for (String policy : List.of(policy(LOGS), denied("kms:Decrypt", key))) {
            asUser(policy, user -> assertUnreadable(user, group));
        }
        asUser(policy(LOGS, allowed("kms:Decrypt", key)), user -> assertReadable(user, group));
        // CloudWatch Logs' own encryption needs nothing of AWS KMS.
        String plain = group(null);
        store(plain, "secret");
        asUser(policy(LOGS), user -> assertReadable(user, plain));
    }

    /** The guide names no action a write needs apart from a read, so only a caller allowed none of them is refused. */
    @Test
    void writingEncryptedEventsNeedsOneOfTheKeysPermissions() throws Exception {
        String key = key();
        String group = group(key);
        for (String policy : List.of(policy(LOGS), denied("kms:*", key),
                policy(LOGS, allowed("kms:DescribeKey", key)))) {
            asUser(policy, user -> assertDenied("kms:", () -> put(user, group, "refused")));
        }
        asUser(policy(LOGS, allowed("kms:GenerateDataKey", key)), user -> put(user, group, "stored"));
        asUser(policy(LOGS), user -> put(user, group(null), "stored"));
        asUser(ALLOWED, user -> assertEquals(List.of("stored"), messages(user, group)));
    }

    /**
     * What a container logs, a function's and the {@code awslogs} driver's among them, is delivered for no caller: the
     * AWS Lambda and Amazon ECS guides give the role the CloudWatch Logs actions its logs need and no AWS KMS one.
     */
    @Test
    void whatAContainerLogsReachesAnEncryptedLogGroupWhateverItsRoleMayDo() throws Exception {
        String group = group(key());
        containerLogs.ensureLogGroupAndStreamForAccount(ACCOUNT, group, "s", "us-east-1");
        containerLogs.streamToCloudWatchLogsForAccount(ACCOUNT, group, "s", "us-east-1", "secret");
        asUser(policy(LOGS), user -> assertUnreadable(user, group));
        asUser(ALLOWED, user -> assertReadable(user, group));
    }

    /** "All previously ingested data that was encrypted with the KMS key remains encrypted with the KMS key." */
    @Test
    void anEventNeedsTheKeyItWasStoredUnderOnceTheLogGroupHasAnotherOrNone() throws Exception {
        String first = key();
        String next = key();
        String group = group(first);
        store(group, "secret");
        asUser(denied("kms:Decrypt", first), user -> {
            user.associateKmsKey(r -> r.logGroupName(group).kmsKeyId(next));
            assertUnreadable(user, group);
            user.disassociateKmsKey(r -> r.logGroupName(group));
            assertUnreadable(user, group);
            // Those it does not reach are not decrypted.
            assertTrue(user.getLogEvents(r -> r.logGroupName(group).logStreamName("s").endTime(1L)).events().isEmpty());
        });
        asUser(denied("kms:Decrypt", next), user -> assertReadable(user, group));
    }

    @Test
    void anAliasIsStoredAsTheKeyItNames() throws Exception {
        String key = key();
        String other = key();
        String alias = "alias/logs-" + UUID.randomUUID();
        kms(kms -> kms.createAlias(r -> r.aliasName(alias).targetKeyId(key)));
        String group = group("arn:aws:kms:us-east-1:" + ACCOUNT + ":" + alias);
        store(group, "secret");
        kms(kms -> kms.updateAlias(r -> r.aliasName(alias).targetKeyId(other)));
        asUser(denied("kms:Decrypt", key), user -> {
            assertEquals(key, keyOf(user, group));
            assertUnreadable(user, group);
        });
        asUser(denied("kms:Decrypt", other), user -> assertReadable(user, group));
    }

    @Test
    void theRequestsNameTheLogGroupAndCloudWatchLogs() throws Exception {
        String key = key();
        String group = group(key);
        String other = group(key);
        store(group, "secret");
        store(other, "secret");
        String conditions = "\"kms:ViaService\":\"logs.us-east-1.amazonaws.com\","
                + "\"aws:CalledViaLast\":\"logs.amazonaws.com\"";
        asUser(policy(LOGS, allowed("kms:*", key, conditions + ",\"kms:EncryptionContext:aws:logs:arn\":\""
                + GROUP_ARN + group + "\"")), user -> {
            assertReadable(user, group);
            put(user, group, "more");
            assertUnreadable(user, other);
            assertDenied("kms:", () -> put(user, other, "refused"));
        });
        asUser(policy(LOGS, allowed("kms:DescribeKey", key, conditions)), user ->
                user.associateKmsKey(r -> r.logGroupName(group).kmsKeyId(key)));
        asUser(policy(LOGS, allowed("kms:*", key, "\"kms:ViaService\":\"s3.us-east-1.amazonaws.com\"")), user -> {
            assertUnreadable(user, group);
            assertDenied("kms:DescribeKey", () -> user.associateKmsKey(r -> r.logGroupName(group).kmsKeyId(key)));
        });
    }

    /** A key in another account needs its own policy to allow the caller's account as well as the caller's policies. */
    @Test
    void anotherAccountsKeyNeedsItsPolicyToAllowTheCaller() throws Exception {
        AccessKey owner = SignedIamUsers.createUser(iam, cleanup, OWNER,
                "logs-kms-owner-" + UUID.randomUUID().toString().substring(0, 8), "p", ALLOWED);
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), owner.getAccessKeyId(),
                owner.getSecretAccessKey(), Region.US_EAST_1, endpoint)) {
            String key = kms.createKey(r -> r.policy(keyPolicy(OWNER, USE, "*"))).keyMetadata().arn();
            String group = group(null);
            asUser(ALLOWED, user -> assertDenied("kms:DescribeKey",
                    () -> user.associateKmsKey(r -> r.logGroupName(group).kmsKeyId(key))));

            String sharing = keyPolicy(OWNER, USE, "*").replace("\"arn:aws:iam::" + OWNER + ":root\"",
                    "[\"arn:aws:iam::" + OWNER + ":root\",\"arn:aws:iam::" + ACCOUNT + ":root\"]");
            kms.putKeyPolicy(r -> r.keyId(key).policy(sharing));
            asUser(ALLOWED, user -> {
                user.associateKmsKey(r -> r.logGroupName(group).kmsKeyId(key));
                put(user, group, "secret");
                assertReadable(user, group);
            });
            asUser(policy(LOGS), user -> assertUnreadable(user, group));

            kms.putKeyPolicy(r -> r.keyId(key).policy(keyPolicy(OWNER, USE, "*")));
            asUser(ALLOWED, user -> {
                assertUnreadable(user, group);
                assertDenied("kms:", () -> put(user, group, "refused"));
            });
        }
    }

    /**
     * "If you revoke CloudWatch Logs access to an associated key or delete an associated KMS key, your encrypted data in
     * CloudWatch Logs can no longer be retrieved."
     */
    @Test
    void theKeyPolicyMustLetCloudWatchLogsUseTheKeyForTheLogGroup() throws Exception {
        String key = key();
        String group = group(key);
        store(group, "secret");
        String unassociated = group(null);
        Consumer<String> keyPolicy = document -> kms(kms -> kms.putKeyPolicy(r -> r.keyId(key).policy(document)));
        asUser(ALLOWED, user -> {
            // Only for another log group.
            keyPolicy.accept(keyPolicy(ACCOUNT, USE, GROUP_ARN + unassociated));
            assertDenied("KMS key", () -> messages(user, group));
            assertDenied("KMS key", () -> user.associateKmsKey(r -> r.logGroupName(group).kmsKeyId(key)));
            user.associateKmsKey(r -> r.logGroupName(unassociated).kmsKeyId(key));

            // What the guide leaves an old key: enough to read with, not to associate.
            keyPolicy.accept(keyPolicy(ACCOUNT, "\"kms:Decrypt\"", "*"));
            assertReadable(user, group);
            assertDenied("KMS key", () -> user.associateKmsKey(r -> r.logGroupName(group).kmsKeyId(key)));

            keyPolicy.accept(keyPolicy(ACCOUNT, null, "*"));
            assertDenied("KMS key", () -> messages(user, group));
            assertDenied("KMS key", () -> user.filterLogEvents(r -> r.logGroupName(group)));
            assertDenied("KMS key", () -> query(user, group));
            assertDenied("KMS key", () -> user.createLogGroup(r -> r.logGroupName(name()).kmsKeyId(key)));
        });
    }

    /**
     * "If you attempt to associate a KMS key with a log group but the KMS key does not exist or the KMS key is
     * disabled, you receive an InvalidParameterException error", and "if the key is later disabled, then CloudWatch
     * Logs is unable to read the logs that were encrypted with that key", disassociated or not.
     */
    @Test
    void aKeyKmsDoesNotUseRefusesAssociatingItAndReadingWhatItEncrypted() throws Exception {
        String key = key();
        String group = group(key);
        store(group, "secret");
        String detached = group(key);
        store(detached, "secret");
        String[] asymmetric = new String[1];
        kms(kms -> {
            asymmetric[0] = kms.createKey(r -> r.keySpec(KeySpec.RSA_2048).keyUsage(KeyUsageType.ENCRYPT_DECRYPT)
                    .policy(keyPolicy(ACCOUNT, USE, "*"))).keyMetadata().arn();
            kms.disableKey(r -> r.keyId(key));
        });
        String missing = key.substring(0, key.lastIndexOf('/') + 1) + UUID.randomUUID();
        asUser(ALLOWED, user -> {
            user.disassociateKmsKey(r -> r.logGroupName(detached));
            for (String each : List.of(group, detached)) {
                assertInvalid(() -> messages(user, each));
                assertInvalid(() -> user.filterLogEvents(r -> r.logGroupName(each)));
                assertInvalid(() -> query(user, each));
            }
            for (String each : List.of(key, asymmetric[0], missing, key.replace("us-east-1", "eu-west-1"))) {
                assertInvalid(() -> user.createLogGroup(r -> r.logGroupName(name()).kmsKeyId(each)));
                assertInvalid(() -> user.associateKmsKey(r -> r.logGroupName(detached).kmsKeyId(each)));
            }
            assertEquals("ResourceNotFoundException", assertThrows(CloudWatchLogsException.class,
                    () -> user.associateKmsKey(r -> r.logGroupName(name()).kmsKeyId(missing))).awsErrorDetails()
                    .errorCode());
        });
    }

    private static void assertReadable(CloudWatchLogsClient user, String group) {
        assertEquals("secret", messages(user, group).getFirst());
        assertEquals("secret", user.filterLogEvents(r -> r.logGroupName(group)).events().getFirst().message());
        query(user, group);
    }

    private static void assertUnreadable(CloudWatchLogsClient user, String group) {
        assertDenied("kms:Decrypt", () -> messages(user, group));
        assertDenied("kms:Decrypt", () -> user.getLogEvents(r -> r.logGroupIdentifier(GROUP_ARN + group)
                .logStreamName("s")));
        assertDenied("kms:Decrypt", () -> user.filterLogEvents(r -> r.logGroupName(group)));
        // A pattern matching nothing would still tell the caller what the events do not hold.
        assertDenied("kms:Decrypt", () -> user.filterLogEvents(r -> r.logGroupName(group).filterPattern("absent")));
        assertDenied("kms:Decrypt", () -> query(user, group));
    }

    /**
     * "To associate an AWS KMS key with the log group, specify the ARN of that KMS key here", which "requires no
     * interruption" to change. A stack's log group has its key like any other, so CloudWatch Logs has to be allowed it.
     */
    @Test
    void aStacksLogGroupHasTheKeyItsTemplateDeclares() throws Exception {
        String key = key();
        String next = key();
        String[] shut = new String[1];
        String disabled = key();
        kms(kms -> {
            shut[0] = kms.createKey(r -> r.policy(keyPolicy(ACCOUNT, null, null))).keyMetadata().arn();
            kms.disableKey(r -> r.keyId(disabled));
        });
        try (CloudFormationClient stacks = AwsTestClients.create(CloudFormationClient.builder(), "test",
                Region.US_EAST_1, endpoint)) {
            for (String refused : List.of(shut[0], disabled, "alias/" + UUID.randomUUID())) {
                String group = name();
                String stack = "logs-kms-" + UUID.randomUUID();
                cleanup.register(() -> stacks(admin -> admin.deleteStack(r -> r.stackName(stack))));
                stacks.createStack(r -> r.stackName(stack).templateBody(template(group, refused)));
                CfnStackWaits.awaitStatus(stacks, stack, "ROLLBACK_COMPLETE");
                asAdmin(admin -> assertTrue(admin.describeLogGroups(r -> r.logGroupNamePrefix(group)).logGroups()
                        .isEmpty()));
            }

            String group = name();
            String stack = "logs-kms-" + UUID.randomUUID();
            cleanup.register(() -> stacks(admin -> admin.deleteStack(r -> r.stackName(stack))));
            stacks.createStack(r -> r.stackName(stack).templateBody(template(group, key)));
            CfnStackWaits.awaitStatus(stacks, stack, "CREATE_COMPLETE");
            asAdmin(admin -> {
                assertEquals(key, keyOf(admin, group));
                admin.createLogStream(r -> r.logGroupName(group).logStreamName("s"));
            });
            store(group, "secret");
            asUser(denied("kms:Decrypt", key), user -> assertUnreadable(user, group));

            stacks.updateStack(r -> r.stackName(stack).templateBody(template(group, next)));
            CfnStackWaits.awaitStatus(stacks, stack, "UPDATE_COMPLETE");
            asAdmin(admin -> assertEquals(next, keyOf(admin, group)));

            stacks.updateStack(r -> r.stackName(stack).templateBody(template(group, null)));
            CfnStackWaits.awaitStatus(stacks, stack, "UPDATE_COMPLETE");
            asAdmin(admin -> {
                assertEquals(null, keyOf(admin, group));
                assertReadable(admin, group);
            });
        }
    }

    private void stacks(Consumer<CloudFormationClient> body) {
        try (CloudFormationClient admin = AwsTestClients.create(CloudFormationClient.builder(), "test",
                Region.US_EAST_1, endpoint)) {
            body.accept(admin);
        }
    }

    private static void assertDenied(String said, Runnable call) {
        CloudWatchLogsException refused = assertThrows(CloudWatchLogsException.class, call::run);
        assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
        assertTrue(refused.getMessage().contains(said), refused.getMessage());
    }

    private static void assertInvalid(Runnable call) {
        assertEquals("InvalidParameterException", assertThrows(CloudWatchLogsException.class, call::run)
                .awsErrorDetails().errorCode());
    }

    private static List<String> messages(CloudWatchLogsClient user, String group) {
        return user.getLogEvents(r -> r.logGroupName(group).logStreamName("s").startFromHead(true)).events().stream()
                .map(event -> event.message()).toList();
    }

    /** The template of a stack holding {@code group}, encrypted with {@code key}, or as Logs does for null. */
    private static String template(String group, String key) {
        return "{\"Resources\":{\"Group\":{\"Type\":\"AWS::Logs::LogGroup\",\"Properties\":{\"LogGroupName\":\"" + group
                + "\"" + (key == null ? "" : ",\"KmsKeyId\":\"" + key + "\"") + "}}}}";
    }

    private static String query(CloudWatchLogsClient user, String group) {
        long now = Instant.now().getEpochSecond();
        return user.startQuery(r -> r.logGroupName(group).startTime(now - 3600).endTime(now + 3600)
                .queryString("fields @message")).queryId();
    }

    private static void put(CloudWatchLogsClient user, String group, String message) {
        user.putLogEvents(r -> r.logGroupName(group).logStreamName("s").logEvents(InputLogEvent.builder()
                .timestamp(Instant.now().toEpochMilli()).message(message).build()));
    }

    private static String keyOf(CloudWatchLogsClient user, String group) {
        return user.describeLogGroups(r -> r.logGroupNamePrefix(group)).logGroups().getFirst().kmsKeyId();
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

    /** A policy allowing every CloudWatch Logs and KMS action, and denying {@code action} on {@code key}. */
    private static String denied(String action, String key) {
        return policy(LOGS, allowed("kms:*", "*"), "{\"Effect\":\"Deny\",\"Action\":\"" + action + "\",\"Resource\":\""
                + key + "\"}");
    }

    /** The guide's key policy: the account's own, and {@code actions} for CloudWatch Logs on {@code groupArn}. */
    private static String keyPolicy(String account, String actions, String groupArn) {
        String root = "{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"arn:aws:iam::" + account
                + ":root\"},\"Action\":\"kms:*\",\"Resource\":\"*\"}";
        return actions == null ? policy(root) : policy(root, "{\"Effect\":\"Allow\",\"Principal\":{\"Service\":"
                + "\"logs.us-east-1.amazonaws.com\"},\"Action\":[" + actions + "],\"Resource\":\"*\",\"Condition\":"
                + "{\"ArnLike\":{\"kms:EncryptionContext:aws:logs:arn\":\""
                + ("*".equals(groupArn) ? "arn:aws:logs:us-east-1:*:*" : groupArn) + "\"}}}");
    }

    private void asUser(String policy, Consumer<CloudWatchLogsClient> body) throws Exception {
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "logs-kms-", "p", policy);
                CloudWatchLogsClient client = AwsTestClients.create(CloudWatchLogsClient.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            body.accept(client);
        }
    }

    private void kms(Consumer<KmsClient> body) {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "test", Region.US_EAST_1, endpoint)) {
            body.accept(kms);
        }
    }

    private String key() {
        String[] key = new String[1];
        kms(kms -> key[0] = kms.createKey(r -> r.policy(keyPolicy(ACCOUNT, USE, "*"))).keyMetadata().arn());
        return key[0];
    }

    private static String name() {
        return "/kms/" + UUID.randomUUID();
    }

    /** A log group with a stream {@code s}, encrypted with {@code key}, or as CloudWatch Logs does for null. */
    private String group(String key) {
        String group = name();
        asAdmin(admin -> {
            admin.createLogGroup(r -> r.logGroupName(group).kmsKeyId(key));
            admin.createLogStream(r -> r.logGroupName(group).logStreamName("s"));
        });
        return group;
    }

    private void store(String group, String message) {
        asAdmin(admin -> put(admin, group, message));
    }

    private void asAdmin(Consumer<CloudWatchLogsClient> body) {
        try (CloudWatchLogsClient admin = AwsTestClients.create(CloudWatchLogsClient.builder(), "test",
                Region.US_EAST_1, endpoint)) {
            body.accept(admin);
        }
    }
}
