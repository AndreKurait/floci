package io.floci.aws.services.eks;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.WebIdentityTokenVerifier;
import io.floci.aws.services.eks.model.BlockStorage;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.services.eks.model.EksPodIdentityCredentialsResponse;
import io.floci.aws.services.eks.model.PodIdentityAssociation;
import io.floci.aws.services.eks.model.StorageConfig;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class EksPodIdentityCredentialsControllerTest {

    private static final String ISSUER =
            "https://oidc.eks.us-east-1.amazonaws.com/id/A1B2C3D4E5F6A1B2C3D4E5F6A1B2C3D4";
    private static final String CLUSTER_NAME = "demo-cluster";
    private static final String ACCOUNT_ID = "123456789012";
    private static final String NAMESPACE = "workloads";
    private static final String SERVICE_ACCOUNT = "app-sa";
    private static final String ROLE_ARN = "arn:aws:iam::123456789012:role/app-role";

    private EksService eksService;
    private EksOidcService oidcService;
    private EksPodIdentityAssociationService associationService;
    private IamService iamService;
    private WebIdentityTokenVerifier tokenVerifier;
    private EksPodIdentityCredentialsController controller;
    private EksBlockStorageCredentials blockStorageCredentials;
    private ServiceRoleAuthorizer serviceRoleAuthorizer;

    private KeyPair keyPair;
    private Cluster cluster;

    @BeforeEach
    void setUp() throws GeneralSecurityException {
        keyPair = newKeyPair();
        eksService = Mockito.mock(EksService.class);
        oidcService = Mockito.mock(EksOidcService.class);
        associationService = Mockito.mock(EksPodIdentityAssociationService.class);
        iamService = Mockito.mock(IamService.class);
        tokenVerifier = new WebIdentityTokenVerifier(JacksonConfig.jsonMapper());

        blockStorageCredentials = new EksBlockStorageCredentials();
        serviceRoleAuthorizer = Mockito.mock(ServiceRoleAuthorizer.class);
        when(serviceRoleAuthorizer.refusal(any(), any(), any(), any(), any())).thenReturn(Optional.empty());
        controller = new EksPodIdentityCredentialsController(
                eksService, oidcService, associationService, iamService, tokenVerifier, blockStorageCredentials,
                serviceRoleAuthorizer
        );

        cluster = new Cluster();
        cluster.setName(CLUSTER_NAME);
        cluster.setAccountId(ACCOUNT_ID);
        cluster.setStatus(ClusterStatus.ACTIVE);

        when(eksService.findClusterByIssuer(ISSUER)).thenReturn(Optional.of(cluster));
        when(oidcService.findVerificationKey(ISSUER)).thenReturn(Optional.of((RSAPublicKey) keyPair.getPublic()));

        PodIdentityAssociation association = new PodIdentityAssociation(
                CLUSTER_NAME,
                NAMESPACE,
                SERVICE_ACCOUNT,
                ROLE_ARN,
                "arn:aws:eks:us-east-1:" + ACCOUNT_ID + ":podidentityassociation/" + CLUSTER_NAME + "/assoc-1",
                "assoc-1",
                null,
                1000.0,
                1000.0,
                null,
                null,
                false,
                null,
                null,
                null
        );
        when(associationService.findAssociation(cluster, NAMESPACE, SERVICE_ACCOUNT))
                .thenReturn(Optional.of(association));
        when(iamService.findRole(ACCOUNT_ID, "app-role"))
                .thenReturn(Optional.of(new IamRole("AROA-app", "app-role", "/", ROLE_ARN, "{}")));
    }

    private static KeyPair newKeyPair() throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    private static String signRs256(PrivateKey key, String claims) throws GeneralSecurityException {
        String header = Base64Url.encode("{\"alg\":\"RS256\",\"typ\":\"JWT\"}");
        String payload = Base64Url.encode(claims);
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(key);
        sig.update((header + "." + payload).getBytes(StandardCharsets.UTF_8));
        return header + "." + payload + "." + Base64Url.encode(sig.sign());
    }

    private String buildToken(PrivateKey key, String iss, String aud, String sub, long expOffset) throws GeneralSecurityException {
        long now = Instant.now().getEpochSecond();
        return signRs256(key, String.format(
                "{\"iss\":\"%s\",\"aud\":[\"%s\"],\"sub\":\"%s\",\"iat\":%d,\"nbf\":%d,\"exp\":%d}",
                iss, aud, sub, now - 10, now - 10, now + expOffset));
    }

    private String validToken() throws GeneralSecurityException {
        return buildToken(keyPair.getPrivate(), ISSUER, "pods.eks.amazonaws.com",
                "system:serviceaccount:" + NAMESPACE + ":" + SERVICE_ACCOUNT, 3600);
    }

    /**
     * EKS Auto Mode's EBS CSI controller acts as the cluster role, as on AWS: its token, which Floci gives it when it
     * starts it, gets a session of that role, named for the cluster's block storage, held to the driver's calls by its
     * session policy (EksBlockStorageSessionPolicyTest decides it).
     */
    @Test
    void theBlockStorageControllersTokenGetsTheClusterRolesCredentials() {
        String clusterRoleArn = clusterWithBlockStorage(true);
        String token = blockStorageCredentials.mint(
                new EksBlockStorageCredentials.ClusterRef(ACCOUNT_ID, "us-east-1", CLUSTER_NAME));

        Response response = controller.getCredentials(token);

        assertEquals(200, response.getStatus());
        EksPodIdentityCredentialsResponse creds = (EksPodIdentityCredentialsResponse) response.getEntity();
        ArgumentCaptor<String> sessionName = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> assumedRoleId = ArgumentCaptor.forClass(String.class);
        verify(iamService).registerSession(eq(creds.accessKeyId()), eq(creds.secretAccessKey()), eq(creds.token()),
                eq(clusterRoleArn), any(Instant.class),
                eq(EksPodIdentityCredentialsController.blockStorageSessionPolicy("us-east-1")), eq(ACCOUNT_ID),
                sessionName.capture(), assumedRoleId.capture());
        assertEquals("AROA-cluster:" + sessionName.getValue(), assumedRoleId.getValue());
        assertTrue(sessionName.getValue().startsWith("eks-block-storage-" + CLUSTER_NAME + "-"),
                sessionName.getValue());
    }

    /** Block storage turned off ends the controller's token at once, before the reconcile that revokes it. */
    @Test
    void theBlockStorageTokenOfAClusterWithBlockStorageTurnedOffIsRefused() {
        clusterWithBlockStorage(false);
        String token = blockStorageCredentials.mint(
                new EksBlockStorageCredentials.ClusterRef(ACCOUNT_ID, "us-east-1", CLUSTER_NAME));

        Response response = controller.getCredentials(token);

        assertEquals(400, response.getStatus());
        // The refusal never echoes the token it refused.
        assertFalse(String.valueOf(response.getEntity()).contains(token), String.valueOf(response.getEntity()));
        verify(iamService, never()).registerSession(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    /**
     * The cluster role is checked as EKS assumes it: through {@code ServiceRoleAuthorizer}, for the principal
     * {@code eks.amazonaws.com} and the cluster's ARN, which covers its account and its trust; a role it refuses gets
     * the token nothing.
     */
    @Test
    void theBlockStorageTokenOfAClusterWhoseRoleEksMayNotAssumeIsRefused() {
        String clusterRoleArn = clusterWithBlockStorage(true);
        cluster.setArn("arn:aws:eks:us-east-1:" + ACCOUNT_ID + ":cluster/" + CLUSTER_NAME);
        when(serviceRoleAuthorizer.refusal(clusterRoleArn, ACCOUNT_ID, "eks.amazonaws.com", cluster.getArn(),
                List.of())).thenReturn(Optional.of("The role " + clusterRoleArn + " does not trust eks.amazonaws.com."));
        String token = blockStorageCredentials.mint(
                new EksBlockStorageCredentials.ClusterRef(ACCOUNT_ID, "us-east-1", CLUSTER_NAME));

        Response response = controller.getCredentials(token);

        assertEquals(400, response.getStatus());
        assertTrue(String.valueOf(response.getEntity()).contains("does not trust eks.amazonaws.com"),
                String.valueOf(response.getEntity()));
        assertFalse(String.valueOf(response.getEntity()).contains(token), String.valueOf(response.getEntity()));
        verify(iamService, never()).registerSession(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    /** Gives the test cluster a cluster role and block storage turned on or off; returns the role's ARN. */
    private String clusterWithBlockStorage(boolean on) {
        String clusterRoleArn = "arn:aws:iam::" + ACCOUNT_ID + ":role/cluster-role";
        cluster.setRoleArn(clusterRoleArn);
        cluster.setStorageConfig(new StorageConfig(new BlockStorage(on)));
        when(eksService.findAuthenticationCluster(ACCOUNT_ID, "us-east-1", CLUSTER_NAME))
                .thenReturn(Optional.of(cluster));
        when(iamService.findRole(ACCOUNT_ID, "cluster-role"))
                .thenReturn(Optional.of(new IamRole("AROA-cluster", "cluster-role", "/", clusterRoleArn, "{}")));
        return clusterRoleArn;
    }

    /** A token minted again, or revoked, no longer gets credentials: only the controller Floci started last holds one. */
    @Test
    void aReplacedOrRevokedBlockStorageTokenIsRefused() {
        EksBlockStorageCredentials.ClusterRef ref =
                new EksBlockStorageCredentials.ClusterRef(ACCOUNT_ID, "us-east-1", CLUSTER_NAME);
        String first = blockStorageCredentials.mint(ref);
        String second = blockStorageCredentials.mint(ref);

        assertEquals(400, controller.getCredentials(first).getStatus());
        blockStorageCredentials.revoke(ref);
        assertEquals(400, controller.getCredentials(second).getStatus());
        verify(iamService, never()).registerSession(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void returnsCredentialsForValidTokenWithBearerPrefix() throws Exception {
        Response response = controller.getCredentials("Bearer " + validToken());
        assertEquals(200, response.getStatus());
        assertTrue(response.getEntity() instanceof EksPodIdentityCredentialsResponse);
        EksPodIdentityCredentialsResponse creds = (EksPodIdentityCredentialsResponse) response.getEntity();

        assertNotNull(creds.accessKeyId());
        assertTrue(creds.accessKeyId().startsWith("ASIA"));
        assertNotNull(creds.secretAccessKey());
        assertNotNull(creds.token());
        assertEquals(ACCOUNT_ID, creds.accountId());
        assertNotNull(creds.expiration());

        ArgumentCaptor<String> akidCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> sessionNameCaptor = ArgumentCaptor.forClass(String.class);
        verify(iamService).registerSession(akidCaptor.capture(), eq(creds.secretAccessKey()),
                eq(creds.token()), eq(ROLE_ARN), any(Instant.class), eq(null), eq(ACCOUNT_ID),
                sessionNameCaptor.capture(), any());
        assertEquals(creds.accessKeyId(), akidCaptor.getValue());
        assertTrue(sessionNameCaptor.getValue().startsWith("eks-" + CLUSTER_NAME + "-" + SERVICE_ACCOUNT + "-"));
    }

    // Catches: credentials issued for the stored role to an association whose role ARN names another partition.
    @Test
    void aRoleArnOfAnotherPartitionThanTheStoredRolesGetsNoCredentials() throws Exception {
        String chinaRoleArn = "arn:aws-cn:iam::123456789012:role/app-role";
        PodIdentityAssociation association = new PodIdentityAssociation(CLUSTER_NAME, NAMESPACE, SERVICE_ACCOUNT,
                chinaRoleArn, "arn:aws:eks:us-east-1:" + ACCOUNT_ID + ":podidentityassociation/" + CLUSTER_NAME
                + "/assoc-1", "assoc-1", null, 1000.0, 1000.0, null, null, false, null, null, null);
        when(associationService.findAssociation(cluster, NAMESPACE, SERVICE_ACCOUNT))
                .thenReturn(Optional.of(association));
        when(iamService.findRole(ACCOUNT_ID, "app-role"))
                .thenReturn(Optional.of(new IamRole("AROA-app", "app-role", "/", ROLE_ARN, "{}")));

        Response response = controller.getCredentials("Bearer " + validToken());

        assertEquals(400, response.getStatus());
        assertTrue(response.getEntity().toString().startsWith("AccessDeniedException"));
        verify(iamService, never()).registerSession(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void aRoleRecreatedUnderAnotherPathGetsNoCredentials() throws Exception {
        String replacementArn = "arn:aws:iam::" + ACCOUNT_ID + ":role/team/app-role";
        when(iamService.findRole(ACCOUNT_ID, "app-role"))
                .thenReturn(Optional.of(new IamRole("AROA-replacement", "app-role", "/team/", replacementArn, "{}")));

        Response response = controller.getCredentials("Bearer " + validToken());

        assertEquals(400, response.getStatus());
        assertTrue(response.getEntity().toString().startsWith("AccessDeniedException"));
        verify(iamService, never()).registerSession(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void anotherAccountsRoleGetsNoCredentialsUnderEnforcementOnly() throws Exception {
        String otherAccountsRole = "arn:aws:iam::444455556666:role/app-role";
        PodIdentityAssociation association = new PodIdentityAssociation(CLUSTER_NAME, NAMESPACE, SERVICE_ACCOUNT,
                otherAccountsRole, "arn:aws:eks:us-east-1:" + ACCOUNT_ID + ":podidentityassociation/" + CLUSTER_NAME
                + "/assoc-1", "assoc-1", null, 1000.0, 1000.0, null, null, false, null, null, null);
        when(associationService.findAssociation(cluster, NAMESPACE, SERVICE_ACCOUNT))
                .thenReturn(Optional.of(association));
        when(iamService.findRole("444455556666", "app-role"))
                .thenReturn(Optional.of(new IamRole("AROA-other", "app-role", "/", otherAccountsRole, "{}")));
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        EksPodIdentityCredentialsController enforcing = new EksPodIdentityCredentialsController(
                eksService, oidcService, associationService, iamService, tokenVerifier, blockStorageCredentials,
                serviceRoleAuthorizer, config);

        assertEquals(200, enforcing.getCredentials("Bearer " + validToken()).getStatus());

        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        Response response = enforcing.getCredentials("Bearer " + validToken());

        assertEquals(400, response.getStatus());
        assertEquals("AccessDeniedException: The role of the association cannot be assumed: " + otherAccountsRole
                + "\n", response.getEntity());
        verify(iamService, times(1)).registerSession(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void aRoleThatDoesNotTrustPodIdentityGetsNoCredentials() throws Exception {
        when(serviceRoleAuthorizer.refusalWithRequestKeys(eq(ROLE_ARN), eq(ACCOUNT_ID), eq("pods.eks.amazonaws.com"),
                any(), any(), any(), any()))
                .thenReturn(Optional.of("The role " + ROLE_ARN + " does not trust pods.eks.amazonaws.com."));

        Response response = controller.getCredentials("Bearer " + validToken());

        assertEquals(400, response.getStatus());
        assertEquals("AccessDeniedException: The role of the association cannot be assumed: The role " + ROLE_ARN
                + " does not trust pods.eks.amazonaws.com.\n", response.getEntity());
        verify(iamService, never()).registerSession(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void asksTheRolesTrustWithTheSessionTagsPodIdentitySends() throws Exception {
        cluster.setArn("arn:aws:eks:us-east-1:" + ACCOUNT_ID + ":cluster/" + CLUSTER_NAME);

        assertEquals(200, controller.getCredentials(signRs256(keyPair.getPrivate(), """
                {"iss":"%s","aud":["pods.eks.amazonaws.com"],"sub":"system:serviceaccount:%s:%s","exp":%d,
                 "kubernetes.io":{"namespace":"%s","pod":{"name":"app-0","uid":"uid-0"}}}
                """.formatted(ISSUER, NAMESPACE, SERVICE_ACCOUNT, Instant.now().getEpochSecond() + 3600, NAMESPACE)))
                .getStatus());

        Map<String, List<String>> asked = requestKeysAsked();
        Map<String, String> tags = Map.of(
                "eks-cluster-arn", cluster.getArn(),
                "eks-cluster-name", CLUSTER_NAME,
                "kubernetes-namespace", NAMESPACE,
                "kubernetes-service-account", SERVICE_ACCOUNT,
                "kubernetes-pod-name", "app-0",
                "kubernetes-pod-uid", "uid-0");
        tags.forEach((key, value) -> assertEquals(List.of(value), asked.get("aws:RequestTag/" + key), key));
        assertEquals(tags.keySet(), Set.copyOf(asked.get("aws:TagKeys")));
        assertEquals(tags.size() + 1, asked.size());
    }

    @Test
    void sendsNoSessionTagKeysWhenTheAssociationDisablesThem() throws Exception {
        PodIdentityAssociation untagged = new PodIdentityAssociation(CLUSTER_NAME, NAMESPACE, SERVICE_ACCOUNT,
                ROLE_ARN, "arn:aws:eks:us-east-1:" + ACCOUNT_ID + ":podidentityassociation/" + CLUSTER_NAME
                + "/assoc-1", "assoc-1", null, 1000.0, 1000.0, null, null, true, null, null, null);
        when(associationService.findAssociation(cluster, NAMESPACE, SERVICE_ACCOUNT))
                .thenReturn(Optional.of(untagged));

        assertEquals(200, controller.getCredentials("Bearer " + validToken()).getStatus());

        assertEquals(Map.of(), requestKeysAsked());
    }

    private Map<String, List<String>> requestKeysAsked() {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, List<String>>> keys = ArgumentCaptor.forClass(Map.class);
        verify(serviceRoleAuthorizer).refusalWithRequestKeys(eq(ROLE_ARN), eq(ACCOUNT_ID),
                eq("pods.eks.amazonaws.com"), any(), any(), keys.capture(), eq(List.of()));
        return keys.getValue();
    }

    @Test
    void aDeletedRoleGetsNoCredentials() throws Exception {
        when(iamService.findRole(ACCOUNT_ID, "app-role")).thenReturn(Optional.empty());

        Response response = controller.getCredentials("Bearer " + validToken());

        assertEquals(400, response.getStatus());
        assertTrue(response.getEntity().toString().startsWith("AccessDeniedException"));
        verify(iamService, never()).registerSession(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void supportsRawTokenWithoutBearerPrefix() throws Exception {
        Response response = controller.getCredentials(validToken());
        assertEquals(200, response.getStatus());
        assertTrue(response.getEntity() instanceof EksPodIdentityCredentialsResponse);
    }

    @Test
    void rejectsMissingOrBlankAuthorizationHeader() {
        for (String auth : new String[]{null, "   ", "Bearer   "}) {
            Response response = controller.getCredentials(auth);
            assertEquals(400, response.getStatus());
            assertEquals("Service account token cannot be empty\n", response.getEntity());
        }
        verifyNoInteractions(iamService);
    }

    @Test
    void rejectsMalformedToken() {
        Response response = controller.getCredentials("not.a.valid.jwt");
        assertEquals(400, response.getStatus());
        assertEquals("Service account token cannot be parsed\n", response.getEntity());
        verifyNoInteractions(iamService);
    }

    @Test
    void rejectsTokenForUnknownCluster() throws Exception {
        String token = buildToken(keyPair.getPrivate(), "https://oidc.eks.us-east-1.amazonaws.com/id/UNKNOWN",
                "pods.eks.amazonaws.com", "system:serviceaccount:" + NAMESPACE + ":" + SERVICE_ACCOUNT, 3600);
        Response response = controller.getCredentials(token);
        assertEquals(400, response.getStatus());
        assertEquals("The web identity token issuer is not recognized\n", response.getEntity());
        verifyNoInteractions(iamService);
    }

    @Test
    void rejectsExpiredToken() throws Exception {
        String token = buildToken(keyPair.getPrivate(), ISSUER, "pods.eks.amazonaws.com",
                "system:serviceaccount:" + NAMESPACE + ":" + SERVICE_ACCOUNT, -100);
        Response response = controller.getCredentials(token);
        assertEquals(400, response.getStatus());
        assertEquals("The web identity token that was passed is expired\n", response.getEntity());
        verifyNoInteractions(iamService);
    }

    @Test
    void rejectsInvalidSignature() throws Exception {
        String token = buildToken(newKeyPair().getPrivate(), ISSUER, "pods.eks.amazonaws.com",
                "system:serviceaccount:" + NAMESPACE + ":" + SERVICE_ACCOUNT, 3600);
        Response response = controller.getCredentials(token);
        assertEquals(400, response.getStatus());
        assertEquals("InvalidToken: The web identity token signature is invalid\n", response.getEntity());
        verifyNoInteractions(iamService);
    }

    @Test
    void rejectsWrongAudience() throws Exception {
        String token = buildToken(keyPair.getPrivate(), ISSUER, "sts.amazonaws.com",
                "system:serviceaccount:" + NAMESPACE + ":" + SERVICE_ACCOUNT, 3600);
        Response response = controller.getCredentials(token);
        assertEquals(400, response.getStatus());
        assertEquals("InvalidToken: The web identity token audience does not include pods.eks.amazonaws.com\n", response.getEntity());
        verifyNoInteractions(iamService);
    }

    @Test
    void rejectsInvalidSubject() throws Exception {
        String token = buildToken(keyPair.getPrivate(), ISSUER, "pods.eks.amazonaws.com", "system:node:worker-1", 3600);
        Response response = controller.getCredentials(token);
        assertEquals(400, response.getStatus());
        assertEquals("Service account token subject is invalid\n", response.getEntity());
        verifyNoInteractions(iamService);
    }

    @Test
    void returns404WhenNoAssociationFound() throws Exception {
        String sa = "other-sa";
        String token = buildToken(keyPair.getPrivate(), ISSUER, "pods.eks.amazonaws.com",
                "system:serviceaccount:" + NAMESPACE + ":" + sa, 3600);
        when(associationService.findAssociation(cluster, NAMESPACE, sa)).thenReturn(Optional.empty());
        Response response = controller.getCredentials(token);
        assertEquals(404, response.getStatus());
        assertEquals("ResourceNotFoundException: No association found for service account: " + sa + "\n", response.getEntity());
        verifyNoInteractions(iamService);
    }
}
