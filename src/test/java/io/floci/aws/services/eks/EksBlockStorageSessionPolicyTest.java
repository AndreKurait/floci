package io.floci.aws.services.eks;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.WebIdentityTokenVerifier;
import io.floci.aws.services.eks.model.BlockStorage;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.EksPodIdentityCredentialsResponse;
import io.floci.aws.services.eks.model.StorageConfig;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.lang.reflect.Constructor;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * The session the EBS CSI controller's token gets, issued as the Pod Identity endpoint issues it, decided by a real
 * {@link IamService} and {@link IamPolicyEvaluator}: the cluster role may do anything in EC2, IAM and KMS, and the
 * session only the driver's EC2 calls, and KMS only through EC2. The token is a file on the cluster's node, where AWS
 * never puts the cluster role's credentials, so a pod that reads it must get no more than the driver does.
 */
class EksBlockStorageSessionPolicyTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String CLUSTER = "auto";
    private static final String ALL_OF_EC2_IAM_AND_KMS = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["ec2:*","iam:*","kms:*"],"Resource":"*"}]}
            """;
    private static final String VOLUME = "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":volume/vol-0123456789abcdef0";
    private static final String INSTANCE = "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":instance/i-0123456789abcdef0";
    private static final String USER = "arn:aws:iam::" + ACCOUNT + ":user/intruder";
    private static final String KEY =
            "arn:aws:kms:" + REGION + ":" + ACCOUNT + ":key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final Map<String, List<String>> THROUGH_EC2 =
            Map.of("kms:ViaService", List.of("ec2." + REGION + ".amazonaws.com"));

    private final IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
    private IamService iamService;
    private EksBlockStorageCredentials tokens;
    private EksPodIdentityCredentialsController controller;

    @BeforeEach
    void setUp() throws ReflectiveOperationException {
        // The storage constructor is the IAM package's own, as IamServiceTestHelper reaches it.
        Constructor<IamService> storage = IamService.class.getDeclaredConstructor(StorageBackend.class,
                StorageBackend.class, StorageBackend.class, StorageBackend.class, StorageBackend.class,
                StorageBackend.class, StorageBackend.class, RegionResolver.class, boolean.class, Clock.class);
        storage.setAccessible(true);
        iamService = storage.newInstance(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, ACCOUNT), false, Clock.systemUTC());
        String roleArn = iamService.createRole("cluster-role", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null).getArn();
        iamService.putRolePolicy("cluster-role", "everything", ALL_OF_EC2_IAM_AND_KMS);

        Cluster cluster = new Cluster();
        cluster.setName(CLUSTER);
        cluster.setAccountId(ACCOUNT);
        cluster.setArn("arn:aws:eks:" + REGION + ":" + ACCOUNT + ":cluster/" + CLUSTER);
        cluster.setRoleArn(roleArn);
        cluster.setStorageConfig(new StorageConfig(new BlockStorage(true)));
        EksService eksService = Mockito.mock(EksService.class);
        when(eksService.findAuthenticationCluster(ACCOUNT, REGION, CLUSTER)).thenReturn(Optional.of(cluster));
        ServiceRoleAuthorizer trust = Mockito.mock(ServiceRoleAuthorizer.class);
        when(trust.refusal(any(), any(), any(), any(), any())).thenReturn(Optional.empty());
        tokens = new EksBlockStorageCredentials();
        controller = new EksPodIdentityCredentialsController(eksService, Mockito.mock(EksOidcService.class),
                Mockito.mock(EksPodIdentityAssociationService.class), iamService,
                Mockito.mock(WebIdentityTokenVerifier.class), tokens, trust);
    }

    @Test
    void theControllersSessionMakesTheDriversCallsAndNothingElse() {
        CallerContext session = session(tokens.mint(clusterRef()));

        assertEquals(Decision.ALLOW, decide(session, "ec2:CreateVolume", VOLUME, Map.of()));
        assertEquals(Decision.ALLOW, decide(session, "ec2:AttachVolume", VOLUME, Map.of()));
        assertEquals(Decision.DENY, decide(session, "ec2:RunInstances", INSTANCE, Map.of()));
        assertEquals(Decision.DENY, decide(session, "iam:CreateUser", USER, Map.of()));
    }

    @Test
    void theControllersSessionUsesAKeyOnlyThroughEc2() {
        CallerContext session = session(tokens.mint(clusterRef()));

        assertEquals(Decision.ALLOW, decide(session, "kms:Decrypt", KEY, THROUGH_EC2));
        assertEquals(Decision.DENY, decide(session, "kms:Decrypt", KEY, Map.of()));
        assertEquals(Decision.DENY, decide(session, "kms:Decrypt", KEY,
                Map.of("kms:ViaService", List.of("s3." + REGION + ".amazonaws.com"))));
    }

    /** The SDK fetches the credentials again before they expire: each fetch's session is held as the first was. */
    @Test
    void aRenewedSessionKeepsItsSessionPolicy() {
        String token = tokens.mint(clusterRef());
        EksPodIdentityCredentialsResponse first = credentials(token);
        EksPodIdentityCredentialsResponse renewed = credentials(token);

        assertNotEquals(first.accessKeyId(), renewed.accessKeyId());
        CallerContext session = caller(renewed);
        assertEquals(Decision.ALLOW, decide(session, "ec2:CreateVolume", VOLUME, Map.of()));
        assertEquals(Decision.DENY, decide(session, "ec2:RunInstances", INSTANCE, Map.of()));
        assertEquals(Decision.DENY, decide(session, "iam:CreateUser", USER, Map.of()));
        assertEquals(Decision.DENY, decide(session, "kms:Decrypt", KEY, Map.of()));
    }

    /** A Region name that could reach the document's text gets no KMS statement rather than a malformed one. */
    @Test
    void aRegionThatIsNotARegionNameGetsNoKmsStatement() {
        String policy = EksPodIdentityCredentialsController.blockStorageSessionPolicy("us-east-1\"}]}");

        assertFalse(policy.contains("kms:"), policy);
        assertEquals(Decision.DENY, evaluator.evaluate(List.of(policy), "kms:Decrypt", KEY));
        assertEquals(Decision.ALLOW, evaluator.evaluate(List.of(policy), "ec2:CreateVolume", VOLUME));
    }

    private EksBlockStorageCredentials.ClusterRef clusterRef() {
        return new EksBlockStorageCredentials.ClusterRef(ACCOUNT, REGION, CLUSTER);
    }

    private CallerContext session(String token) {
        return caller(credentials(token));
    }

    private EksPodIdentityCredentialsResponse credentials(String token) {
        Response response = controller.getCredentials(token);
        assertEquals(200, response.getStatus(), String.valueOf(response.getEntity()));
        return (EksPodIdentityCredentialsResponse) response.getEntity();
    }

    private CallerContext caller(EksPodIdentityCredentialsResponse credentials) {
        return iamService.resolveCallerContext(credentials.accessKeyId(), Instant.now());
    }

    private Decision decide(CallerContext caller, String action, String resource, Map<String, List<String>> context) {
        return evaluator.evaluate(caller, List.of(), action, resource, context);
    }
}
