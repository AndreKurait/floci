package io.floci.aws.services.eks;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.SystemTags;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.eks.model.Addon;
import io.floci.aws.services.eks.model.AddonHealth;
import io.floci.aws.services.eks.model.AddonInfo;
import io.floci.aws.services.eks.model.AddonNamespaceConfig;
import io.floci.aws.services.eks.model.AddonPodIdentityAssociation;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.services.eks.model.CreateAddonRequest;
import io.floci.aws.services.eks.model.CreatePodIdentityAssociationRequest;
import io.floci.aws.services.eks.model.ErrorDetail;
import io.floci.aws.services.eks.model.PodIdentityAssociation;
import io.floci.aws.services.eks.model.Update;
import io.floci.aws.services.eks.model.UpdateAddonRequest;
import io.floci.aws.services.eks.model.UpdateClusterConfigRequest;
import io.floci.aws.services.eks.model.UpdateParam;
import io.floci.aws.services.iam.IamService;
import io.floci.core.storage.StorageBackend;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Stream;

@ApplicationScoped
public class EksAddonService {

    static final String TOKEN_REUSED = "clientRequestToken was already used with different parameters";

    private static final Logger LOG = Logger.getLogger(EksAddonService.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final int DEFAULT_PAGE_SIZE = 100;
    private static final int MAX_PAGE_SIZE = 100;
    private static final String IN_PROGRESS = "InProgress";
    private static final String FAILED = "Failed";
    /** An RFC 1123 DNS label. */
    private static final Pattern NAMESPACE = Pattern.compile("[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?");

    private final StorageBackend<String, StoredAddon> storage;
    private final StorageBackend<String, StoredUpdate> updatesStorage;
    private final StorageBackend<String, String> deletedArns;
    private final AtomicLong lastUpdateMillis = new AtomicLong();
    private final EksAddonCatalog catalog;
    private final IamService iam;
    private final EksPodIdentityAssociationService podIdentityAssociations;

    @Inject
    public EksAddonService(StorageFactory storageFactory, EksAddonCatalog catalog,
                           IamService iam, EksPodIdentityAssociationService podIdentityAssociations) {
        this(storageFactory.create("eks", "eks-addons.json",
                new TypeReference<Map<String, StoredAddon>>() {}),
                storageFactory.create("eks", "eks-updates.json",
                new TypeReference<Map<String, StoredUpdate>>() {}),
                storageFactory.create("eks", "eks-addon-deleted-arns.json",
                new TypeReference<Map<String, String>>() {}),
                catalog, iam, podIdentityAssociations);
    }

    EksAddonService(StorageBackend<String, StoredAddon> storage,
                    StorageBackend<String, StoredUpdate> updatesStorage,
                    StorageBackend<String, String> deletedArns,
                    EksAddonCatalog catalog,
                    IamService iam,
                    EksPodIdentityAssociationService podIdentityAssociations) {
        this.storage = storage;
        this.updatesStorage = updatesStorage;
        this.deletedArns = deletedArns;
        this.catalog = catalog;
        this.iam = iam;
        this.podIdentityAssociations = podIdentityAssociations;
    }

    @RegisterForReflection
    public record StoredAddon(Addon addon, String clientRequestToken) {}

    /**
     * An update with what it was made to, the add-on {@code addonName}, the node group {@code nodegroupArn} or, with
     * neither, the cluster, and the request that made it: {@code request} for UpdateClusterConfig and {@code kept} for
     * another operation that takes a {@code clientRequestToken}.
     */
    @RegisterForReflection
    public record StoredUpdate(Update update, String addonName, UpdateClusterConfigRequest request,
                               String nodegroupArn, KeptRequest kept) {
        public StoredUpdate(Update update, String addonName) {
            this(update, addonName, null);
        }

        public StoredUpdate(Update update, String addonName, UpdateClusterConfigRequest request) {
            this(update, addonName, request, null, null);
        }
    }

    /** A request as its update keeps it: {@code body} is its JSON, the entries of its maps in order. */
    @RegisterForReflection
    public record KeptRequest(String operation, String clientRequestToken, String body) {
        static KeptRequest of(String operation, String clientRequestToken, Object request) {
            return new KeptRequest(operation, clientRequestToken, MAPPER.writer()
                    .with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).writeValueAsString(request));
        }
    }

    @RegisterForReflection
    public record AddonNamesPage(List<String> addons, String nextToken) {}

    @RegisterForReflection
    public record AddonVersionsPage(List<AddonInfo> addons, String nextToken) {}

    public synchronized Addon create(Cluster cluster, CreateAddonRequest request) {
        requireActiveCluster(cluster);
        if (request == null || request.addonName() == null || request.addonName().isBlank()) {
            throw new AwsException("InvalidParameterException", "addonName is required", 400);
        }

        String addonName = request.addonName().trim();
        if (!catalog.isKnownAddon(addonName)) {
            throw new AwsException("InvalidParameterException",
                    "Addon name '" + addonName + "' is not valid", 400);
        }

        String storageKey = prefix(cluster) + addonName.toLowerCase(Locale.ROOT);
        Optional<StoredAddon> existing = storage.get(storageKey);
        if (existing.isPresent()) {
            StoredAddon stored = existing.get();
            if (request.clientRequestToken() != null && !request.clientRequestToken().isBlank()
                    && request.clientRequestToken().equals(stored.clientRequestToken())) {
                if (parametersMatch(stored.addon(), request)) {
                    return stored.addon();
                }
                throw new AwsException("InvalidParameterException", TOKEN_REUSED, 400);
            }
            throw new AwsException("ResourceInUseException", "Addon already exists: " + addonName, 409);
        }

        String version = (request.addonVersion() != null && !request.addonVersion().isBlank())
                ? request.addonVersion().trim()
                : catalog.resolveDefaultVersion(addonName, cluster.getVersion()).orElse(null);
        if (version == null || !catalog.isVersionSupported(addonName, version, cluster.getVersion())) {
            throw new AwsException("InvalidParameterException",
                    "Addon version specified is not supported", 400);
        }

        if (request.serviceAccountRoleArn() != null && !request.serviceAccountRoleArn().isBlank()) {
            validateRoleArn(request.serviceAccountRoleArn(), "serviceAccountRoleArn");
        }

        if (request.resolveConflicts() != null && !request.resolveConflicts().isBlank()) {
            validateResolveConflicts(request.resolveConflicts());
        }

        Map<String, String> tags = request.tags() != null ? request.tags() : Map.of();
        validateTags(tags);
        String namespace = namespaceOf(request.namespaceConfig());

        List<String> associationArns = createOrLinkPodIdentityAssociations(cluster, namespace,
                request.podIdentityAssociations());

        double now = EpochSeconds.fromInstant(Instant.now());
        String addonArn = generateAddonArn(cluster, addonName);
        Optional<AddonInfo> addonInfo = catalog.findAddon(addonName);
        String owner = addonInfo.map(AddonInfo::owner).orElse("aws");
        String publisher = addonInfo.map(AddonInfo::publisher).orElse("eks");

        Addon addon = new Addon(
                addonArn,
                addonName,
                version,
                cluster.getName(),
                "ACTIVE",
                new AddonHealth(List.of()),
                now,
                now,
                request.serviceAccountRoleArn(),
                request.configurationValues(),
                Map.copyOf(tags),
                List.copyOf(associationArns),
                owner,
                publisher,
                request.namespaceConfig()
        );

        storage.put(storageKey, new StoredAddon(addon, request.clientRequestToken()));
        deletedArns.delete(storageKey);
        LOG.infov("Created EKS addon {0} on cluster {1} with version {2}", addonName, cluster.getName(), version);
        return addon;
    }

    public Addon describe(Cluster cluster, String addonName) {
        requireServingCluster(cluster);
        if (addonName == null || addonName.isBlank()) {
            throw new AwsException("InvalidParameterException", "addonName is required", 400);
        }
        return require(cluster, addonName);
    }

    private Addon require(Cluster cluster, String addonName) {
        return find(cluster, addonName).orElseThrow(() -> new AwsException("ResourceNotFoundException",
                "No addon: " + addonName + " found for cluster: " + cluster.getName(), 404));
    }

    /** The add-on {@code addonName} of {@code cluster}, whatever the cluster's status. */
    public Optional<Addon> find(Cluster cluster, String addonName) {
        return storage.get(prefix(cluster) + addonName.trim().toLowerCase(Locale.ROOT)).map(StoredAddon::addon);
    }

    /**
     * Whether {@code cluster} has the add-on stored, whatever the cluster's status: what its node
     * acts on when it starts or is adopted, which can happen while the cluster is not ACTIVE.
     */
    public boolean isInstalled(Cluster cluster, String addonName) {
        if (cluster == null || addonName == null || addonName.isBlank()) {
            return false;
        }
        // Read in the cluster's account, not the request's: restoring a cluster at startup asks with no request.
        return AccountAwareStorageBackend.getInAccount(storage, AwsArnUtils.parse(cluster.getArn()).accountId(),
                prefix(cluster) + addonName.trim().toLowerCase(Locale.ROOT)).isPresent();
    }

    /**
     * Moves a stored add-on from {@code from} to {@code to}: an add-on whose work in the node is still going on is
     * CREATING, and ACTIVE once that work is over. Nothing happens, and nothing is returned, for an add-on that is gone
     * or no longer in {@code from}, as when it was deleted meanwhile. Reads and writes in the cluster's account.
     */
    public synchronized Optional<Addon> transition(Cluster cluster, String addonName, String from, String to) {
        String accountId = AwsArnUtils.parse(cluster.getArn()).accountId();
        String storageKey = prefix(cluster) + addonName.trim().toLowerCase(Locale.ROOT);
        Optional<StoredAddon> stored = AccountAwareStorageBackend.getInAccount(storage, accountId, storageKey);
        if (stored.isEmpty() || !from.equals(stored.get().addon().status())) {
            return Optional.empty();
        }
        Addon current = stored.get().addon();
        Addon moved = new Addon(current.addonArn(), current.addonName(), current.addonVersion(), current.clusterName(),
                to, current.health(), current.createdAt(), EpochSeconds.fromInstant(Instant.now()),
                current.serviceAccountRoleArn(), current.configurationValues(), current.tags(),
                current.podIdentityAssociations(), current.owner(), current.publisher(), current.namespaceConfig());
        AccountAwareStorageBackend.putInAccount(storage, accountId, storageKey,
                new StoredAddon(moved, stored.get().clientRequestToken()));
        return Optional.of(moved);
    }

    public AddonNamesPage list(Cluster cluster, Integer maxResults, String nextToken) {
        requireServingCluster(cluster);
        String p = prefix(cluster);
        List<String> addonNames = storage.scan(key -> key.startsWith(p)).stream()
                .map(stored -> stored.addon().addonName())
                .sorted()
                .toList();

        PaginatedResult<String> result = Pagination.paginate(
                addonNames,
                Function.identity(),
                maxResults,
                nextToken,
                DEFAULT_PAGE_SIZE,
                MAX_PAGE_SIZE,
                "InvalidParameterException"
        );
        return new AddonNamesPage(result.items(), result.nextToken());
    }

    public synchronized Update update(Cluster cluster, String addonName, UpdateAddonRequest request) {
        requireActiveCluster(cluster);
        if (addonName == null || addonName.isBlank()) {
            throw new AwsException("InvalidParameterException", "addonName is required", 400);
        }

        String storageKey = prefix(cluster) + addonName.trim().toLowerCase(Locale.ROOT);
        StoredAddon stored = storage.get(storageKey)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "No addon: " + addonName + " found for cluster: " + cluster.getName(), 404));

        Addon current = stored.addon();
        String newVersion = current.addonVersion();
        List<UpdateParam> params = new ArrayList<>();

        if (request != null) {
            if (request.addonVersion() != null && !request.addonVersion().isBlank()) {
                String requestedVersion = request.addonVersion().trim();
                if (!catalog.isVersionSupported(addonName, requestedVersion, cluster.getVersion())) {
                    throw new AwsException("InvalidParameterException",
                            "Addon version specified is not supported", 400);
                }
                newVersion = requestedVersion;
                params.add(new UpdateParam("Version", newVersion));
            }

            if (request.serviceAccountRoleArn() != null) {
                if (!request.serviceAccountRoleArn().isBlank()) {
                    validateRoleArn(request.serviceAccountRoleArn(), "serviceAccountRoleArn");
                }
                params.add(new UpdateParam("ServiceAccountRoleArn", request.serviceAccountRoleArn()));
            }

            if (request.resolveConflicts() != null && !request.resolveConflicts().isBlank()) {
                validateResolveConflicts(request.resolveConflicts());
                params.add(new UpdateParam("ResolveConflicts", request.resolveConflicts()));
            }

            if (request.configurationValues() != null) {
                params.add(new UpdateParam("ConfigurationValues", request.configurationValues()));
            }
        }

        String updatedRoleArn = request != null && request.serviceAccountRoleArn() != null
                ? (request.serviceAccountRoleArn().isBlank() ? null : request.serviceAccountRoleArn())
                : current.serviceAccountRoleArn();
        String updatedConfig = request != null && request.configurationValues() != null
                ? request.configurationValues()
                : current.configurationValues();

        List<String> updatedAssociations = current.podIdentityAssociations();
        if (request != null && request.podIdentityAssociations() != null) {
            updatedAssociations = replaceAssociations(cluster, current, request.podIdentityAssociations());
            params.add(new UpdateParam("PodIdentityAssociations", serializeAssociations(request.podIdentityAssociations())));
        }

        double now = EpochSeconds.fromInstant(Instant.now());
        Addon updatedAddon = new Addon(
                current.addonArn(),
                current.addonName(),
                newVersion,
                current.clusterName(),
                // an update does not finish the work a create started in the node
                "CREATING".equals(current.status()) ? "CREATING" : "ACTIVE",
                current.health(),
                current.createdAt(),
                now,
                updatedRoleArn,
                updatedConfig,
                current.tags(),
                updatedAssociations,
                current.owner(),
                current.publisher(),
                current.namespaceConfig()
        );

        String token = request != null && request.clientRequestToken() != null
                ? request.clientRequestToken() : stored.clientRequestToken();
        storage.put(storageKey, new StoredAddon(updatedAddon, token));
        LOG.infov("Updated EKS addon {0} on cluster {1}", addonName, cluster.getName());

        return recordUpdate(cluster, "AddonUpdate", params, addonName);
    }

    /**
     * Gives an add-on the version, role and configuration of {@code prior} again, and the Pod Identity associations
     * {@code associations} unless that is null: what undoes a stack's update of it. UpdateAddon cannot, as it leaves
     * alone what a request does not name, so one that had no configuration would keep the update's.
     */
    public synchronized void restore(Cluster cluster, Addon prior, List<AddonPodIdentityAssociation> associations) {
        Addon current = describe(cluster, prior.addonName());
        List<String> arns = associations == null ? current.podIdentityAssociations()
                : replaceAssociations(cluster, current, associations);
        String storageKey = prefix(cluster) + prior.addonName().toLowerCase(Locale.ROOT);
        String token = storage.get(storageKey).map(StoredAddon::clientRequestToken).orElse(null);
        storage.put(storageKey, new StoredAddon(new Addon(current.addonArn(), current.addonName(),
                prior.addonVersion(), current.clusterName(), current.status(), current.health(), current.createdAt(),
                EpochSeconds.fromInstant(Instant.now()), prior.serviceAccountRoleArn(), prior.configurationValues(),
                current.tags(), arns, current.owner(), current.publisher(), current.namespaceConfig()), token));
    }

    /** The role and service account of each Pod Identity association {@code addon} has. */
    public List<AddonPodIdentityAssociation> associationsOf(Cluster cluster, Addon addon) {
        return addon.podIdentityAssociations().stream()
                .flatMap(arn -> podIdentityAssociations.find(cluster, AwsArnUtils.afterLastSlash(arn)).stream())
                .map(held -> new AddonPodIdentityAssociation(held.roleArn(), held.serviceAccount())).toList();
    }

    private List<String> replaceAssociations(Cluster cluster, Addon addon,
                                             List<AddonPodIdentityAssociation> associations) {
        validatePodIdentityAssociations(cluster, associations);
        if (podIdentityAssociations != null && addon.podIdentityAssociations() != null) {
            for (String arn : addon.podIdentityAssociations()) {
                deleteAssociationSilently(cluster, arn);
            }
        }
        return createOrLinkPodIdentityAssociations(cluster, namespaceOf(addon.namespaceConfig()), associations);
    }

    public synchronized Addon delete(Cluster cluster, String addonName, boolean preserve) {
        requireActiveCluster(cluster);
        if (addonName == null || addonName.isBlank()) {
            throw new AwsException("InvalidParameterException", "addonName is required", 400);
        }

        String storageKey = prefix(cluster) + addonName.trim().toLowerCase(Locale.ROOT);
        StoredAddon stored = storage.get(storageKey)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "No addon: " + addonName + " found for cluster: " + cluster.getName(), 404));

        deletedArns.put(storageKey, stored.addon().addonArn());
        storage.delete(storageKey);
        if (preserve) {
            LOG.infov("Deleted EKS addon {0} on cluster {1} (preserve=true)", addonName, cluster.getName());
        } else {
            if (podIdentityAssociations != null && stored.addon().podIdentityAssociations() != null) {
                for (String arn : stored.addon().podIdentityAssociations()) {
                    deleteAssociationSilently(cluster, arn);
                }
            }
            LOG.infov("Deleted EKS addon {0} on cluster {1} (preserve=false)", addonName, cluster.getName());
        }

        Addon current = stored.addon();
        return new Addon(
                current.addonArn(),
                current.addonName(),
                current.addonVersion(),
                current.clusterName(),
                "DELETING",
                current.health(),
                current.createdAt(),
                EpochSeconds.fromInstant(Instant.now()),
                current.serviceAccountRoleArn(),
                current.configurationValues(),
                current.tags(),
                current.podIdentityAssociations(),
                current.owner(),
                current.publisher(),
                current.namespaceConfig()
        );
    }

    /** Retain only the deleted ARN so scoped IAM policies still authorize deletion waiters. */
    public synchronized Optional<String> authorizationArn(Cluster cluster, String addonName) {
        requireServingCluster(cluster);
        if (addonName == null || addonName.isBlank()) {
            return Optional.empty();
        }
        String key = prefix(cluster) + addonName.trim().toLowerCase(Locale.ROOT);
        return storage.get(key).map(stored -> stored.addon().addonArn())
                .or(() -> deletedArns.get(key));
    }

    public synchronized void deleteClusterAddons(Cluster cluster) {
        if (cluster != null) {
            String p = prefix(cluster);
            storage.keys().stream().filter(k -> k.startsWith(p)).toList().forEach(storage::delete);
            updatesStorage.keys().stream().filter(k -> k.startsWith(p)).toList().forEach(updatesStorage::delete);
            deletedArns.keys().stream().filter(k -> k.startsWith(p)).toList().forEach(deletedArns::delete);
            LOG.infov("Purged all addons and updates for cluster {0}", cluster.getName());
        }
    }

    /** Stores an update that always completes at once; {@code addonName} is null for one made to the cluster. */
    public Update recordUpdate(Cluster cluster, String type, List<UpdateParam> params, String addonName) {
        return recordUpdate(cluster, type, params, addonName, null);
    }

    /**
     * As above, keeping the UpdateClusterConfig {@code request} that made the update, so a repeat of its
     * {@code clientRequestToken} finds it again.
     */
    public Update recordUpdate(Cluster cluster, String type, List<UpdateParam> params, String addonName,
                               UpdateClusterConfigRequest request) {
        return store(cluster, type, params, update ->
                new StoredUpdate(update, addonName == null ? null : addonName.trim(), request));
    }

    /**
     * As above, for an update made to the node group {@code nodegroupArn}, or to the cluster when it is null;
     * {@code kept} is null for a stack's.
     */
    public Update recordUpdateOf(Cluster cluster, String nodegroupArn, String type, List<UpdateParam> params,
                                 KeptRequest kept) {
        return store(cluster, type, params, update -> new StoredUpdate(update, null, null, nodegroupArn, kept));
    }

    /**
     * As {@link #recordUpdateOf}, for an update of the cluster's version whose node is still to be replaced:
     * {@code InProgress} until {@link #finishVersionUpdate} ends it.
     */
    public Update startVersionUpdate(Cluster cluster, List<UpdateParam> params, KeptRequest kept) {
        return store(cluster, IN_PROGRESS, EksClusterVersions.UPGRADE, params,
                update -> new StoredUpdate(update, null, null, null, kept));
    }

    /** The Kubernetes version the cluster's version update in progress moves it to, if it has one. */
    public Optional<String> versionUpdateInProgress(Cluster cluster) {
        return versionUpdatesInProgress(cluster).flatMap(stored -> stored.update().params().stream())
                .filter(param -> "Version".equals(param.type())).map(UpdateParam::value).findFirst();
    }

    /** Ends the cluster's version update in progress, if it has one: {@code Failed} when {@code failure} says why. */
    public void finishVersionUpdate(Cluster cluster, String failure) {
        List<ErrorDetail> errors = failure == null ? List.of()
                : List.of(new ErrorDetail("Unknown", failure, List.of(cluster.getName())));
        for (StoredUpdate stored : versionUpdatesInProgress(cluster).toList()) {
            putVersionUpdate(cluster, stored, failure == null ? "Successful" : FAILED, errors);
        }
    }

    /**
     * Puts the cluster's newest version update back {@code InProgress} when it is {@code Failed}, for a start of Floci
     * that tries the node of its cluster again. False when no update failed last; an update that is still in progress,
     * as when such a start was stopped, goes on.
     */
    public boolean resumeFailedVersionUpdate(Cluster cluster) {
        Optional<StoredUpdate> newest = versionUpdates(cluster)
                .max(Comparator.comparingDouble(stored -> stored.update().createdAt()));
        newest.filter(stored -> FAILED.equals(stored.update().status()))
                .ifPresent(stored -> putVersionUpdate(cluster, stored, IN_PROGRESS, List.of()));
        return newest.isPresent() && versionUpdateInProgress(cluster).isPresent();
    }

    private void putVersionUpdate(Cluster cluster, StoredUpdate stored, String status, List<ErrorDetail> errors) {
        Update update = stored.update();
        updatesStorage.put(prefix(cluster) + update.id(), new StoredUpdate(new Update(update.id(), status,
                update.type(), update.params(), update.createdAt(), errors), null, null, null, stored.kept()));
    }

    private Stream<StoredUpdate> versionUpdatesInProgress(Cluster cluster) {
        return versionUpdates(cluster).filter(stored -> IN_PROGRESS.equals(stored.update().status()));
    }

    /** The updates of the cluster's own version, up or back, and not a node group's. */
    private Stream<StoredUpdate> versionUpdates(Cluster cluster) {
        String p = prefix(cluster);
        return updatesStorage.scan(k -> k.startsWith(p)).stream()
                .filter(stored -> stored.addonName() == null && stored.nodegroupArn() == null
                        && (EksClusterVersions.UPGRADE.equals(stored.update().type())
                        || EksClusterVersions.ROLLBACK.equals(stored.update().type())));
    }

    private Update store(Cluster cluster, String type, List<UpdateParam> params,
                         Function<Update, StoredUpdate> stored) {
        return store(cluster, "Successful", type, params, stored);
    }

    private Update store(Cluster cluster, String status, String type, List<UpdateParam> params,
                         Function<Update, StoredUpdate> stored) {
        // Each a millisecond after the one before at least, as the time is what puts updates in order.
        long createdAt = lastUpdateMillis.updateAndGet(last -> Math.max(last + 1, Instant.now().toEpochMilli()));
        Update update = new Update(UUID.randomUUID().toString(), status, type, params,
                EpochSeconds.fromMillis(createdAt), List.of());
        updatesStorage.put(prefix(cluster) + update.id(), stored.apply(update));
        return update;
    }

    /**
     * The update an earlier request of the operation and token of {@code kept} made to the node group
     * {@code nodegroupArn}, or to the cluster when it is null. Empty when there is none or {@code kept} has no token;
     * the token of an earlier request with another body is refused.
     */
    public Optional<Update> repeatedUpdate(Cluster cluster, String nodegroupArn, KeptRequest kept) {
        if (kept.clientRequestToken() == null || kept.clientRequestToken().isBlank()) {
            return Optional.empty();
        }
        String p = prefix(cluster);
        Optional<StoredUpdate> earlier = updatesStorage.scan(k -> k.startsWith(p)).stream()
                .filter(stored -> stored.kept() != null && Objects.equals(nodegroupArn, stored.nodegroupArn())
                        && kept.operation().equals(stored.kept().operation())
                        && kept.clientRequestToken().equals(stored.kept().clientRequestToken()))
                .findFirst();
        if (earlier.isPresent() && !kept.equals(earlier.get().kept())) {
            throw new AwsException("InvalidParameterException", TOKEN_REUSED, 400);
        }
        return earlier.map(StoredUpdate::update);
    }

    /** The cluster's newest update that changed its Kubernetes version, up or back; one that failed changed none. */
    public Optional<Update> lastVersionChange(Cluster cluster) {
        return versionUpdates(cluster).map(StoredUpdate::update).filter(update -> !FAILED.equals(update.status()))
                .max(Comparator.comparingDouble(Update::createdAt));
    }

    /** The update an earlier UpdateClusterConfig with this {@code clientRequestToken} made, with its request. */
    public Optional<StoredUpdate> findConfigUpdateByToken(Cluster cluster, String token) {
        String p = prefix(cluster);
        return updatesStorage.scan(k -> k.startsWith(p)).stream()
                .filter(stored -> stored.request() != null && token.equals(stored.request().clientRequestToken()))
                .findFirst();
    }

    /**
     * The ids of the updates made to the cluster itself, or to the add-on {@code addonName} or the node group
     * {@code nodegroupArn} when one is named, oldest first.
     */
    public PaginatedResult<String> listUpdateIds(Cluster cluster, String addonName, String nodegroupArn,
                                                 Integer maxResults, String nextToken) {
        String p = prefix(cluster);
        boolean addonNamed = addonName != null && !addonName.isBlank();
        List<Update> updates = updatesStorage.scan(key -> key.startsWith(p)).stream()
                .filter(u -> Objects.equals(nodegroupArn, u.nodegroupArn())
                        && (addonNamed ? isOfAddon(u, addonName) : u.addonName() == null))
                .map(StoredUpdate::update)
                .toList();
        // Pagination orders by cursor, so the cursor leads with the fixed-width creation time to keep oldest first.
        PaginatedResult<Update> page = Pagination.paginate(updates,
                u -> String.format("%020.6f|%s", u.createdAt(), u.id()), maxResults, nextToken, DEFAULT_PAGE_SIZE,
                MAX_PAGE_SIZE, "InvalidParameterException");
        return new PaginatedResult<>(page.items().stream().map(Update::id).toList(), page.nextToken());
    }

    public boolean hasAddon(Cluster cluster, String addonName) {
        return storage.get(prefix(cluster) + addonName.trim().toLowerCase(Locale.ROOT)).isPresent();
    }

    /**
     * The update {@code updateId}. {@code addonName} is the add-on it must be of when it is named, and
     * {@code nodegroupArn} the node group, which EKS requires for a node group's update.
     */
    public Update describeUpdate(Cluster cluster, String updateId, String addonName, String nodegroupArn) {
        StoredUpdate stored = storedUpdate(cluster, updateId);
        if (addonName != null && !addonName.isBlank() && !isOfAddon(stored, addonName)) {
            throw new AwsException("ResourceNotFoundException",
                    "No update: " + updateId + " found for addon: " + addonName, 404);
        }
        if (!Objects.equals(nodegroupArn, stored.nodegroupArn())) {
            throw new AwsException("ResourceNotFoundException", "No update: " + updateId + " found for "
                    + (nodegroupArn == null ? "cluster: " + cluster.getName() : "nodegroup: " + nodegroupArn), 404);
        }
        return stored.update();
    }

    private static boolean isOfAddon(StoredUpdate stored, String addonName) {
        return stored.addonName() != null && stored.addonName().trim().equalsIgnoreCase(addonName.trim());
    }

    /**
     * The ARN of the add-on or node group the update {@code updateId} was made to, whether or not the request names
     * it; empty for an update of the cluster.
     */
    public Optional<String> updatedResourceArn(Cluster cluster, String updateId) {
        StoredUpdate stored = storedUpdate(cluster, updateId);
        return stored.addonName() != null ? Optional.of(require(cluster, stored.addonName()).addonArn())
                : Optional.ofNullable(stored.nodegroupArn());
    }

    /** Found whatever the cluster's status: a version update is polled while the cluster is UPDATING. */
    private StoredUpdate storedUpdate(Cluster cluster, String updateId) {
        if (cluster == null) {
            throw new AwsException("ResourceNotFoundException", "Cluster not found", 404);
        }
        if (updateId == null || updateId.isBlank()) {
            throw new AwsException("InvalidParameterException", "updateId is required", 400);
        }
        return updatesStorage.get(prefix(cluster) + updateId)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "No update: " + updateId + " found for cluster: " + cluster.getName(), 404));
    }

    public AddonVersionsPage describeAddonVersions(String addonName, String kubernetesVersion,
                                                  Integer maxResults, String nextToken,
                                                  List<String> publishers, List<String> types, List<String> owners) {
        List<AddonInfo> filtered = catalog.describeVersions(addonName, kubernetesVersion, publishers, types, owners);
        PaginatedResult<AddonInfo> result = Pagination.paginate(
                filtered,
                AddonInfo::addonName,
                maxResults,
                nextToken,
                DEFAULT_PAGE_SIZE,
                MAX_PAGE_SIZE,
                "InvalidParameterException"
        );
        return new AddonVersionsPage(result.items(), result.nextToken());
    }

    private void validatePodIdentityAssociations(Cluster cluster, List<AddonPodIdentityAssociation> associations) {
        if (associations == null || associations.isEmpty()) {
            return;
        }
        for (AddonPodIdentityAssociation assoc : associations) {
            if (assoc.roleArn() == null || assoc.roleArn().isBlank()
                    || assoc.serviceAccount() == null || assoc.serviceAccount().isBlank()) {
                throw new AwsException("InvalidParameterException",
                        "roleArn and serviceAccount are required for podIdentityAssociations", 400);
            }
            validateRoleArn(assoc.roleArn(), "roleArn");
            // Checked for every association before any is made, so a refused one leaves none of the others.
            if (podIdentityAssociations != null) {
                podIdentityAssociations.requireClusterAccountRole(cluster, assoc.roleArn());
            }
        }
    }

    private static String serializeAssociations(List<AddonPodIdentityAssociation> associations) {
        if (associations == null) {
            return "[]";
        }
        try {
            return MAPPER.writeValueAsString(associations);
        } catch (JacksonException e) {
            return "[]";
        }
    }

    private List<String> createOrLinkPodIdentityAssociations(Cluster cluster,
                                                             String namespace,
                                                             List<AddonPodIdentityAssociation> associations) {
        if (associations == null || associations.isEmpty()) {
            return List.of();
        }
        validatePodIdentityAssociations(cluster, associations);
        List<String> arns = new ArrayList<>();
        for (AddonPodIdentityAssociation assoc : associations) {
            if (podIdentityAssociations != null) {
                CreatePodIdentityAssociationRequest req = new CreatePodIdentityAssociationRequest(
                        cluster.getName(),
                        namespace,
                        assoc.serviceAccount(),
                        assoc.roleArn(),
                        null,
                        Map.of(),
                        null,
                        null,
                        null
                );
                PodIdentityAssociation created = podIdentityAssociations.create(cluster, req);
                arns.add(created.associationArn());
            } else {
                String assocId = "a-" + UUID.randomUUID().toString().replace("-", "").substring(0, 17);
                arns.add(childArn(cluster, EksResourceType.POD_IDENTITY_ASSOCIATION.prefix() + cluster.getName() + "/" + assocId));
            }
        }
        return arns;
    }

    private void deleteAssociationSilently(Cluster cluster, String associationArn) {
        if (associationArn == null || associationArn.isBlank() || podIdentityAssociations == null) {
            return;
        }
        String associationId = AwsArnUtils.afterLastSlash(associationArn);
        try {
            podIdentityAssociations.delete(cluster, associationId);
        } catch (AwsException e) {
            LOG.debugf("Ignored error deleting pod identity association %s: %s", associationId, e.getMessage());
        }
    }

    /** Where an add-on's service accounts are: the namespace its request names, or else the add-ons' own. */
    private static String namespaceOf(AddonNamespaceConfig config) {
        if (config == null || config.namespace() == null) {
            return "kube-system";
        }
        if (!NAMESPACE.matcher(config.namespace()).matches()) {
            throw new AwsException("InvalidParameterException",
                    "namespaceConfig.namespace must be a valid RFC 1123 DNS label: " + config.namespace(), 400);
        }
        return config.namespace();
    }

    /**
     * Applies {@code change} to the tags of the add-on {@code addonArn} names on {@code cluster} and
     * returns them, or empty when the cluster has no add-on with that ARN. This is how TagResource,
     * UntagResource and ListTagsForResource reach an add-on.
     */
    public synchronized Optional<Map<String, String>> retag(Cluster cluster, String addonName, String addonArn,
                                                            UnaryOperator<Map<String, String>> change) {
        String storageKey = prefix(cluster) + addonName.toLowerCase(Locale.ROOT);
        Optional<StoredAddon> found = storage.get(storageKey)
                .filter(stored -> addonArn.equals(stored.addon().addonArn()));
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Addon current = found.get().addon();
        Map<String, String> tags = Map.copyOf(change.apply(current.tags() == null ? Map.of() : current.tags()));
        if (!tags.equals(current.tags())) {
            Addon retagged = new Addon(current.addonArn(), current.addonName(), current.addonVersion(),
                    current.clusterName(), current.status(), current.health(), current.createdAt(),
                    current.modifiedAt(), current.serviceAccountRoleArn(), current.configurationValues(), tags,
                    current.podIdentityAssociations(), current.owner(), current.publisher(), current.namespaceConfig());
            storage.put(storageKey, new StoredAddon(retagged, found.get().clientRequestToken()));
        }
        return Optional.of(tags);
    }

    /**
     * The tags of the add-on {@code addonName} of {@code cluster} in {@code account}, read in place, if its ARN is
     * {@code addonArn}.
     */
    Optional<Map<String, String>> tagsInAccount(String account, Cluster cluster, String addonName, String addonArn) {
        return AccountAwareStorageBackend.readInAccount(storage, account,
                        prefix(cluster) + addonName.toLowerCase(Locale.ROOT))
                .filter(stored -> addonArn.equals(stored.addon().addonArn()))
                .map(stored -> stored.addon().tags());
    }

    private static String prefix(Cluster cluster) {
        return cluster.getArn() + "/" + Objects.toString(cluster.getCreatedAt()) + "/";
    }

    private static String generateAddonArn(Cluster cluster, String addonName) {
        return childArn(cluster, EksResourceType.ADDON.prefix() + cluster.getName() + "/" + addonName + "/"
                + UUID.randomUUID());
    }

    /** An EKS resource in the cluster's partition, region and account. */
    private static String childArn(Cluster cluster, String resource) {
        AwsArnUtils.Arn clusterArn = AwsArnUtils.parse(cluster.getArn());
        return new AwsArnUtils.Arn(clusterArn.partition(), "eks", clusterArn.region(), clusterArn.accountId(), resource)
                .toString();
    }

    /** For what reads alone: an add-on is described while its cluster is UPDATING, too. */
    private static void requireServingCluster(Cluster cluster) {
        if (cluster == null || !cluster.serving()) {
            requireActiveCluster(cluster);
        }
    }

    static void requireActiveCluster(Cluster cluster) {
        if (cluster == null) {
            throw new AwsException("ResourceNotFoundException", "Cluster not found", 404);
        }
        if (cluster.getStatus() != ClusterStatus.ACTIVE) {
            throw new AwsException("InvalidRequestException",
                    "Cluster must be ACTIVE, but was " + cluster.getStatus(), 400);
        }
    }

    private void validateRoleArn(String roleArn, String fieldName) {
        if (roleArn == null || roleArn.isBlank()) {
            throw new AwsException("InvalidParameterException", fieldName + " is required", 400);
        }
        AwsArnUtils.Arn arn = AwsArnUtils.isArn(roleArn) ? AwsArnUtils.parse(roleArn) : null;
        if (arn == null || !arn.partition().matches(AwsArnUtils.PARTITION_REGEX)
                || !"iam".equals(arn.service()) || !arn.region().isEmpty() || !arn.accountId().matches("[0-9]{12}")
                || !arn.resource().startsWith(IamResourceType.ROLE.prefix()) || arn.resource().startsWith(IamResourceType.SERVICE_LINKED_ROLE.prefix())
                || roleArn.endsWith("/")) {
            throw new AwsException("InvalidParameterException", fieldName + " must identify an IAM role", 400);
        }
        if (iam != null) {
            String roleName = AwsArnUtils.afterLastSlash(roleArn);
            iam.findRole(arn.accountId(), roleName)
                    .filter(role -> IamService.roleArnMatches(roleArn, role))
                    .orElseThrow(() -> new AwsException("InvalidParameterException", "Role not found: " + roleArn, 400));
        }
    }

    private static void validateResolveConflicts(String resolveConflicts) {
        String upper = resolveConflicts.toUpperCase(Locale.ROOT);
        if (!"OVERWRITE".equals(upper) && !"NONE".equals(upper) && !"PRESERVE".equals(upper)) {
            throw new AwsException("InvalidParameterException",
                    "Unsupported resolveConflicts value: " + resolveConflicts, 400);
        }
    }

    private static void validateTags(Map<String, String> tags) {
        if (tags == null) {
            return;
        }
        if (SystemTags.counted(tags) > 50) {
            throw new AwsException("InvalidParameterException", "Too many tags: maximum is 50", 400);
        }
        for (Map.Entry<String, String> entry : tags.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (key == null || key.isBlank() || key.length() > 128) {
                throw new AwsException("InvalidParameterException", "Invalid tag key: " + key, 400);
            }
            if (value == null || value.length() > 256) {
                throw new AwsException("InvalidParameterException", "Invalid tag value: " + value, 400);
            }
        }
    }

    private static boolean parametersMatch(Addon existing, CreateAddonRequest request) {
        Map<String, String> existingTags = existing.tags() != null ? existing.tags() : Map.of();
        Map<String, String> requestTags = request.tags() != null ? request.tags() : Map.of();
        return Objects.equals(existing.serviceAccountRoleArn(), request.serviceAccountRoleArn())
                && Objects.equals(existing.configurationValues(), request.configurationValues())
                && (request.addonVersion() == null || request.addonVersion().isBlank()
                        || Objects.equals(existing.addonVersion(), request.addonVersion()))
                && Objects.equals(existing.namespaceConfig(), request.namespaceConfig())
                && Objects.equals(existingTags, requestTags);
    }
}
