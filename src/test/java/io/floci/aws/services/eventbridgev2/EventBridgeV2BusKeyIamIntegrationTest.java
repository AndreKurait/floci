package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridgev2.EventBridgeV2Client;
import software.amazon.awssdk.services.eventbridgev2.model.EventBridgeV2Exception;
import software.amazon.awssdk.services.eventbridgev2.model.PutEventsResponse;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With IAM enforcement on, whoever creates a Custom Event Bus under a customer managed key, or moves one to another
 * key, needs the KMS permissions the Custom Event Bus guide gives, all with the caller's credentials: kms:DescribeKey
 * to validate the key, kms:GenerateDataKeyWithoutPlaintext, kms:ReEncryptFrom, kms:ReEncryptTo and kms:Decrypt to set
 * up the bus's key, and for a move kms:Decrypt on the current key with kms:Encrypt and kms:Decrypt on the new one. A
 * missing one refuses the request with AccessDeniedException.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EventBridgeV2BusKeyIamIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String DESCRIBE_KEY = "kms:DescribeKey";
    private static final String GENERATE_DATA_KEY = "kms:GenerateDataKeyWithoutPlaintext";
    private static final String RE_ENCRYPT_FROM = "kms:ReEncryptFrom";
    private static final String RE_ENCRYPT_TO = "kms:ReEncryptTo";
    private static final String DECRYPT = "kms:Decrypt";
    private static final String ENCRYPT = "kms:Encrypt";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/EventBusDelivery";
    private static final String PASS_ROLE = "iam:PassRole";
    private static final List<String> CREATE_ACTIONS = List.of(DESCRIBE_KEY, GENERATE_DATA_KEY, RE_ENCRYPT_FROM,
            RE_ENCRYPT_TO, DECRYPT);

    @Inject
    KmsService kms;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private EventBridgeV2Client root;
    private EventBridgeV2Client caller;
    private String user;
    private final List<String> buses = new ArrayList<>();
    private final List<String> subscribers = new ArrayList<>();

    @BeforeEach
    void setUp() {
        root = AwsTestClients.create(EventBridgeV2Client.builder(), ACCOUNT, Region.US_EAST_1);
        user = uniqueName("bus-user-");
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user);
        caller = AwsTestClients.create(EventBridgeV2Client.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
    }

    @AfterEach
    void tearDown() {
        subscribers.forEach(arn -> root.deleteSubscriber(request -> request.subscriberArn(arn)));
        buses.forEach(arn -> root.deleteEventBus(request -> request.eventBusArn(arn)));
        root.close();
        caller.close();
    }

    @Test
    void creatingABusUnderACustomerManagedKeyNeedsEachKeyPermission() {
        String key = key();
        String name = uniqueName("bus-");

        allow();
        for (String action : CREATE_ACTIONS) {
            allow(statement("Allow", "kms:*", "*"), statement("Deny", action, key));
            assertDenied(action, () -> create(name, key));
        }

        allow(allowing(key));
        String arn = create(name, key);
        assertEquals(key, caller.describeEventBus(request -> request.eventBusArn(arn))
                .encryptionConfiguration().kmsKeyIdentifier());
    }

    @Test
    void removingTheKeyNeedsDecryptOnTheCurrentKey() {
        String key = key();
        String arn = root.createEventBus(request -> request.name(uniqueName("bus-"))
                .encryptionConfiguration(encryption -> encryption.kmsKeyIdentifier(key))).eventBusArn();
        buses.add(arn);

        allow(statement("Allow", "kms:*", "*"), statement("Deny", DECRYPT, key));
        assertDenied(DECRYPT, () -> remove(arn));
        assertEquals(key, root.describeEventBus(request -> request.eventBusArn(arn))
                .encryptionConfiguration().kmsKeyIdentifier());

        allow(statement("Allow", DECRYPT, key));
        remove(arn);
        assertNull(root.describeEventBus(request -> request.eventBusArn(arn)).encryptionConfiguration());
    }

    private void remove(String arn) {
        caller.updateEventBus(request -> request.eventBusArn(arn)
                .encryptionConfiguration(encryption -> encryption.kmsKeyIdentifier("")));
    }

    @Test
    void puttingEventsToABusUnderACustomerManagedKeyNeedsTheKeyDecrypt() {
        String key = key();
        String arn = root.createEventBus(request -> request.name(uniqueName("bus-"))
                .encryptionConfiguration(encryption -> encryption.kmsKeyIdentifier(key))).eventBusArn();
        buses.add(arn);

        allow();
        assertDenied(DECRYPT, () -> put(arn));
        allow(statement("Allow", "kms:*", "*"), statement("Deny", DECRYPT, key));
        assertDenied(DECRYPT, () -> put(arn));
        allow(statement("Allow", DECRYPT, key));
        assertEquals(0, put(arn).failedEntryCount());
    }

    private PutEventsResponse put(String arn) {
        return caller.putEvents(request -> request.eventBusArn(arn)
                .entries(entry -> entry.source("app").detailType("order").detail("{\"id\":1}")));
    }

    @Test
    void creatingABusWithoutACustomerManagedKeyNeedsNoKeyPermission() {
        allow();
        buses.add(caller.createEventBus(request -> request.name(uniqueName("bus-"))).eventBusArn());
    }

    @Test
    void movingABusToAnotherKeyNeedsTheCurrentKeyAndTheNewOne() {
        String current = key();
        String next = key();
        String arn = root.createEventBus(request -> request.name(uniqueName("bus-"))
                .encryptionConfiguration(encryption -> encryption.kmsKeyIdentifier(current))).eventBusArn();
        buses.add(arn);

        allow();
        for (String[] denied : List.of(new String[] {DESCRIBE_KEY, next}, new String[] {DECRYPT, current},
                new String[] {ENCRYPT, next}, new String[] {DECRYPT, next})) {
            allow(statement("Allow", "kms:*", "*"), statement("Deny", denied[0], denied[1]));
            assertDenied(denied[0], () -> move(arn, next));
        }

        allow(statement("Allow", DESCRIBE_KEY, next), statement("Allow", DECRYPT, current),
                statement("Allow", ENCRYPT, next), statement("Allow", DECRYPT, next));
        move(arn, next);
        assertEquals(next, caller.describeEventBus(request -> request.eventBusArn(arn))
                .encryptionConfiguration().kmsKeyIdentifier());
    }

    private void move(String arn, String key) {
        caller.updateEventBus(request -> request.eventBusArn(arn)
                .encryptionConfiguration(encryption -> encryption.kmsKeyIdentifier(key)));
    }

    @Test
    void creatingAndUpdatingASubscriberOnABusUnderACustomerManagedKeyNeedsTheKeyDecrypt() {
        String key = key();
        String bus = root.createEventBus(request -> request.name(uniqueName("bus-"))
                .encryptionConfiguration(encryption -> encryption.kmsKeyIdentifier(key))).eventBusArn();
        buses.add(bus);
        String target = queueArn();

        allow(statement("Allow", "kms:*", "*"), statement("Deny", DECRYPT, key), statement("Allow", PASS_ROLE, "*"));
        assertDenied(DECRYPT, () -> subscribe(bus, target));
        allow(statement("Allow", DECRYPT, key), statement("Allow", PASS_ROLE, "*"));
        String subscriber = subscribe(bus, target);

        allow(statement("Allow", "kms:*", "*"), statement("Deny", DECRYPT, key), statement("Allow", PASS_ROLE, "*"));
        assertDenied(DECRYPT, () -> caller.updateSubscriber(request -> request.subscriberArn(subscriber)));
        allow(statement("Allow", DECRYPT, key), statement("Allow", PASS_ROLE, "*"));
        caller.updateSubscriber(request -> request.subscriberArn(subscriber));
    }

    private String subscribe(String bus, String target) {
        String arn = caller.createSubscriber(request -> request.name(uniqueName("sub-")).eventBusArn(bus)
                .invokeConfiguration(invoke -> invoke.targetArn(target).roleArn(ROLE))).subscriberArn();
        subscribers.add(arn);
        return arn;
    }

    private String queueArn() {
        try (SqsClient sqs = AwsTestClients.create(SqsClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            String url = sqs.createQueue(request -> request.queueName(uniqueName("sub-target-"))).queueUrl();
            return sqs.getQueueAttributes(request -> request.queueUrl(url)
                    .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
        }
    }

    private String create(String name, String key) {
        String arn = caller.createEventBus(request -> request.name(name)
                .encryptionConfiguration(encryption -> encryption.kmsKeyIdentifier(key))).eventBusArn();
        buses.add(arn);
        return arn;
    }

    private static void assertDenied(String action, Runnable call) {
        EventBridgeV2Exception refused = assertThrows(EventBridgeV2Exception.class, call::run);
        assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
        assertEquals(403, refused.statusCode());
        assertTrue(refused.awsErrorDetails().errorMessage().contains(action), refused.getMessage());
    }

    /** Gives the calling user EventBridge's own permissions and {@code statements}, replacing what it had. */
    private void allow(String... statements) {
        String own = statement("Allow", "events:*", "*");
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "bus",
                policyOf(statements.length == 0 ? own : own + "," + String.join(",", statements)));
    }

    private static String[] allowing(String key) {
        return CREATE_ACTIONS.stream().map(action -> statement("Allow", action, key)).toArray(String[]::new);
    }

    /** A customer managed key of the account, whose default policy leaves who may use it to IAM policies. */
    private String key() {
        return RequestScopes.callAs(ACCOUNT, REGION,
                () -> kms.createKey("bus", policy(true), Map.of(), REGION).getArn());
    }

    /** A customer managed key whose policy does not let events.amazonaws.com use it. */
    private String ungrantedKey() {
        return RequestScopes.callAs(ACCOUNT, REGION,
                () -> kms.createKey("bus", policy(false), Map.of(), REGION).getArn());
    }

    private static String policy(boolean grantEvents) {
        String admin = "{\"Sid\":\"AccountAdmin\",\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"arn:aws:iam::"
                + ACCOUNT + ":root\"},\"Action\":\"kms:*\",\"Resource\":\"*\"}";
        String events = "{\"Sid\":\"AllowEventBridge\",\"Effect\":\"Allow\",\"Principal\":{\"Service\":"
                + "\"events.amazonaws.com\"},\"Action\":[\"kms:Decrypt\",\"kms:GenerateDataKey\",\"kms:DescribeKey\"],"
                + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"aws:SourceAccount\":\"" + ACCOUNT + "\"}}}";
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + admin + (grantEvents ? "," + events : "") + "]}";
    }

    /** A key policy that does not let events.amazonaws.com use the key refuses the request with AccessDeniedException. */
    private static void assertGrantRefusal(EventBridgeV2Exception refused, String key) {
        assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
        assertTrue(refused.awsErrorDetails().errorMessage().contains(
                "events.amazonaws.com is not authorized to perform: kms:GenerateDataKey on resource: " + key),
                refused.awsErrorDetails().errorMessage());
    }

    @Test
    void createRefusedWhenTheKeyPolicyDoesNotGrantEvents() {
        String key = ungrantedKey();
        String name = uniqueName("bus-");

        allow(statement("Allow", "kms:*", "*"));
        EventBridgeV2Exception refused = assertThrows(EventBridgeV2Exception.class, () -> create(name, key));
        assertGrantRefusal(refused, key);
        assertTrue(root.listEventBuses(request -> request.namePrefix(name)).eventBuses().isEmpty());
    }

    @Test
    void updateToAKeyWhosePolicyDoesNotGrantEventsIsRefusedAndTheBusKeepsItsKey() {
        String key = key();
        String arn = root.createEventBus(request -> request.name(uniqueName("bus-"))
                .encryptionConfiguration(encryption -> encryption.kmsKeyIdentifier(key))).eventBusArn();
        buses.add(arn);
        String ungranted = ungrantedKey();

        allow(statement("Allow", "kms:*", "*"));
        EventBridgeV2Exception refused = assertThrows(EventBridgeV2Exception.class, () -> move(arn, ungranted));
        assertGrantRefusal(refused, ungranted);
        assertEquals(key, root.describeEventBus(request -> request.eventBusArn(arn))
                .encryptionConfiguration().kmsKeyIdentifier());
    }
}
