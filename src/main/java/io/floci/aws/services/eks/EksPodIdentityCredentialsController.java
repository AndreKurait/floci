package io.floci.aws.services.eks;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.WebIdentityToken;
import io.floci.aws.core.common.WebIdentityTokenVerifier;
import io.floci.aws.core.common.WebIdentityTokenVerifier.ExpiredTokenException;
import io.floci.aws.core.common.WebIdentityTokenVerifier.InvalidTokenException;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.EksPodIdentityCredentialsResponse;
import io.floci.aws.services.eks.model.PodIdentityAssociation;
import io.floci.aws.services.eks.model.StorageConfig;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.MissingNode;

import java.security.SecureRandom;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

/**
 * Serves the link-local EKS Pod Identity credentials endpoint (169.254.170.23:80).
 * <p>
 * Pods running with projected service account tokens call this endpoint to exchange
 * their token for temporary AWS IAM role credentials associated with the pod's service account.
 */
@ApplicationScoped
@Path("/v1/credentials")
public class EksPodIdentityCredentialsController {

    private static final String POD_IDENTITY_AUDIENCE = "pods.eks.amazonaws.com"; // partition-literal: pod-identity token audience; no source outside the commercial partition (P9)
    private static final String SERVICE_ACCOUNT_PREFIX = "system:serviceaccount:";
    private static final String CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    private static final String ALPHANUMERIC = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";

    /** CSPRNG for session secret keys and session tokens; ordinary IDs keep using {@link ThreadLocalRandom}. */
    private final SecureRandom secureRandom = new SecureRandom();

    private final EksService eksService;
    private final EksOidcService oidcService;
    private final EksPodIdentityAssociationService associationService;
    private final IamService iamService;
    private final WebIdentityTokenVerifier tokenVerifier;
    private final EksBlockStorageCredentials blockStorageCredentials;
    private final ServiceRoleAuthorizer serviceRoleAuthorizer;

    /** The principal EKS Pod Identity assumes an association's role as. */
    private static final String POD_IDENTITY_PRINCIPAL = ServicePrincipals.of("pods.eks");

    /** The principal EKS assumes a cluster role as. */
    private static final String EKS_SERVICE_PRINCIPAL = ServicePrincipals.of("eks");
    // null in unit tests that run without IAM enforcement
    private final EmulatorConfig config;

    public EksPodIdentityCredentialsController(EksService eksService,
                                               EksOidcService oidcService,
                                               EksPodIdentityAssociationService associationService,
                                               IamService iamService,
                                               WebIdentityTokenVerifier tokenVerifier,
                                               EksBlockStorageCredentials blockStorageCredentials,
                                               ServiceRoleAuthorizer serviceRoleAuthorizer) {
        this(eksService, oidcService, associationService, iamService, tokenVerifier, blockStorageCredentials,
                serviceRoleAuthorizer, null);
    }

    @Inject
    public EksPodIdentityCredentialsController(EksService eksService,
                                               EksOidcService oidcService,
                                               EksPodIdentityAssociationService associationService,
                                               IamService iamService,
                                               WebIdentityTokenVerifier tokenVerifier,
                                               EksBlockStorageCredentials blockStorageCredentials,
                                               ServiceRoleAuthorizer serviceRoleAuthorizer,
                                               EmulatorConfig config) {
        this.serviceRoleAuthorizer = serviceRoleAuthorizer;
        this.eksService = eksService;
        this.oidcService = oidcService;
        this.associationService = associationService;
        this.iamService = iamService;
        this.tokenVerifier = tokenVerifier;
        this.blockStorageCredentials = blockStorageCredentials;
        this.config = config;
    }

    @GET
    @Produces(MediaTypes.APPLICATION_JSON_UTF8)
    public Response getCredentials(@HeaderParam("Authorization") String authHeader) {
        if (authHeader == null || authHeader.isBlank()) {
            return error(400, "Service account token cannot be empty\n");
        }

        String token = authHeader.trim();
        if (token.regionMatches(true, 0, "Bearer", 0, 6)) {
            token = token.substring(6).trim();
        }
        if (token.isEmpty()) {
            return error(400, "Service account token cannot be empty\n");
        }

        Optional<EksBlockStorageCredentials.ClusterRef> blockStorage = blockStorageCredentials.clusterFor(token);
        if (blockStorage.isPresent()) {
            return blockStorageControllerCredentials(blockStorage.get());
        }

        Optional<String> maybeIssuer = tokenVerifier.peekIssuer(token);
        if (maybeIssuer.isEmpty()) {
            return error(400, "Service account token cannot be parsed\n");
        }
        String issuer = maybeIssuer.get();

        Optional<Cluster> maybeCluster = eksService.findClusterByIssuer(issuer);
        Optional<RSAPublicKey> maybeKey = oidcService.findVerificationKey(issuer);
        if (maybeCluster.isEmpty() || maybeKey.isEmpty()) {
            return error(400, "The web identity token issuer is not recognized\n");
        }

        Cluster cluster = maybeCluster.get();
        RSAPublicKey publicKey = maybeKey.get();

        WebIdentityToken verified;
        try {
            verified = tokenVerifier.verify(token, publicKey, issuer, POD_IDENTITY_AUDIENCE);
        } catch (ExpiredTokenException e) {
            return error(400, "The web identity token that was passed is expired\n");
        } catch (InvalidTokenException e) {
            return error(400, "InvalidToken: " + e.getMessage() + "\n");
        } catch (Exception e) {
            return error(400, "Service account token cannot be parsed: " + e.getMessage() + "\n");
        }

        String sub = verified.subject();
        if (sub == null || !sub.startsWith(SERVICE_ACCOUNT_PREFIX)) {
            return error(400, "Service account token subject is invalid\n");
        }
        String rest = sub.substring(SERVICE_ACCOUNT_PREFIX.length());
        int colon = rest.indexOf(':');
        if (colon <= 0 || colon == rest.length() - 1) {
            return error(400, "Service account token subject is invalid\n");
        }
        String namespace = rest.substring(0, colon);
        String serviceAccount = rest.substring(colon + 1);

        String callerAccountId = AwsArnUtils.accountOrDefault(cluster.getArn(), cluster.getAccountId());
        Optional<PodIdentityAssociation> maybeAssociation = RequestScopes.callAs(callerAccountId,
                () -> associationService.findAssociation(cluster, namespace, serviceAccount));
        if (maybeAssociation.isEmpty()) {
            return error(404, "ResourceNotFoundException: No association found for service account: "
                    + serviceAccount + "\n");
        }

        PodIdentityAssociation association = maybeAssociation.get();
        Optional<String> refusal = podIdentityRefusal(serviceRoleAuthorizer, cluster, callerAccountId, association,
                verified.claims().path("kubernetes.io").path("pod"));
        if (refusal.isPresent()) {
            return error(400, "AccessDeniedException: The role of the association cannot be assumed: "
                    + refusal.get() + "\n");
        }
        return roleCredentials(callerAccountId, association.roleArn(),
                podIdentitySessionName(cluster.getName(), association.serviceAccount()), association.policy(),
                "The role of the association cannot be assumed: ");
    }

    /**
     * Why Pod Identity may not assume the role of {@code association} on {@code cluster}, or empty when it may: in the
     * cluster's own account, trusting {@code pods.eks.amazonaws.com}, with the session tags it sends (which a trust
     * condition may name) unless the association turns them off. For no pod in particular, so without a pod's tags.
     */
    static Optional<String> podIdentityRefusal(ServiceRoleAuthorizer serviceRoles, Cluster cluster, String accountId,
                                               PodIdentityAssociation association) {
        return podIdentityRefusal(serviceRoles, cluster, accountId, association, MissingNode.getInstance());
    }

    private static Optional<String> podIdentityRefusal(ServiceRoleAuthorizer serviceRoles, Cluster cluster,
                                                       String accountId, PodIdentityAssociation association,
                                                       JsonNode pod) {
        return serviceRoles.refusalWithRequestKeys(association.roleArn(), accountId, POD_IDENTITY_PRINCIPAL, null, null,
                IamConditionContextResolver.requestTagKeys(sessionTags(cluster, association, pod)), List.of());
    }

    /**
     * The session tags Pod Identity sends with the assume
     * (https://docs.aws.amazon.com/eks/latest/userguide/pod-id-abac.html): the cluster's ARN and name, the namespace
     * and service account of the association, and the name and UID of {@code pod}, the token's claim. None when the
     * association disables session tags.
     */
    private static Map<String, String> sessionTags(Cluster cluster, PodIdentityAssociation association, JsonNode pod) {
        if (Boolean.TRUE.equals(association.disableSessionTags())) {
            return Map.of();
        }
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("eks-cluster-arn", cluster.getArn());
        tags.put("eks-cluster-name", cluster.getName());
        tags.put("kubernetes-namespace", association.namespace());
        tags.put("kubernetes-service-account", association.serviceAccount());
        tags.put("kubernetes-pod-name", JsonNodes.asText(pod.path("name"), null));
        tags.put("kubernetes-pod-uid", JsonNodes.asText(pod.path("uid"), null));
        tags.values().removeIf(value -> value == null || value.isBlank());
        return tags;
    }

    /**
     * The cluster role's credentials, for EKS Auto Mode's EBS CSI controller, which acts as the cluster role on AWS
     * ({@code AmazonEKSBlockStoragePolicy} is attached to it).
     */
    private Response blockStorageControllerCredentials(EksBlockStorageCredentials.ClusterRef ref) {
        Optional<Cluster> cluster = eksService.findAuthenticationCluster(ref.accountId(), ref.region(), ref.name());
        // Block storage turned off ends the token at once, before the reconcile that revokes it runs.
        if (cluster.isEmpty() || cluster.get().getRoleArn() == null || cluster.get().getRoleArn().isBlank()
                || !StorageConfig.blockStorageOn(cluster.get().getStorageConfig())) {
            return error(400, "AccessDeniedException: The cluster role cannot be assumed\n");
        }
        String callerAccountId = AwsArnUtils.accountOrDefault(cluster.get().getArn(), ref.accountId());
        // As EKS assumes the cluster role: in the cluster's own account, trusting eks.amazonaws.com for the cluster.
        Optional<String> refusal = serviceRoleAuthorizer.refusal(cluster.get().getRoleArn(), callerAccountId,
                EKS_SERVICE_PRINCIPAL, cluster.get().getArn(), List.of());
        if (refusal.isPresent()) {
            return error(400, "AccessDeniedException: The cluster role cannot be assumed: " + refusal.get() + "\n");
        }
        return roleCredentials(callerAccountId, cluster.get().getRoleArn(),
                truncatedSessionName("eks-block-storage-" + ref.name()), blockStorageSessionPolicy(ref.region()),
                "The cluster role cannot be assumed: ");
    }

    /** The EC2 calls Auto Mode's EBS CSI driver makes: AmazonEKSBlockStoragePolicy's, and the deletes and reads. */
    static final List<String> BLOCK_STORAGE_EC2_ACTIONS = List.of(
            "ec2:CreateVolume", "ec2:DeleteVolume", "ec2:AttachVolume", "ec2:DetachVolume", "ec2:ModifyVolume",
            "ec2:EnableFastSnapshotRestores", "ec2:CreateSnapshot", "ec2:DeleteSnapshot", "ec2:CreateTags",
            "ec2:DeleteTags", "ec2:DescribeAvailabilityZones", "ec2:DescribeInstances", "ec2:DescribeVolumes",
            "ec2:DescribeVolumesModifications", "ec2:DescribeSnapshots", "ec2:DescribeTags");

    /** The KMS calls EC2 makes for the driver's encrypted volumes, which the session may make only through EC2. */
    static final List<String> BLOCK_STORAGE_KMS_ACTIONS = List.of(
            "kms:CreateGrant", "kms:GenerateDataKeyWithoutPlaintext", "kms:Decrypt", "kms:ReEncrypt*",
            "kms:DescribeKey");

    /**
     * The session policy of the controller's session. On AWS the cluster role's credentials never reach a node; here
     * the token that gets them is a file on the cluster's node, so the session is held to what the driver does: the
     * EC2 calls of {@link #BLOCK_STORAGE_EC2_ACTIONS}, and a KMS key only through EC2 in the cluster's Region
     * ({@code kms:ViaService}), as an encrypted volume uses it. The cluster role's own policies still apply on top. A
     * Region that is not a plain Region name gets no KMS statement, so it never reaches the document's text.
     */
    static String blockStorageSessionPolicy(String region) {
        String ec2 = "{\"Effect\":\"Allow\",\"Action\":" + jsonArray(BLOCK_STORAGE_EC2_ACTIONS)
                + ",\"Resource\":\"*\"}";
        if (region == null || !REGION_NAME.matcher(region).matches()) {
            return "{\"Version\":\"2012-10-17\",\"Statement\":[" + ec2 + "]}";
        }
        String viaService = "ec2." + region + "." + AwsRegions.dnsSuffixFor(region);
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + ec2 + ","
                + "{\"Effect\":\"Allow\",\"Action\":" + jsonArray(BLOCK_STORAGE_KMS_ACTIONS) + ",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"kms:ViaService\":\"" + viaService + "\"}}}]}";
    }

    private static final Pattern REGION_NAME = Pattern.compile("[a-z]+(-[a-z]+)+-\\d+");

    private static String jsonArray(List<String> values) {
        return "[\"" + String.join("\",\"", values) + "\"]";
    }

    /** Credentials of a session of {@code roleArn}, named {@code sessionName}, minted in {@code callerAccountId}. */
    private Response roleCredentials(String callerAccountId, String roleArn, String sessionName, String policy,
                                     String deniedMessage) {
        String roleAccountId = AwsArnUtils.accountOrDefault(roleArn, callerAccountId);
        // EKS Pod Identity first assumes "the role in the association that is in this account", the cluster's, and
        // reaches another account only through the association's target role, as EKS assumes the cluster role in the
        // cluster's own account: under IAM enforcement a role of another account gets no credentials.
        if (enforcementEnabled() && !Objects.equals(callerAccountId, roleAccountId)) {
            return error(400, "AccessDeniedException: " + deniedMessage + roleArn + "\n");
        }

        String accessKeyId = "ASIA" + randomId(16);
        String secretAccessKey = randomSecret(40);
        String sessionToken = randomSecret(200);
        Instant expiration = Instant.now().plus(Duration.ofHours(1));

        String roleName = roleArn.contains("/") ? AwsArnUtils.afterLastSlash(roleArn) : roleArn;
        // EKS Auth assumes the association's role through STS, so a role that is gone gets no
        // credentials. The lookup is by name only, and enforcement loads a session's policies the
        // same way, so a role recreated under another path is refused too: it is not the role the
        // association names.
        Optional<IamRole> role = iamService.findRole(roleAccountId, roleName)
                .filter(found -> IamService.roleArnMatches(roleArn, found));
        if (role.isEmpty()) {
            return error(400, "AccessDeniedException: " + deniedMessage + roleArn + "\n");
        }
        String assumedRoleId = role.map(IamRole::getRoleId).filter(id -> !id.isBlank())
                .map(id -> id + ":" + sessionName)
                .orElse(null);

        // Like STS AssumeRole, store the session in the minting account while its role ARN names
        // the assumed role, including the role's AWS partition when that differs.
        String sessionRoleArn = role.map(IamRole::getArn).filter(AwsArnUtils::isArn).orElse(roleArn);
        RequestScopes.runAs(callerAccountId, () -> iamService.registerSession(
                accessKeyId, secretAccessKey, sessionToken, sessionRoleArn,
                expiration, policy, callerAccountId, sessionName, assumedRoleId));

        EksPodIdentityCredentialsResponse response = new EksPodIdentityCredentialsResponse(
                accessKeyId,
                secretAccessKey,
                sessionToken,
                roleAccountId,
                DateTimeFormatter.ISO_INSTANT.format(expiration)
        );

        return Response.ok(response, MediaType.APPLICATION_JSON).build();
    }

    private boolean enforcementEnabled() {
        return config != null && config.services().iam().enforcementEnabled();
    }

    private Response error(int status, String message) {
        return Response.status(status)
                .entity(message)
                .type(MediaType.TEXT_PLAIN)
                .build();
    }

    private String randomId(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(ALPHANUMERIC.charAt(ThreadLocalRandom.current().nextInt(ALPHANUMERIC.length())));
        }
        return sb.toString();
    }

    private String randomSecret(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(CHARS.charAt(secureRandom.nextInt(CHARS.length())));
        }
        return sb.toString();
    }

    private String podIdentitySessionName(String clusterName, String serviceAccount) {
        return truncatedSessionName("eks-" + (clusterName != null && !clusterName.isBlank() ? clusterName + "-" : "")
                + serviceAccount);
    }

    /** {@code base}, cut to fit STS's 64-character session names, with a random suffix. */
    private String truncatedSessionName(String base) {
        String randomSuffix = randomId(8);
        int maxBaseLen = 64 - 1 - randomSuffix.length();
        if (base.length() > maxBaseLen) {
            base = base.substring(0, maxBaseLen);
        }
        return base + "-" + randomSuffix;
    }
}
