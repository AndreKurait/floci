package io.floci.aws.services.eks;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.WebIdentityTokenVerifier;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.eks.model.BlockStorage;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.StorageConfig;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.testing.NoResourceKeys;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.lang.reflect.Constructor;
import java.time.Clock;
import java.util.Optional;

import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.when;

/**
 * Under IAM enforcement, the EBS CSI controller's token gets the cluster role's credentials only for a role of the
 * cluster's own account, as EKS assumes the cluster role there, decided by a real {@link ServiceRoleAuthorizer}: a
 * cluster that names another account's role gets no session of it, even one IAM holds and that trusts EKS.
 */
class EksBlockStorageClusterRoleAccountTest {

    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String CLUSTER = "auto";

    private final Cluster cluster = new Cluster();
    private EksBlockStorageCredentials tokens;
    private EksPodIdentityCredentialsController controller;
    private String ownRole;
    private String otherAccountsRole;

    @BeforeEach
    void setUp() throws ReflectiveOperationException {
        // The storage constructor is the IAM package's own, as IamServiceTestHelper reaches it.
        Constructor<IamService> storage = IamService.class.getDeclaredConstructor(StorageBackend.class,
                StorageBackend.class, StorageBackend.class, StorageBackend.class, StorageBackend.class,
                StorageBackend.class, StorageBackend.class, RegionResolver.class, boolean.class, Clock.class);
        storage.setAccessible(true);
        // Account-aware, so each account holds its own role of the one name.
        AccountAwareStorageBackend<IamRole> roles = accountAware();
        IamService iamService = storage.newInstance(accountAware(), accountAware(), roles, accountAware(),
                accountAware(), accountAware(), accountAware(), new RegionResolver(REGION, ACCOUNT), false,
                Clock.systemUTC());
        ownRole = iamService.createRole("cluster-role", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null).getArn();
        otherAccountsRole = "arn:aws:iam::" + OTHER_ACCOUNT + ":role/cluster-role";
        roles.putForAccount(OTHER_ACCOUNT, "cluster-role",
                new IamRole("AROAOTHERACCOUNTROLE", "cluster-role", "/", otherAccountsRole, EMPTY_POLICY_DOCUMENT));

        cluster.setName(CLUSTER);
        cluster.setAccountId(ACCOUNT);
        cluster.setArn("arn:aws:eks:" + REGION + ":" + ACCOUNT + ":cluster/" + CLUSTER);
        cluster.setStorageConfig(new StorageConfig(new BlockStorage(true)));
        EksService eksService = Mockito.mock(EksService.class);
        when(eksService.findAuthenticationCluster(ACCOUNT, REGION, CLUSTER)).thenReturn(Optional.of(cluster));

        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        // Both roles trust EKS: only the account tells them apart.
        AssumeRolePolicyEvaluator trust = Mockito.mock(AssumeRolePolicyEvaluator.class);
        when(trust.allowsService(any(IamRole.class), anyString(), anyString(), anyString())).thenReturn(true);
        ServiceRoleAuthorizer authorizer = new ServiceRoleAuthorizer(config, iamService,
                new IamPolicyEvaluator(JacksonConfig.jsonMapper()), trust, NoResourceKeys.resolver());
        tokens = new EksBlockStorageCredentials();
        controller = new EksPodIdentityCredentialsController(eksService, Mockito.mock(EksOidcService.class),
                Mockito.mock(EksPodIdentityAssociationService.class), iamService,
                Mockito.mock(WebIdentityTokenVerifier.class), tokens, authorizer);
    }

    @Test
    void aClusterNamingAnotherAccountsRoleGetsNoSessionOfIt() {
        cluster.setRoleArn(otherAccountsRole);

        Response response = controller.getCredentials(tokens.mint(clusterRef()));

        assertEquals(400, response.getStatus());
        String refusal = String.valueOf(response.getEntity());
        assertTrue(refusal.startsWith("AccessDeniedException: The cluster role cannot be assumed: "), refusal);
        assertTrue(refusal.contains("belongs to another account"), refusal);
    }

    @Test
    void theClustersOwnRoleGetsItsSession() {
        cluster.setRoleArn(ownRole);

        Response response = controller.getCredentials(tokens.mint(clusterRef()));

        assertEquals(200, response.getStatus(), String.valueOf(response.getEntity()));
    }

    private static <V> AccountAwareStorageBackend<V> accountAware() {
        return new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, ACCOUNT);
    }

    private EksBlockStorageCredentials.ClusterRef clusterRef() {
        return new EksBlockStorageCredentials.ClusterRef(ACCOUNT, REGION, CLUSTER);
    }
}
