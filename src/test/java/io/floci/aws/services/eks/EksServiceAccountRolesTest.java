package io.floci.aws.services.eks;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterIdentity;
import io.floci.aws.services.eks.model.ComputeConfig;
import io.floci.aws.services.eks.model.OidcIdentity;
import io.floci.aws.services.eks.model.PodIdentityAssociation;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.WebIdentityTrustPolicyEvaluator;
import io.floci.aws.services.iam.model.IamRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EksServiceAccountRolesTest {

    private static final String ACCOUNT = "123456789012";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/job";
    private static final String PROVIDER = "oidc.eks.eu-west-1.amazonaws.com/id/0A1B2C3D";
    private static final String THE_PROVIDER = "{\"Federated\":\"arn:aws:iam::" + ACCOUNT + ":oidc-provider/"
            + PROVIDER + "\"}";
    private static final String NAMESPACE = "spark";
    private static final String SERVICE_ACCOUNT = "emr-containers-sa-spark-driver-" + ACCOUNT + "-job";
    private static final String THE_SERVICE_ACCOUNT = "{\"StringEquals\":{\"" + PROVIDER
            + ":aud\":\"sts.amazonaws.com\"},\"StringLike\":{\"" + PROVIDER
            + ":sub\":\"system:serviceaccount:spark:emr-containers-sa-*-*-" + ACCOUNT
            + "-job\"}}";
    private static final String REFUSED = "The role " + ROLE + " does not let the OIDC provider of the EKS cluster"
            + " analytics assume it for the service account " + SERVICE_ACCOUNT + " in namespace " + NAMESPACE
            + ", and no EKS Pod Identity association gives it a role.";
    private static final String POD_IDENTITY = "{\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":"
            + "{\"Service\":\"pods.eks.amazonaws.com\"},\"Action\":[\"sts:AssumeRole\",\"sts:TagSession\"]}]}";

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final IamService iam = mock(IamService.class);
    private final EksPodIdentityAssociationService associations = mock(EksPodIdentityAssociationService.class);
    private final EksAddonService addons = mock(EksAddonService.class);
    private final IamRole role = new IamRole("AROAJOB", "job", "/", ROLE,
            webIdentity("Allow", THE_PROVIDER, THE_SERVICE_ACCOUNT));
    private final Cluster cluster = new Cluster();
    private EksServiceAccountRoles roles;

    @BeforeEach
    void setUp() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(iam.findRole(ACCOUNT, "job")).thenReturn(Optional.of(role));
        when(associations.findAssociation(any(), any(), any())).thenReturn(Optional.empty());
        when(addons.isInstalled(cluster, "eks-pod-identity-agent")).thenReturn(true);
        cluster.setName("analytics");
        cluster.setArn("arn:aws:eks:eu-west-1:" + ACCOUNT + ":cluster/analytics");
        cluster.setIdentity(new ClusterIdentity(new OidcIdentity("https://" + PROVIDER)));
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
        roles = new EksServiceAccountRoles(config, iam, associations, addons, new ServiceRoleAuthorizer(config, iam,
                new AssumeRolePolicyEvaluator(JacksonConfig.jsonMapper(), evaluator),
                mock(RoleResourceAccessAuthorizer.class)),
                new WebIdentityTrustPolicyEvaluator(JacksonConfig.jsonMapper(), evaluator));
    }

    private static String webIdentity(String effect, String principal, String condition) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + statement(effect, principal, condition) + "]}";
    }

    private static String statement(String effect, String principal, String condition) {
        return "{\"Effect\":\"" + effect + "\",\"Principal\":" + principal
                + ",\"Action\":\"sts:AssumeRoleWithWebIdentity\",\"Condition\":" + condition + "}";
    }

    private Optional<String> refusal() {
        return roles.refusal(cluster, ACCOUNT, NAMESPACE, SERVICE_ACCOUNT, ROLE);
    }

    private void associate(String roleArn, String targetRoleArn, String policy) {
        when(associations.findAssociation(cluster, NAMESPACE, SERVICE_ACCOUNT)).thenReturn(Optional.of(
                new PodIdentityAssociation("analytics", NAMESPACE, SERVICE_ACCOUNT, roleArn,
                        "arn:aws:eks:eu-west-1:" + ACCOUNT + ":podidentityassociation/analytics/a-1", "a-1", Map.of(),
                        0, 0, null, targetRoleArn, null, null, policy, null)));
    }

    // The trust policy of the EMR on EKS Development Guide's "Using job execution roles with Amazon EMR on EKS".
    @Test
    void aRoleThatTrustsTheClustersProviderForTheServiceAccountIsNotRefused() {
        assertEquals(Optional.empty(), refusal());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "\"" + PROVIDER + ":sub\":\"system:serviceaccount:other:emr-containers-sa-*-*-" + ACCOUNT + "-job\"",
        "\"" + PROVIDER + ":sub\":\"system:serviceaccount:spark:emr-containers-sa-*-*-" + ACCOUNT + "-other\"",
        "\"" + PROVIDER + ":aud\":\"pods.eks.amazonaws.com\"",
        "\"oidc.eks.eu-west-1.amazonaws.com/id/OTHER:sub\":\"system:serviceaccount:spark:*\"",
        "\"sts:RoleSessionName\":\"*\"",
        "\"sts:RoleAuthorizedByIdp\":\"true\""})
    void aConditionTheServiceAccountsTokenDoesNotMeetRefusesIt(String condition) {
        role.setAssumeRolePolicyDocument(webIdentity("Allow", THE_PROVIDER, "{\"StringLike\":{" + condition + "}}"));

        assertEquals(Optional.of(REFUSED), refusal());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"Federated\":\"arn:aws:iam::" + ACCOUNT + ":oidc-provider/oidc.eks.eu-west-1.amazonaws.com/id/OTHER\"}",
        "{\"Federated\":\"arn:aws:iam::444455556666:oidc-provider/" + PROVIDER + "\"}",
        "{\"Service\":\"elasticmapreduce.amazonaws.com\"}"})
    void aRoleThatTrustsAnotherPrincipalIsRefused(String principal) {
        role.setAssumeRolePolicyDocument(webIdentity("Allow", principal, THE_SERVICE_ACCOUNT));

        assertEquals(Optional.of(REFUSED), refusal());
    }

    // The role as "Create a job execution role" makes it, before its trust policy is updated for the cluster.
    @Test
    void aRoleThatTrustsTheServiceAloneIsRefused() {
        role.setAssumeRolePolicyDocument("{\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"Service\":"
                + "\"elasticmapreduce.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}");

        assertEquals(Optional.of(REFUSED), refusal());
    }

    @Test
    void aDenyOfTheServiceAccountRefusesARoleThatAlsoAllowsIt() {
        role.setAssumeRolePolicyDocument("{\"Statement\":[" + statement("Allow", THE_PROVIDER, THE_SERVICE_ACCOUNT)
                + "," + statement("Deny", THE_PROVIDER, "{\"StringEquals\":{\"sts:RoleAuthorizedByIdp\":\"false\"}}")
                + "]}");

        assertEquals(Optional.of(REFUSED), refusal());
    }

    @Test
    void aClusterWithoutAnIssuerHasNoTokenToTrust() {
        cluster.setIdentity(null);

        assertEquals(Optional.of(REFUSED), refusal());
    }

    @Test
    void aPodIdentityAssociationGivesARoleThatTrustsPodIdentity() {
        role.setAssumeRolePolicyDocument(POD_IDENTITY);
        assertEquals(Optional.of(REFUSED), refusal(), "with no association");

        associate(ROLE, null, null);

        assertEquals(Optional.empty(), refusal());
    }

    @Test
    void aPodIdentityAssociationWithARoleThatDoesNotTrustPodIdentityGivesNothing() {
        role.setAssumeRolePolicyDocument(POD_IDENTITY.replace("pods.eks", "ec2"));
        associate(ROLE, null, null);

        assertEquals(Optional.of("The role " + ROLE + " does not trust pods.eks.amazonaws.com."), refusal());
    }

    // Catches: a role's whole session given where Pod Identity, which takes precedence over the role's trust of the
    // cluster's provider, gives another role's, or a narrower one.
    @Test
    void aPodIdentityAssociationThatGivesAnotherSessionRefusesTheRole() {
        assertEquals(Optional.empty(), refusal(), "with no association");
        Optional<String> another = Optional.of("The EKS Pod Identity association of the service account "
                + SERVICE_ACCOUNT + " in namespace " + NAMESPACE + " gives it another session than one of the role "
                + ROLE + ".");

        associate("arn:aws:iam::" + ACCOUNT + ":role/other", null, null);
        assertEquals(another, refusal(), "of another role");
        associate(ROLE, "arn:aws:iam::444455556666:role/target", null);
        assertEquals(another, refusal(), "with a target role");
        associate(ROLE, null, "{\"Statement\":[]}");
        assertEquals(another, refusal(), "with a session policy");
    }

    // The agent's add-on, or EKS Auto Mode, whose nodes run the agent built in.
    @Test
    void aPodIdentityAssociationGivesNothingOnAClusterWithoutTheAgent() {
        when(addons.isInstalled(any(), any())).thenReturn(false);
        associate(ROLE, null, null);
        assertEquals(Optional.empty(), refusal(), "through its trust of the cluster's provider");
        role.setAssumeRolePolicyDocument(POD_IDENTITY);
        assertEquals(Optional.of(REFUSED), refusal());

        cluster.setComputeConfig(new ComputeConfig(true, List.of(), null));

        assertEquals(Optional.empty(), refusal());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "arn:aws:iam::" + ACCOUNT + ":role/gone",
        "arn:aws:iam::" + ACCOUNT + ":role/path/job",
        "arn:aws:iam::444455556666:role/job",
        "job"})
    void aRoleTheAccountDoesNotHaveIsRefused(String roleArn) {
        when(iam.findRole(ACCOUNT, "gone")).thenReturn(Optional.empty());

        assertEquals(Optional.of("The role " + roleArn + " does not exist in account " + ACCOUNT + "."),
                roles.refusal(cluster, ACCOUNT, NAMESPACE, SERVICE_ACCOUNT, roleArn));
    }

    @Test
    void nothingIsRefusedWithEnforcementOff() {
        role.setAssumeRolePolicyDocument(POD_IDENTITY);
        assertTrue(refusal().isPresent());
        when(config.services().iam().enforcementEnabled()).thenReturn(false);

        assertEquals(Optional.empty(), refusal());
    }
}
