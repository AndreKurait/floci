package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.ServiceKeyTestSupport;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.CloudWatchLogsException;
import software.amazon.awssdk.services.cloudwatchlogs.model.InputLogEvent;
import software.amazon.awssdk.services.cloudwatchlogs.model.InvalidParameterException;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KeySpec;
import software.amazon.awssdk.services.kms.model.KeyUsageType;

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
class CloudWatchLogsKmsIamIntegrationTest extends ServiceKeyTestSupport<CloudWatchLogsClient> {

    /** What the guide's key policy allows CloudWatch Logs. */
    private static final String USE = "\"kms:Encrypt\",\"kms:Decrypt\",\"kms:ReEncrypt*\",\"kms:GenerateDataKey*\","
            + "\"kms:Describe*\"";

    private final String groupArn = "arn:aws:logs:us-east-1:" + account.id() + ":log-group:";

    @Inject
    ContainerLogStreamer containerLogs;

    CloudWatchLogsKmsIamIntegrationTest() {
        super(CloudWatchLogsClient::builder, "logs:*");
    }

    @Test
    void associatingAKeyNeedsDescribeKeyOnIt() {
        String key = key();
        String group = group(null);
        String created = name();
        for (String policy : List.of(service(), denied("kms:DescribeKey", key))) {
            asUser(policy, user -> {
                assertDenied("kms:DescribeKey", () -> user.createLogGroup(r -> r.logGroupName(created).kmsKeyId(key)));
                assertDenied("kms:DescribeKey", () -> user.associateKmsKey(r -> r.logGroupName(group).kmsKeyId(key)));
                assertDenied("kms:DescribeKey",
                        () -> user.associateKmsKey(r -> r.resourceIdentifier(groupArn + group).kmsKeyId(key)));
                assertTrue(user.describeLogGroups(r -> r.logGroupNamePrefix(created)).logGroups().isEmpty());
                assertEquals(null, keyOf(user, group));
            });
        }
        asUser(service(allowed("kms:DescribeKey", key)), user -> {
            user.createLogGroup(r -> r.logGroupName(created).kmsKeyId(key));
            user.associateKmsKey(r -> r.logGroupName(group).kmsKeyId(key));
            assertEquals(key, keyOf(user, created));
            assertEquals(key, keyOf(user, group));
        });
    }

    @Test
    void readingEncryptedEventsNeedsDecryptOnTheKey() {
        String key = key();
        String group = group(key);
        store(group, "secret");
        for (String policy : List.of(service(), denied("kms:Decrypt", key))) {
            asUser(policy, user -> assertUnreadable(user, group));
        }
        asUser(service(allowed("kms:Decrypt", key)), user -> assertReadable(user, group));
        // CloudWatch Logs' own encryption needs nothing of AWS KMS.
        String plain = group(null);
        store(plain, "secret");
        asUser(service(), user -> assertReadable(user, plain));
    }

    /** The guide names no action a write needs apart from a read, so only a caller allowed none of them is refused. */
    @Test
    void writingEncryptedEventsNeedsOneOfTheKeysPermissions() {
        String key = key();
        String group = group(key);
        for (String policy : List.of(service(), denied("kms:*", key),
                service(allowed("kms:DescribeKey", key)))) {
            asUser(policy, user -> assertDenied("kms:", () -> put(user, group, "refused")));
        }
        asUser(service(allowed("kms:GenerateDataKey", key)), user -> put(user, group, "stored"));
        asUser(service(), user -> put(user, group(null), "stored"));
        asUser(everything(), user -> assertEquals(List.of("stored"), messages(user, group)));
    }

    /**
     * What a container logs, a function's and the {@code awslogs} driver's among them, is delivered for no caller: the
     * AWS Lambda and Amazon ECS guides give the role the CloudWatch Logs actions its logs need and no AWS KMS one.
     */
    @Test
    void whatAContainerLogsReachesAnEncryptedLogGroupWhateverItsRoleMayDo() {
        String group = group(key());
        containerLogs.ensureLogGroupAndStreamForAccount(account.id(), group, "s", "us-east-1");
        containerLogs.streamToCloudWatchLogsForAccount(account.id(), group, "s", "us-east-1", "secret");
        asUser(service(), user -> assertUnreadable(user, group));
        asUser(everything(), user -> assertReadable(user, group));
    }

    /** "All previously ingested data that was encrypted with the KMS key remains encrypted with the KMS key." */
    @Test
    void anEventNeedsTheKeyItWasStoredUnderOnceTheLogGroupHasAnotherOrNone() {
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
    void anAliasIsStoredAsTheKeyItNames() {
        String key = key();
        String other = key();
        String alias = "alias/logs-" + UUID.randomUUID();
        kms.createAlias(r -> r.aliasName(alias).targetKeyId(key));
        String group = group("arn:aws:kms:us-east-1:" + account.id() + ":" + alias);
        store(group, "secret");
        kms.updateAlias(r -> r.aliasName(alias).targetKeyId(other));
        asUser(denied("kms:Decrypt", key), user -> {
            assertEquals(key, keyOf(user, group));
            assertUnreadable(user, group);
        });
        asUser(denied("kms:Decrypt", other), user -> assertReadable(user, group));
    }

    @Test
    void theRequestsNameTheLogGroupAndCloudWatchLogs() {
        String key = key();
        String group = group(key);
        String other = group(key);
        store(group, "secret");
        store(other, "secret");
        String conditions = "\"kms:ViaService\":\"logs.us-east-1.amazonaws.com\","
                + "\"aws:CalledViaLast\":\"logs.amazonaws.com\"";
        asUser(service(allowed("kms:*", key, conditions + ",\"kms:EncryptionContext:aws:logs:arn\":\""
                + groupArn + group + "\"")), user -> {
            assertReadable(user, group);
            put(user, group, "more");
            assertUnreadable(user, other);
            assertDenied("kms:", () -> put(user, other, "refused"));
        });
        asUser(service(allowed("kms:DescribeKey", key, conditions)), user ->
                user.associateKmsKey(r -> r.logGroupName(group).kmsKeyId(key)));
        asUser(service(allowed("kms:*", key, "\"kms:ViaService\":\"s3.us-east-1.amazonaws.com\"")), user -> {
            assertUnreadable(user, group);
            assertDenied("kms:DescribeKey", () -> user.associateKmsKey(r -> r.logGroupName(group).kmsKeyId(key)));
        });
    }

    /** A key in another account needs its own policy to allow the caller's account as well as the caller's policies. */
    @Test
    void anotherAccountsKeyNeedsItsPolicyToAllowTheCaller() {
        KmsClient keys = owner.client(KmsClient.builder());
        String key = keys.createKey(r -> r.policy(keyPolicy(USE, "*", owner))).keyMetadata().arn();
        String group = group(null);
        asUser(everything(), user -> assertDenied("kms:DescribeKey",
                () -> user.associateKmsKey(r -> r.logGroupName(group).kmsKeyId(key))));

        keys.putKeyPolicy(r -> r.keyId(key).policy(keyPolicy(USE, "*", owner, account)));
        asUser(everything(), user -> {
            user.associateKmsKey(r -> r.logGroupName(group).kmsKeyId(key));
            put(user, group, "secret");
            assertReadable(user, group);
        });
        asUser(service(), user -> assertUnreadable(user, group));

        keys.putKeyPolicy(r -> r.keyId(key).policy(keyPolicy(USE, "*", owner)));
        asUser(everything(), user -> {
            assertUnreadable(user, group);
            assertDenied("kms:", () -> put(user, group, "refused"));
        });
    }

    /**
     * "If you revoke CloudWatch Logs access to an associated key or delete an associated KMS key, your encrypted data in
     * CloudWatch Logs can no longer be retrieved."
     */
    @Test
    void theKeyPolicyMustLetCloudWatchLogsUseTheKeyForTheLogGroup() {
        String key = key();
        String group = group(key);
        store(group, "secret");
        String unassociated = group(null);
        Consumer<String> keyPolicy = document -> kms.putKeyPolicy(r -> r.keyId(key).policy(document));
        asUser(everything(), user -> {
            // Only for another log group.
            keyPolicy.accept(keyPolicy(USE, groupArn + unassociated, account));
            assertDenied("KMS key", () -> messages(user, group));
            assertDenied("KMS key", () -> user.associateKmsKey(r -> r.logGroupName(group).kmsKeyId(key)));
            user.associateKmsKey(r -> r.logGroupName(unassociated).kmsKeyId(key));

            // What the guide leaves an old key: enough to read with, not to associate.
            keyPolicy.accept(keyPolicy("\"kms:Decrypt\"", "*", account));
            assertReadable(user, group);
            assertDenied("KMS key", () -> user.associateKmsKey(r -> r.logGroupName(group).kmsKeyId(key)));

            keyPolicy.accept(keyPolicy(account));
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
    void aKeyKmsDoesNotUseRefusesAssociatingItAndReadingWhatItEncrypted() {
        String key = key();
        String group = group(key);
        store(group, "secret");
        String detached = group(key);
        store(detached, "secret");
        String asymmetric = kms.createKey(r -> r.keySpec(KeySpec.RSA_2048).keyUsage(KeyUsageType.ENCRYPT_DECRYPT)
                .policy(keyPolicy(USE, "*", account))).keyMetadata().arn();
        kms.disableKey(r -> r.keyId(key));
        String missing = key.substring(0, key.lastIndexOf('/') + 1) + UUID.randomUUID();
        asUser(everything(), user -> {
            user.disassociateKmsKey(r -> r.logGroupName(detached));
            for (String each : List.of(group, detached)) {
                assertInvalid(() -> messages(user, each));
                assertInvalid(() -> user.filterLogEvents(r -> r.logGroupName(each)));
                assertInvalid(() -> query(user, each));
            }
            for (String each : List.of(key, asymmetric, missing, key.replace("us-east-1", "eu-west-1"))) {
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

    private void assertUnreadable(CloudWatchLogsClient user, String group) {
        assertDenied("kms:Decrypt", () -> messages(user, group));
        assertDenied("kms:Decrypt", () -> user.getLogEvents(r -> r.logGroupIdentifier(groupArn + group)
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
    void aStacksLogGroupHasTheKeyItsTemplateDeclares() {
        String key = key();
        String next = key();
        String disabled = key();
        String shut = kms.createKey(r -> r.policy(keyPolicy(account))).keyMetadata().arn();
        kms.disableKey(r -> r.keyId(disabled));
        CloudFormationClient stacks = account.client(CloudFormationClient.builder());
        for (String refused : List.of(shut, disabled, "alias/" + UUID.randomUUID())) {
            String group = name();
            String stack = "logs-kms-" + UUID.randomUUID();
            stacks.createStack(r -> r.stackName(stack).templateBody(template(group, refused)));
            CfnStackWaits.awaitStatus(stacks, stack, "ROLLBACK_COMPLETE");
            assertTrue(admin.describeLogGroups(r -> r.logGroupNamePrefix(group)).logGroups()
                    .isEmpty());
        }

        String group = name();
        String stack = "logs-kms-" + UUID.randomUUID();
        stacks.createStack(r -> r.stackName(stack).templateBody(template(group, key)));
        CfnStackWaits.awaitStatus(stacks, stack, "CREATE_COMPLETE");
        assertEquals(key, keyOf(admin, group));
        admin.createLogStream(r -> r.logGroupName(group).logStreamName("s"));
        store(group, "secret");
        asUser(denied("kms:Decrypt", key), user -> assertUnreadable(user, group));

        stacks.updateStack(r -> r.stackName(stack).templateBody(template(group, next)));
        CfnStackWaits.awaitStatus(stacks, stack, "UPDATE_COMPLETE");
        assertEquals(next, keyOf(admin, group));

        stacks.updateStack(r -> r.stackName(stack).templateBody(template(group, null)));
        CfnStackWaits.awaitStatus(stacks, stack, "UPDATE_COMPLETE");
        assertEquals(null, keyOf(admin, group));
        assertReadable(admin, group);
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

    /** The guide's key policy: {@code accounts}, and {@code actions} for CloudWatch Logs on {@code groupArn}. */
    private static String keyPolicy(String actions, String groupArn, TestAccount... accounts) {
        return IamTestPolicies.both(keyPolicy(accounts), EnforcementFixtures.policyOf("""
                {"Effect":"Allow","Principal":{"Service":"logs.us-east-1.amazonaws.com"},"Action":[%s],"Resource":"*",
                  "Condition":{"ArnLike":{"kms:EncryptionContext:aws:logs:arn":"%s"}}}"""
                .formatted(actions, "*".equals(groupArn) ? "arn:aws:logs:us-east-1:*:*" : groupArn)));
    }

    @Override
    protected String key() {
        return kms.createKey(r -> r.policy(keyPolicy(USE, "*", account))).keyMetadata().arn();
    }

    private static String name() {
        return "/kms/" + UUID.randomUUID();
    }

    /** A log group with a stream {@code s}, encrypted with {@code key}, or as CloudWatch Logs does for null. */
    private String group(String key) {
        String group = name();
        admin.createLogGroup(r -> r.logGroupName(group).kmsKeyId(key));
        admin.createLogStream(r -> r.logGroupName(group).logStreamName("s"));
        return group;
    }

    private void store(String group, String message) {
        put(admin, group, message);
    }

}
