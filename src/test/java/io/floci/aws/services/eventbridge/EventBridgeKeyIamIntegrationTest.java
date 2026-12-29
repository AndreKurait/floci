package io.floci.aws.services.eventbridge;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.KmsKeyFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.EventBridgeException;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KeySpec;
import software.amazon.awssdk.services.kms.model.KeyUsageType;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With IAM enforcement on, whoever gives an event bus, an archive or a connection a customer managed key needs what AWS
 * lists for the request on that key, and the key's policy has to let EventBridge use it for an event bus or an archive.
 * A request refused for either makes and changes nothing, and a stack is asked as its caller is. A connection needs the
 * permissions of AWS Secrets Manager on its secret too.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EventBridgeKeyIamIntegrationTest {

    private static final String EVENTS = "events.amazonaws.com";
    private static final String DESCRIBE_KEY = "kms:DescribeKey";
    private static final String ENCRYPTS_A_BUS = "aws:events:event-bus:arn";

    /** What AWS lists for each request, in the order the permissions are asked for. */
    private static List<String> needed(EventBridgeKeyRequest request) {
        return switch (request) {
            case CREATE_EVENT_BUS, UPDATE_EVENT_BUS -> List.of("kms:GenerateDataKeyWithoutPlaintext", "kms:Decrypt",
                    "kms:Encrypt", "kms:ReEncryptFrom", "kms:ReEncryptTo", DESCRIBE_KEY);
            case CREATE_ARCHIVE, CREATE_CONNECTION -> List.of(DESCRIBE_KEY, "kms:GenerateDataKey", "kms:Decrypt");
            case UPDATE_ARCHIVE -> List.of(DESCRIBE_KEY, "kms:GenerateDataKey", "kms:Decrypt", "kms:ReEncryptTo",
                    "kms:ReEncryptFrom");
            case UPDATE_CONNECTION -> List.of("kms:Decrypt", DESCRIBE_KEY, "kms:Encrypt", "kms:GenerateDataKey");
        };
    }

    /** What the guide's key policy for an event bus or an archive gives EventBridge. */
    private static List<String> neededByEventBridge(EventBridgeKeyRequest request) {
        return switch (request) {
            case CREATE_EVENT_BUS, UPDATE_EVENT_BUS -> List.of("kms:GenerateDataKey", "kms:Decrypt", DESCRIBE_KEY);
            default -> List.of("kms:GenerateDataKey", "kms:Decrypt", "kms:ReEncryptFrom", "kms:ReEncryptTo",
                    DESCRIBE_KEY);
        };
    }

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(780000000000L, 789999999999L));
    private final String user = uniqueName("encrypts");
    private final String name = uniqueName("keyed");
    private String accessKeyId;
    private EventBridgeClient root;
    private EventBridgeClient caller;
    private KmsClient kms;
    private String key;

    @BeforeEach
    void open() {
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(account, "iam"), user);
        accessKeyId = credentials.accessKeyId();
        root = AwsTestClients.create(EventBridgeClient.builder(), account, Region.US_EAST_1);
        caller = AwsTestClients.create(EventBridgeClient.builder(), accessKeyId, credentials.secretAccessKey(),
                Region.US_EAST_1);
        kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1);
        key = key();
    }

    @AfterEach
    void deleteWhatWasMade() {
        EventBridgeKeyRequest.deleteAll(root);
        root.close();
        caller.close();
        kms.close();
    }

    // Catches: something encrypted for a caller who may not use the key, or one of the permissions not asked for.
    @ParameterizedTest
    @EnumSource
    void whoeverNamesAKeyNeedsWhatAwsListsOnIt(EventBridgeKeyRequest request) {
        request.prepare(root, name);
        for (String missing : needed(request)) {
            allow(statement("Allow", without(needed(request), missing), key),
                    statement("Allow", missing, key + "-other"));
            assertNotAllowed(request, missing);
        }
        allow(statement("Allow", needed(request), key));
        request.send(caller, name, key);
        assertEquals(key, request.keyOf(root, name));
    }

    // Catches: a condition on the service the key is used through, or on what is encrypted, not held against the
    // requests.
    @ParameterizedTest
    @EnumSource
    void theKeyIsUsedThroughTheServiceForWhatIsEncrypted(EventBridgeKeyRequest request) {
        boolean connection = request == EventBridgeKeyRequest.CREATE_CONNECTION
                || request == EventBridgeKeyRequest.UPDATE_CONNECTION;
        String through = like("kms:ViaService", (connection ? "secretsmanager" : "events") + ".%s.amazonaws.com");
        String encrypts = like("kms:EncryptionContext:" + (connection ? "SecretARN" : ENCRYPTS_A_BUS), "%s");
        String holder = request.encrypts(account, name);
        String describes = statement("Allow", DESCRIBE_KEY, key);
        request.prepare(root, name);
        for (String refusing : List.of(through.formatted("us-west-2"), encrypts.formatted(holder + "-other"))) {
            allow(describes, onlyWith(refusing));
            assertNotAllowed(request, without(needed(request), DESCRIBE_KEY).getFirst());
        }
        allow(describes, onlyWith(through.formatted("us-east-1") + "," + encrypts.formatted(holder)));
        request.send(caller, name, key);
        assertEquals(key, request.keyOf(root, name));
    }

    // Catches: a permission asked for where no key is named.
    @ParameterizedTest
    @EnumSource
    void aRequestWithoutAKeyNeedsNothingOfAwsKms(EventBridgeKeyRequest request) {
        request.prepare(root, name);
        allow();
        request.send(caller, name, null);
        assertNull(request.keyOf(root, name));
    }

    // Catches: a key taken that EventBridge itself has no use of, or one of its permissions not read from the policy.
    @ParameterizedTest
    @EnumSource(names = {"CREATE_EVENT_BUS", "UPDATE_EVENT_BUS", "CREATE_ARCHIVE", "UPDATE_ARCHIVE"})
    void theKeyPolicyHasToLetEventBridgeUseTheKey(EventBridgeKeyRequest request) {
        request.prepare(root, name);
        allow(statement("Allow", "kms:*", "*"));
        putKeyPolicy(KmsKeyFixtures.defaultPolicy(account));
        assertRefusedForEventBridge(request, "GenerateDataKey");
        for (String missing : neededByEventBridge(request)) {
            putKeyPolicy(KmsKeyFixtures.allowing(account, EVENTS, without(neededByEventBridge(request), missing)));
            assertRefusedForEventBridge(request, missing.substring("kms:".length()));
        }
        putKeyPolicy(KmsKeyFixtures.allowing(account, EVENTS, neededByEventBridge(request)));
        request.send(caller, name, key);
        assertEquals(key, request.keyOf(root, name));
    }

    // Catches: one of the conditions of the guide's key policies not held against EventBridge's requests, for an event
    // bus or for an archive of one.
    @ParameterizedTest
    @EnumSource(names = {"CREATE_EVENT_BUS", "UPDATE_EVENT_BUS", "CREATE_ARCHIVE", "UPDATE_ARCHIVE"})
    void theConditionsOfTheGuidesKeyPoliciesHold(EventBridgeKeyRequest request) {
        String bus = request.encrypts(account, name);
        String encrypts = like("kms:EncryptionContext:" + ENCRYPTS_A_BUS, "%s");
        String source = like("aws:SourceArn", "%s");
        String sourceAccount = like("aws:SourceAccount", "%s");
        request.prepare(root, name);
        allow(statement("Allow", "kms:*", "*"));
        for (String refusing : List.of(encrypts.formatted(bus + "-other"), source.formatted(bus + "-other"),
                sourceAccount.formatted("000000000000"))) {
            putKeyPolicy(eventBridgeOnlyWith(refusing));
            assertRefusedForEventBridge(request, "GenerateDataKey");
        }
        putKeyPolicy(eventBridgeOnlyWith(String.join(",", encrypts.formatted(bus), source.formatted(bus),
                sourceAccount.formatted(account))));
        request.send(caller, name, key);
        assertEquals(key, request.keyOf(root, name));
    }

    // Catches: a connection refused for a key policy that names no service. AWS Secrets Manager uses the key for
    // whoever makes the connection.
    @ParameterizedTest
    @EnumSource(names = {"CREATE_CONNECTION", "UPDATE_CONNECTION"})
    void aConnectionsKeyIsUsedForItsCallerAlone(EventBridgeKeyRequest request) {
        putKeyPolicy(KmsKeyFixtures.defaultPolicy(account));
        request.prepare(root, name);
        allow(statement("Allow", needed(request), key));
        request.send(caller, name, key);
        assertEquals(key, request.keyOf(root, name));
    }

    // Catches: a connection whose secret is made or written for a caller who may not, one of the permissions not asked
    // for.
    @ParameterizedTest
    @EnumSource(names = {"CREATE_CONNECTION", "UPDATE_CONNECTION"})
    void aConnectionNeedsThePermissionsOnItsSecret(EventBridgeKeyRequest request) {
        List<String> onSecret = List.of(request == EventBridgeKeyRequest.CREATE_CONNECTION
                ? "secretsmanager:CreateSecret" : "secretsmanager:UpdateSecret", "secretsmanager:GetSecretValue",
                "secretsmanager:PutSecretValue");
        String secret = request.encrypts(account, name);
        request.prepare(root, name);
        for (String missing : onSecret) {
            allowAlone("events:*", statement("Allow", without(onSecret, missing), secret),
                    statement("Allow", missing, secret.replace(name, name + "-other")));
            EventBridgeException refused = refusal(request, null);
            assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
            assertEquals(400, refused.statusCode());
            assertTrue(refused.awsErrorDetails().errorMessage().contains(
                    refused(missing, secret.substring(0, secret.length() - 1))), refused.getMessage());
            assertUntouched(request, missing);
        }
        allowAlone("events:*", statement("Allow", onSecret, secret));
        request.send(caller, name, null);
        assertTrue(request.isMade(root, name));
    }

    // Catches: a new value of a connection encrypted with the key it has for a caller who may not use the key, or the
    // key asked for where the value stays.
    @Test
    void anotherValueUnderTheKeyOfAConnectionNeedsThePermissionsOnTheKey() {
        EventBridgeKeyRequest.CREATE_CONNECTION.send(root, name, key);
        List<String> needed = needed(EventBridgeKeyRequest.CREATE_CONNECTION);
        for (String missing : needed) {
            allow(statement("Allow", without(needed, missing), key));
            EventBridgeException refused = assertThrows(EventBridgeException.class, () -> giveAnotherValue("refused"));
            assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
            assertTrue(refused.awsErrorDetails().errorMessage().contains(refused(missing, key)), refused.getMessage());
            assertNull(root.describeConnection(read -> read.name(name)).description());
        }
        allow();
        caller.updateConnection(update -> update.name(name).description("the same value"));
        allow(statement("Allow", needed, key));
        giveAnotherValue("changed");
        assertEquals("changed", root.describeConnection(read -> read.name(name)).description());
    }

    // Catches: a connection refused to a user with AWS's own policy for EventBridge.
    @Test
    void theManagedPolicyForEventBridgeIsEnoughForAConnection() {
        EnforcementFixtures.query(RestAssured.port, auth(account, "iam"), "AttachUserPolicy", "UserName", user,
                "PolicyArn", "arn:aws:iam::aws:policy/AmazonEventBridgeFullAccess").statusCode(200);
        EventBridgeKeyRequest.CREATE_CONNECTION.send(caller, name, null);
        EventBridgeKeyRequest.UPDATE_CONNECTION.send(caller, name, null);
    }

    // Catches: a key taken off an event bus by whoever may not use it.
    @Test
    void takingTheKeyOffAnEventBusNeedsThePermissionsOnIt() {
        EventBridgeKeyRequest update = EventBridgeKeyRequest.UPDATE_EVENT_BUS;
        EventBridgeKeyRequest.CREATE_EVENT_BUS.send(root, name, key);
        for (String missing : needed(update)) {
            allow(statement("Allow", without(needed(update), missing), key));
            EventBridgeException refused = refusal(update, "");
            assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
            assertTrue(refused.awsErrorDetails().errorMessage().contains(refused(missing, key)), refused.getMessage());
            assertEquals(key, update.keyOf(root, name));
        }
        allow(statement("Allow", needed(update), key));
        update.send(caller, name, "");
        assertNull(update.keyOf(root, name));
        allow();
        update.send(caller, name, "");
    }

    // Catches: a key that isn't there, can't encrypt, is disabled or is another Region's taken for a caller allowed
    // everything.
    @ParameterizedTest
    @EnumSource
    void aKeyThatCannotBeUsedIsRefused(EventBridgeKeyRequest request) {
        request.prepare(root, name);
        allow(statement("Allow", "kms:*", "*"));
        String asymmetric = kms.createKey(create -> create.keySpec(KeySpec.RSA_2048)
                .keyUsage(KeyUsageType.ENCRYPT_DECRYPT).policy(usedByEvents())).keyMetadata().arn();
        String disabled = key();
        kms.disableKey(disable -> disable.keyId(disabled));
        for (String unusable : List.of("alias/none", asymmetric, disabled, key.replace("us-east-1", "us-west-2"))) {
            EventBridgeException refused = refusal(request, unusable);
            assertEquals("ValidationException", refused.awsErrorDetails().errorCode());
            assertTrue(refused.awsErrorDetails().errorMessage().startsWith("Parameter "), refused.getMessage());
            assertUntouched(request, unusable);
        }
    }

    // Catches: a stack that gives a key its caller may not use, one asked for a key its update leaves, or a rollback
    // that is stopped by, or skips, the key it puts back.
    @ParameterizedTest
    @EnumSource(names = {"CREATE_EVENT_BUS", "CREATE_ARCHIVE", "CREATE_CONNECTION"})
    void aStackNeedsThemOfItsCaller(EventBridgeKeyRequest request) {
        String stacks = auth(account, "cloudformation");
        String other = key();
        request.prepare(root, name);

        allow();
        deploy("CreateStack", request, key, "first", "");
        assertEquals("ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(name, stacks).status());
        String reason = CfnStackWaits.failedResourceReason(name, stacks);
        assertTrue(reason.contains(refused(needed(request).getFirst(), key)), reason);
        assertFalse(request.isMade(root, name));
        CfnStackWaits.deleteStack(name, stacks);

        allow(statement("Allow", needed(request), key));
        deploy("CreateStack", request, key, "first", "");
        CfnStackWaits.awaitStatus(name, "CREATE_COMPLETE", stacks);
        assertEquals(key, request.keyOf(root, name));

        allow();
        deploy("UpdateStack", request, key, "second", "");
        CfnStackWaits.awaitStatus(name, "UPDATE_COMPLETE", stacks);
        deploy("UpdateStack", request, other, "third", "");
        CfnStackWaits.awaitStatus(name, "UPDATE_ROLLBACK_COMPLETE", stacks);
        assertEquals(key, request.keyOf(root, name));

        allow(statement("Allow", "kms:*", other));
        deploy("UpdateStack", request, other, "third", """
                ,"Fails": {"Type": "AWS::Events::EventBus", "DependsOn": "Made",
                "Properties": {"Description": "has no name"}}""");
        CfnStackWaits.awaitStatus(name, "UPDATE_ROLLBACK_COMPLETE", stacks);
        assertEquals(key, request.keyOf(root, name));
        CfnStackWaits.deleteStack(name, stacks);
    }

    private void deploy(String operation, EventBridgeKeyRequest request, String named, String description,
                        String more) {
        String made = switch (request) {
            case CREATE_EVENT_BUS -> """
                    "AWS::Events::EventBus", "Properties": {"Name": "%1$s\"""";
            case CREATE_ARCHIVE -> """
                    "AWS::Events::Archive", "Properties": {"ArchiveName": "%1$s", "SourceArn": "%2$s\"""";
            default -> """
                    "AWS::Events::Connection", "Properties": {"Name": "%1$s", "AuthorizationType": "API_KEY",
                    "AuthParameters": {"ApiKeyAuthParameters": {"ApiKeyName": "x-orders",
                    "ApiKeyValue": "not-a-key"}}""";
        };
        EnforcementFixtures.query(RestAssured.port, auth(accessKeyId, "cloudformation"), operation, "StackName", name,
                "TemplateBody", "{\"Resources\": {\"Made\": {\"Type\": "
                        + made.formatted(name, request.encrypts(account, name)) + ", \"Description\": \"" + description
                        + "\", \"KmsKeyIdentifier\": \"" + named + "\"}}" + more + "}}").statusCode(200);
    }

    private void assertNotAllowed(EventBridgeKeyRequest request, String action) {
        EventBridgeException refused = refusal(request, key);
        assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
        assertEquals(400, refused.statusCode());
        assertTrue(refused.awsErrorDetails().errorMessage().contains(refused(action, key)), refused.getMessage());
        assertUntouched(request, action);
    }

    /** What AWS answers where the key's policy leaves EventBridge without {@code operation} of AWS KMS. */
    private void assertRefusedForEventBridge(EventBridgeKeyRequest request, String operation) {
        EventBridgeException refused = refusal(request, key);
        if (request == EventBridgeKeyRequest.CREATE_ARCHIVE || request == EventBridgeKeyRequest.UPDATE_ARCHIVE) {
            assertEquals("ValidationException", refused.awsErrorDetails().errorCode());
            assertEquals("KMS returned an access denied exception when calling the " + operation
                    + " API for the key with ARN " + key + ". Please ensure that events.amazonaws.com has permissions "
                    + "to access " + operation + ".", refused.awsErrorDetails().errorMessage());
        } else {
            assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
            assertEquals("Access to call kms:" + operation + " is denied. Reason: events.amazonaws.com is not "
                    + "authorized to perform: kms:" + operation + " on " + key + " because the resource does not exist "
                    + "in this Region, no resource-based policies allow access, or a resource-based policy explicitly "
                    + "denies access", refused.awsErrorDetails().errorMessage());
        }
        assertUntouched(request, operation);
    }

    /** Requires that a refused {@code request} made nothing and gave what it was to change no key. */
    private void assertUntouched(EventBridgeKeyRequest request, String refusedFor) {
        switch (request) {
            case CREATE_EVENT_BUS, CREATE_ARCHIVE, CREATE_CONNECTION -> assertFalse(request.isMade(root, name),
                    refusedFor);
            default -> assertNull(request.keyOf(root, name), refusedFor);
        }
    }

    private EventBridgeException refusal(EventBridgeKeyRequest request, String named) {
        return assertThrows(EventBridgeException.class, () -> request.send(caller, name, named));
    }

    private String refused(String action, String named) {
        return "user/" + user + " is not authorized to perform: " + action + " on resource: " + named;
    }

    private static List<String> without(List<String> actions, String action) {
        return actions.stream().filter(listed -> !listed.equals(action)).toList();
    }

    private static String like(String conditionKey, String value) {
        return "\"" + conditionKey + "\":\"" + value + "\"";
    }

    private static String onlyWith(String condition) {
        return "{\"Effect\":\"Allow\",\"Action\":\"kms:*\",\"Resource\":\"*\",\"Condition\":"
                + "{\"StringLike\":{" + condition + "}}}";
    }

    /** The guide's key policy: EventBridge may describe the key, and use it only where {@code condition} holds. */
    private String eventBridgeOnlyWith(String condition) {
        return policyOf("""
                {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"kms:*","Resource":"*"},
                {"Effect":"Allow","Principal":{"Service":"%s"},"Action":"kms:DescribeKey","Resource":"*"},
                {"Effect":"Allow","Principal":{"Service":"%s"},"Action":["kms:GenerateDataKey","kms:Decrypt",
                  "kms:ReEncrypt*"],"Resource":"*","Condition":{"StringLike":{%s}}}"""
                .formatted(account, EVENTS, EVENTS, condition));
    }

    private String usedByEvents() {
        return KmsKeyFixtures.allowing(account, EVENTS, List.of("kms:*"));
    }

    private void giveAnotherValue(String description) {
        caller.updateConnection(update -> update.name(name).description(description).authParameters(given -> given
                .apiKeyAuthParameters(apiKey -> apiKey.apiKeyName("x-orders").apiKeyValue("another"))));
    }

    private String key() {
        return kms.createKey(create -> create.policy(usedByEvents())).keyMetadata().arn();
    }

    private void putKeyPolicy(String policy) {
        kms.putKeyPolicy(put -> put.keyId(key).policy(policy));
    }

    /** Gives the user the permissions of EventBridge and CloudFormation and {@code statements} alone. */
    private void allow(String... statements) {
        put(statement("Allow", List.of("events:*", "secretsmanager:*", "cloudformation:*"), "*"), statements);
    }

    /** Gives the user {@code own} on everything and {@code statements} alone. */
    private void allowAlone(String own, String... statements) {
        put(statement("Allow", own, "*"), statements);
    }

    private void put(String own, String... statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), user, "only",
                policyOf(statements.length == 0 ? own : own + "," + String.join(",", statements)));
    }
}
