package io.floci.aws.services.eks;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SystemTags;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.services.eks.model.CreatePodIdentityAssociationRequest;
import io.floci.aws.services.eks.model.PodIdentityAssociation;
import io.floci.aws.services.eks.model.PodIdentityAssociationSummary;
import io.floci.aws.services.eks.model.UpdatePodIdentityAssociationRequest;
import io.floci.aws.services.eks.model.WorkloadIdentityConfig;
import io.floci.aws.services.iam.IamService;
import io.floci.core.storage.StorageBackend;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * Manages EKS Pod Identity association metadata.
 * Credentials delivery to pods (webhook and link-local credential endpoint) is separate.
 */
@ApplicationScoped
public class EksPodIdentityAssociationService {

    private static final Pattern WORKLOAD_IDENTITY_TEMPLATE = Pattern.compile("arn:" + AwsArnUtils.PARTITION_REGEX
            + ":iam::[0-9]{12}:" + IamResourceType.WORKLOAD_IDENTITY_TEMPLATE.prefix() + "[^/]+");
    private static final Pattern WORKLOAD_IDENTITY_PROVIDER = Pattern.compile("arn:" + AwsArnUtils.PARTITION_REGEX
            + ":iam::([0-9]{12}|o-[a-z0-9]{10,32}):" + IamResourceType.WORKLOAD_IDENTITY_PROVIDER.prefix() + "[^/]+");
    private static final String ID_ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyz";

    private final StorageBackend<String, StoredAssociation> associations;
    private final IamService iam;
    private final RegionResolver regionResolver;
    // null in unit tests that run without IAM enforcement
    private final EmulatorConfig config;
    private final SecureRandom random = new SecureRandom();

    @Inject
    public EksPodIdentityAssociationService(StorageFactory factory, IamService iam, RegionResolver regionResolver,
                                            EmulatorConfig config) {
        this(factory.create("eks", "eks-pod-identity-associations.json",
                new TypeReference<Map<String, StoredAssociation>>() {}), iam, regionResolver, config);
    }

    EksPodIdentityAssociationService(StorageBackend<String, StoredAssociation> associations, IamService iam,
                                     RegionResolver regionResolver) {
        this(associations, iam, regionResolver, null);
    }

    EksPodIdentityAssociationService(StorageBackend<String, StoredAssociation> associations, IamService iam,
                                     RegionResolver regionResolver, EmulatorConfig config) {
        this.associations = associations;
        this.iam = iam;
        this.regionResolver = regionResolver;
        this.config = config;
    }

    @RegisterForReflection
    public record StoredAssociation(PodIdentityAssociation association, String clientRequestToken) {}

    @RegisterForReflection
    public record Page(List<PodIdentityAssociationSummary> associations, String nextToken) {}

    public synchronized PodIdentityAssociation create(Cluster cluster, CreatePodIdentityAssociationRequest request) {
        requireActiveCluster(cluster);
        if (request == null) {
            throw invalid("Request body is required");
        }
        String namespace = request.namespace();
        if (namespace == null || namespace.isBlank()) {
            throw invalid("namespace is required");
        }
        if (namespace.length() > 63) {
            throw invalid("namespace must be at most 63 characters");
        }
        String serviceAccount = request.serviceAccount();
        if (serviceAccount == null || serviceAccount.isBlank()) {
            throw invalid("serviceAccount is required");
        }
        if (serviceAccount.length() > 63) {
            throw invalid("serviceAccount must be at most 63 characters");
        }
        String roleArn = request.roleArn();
        if (roleArn == null || roleArn.isBlank()) {
            throw invalid("roleArn is required");
        }
        validateRoleArn(roleArn, "roleArn");
        requireClusterAccountRole(cluster, roleArn);

        if (request.targetRoleArn() != null && !request.targetRoleArn().isBlank()) {
            validateTargetRoleArn(request.targetRoleArn());
        }
        if (request.workloadIdentityConfig() != null && request.workloadIdentityConfig().enabled() == null) {
            throw invalid("workloadIdentityConfig.enabled is required");
        }
        WorkloadIdentityConfig workloadIdentity = merged(null, request.workloadIdentityConfig());
        requireWorkloadIdentity(cluster, request.workloadIdentityConfig(), workloadIdentity, request.targetRoleArn());

        Map<String, String> tags = request.tags() == null ? Map.of() : request.tags();
        validateTags(tags);

        String prefix = prefix(cluster);
        String token = request.clientRequestToken();
        List<StoredAssociation> clusterAssociations = associations.scan(key -> key.startsWith(prefix));

        if (token != null && !token.isBlank()) {
            for (StoredAssociation stored : clusterAssociations) {
                if (token.equals(stored.clientRequestToken())) {
                    PodIdentityAssociation previous = stored.association();
                    if (namespace.equals(previous.namespace())
                            && serviceAccount.equals(previous.serviceAccount())
                            && roleArn.equals(previous.roleArn())
                            && Objects.equals(request.targetRoleArn(), previous.targetRoleArn())
                            && Objects.equals(request.disableSessionTags(), previous.disableSessionTags())
                            && Objects.equals(request.policy(), previous.policy())
                            && Objects.equals(workloadIdentity, previous.workloadIdentityConfig())
                            && tags.equals(previous.tags())) {
                        return previous;
                    }
                    throw invalid(EksAddonService.TOKEN_REUSED);
                }
            }
        }

        for (StoredAssociation stored : clusterAssociations) {
            PodIdentityAssociation existing = stored.association();
            if (namespace.equals(existing.namespace()) && serviceAccount.equals(existing.serviceAccount())) {
                throw new AwsException("ResourceInUseException", "Association already exists: " + existing.associationId(), 409);
            }
        }

        String associationId = generateAssociationId();
        // The association lives in the cluster's region and account, which its ARN names.
        String region = regionResolver.regionOf(cluster.getArn());
        String accountId = AwsArnUtils.accountOrDefault(cluster.getArn(),
                cluster.getAccountId() != null ? cluster.getAccountId() : regionResolver.getDefaultAccountId());
        String associationArn = AwsArnUtils.Arn.of("eks", region, accountId,
                EksResourceType.POD_IDENTITY_ASSOCIATION.prefix() + cluster.getName() + "/" + associationId).toString();
        double now = EpochSeconds.fromInstant(Instant.now());
        String externalId = UUID.randomUUID().toString();

        PodIdentityAssociation association = new PodIdentityAssociation(
                cluster.getName(),
                namespace,
                serviceAccount,
                roleArn,
                associationArn,
                associationId,
                Map.copyOf(tags),
                now,
                now,
                null,
                request.targetRoleArn(),
                request.disableSessionTags(),
                externalId,
                request.policy(),
                workloadIdentity
        );
        associations.put(prefix + associationId, new StoredAssociation(association, token));
        return association;
    }

    public synchronized PodIdentityAssociation describe(Cluster cluster, String associationId) {
        requireServingCluster(cluster);
        if (associationId == null || associationId.isBlank()) {
            throw invalid("associationId is required");
        }
        return find(cluster, associationId).orElseThrow(() -> notFound(associationId));
    }

    /** The association {@code associationId} of {@code cluster}, whatever the cluster's status. */
    public synchronized Optional<PodIdentityAssociation> find(Cluster cluster, String associationId) {
        return associations.get(prefix(cluster) + associationId).map(StoredAssociation::association);
    }

    /**
     * Gives an association the roles, session tag setting, policy and workload identity of {@code prior} again, the
     * ones it did not have among them, which UpdatePodIdentityAssociation leaves alone: what undoes a stack's update of
     * it.
     */
    public synchronized void restore(Cluster cluster, PodIdentityAssociation prior) {
        PodIdentityAssociation current = describe(cluster, prior.associationId());
        String key = prefix(cluster) + current.associationId();
        String token = associations.get(key).map(StoredAssociation::clientRequestToken).orElse(null);
        associations.put(key, new StoredAssociation(new PodIdentityAssociation(current.clusterName(),
                current.namespace(), current.serviceAccount(), prior.roleArn(), current.associationArn(),
                current.associationId(), current.tags(), current.createdAt(),
                EpochSeconds.fromInstant(Instant.now()), current.ownerArn(), prior.targetRoleArn(),
                prior.disableSessionTags(), current.externalId(), prior.policy(),
                prior.workloadIdentityConfig()), token));
    }

    public synchronized PodIdentityAssociation update(Cluster cluster, String associationId,
                                                      UpdatePodIdentityAssociationRequest request) {
        requireActiveCluster(cluster);
        if (associationId == null || associationId.isBlank()) {
            throw invalid("associationId is required");
        }
        if (request == null) {
            throw invalid("Request body is required");
        }
        StoredAssociation stored = associations.get(prefix(cluster) + associationId)
                .orElseThrow(() -> notFound(associationId));
        PodIdentityAssociation current = stored.association();

        if (request.roleArn() == null && request.targetRoleArn() == null
                && request.disableSessionTags() == null && request.policy() == null
                && request.workloadIdentityConfig() == null) {
            throw invalid("At least one parameter must be specified in the update request");
        }

        WorkloadIdentityConfig newWorkloadIdentity = merged(current.workloadIdentityConfig(),
                request.workloadIdentityConfig());
        String token = request.clientRequestToken();
        if (token != null && !token.isBlank() && token.equals(stored.clientRequestToken())) {
            boolean matches = (request.roleArn() == null || request.roleArn().equals(current.roleArn()))
                    && Objects.equals(valueOrNull(request.targetRoleArn()), current.targetRoleArn())
                    && Objects.equals(request.disableSessionTags(), current.disableSessionTags())
                    && Objects.equals(request.policy(), current.policy())
                    && Objects.equals(newWorkloadIdentity, current.workloadIdentityConfig());
            if (matches) {
                return current;
            }
            throw invalid(EksAddonService.TOKEN_REUSED);
        }

        String newRoleArn = current.roleArn();
        if (request.roleArn() != null) {
            validateRoleArn(request.roleArn(), "roleArn");
            requireClusterAccountRole(cluster, request.roleArn());
            newRoleArn = request.roleArn();
        }
        String newTargetRoleArn = current.targetRoleArn();
        if (request.targetRoleArn() != null) {
            newTargetRoleArn = valueOrNull(request.targetRoleArn());
            if (newTargetRoleArn != null) {
                validateTargetRoleArn(newTargetRoleArn);
            }
        }
        requireWorkloadIdentity(cluster, request.workloadIdentityConfig(), newWorkloadIdentity, newTargetRoleArn);
        Boolean newDisableSessionTags = request.disableSessionTags() != null
                ? request.disableSessionTags() : current.disableSessionTags();
        String newPolicy = request.policy() != null ? request.policy() : current.policy();

        double now = EpochSeconds.fromInstant(Instant.now());
        PodIdentityAssociation updated = new PodIdentityAssociation(
                current.clusterName(),
                current.namespace(),
                current.serviceAccount(),
                newRoleArn,
                current.associationArn(),
                current.associationId(),
                current.tags(),
                current.createdAt(),
                now,
                current.ownerArn(),
                newTargetRoleArn,
                newDisableSessionTags,
                current.externalId(),
                newPolicy,
                newWorkloadIdentity
        );
        associations.put(prefix(cluster) + associationId,
                new StoredAssociation(updated, token != null ? token : stored.clientRequestToken()));
        return updated;
    }

    public synchronized PodIdentityAssociation delete(Cluster cluster, String associationId) {
        requireActiveCluster(cluster);
        PodIdentityAssociation existing = describe(cluster, associationId);
        associations.delete(prefix(cluster) + associationId);
        return existing;
    }

    public synchronized Page list(Cluster cluster, String namespace, String serviceAccount,
                                  Integer maxResults, String nextToken) {
        requireServingCluster(cluster);
        int limit = Pagination.validatePageSize(maxResults, 100, 100, "InvalidParameterException");
        String prefix = prefix(cluster);
        String after = "";
        if (nextToken != null && !nextToken.isBlank()) {
            try {
                String decoded = Base64Url.decode(nextToken);
                if (!decoded.startsWith(prefix + "\n")) {
                    throw invalid("nextToken does not belong to this cluster");
                }
                after = decoded.substring(prefix.length() + 1);
                if (after.isBlank()) {
                    throw invalid("Invalid nextToken");
                }
            } catch (IllegalArgumentException exception) {
                throw invalid("Invalid nextToken");
            }
        }
        String cursor = after;
        List<PodIdentityAssociation> remaining = associations.scan(key -> key.startsWith(prefix)).stream()
                .map(StoredAssociation::association)
                .filter(a -> namespace == null || namespace.isBlank() || namespace.equals(a.namespace()))
                .filter(a -> serviceAccount == null || serviceAccount.isBlank() || serviceAccount.equals(a.serviceAccount()))
                .filter(a -> a.associationId().compareTo(cursor) > 0)
                .sorted(Comparator.comparing(PodIdentityAssociation::associationId))
                .toList();

        List<PodIdentityAssociationSummary> page = remaining.stream()
                .limit(limit)
                .map(PodIdentityAssociationSummary::from)
                .toList();

        String token = remaining.size() > limit
                ? Base64Url.encode(prefix + "\n" + page.getLast().associationId())
                : null;

        return new Page(page, token);
    }

    public synchronized void deleteClusterAssociations(Cluster cluster) {
        String prefix = prefix(cluster);
        for (StoredAssociation stored : associations.scan(key -> key.startsWith(prefix))) {
            associations.delete(prefix + stored.association().associationId());
        }
    }

    /** The association of a pod's service account, also while the cluster is UPDATING: its pods keep their roles. */
    public synchronized Optional<PodIdentityAssociation> findAssociation(Cluster cluster,
                                                                         String namespace,
                                                                         String serviceAccount) {
        if (cluster == null || !cluster.serving()) {
            return Optional.empty();
        }
        String prefix = prefix(cluster);
        return associations.scan(key -> key.startsWith(prefix)).stream()
                .map(StoredAssociation::association)
                .filter(a -> a.namespace().equals(namespace) && a.serviceAccount().equals(serviceAccount))
                .findFirst();
    }

    /**
     * Applies {@code change} to the tags of the association {@code associationArn} names on
     * {@code cluster} and returns them, or empty when the cluster has no association with that ARN.
     * This is how TagResource, UntagResource and ListTagsForResource reach an association.
     */
    public synchronized Optional<Map<String, String>> retag(Cluster cluster, String associationId, String associationArn,
                                                            UnaryOperator<Map<String, String>> change) {
        String key = prefix(cluster) + associationId;
        Optional<StoredAssociation> found = associations.get(key)
                .filter(stored -> associationArn.equals(stored.association().associationArn()));
        if (found.isEmpty()) {
            return Optional.empty();
        }
        PodIdentityAssociation current = found.get().association();
        Map<String, String> tags = Map.copyOf(change.apply(current.tags() == null ? Map.of() : current.tags()));
        if (!tags.equals(current.tags())) {
            PodIdentityAssociation retagged = new PodIdentityAssociation(current.clusterName(), current.namespace(),
                    current.serviceAccount(), current.roleArn(), current.associationArn(), current.associationId(),
                    tags, current.createdAt(), current.modifiedAt(), current.ownerArn(), current.targetRoleArn(),
                    current.disableSessionTags(), current.externalId(), current.policy(),
                    current.workloadIdentityConfig());
            associations.put(key, new StoredAssociation(retagged, found.get().clientRequestToken()));
        }
        return Optional.of(tags);
    }

    /**
     * The tags of the association {@code associationId} of {@code cluster} in {@code account}, read in place, if its ARN
     * is {@code associationArn}.
     */
    Optional<Map<String, String>> tagsInAccount(String account, Cluster cluster, String associationId,
                                                String associationArn) {
        return AccountAwareStorageBackend.readInAccount(associations, account, prefix(cluster) + associationId)
                .filter(stored -> associationArn.equals(stored.association().associationArn()))
                .map(stored -> stored.association().tags());
    }

    private static String prefix(Cluster cluster) {
        String base = cluster.getArn() != null ? cluster.getArn() : cluster.getName();
        return base + "/" + Objects.toString(cluster.getCreatedAt()) + "/";
    }

    /** For what reads alone: an association is described while its cluster is UPDATING, too. */
    private static void requireServingCluster(Cluster cluster) {
        if (cluster == null || !cluster.serving()) {
            requireActiveCluster(cluster);
        }
    }

    private static void requireActiveCluster(Cluster cluster) {
        if (cluster == null) {
            throw new AwsException("ResourceNotFoundException", "Cluster not found", 404);
        }
        if (cluster.getStatus() != ClusterStatus.ACTIVE) {
            throw new AwsException("InvalidRequestException", "Cluster must be ACTIVE", 400);
        }
    }

    /**
     * The role must exist in the account the ARN names. Its partition only has to be well formed:
     * an account keeps one IAM namespace whichever partition a request is for, and STS AssumeRole
     * accepts the same role ARNs through {@link IamService#roleArnMatches}.
     */
    private void validateRoleArn(String roleArn, String fieldName) {
        AwsArnUtils.Arn arn = AwsArnUtils.isArn(roleArn) ? AwsArnUtils.parse(roleArn) : null;
        if (arn == null || !arn.partition().matches(AwsArnUtils.PARTITION_REGEX)
                || !"iam".equals(arn.service()) || !arn.region().isEmpty() || !arn.accountId().matches("[0-9]{12}")
                || !arn.resource().startsWith(IamResourceType.ROLE.prefix()) || arn.resource().startsWith(IamResourceType.SERVICE_LINKED_ROLE.prefix())
                || roleArn.endsWith("/")) {
            throw invalid(fieldName + " must identify an IAM role");
        }
        String roleName = AwsArnUtils.afterLastSlash(roleArn);
        iam.findRole(arn.accountId(), roleName)
                .filter(role -> IamService.roleArnMatches(roleArn, role))
                .orElseThrow(() -> invalid("IAM role does not exist"));
    }

    /**
     * Under IAM enforcement, refuses an association role of another account than the cluster's. EKS Pod Identity
     * first assumes "the role in the association that is in this account" (CreatePodIdentityAssociation) and reaches
     * another account only through the target role, and a role can be passed only to a service of its own account.
     */
    void requireClusterAccountRole(Cluster cluster, String roleArn) {
        if (config == null || !config.services().iam().enforcementEnabled()) {
            return;
        }
        String clusterAccount = AwsArnUtils.accountOrDefault(cluster.getArn(), cluster.getAccountId());
        if (!AwsArnUtils.parse(roleArn).accountId().equals(clusterAccount)) {
            throw invalid("roleArn must identify an IAM role in the cluster's account");
        }
    }

    private static void validateTargetRoleArn(String targetRoleArn) {
        AwsArnUtils.Arn arn = AwsArnUtils.isArn(targetRoleArn) ? AwsArnUtils.parse(targetRoleArn) : null;
        if (arn == null || !arn.partition().matches(AwsArnUtils.PARTITION_REGEX)
                || !"iam".equals(arn.service()) || !arn.region().isEmpty() || !arn.accountId().matches("[0-9]{12}")
                || !arn.resource().startsWith(IamResourceType.ROLE.prefix()) || targetRoleArn.endsWith("/")) {
            throw invalid("targetRoleArn must identify an IAM role");
        }
    }

    private static String valueOrNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    /** What an update leaves: a member it omits keeps its value, and an empty ARN clears the one there is. */
    private static WorkloadIdentityConfig merged(WorkloadIdentityConfig current, WorkloadIdentityConfig requested) {
        if (requested == null) {
            return current;
        }
        WorkloadIdentityConfig from = current == null ? new WorkloadIdentityConfig(false, null, null) : current;
        return new WorkloadIdentityConfig(requested.enabled() == null ? from.enabled() : requested.enabled(),
                requested.templateArn() == null ? from.templateArn() : valueOrNull(requested.templateArn()),
                requested.providerArn() == null ? from.providerArn() : valueOrNull(requested.providerArn()));
    }

    /**
     * What CreatePodIdentityAssociation and UpdatePodIdentityAssociation ask of {@code requested}, null for a request
     * without it, and of {@code next}, what the request leaves: the template of the cluster's account and the provider
     * go together, an enabled workload identity needs both, and it excludes a target role. IAM's templates and
     * providers aren't kept here, so one that does not exist is not refused.
     */
    private static void requireWorkloadIdentity(Cluster cluster, WorkloadIdentityConfig requested,
                                                WorkloadIdentityConfig next, String targetRoleArn) {
        if (requested != null) {
            String template = requested.templateArn();
            String provider = requested.providerArn();
            if ((template == null) != (provider == null)
                    || template != null && template.isEmpty() != provider.isEmpty()) {
                throw invalid("templateArn and providerArn must be provided together");
            }
            if (template != null && !template.isEmpty()) {
                if (!WORKLOAD_IDENTITY_TEMPLATE.matcher(template).matches() || !AwsArnUtils.parse(template).accountId()
                        .equals(AwsArnUtils.accountOrDefault(cluster.getArn(), cluster.getAccountId()))) {
                    throw invalid("templateArn must identify an IAM workload identity template in the cluster's"
                            + " account");
                }
                if (!WORKLOAD_IDENTITY_PROVIDER.matcher(provider).matches()) {
                    throw invalid("providerArn must identify an IAM Workload Identity Provider");
                }
            }
        }
        if (next == null || !Boolean.TRUE.equals(next.enabled())) {
            return;
        }
        if (valueOrNull(next.templateArn()) == null) {
            throw invalid("templateArn and providerArn are required to enable workload identity");
        }
        if (targetRoleArn != null && !targetRoleArn.isBlank()) {
            throw invalid("Workload identity can't be enabled on an association with a targetRoleArn");
        }
    }

    private static void validateTags(Map<String, String> tags) {
        if (SystemTags.counted(tags) > 50 || tags.entrySet().stream().anyMatch(tag -> tag.getKey() == null
                || tag.getKey().isEmpty() || tag.getKey().length() > 128
                || (tag.getKey().startsWith("aws:") || tag.getKey().startsWith("AWS:"))
                        && !SystemTags.given(tag.getKey())
                || tag.getValue() == null || tag.getValue().length() > 256)) {
            throw invalid("Invalid tags");
        }
    }

    private String generateAssociationId() {
        StringBuilder sb = new StringBuilder("a-");
        for (int i = 0; i < 17; i++) {
            sb.append(ID_ALPHABET.charAt(random.nextInt(ID_ALPHABET.length())));
        }
        return sb.toString();
    }

    private static AwsException notFound(String associationId) {
        return new AwsException("ResourceNotFoundException", "No association found for ID: " + associationId, 404);
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterException", message, 400);
    }
}
