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

import java.util.ArrayList;
import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With IAM enforcement on, whoever creates a Custom Event Bus under a customer managed key needs the KMS permissions
 * the Custom Event Bus guide gives: EventBridge validates the key with kms:DescribeKey and sets up the bus's key with
 * kms:GenerateDataKeyWithoutPlaintext, kms:ReEncryptFrom, kms:ReEncryptTo and kms:Decrypt, all with the caller's
 * credentials, and refuses the create with AccessDeniedException when one of them is missing.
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
    void creatingABusWithoutACustomerManagedKeyNeedsNoKeyPermission() {
        allow();
        buses.add(caller.createEventBus(request -> request.name(uniqueName("bus-"))).eventBusArn());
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
        return RequestScopes.callAs(ACCOUNT, REGION, () -> kms.createKey("bus", REGION).getArn());
    }
}
