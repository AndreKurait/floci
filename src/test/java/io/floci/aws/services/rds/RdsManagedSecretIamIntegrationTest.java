package io.floci.aws.services.rds;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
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
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBCluster;
import software.amazon.awssdk.services.rds.model.DBInstance;
import software.amazon.awssdk.services.rds.model.RdsException;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;

import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With IAM enforcement on, whoever has RDS manage a master password needs the Secrets Manager and KMS permissions AWS
 * documents for it, and a request refused for one of them changes nothing.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class RdsManagedSecretIamIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String CREATE_SECRET = "secretsmanager:CreateSecret";
    private static final String TAG_RESOURCE = "secretsmanager:TagResource";
    private static final String ROTATE_SECRET = "secretsmanager:RotateSecret";
    private static final String DESCRIBE_KEY = "kms:DescribeKey";
    private static final List<String> KEY_ACTIONS =
            List.of(DESCRIBE_KEY, "kms:CreateGrant", "kms:GenerateDataKey", "kms:Decrypt");
    private static final String RDS_SECRETS = "arn:aws:secretsmanager:us-east-1:" + ACCOUNT + ":secret:rds!*";
    private static final String STORE = statement("Allow", CREATE_SECRET, RDS_SECRETS) + ","
            + statement("Allow", TAG_RESOURCE, RDS_SECRETS);

    @Inject
    KmsService kms;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private RdsClient root;
    private SecretsManagerClient secrets;
    private String user;
    private RdsClient caller;
    private String id;

    @BeforeEach
    void setUp() {
        root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1);
        secrets = AwsTestClients.create(SecretsManagerClient.builder(), ACCOUNT, Region.US_EAST_1);
        user = uniqueName("rds-");
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user);
        caller = AwsTestClients.create(RdsClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
        id = uniqueName("managed-");
    }

    @AfterEach
    void tearDown() {
        root.describeDBInstances().dbInstances().stream()
                .filter(instance -> id.equals(instance.dbInstanceIdentifier()))
                .forEach(instance -> root.deleteDBInstance(request -> request.dbInstanceIdentifier(id)
                        .skipFinalSnapshot(true)));
        root.describeDBClusters().dbClusters().stream()
                .filter(cluster -> id.equals(cluster.dbClusterIdentifier()))
                .forEach(cluster -> root.deleteDBCluster(request -> request.dbClusterIdentifier(id)
                        .skipFinalSnapshot(true)));
        root.close();
        caller.close();
        secrets.close();
    }

    @Test
    void creatingAClusterThatManagesItsPasswordNeedsThePermissionsToStoreIt() {
        assertNeedsThePermissionsToStoreIt(() -> createCluster(caller, null));

        allow(STORE, statement("Allow", DESCRIBE_KEY, "*"));
        assertStored(createCluster(caller, null).masterUserSecret().secretArn());
    }

    @Test
    void creatingAnInstanceThatManagesItsPasswordNeedsThePermissionsToStoreIt() {
        assertNeedsThePermissionsToStoreIt(() -> createInstance(null));

        allow(STORE, statement("Allow", DESCRIBE_KEY, "*"));
        assertStored(createInstance(null).masterUserSecret().secretArn());
    }

    @Test
    void creatingAClusterWithACustomerManagedKeyNeedsTheKey() {
        String key = key();
        assertNeedsTheKey(key, () -> createCluster(caller, key));

        allowKey(key);
        DBCluster cluster = createCluster(caller, key);
        assertStored(cluster.masterUserSecret().secretArn());
        assertEquals(key, cluster.masterUserSecret().kmsKeyId());
    }

    @Test
    void aDisabledKeyIsRefusedAsRdsRefusesAKey() {
        String key = key();
        RequestScopes.runAs(ACCOUNT, REGION, () -> kms.disableKey(key, REGION));
        allowKey(key);

        assertKeyRefused(key, () -> createCluster(caller, key));
        assertKeyRefused(key, () -> createInstance(key));
        assertNothingCreated();
    }

    @Test
    void aPolicyOnTheKeyOfTheSecretAppliesToTheKeyTheRequestNames() {
        String denied = key();
        String other = key();
        for (String condition : List.of("secretsmanager:KmsKeyId", "secretsmanager:KmsKeyArn")) {
            allow(STORE, statement("Allow", "kms:*", "*"), """
                    {"Effect": "Deny", "Action": "%s", "Resource": "*",
                     "Condition": {"StringEquals": {"%s": "%s"}}}
                    """.formatted(CREATE_SECRET, condition, denied));

            assertDenied(CREATE_SECRET, () -> createCluster(caller, denied));
            assertDenied(CREATE_SECRET, () -> createInstance(denied));
            assertNothingCreated();
        }
        // The key's ID names it too, and its ARN is the same.
        assertDenied(CREATE_SECRET, () -> createCluster(caller, denied.substring(denied.lastIndexOf('/') + 1)));
        assertNothingCreated();

        assertEquals(other, createCluster(caller, other).masterUserSecret().kmsKeyId());
    }

    /** The secret is made with RDS's tags on it, which are its own as the permissions to make it are checked. */
    @Test
    void aPolicyOnTheTagsOfTheSecretAppliesToTheTagsItIsMadeWith() {
        String tagged = """
                {"Effect": "%s", "Action": "%s", "Resource": "*",
                 "Condition": {"StringLike": {"aws:ResourceTag/aws:rds:primaryDBClusterArn": "*:cluster:%s"}}}
                """;
        String describe = statement("Allow", DESCRIBE_KEY, "*");
        for (String action : List.of(TAG_RESOURCE, CREATE_SECRET)) {
            allow(STORE, describe, tagged.formatted("Deny", action, id));
            assertDenied(action, () -> createCluster(caller, null));
            assertNothingCreated();
        }

        String tagging = tagged.formatted("Allow", TAG_RESOURCE, id);
        allow(tagging, tagged.formatted("Allow", CREATE_SECRET, "other"), describe);
        assertDenied(CREATE_SECRET, () -> createCluster(caller, null));
        assertNothingCreated();
        allow(tagging, tagged.formatted("Allow", CREATE_SECRET, id), describe);
        assertStored(createCluster(caller, null).masterUserSecret().secretArn());
    }

    @Test
    void creatingAnInstanceWithACustomerManagedKeyNeedsTheKey() {
        String key = key();
        assertNeedsTheKey(key, () -> createInstance(key));

        allowKey(key);
        DBInstance instance = createInstance(key);
        assertStored(instance.masterUserSecret().secretArn());
        assertEquals(key, instance.masterUserSecret().kmsKeyId());
    }

    @Test
    void havingAClusterManageItsPasswordLaterNeedsTheSamePermissions() {
        root.createDBCluster(request -> request.dbClusterIdentifier(id).engine("aurora-postgresql")
                .masterUsername("dbadmin").masterUserPassword("the-first-password"));
        String key = key();
        Runnable manage = () -> caller.modifyDBCluster(request -> request.dbClusterIdentifier(id)
                .manageMasterUserPassword(true).masterUserSecretKmsKeyId(key)
                .enableIAMDatabaseAuthentication(true).applyImmediately(true));

        allow();
        assertDenied(TAG_RESOURCE, manage);
        for (String action : KEY_ACTIONS) {
            allow(STORE, statement("Allow", "kms:*", "*"), statement("Deny", action, key));
            assertKeyRefused(key, manage);
        }
        assertNull(cluster().masterUserSecret());
        assertNotEquals(Boolean.TRUE, cluster().iamDatabaseAuthenticationEnabled());
        assertTrue(storedSecrets().isEmpty());

        allowKey(key);
        manage.run();
        assertStored(cluster().masterUserSecret().secretArn());
    }

    @Test
    void rotatingAManagedPasswordNeedsThePermissionToRotateItsSecret() {
        String secret = createCluster(root, null).masterUserSecret().secretArn();
        String first = value(secret);
        Runnable rotate = () -> caller.modifyDBCluster(request -> request.dbClusterIdentifier(id)
                .rotateMasterUserPassword(true).applyImmediately(true));

        allow();
        assertDenied(ROTATE_SECRET, rotate);
        allow(statement("Allow", ROTATE_SECRET, "*"), statement("Deny", ROTATE_SECRET, secret));
        assertDenied(ROTATE_SECRET, rotate);
        assertEquals(first, value(secret));

        allow(statement("Allow", ROTATE_SECRET, secret));
        rotate.run();
        assertNotEquals(first, value(secret));
    }

    @Test
    void havingAnInstanceManageOrRotateItsPasswordLaterNeedsTheSamePermissions() {
        root.createDBInstance(request -> request.dbInstanceIdentifier(id).engine("postgres")
                .dbInstanceClass("db.t4g.small").allocatedStorage(20).masterUsername("dbadmin")
                .masterUserPassword("the-first-password"));
        String key = key();
        Runnable manage = () -> caller.modifyDBInstance(request -> request.dbInstanceIdentifier(id)
                .manageMasterUserPassword(true).masterUserSecretKmsKeyId(key)
                .enableIAMDatabaseAuthentication(true).applyImmediately(true));
        Runnable rotate = () -> caller.modifyDBInstance(request -> request.dbInstanceIdentifier(id)
                .rotateMasterUserPassword(true).applyImmediately(true));

        allow();
        assertDenied(TAG_RESOURCE, manage);
        for (String action : KEY_ACTIONS) {
            allow(STORE, statement("Allow", "kms:*", "*"), statement("Deny", action, key));
            assertKeyRefused(key, manage);
        }
        assertNull(instance().masterUserSecret());
        assertNotEquals(Boolean.TRUE, instance().iamDatabaseAuthenticationEnabled());
        assertTrue(storedSecrets().isEmpty());

        allowKey(key);
        manage.run();
        String secret = instance().masterUserSecret().secretArn();
        assertStored(secret);
        assertEquals(key, instance().masterUserSecret().kmsKeyId());

        String first = value(secret);
        assertDenied(ROTATE_SECRET, rotate);
        assertEquals(first, value(secret));
        allow(statement("Allow", ROTATE_SECRET, secret));
        rotate.run();
        assertNotEquals(first, value(secret));
    }

    @Test
    void movingAManagedPasswordToAnotherKeyNeedsThatKey() {
        DBCluster cluster = createCluster(root, null);
        String secret = cluster.masterUserSecret().secretArn();
        String firstKey = cluster.masterUserSecret().kmsKeyId();
        String first = value(secret);
        String key = key();
        Runnable move = () -> caller.modifyDBCluster(request -> request.dbClusterIdentifier(id)
                .masterUserSecretKmsKeyId(key).enableIAMDatabaseAuthentication(true).applyImmediately(true));

        for (String action : KEY_ACTIONS) {
            allow(statement("Allow", "kms:*", "*"), statement("Deny", action, key));
            assertKeyRefused(key, move);
        }
        assertEquals(firstKey, cluster().masterUserSecret().kmsKeyId());
        assertNotEquals(Boolean.TRUE, cluster().iamDatabaseAuthenticationEnabled());
        assertNull(secrets.describeSecret(request -> request.secretId(secret)).kmsKeyId());

        allowKey(key);
        move.run();
        assertEquals(key, cluster().masterUserSecret().kmsKeyId());
        assertEquals(key, secrets.describeSecret(request -> request.secretId(secret)).kmsKeyId());
        assertEquals(first, value(secret));
    }

    @Test
    void aPasswordTheCallerSetsNeedsNoneOfThem() {
        allow();
        caller.createDBCluster(request -> request.dbClusterIdentifier(id).engine("aurora-postgresql")
                .masterUsername("dbadmin").masterUserPassword("the-first-password"));

        assertNull(cluster().masterUserSecret());
    }

    private void assertNeedsThePermissionsToStoreIt(Runnable create) {
        String describe = statement("Allow", DESCRIBE_KEY, "*");
        allow(statement("Allow", CREATE_SECRET, RDS_SECRETS), describe);
        assertDenied(TAG_RESOURCE, create);
        allow(statement("Allow", TAG_RESOURCE, RDS_SECRETS), describe);
        assertDenied(CREATE_SECRET, create);
        allow(STORE);
        assertKeyRefused("alias/aws/secretsmanager", create);
        assertNothingCreated();
    }

    private void assertNeedsTheKey(String key, Runnable create) {
        for (String action : KEY_ACTIONS) {
            allow(STORE, statement("Allow", "kms:*", "*"), statement("Deny", action, key));
            assertKeyRefused(key, create);
        }
        assertNothingCreated();
    }

    private static void assertDenied(String action, Runnable call) {
        RdsException refused = assertThrows(RdsException.class, call::run);
        assertEquals("AccessDenied", refused.awsErrorDetails().errorCode());
        assertEquals(403, refused.statusCode());
        assertTrue(refused.awsErrorDetails().errorMessage().contains(action), refused.getMessage());
    }

    private static void assertKeyRefused(String key, Runnable call) {
        RdsException refused = assertThrows(RdsException.class, call::run);
        assertEquals("KMSKeyNotAccessibleFault", refused.awsErrorDetails().errorCode());
        assertEquals(400, refused.statusCode());
        assertTrue(refused.awsErrorDetails().errorMessage().contains(key), refused.getMessage());
    }

    private void assertNothingCreated() {
        assertTrue(root.describeDBInstances().dbInstances().stream()
                .noneMatch(instance -> id.equals(instance.dbInstanceIdentifier())));
        assertTrue(root.describeDBClusters().dbClusters().stream()
                .noneMatch(cluster -> id.equals(cluster.dbClusterIdentifier())));
        assertTrue(storedSecrets().isEmpty());
    }

    private void assertStored(String secret) {
        assertEquals(List.of(secret), storedSecrets());
        assertTrue(value(secret).contains("\"password\""));
    }

    /** The secrets tagged with the database this test makes, those scheduled for deletion included. */
    private List<String> storedSecrets() {
        return secrets.listSecretsPaginator(request -> request.includePlannedDeletion(true)).stream()
                .flatMap(page -> page.secretList().stream())
                .filter(secret -> secret.tags().stream().anyMatch(tag -> tag.value().endsWith(":" + id)))
                .map(secret -> secret.arn()).toList();
    }

    /** Gives the calling user RDS's own permissions and {@code statements}, replacing what it had. */
    private void allow(String... statements) {
        String own = statement("Allow", "rds:*", "*");
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "rds",
                policyOf(statements.length == 0 ? own : own + "," + String.join(",", statements)));
    }

    /** What AWS documents for a password managed under the customer managed key {@code key}, and no more. */
    private void allowKey(String key) {
        allow(STORE, KEY_ACTIONS.stream().map(action -> statement("Allow", action, key))
                .reduce((left, right) -> left + "," + right).orElseThrow());
    }

    private DBCluster createCluster(RdsClient client, String key) {
        return client.createDBCluster(request -> request.dbClusterIdentifier(id).engine("aurora-postgresql")
                .masterUsername("dbadmin").manageMasterUserPassword(true).masterUserSecretKmsKeyId(key)).dbCluster();
    }

    private DBInstance createInstance(String key) {
        return caller.createDBInstance(request -> request.dbInstanceIdentifier(id).engine("postgres")
                .dbInstanceClass("db.t4g.small").allocatedStorage(20).masterUsername("dbadmin")
                .manageMasterUserPassword(true).masterUserSecretKmsKeyId(key)).dbInstance();
    }

    private DBCluster cluster() {
        return root.describeDBClusters(request -> request.dbClusterIdentifier(id)).dbClusters().getFirst();
    }

    private DBInstance instance() {
        return root.describeDBInstances(request -> request.dbInstanceIdentifier(id)).dbInstances().getFirst();
    }

    /** A customer managed key of the account, whose default policy leaves who may use it to IAM policies. */
    private String key() {
        return RequestScopes.callAs(ACCOUNT, REGION, () -> kms.createKey("rds", REGION).getArn());
    }

    private String value(String secret) {
        return secrets.getSecretValue(request -> request.secretId(secret)).secretString();
    }
}
