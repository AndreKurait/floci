package io.floci.aws.services.msk;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.msk.model.ClusterState;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.aws.services.msk.model.MskScramAssociations;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static io.floci.aws.testing.RoleSecretFixture.OTHER_ACCOUNT;
import static io.floci.aws.testing.RoleSecretFixture.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * With IAM enforcement on, Amazon MSK reads a SCRAM secret by the resource policy it attaches to the secret when the
 * secret is associated with a cluster. A policy that denies MSK, or that no longer allows it, refuses the read: an
 * association then reports the secret as unprocessed, and a rotated secret is not applied to the cluster.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class MskScramSecretAccessIntegrationTest {

    private static final String CLUSTER = "arn:aws:kafka:" + REGION + ":" + ACCOUNT + ":cluster/orders/id-1";
    private static final String KAFKA = "kafka.amazonaws.com";

    @Inject
    SecretsManagerService secretsManager;

    @Inject
    KmsService kms;

    @Inject
    IamPolicyEvaluator evaluator;

    @Inject
    Instance<ResourcePolicyProvider> resourcePolicies;

    @Inject
    ObjectMapper mapper;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private EmulatorConfig config;
    private RedpandaManager broker;
    private MskCluster cluster;
    private MskScramSecretsService service;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        broker = mock(RedpandaManager.class);
        cluster = new MskCluster();
        cluster.setClusterArn(CLUSTER);
        cluster.setState(ClusterState.ACTIVE);
        cluster.setContainerId("broker");
        MskService clusters = mock(MskService.class);
        when(clusters.describeCluster(CLUSTER)).thenReturn(cluster);
        when(clusters.getClusterForAccount(ACCOUNT, CLUSTER)).thenReturn(Optional.of(cluster));
        StorageFactory storage = mock(StorageFactory.class);
        when(storage.<MskScramAssociations>create(eq("msk"), eq("msk-scram-associations.json"), any()))
                .thenReturn(AccountAwareStorageBackend.inMemory(ACCOUNT));
        service = new MskScramSecretsService(storage, config, clusters, broker, secretsManager, kms,
                new ScramSecretAccess(config, new ServiceCallAuthorizer(config, evaluator, resourcePolicies),
                        secretsManager, mapper), mapper);
    }

    @AfterEach
    void tearDown() {
        service.shutdown();
    }

    @Test
    void associatingASecretAttachesThePolicyMskReadsItBy() throws Exception {
        String secret = secret(ACCOUNT, "first");

        assertEquals(List.of(), associate(secret));

        verify(broker).createUser(cluster, "alice", "first");
        JsonNode statements = mapper.readTree(policyOf(secret)).path("Statement");
        assertEquals(1, statements.size());
        assertEquals(KAFKA, statements.get(0).path("Principal").path("Service").asString());
        assertEquals("secretsmanager:GetSecretValue", statements.get(0).path("Action").asString());
        assertEquals(secret, statements.get(0).path("Resource").asString());
    }

    @Test
    void theCustomersStatementsAreKept() throws Exception {
        String secret = secret(ACCOUNT, "first");
        String own = """
                {"Sid":"own","Effect":"Deny","Principal":{"AWS":"arn:aws:iam::%s:root"},
                 "Action":"secretsmanager:GetSecretValue","Resource":"*"}""".formatted(OTHER_ACCOUNT);
        policy(secret, own);

        assertEquals(List.of(), associate(secret));

        JsonNode statements = mapper.readTree(policyOf(secret)).path("Statement");
        assertEquals(2, statements.size());
        assertEquals(mapper.readTree(own), statements.get(0));
        assertEquals(KAFKA, statements.get(1).path("Principal").path("Service").asString());
    }

    @Test
    void aPolicyThatDeniesMskLeavesTheSecretUnprocessed() {
        String secret = secret(ACCOUNT, "first");
        policy(secret, kafka("Deny"));

        assertEquals(List.of(Map.of("secretArn", secret, "errorCode", "InvalidSecretArn",
                "errorMessage", "Amazon MSK wasn't able to access the provided secret.")), associate(secret));

        verifyNoInteractions(broker);
        assertEquals(List.of(), service.listScramSecrets(CLUSTER, null, null).items());
    }

    @Test
    void aRotatedSecretIsAppliedOnlyWhileItsPolicyAllowsMsk() {
        String secret = secret(ACCOUNT, "first");
        associate(secret);
        clearInvocations(broker);

        policy(secret, kafka("Deny"));
        rotate(secret, "second");
        service.reconcileCluster(CLUSTER, ACCOUNT);
        verifyNoInteractions(broker);

        RequestScopes.runAs(ACCOUNT, REGION, () -> secretsManager.deleteResourcePolicy(secret, REGION));
        service.reconcileCluster(CLUSTER, ACCOUNT);
        verifyNoInteractions(broker);

        policy(secret, kafka("Allow"));
        service.reconcileCluster(CLUSTER, ACCOUNT);
        verify(broker).createUser(cluster, "alice", "second");
    }

    @Test
    void anAssociationMadeWithEnforcementOffGetsItsPolicyOnce() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        String secret = secret(ACCOUNT, "first");
        associate(secret);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);

        rotate(secret, "second");
        service.reconcileCluster(CLUSTER, ACCOUNT);
        verify(broker).createUser(cluster, "alice", "second");

        RequestScopes.runAs(ACCOUNT, REGION, () -> secretsManager.deleteResourcePolicy(secret, REGION));
        rotate(secret, "third");
        clearInvocations(broker);
        service.reconcileCluster(CLUSTER, ACCOUNT);
        verifyNoInteractions(broker);
        assertNull(policyOf(secret));
    }

    @Test
    void aSecretOfAnotherAccountStaysRefusedWhateverItsPolicyAllows() {
        String secret = secret(OTHER_ACCOUNT, "first");
        RequestScopes.runAs(OTHER_ACCOUNT, REGION,
                () -> secretsManager.putResourcePolicy(secret, EnforcementFixtures.policyOf(kafka("Allow")), REGION));

        assertEquals("BadRequestException", associate(secret).getFirst().get("errorCode"));
        verifyNoInteractions(broker);
    }

    @Test
    void withEnforcementOffNoPolicyIsAttachedOrChecked() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        String unattached = secret(ACCOUNT, "first");
        assertEquals(List.of(), associate(unattached));
        verify(broker).createUser(cluster, "alice", "first");
        assertNull(policyOf(unattached));

        policy(unattached, kafka("Deny"));
        rotate(unattached, "second");
        service.reconcileCluster(CLUSTER, ACCOUNT);
        verify(broker).createUser(cluster, "alice", "second");
    }

    private List<Map<String, String>> associate(String secret) {
        return RequestScopes.callAs(ACCOUNT, REGION, () -> service.batchAssociateScramSecret(CLUSTER, List.of(secret)));
    }

    private String secret(String account, String password) {
        return RequestScopes.callAs(account, REGION, () -> {
            String key = kms.createKey("scram", REGION).getKeyId();
            cleanup.register(() -> RequestScopes.runAs(account, REGION, () -> kms.scheduleKeyDeletion(key, 7, REGION)));
            String arn = secretsManager.createSecret("AmazonMSK_" + EnforcementFixtures.uniqueName("alice-"),
                    value(password), null, null, key, List.of(), REGION).getArn();
            cleanup.register(() -> RequestScopes.runAs(account, REGION,
                    () -> secretsManager.deleteSecret(arn, null, true, REGION)));
            return arn;
        });
    }

    private void rotate(String secret, String password) {
        RequestScopes.runAs(ACCOUNT, REGION,
                () -> secretsManager.putSecretValue(secret, value(password), null, null, REGION, null));
    }

    private static String value(String password) {
        return "{\"username\":\"alice\",\"password\":\"" + password + "\"}";
    }

    private void policy(String secret, String statement) {
        RequestScopes.runAs(ACCOUNT, REGION,
                () -> secretsManager.putResourcePolicy(secret, EnforcementFixtures.policyOf(statement), REGION));
    }

    private String policyOf(String secret) {
        return RequestScopes.callAs(ACCOUNT, REGION,
                () -> secretsManager.getResourcePolicy(secret, REGION).getResourcePolicy());
    }

    private static String kafka(String effect) {
        return """
                {"Effect":"%s","Principal":{"Service":"%s"},"Action":"secretsmanager:GetSecretValue","Resource":"*"}"""
                .formatted(effect, KAFKA);
    }
}
