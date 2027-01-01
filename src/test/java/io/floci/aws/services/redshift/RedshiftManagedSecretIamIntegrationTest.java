package io.floci.aws.services.redshift;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.redshift.container.RedshiftContainerHandle;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessRuntime;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.StubbedMocks;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.redshift.RedshiftClient;
import software.amazon.awssdk.services.redshift.model.Cluster;
import software.amazon.awssdk.services.redshiftserverless.RedshiftServerlessClient;
import software.amazon.awssdk.services.redshiftserverless.model.Namespace;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;

import java.nio.file.Files;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * With IAM enforcement on, whoever has Redshift or Redshift Serverless manage an admin password needs the Secrets
 * Manager and KMS permissions AWS documents for it, and a request refused for one of them changes nothing.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class RedshiftManagedSecretIamIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String UPDATE_SECRET = "secretsmanager:UpdateSecret";
    private static final String DELETE_SECRET = "secretsmanager:DeleteSecret";
    private static final String GET_RANDOM_PASSWORD = "secretsmanager:GetRandomPassword";
    private static final List<String> SECRET_ACTIONS = List.of("secretsmanager:CreateSecret",
            "secretsmanager:TagResource", "secretsmanager:RotateSecret", "secretsmanager:DescribeSecret",
            UPDATE_SECRET, DELETE_SECRET);
    private static final List<String> KEY_ACTIONS =
            List.of("kms:CreateGrant", "kms:RetireGrant", "kms:GenerateDataKey", "kms:Decrypt");
    private static final String REDSHIFT_SECRETS = "arn:aws:secretsmanager:us-east-1:" + ACCOUNT + ":secret:redshift!*";
    private static final String GENERATE = statement("Allow", GET_RANDOM_PASSWORD, "*");
    private static final String STORE = allowEach(SECRET_ACTIONS, REDSHIFT_SECRETS) + "," + GENERATE;

    @InjectMock
    RedshiftContainerManager containers;

    @InjectMock
    RedshiftProxyManager proxies;

    @InjectMock
    RedshiftServerlessRuntime runtime;

    @Inject
    KmsService kms;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private RedshiftClient root;
    private RedshiftServerlessClient serverlessRoot;
    private SecretsManagerClient secrets;
    private String user;
    private RedshiftClient caller;
    private RedshiftServerlessClient serverlessCaller;
    private String id;

    @BeforeEach
    void setUp() {
        containers = StubbedMocks.install(RedshiftContainerManager.class, mock -> {
            when(mock.start(anyString(), anyString(), anyString(), anyString(), any(), any()))
                    .thenReturn(new RedshiftContainerHandle("mock", "warehouse", "localhost", 5432));
        });
        runtime = StubbedMocks.install(RedshiftServerlessRuntime.class, this::stubPasswords);
        root = AwsTestClients.create(RedshiftClient.builder(), ACCOUNT, Region.US_EAST_1);
        serverlessRoot = AwsTestClients.create(RedshiftServerlessClient.builder(), ACCOUNT, Region.US_EAST_1);
        secrets = AwsTestClients.create(SecretsManagerClient.builder(), ACCOUNT, Region.US_EAST_1);
        user = uniqueName("rs-");
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user);
        caller = AwsTestClients.create(RedshiftClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
        serverlessCaller = AwsTestClients.create(RedshiftServerlessClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
        id = uniqueName("managed-");
    }

    @AfterEach
    void tearDown() {
        root.describeClusters().clusters().stream().filter(cluster -> id.equals(cluster.clusterIdentifier()))
                .forEach(cluster -> root.deleteCluster(request -> request.clusterIdentifier(id)
                        .skipFinalClusterSnapshot(true)));
        serverlessRoot.listWorkgroups(request -> request.maxResults(100)).workgroups().stream()
                .filter(workgroup -> id.equals(workgroup.workgroupName()))
                .forEach(workgroup -> serverlessRoot.deleteWorkgroup(request -> request.workgroupName(id)));
        serverlessRoot.listNamespaces(request -> request.maxResults(100)).namespaces().stream()
                .filter(namespace -> id.equals(namespace.namespaceName()))
                .forEach(namespace -> serverlessRoot.deleteNamespace(request -> request.namespaceName(id)));
        root.close();
        serverlessRoot.close();
        secrets.close();
        caller.close();
        serverlessCaller.close();
    }

    @Test
    void creatingAClusterThatManagesItsPasswordNeedsThePermissionsToStoreIt() {
        for (String action : SECRET_ACTIONS) {
            allow(STORE, statement("Deny", action, REDSHIFT_SECRETS));
            assertRefused("DependentServiceAccessDenied", 403, action, () -> createCluster(caller, null));
        }
        allow(allowEach(SECRET_ACTIONS, REDSHIFT_SECRETS));
        assertRefused("DependentServiceAccessDenied", 403, GET_RANDOM_PASSWORD, () -> createCluster(caller, null));
        assertNothingCreated();
        verify(containers, never()).start(anyString(), eq(id), anyString(), anyString(), any(), any());

        allow(STORE);
        String secret = createCluster(caller, null).masterPasswordSecretArn();
        assertTrue(value(secret).contains("\"password\""));
        assertEquals("redshift!" + id, secrets.describeSecret(request -> request.secretId(secret)).name());
    }

    @Test
    void creatingAClusterWithACustomerManagedKeyNeedsTheKey() {
        String key = key();
        for (String action : KEY_ACTIONS) {
            allow(STORE, statement("Allow", "kms:*", "*"), statement("Deny", action, key));
            assertRefused("DependentServiceAccessDenied", 403, action, () -> createCluster(caller, key));
        }
        assertNothingCreated();

        allow(STORE, allowEach(KEY_ACTIONS, key));
        Cluster cluster = createCluster(caller, key);
        assertEquals(key, cluster.masterPasswordSecretKmsKeyId());
        assertTrue(value(cluster.masterPasswordSecretArn()).contains("\"password\""));
    }

    @Test
    void aDisabledKeyIsRefusedAsRedshiftRefusesAKey() {
        String key = key();
        RequestScopes.runAs(ACCOUNT, REGION, () -> kms.disableKey(key, REGION));
        allow(STORE, allowEach(KEY_ACTIONS, key));

        assertRefused("DependentServiceAccessDenied", 403, key + " is disabled", () -> createCluster(caller, key));
        assertRefused("AccessDeniedException", 403, key + " is disabled", () -> createNamespace(serverlessCaller, key));
        assertNothingCreated();
    }

    @Test
    void aGrantPermittedThroughOneOfTheServicesIsNotPermittedThroughTheOther() {
        String key = key();
        String use = allowEach(List.of("kms:GenerateDataKey", "kms:Decrypt"), key);

        allow(STORE, use, grantsThrough("redshift", key));
        assertRefused("AccessDeniedException", 403, "kms:CreateGrant", () -> createNamespace(serverlessCaller, key));
        allow(STORE, use, grantsThrough("redshift-serverless", key));
        assertRefused("DependentServiceAccessDenied", 403, "kms:CreateGrant", () -> createCluster(caller, key));
        assertNothingCreated();

        Namespace namespace = createNamespace(serverlessCaller, key);
        assertEquals(key, namespace.adminPasswordSecretKmsKeyId());
        assertEquals("redshift!" + namespace.namespaceId(), secrets.describeSecret(request ->
                request.secretId(namespace.adminPasswordSecretArn())).name());
        allow(STORE, use, grantsThrough("redshift", key));
        assertEquals(key, createCluster(caller, key).masterPasswordSecretKmsKeyId());
    }

    @Test
    void aPolicyOnTheKeyOfTheSecretAppliesToTheKeyTheRequestNames() {
        String denied = key();
        String other = key();
        String use = allowEach(KEY_ACTIONS, "*");
        allow(STORE, use, denyKey("secretsmanager:CreateSecret", denied), denyKey(UPDATE_SECRET, denied));

        assertRefused("DependentServiceAccessDenied", 403, "secretsmanager:CreateSecret",
                () -> createCluster(caller, denied));
        assertRefused("AccessDeniedException", 403, "secretsmanager:CreateSecret",
                () -> createNamespace(serverlessCaller, denied));
        assertNothingCreated();

        assertEquals(other, createCluster(caller, other).masterPasswordSecretKmsKeyId());
        createNamespace(serverlessCaller, null);
        assertRefused("AccessDeniedException", 403, UPDATE_SECRET, () -> serverlessCaller.updateNamespace(request ->
                request.namespaceName(id).manageAdminPassword(true).adminPasswordSecretKmsKeyId(denied)));
        // The key's ID names it too, and its ARN is the same.
        allow(STORE, use, denyKey(UPDATE_SECRET, denied).replace("KmsKeyId", "KmsKeyArn"));
        assertRefused("AccessDeniedException", 403, UPDATE_SECRET, () -> serverlessCaller.updateNamespace(request ->
                request.namespaceName(id).manageAdminPassword(true)
                        .adminPasswordSecretKmsKeyId(denied.substring(denied.lastIndexOf('/') + 1))));
        assertNull(namespace().adminPasswordSecretKmsKeyId());
        serverlessCaller.updateNamespace(request -> request.namespaceName(id).manageAdminPassword(true)
                .adminPasswordSecretKmsKeyId(other));
        assertEquals(other, namespace().adminPasswordSecretKmsKeyId());
    }

    @Test
    void settingAManagedClusterPasswordNeedsThePermissionToUpdateItsSecret() {
        String key = key();
        String secret = createCluster(root, key).masterPasswordSecretArn();
        String first = value(secret);
        Runnable set = () -> caller.modifyCluster(request -> request.clusterIdentifier(id)
                .masterUserPassword("The-Second-1").nodeType("ra3.xlplus"));

        allow(statement("Allow", "kms:GenerateDataKey", key));
        assertRefused("UnauthorizedOperation", 400, UPDATE_SECRET, set);
        allow(statement("Allow", UPDATE_SECRET, secret));
        assertRefused("UnauthorizedOperation", 400, "kms:GenerateDataKey", set);
        assertEquals(first, value(secret));
        assertEquals("dc2.large", root.describeClusters(request -> request.clusterIdentifier(id)).clusters()
                .getFirst().nodeType());
        verify(containers, never()).alterUserPassword(anyString(), eq(id), anyString(), anyString());

        allow(statement("Allow", UPDATE_SECRET, secret), statement("Allow", "kms:GenerateDataKey", key));
        set.run();
        assertTrue(value(secret).contains("The-Second-1"));
        verify(containers).alterUserPassword(anyString(), eq(id), anyString(), eq("The-Second-1"));
    }

    @Test
    void creatingANamespaceThatManagesItsPasswordNeedsThePermissionsToStoreIt() {
        for (String action : SECRET_ACTIONS) {
            allow(STORE, statement("Deny", action, REDSHIFT_SECRETS));
            assertRefused("AccessDeniedException", 403, action, () -> createNamespace(serverlessCaller, null));
        }
        String key = key();
        for (String action : KEY_ACTIONS) {
            allow(STORE, statement("Allow", "kms:*", "*"), statement("Deny", action, key));
            assertRefused("AccessDeniedException", 403, action, () -> createNamespace(serverlessCaller, key));
        }
        assertNothingCreated();

        allow(STORE, allowEach(KEY_ACTIONS, key));
        Namespace namespace = createNamespace(serverlessCaller, key);
        assertEquals(key, namespace.adminPasswordSecretKmsKeyId());
        assertTrue(value(namespace.adminPasswordSecretArn()).contains("\"password\""));
    }

    @Test
    void havingANamespaceManageItsPasswordLaterNeedsTheSamePermissions() {
        serverlessRoot.createNamespace(request -> request.namespaceName(id).adminUsername("dbadmin")
                .adminUserPassword("The-First-1"));
        Runnable manage = () -> serverlessCaller.updateNamespace(request -> request.namespaceName(id)
                .manageAdminPassword(true));

        allow(allowEach(SECRET_ACTIONS, REDSHIFT_SECRETS));
        assertRefused("AccessDeniedException", 403, GET_RANDOM_PASSWORD, manage);
        assertNull(namespace().adminPasswordSecretArn());
        assertTrue(storedSecrets().isEmpty());

        allow(STORE);
        manage.run();
        assertTrue(value(namespace().adminPasswordSecretArn()).contains("\"password\""));
    }

    @Test
    void movingANamespacesPasswordToAnotherKeyNeedsThatKey() {
        String secret = createNamespace(serverlessRoot, null).adminPasswordSecretArn();
        String first = value(secret);
        List<String> versions = versions(secret);
        String key = key();
        Runnable move = () -> serverlessCaller.updateNamespace(request -> request.namespaceName(id)
                .manageAdminPassword(true).adminPasswordSecretKmsKeyId(key));

        allow(statement("Allow", "kms:*", "*"));
        assertRefused("AccessDeniedException", 403, UPDATE_SECRET, move);
        for (String action : KEY_ACTIONS) {
            allow(statement("Allow", UPDATE_SECRET, secret), statement("Allow", "kms:*", "*"),
                    statement("Deny", action, key));
            assertRefused("AccessDeniedException", 403, action, move);
        }
        assertNull(namespace().adminPasswordSecretKmsKeyId());
        assertNull(secrets.describeSecret(request -> request.secretId(secret)).kmsKeyId());
        assertEquals(versions, versions(secret));

        allow(statement("Allow", UPDATE_SECRET, secret), allowEach(KEY_ACTIONS, key));
        move.run();
        assertEquals(key, namespace().adminPasswordSecretKmsKeyId());
        assertEquals(key, secrets.describeSecret(request -> request.secretId(secret)).kmsKeyId());
        assertEquals(first, value(secret));
    }

    @Test
    void givingUpAManagedPasswordNeedsThePermissionToDeleteItsSecret() {
        String secret = createNamespace(serverlessRoot, null).adminPasswordSecretArn();
        String first = value(secret);
        Runnable giveUp = () -> serverlessCaller.updateNamespace(request -> request.namespaceName(id)
                .manageAdminPassword(false).adminUserPassword("The-Second-1"));

        allow(STORE, statement("Deny", DELETE_SECRET, secret));
        assertRefused("AccessDeniedException", 403, DELETE_SECRET, giveUp);
        assertEquals(secret, namespace().adminPasswordSecretArn());
        assertEquals(first, value(secret));

        allow(statement("Allow", DELETE_SECRET, secret));
        giveUp.run();
        assertNull(namespace().adminPasswordSecretArn());
        assertTrue(storedSecrets().isEmpty());
    }

    @Test
    void restoringASnapshotWithAPasswordOfItsOwnNeedsThePermissionToDeleteTheManagedOne() {
        namespaceWithASnapshot();
        String secret = serverlessRoot.updateNamespace(request -> request.namespaceName(id).manageAdminPassword(true))
                .namespace().adminPasswordSecretArn();
        Runnable restore = () -> serverlessCaller.restoreFromSnapshot(request -> request.namespaceName(id)
                .workgroupName(id).snapshotName(id));

        allow();
        assertRefused("AccessDeniedException", 403, DELETE_SECRET, restore);
        verify(runtime, never()).restoreSnapshot(any(), any(), any(), any(), any(), any(), any(), any());
        assertEquals(secret, namespace().adminPasswordSecretArn());

        allow(statement("Allow", DELETE_SECRET, secret));
        restore.run();
        assertNull(namespace().adminPasswordSecretArn());
        assertTrue(storedSecrets().isEmpty());
    }

    @Test
    void restoringASnapshotUnderAManagedPasswordNeedsThePermissionsToStoreIt() {
        namespaceWithASnapshot();
        Runnable restore = () -> serverlessCaller.restoreFromSnapshot(request -> request.namespaceName(id)
                .workgroupName(id).snapshotName(id).manageAdminPassword(true));

        allow(allowEach(SECRET_ACTIONS, REDSHIFT_SECRETS));
        assertRefused("AccessDeniedException", 403, GET_RANDOM_PASSWORD, restore);
        verify(runtime, never()).restoreSnapshot(any(), any(), any(), any(), any(), any(), any(), any());
        assertNull(namespace().adminPasswordSecretArn());
        assertTrue(storedSecrets().isEmpty());

        allow(STORE);
        restore.run();
        String secret = namespace().adminPasswordSecretArn();
        String first = value(secret);
        assertTrue(first.contains("\"password\""));

        // A later restore replaces the value of the secret the namespace has.
        clearInvocations(runtime);
        allow(statement("Deny", UPDATE_SECRET, secret), STORE);
        assertRefused("AccessDeniedException", 403, UPDATE_SECRET, restore);
        verify(runtime, never()).restoreSnapshot(any(), any(), any(), any(), any(), any(), any(), any());
        assertEquals(first, value(secret));

        allow(statement("Allow", UPDATE_SECRET, secret));
        restore.run();
        assertEquals(secret, namespace().adminPasswordSecretArn());
        assertNotEquals(first, value(secret));
    }

    private void stubPasswords(RedshiftServerlessRuntime mock) {
        when(mock.generatePassword()).thenReturn("Generated-1", "Generated-2", "Generated-3");
    }

    /** A namespace with a password of its own, its running workgroup and a snapshot of it that holds data. */
    private void namespaceWithASnapshot() {
        serverlessRoot.createNamespace(request -> request.namespaceName(id).adminUsername("dbadmin")
                .adminUserPassword("The-First-1"));
        runtime = StubbedMocks.install(RedshiftServerlessRuntime.class, mock -> {
            stubPasswords(mock);
            when(mock.start(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any(), any(), any()))
                    .thenReturn(new RedshiftServerlessRuntime.Backend("127.0.0.1", 55432));
            doAnswer(dump -> Files.writeString(dump.getArgument(5), "SELECT 1;")).when(mock)
                    .takeSnapshot(any(), any(), any(), any(), any(), any());
            doAnswer(replay -> {
                replay.<Runnable>getArgument(7).run();
                return null;
            }).when(mock).restoreSnapshot(any(), any(), any(), any(), any(), any(), any(), any());
        });
        serverlessRoot.createWorkgroup(request -> request.workgroupName(id).namespaceName(id));
        serverlessRoot.createSnapshot(request -> request.snapshotName(id).namespaceName(id));
    }

    private static void assertRefused(String code, int status, String action, Runnable call) {
        AwsServiceException refused = assertThrows(AwsServiceException.class, call::run);
        assertEquals(code, refused.awsErrorDetails().errorCode(), refused.getMessage());
        assertEquals(status, refused.statusCode());
        assertTrue(refused.awsErrorDetails().errorMessage().contains(action), refused.getMessage());
    }

    private void assertNothingCreated() {
        assertTrue(root.describeClusters().clusters().stream()
                .noneMatch(cluster -> id.equals(cluster.clusterIdentifier())));
        assertTrue(serverlessRoot.listNamespaces(request -> request.maxResults(100)).namespaces().stream()
                .noneMatch(namespace -> id.equals(namespace.namespaceName())));
        assertTrue(storedSecrets().isEmpty());
    }

    /** The secrets of the cluster or namespace this test makes, those scheduled for deletion included. */
    private List<String> storedSecrets() {
        return secrets.listSecretsPaginator(request -> request.includePlannedDeletion(true)).stream()
                .flatMap(page -> page.secretList().stream())
                .filter(secret -> secret.description() != null && secret.description().endsWith(" " + id))
                .map(secret -> secret.arn()).toList();
    }

    private static String allowEach(List<String> actions, String resource) {
        return actions.stream().map(action -> statement("Allow", action, resource)).collect(Collectors.joining(","));
    }

    /** Refuses {@code action} in a request that gives the secret the key {@code key}. */
    private static String denyKey(String action, String key) {
        return """
                {"Effect": "Deny", "Action": "%s", "Resource": "*",
                 "Condition": {"StringEquals": {"secretsmanager:KmsKeyId": "%s"}}}
                """.formatted(action, key);
    }

    /** Allows creating and retiring grants on {@code key} in requests {@code service} makes alone. */
    private static String grantsThrough(String service, String key) {
        return """
                {"Effect": "Allow", "Action": ["kms:CreateGrant", "kms:RetireGrant"], "Resource": "%s",
                 "Condition": {"StringEquals": {"kms:ViaService": "%s.%s.amazonaws.com"}}}
                """.formatted(key, service, REGION);
    }

    /** Gives the calling user Redshift's own permissions and {@code statements}, replacing what it had. */
    private void allow(String... statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "redshift",
                policyOf(Stream.concat(Stream.of(statement("Allow", "redshift:*", "*"),
                        statement("Allow", "redshift-serverless:*", "*")), Stream.of(statements))
                        .collect(Collectors.joining(","))));
    }

    private Cluster createCluster(RedshiftClient client, String key) {
        return client.createCluster(request -> request.clusterIdentifier(id).nodeType("dc2.large")
                .masterUsername("dbadmin").manageMasterPassword(true).masterPasswordSecretKmsKeyId(key)).cluster();
    }

    private Namespace createNamespace(RedshiftServerlessClient client, String key) {
        return client.createNamespace(request -> request.namespaceName(id).adminUsername("dbadmin")
                .manageAdminPassword(true).adminPasswordSecretKmsKeyId(key)).namespace();
    }

    private Namespace namespace() {
        return serverlessRoot.getNamespace(request -> request.namespaceName(id)).namespace();
    }

    /** A customer managed key of the account, whose default policy leaves who may use it to IAM policies. */
    private String key() {
        return RequestScopes.callAs(ACCOUNT, REGION, () -> kms.createKey("redshift", REGION).getArn());
    }

    private String value(String secret) {
        return secrets.getSecretValue(request -> request.secretId(secret)).secretString();
    }

    private List<String> versions(String secret) {
        return secrets.listSecretVersionIds(request -> request.secretId(secret).includeDeprecated(true)).versions()
                .stream().map(version -> version.versionId()).sorted().toList();
    }
}
