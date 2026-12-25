package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KeyState;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** With IAM enforcement on, a stack turns the rotation of a new key on, or the key off, only for whoever may. */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class CloudFormationKmsKeyAccessIntegrationTest {

    private static final String ROTATE = "kms:EnableKeyRotation";
    private static final String DISABLE = "kms:DisableKey";
    private static final String DELETE = "kms:ScheduleKeyDeletion";
    private static final String STACKS = statement("Allow", "cloudformation:*", "*");
    private static final String CREATES = STACKS + "," + statement("Allow", "kms:CreateKey", "*");
    private static final String CREATES_AND_DELETES = CREATES + "," + statement("Allow", DELETE, "*");
    private static final String ROTATED = "\"EnableKeyRotation\": true";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = uniqueName("key-access-");
    private CloudFormationClient root;
    private CloudFormationClient caller;
    private KmsClient kms;
    private String user;

    @BeforeEach
    void setUp() {
        root = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
        kms = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1);
        user = uniqueName("cfn-");
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user);
        caller = AwsTestClients.create(CloudFormationClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
    }

    @AfterEach
    void tearDown() {
        CfnStackWaits.deleteStack(root, name);
        root.close();
        caller.close();
        kms.close();
    }

    /** The API pages have them as "kms:EnableKeyRotation (key policy)" and "kms:ScheduleKeyDeletion (key policy)". */
    @Test
    void theKeyPolicyOfTheTemplateAllowsWhatTheCallersOwnPoliciesDoNot() {
        assertRefused(CREATES, ROTATED, "," + keyStatement("Allow", DELETE), ROTATE);
        String key = create(CREATES, ROTATED, "," + keyStatement("Allow", "kms:*"));
        assertTrue(kms.getKeyRotationStatus(request -> request.keyId(key)).keyRotationEnabled());
    }

    @Test
    void aDenyInTheKeyPolicyOrTheCallersRefusesTheRotation() {
        String everyKey = CREATES + "," + statement("Allow", "kms:*", "*");
        assertRefused(everyKey, ROTATED, "," + keyStatement("Deny", ROTATE), ROTATE);
        assertRefused(everyKey + "," + statement("Deny", ROTATE, "*"), ROTATED,
                "," + keyStatement("Allow", "kms:*"), ROTATE);
        create(everyKey, ROTATED, "");
    }

    @Test
    void theRotationIsCheckedWithItsPeriod() {
        String upToAYear = CREATES + "," + statement("Allow", "kms:*", "*") + """
                ,{"Effect": "Deny", "Action": "kms:EnableKeyRotation", "Resource": "*",
                 "Condition": {"NumericGreaterThan": {"kms:RotationPeriodInDays": "365"}}}""";
        assertRefused(upToAYear, ROTATED + ", \"RotationPeriodInDays\": 2000", "", ROTATE);
        create(upToAYear, ROTATED + ", \"RotationPeriodInDays\": 180", "");
    }

    @Test
    void aKeyIsMadeDisabledOnlyByWhoMayDisableIt() {
        String disabled = "\"Enabled\": false";
        assertRefused(CREATES_AND_DELETES, disabled, "", DISABLE);
        String key = create(CREATES, disabled, "," + keyStatement("Allow", "kms:*"));
        assertEquals(KeyState.DISABLED, state(key));
    }

    /** The key is there before it is turned off, and the rollback deletes it only where that is allowed. */
    @Test
    void aKeyThatFailedIsDeletedOnlyByWhoMay() {
        deploy(CREATES, "\"Enabled\": false", "", "ROLLBACK_FAILED");
        assertStays(DISABLE);
        deploy(CREATES_AND_DELETES, "\"Enabled\": false", "," + keyStatement("Deny", DELETE), "ROLLBACK_FAILED");
        assertStays(DISABLE);
        // Nothing fails once it may be turned off. The tear-down deletes this stack.
        String key = create(CREATES + "," + statement("Allow", DISABLE, "*"), "\"Enabled\": false", "");
        assertEquals(KeyState.DISABLED, state(key));
    }

    /** CreateKey takes what the switches are when they are off, or on, by default. */
    @Test
    void aKeyThatIsAsCreateKeyMakesItNeedsNothingElse() {
        create(CREATES, "\"Enabled\": true, \"EnableKeyRotation\": false", "");
    }

    /** Each setting has an action of its own, which an update needs for the ones it changes, so the others stay. */
    @Test
    void anUpdateLeavesTheSettingsOfAKeyThatItDoesNotChange() {
        String settings = ROTATED + ", \"RotationPeriodInDays\": 180, \"Enabled\": true,"
                + "\"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}], \"Description\": ";
        String keyUser = "," + keyStatement("Allow", "kms:CreateGrant");
        root.createStack(request -> request.stackName(name).templateBody(template(settings + "\"one\"", keyUser)));
        CfnStackWaits.awaitStatus(root, name, "CREATE_COMPLETE");
        String key = keyId();
        String outside = policyOf(keyStatement("Allow", "kms:ListGrants") + "," + keyOwner());
        kms.disableKeyRotation(request -> request.keyId(key));
        kms.putKeyPolicy(request -> request.keyId(key).policy(outside));
        kms.tagResource(request -> request.keyId(key).tags(tag -> tag.tagKey("team").tagValue("blue")));
        kms.disableKey(request -> request.keyId(key));
        allow(STACKS + "," + statement("Allow", "kms:UpdateKeyDescription", "*"));

        update(settings + "\"two\"", keyUser, "UPDATE_COMPLETE");

        assertEquals("two", kms.describeKey(request -> request.keyId(key)).keyMetadata().description());
        assertEquals(KeyState.DISABLED, state(key));
        assertFalse(kms.getKeyRotationStatus(request -> request.keyId(key)).keyRotationEnabled());
        assertEquals(outside, kms.getKeyPolicy(request -> request.keyId(key)).policy());
        assertEquals("blue", kms.listResourceTags(request -> request.keyId(key)).tags().stream()
                .filter(tag -> "team".equals(tag.tagKey())).findFirst().orElseThrow().tagValue());

        kms.enableKey(request -> request.keyId(key));
        String longer = settings.replace("180", "200") + "\"two\"";
        update(longer, keyUser, "UPDATE_ROLLBACK_COMPLETE");
        assertFalse(kms.getKeyRotationStatus(request -> request.keyId(key)).keyRotationEnabled());

        allow(STACKS + "," + statement("Allow", ROTATE, "*"));
        update(longer, keyUser, "UPDATE_COMPLETE");
        assertEquals(200, kms.getKeyRotationStatus(request -> request.keyId(key)).rotationPeriodInDays());
        assertEquals(outside, kms.getKeyPolicy(request -> request.keyId(key)).policy());
    }

    /** The key is left to be deleted, as one cannot be removed outright. */
    private void assertRefused(String statements, String properties, String keyStatements, String action) {
        deploy(statements, properties, keyStatements, "ROLLBACK_COMPLETE");
        assertEquals(KeyState.PENDING_DELETION, state(refusedKey("CREATE_FAILED", action)));
        CfnStackWaits.deleteStack(root, name);
    }

    private void assertStays(String action) {
        String key = refusedKey("CREATE_FAILED", action);
        assertEquals(key, refusedKey("DELETE_FAILED", DELETE));
        assertEquals(KeyState.ENABLED, state(key));
        CfnStackWaits.deleteStack(root, name);
        assertEquals(KeyState.PENDING_DELETION, state(key));
    }

    /** The key whose newest event of {@code status} says that {@code action} was refused. */
    private String refusedKey(String status, String action) {
        StackEvent refused = root.describeStackEvents(request -> request.stackName(name)).stackEvents().stream()
                .filter(event -> "Key".equals(event.logicalResourceId())
                        && status.equals(event.resourceStatusAsString())).findFirst().orElseThrow();
        assertTrue(refused.resourceStatusReason().contains(action), refused::resourceStatusReason);
        return refused.physicalResourceId();
    }

    private String create(String statements, String properties, String keyStatements) {
        deploy(statements, properties, keyStatements, "CREATE_COMPLETE");
        return keyId();
    }

    private String keyId() {
        return root.describeStackResource(request -> request.stackName(name).logicalResourceId("Key"))
                .stackResourceDetail().physicalResourceId();
    }

    private void allow(String statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "stacks",
                policyOf(statements));
    }

    private void deploy(String statements, String properties, String keyStatements, String status) {
        allow(statements);
        caller.createStack(request -> request.stackName(name).templateBody(template(properties, keyStatements)));
        CfnStackWaits.awaitStatus(root, name, status);
    }

    private void update(String properties, String keyStatements, String status) {
        caller.updateStack(request -> request.stackName(name).templateBody(template(properties, keyStatements)));
        CfnStackWaits.awaitStatus(root, name, status);
    }

    private static String template(String properties, String keyStatements) {
        return """
                {"Resources": {"Key": {"Type": "AWS::KMS::Key", "Properties": {"KeyPolicy": %s, %s}}}}"""
                .formatted(policyOf(keyOwner() + keyStatements), properties);
    }

    private static String keyOwner() {
        return """
                {"Effect": "Allow", "Principal": {"AWS": "arn:aws:iam::%s:root"}, "Action": "kms:*", "Resource": "*"}"""
                .formatted(ACCOUNT);
    }

    private String keyStatement(String effect, String action) {
        return """
                {"Effect": "%s", "Principal": {"AWS": "arn:aws:iam::%s:user/%s"}, "Action": "%s", "Resource": "*"}"""
                .formatted(effect, ACCOUNT, user, action);
    }

    private KeyState state(String key) {
        return kms.describeKey(request -> request.keyId(key)).keyMetadata().keyState();
    }
}
