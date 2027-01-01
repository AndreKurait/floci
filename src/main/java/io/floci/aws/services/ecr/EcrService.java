package io.floci.aws.services.ecr;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.StarWildcard;
import io.floci.aws.core.common.concurrent.KeyedWriteLocks;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ecr.model.AuthorizationData;
import io.floci.aws.services.ecr.model.Image;
import io.floci.aws.services.ecr.model.ImageDetail;
import io.floci.aws.services.ecr.model.ImageFailure;
import io.floci.aws.services.ecr.model.ImageIdentifier;
import io.floci.aws.services.ecr.model.ImageMetadata;
import io.floci.aws.services.ecr.model.LifecyclePolicyPreview;
import io.floci.aws.services.ecr.model.PullThroughCacheRule;
import io.floci.aws.services.ecr.model.RegistrySettings;
import io.floci.aws.services.ecr.model.Repository;
import io.floci.aws.services.ecr.model.RepositoryCreationTemplate;
import io.floci.aws.services.ecr.registry.EcrRegistryAuthorization;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.ecr.registry.EcrStorageNames;
import io.floci.aws.services.ecr.registry.RegistryHttpClient;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.PolicyPrincipalIds;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;

@ApplicationScoped
public class EcrService implements ResourceProvider, Resettable, AccountPurgeable {

    /**
     * A private ECR registry host in any partition, {@code <account>.dkr.ecr.<region>.<dnsSuffix>},
     * matched the same way {@code EcrRegistryManager} recognises an ECR image URI.
     */
    private static final Pattern ECR_UPSTREAM_HOST = Pattern.compile(
            "[0-9]{12}\\.dkr\\.ecr\\.[a-z0-9-]+\\." + AwsPartitions.dnsSuffixRegex());

    private static final Logger LOG = Logger.getLogger(EcrService.class);
    private static final String NAME_PART = "[a-z0-9]+(?:(?:\\.|_|__|-+)[a-z0-9]+)*";
    /** The pattern of a repository's name in ECR's API model, but for its length. */
    private static final Pattern REPO_NAME = Pattern.compile(NAME_PART + "(?:/" + NAME_PART + ")*");
    private static final String REPOSITORY_RESOURCE = EcrResourceType.REPOSITORY.prefix();
    private static final Pattern MANIFEST_DIGEST = Pattern.compile("sha256:[0-9a-f]{64}");
    private static final Pattern LAYER_DIGEST = Pattern.compile("[a-zA-Z0-9-_+.]+:[a-fA-F0-9]+");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final Pattern ECR_IMAGE_TAG = Pattern.compile("[a-zA-Z0-9_.-]{1,300}");
    /** The OCI distribution spec's tag grammar, which the backing registry's manifest URL takes. */
    private static final Pattern REGISTRY_IMAGE_TAG = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9._-]{0,127}");
    private static final Set<String> UPSTREAM_REGISTRIES = Set.of(
            "ecr", "ecr-public", "quay", "k8s", "docker-hub",
            "github-container-registry", "azure-container-registry",
            "gitlab-container-registry", "chainguard");
    /** The upstream registries ECR reads with the credentials of a secret, and those it reads without any. */
    private static final Set<String> SECRET_UPSTREAMS = Set.of("docker-hub", "github-container-registry",
            "azure-container-registry", "gitlab-container-registry", "chainguard");
    private static final Set<String> OPEN_UPSTREAMS = Set.of("ecr-public", "quay", "k8s");
    private static final ObjectReader SINGLE_JSON_VALUE =
            MAPPER.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final int MAX_REPO_NAME_LENGTH = 256;
    private static final int MAX_PULL_TIME_EXCLUSIONS = 100;
    private static final int MIN_LIFECYCLE_POLICY_LENGTH = 100;
    private static final int MAX_LIFECYCLE_POLICY_LENGTH = 30720;
    private static final Map<String, String> ACCOUNT_SETTING_DEFAULTS = Map.of(
            "BASIC_SCAN_TYPE_VERSION", "AWS_NATIVE", "REGISTRY_POLICY_SCOPE", "V2", "BLOB_MOUNTING", "DISABLED");

    @Inject
    EcrRegistryAuthorization registryAuthorization;

    @Inject
    EcrRepositoryKeys repositoryKeys;

    @Inject
    EcrPolicies policies;

    private final StorageBackend<String, Repository> repoStore;
    private final StorageBackend<String, ImageMetadata> imageMetaStore;
    // Keep the first timestamp across write failures. Access is guarded by imageMetaStore.
    private final Map<String, ImageMetadata> pendingImagePushes = new HashMap<>();
    private final StorageBackend<String, PullThroughCacheRule> pullThroughCacheRuleStore;
    private final StorageBackend<String, RegistrySettings> registrySettingsStore;
    private final Map<String, Object> repositoryMonitors = new ConcurrentHashMap<>();
    private final Object creationPruneGate = new Object();
    private final EcrLifecyclePreviews previews = new EcrLifecyclePreviews(this);
    private final Map<String, Object> registryLocks = new ConcurrentHashMap<>();
    private final StorageBackend<String, RepositoryCreationTemplate> templateStore;
    private final EcrRegistryManager registryManager;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private IamService iamService;
    private final EcrLayerUploads layerUploads = new EcrLayerUploads(this::discardUpload);
    private final Set<String> inFlightImmutableTags = ConcurrentHashMap.newKeySet();
    private final KeyedWriteLocks<String> repositoryWriteLocks = new KeyedWriteLocks<>();
    // Held while a repository's tags are copied, changed and put in place of the map it held, which is never changed.
    // The copy is put one entry at a time, as the map always was, so ListTagsForResource keeps the order it listed.
    private final Object tagLock = new Object();
    // When the sweep last applied each repository's lifecycle policy, with the text it applied, so a policy put since
    // reads as never applied. Kept in memory: a restart only delays the next report by one sweep.
    private final Map<String, LifecycleEvaluation> lifecycleEvaluations = new ConcurrentHashMap<>();
    // Held, per repository, by the lifecycle sweep while it applies the policy, and by every change to the policy or
    // to the repository's existence, so the sweep applies a policy only to the repository that still holds it.
    private final KeyedWriteLocks<String> lifecycleLocks = new KeyedWriteLocks<>();
    // Counts the writes each backing registry repository has had, so the sweep, which reads the images without the
    // write lock, can tell that none was written before it takes the lock to expire some.
    private final Map<String, AtomicLong> repositoryWrites = new ConcurrentHashMap<>();
    // What each repository's manifests say about manifest lists and subjects, by digest: a manifest's content never
    // changes, so the sweep reads only the manifests it has not read before.
    private final Map<String, Map<String, ManifestReferences>> manifestReferences = new ConcurrentHashMap<>();
    // How many times a preview reads the images before it reads them holding the write lock; see stableLifecycleImages.
    private static final int PREVIEW_OPTIMISTIC_READS = 3;

    /** The closed accounts whose images are gone, so that trying the purge again does not start the registry again. */
    private final Set<String> purgedAccounts = ConcurrentHashMap.newKeySet();

    private record LifecycleEvaluation(String policyText, Instant evaluatedAt) {}

    /** The images a manifest list names, and the image an artifact names as its subject, null for none. */
    private record ManifestReferences(Set<String> listed, String subject) {}

    @Inject
    public EcrService(StorageFactory factory,
                      EcrRegistryManager registryManager,
                      EmulatorConfig config,
                      RegionResolver regionResolver) {
        this(factory.create("ecr", "repositories.json",
                        new TypeReference<Map<String, Repository>>() {}),
                factory.create("ecr", "image-metadata.json",
                        new TypeReference<Map<String, ImageMetadata>>() {}),
                factory.create("ecr", "pull-through-cache-rules.json",
                        new TypeReference<Map<String, PullThroughCacheRule>>() {}),
                factory.create("ecr", "registry-settings.json",
                        new TypeReference<Map<String, RegistrySettings>>() {}),
                factory.create("ecr", "repository-creation-templates.json",
                        new TypeReference<Map<String, RepositoryCreationTemplate>>() {}),
                registryManager, config, regionResolver);
    }

    EcrService(StorageBackend<String, Repository> repoStore,
               StorageBackend<String, ImageMetadata> imageMetaStore,
               StorageBackend<String, PullThroughCacheRule> pullThroughCacheRuleStore,
               EcrRegistryManager registryManager,
               EmulatorConfig config,
               RegionResolver regionResolver) {
        this(repoStore, imageMetaStore, pullThroughCacheRuleStore, new InMemoryStorage<>(), new InMemoryStorage<>(),
                registryManager, config, regionResolver);
    }

    EcrService(StorageBackend<String, Repository> repoStore,
               StorageBackend<String, ImageMetadata> imageMetaStore,
               StorageBackend<String, PullThroughCacheRule> pullThroughCacheRuleStore,
               StorageBackend<String, RegistrySettings> registrySettingsStore,
               StorageBackend<String, RepositoryCreationTemplate> templateStore,
               EcrRegistryManager registryManager,
               EmulatorConfig config,
               RegionResolver regionResolver) {
        this.repoStore = repoStore;
        this.imageMetaStore = imageMetaStore;
        this.pullThroughCacheRuleStore = pullThroughCacheRuleStore;
        this.registrySettingsStore = registrySettingsStore;
        this.templateStore = templateStore;
        this.registryManager = registryManager;
        this.config = config;
        this.regionResolver = regionResolver;
        this.registryManager.setReconcileHook(this::reconcileFromCatalog);
    }

    public boolean isDisabled() {
        return !config.services().ecr().enabled();
    }

    /**
     * Whether Floci's ECR holds the image: true or false when its registry answered, empty when it cannot say (ECR
     * disabled, no Docker, or a registry error, which is not an absence). The registry is started before the
     * repository is looked up, so metadata lost on a restart is reconciled from its catalog first. A digest in the
     * URI wins over its tag.
     */
    public Optional<Boolean> holdsImage(EcrRegistryManager.EcrImage image) {
        if (!registryManager.tryEnsureStarted()) {
            return Optional.empty();
        }
        registryManager.ensureCatalogReconciled();
        try {
            Repository repo = requireRepo(image.repository(), image.registryId(), image.region());
            // Strict: a catalog that cannot be read must not fall back to a namespaced name and HEAD the wrong path.
            String internal = resolveRegistryRepoNameStrict(repo.getRegistryId(), image.region(), image.repository());
            String ref = image.digest() != null ? image.digest() : image.tag();
            return Optional.of(registryManager.httpClient().headManifestDigestStrict(internal, ref, null) != null);
        } catch (AwsException e) {
            if ("RepositoryNotFoundException".equals(e.getErrorCode())) {
                // Until the catalog has been read, a repository the registry holds may have no metadata yet.
                return registryManager.isCatalogReconciled() ? Optional.of(false) : Optional.empty();
            }
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (Exception e) {
            LOG.debugv("Registry cannot say whether it holds {0}: {1}", image, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Whether Floci's registry answered that it does not hold the image (see {@link #holdsImage}) while the Docker daemon
     * does, under {@code reference}.
     */
    public boolean isOnlyOnDockerHost(EcrRegistryManager.EcrImage image, String reference) {
        return !holdsImage(image).orElse(true) && registryManager.isPresentOnDaemon(reference);
    }

    /**
     * The digest of the manifest that an image index in Floci's registry names for a platform, such as
     * {@code linux/arm64}. The index is read by its own digest, never by a tag. Empty where the registry does not hold it
     * or cannot say, and where it is no index or has nothing for that platform.
     */
    public Optional<String> platformDigest(EcrRegistryManager.EcrImage index, String platform) {
        if (index.digest() == null || !registryManager.tryEnsureStarted()) {
            return Optional.empty();
        }
        registryManager.ensureCatalogReconciled();
        try {
            Repository repo = requireRepo(index.repository(), index.registryId(), index.region());
            String internal = resolveRegistryRepoNameStrict(repo.getRegistryId(), index.region(), index.repository());
            RegistryHttpClient.ManifestResult manifest =
                    registryManager.httpClient().getManifest(internal, index.digest(), null);
            return manifest == null || manifest.body() == null ? Optional.empty()
                    : platformDigest(MAPPER.readTree(manifest.body()), platform);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (Exception e) {
            LOG.debugv("Registry cannot say what {0} has for {1}: {2}", index, platform, e.getMessage());
            return Optional.empty();
        }
    }

    /** The entry of that operating system and architecture, before others the one of the very variant. */
    private static Optional<String> platformDigest(JsonNode index, String platform) {
        String[] wanted = platform.split("/", 3);
        if (wanted.length < 2) {
            return Optional.empty();
        }
        String variant = variant(wanted[1], wanted.length > 2 ? wanted[2] : "");
        String first = null;
        for (JsonNode entry : index.path("manifests")) {
            JsonNode has = entry.path("platform");
            String digest = JsonNodes.asText(entry.path("digest"));
            if (!MANIFEST_DIGEST.matcher(digest).matches() || !wanted[0].equals(JsonNodes.asText(has.path("os")))
                    || !wanted[1].equals(JsonNodes.asText(has.path("architecture")))) {
                continue;
            }
            if (variant.equals(variant(wanted[1], JsonNodes.asText(has.path("variant"))))) {
                return Optional.of(digest);
            }
            first = first == null ? digest : first;
        }
        return Optional.ofNullable(first);
    }

    /** Docker leaves the variant out where it is the architecture's first: v8 of arm64. */
    private static String variant(String architecture, String variant) {
        return "arm64".equals(architecture) && variant.isEmpty() ? "v8" : variant;
    }

    /** Whether the Docker daemon already holds this image, so it needs no push to Floci's registry. */
    public boolean isLocallyBuilt(String image) {
        return registryManager.isLocallyBuilt(image);
    }

    // ============================================================
    // Pull through cache rules
    // ============================================================

    public PullThroughCacheRule createPullThroughCacheRule(String ecrRepositoryPrefix,
                                                           String upstreamRegistryUrl,
                                                           String registryId,
                                                           String upstreamRegistry,
                                                           String credentialArn,
                                                           String customRoleArn,
                                                           String upstreamRepositoryPrefix,
                                                           String region) {
        String prefix = cachePrefix(ecrRepositoryPrefix);
        validateUpstreamRegistryUrl(upstreamRegistryUrl);
        requireRuleMember("credentialArn", credentialArn);
        requireRuleMember("customRoleArn", customRoleArn);
        String upstreamPrefix = upstreamRepositoryPrefix == null || upstreamRepositoryPrefix.isBlank()
                ? "ROOT"
                : normalizePullThroughCachePrefix(upstreamRepositoryPrefix);
        requireRuleMember("upstreamRepositoryPrefix", upstreamPrefix);
        if ("ROOT".equals(prefix) && !"ROOT".equals(upstreamPrefix)) {
            throw new AwsException("InvalidParameterException",
                    "upstreamRepositoryPrefix must be ROOT when ecrRepositoryPrefix is ROOT", 400);
        }
        String account = effectiveAccount(registryId);
        requireRuleMember("registryId", account);
        String resolvedUpstreamRegistry = resolveUpstreamRegistry(upstreamRegistry, upstreamRegistryUrl);
        if (credentialArn == null && SECRET_UPSTREAMS.contains(resolvedUpstreamRegistry)) {
            throw unsupportedUpstreamRegistry("The specified upstream registry requires authentication. Specify a "
                    + "valid Secrets Manager ARN containing the upstream registry credentials and try again.");
        }
        if (upstreamHost(upstreamRegistryUrl).startsWith(account + ".dkr.ecr." + region + ".")) {
            throw unsupportedUpstreamRegistry("Upstream registry URL cannot be the same as the cache registry.");
        }
        String key = pullThroughCacheRuleKey(region, account, prefix);
        if (pullThroughCacheRuleStore.get(key).isPresent()) {
            throw new AwsException("PullThroughCacheRuleAlreadyExistsException",
                    "A pull-through cache rule with repository prefix '" + ecrRepositoryPrefix
                            + "' already exists in the registry with id '" + account + "'", 400);
        }

        Instant now = Instant.now();
        PullThroughCacheRule rule = new PullThroughCacheRule();
        rule.setRegistryId(account);
        rule.setEcrRepositoryPrefix(prefix);
        rule.setUpstreamRegistryUrl(upstreamRegistryUrl);
        rule.setUpstreamRegistry(resolvedUpstreamRegistry);
        rule.setCredentialArn(credentialArn);
        rule.setCustomRoleArn(customRoleArn);
        boolean upstreamPrefixRequested = upstreamRepositoryPrefix != null && !upstreamRepositoryPrefix.isBlank();
        rule.setUpstreamRepositoryPrefix(upstreamPrefixRequested || "ecr".equals(resolvedUpstreamRegistry)
                ? upstreamPrefix
                : null);
        rule.setCreatedAt(now);
        rule.setUpdatedAt(now);
        pullThroughCacheRuleStore.put(key, rule);
        return rule;
    }

    public PaginatedResult<PullThroughCacheRule> describePullThroughCacheRules(
            String registryId,
            List<String> ecrRepositoryPrefixes,
            Integer maxResults,
            String nextToken,
            String region) {
        String account = effectiveAccount(registryId);
        requireRuleMember("registryId", account);
        EcrRequestShapes.checkMember("DescribePullThroughCacheRules", "maxResults", maxResults);
        List<PullThroughCacheRule> rules;
        if (ecrRepositoryPrefixes == null) {
            String keyPrefix = region + "::" + account + "::";
            rules = pullThroughCacheRuleStore.scan(key -> key.startsWith(keyPrefix));
        } else {
            EcrRequestShapes.checkMember("DescribePullThroughCacheRules", "ecrRepositoryPrefixes",
                    ecrRepositoryPrefixes);
            rules = new ArrayList<>();
            for (String prefix : ecrRepositoryPrefixes) {
                rules.add(requireRule(prefix, account, region));
            }
        }
        return Pagination.paginate(rules, PullThroughCacheRule::getEcrRepositoryPrefix,
                maxResults == null ? 100 : maxResults, nextToken,
                "ecr-pull-through-cache-rules:" + region + ":" + account, token -> invalidNextToken());
    }

    public PullThroughCacheRule deletePullThroughCacheRule(String ecrRepositoryPrefix,
                                                           String registryId,
                                                           String region) {
        String account = effectiveAccount(registryId);
        requireRuleMember("registryId", account);
        PullThroughCacheRule rule = requireRule(ecrRepositoryPrefix, account, region);
        pullThroughCacheRuleStore.delete(pullThroughCacheRuleKey(region, account, cachePrefix(ecrRepositoryPrefix)));
        return rule;
    }

    public PullThroughCacheRule updatePullThroughCacheRule(String ecrRepositoryPrefix,
                                                           String registryId,
                                                           String credentialArn,
                                                           String customRoleArn,
                                                           String region) {
        String account = effectiveAccount(registryId);
        requireRuleMember("registryId", account);
        requireRuleMember("credentialArn", credentialArn);
        requireRuleMember("customRoleArn", customRoleArn);

        PullThroughCacheRule rule = requireRule(ecrRepositoryPrefix, account, region);
        if ((credentialArn != null || customRoleArn != null)
                && OPEN_UPSTREAMS.contains(rule.getUpstreamRegistry())) {
            throw new AwsException("InvalidParameterException", "Invalid input: Please create an authenticated pull "
                    + "through cache rule to update the credentials", 400);
        }
        if (credentialArn != null) {
            rule.setCredentialArn(credentialArn);
        }
        if (customRoleArn != null) {
            rule.setCustomRoleArn(customRoleArn);
        }
        rule.setUpdatedAt(Instant.now());
        pullThroughCacheRuleStore.put(pullThroughCacheRuleKey(region, account, cachePrefix(ecrRepositoryPrefix)), rule);
        return rule;
    }

    public PullThroughCacheRule validatePullThroughCacheRule(String ecrRepositoryPrefix,
                                                             String registryId,
                                                             String region) {
        String account = effectiveAccount(registryId);
        requireRuleMember("registryId", account);
        return requireRule(ecrRepositoryPrefix, account, region);
    }

    /** The rule stored for {@code asked}, a prefix as a request gives it. */
    private PullThroughCacheRule requireRule(String asked, String account, String region) {
        return pullThroughCacheRuleStore.get(pullThroughCacheRuleKey(region, account, cachePrefix(asked)))
                .orElseThrow(() -> new AwsException("PullThroughCacheRuleNotFoundException",
                        "A pull-through cache rule with repository prefix '" + asked
                                + "' does not exist in the registry with id '" + account + "'", 400));
    }

    /**
     * Recreates {@link Repository} metadata entries for registry namespaces found in the catalog.
     * Namespaces created by Floci are {@code <account>/<region>/<repoName>}; pre-proxy registry
     * namespaces are recovered for the default account and region without moving image storage.
     *
     * <p>The catalog is read when the registry starts, outside any request or inside the one that
     * happened to start it, so each entry is read and written in the account it belongs to: the
     * configured default account for a pre-proxy namespace, the account a namespaced one begins with.
     */
    void reconcileFromCatalog(List<String> catalog) {
        clearMappingsToStorageOfAnotherRepository();
        if (catalog == null || catalog.isEmpty()) {
            return;
        }
        for (String physical : catalog) {
            String defaultAccount = regionResolver.getDefaultAccountId();
            String defaultRegion = regionResolver.getDefaultRegion();
            String legacyKey = key(defaultRegion, defaultAccount, physical);
            // A name that is the storage of another repository is that repository's, whoever has a repository by
            // that name: it is never the default account's pre-proxy bare name.
            boolean legacy = !storageOfAnotherRepository(physical, defaultAccount, defaultRegion, physical, true)
                    && catalogRepository(defaultAccount, legacyKey, defaultRegion, physical).isPresent();
            Optional<EcrStorageNames.Scope> spelled = EcrStorageNames.scopeOf(physical);
            // An entry spelled like the storage of a repository that has no row is, when an older bare repository of
            // that account and Region is named by the whole entry and keeps its images there, that repository's.
            boolean heldByOlder = !legacy && spelled.filter(s -> heldByOlderBareRepository(s, physical, catalog))
                    .isPresent();
            Optional<EcrStorageNames.Scope> scope = legacy || heldByOlder ? Optional.empty() : spelled;
            Optional<EcrStorageNames.Scope> home = heldByOlder ? spelled : scope;
            boolean namespaced = scope.isPresent();
            String account = home.map(EcrStorageNames.Scope::account).orElse(defaultAccount);
            String region = home.map(EcrStorageNames.Scope::region).orElse(defaultRegion);
            String name = scope.map(EcrStorageNames.Scope::repositoryName).orElse(physical);
            String logical = key(region, account, name);
            String uri = registryManager.getRepositoryUri(account, region, name);
            synchronized (repositoryMonitor(account, logical)) {
                Repository next = catalogRepository(account, logical, region, name).map(Repository::new).orElseGet(() -> {
                    Repository fresh = new Repository();
                    fresh.setRepositoryGeneration(UUID.randomUUID().toString());
                    fresh.setRepositoryName(name);
                    fresh.setRegistryId(account);
                    fresh.setRepositoryArn(AwsArnUtils.Arn.of("ecr", region, account, EcrResourceType.REPOSITORY.prefix() + name).toString());
                    fresh.setCreatedAt(Instant.now());
                    return fresh;
                });
                next.setRepositoryArn(AwsArnUtils.Arn.of("ecr", region, account, EcrResourceType.REPOSITORY.prefix() + name).toString());
                next.setRepositoryUri(uri);
                if (!namespaced) {
                    next.setRegistryRepositoryName(physical);
                }
                saveRepository(next, region);
            }
        }
    }

    /**
     * Whether a catalog entry that spells the storage of the repository {@code spelled} names is kept by an older
     * repository of that account and Region named by the whole entry: no repository has that name yet, and the older
     * one keeps its images under the bare entry, by its stored registry name or by the catalog.
     */
    private boolean heldByOlderBareRepository(EcrStorageNames.Scope spelled, String physical, List<String> catalog) {
        String account = spelled.account();
        String region = spelled.region();
        if (repositoryInAccount(account, key(region, account, spelled.repositoryName())).isPresent()) {
            return false;
        }
        return catalogRepository(account, key(region, account, physical), region, physical)
                .filter(older -> usesStorageNamedLikeItself(older, region, catalog)).isPresent();
    }

    /**
     * Clears a registry name stored for a repository when it is the storage of another repository: another account's
     * or Region's, or another repository's of the same account and Region. Such a name is never followed, so left
     * stored it would have the registry endpoint refuse the repository for good, where cleared the repository goes
     * on with its own namespaced storage.
     */
    private void clearMappingsToStorageOfAnotherRepository() {
        List<AccountAwareStorageBackend.AccountEntry<Repository>> rows = AccountAwareStorageBackend
                .entriesInEveryAccount(repoStore, regionResolver.getDefaultAccountId(), logical -> true);
        for (AccountAwareStorageBackend.AccountEntry<Repository> row : rows) {
            Repository repo = row.value();
            String mapping = repo.getRegistryRepositoryName();
            String[] parts = row.key().split("::", 3);
            if (mapping == null || mapping.isBlank() || parts.length != 3 || repo.getRegistryId() == null
                    || !storageOfAnotherRepository(mapping, repo.getRegistryId(), parts[0],
                            repo.getRepositoryName(), true)) {
                continue;
            }
            String account = repo.getRegistryId();
            synchronized (repositoryMonitor(account, row.key())) {
                Optional<Repository> current = repositoryInAccount(account, row.key())
                        .filter(stored -> mapping.equals(stored.getRegistryRepositoryName()));
                if (current.isPresent()) {
                    Repository next = new Repository(current.get());
                    next.setRegistryRepositoryName(null);
                    saveRepository(next, parts[0]);
                    LOG.warnv("Cleared the stored registry name of repository {0}: it is storage of another repository",
                            repo.getRepositoryName());
                }
            }
        }
    }

    /** Catalog recovery also preserves older owned rows that predate persisted repository ARNs. */
    private Optional<Repository> catalogRepository(String account, String logical, String region, String name) {
        String expected = AwsArnUtils.Arn.of("ecr", region, account, EcrResourceType.REPOSITORY.prefix() + name).toString();
        return repositoryInAccount(account, logical).filter(repo -> account.equals(repo.getRegistryId())
                && name.equals(repo.getRepositoryName())
                && (repo.getRepositoryArn() == null || expected.equals(repo.getRepositoryArn())));
    }

    /**
     * The repository stored under {@code key} in {@code account}. An entry from before the store was kept by account
     * is the default account's, as the store reads it, and moves into that account when it asks.
     */
    private Optional<Repository> repositoryInAccount(String account, String key) {
        if (repoStore instanceof AccountAwareStorageBackend<Repository> aware) {
            boolean ownsLegacyEntries = account.equals(regionResolver.getDefaultAccountId());
            return aware.getForAccountMigratingLegacy(account, key, repo -> ownsLegacyEntries);
        }
        return repoStore.get(key);
    }

    // ============================================================
    // Repository creation templates
    // ============================================================

    /**
     * Stores a template under its prefix. Fields left null take ECR's defaults: AES256 encryption
     * and mutable tags.
     */
    public RepositoryCreationTemplate createRepositoryCreationTemplate(RepositoryCreationTemplate requested,
                                                                       String region) {
        validateTemplateFields(requested);
        String account = regionResolver.getAccountId();
        String key = templateKey(region, account, requested.getPrefix());
        synchronized (registryLock(region)) {
            if (templateStore.get(key).isPresent()) {
                throw new AwsException("TemplateAlreadyExistsException",
                        "The repository creation template with prefix '" + requested.getPrefix()
                                + "' already exists in the registry with id '" + account + "'", 400);
            }
            RepositoryCreationTemplate template = new RepositoryCreationTemplate();
            template.setPrefix(requested.getPrefix());
            template.setEncryptionConfiguration(new RepositoryCreationTemplate.EncryptionConfiguration("AES256", null));
            template.setImageTagMutability("MUTABLE");
            applyTemplateFields(template, requested);
            Instant now = Instant.now();
            template.setCreatedAt(now);
            template.setUpdatedAt(now);
            templateStore.put(key, template);
            return template;
        }
    }

    /**
     * Every template in the account and Region, or those named in {@code prefixes}; a prefix with
     * no template is left out, as the model lists no not-found error for this action.
     */
    public PaginatedResult<RepositoryCreationTemplate> describeRepositoryCreationTemplates(
            List<String> prefixes, Integer maxResults, String nextToken, String region) {
        String account = regionResolver.getAccountId();
        List<RepositoryCreationTemplate> templates;
        if (prefixes == null || prefixes.isEmpty()) {
            String keyPrefix = region + "::" + account + "::";
            templates = templateStore.scan(key -> key.startsWith(keyPrefix));
        } else {
            Set<String> keys = new LinkedHashSet<>();
            for (String prefix : prefixes) {
                keys.add(templateKey(region, account, prefix));
            }
            templates = new ArrayList<>();
            for (String key : keys) {
                templateStore.get(key).ifPresent(templates::add);
            }
        }
        return Pagination.paginate(templates, RepositoryCreationTemplate::getPrefix,
                maxResults, nextToken, 100, 1000, "InvalidParameterException");
    }

    /** Replaces each field the request sets; an empty string or list clears it. */
    public RepositoryCreationTemplate updateRepositoryCreationTemplate(RepositoryCreationTemplate requested,
                                                                       String region) {
        validateTemplateFields(requested);
        String key = templateKey(region, regionResolver.getAccountId(), requested.getPrefix());
        synchronized (registryLock(region)) {
            RepositoryCreationTemplate template = templateStore.get(key)
                    .orElseThrow(() -> templateNotFound(requested.getPrefix()));
            applyTemplateFields(template, requested);
            // Exclusion filters mean nothing outside a *_WITH_EXCLUSION mode. Terraform leaves the
            // member out when the filters are removed, so they go when the mode no longer takes them.
            if (!template.getImageTagMutability().endsWith("_WITH_EXCLUSION")) {
                template.setImageTagMutabilityExclusionFilters(null);
            }
            template.setUpdatedAt(Instant.now());
            templateStore.put(key, template);
            return template;
        }
    }

    public RepositoryCreationTemplate deleteRepositoryCreationTemplate(String prefix, String region) {
        String key = templateKey(region, regionResolver.getAccountId(), prefix);
        synchronized (registryLock(region)) {
            RepositoryCreationTemplate template = templateStore.get(key).orElseThrow(() -> templateNotFound(prefix));
            templateStore.delete(key);
            return template;
        }
    }

    /** The registry the templates belong to: the caller's account. */
    public String templateRegistryId() {
        return regionResolver.getAccountId();
    }

    /**
     * The template rules the ECR model can't state; {@code EcrRequestShapes} has already checked
     * the request against the model's types, lengths, patterns and enums.
     */
    private static void validateTemplateFields(RepositoryCreationTemplate t) {
        if (t.getAppliedFor() != null && t.getAppliedFor().isEmpty()) {
            throw invalidTemplate("appliedFor must name at least one of REPLICATION, PULL_THROUGH_CACHE "
                    + "or CREATE_ON_PUSH");
        }
        requireJsonObject(t.getRepositoryPolicy(), "repositoryPolicy");
        requireJsonObject(t.getLifecyclePolicy(), "lifecyclePolicy");
    }

    private static void requireJsonObject(String text, String field) {
        if (text == null || text.isEmpty()) {
            return;
        }
        if (!isJsonObject(text)) {
            throw invalidTemplate(field + " must be a JSON object");
        }
    }

    /** Whether {@code text} is one JSON object with nothing after it, so {@code {} x} is not. */
    private static boolean isJsonObject(String text) {
        try {
            return SINGLE_JSON_VALUE.readTree(text).isObject();
        } catch (JacksonException e) {
            return false;
        }
    }

    /** Copies the fields the request sets; an empty string or list clears the stored value. */
    private static void applyTemplateFields(RepositoryCreationTemplate template, RepositoryCreationTemplate requested) {
        if (requested.getDescription() != null) {
            template.setDescription(emptyToNull(requested.getDescription()));
        }
        if (requested.getEncryptionConfiguration() != null) {
            RepositoryCreationTemplate.EncryptionConfiguration e = requested.getEncryptionConfiguration();
            template.setEncryptionConfiguration(new RepositoryCreationTemplate.EncryptionConfiguration(
                    e.encryptionType(), emptyToNull(e.kmsKey())));
        }
        if (requested.getResourceTags() != null) {
            template.setResourceTags(requested.getResourceTags().isEmpty() ? null
                    : List.copyOf(requested.getResourceTags()));
        }
        if (requested.getImageTagMutability() != null) {
            template.setImageTagMutability(requested.getImageTagMutability());
        }
        if (requested.getImageTagMutabilityExclusionFilters() != null) {
            template.setImageTagMutabilityExclusionFilters(List.copyOf(requested.getImageTagMutabilityExclusionFilters()));
        }
        if (requested.getRepositoryPolicy() != null) {
            template.setRepositoryPolicy(emptyToNull(requested.getRepositoryPolicy()));
        }
        if (requested.getLifecyclePolicy() != null) {
            template.setLifecyclePolicy(emptyToNull(requested.getLifecyclePolicy()));
        }
        if (requested.getAppliedFor() != null) {
            template.setAppliedFor(List.copyOf(new LinkedHashSet<>(requested.getAppliedFor())));
        }
        if (requested.getCustomRoleArn() != null) {
            template.setCustomRoleArn(emptyToNull(requested.getCustomRoleArn()));
        }
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    /** ECR assumes a {@code /} after every prefix, so {@code prod} and {@code prod/} are one template. */
    private static String templateKey(String region, String account, String prefix) {
        String namespace = prefix.endsWith("/") ? prefix.substring(0, prefix.length() - 1) : prefix;
        return region + "::" + account + "::" + namespace;
    }

    private static AwsException invalidTemplate(String message) {
        return new AwsException("InvalidParameterException", message, 400);
    }

    private AwsException templateNotFound(String prefix) {
        return new AwsException("TemplateNotFoundException",
                "The repository creation template with prefix '" + prefix
                        + "' does not exist in the registry with id '" + regionResolver.getAccountId() + "'", 400);
    }

    // ============================================================
    // CreateRepository
    // ============================================================

    public Repository createRepository(String repositoryName,
                                       String registryId,
                                       String imageTagMutability,
                                       Boolean scanOnPush,
                                       String encryptionType,
                                       String kmsKey,
                                       Map<String, String> tags,
                                       String region) {
        return createRepository(repositoryName, registryId, imageTagMutability, null, scanOnPush,
                encryptionType, kmsKey, tags, region);
    }

    /** As {@link #createRepository} for a caller, for one nobody names: refused a KMS key with IAM enforcement on. */
    public Repository createRepository(String repositoryName,
                                       String registryId,
                                       String imageTagMutability,
                                       List<RepositoryCreationTemplate.ExclusionFilter> exclusionFilters,
                                       Boolean scanOnPush,
                                       String encryptionType,
                                       String kmsKey,
                                       Map<String, String> tags,
                                       String region) {
        return createRepository(repositoryName, registryId, imageTagMutability, exclusionFilters, scanOnPush,
                encryptionType, kmsKey, tags, region, null);
    }

    /**
     * Creates a repository for {@code caller}, who grants ECR the AWS KMS key it is encrypted with where it has one
     * ({@link EcrRepositoryKeys#grant}). A null caller is one nobody is checked for with IAM enforcement off, and one
     * that is refused with it on.
     */
    public Repository createRepository(String repositoryName,
                                       String registryId,
                                       String imageTagMutability,
                                       List<RepositoryCreationTemplate.ExclusionFilter> exclusionFilters,
                                       Boolean scanOnPush,
                                       String encryptionType,
                                       String kmsKey,
                                       Map<String, String> tags,
                                       String region,
                                       Caller caller) {
        validateRepoName(repositoryName);
        boolean underKmsKey = EcrRepositoryKeys.uses(encryptionType);
        if (kmsKey != null && !underKmsKey) {
            throw new AwsException("InvalidParameterException", "Invalid parameter at 'encryptionConfiguration' failed "
                    + "to satisfy constraint: 'Invalid encryption configuration: Encryption key should not be set for "
                    + "AES256 encryption.'", 400);
        }
        boolean mutabilityGiven = imageTagMutability != null && !imageTagMutability.isBlank();
        validateTagMutability(mutabilityGiven ? imageTagMutability : "MUTABLE", declaredFilters(exclusionFilters));
        synchronized (creationPruneGate) {
            // Repository records are pure metadata: the ARN and the URI are derived from the
            // configured account, region and registry port, none of which need Docker. Start
            // the backing registry opportunistically so the URI reflects an already-adopted
            // container's published port, but never fail CreateRepository when no Docker
            // daemon is reachable, the registry is retried on the next image operation.
            registryManager.tryEnsureStarted();
            String account = effectiveAccount(registryId);
            String key = key(region, account, repositoryName);
            synchronized (repositoryMonitor(account, key)) {
                if (registryRepository(repositoryName, account, region).isPresent()) {
                    throw new AwsException("RepositoryAlreadyExistsException",
                            "The repository with name '" + repositoryName + "' already exists in the registry with id '"
                                    + account + "'", 400);
                }
                String storage = registryManager.internalRepoName(account, region, repositoryName);
                if (registryRepository(storage, account, region)
                        .filter(older -> usesStorageNamedLikeItself(older, region)).isPresent()) {
                    throw new AwsException("InvalidParameterException", "The repository '" + repositoryName
                            + "' cannot be created while the repository '" + storage + "' of the registry with id '"
                            + account + "' still uses the storage it would take", 400);
                }

                Repository repo = new Repository();
                repo.setRepositoryGeneration(UUID.randomUUID().toString());
                repo.setRepositoryName(repositoryName);
                repo.setRegistryId(account);
                repo.setRepositoryArn(AwsArnUtils.Arn.of("ecr", region, account, EcrResourceType.REPOSITORY.prefix() + repositoryName).toString());
                repo.setRepositoryUri(registryManager.getRepositoryUri(account, region, repositoryName));
                repo.setCreatedAt(Instant.now());
                if (mutabilityGiven) {
                    setTagMutability(repo, imageTagMutability, exclusionFilters);
                }
                if (scanOnPush != null) {
                    repo.setScanOnPush(scanOnPush);
                }
                if (encryptionType != null && !encryptionType.isBlank()) {
                    repo.setEncryptionType(encryptionType);
                }
                repo.setKmsKey(kmsKey);
                if (tags != null) {
                    repo.getTags().putAll(tags);
                }

                if (underKmsKey) {
                    repositoryKeys.grant(repo, caller);
                }
                try {
                    saveRepository(repo, region);
                } catch (RuntimeException e) {
                    if (underKmsKey) {
                        repositoryKeys.retire(repo);
                    }
                    throw e;
                }
                LOG.infov("Created ECR repository {0}/{1}/{2}", region, account, repositoryName);
                return new Repository(repo);
            }
        }
    }

    // ============================================================
    // DescribeRepositories
    // ============================================================

    public List<Repository> describeRepositories(List<String> repositoryNames,
                                                 String registryId,
                                                 String region) {
        String account = effectiveAccount(registryId);
        String prefix = region + "::" + account + "::";

        if (repositoryNames == null || repositoryNames.isEmpty()) {
            List<Repository> repositories = repoStore instanceof AccountAwareStorageBackend<Repository> aware
                    ? aware.scanForAccount(account, k -> k.startsWith(prefix))
                    : repoStore.scan(k -> k.startsWith(prefix));
            return repositories.stream()
                    .map(repo -> refreshRepositoryUri(repo, region))
                    .toList();
        }

        List<Repository> out = new ArrayList<>();
        for (String name : repositoryNames) {
            Repository repo = registryRepository(name, account, region).orElseThrow(() -> notFound(name, account));
            out.add(refreshRepositoryUri(repo, region));
        }
        return out;
    }

    public PaginatedResult<Repository> describeRepositories(List<String> repositoryNames, String registryId,
                                                            String region, Integer maxResults, String nextToken) {
        if (repositoryNames != null && !repositoryNames.isEmpty()) {
            if (maxResults != null || nextToken != null) {
                throw new AwsException("InvalidParameterException",
                        "Pagination cannot be used with repositoryNames.", 400);
            }
            return new PaginatedResult<>(describeRepositories(repositoryNames, registryId, region), null);
        }
        Pagination.validatePageSize(maxResults, 100, 1000, "InvalidParameterException",
                "maxResults must be between 1 and 1000.");
        if (nextToken != null && nextToken.isEmpty()) {
            throw invalidNextToken();
        }
        return Pagination.paginate(describeRepositories(repositoryNames, registryId, region),
                Repository::getRepositoryName, maxResults == null ? 100 : maxResults, nextToken,
                "ecr-describe-repositories:" + region + ":" + effectiveAccount(registryId),
                token -> invalidNextToken());
    }

    public record ScanningConfigurationFailure(String repositoryName, String failureCode, String failureReason) {}

    public record BatchScanningConfigurationResult(List<Repository> repositories,
                                                    List<ScanningConfigurationFailure> failures) {}

    public BatchScanningConfigurationResult batchGetRepositoryScanningConfiguration(
            List<String> repositoryNames, String registryId, String region) {
        String account = effectiveAccount(registryId);
        List<Repository> repositories = new ArrayList<>();
        List<ScanningConfigurationFailure> failures = new ArrayList<>();
        for (String name : repositoryNames) {
            Optional<Repository> repository = repositoryInAccount(account, key(region, account, name));
            if (repository.isPresent()) {
                repositories.add(refreshRepositoryUri(repository.get(), region));
            } else {
                failures.add(new ScanningConfigurationFailure(name, "REPOSITORY_NOT_FOUND",
                        notFound(name, account).getMessage()));
            }
        }
        return new BatchScanningConfigurationResult(repositories, failures);
    }

    // ============================================================
    // DeleteRepository
    // ============================================================

    /** As {@link #deleteRepository(String, String, boolean, String, Caller)}, for a caller nobody names. */
    public Repository deleteRepository(String repositoryName,
                                       String registryId,
                                       boolean force,
                                       String region) {
        return deleteRepository(repositoryName, registryId, force, region, null);
    }

    /**
     * Deletes a repository for {@code caller}, who retires ECR's grants on the AWS KMS key it is encrypted with where
     * it has one ({@link EcrRepositoryKeys#requireRetirable}). A null caller is taken as at the creation.
     */
    public Repository deleteRepository(String repositoryName,
                                       String registryId,
                                       boolean force,
                                       String region,
                                       Caller caller) {
        String lifecycleKey = key(region, effectiveAccount(registryId), repositoryName);
        lockLifecycle(lifecycleKey);
        try {
            return deleteRepositoryUnderLifecycleLock(repositoryName, registryId, force, region, caller);
        } finally {
            unlockLifecycle(lifecycleKey);
        }
    }

    /**
     * Deletes a repository that whoever created it can't finish, with what it holds, unless it has gone by now. It goes
     * by the generation of its create: someone may have deleted it meanwhile and made another one of its name.
     */
    public void deleteCreated(Repository created, String region, Caller caller) {
        String name = created.getRepositoryName();
        String account = created.getRegistryId();
        String lifecycleKey = key(region, account, name);
        // Every delete takes this lock, so the repository compared is the one that goes.
        lockLifecycle(lifecycleKey);
        try {
            if (!hasGone(created, region)) {
                deleteRepositoryUnderLifecycleLock(name, account, true, region, caller);
            }
        } finally {
            unlockLifecycle(lifecycleKey);
        }
    }

    /** Whether {@code created} has gone since its create, whether or not another one has its name. */
    public boolean hasGone(Repository created, String region) {
        return registryRepository(created.getRepositoryName(), created.getRegistryId(), region)
                .filter(stored -> sameLifetime(created, stored)).isEmpty();
    }

    private Repository deleteRepositoryUnderLifecycleLock(String repositoryName, String registryId, boolean force,
                                                          String region, Caller caller) {
        String account = effectiveAccount(registryId);
        String logical = key(region, account, repositoryName);
        Repository repo = registryRepository(repositoryName, account, region).map(Repository::new)
                .orElseThrow(() -> notFound(repositoryName, account));
        RegistryHttpClient http = registryManager.httpClient();
        String physical;
        try {
            physical = http == null ? registryRepositoryName(repo, region)
                    : resolveRegistryRepoNameStrict(account, region, repositoryName);
        } catch (Exception e) {
            throw registryFailure(repositoryName, e);
        }
        lockRepositoryWrites(physical);
        try {
            synchronized (repositoryMonitor(repo, region)) {
                currentRepository(repo, region, true);
            }
            List<String> tags;
            try {
                if (http != null && !physical.equals(resolveRegistryRepoNameStrict(account, region, repositoryName))) {
                    throw new AwsException("ServerException", "Registry namespace changed during deletion", 500);
                }
                tags = http == null ? List.of() : http.listTagsStrict(physical);
            } catch (Exception e) {
                throw registryFailure(repositoryName, e);
            }
            boolean untaggedImages = false;
            if (tags.isEmpty() && !force && http != null) {
                try {
                    untaggedImages = holdsImage(account, region, repositoryName, physical);
                } catch (Exception e) {
                    throw registryFailure(repositoryName, e);
                }
            }
            if ((!tags.isEmpty() || untaggedImages) && !force) {
                throw new AwsException("RepositoryNotEmptyException",
                        "The repository with name '" + repositoryName + "' in registry with id '" + account
                                + "' cannot be deleted because it still contains images", 400);
            }
            if (EcrRepositoryKeys.uses(repo.getEncryptionType())) {
                repositoryKeys.requireRetirable(repo, caller);
            }
            if (force && http != null) {
                try {
                    registryManager.deleteRepositoryStorageByInternalName(physical);
                } catch (Exception e) {
                    throw registryFailure(repositoryName, e);
                }
            }
            synchronized (repositoryMonitor(repo, region)) {
                currentRepository(repo, region, true);
                deleteOldImageMetadata(repo, region);
                // The metadata and parent stores are separate commits. A refused parent deletion
                // can retain the old preview after metadata cleanup; recreation is still refused.
                if (repoStore instanceof AccountAwareStorageBackend<Repository> aware) {
                    aware.getForAccountMigratingLegacy(account, logical, value -> sameLifetime(repo, value));
                    aware.deleteAllAtomicallyForAccounts(Map.of(account, Set.of(logical)));
                } else {
                    repoStore.deleteAllAtomically(Set.of(logical));
                }
            }
        } finally {
            unlockRepositoryWrites(physical);
        }
        if (!repo.getKmsGrantIds().isEmpty()) {
            repositoryKeys.retire(repo);
        }
        lifecycleEvaluations.remove(logical);
        synchronized (creationPruneGate) {
            synchronized (registryManager) {
                if (!hasRepositories()) {
                    registryManager.pruneStorage();
                }
            }
        }
        LOG.infov("Deleted ECR repository {0}/{1}/{2}", region, account, repositoryName);
        repo.setRepositoryUri(registryManager.getRepositoryUri(account, region, repositoryName));
        return repo;
    }

    private void deleteOldImageMetadata(Repository repo, String region) {
        String account = repo.getRegistryId();
        String prefix = key(region, account, repo.getRepositoryName()) + "::";
        synchronized (imageMetaStore) {
            Set<String> keys = imageMetaStore instanceof AccountAwareStorageBackend<ImageMetadata> aware
                    ? aware.keysIncludingLegacyForAccount(account, logical -> logical.startsWith(prefix))
                    : imageMetaStore.keys();
            Set<String> deletions = new LinkedHashSet<>();
            for (String logical : keys) {
                if (logical.startsWith(prefix)) {
                    AccountAwareStorageBackend.readInAccount(imageMetaStore, account, logical)
                            .filter(value -> belongsToGeneration(value, repo)).ifPresent(value -> deletions.add(logical));
                }
            }
            deleteImageMetadataKeys(account, deletions);
            pendingImagePushes.entrySet().removeIf(entry -> entry.getKey().startsWith(prefix)
                    && belongsToGeneration(entry.getValue(), repo));
        }
    }

    // ============================================================
    // GetAuthorizationToken
    // ============================================================

    public List<AuthorizationData> getAuthorizationToken(List<String> registryIds) {
        if (registryIds == null) {
            return List.of(getAuthorizationToken());
        }
        if (registryIds.isEmpty() || registryIds.size() > 10
                || registryIds.stream().anyMatch(id -> id == null || !id.matches("[0-9]{12}"))) {
            throw new AwsException("InvalidParameterException", "registryIds must contain 1 to 10 twelve-digit account IDs", 400);
        }
        EcrRegistryAuthorization.IssuedToken issued = registryAuthorization.issue(regionResolver.getRegion());
        String token = issued.authorizationToken();
        Instant expires = issued.expiresAt();
        return registryIds.stream().map(account -> new AuthorizationData(token, expires,
                registryManager.getProxyEndpoint(account, regionResolver.getRegion()))).toList();
    }

    public AuthorizationData getAuthorizationToken() {
        // Deliberately not gated on the backing registry: AWS answers this call from the
        // control plane, and both values here are computed without Docker. Gating it made
        // every SDK client retry a 500 before its first repository call.
        EcrRegistryAuthorization.IssuedToken issued = registryAuthorization.issue(regionResolver.getRegion());
        String token = issued.authorizationToken();
        Instant expires = issued.expiresAt();
        String proxy = registryManager.getProxyEndpoint();
        return new AuthorizationData(token, expires, proxy);
    }

    // ============================================================
    // ListImages / DescribeImages / BatchGetImage / BatchDeleteImage
    // ============================================================

    public PaginatedResult<ImageIdentifier> listImages(String repositoryName, String registryId, String region,
                                                       Integer maxResults, String nextToken) {
        return listImages(repositoryName, registryId, region, maxResults, nextToken, null);
    }

    public PaginatedResult<ImageIdentifier> listImages(String repositoryName, String registryId, String region,
                                                       Integer maxResults, String nextToken, String tagStatus) {
        return listImages(repositoryName, registryId, region, maxResults, nextToken, tagStatus, null);
    }

    public PaginatedResult<ImageIdentifier> listImages(String repositoryName, String registryId, String region,
                                                       Integer maxResults, String nextToken, String tagStatus,
                                                       String imageStatus) {
        String status = normalizeTagStatus(tagStatus);
        Repository repo = requireRepo(repositoryName, registryId, region);
        String namespace = imageNamespace("ListImages", repo, region, status, imageStatus);
        requireResumableToken(nextToken, namespace);
        if (selectsNoImage(imageStatus)) {
            return new PaginatedResult<>(List.of(), null);
        }
        requireRegistry();
        String internal = resolveRegistryRepoName(repo.getRegistryId(), region, repositoryName);
        PaginatedResult<String> page = pageImageReferences(namespace, repo, region, internal, status,
                maxResults, nextToken);
        return callRegistry(() -> new PaginatedResult<>(
                imageIdentifiers(registryManager.httpClient(), internal, page.items()), page.nextToken()),
                EcrService::registryUnavailable);
    }

    private PaginatedResult<String> pageImageReferences(String namespace, Repository repo, String region,
                                                        String internal, String status, Integer maxResults,
                                                        String nextToken) {
        int limit = maxResults != null ? maxResults : 100;
        return callRegistry(() -> Pagination.paginate(
                imageReferences(registryManager.httpClient(), repo.getRegistryId(), region,
                        repo.getRepositoryName(), internal, status),
                Function.identity(), limit, nextToken, namespace, token -> invalidNextToken()),
                EcrService::registryUnavailable);
    }

    /** The page-token namespace of one filtered image listing: the action, the scope, and both filters. */
    private static String imageNamespace(String action, Repository repo, String region, String status,
                                         String imageStatus) {
        return action + ":" + region + ":" + repo.getRegistryId() + ":" + repo.getRepositoryName() + ":" + status
                + ":" + imageScope(imageStatus);
    }

    /** A token names a position in one listing, so a token from another listing is refused before any read. */
    private static void requireResumableToken(String nextToken, String namespace) {
        if (nextToken != null && (nextToken.isEmpty() || !Pagination.tokenStartsWith(nextToken, namespace + ":"))) {
            throw invalidNextToken();
        }
    }

    /**
     * How a page token sees the {@code imageStatus} filter. Nothing here is ever archived, so the statuses
     * that name standard storage walk the same listing and share one scope; the archived ones walk nothing.
     */
    private static String imageScope(String imageStatus) {
        return imageStatus == null || imageStatus.isEmpty()
                || imageStatus.equals("ACTIVE") || imageStatus.equals("ANY") ? "ACTIVE" : imageStatus;
    }

    /** An image stays in standard storage here, so no archived or activating image exists to list. */
    private static boolean selectsNoImage(String imageStatus) {
        return "ARCHIVED".equals(imageStatus) || "ACTIVATING".equals(imageStatus);
    }

    private static AwsException invalidNextToken() {
        return invalidParameter("NextToken", "Invalid next token provided");
    }

    /** A reference naming an untagged image is its digest; a tag cannot contain a colon, so the two never clash. */
    private static boolean isDigestReference(String reference) {
        return reference.startsWith("sha256:");
    }

    private static List<ImageIdentifier> imageIdentifiers(RegistryHttpClient http, String internal, List<String> refs)
            throws IOException, InterruptedException {
        List<ImageIdentifier> identifiers = new ArrayList<>();
        for (String ref : refs) {
            identifiers.add(isDigestReference(ref)
                    ? new ImageIdentifier(null, ref)
                    : new ImageIdentifier(ref, http.headManifestDigestStrict(internal, ref, null)));
        }
        return identifiers;
    }

    /** The {@code tagStatus} filter, already checked against the model by the handler; absent means {@code ANY}. */
    private static String normalizeTagStatus(String tagStatus) {
        return tagStatus == null ? "ANY" : tagStatus;
    }

    /**
     * What an enumeration of a repository's images walks: the tags, then the digests of the untagged
     * images, as the filter asks. The registry lists only tags, so untagged digests come from the
     * push records, minus every digest a tag resolves to. The registry has no tag-to-digest lookup, so
     * ANY and UNTAGGED pay one HEAD per tag whenever a recorded digest is still unaccounted for (a
     * re-pushed tag leaves its old digest recorded); TAGGED pays none. The page of results itself is
     * resolved afterwards.
     */
    private List<String> imageReferences(RegistryHttpClient http, String account, String region,
                                         String repositoryName, String internal, String status)
            throws IOException, InterruptedException {
        List<String> tags = http.listTagsStrict(internal);
        List<String> refs = new ArrayList<>();
        if (!status.equals("UNTAGGED")) {
            refs.addAll(tags);
        }
        if (!status.equals("TAGGED")) {
            Set<String> candidates = recordedDigests(account, region, repositoryName);
            for (String tag : tags) {
                if (candidates.isEmpty()) {
                    break;
                }
                candidates.remove(http.headManifestDigestStrict(internal, tag, null));
            }
            refs.addAll(heldDigests(http, internal, candidates, Integer.MAX_VALUE));
        }
        return refs;
    }

    // Floci's ECR's answers for an image it does not hold, and, as ServerException, for image queries with no Docker
    // daemon to serve its registry.
    private static final Set<String> UNREADABLE_IMAGE_CODES =
            Set.of("RepositoryNotFoundException", "ImageNotFoundException", "ServerException");

    /**
     * The manifest digest of an image in the given account's own ECR repositories, the one its URI names where it
     * names one; empty for an image outside ECR, in another account's repository, which Floci does not check the
     * caller may pull, or one Floci's ECR does not hold or cannot read without Docker. Any other answer from ECR
     * propagates.
     */
    public Optional<String> ownImageDigest(String imageUri, String accountId) {
        Optional<EcrRegistryManager.EcrImage> image = EcrRegistryManager.ecrImage(imageUri, config);
        if (image.isEmpty() || !accountId.equals(image.get().registryId())) {
            return Optional.empty();
        }
        if (image.get().digest() != null) {
            return Optional.of(image.get().digest());
        }
        try {
            List<ImageDetail> details = describeImages(image.get().repository(),
                    List.of(new ImageIdentifier(image.get().tag(), null)), image.get().registryId(),
                    image.get().region()).imageDetails();
            return details.isEmpty() ? Optional.empty() : Optional.of(details.getFirst().getImageDigest());
        } catch (AwsException e) {
            if (!UNREADABLE_IMAGE_CODES.contains(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("Image {0} has no digest in Floci''s ECR ({1}): {2}", imageUri, e.getErrorCode(),
                    e.getMessage());
            return Optional.empty();
        }
    }

    public DescribeImagesResult describeImages(String repositoryName,
                                                List<ImageIdentifier> requested,
                                                String registryId,
                                                String region) {
        return describeImages(repositoryName, requested, registryId, region, null, null, null);
    }

    public DescribeImagesResult describeImages(String repositoryName,
                                                List<ImageIdentifier> requested,
                                                String registryId,
                                                String region,
                                                String tagStatus) {
        return describeImages(repositoryName, requested, registryId, region, tagStatus, null, null);
    }

    public DescribeImagesResult describeImages(String repositoryName,
                                                List<ImageIdentifier> requested,
                                                String registryId,
                                                String region,
                                                String tagStatus,
                                                Integer maxResults,
                                                String nextToken) {
        return describeImages(repositoryName, requested, registryId, region, tagStatus, null, maxResults, nextToken);
    }

    public DescribeImagesResult describeImages(String repositoryName,
                                                List<ImageIdentifier> requested,
                                                String registryId,
                                                String region,
                                                String tagStatus,
                                                String imageStatus,
                                                Integer maxResults,
                                                String nextToken) {
        boolean explicitRequest = requested != null && !requested.isEmpty();
        if (explicitRequest && (maxResults != null || nextToken != null)) {
            throw new AwsException("InvalidParameterException",
                    "Pagination cannot be used with imageIds.", 400);
        }
        String status = normalizeTagStatus(tagStatus);
        Repository repo = requireRepo(repositoryName, registryId, region);
        String namespace = imageNamespace("DescribeImages", repo, region, status, imageStatus);
        if (!explicitRequest) {
            requireResumableToken(nextToken, namespace);
            if (selectsNoImage(imageStatus)) {
                return new DescribeImagesResult(List.of(), List.of(), null);
            }
        }
        requireRegistry();
        String internal = resolveRegistryRepoName(repo.getRegistryId(), region, repositoryName);
        RegistryHttpClient http = registryManager.httpClient();

        List<String> refs = new ArrayList<>();
        String responseNextToken = null;
        if (!explicitRequest) {
            PaginatedResult<String> page = pageImageReferences(namespace, repo, region, internal, status,
                    maxResults, nextToken);
            refs.addAll(page.items());
            responseNextToken = page.nextToken();
        } else {
            for (ImageIdentifier id : requested) {
                if (id.getImageTag() != null) {
                    refs.add(id.getImageTag());
                } else if (id.getImageDigest() != null) {
                    refs.add(id.getImageDigest());
                }
            }
        }

        List<ImageDetail> details = new ArrayList<>();
        List<ImageFailure> failures = new ArrayList<>();
        for (String ref : refs) {
            try {
                RegistryHttpClient.ManifestResult m = http.getManifest(internal, ref, null);
                if (m == null) {
                    failures.add(new ImageFailure(
                            new ImageIdentifier(ref.startsWith("sha256:") ? null : ref,
                                    ref.startsWith("sha256:") ? ref : null),
                            "ImageNotFound", "Image not found"));
                    continue;
                }
                ImageDetail d = new ImageDetail();
                d.setRegistryId(repo.getRegistryId());
                d.setRepositoryName(repositoryName);
                d.setImageDigest(m.digest());
                if (!ref.startsWith("sha256:")) {
                    d.setImageTags(new ArrayList<>(List.of(ref)));
                }
                d.setImageSizeInBytes(RegistryHttpClient.sizeFromManifest(m.body()));
                d.setImageManifestMediaType(m.mediaType());
                d.setArtifactMediaType(RegistryHttpClient.artifactMediaTypeFromManifest(m.body()));

                ImageMetadata meta;
                lockRepositoryWrites(internal);
                try {
                    if (!internal.equals(resolveRegistryRepoNameStrict(repo.getRegistryId(), region, repositoryName))) {
                        throw new AwsException("ServerException", "Registry namespace changed during metadata lookup", 500);
                    }
                    if (http.headManifestDigestStrict(internal, m.digest(), null) == null) {
                        throw new AwsException("ImageNotFoundException", "Image changed during metadata lookup", 400);
                    }
                    synchronized (repositoryMonitor(repo, region)) {
                        currentRepository(repo, region, true);
                        meta = recordImageMetadata(repo, region, m.digest(), Instant.now(), false, true);
                    }
                } finally {
                    unlockRepositoryWrites(internal);
                }
                d.setImagePushedAt(meta.getPushedAt());
                details.add(d);
            } catch (Exception e) {
                LOG.warnv("DescribeImages registry call failed for {0}/{1}: {2}", repositoryName, ref, e.getMessage());
                failures.add(new ImageFailure(
                        new ImageIdentifier(ref.startsWith("sha256:") ? null : ref,
                                ref.startsWith("sha256:") ? ref : null),
                        "ImageNotFound", "Image not found"));
            }
        }
        // Real AWS throws ImageNotFoundException when explicit imageIds were passed
        // and NONE of them resolved to an actual image. cdk-assets relies on this
        // exception to decide whether an asset needs to be published.
        if (explicitRequest && details.isEmpty()) {
            throw new AwsException("ImageNotFoundException",
                    "The image with imageId(s) " + requested + " does not exist within the repository with name '"
                            + repositoryName + "' in the registry with id '" + repo.getRegistryId() + "'", 400);
        }
        return new DescribeImagesResult(details, failures, responseNextToken);
    }

    public BatchGetImageResult batchGetImage(String repositoryName,
                                              List<ImageIdentifier> imageIds,
                                              List<String> acceptedMediaTypes,
                                              String registryId,
                                              String region) {
        Repository repo = requireRepo(repositoryName, registryId, region);
        requireRegistry();
        String internal = resolveRegistryRepoName(repo.getRegistryId(), region, repositoryName);
        RegistryHttpClient http = registryManager.httpClient();

        List<Image> images = new ArrayList<>();
        List<ImageFailure> failures = new ArrayList<>();
        if (imageIds == null) imageIds = List.of();
        for (ImageIdentifier id : imageIds) {
            String ref = id.getImageTag() != null ? id.getImageTag() : id.getImageDigest();
            if (ref == null) {
                failures.add(new ImageFailure(id, "MissingDigestAndTag", "Both imageTag and imageDigest are missing"));
                continue;
            }
            try {
                RegistryHttpClient.ManifestResult m = http.getManifest(internal, ref, acceptedMediaTypes);
                if (m == null) {
                    failures.add(new ImageFailure(id, "ImageNotFound", "Image not found"));
                    continue;
                }
                Image img = new Image();
                img.setRegistryId(repo.getRegistryId());
                img.setRepositoryName(repositoryName);
                img.setImageId(new ImageIdentifier(
                        id.getImageTag(),
                        m.digest() != null ? m.digest() : id.getImageDigest()));
                img.setImageManifest(m.body());
                img.setImageManifestMediaType(m.mediaType());
                images.add(img);
            } catch (Exception e) {
                failures.add(new ImageFailure(id, "ImageNotFound", e.getMessage()));
            }
        }
        return new BatchGetImageResult(images, failures);
    }

    public BatchDeleteImageResult batchDeleteImage(String repositoryName,
                                                    List<ImageIdentifier> imageIds,
                                                    String registryId,
                                                    String region) {
        Repository repo = requireRepo(repositoryName, registryId, region);
        requireRegistry();
        String internal = resolveRegistryRepoName(repo.getRegistryId(), region, repositoryName);
        RegistryHttpClient http = registryManager.httpClient();

        List<ImageIdentifier> deleted = new ArrayList<>();
        List<ImageFailure> failures = new ArrayList<>();
        if (imageIds == null) imageIds = List.of();
        for (ImageIdentifier id : imageIds) {
            try {
                lockRepositoryWrites(internal);
                try {
                    if (!internal.equals(resolveRegistryRepoNameStrict(repo.getRegistryId(), region, repositoryName))) {
                        throw new AwsException("ServerException", "Registry namespace changed during image deletion", 500);
                    }
                    synchronized (repositoryMonitor(repo, region)) {
                        currentRepository(repo, region, true);
                    }
                    if (id.getImageDigest() == null && id.getImageTag() != null) {
                        deleteImageTag(repo, repositoryName, internal, http, id, region, deleted, failures);
                    } else {
                        deleteImageDigest(repo, repositoryName, internal, http, id, region, deleted, failures);
                    }
                } finally {
                    unlockRepositoryWrites(internal);
                }
            } catch (Exception e) {
                failures.add(new ImageFailure(id, "ImageNotFound", e.getMessage()));
            }
        }
        return new BatchDeleteImageResult(deleted, failures);
    }

    /**
     * Deletes one tag as BatchDeleteImage does on AWS: the manifest goes with it only when no
     * other tag still references the shared digest. The backing registry deletes manifests by
     * digest only, and that untags every tag the digest has, so while another tag remains the
     * manifest is dropped and immediately written back under the surviving tags from a copy
     * read before the drop, which restores the identical digest. The repository's write lock
     * (see {@link #lockRepositoryWrites}) is held across the whole sequence, so a manifest
     * pushed to the repository between the drop and the write-back cannot be overwritten by
     * the restore, and the drop and the restore run under the registry manager's monitor,
     * the monitor {@code /_floci/ecr/gc} holds while it runs, so a concurrent GC cannot see
     * the manifest's layers as unreferenced in that window and reclaim them out from under
     * the restore.
     */
    private void deleteImageTag(Repository repo, String repositoryName, String internal,
                                RegistryHttpClient http, ImageIdentifier id, String region,
                                List<ImageIdentifier> deleted, List<ImageFailure> failures)
            throws Exception {
        String digest = http.headManifestDigest(internal, id.getImageTag(), null);
        if (digest == null) {
            failures.add(new ImageFailure(id, "ImageNotFound", "Image not found"));
            return;
        }
        List<String> survivingTags;
        try {
            survivingTags = tagsReferencing(internal, http, digest, id.getImageTag());
        } catch (Exception e) {
            failures.add(new ImageFailure(id, "ServerException",
                    "The tags of '" + repositoryName + "' could not be listed before deleting tag '"
                            + id.getImageTag() + "': " + e.getMessage()));
            return;
        }
        if (survivingTags.isEmpty()) {
            if (!http.deleteManifest(internal, digest)) {
                failures.add(new ImageFailure(id, "ImageNotFound", "Image not found"));
                return;
            }
            deleted.add(new ImageIdentifier(id.getImageTag(), digest));
            removeImageMetadata(repo, region, digest);
            return;
        }
        RegistryHttpClient.ManifestResult manifest = http.getManifest(internal, digest, null);
        if (manifest == null || manifest.body() == null || manifest.mediaType() == null) {
            failures.add(new ImageFailure(id, "ImageNotFound", "Image not found"));
            return;
        }
        synchronized (registryManager) {
            if (!http.deleteManifest(internal, digest)) {
                failures.add(new ImageFailure(id, "ImageNotFound", "Image not found"));
                return;
            }
            for (String survivingTag : survivingTags) {
                restoreTag(internal, http, digest, manifest, survivingTag, id.getImageTag(), repositoryName);
            }
        }
        deleted.add(new ImageIdentifier(id.getImageTag(), digest));
    }

    /**
     * Deletes a manifest with every tag that references it, reporting one imageId per removed
     * tag the way the API reference's example response does.
     */
    private void deleteImageDigest(Repository repo, String repositoryName, String internal,
                                   RegistryHttpClient http, ImageIdentifier id, String region,
                                   List<ImageIdentifier> deleted, List<ImageFailure> failures)
            throws Exception {
        String digest = id.getImageDigest();
        if (digest == null) {
            failures.add(new ImageFailure(id, "ImageNotFound", "Image not found"));
            return;
        }
        List<String> removedTags;
        try {
            removedTags = tagsReferencing(internal, http, digest, null);
        } catch (Exception e) {
            failures.add(new ImageFailure(id, "ServerException",
                    "The tags of '" + repositoryName + "' could not be listed before deleting manifest '"
                            + digest + "': " + e.getMessage()));
            return;
        }
        if (!http.deleteManifest(internal, digest)) {
            failures.add(new ImageFailure(id, "ImageNotFound", "Image not found"));
            return;
        }
        if (removedTags.isEmpty()) {
            deleted.add(new ImageIdentifier(id.getImageTag(), digest));
        } else {
            for (String removedTag : removedTags) {
                deleted.add(new ImageIdentifier(removedTag, digest));
            }
        }
        removeImageMetadata(repo, region, digest);
    }

    /**
     * The repository's tags, other than {@code exclude}, that resolve to {@code digest}. Both
     * calls are strict, so a registry that answers an error fails the delete instead of quietly
     * dropping a surviving tag from the set to restore.
     */
    private List<String> tagsReferencing(String internal, RegistryHttpClient http,
                                         String digest, String exclude) throws Exception {
        List<String> referencing = new ArrayList<>();
        for (String tag : http.listTagsStrict(internal)) {
            if (tag.equals(exclude)) {
                continue;
            }
            if (digest.equals(http.headManifestDigestStrict(internal, tag, null))) {
                referencing.add(tag);
            }
        }
        return referencing;
    }

    /**
     * Writes a manifest back under one of its tags after the digest-addressed delete removed
     * them all. The requested tag is already gone when this runs, so its delete is reported as
     * done; a restore that fails leaves the surviving tag broken, which is logged for the
     * operator because no imageId can say it.
     */
    private void restoreTag(String internal, RegistryHttpClient http, String digest,
                            RegistryHttpClient.ManifestResult manifest, String survivingTag,
                            String deletedTag, String repositoryName) {
        try {
            String restored = http.putManifest(internal, survivingTag, manifest.mediaType(), manifest.body());
            if (restored != null && !restored.equals(digest)) {
                LOG.warnv("Restoring ECR tag {0} in repository {1} rewrote manifest {2} as {3}",
                        survivingTag, repositoryName, digest, restored);
            }
        } catch (Exception e) {
            LOG.warnv("Restoring ECR tag {0} of manifest {1} in repository {2} failed after deleting tag {3}: {4}",
                    survivingTag, digest, repositoryName, deletedTag, e.getMessage());
        }
    }

    // ============================================================
    // Image push through the API (PutImage and the layer API)
    // ============================================================

    public record LayerAvailability(String layerDigest, String availability, Long layerSize) {}
    public record LayerFailure(String layerDigest, String failureCode, String failureReason) {}
    public record BatchCheckLayerAvailabilityResult(List<LayerAvailability> layers, List<LayerFailure> failures) {}
    public record LayerUpload(String registryId, String repositoryName, String uploadId) {}

    /**
     * Writes a manifest to the registry under its tag, or under its digest when no tag is given, so
     * {@code docker pull} and {@code BatchGetImage} see it as they see a pushed image.
     */
    public Image putImage(String repositoryName, String imageManifest, String imageManifestMediaType,
                          String imageTag, String imageDigest, String registryId, String region) {
        Repository repo = requireRepo(repositoryName, registryId, region);
        if (imageManifest == null || imageManifest.isEmpty()) {
            throw new AwsException("InvalidParameterException", "imageManifest must not be empty", 400);
        }
        if (imageTag != null) {
            requireImageTag(imageTag);
        }
        String mediaType = manifestMediaType(imageManifest, imageManifestMediaType);
        String digest = "sha256:" + Digests.sha256Hex(imageManifest.getBytes(StandardCharsets.UTF_8));
        if (imageDigest != null && !imageDigest.isEmpty() && !imageDigest.equals(digest)) {
            throw new AwsException("ImageDigestDoesNotMatchException",
                    "Invalid parameter at 'imageDigest' failed to satisfy constraint: 'specified digest "
                            + imageDigest + " does not match the calculated digest " + digest + "'", 400);
        }
        requireRegistry();
        String storage = registryRepositoryName(repo, region);
        RegistryHttpClient http = registryManager.httpClient();

        String guarded = imageTag != null && isImageTagImmutable(repo, imageTag)
                ? immutableTagKey(repo.getRegistryId(), region, repositoryName, imageTag) : null;
        if (guarded != null && !claimImmutableTag(guarded)) {
            throw imageTagAlreadyExists(imageTag, repositoryName);
        }
        try {
            lockRepositoryWrites(storage);
            try {
                Repository current = nativeRepository(repo, region);
                return callRegistry(() -> writeManifest(current, repositoryName, storage, http, imageManifest, mediaType,
                        imageTag, digest, guarded, region), EcrService::putImageError);
            } finally {
                unlockRepositoryWrites(storage);
            }
        } finally {
            if (guarded != null) {
                releaseImmutableTag(guarded);
            }
        }
    }

    private Image writeManifest(Repository repo, String repositoryName, String storage, RegistryHttpClient http,
                                String imageManifest, String mediaType, String imageTag, String digest,
                                String guarded, String region) throws Exception {
        String existing = http.headManifestDigestStrict(storage, imageTag != null ? imageTag : digest, null);
        if (digest.equals(existing)) {
            throw new AwsException("ImageAlreadyExistsException",
                    "Image with digest '" + digest + "'" + (imageTag != null ? " and tag '" + imageTag + "'" : "")
                            + " already exists in the repository with name '" + repositoryName
                            + "' in registry with id '" + repo.getRegistryId() + "'", 400);
        }
        if (existing != null && guarded != null) {
            throw imageTagAlreadyExists(imageTag, repositoryName);
        }
        boolean digestExisted = http.headManifestDigestStrict(storage, digest, null) != null;
        String stored = http.putManifest(storage, imageTag != null ? imageTag : digest, mediaType, imageManifest);
        String finalDigest = stored != null ? stored : digest;
        synchronized (repositoryMonitor(repo, region)) {
            currentRepository(repo, region, true);
            recordImageMetadata(repo, region, finalDigest, Instant.now(),
                    !digestExisted && digest.equals(finalDigest), false);
        }

        Image image = new Image();
        image.setRegistryId(repo.getRegistryId());
        image.setRepositoryName(repositoryName);
        image.setImageId(new ImageIdentifier(imageTag, finalDigest));
        image.setImageManifest(imageManifest);
        image.setImageManifestMediaType(mediaType);
        return image;
    }

    /**
     * Refuses a tag ECR refuses, with ECR's message, then a tag ECR takes but the backing registry
     * cannot hold: one starting with '.' or '-', or longer than 128 characters.
     */
    private static void requireImageTag(String imageTag) {
        if (!ECR_IMAGE_TAG.matcher(imageTag).matches()) {
            throw invalidParameter("imageTag", EcrRequestShapes.IMAGE_TAG_RULE);
        }
        if (!REGISTRY_IMAGE_TAG.matcher(imageTag).matches()) {
            throw new AwsException("InvalidParameterException", "Floci's backing registry cannot hold the tag '"
                    + imageTag + "': it must start with a letter, digit or underscore and be at most 128"
                    + " characters", 400);
        }
    }

    /** Reports which of the given layers the repository holds, with their sizes. */
    public BatchCheckLayerAvailabilityResult batchCheckLayerAvailability(String repositoryName,
                                                                         List<String> layerDigests,
                                                                         String registryId,
                                                                         String region) {
        Repository repo = requireRepo(repositoryName, registryId, region);
        if (layerDigests == null || layerDigests.isEmpty() || layerDigests.size() > 100) {
            throw new AwsException("InvalidParameterException", "layerDigests must hold 1 to 100 digests", 400);
        }
        requireRegistry();
        String storage = registryRepositoryName(repo, region);
        RegistryHttpClient http = registryManager.httpClient();
        List<LayerAvailability> layers = new ArrayList<>();
        List<LayerFailure> failures = new ArrayList<>();
        for (String digest : layerDigests) {
            if (digest == null || !LAYER_DIGEST.matcher(digest).matches()) {
                failures.add(new LayerFailure(digest, "InvalidLayerDigest", "Invalid layer digest"));
                continue;
            }
            Long size = headBlob(http, storage, digest);
            if (size == null) {
                failures.add(new LayerFailure(digest, "MissingLayerDigest", "Could not find layer"));
            } else {
                layers.add(new LayerAvailability(digest, "AVAILABLE", size));
            }
        }
        return new BatchCheckLayerAvailabilityResult(layers, failures);
    }

    /** The address a layer can be fetched from: Floci's registry endpoint, which needs no credentials. */
    public String getDownloadUrlForLayer(String repositoryName, String layerDigest, String registryId, String region) {
        Repository repo = requireRepo(repositoryName, registryId, region);
        requireLayerDigest(layerDigest);
        requireRegistry();
        Long size = headBlob(registryManager.httpClient(), registryRepositoryName(repo, region), layerDigest);
        if (size == null) {
            throw layersNotFound(layerDigest, repositoryName, repo.getRegistryId());
        }
        return registryManager.blobUrl(repo.getRepositoryUri(), layerDigest);
    }

    /** Cancels the registry upload session of a layer upload left idle for a day. */
    private void discardUpload(String location) {
        registryManager.httpClient().cancelUpload(location);
    }

    /** Opens a registry upload session for one layer. */
    public LayerUpload initiateLayerUpload(String repositoryName, String registryId, String region) {
        Repository repo = requireRepo(repositoryName, registryId, region);
        requireRegistry();
        String location = callRegistry(
                () -> registryManager.httpClient().startUpload(registryRepositoryName(repo, region)),
                EcrService::registryUnavailable);
        String uploadId = layerUploads.open(key(region, repo.getRegistryId(), repositoryName), location);
        return new LayerUpload(repo.getRegistryId(), repositoryName, uploadId);
    }

    /** Sends one part of a layer, returning the last byte received. */
    public long uploadLayerPart(String repositoryName, String uploadId, Long partFirstByte, Long partLastByte,
                                byte[] layerPartBlob, String registryId, String region) {
        Repository repo = requireRepo(repositoryName, registryId, region);
        if (partFirstByte == null || partLastByte == null || layerPartBlob == null
                || partFirstByte < 0 || partLastByte < 0) {
            throw new AwsException("InvalidParameterException",
                    "partFirstByte, partLastByte and layerPartBlob are required and must not be negative", 400);
        }
        EcrLayerUploads.Session session = layerUploads.require(
                key(region, repo.getRegistryId(), repositoryName), uploadId, repositoryName);
        synchronized (session) {
            EcrLayerUploads.checkPart(session, partFirstByte, partLastByte, layerPartBlob.length,
                    repo.getRegistryId(), repositoryName, uploadId);
            requireRegistry();
            String next = callRegistry(
                    () -> registryManager.httpClient().patchUpload(session.location(), layerPartBlob, partFirstByte),
                    e -> uploadError(e, uploadId, repositoryName));
            session.accept(layerPartBlob.length, next, layerUploads.now());
            return partLastByte;
        }
    }

    /** Closes an upload, storing its bytes under the digest given, and returns that digest. */
    public String completeLayerUpload(String repositoryName, String uploadId, List<String> layerDigests,
                                      String registryId, String region) {
        Repository repo = requireRepo(repositoryName, registryId, region);
        if (layerDigests == null || layerDigests.isEmpty() || layerDigests.size() > 100) {
            throw new AwsException("InvalidParameterException", "layerDigests must hold 1 to 100 digests", 400);
        }
        // An upload holds one layer, so every digest given must name it.
        String digest = layerDigests.get(0);
        for (String d : layerDigests) {
            requireLayerDigest(d);
            if (!digest.equals(d)) {
                throw new AwsException("InvalidParameterException",
                        "layerDigests must all name the one layer the upload holds", 400);
            }
        }
        EcrLayerUploads.Session session = layerUploads.require(
                key(region, repo.getRegistryId(), repositoryName), uploadId, repositoryName);
        synchronized (session) {
            EcrLayerUploads.checkComplete(session);
            requireRegistry();
            RegistryHttpClient http = registryManager.httpClient();
            String storage = registryRepositoryName(repo, region);
            if (headBlob(http, storage, digest) != null) {
                http.cancelUpload(session.location());
                layerUploads.close(uploadId);
                throw new AwsException("LayerAlreadyExistsException",
                        "Layer " + digest + " already exists in the repository with name '" + repositoryName
                                + "' in registry with id '" + repo.getRegistryId() + "'", 400);
            }
            callRegistry(() -> {
                http.finishUpload(session.location(), digest);
                return null;
            }, e -> {
                layerUploads.close(uploadId);
                if ("DIGEST_INVALID".equals(e.code())) {
                    return new AwsException("InvalidLayerException",
                            "The layer digest calculated for the upload does not match " + digest, 400);
                }
                return uploadError(e, uploadId, repositoryName);
            });
            layerUploads.close(uploadId);
            return digest;
        }
    }

    /** The registry ID a request names, or the caller's account when it names none. */
    public String registryIdFor(String registryId) {
        return effectiveAccount(registryId);
    }

    /** The key both the registry data plane and {@code PutImage} hold while writing an immutable tag. */
    public static String immutableTagKey(String account, String region, String repositoryName, String tag) {
        return account + "/" + region + "/" + repositoryName + ":" + tag;
    }

    /** Claims an immutable tag for one write; false if another write holds it. */
    public boolean claimImmutableTag(String key) {
        return inFlightImmutableTags.add(key);
    }

    public void releaseImmutableTag(String key) {
        inFlightImmutableTags.remove(key);
    }

    /**
     * The write lock every manifest write to one backing registry repository takes: the data
     * plane's manifest PUTs and deletes, {@code PutImage}, and the BatchDeleteImage sequence
     * that drops a shared manifest by digest and writes it back under its surviving tags. A
     * write that lands between that sequence's steps would otherwise be overwritten by the
     * restore of the older manifest. Keyed by the repository name as the backing registry
     * stores it, the only namespace in which two writes address the same manifests. The
     * lock's entry counting, its cross-thread release and its interruption behavior are
     * {@link KeyedWriteLocks}' contract; the interruption surfaces here as a
     * {@code ServerException}.
     */
    public void lockRepositoryWrites(String storageRepositoryName) {
        try {
            repositoryWriteLocks.acquire(storageRepositoryName);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AwsException("ServerException",
                    "Interrupted while waiting for the write lock on " + storageRepositoryName, 500);
        }
    }

    /**
     * One try at {@link #lockRepositoryWrites}, for callers that must not block a thread. The
     * caller that succeeds owns the lock until its {@code unlockRepositoryWrites}.
     */
    public boolean tryLockRepositoryWrites(String storageRepositoryName) {
        return repositoryWriteLocks.tryAcquire(storageRepositoryName);
    }

    /**
     * Ends one writer's hold of the repository's write lock; see
     * {@link #lockRepositoryWrites}.
     */
    public void unlockRepositoryWrites(String storageRepositoryName) {
        repositoryWrites.computeIfAbsent(storageRepositoryName, ignored -> new AtomicLong()).incrementAndGet();
        repositoryWriteLocks.release(storageRepositoryName);
    }

    /** How many holds of the repository's write lock have ended, each a write the repository may have had. */
    private long repositoryWriteCount(String storageRepositoryName) {
        return repositoryWrites.computeIfAbsent(storageRepositoryName, ignored -> new AtomicLong()).get();
    }

    /** See {@code lifecycleLocks}; an interruption surfaces as a {@code ServerException}. */
    private void lockLifecycle(String repositoryKey) {
        try {
            lifecycleLocks.acquire(repositoryKey);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AwsException("ServerException",
                    "Interrupted while waiting for the lifecycle lock on " + repositoryKey, 500);
        }
    }

    private void unlockLifecycle(String repositoryKey) {
        lifecycleLocks.release(repositoryKey);
    }

    /** The repository write lock entries still counting writers, for tests. */
    int liveRepositoryWriteLocks() {
        return repositoryWriteLocks.size();
    }

    /** The media type sent, else the manifest's own {@code mediaType}; with neither, the request is refused. */
    private static String manifestMediaType(String manifest, String given) {
        JsonNode root;
        try {
            root = MAPPER.readTree(manifest);
        } catch (Exception e) {
            root = null;
        }
        if (root == null || !root.isObject()) {
            throw new AwsException("InvalidParameterException", "imageManifest is not a valid JSON manifest", 400);
        }
        if (given != null && !given.isEmpty()) {
            return given;
        }
        String own = JsonNodes.asText(root.path("mediaType"), "");
        if (own.isEmpty()) {
            throw new AwsException("InvalidParameterException",
                    "imageManifestMediaType is required when the manifest has no mediaType", 400);
        }
        return own;
    }

    private Long headBlob(RegistryHttpClient http, String storage, String digest) {
        return callRegistry(() -> http.headBlob(storage, digest), EcrService::registryUnavailable);
    }

    /** One call to the backing registry. */
    @FunctionalInterface
    private interface RegistryCall<T> {
        T call() throws Exception;
    }

    /**
     * Runs a call to the backing registry, answering a refusal the registry gives with what
     * {@code refused} maps it to and any other failure with {@code ServerException}.
     */
    private static <T> T callRegistry(RegistryCall<T> call,
                                      Function<RegistryHttpClient.RegistryErrorException, AwsException> refused) {
        try {
            return call.call();
        } catch (AwsException e) {
            throw e;
        } catch (RegistryHttpClient.RegistryErrorException e) {
            throw refused.apply(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw registryUnavailable(e);
        } catch (Exception e) {
            throw registryUnavailable(e);
        }
    }

    private static void requireLayerDigest(String digest) {
        if (digest == null || !LAYER_DIGEST.matcher(digest).matches()) {
            throw new AwsException("InvalidParameterException", "Invalid layer digest: " + digest, 400);
        }
    }

    private static AwsException putImageError(RegistryHttpClient.RegistryErrorException e) {
        String code = e.code() == null ? "" : e.code();
        return switch (code) {
            case "MANIFEST_BLOB_UNKNOWN", "BLOB_UNKNOWN" -> new AwsException("LayersNotFoundException",
                    "The image references layers that are not in the repository: " + e.getMessage(), 400);
            case "MANIFEST_INVALID", "MANIFEST_UNVERIFIED", "DIGEST_INVALID", "TAG_INVALID", "NAME_INVALID" ->
                    new AwsException("InvalidParameterException", "The registry refused the manifest: " + e.getMessage(), 400);
            default -> registryUnavailable(e);
        };
    }

    private static AwsException uploadError(RegistryHttpClient.RegistryErrorException e, String uploadId,
                                            String repositoryName) {
        if ("BLOB_UPLOAD_UNKNOWN".equals(e.code()) || e.status() == 404) {
            return new AwsException("UploadNotFoundException",
                    "Upload with id '" + uploadId + "' is not found for repository '" + repositoryName + "'", 400);
        }
        if ("BLOB_UPLOAD_INVALID".equals(e.code()) || e.status() == 416) {
            return new AwsException("InvalidLayerPartException", "The registry refused the part: " + e.getMessage(), 400);
        }
        return registryUnavailable(e);
    }

    /** ECR's refusal, as measured on AWS, in every mode that guards the tag. */
    private static AwsException imageTagAlreadyExists(String tag, String repositoryName) {
        return new AwsException("ImageTagAlreadyExistsException",
                "The image tag '" + tag + "' already exists in the '" + repositoryName
                        + "' repository and cannot be overwritten because the tag is immutable.", 400);
    }

    private static AwsException layersNotFound(String digest, String repositoryName, String registryId) {
        return new AwsException("LayersNotFoundException",
                "The specified layer " + digest + " could not be found in the repository with name '"
                        + repositoryName + "' in the registry with id '" + registryId + "'", 400);
    }

    private static AwsException registryUnavailable(Exception e) {
        return new AwsException("ServerException", "The ECR backing registry failed: " + e.getMessage(), 500);
    }

    // ============================================================
    // Registry settings (policy, replication, scanning)
    // ============================================================

    /** Stores the registry policy. Its length is checked against the model before this is reached. */
    public String putRegistryPolicy(String policyText, String region) {
        EcrPolicies.requireOfRegistry(policyText);
        return restoreRegistryPolicy(policyText, region);
    }

    /** Puts back a policy the registry had, which PutRegistryPolicy may no longer take. */
    public String restoreRegistryPolicy(String policyText, String region) {
        updateRegistrySettings(region, settings -> {
            settings.setPolicyText(policyText);
            settings.setPolicyPrincipalIds(PolicyPrincipalIds.keptBy(iamService, policyText));
            return null;
        });
        return policyText;
    }

    public String getRegistryPolicy(String region) {
        String policy = shownPolicy(registrySettings(region));
        if (policy == null) {
            throw registryPolicyNotFound();
        }
        return policy;
    }

    /** Removes the registry policy and returns what it was. */
    public String deleteRegistryPolicy(String region) {
        return updateRegistrySettings(region, settings -> {
            String policy = shownPolicy(settings);
            if (policy == null) {
                throw registryPolicyNotFound();
            }
            settings.setPolicyText(null);
            settings.setPolicyPrincipalIds(null);
            return policy;
        });
    }

    public RegistrySettings.PullTimeUpdateExclusion registerPullTimeUpdateExclusion(String principalArn, String region) {
        return updateRegistrySettings(region, settings -> {
            List<RegistrySettings.PullTimeUpdateExclusion> exclusions = pullTimeExclusions(settings);
            if (exclusions.stream().anyMatch(exclusion -> exclusion.principalArn().equals(principalArn))) {
                throw new AwsException("ExclusionAlreadyExistsException", "The exclusion already exists.", 400);
            }
            if (exclusions.size() >= MAX_PULL_TIME_EXCLUSIONS) {
                throw new AwsException("LimitExceededException", "A registry can have at most 100 exclusions.", 400);
            }
            RegistrySettings.PullTimeUpdateExclusion exclusion =
                    new RegistrySettings.PullTimeUpdateExclusion(principalArn, Instant.now());
            List<RegistrySettings.PullTimeUpdateExclusion> updated = new ArrayList<>(exclusions);
            updated.add(exclusion);
            settings.setPullTimeUpdateExclusions(List.copyOf(updated));
            return exclusion;
        });
    }

    public String deregisterPullTimeUpdateExclusion(String principalArn, String region) {
        return updateRegistrySettings(region, settings -> {
            List<RegistrySettings.PullTimeUpdateExclusion> exclusions = pullTimeExclusions(settings);
            List<RegistrySettings.PullTimeUpdateExclusion> remaining = exclusions.stream()
                    .filter(exclusion -> !exclusion.principalArn().equals(principalArn)).toList();
            if (remaining.size() == exclusions.size()) {
                throw new AwsException("ExclusionNotFoundException", "The exclusion was not found.", 400);
            }
            settings.setPullTimeUpdateExclusions(remaining);
            return principalArn;
        });
    }

    public boolean pullTimeUpdateExclusionExists(String principalArn, String region) {
        synchronized (registryLock(region)) {
            return pullTimeExclusions(registrySettings(region)).stream()
                    .anyMatch(exclusion -> exclusion.principalArn().equals(principalArn));
        }
    }

    public PaginatedResult<String> listPullTimeUpdateExclusions(Integer maxResults, String nextToken, String region) {
        synchronized (registryLock(region)) {
            List<String> principals = pullTimeExclusions(registrySettings(region)).stream()
                    .map(RegistrySettings.PullTimeUpdateExclusion::principalArn).toList();
            return Pagination.paginate(principals, Function.identity(), maxResults == null ? 100 : maxResults,
                    nextToken, "ecr-pull-time:" + registrySettingsKey(region),
                    token -> invalidNextToken());
        }
    }

    private static List<RegistrySettings.PullTimeUpdateExclusion> pullTimeExclusions(RegistrySettings settings) {
        return settings.getPullTimeUpdateExclusions() == null ? List.of() : settings.getPullTimeUpdateExclusions();
    }

    /**
     * Stores the replication rules; an empty list clears them. The rules are checked against the
     * model before this is reached. Floci does not replicate images.
     */
    public List<RegistrySettings.ReplicationRule> putReplicationConfiguration(
            List<RegistrySettings.ReplicationRule> rules, String region) {
        updateRegistrySettings(region, settings -> {
            settings.setReplicationRules(rules.isEmpty() ? null : List.copyOf(rules));
            return null;
        });
        return replicationRules(region);
    }

    /** The stored replication rules, empty when none are set. */
    public List<RegistrySettings.ReplicationRule> replicationRules(String region) {
        List<RegistrySettings.ReplicationRule> rules = registrySettings(region).getReplicationRules();
        return rules == null ? List.of() : rules;
    }

    /**
     * Stores the scanning configuration. The model's constraints are checked before this is
     * reached; {@code CONTINUOUS_SCAN} is refused here with {@code BASIC}, as the API reference
     * offers it only with enhanced scanning and the model cannot say so. Floci does not scan images.
     */
    public RegistrySettings putRegistryScanningConfiguration(String scanType, List<RegistrySettings.ScanningRule> rules,
                                                             String region) {
        String type = scanType == null ? "BASIC" : scanType;
        List<RegistrySettings.ScanningRule> given = rules == null ? List.of() : rules;
        for (RegistrySettings.ScanningRule rule : given) {
            if ("BASIC".equals(type) && "CONTINUOUS_SCAN".equals(rule.scanFrequency())) {
                throw new AwsException("InvalidParameterException",
                        "CONTINUOUS_SCAN is supported only with the ENHANCED scan type", 400);
            }
        }
        updateRegistrySettings(region, settings -> {
            settings.setScanType(type);
            settings.setScanningRules(List.copyOf(given));
            return null;
        });
        return registryScanningConfiguration(region);
    }

    /** The scanning configuration, {@code BASIC} with no rules until one is put. */
    public RegistrySettings registryScanningConfiguration(String region) {
        RegistrySettings stored = registrySettings(region);
        RegistrySettings view = new RegistrySettings();
        view.setScanType(stored.getScanType() == null ? "BASIC" : stored.getScanType());
        view.setScanningRules(stored.getScanningRules() == null ? List.of() : stored.getScanningRules());
        return view;
    }

    /** The registry ID of the caller's account. */
    public String registryId() {
        return regionResolver.getAccountId();
    }

    public String getAccountSetting(String name, String region) {
        String defaultValue = accountSettingDefault(name);
        synchronized (registryLock(region)) {
            Map<String, String> values = registrySettings(region).getAccountSettings();
            return values == null ? defaultValue : values.getOrDefault(name, defaultValue);
        }
    }

    public String putAccountSetting(String name, String value, String region) {
        String defaultValue = accountSettingDefault(name);
        boolean valid = "BLOB_MOUNTING".equals(name)
                ? "ENABLED".equals(value) || "DISABLED".equals(value) : defaultValue.equals(value);
        if (!valid) {
            throw new AwsException("ValidationException", "Invalid value for account setting " + name + ".", 400);
        }
        return updateRegistrySettings(region, settings -> {
            Map<String, String> values = settings.getAccountSettings() == null
                    ? new HashMap<>() : new HashMap<>(settings.getAccountSettings());
            values.put(name, value);
            settings.setAccountSettings(Map.copyOf(values));
            return value;
        });
    }

    private static String accountSettingDefault(String name) {
        if (name == null || !ACCOUNT_SETTING_DEFAULTS.containsKey(name)) {
            throw new AwsException("ValidationException", "Unsupported account setting name.", 400);
        }
        return ACCOUNT_SETTING_DEFAULTS.get(name);
    }

    /**
     * The registry's policy as it is shown and evaluated ({@link PolicyPrincipalIds#shownBy}). The ids are read before
     * the policy and set after it, so no policy is read with the ids of a later one.
     */
    private String shownPolicy(RegistrySettings settings) {
        Map<String, String> ids = settings.getPolicyPrincipalIds();
        return PolicyPrincipalIds.shownBy(iamService, settings.getPolicyText(), ids);
    }

    private RegistrySettings registrySettings(String region) {
        return registrySettingsStore.get(registrySettingsKey(region)).orElseGet(RegistrySettings::new);
    }

    /**
     * Reads the registry's settings, changes them and writes them back under the registry's lock.
     * The settings are one record, and Terraform puts the policy, replication and scanning
     * configuration in parallel: unlocked, two writers could start from the same record and the
     * later write would drop the other's field.
     */
    private <T> T updateRegistrySettings(String region, Function<RegistrySettings, T> change) {
        String key = registrySettingsKey(region);
        synchronized (registryLock(region)) {
            RegistrySettings settings = registrySettings(region);
            T result = change.apply(settings);
            registrySettingsStore.put(key, settings);
            return result;
        }
    }

    /**
     * One lock per registry for every read and write back of its settings and creation templates:
     * unlocked, two creates of one template prefix could both succeed, and an update could write
     * back a template a delete had just removed.
     */
    private Object registryLock(String region) {
        return registryLocks.computeIfAbsent(registrySettingsKey(region), k -> new Object());
    }

    private String registrySettingsKey(String region) {
        return registrySettingsKey(region, regionResolver.getAccountId());
    }

    private static String registrySettingsKey(String region, String accountId) {
        return region + "::" + accountId;
    }

    private AwsException registryPolicyNotFound() {
        return new AwsException("RegistryPolicyNotFoundException",
                "Registry policy does not exist in the registry with id '" + regionResolver.getAccountId() + "'", 400);
    }

    // ============================================================
    // Tag mutability + resource tags + policies (metadata round-trip)
    // ============================================================

    public Repository putImageScanningConfiguration(String repositoryName, String registryId,
                                                    boolean scanOnPush, String region) {
        Repository repo = requireRepo(repositoryName, registryId, region);
        return modifyRepository(repo, region, next -> next.setScanOnPush(scanOnPush));
    }

    public Repository putImageTagMutability(String repositoryName, String registryId,
                                            String mutability, String region) {
        return putImageTagMutability(repositoryName, registryId, mutability, null, region);
    }

    /**
     * Replaces the repository's mutability and its exclusion filters; no filters clears the stored ones. An empty
     * list is none, as CloudFormation hands one for a template that declares no filters ({@link #declaredFilters}).
     */
    public Repository putImageTagMutability(String repositoryName, String registryId,
                                            String mutability,
                                            List<RepositoryCreationTemplate.ExclusionFilter> exclusionFilters,
                                            String region) {
        if (mutability == null) {
            throw invalidMutability("Member must not be null");
        }
        validateTagMutability(mutability, declaredFilters(exclusionFilters));
        Repository repo = requireRepo(repositoryName, registryId, region);
        return modifyRepository(repo, region, next -> setTagMutability(next, mutability, exclusionFilters));
    }

    /**
     * {@code filters}, or null for none: an empty list from a caller inside Floci (CloudFormation's, for a template
     * that declares none) means none. A request's own empty list is refused before it gets here, with ECR's text
     * for it, by the API handler's check ({@link #validateTagMutability}).
     */
    private static List<RepositoryCreationTemplate.ExclusionFilter> declaredFilters(
            List<RepositoryCreationTemplate.ExclusionFilter> filters) {
        return filters == null || filters.isEmpty() ? null : filters;
    }

    // The order ECR itself lists the modes in, which is not the model's.
    private static final List<String> TAG_MUTABILITIES =
            List.of("IMMUTABLE", "MUTABLE", "MUTABLE_WITH_EXCLUSION", "IMMUTABLE_WITH_EXCLUSION");
    private static final String EXCLUSION_FILTER_PATTERN = "^[0-9a-zA-Z._*-]{1,128}$";
    private static final Pattern EXCLUSION_FILTER_VALUE = Pattern.compile(EXCLUSION_FILTER_PATTERN);
    private static final String FILTERS_MEMBER = "imageTagMutabilityExclusionFilters";

    private static AwsException invalidMutability(String rule) {
        return invalidParameter("imageTagMutability", rule);
    }

    private static String constraint(String member, String rule) {
        return "Invalid parameter at '" + member + "' failed to satisfy constraint: '" + rule + "'";
    }

    private static AwsException invalidParameter(String member, String rule) {
        return new AwsException("InvalidParameterException", constraint(member, rule), 400);
    }

    public static void validateTagExclusionFilters(List<RepositoryCreationTemplate.ExclusionFilter> filters) {
        EcrRequestShapes.checkFilters(MAPPER.valueToTree(filters));
    }

    private static void setTagMutability(Repository repo, String mode,
                                         List<RepositoryCreationTemplate.ExclusionFilter> filters) {
        synchronized (repo) {
            repo.setImageTagMutability(mode);
            repo.setImageTagMutabilityExclusionFilters(mode.endsWith("_WITH_EXCLUSION") ? filters : null);
        }
    }

    private static boolean isImageTagImmutable(Repository repo, String tag) {
        synchronized (repo) {
            boolean excluded = repo.getImageTagMutabilityExclusionFilters().stream()
                    .anyMatch(filter -> StarWildcard.matches(filter.filter(), tag));
            return switch (repo.getImageTagMutability()) {
                case "IMMUTABLE" -> true;
                case "IMMUTABLE_WITH_EXCLUSION" -> !excluded;
                case "MUTABLE_WITH_EXCLUSION" -> excluded;
                default -> false;
            };
        }
    }

    /**
     * ECR's checks of {@code imageTagMutability} and {@code imageTagMutabilityExclusionFilters}, with the texts it
     * answers (measured against ECR): the mode must be one of the four, an exclusion mode needs one to five filters
     * and the other two modes none, each filter a {@code WILDCARD} of 1-128 characters from {@code [0-9a-zA-Z._*-]}
     * (the members of a list are numbered from 1, a failing filter naming every rule it breaks, pattern first), and
     * a filter that is only {@code *} would exclude every tag, which is what the other mode is for.
     */
    static void validateTagMutability(String mutability,
                                      List<RepositoryCreationTemplate.ExclusionFilter> filters) {
        if (!TAG_MUTABILITIES.contains(mutability)) {
            throw invalidMutability("Member must satisfy enum value set: " + TAG_MUTABILITIES);
        }
        boolean exclusionMode = mutability.endsWith("_WITH_EXCLUSION");
        if (filters == null) {
            if (exclusionMode) {
                throw invalidParameter(FILTERS_MEMBER, "ImageTagMutabilityExclusionFilters can't be null when "
                        + "imageTagMutability is set as " + mutability);
            }
            return;
        }
        if (filters.isEmpty()) {
            throw invalidParameter(FILTERS_MEMBER, "Member must have length greater than or equal to 1");
        }
        if (filters.size() > 5) {
            throw invalidParameter(FILTERS_MEMBER, "Member must have length less than or equal to 5");
        }
        List<String> problems = new ArrayList<>();
        for (int i = 0; i < filters.size(); i++) {
            RepositoryCreationTemplate.ExclusionFilter f = filters.get(i);
            String at = FILTERS_MEMBER + "." + (i + 1) + ".member";
            if (f == null || f.filterType() == null) {
                problems.add(constraint(at + ".filterType", "Member must not be null"));
            } else if (!"WILDCARD".equals(f.filterType())) {
                problems.add(constraint(at + ".filterType", "Member must satisfy enum value set: [WILDCARD]"));
            }
            if (f == null || f.filter() == null) {
                problems.add(constraint(at + ".filter", "Member must not be null"));
            } else {
                if (!EXCLUSION_FILTER_VALUE.matcher(f.filter()).matches()) {
                    problems.add(constraint(at + ".filter",
                            "Member must satisfy regular expression pattern: " + EXCLUSION_FILTER_PATTERN));
                }
                if (f.filter().length() > 128) {
                    problems.add(constraint(at + ".filter", "Member must have length less than or equal to 128"));
                }
                if (f.filter().isEmpty()) {
                    problems.add(constraint(at + ".filter", "Member must have length greater than or equal to 1"));
                }
            }
        }
        if (!problems.isEmpty()) {
            throw new AwsException("InvalidParameterException", String.join("; ", problems), 400);
        }
        if (!exclusionMode) {
            throw invalidParameter(FILTERS_MEMBER, "ImageTagMutabilityExclusionFilters are not allowed when "
                    + "imageTagMutability is set as " + mutability);
        }
        List<String> everyTag = new ArrayList<>();
        for (int i = 0; i < filters.size(); i++) {
            if ("*".equals(filters.get(i).filter())) {
                everyTag.add("ImageTagMutabilityExclusionFilter at index " + i + ": Invalid filter provided.'*' "
                        + "intend to exclude all tags. Please change the ImageTagMutability to MUTABLE or "
                        + "IMMUTABLE instead.");
            }
        }
        if (!everyTag.isEmpty()) {
            throw invalidParameter(FILTERS_MEMBER, "Found " + everyTag.size() + " invalid filters in "
                    + FILTERS_MEMBER + ": " + String.join(" ", everyTag));
        }
    }

    /**
     * Returns whether the repository rejects a second manifest write for an existing tag. The registry data plane
     * asks outside any request, so the repository is read in the account its registry host names.
     */
    public boolean isImageTagImmutable(String repositoryName, String registryId, String region, String tag) {
        String account = effectiveAccount(registryId);
        return dataPlaneRepository(repositoryName, account, region)
                .map(repo -> isImageTagImmutable(repo, tag))
                .orElse(false);
    }

    /**
     * Returns the physical registry namespace of an ECR repository, for the registry data plane, which asks outside
     * any request: the repository is read in the account its registry host names. A name with no repository is
     * refused as ECR refuses it, with {@code RepositoryNotFoundException} the data plane answers as
     * {@code NAME_UNKNOWN}, once the registry's catalog has been read into the metadata. Before that, a repository
     * whose images the registry holds may have no metadata yet, so the name is refused as unavailable rather than
     * as missing.
     */
    public String registryRepositoryName(String repositoryName, String registryId, String region) {
        String account = effectiveAccount(registryId);
        return dataPlaneRepository(repositoryName, account, region)
                .map(repo -> storedRegistryRepositoryName(repo, region))
                .orElseThrow(() -> {
                    if (!registryManager.isCatalogReconciled()) {
                        return new IllegalStateException("The ECR registry catalog has not been read yet, so "
                                + "repository '" + repositoryName + "' in registry " + account
                                + " cannot be told from a missing one.");
                    }
                    return notFound(repositoryName, account);
                });
    }

    private Optional<Repository> dataPlaneRepository(String repositoryName, String account, String region) {
        return AccountAwareStorageBackend.readInAccount(repoStore, account, key(region, account, repositoryName));
    }

    /**
     * The name of the repository whose stored ARN is {@code arn}, in the account the ARN names and the request's
     * Region, as the tag calls act on it; an ARN of any other shape names no repository.
     */
    public String repositoryNameForArn(String arn, String region) {
        return storedRepository(arn)
                .filter(repo -> region.equals(AwsArnUtils.parse(arn).region()))
                .map(Repository::getRepositoryName)
                .orElseThrow(() -> notFoundForArn(arn));
    }

    /** The RepositoryNotFoundException for {@code arn}, naming what it gives as the repository and its account. */
    private AwsException notFoundForArn(String arn) {
        AwsArnUtils.Arn parsed = AwsArnUtils.isArnFor(arn, "ecr") ? AwsArnUtils.parse(arn) : null;
        String resource = parsed == null ? "" : parsed.resource();
        String name = resource.startsWith(REPOSITORY_RESOURCE) ? resource.substring(REPOSITORY_RESOURCE.length()) : resource;
        return notFound(name, effectiveAccount(parsed == null || parsed.accountId().isEmpty() ? null : parsed.accountId()));
    }

    public void tagResource(String repoName, String registryId, Map<String, String> tags, String region) {
        Repository repo = requireRepo(repoName, registryId, region);
        modifyRepository(repo, region, next -> {
            if (tags != null) {
                next.getTags().putAll(tags);
            }
        });
    }

    public void untagResource(String repoName, String registryId, List<String> tagKeys, String region) {
        Repository repo = requireRepo(repoName, registryId, region);
        modifyRepository(repo, region, next -> {
            if (tagKeys != null) {
                tagKeys.forEach(next.getTags()::remove);
            }
        });
    }

    public Map<String, String> listTagsForResource(String repoName, String registryId, String region) {
        Repository repo = requireRepo(repoName, registryId, region);
        return repo.getTags();
    }

    /**
     * The tags of the repository stored under {@code arn} in the account and Region it names, a pre-multi-account one
     * of the default account read in place, matched on the whole ARN; empty for an ARN naming nothing stored.
     */
    /**
     * Whether the repository {@code arn} names is another account's than {@code accountId} in the request's Region,
     * which ECR acts on there, in the registry a request's {@code registryId} selects or as its tag handlers keep an
     * ARN's account, and never as the caller's repository of that name.
     */
    public boolean actsInItsAccount(String arn, String accountId) {
        if (!AwsArnUtils.isArnFor(arn, "ecr")) {
            return false;
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        return !parsed.accountId().isEmpty() && !parsed.accountId().equals(accountId)
                && parsed.region().equals(regionResolver.getRegion()) && parsed.resource().startsWith(REPOSITORY_RESOURCE);
    }

    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "ecr")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String resource = parsed.resource();
        if (!resource.startsWith(REPOSITORY_RESOURCE)) {
            return Map.of();
        }
        return AccountAwareStorageBackend.readInAccount(repoStore, parsed.accountId(),
                        key(parsed.region(), parsed.accountId(), resource.substring(REPOSITORY_RESOURCE.length())))
                .filter(repo -> arn.equals(repo.getRepositoryArn()))
                .map(Repository::getTags)
                .orElse(Map.of());
    }

    /**
     * The repository policy ECR holds on the repository {@code arn} names, read in the account and Region it names, as
     * {@link #storedTags} reads its tags, whichever account asks; empty for another ARN, a repository ECR does not
     * hold, or one with no policy.
     */
    public Optional<String> storedRepositoryPolicy(String arn) {
        return storedRepository(arn).map(this::shownRepositoryPolicy);
    }

    /** The policy set on {@code repository} as it is shown and evaluated ({@link PolicyPrincipalIds#shownBy}). */
    public String shownRepositoryPolicy(Repository repository) {
        return PolicyPrincipalIds.shownBy(iamService, repository.getRepositoryPolicyText(),
                repository.getPolicyPrincipalIds());
    }

    private void givePolicy(Repository repository, String policyText) {
        repository.setRepositoryPolicyText(policyText);
        repository.setPolicyPrincipalIds(PolicyPrincipalIds.keptBy(iamService, policyText));
    }

    @Inject
    void policyPrincipals(IamService iamService) {
        this.iamService = iamService;
    }

    /** Whether a repository is stored under {@code arn} in the account and Region it names. */
    public boolean holdsRepository(String arn) {
        return storedRepository(arn).isPresent();
    }

    private Optional<Repository> storedRepository(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "ecr")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String resource = parsed.resource();
        if (!resource.startsWith(REPOSITORY_RESOURCE)) {
            return Optional.empty();
        }
        return AccountAwareStorageBackend.readInAccount(repoStore, parsed.accountId(),
                        key(parsed.region(), parsed.accountId(), resource.substring(REPOSITORY_RESOURCE.length())))
                .filter(repo -> arn.equals(repo.getRepositoryArn()));
    }

    /**
     * The registry policy of the private registry of {@code accountId} in {@code region}, whichever account asks,
     * which governs replication into it and pull through cache; empty when it has none.
     */
    public Optional<String> storedRegistryPolicy(String accountId, String region) {
        return AccountAwareStorageBackend.readInAccount(registrySettingsStore, accountId,
                        registrySettingsKey(region, accountId))
                .map(this::shownPolicy);
    }

    public Repository putLifecyclePolicy(String repoName, String registryId, String policyText, String region) {
        validateLifecyclePolicyDocument(policyText);
        String lifecycleKey = key(region, effectiveAccount(registryId), repoName);
        lockLifecycle(lifecycleKey);
        try {
            Repository repo = requireRepo(repoName, registryId, region);
            return modifyRepository(repo, region, next -> next.setLifecyclePolicyText(policyText));
        } finally {
            unlockLifecycle(lifecycleKey);
        }
    }

    /**
     * Refuses a lifecycle policy document ECR would refuse: one outside the model's 100 to 30720 characters, then one
     * {@link EcrLifecyclePolicy#parse} refuses.
     */
    public static void validateLifecyclePolicyDocument(String text) {
        String bound = null;
        if (text != null && text.length() < MIN_LIFECYCLE_POLICY_LENGTH) {
            bound = "greater than or equal to " + MIN_LIFECYCLE_POLICY_LENGTH;
        } else if (text != null && text.length() > MAX_LIFECYCLE_POLICY_LENGTH) {
            bound = "less than or equal to " + MAX_LIFECYCLE_POLICY_LENGTH;
        }
        if (bound != null) {
            throw new AwsException("InvalidParameterException", "Invalid parameter at 'lifecyclePolicyText' failed to "
                    + "satisfy constraint: 'Member must have length " + bound + "'", 400);
        }
        EcrLifecyclePolicy.parse(text);
    }

    public Repository getLifecyclePolicy(String repoName, String registryId, String region) {
        Repository repo = requireRepo(repoName, registryId, region);
        if (repo.getLifecyclePolicyText() == null) {
            throw lifecyclePolicyNotFound(repo);
        }
        return repo;
    }

    static AwsException lifecyclePolicyNotFound(Repository repo) {
        return new AwsException("LifecyclePolicyNotFoundException",
                "Lifecycle policy does not exist for the repository with name '" + repo.getRepositoryName()
                        + "' in the registry with id '" + repo.getRegistryId() + "'", 400);
    }

    public EcrLifecyclePreviews.View startLifecyclePolicyPreview(String name, String registryId,
                                                                 String policy, String region) {
        return startLifecyclePolicyPreview(name, registryId, policy, region, Instant.now());
    }

    EcrLifecyclePreviews.View startLifecyclePolicyPreview(String name, String registryId, String policy,
                                                          String region, Instant now) {
        return previews.start(name, registryId, policy, region, now);
    }

    public EcrLifecyclePreviews.View getLifecyclePolicyPreview(String name, String registryId,
                                                               List<ImageIdentifier> ids, String tagStatus,
                                                               Integer maxResults, String token, String region) {
        return previews.get(name, registryId, ids, tagStatus, maxResults, token, region);
    }

    static AwsException invalidPreviewNextToken() {
        return new AwsException("InvalidParameterException",
                "Invalid parameter at 'NextToken' failed to satisfy constraint: 'Invalid next token provided'", 400);
    }

    /** The policy a repository held when it was deleted, with the time Floci last applied it, null if never. */
    public record DeletedLifecyclePolicy(String registryId, String repositoryName, String lifecyclePolicyText,
                                         Instant lastEvaluatedAt) {}

    public DeletedLifecyclePolicy deleteLifecyclePolicy(String repoName, String registryId, String region) {
        String lifecycleKey = key(region, effectiveAccount(registryId), repoName);
        lockLifecycle(lifecycleKey);
        try {
            Repository repo = getLifecyclePolicy(repoName, registryId, region);
            String text = repo.getLifecyclePolicyText();
            Instant lastEvaluatedAt = lifecyclePolicyEvaluatedAt(repo, region);
            modifyRepository(repo, region, next -> next.setLifecyclePolicyText(null));
            lifecycleEvaluations.remove(key(region, repo.getRegistryId(), repoName));
            return new DeletedLifecyclePolicy(repo.getRegistryId(), repoName, text, lastEvaluatedAt);
        } finally {
            unlockLifecycle(lifecycleKey);
        }
    }

    /** When the lifecycle sweep last applied the repository's current policy; null until it has. */
    public Instant lifecyclePolicyEvaluatedAt(Repository repo, String region) {
        LifecycleEvaluation evaluation = lifecycleEvaluations.get(
                key(region, repo.getRegistryId(), repo.getRepositoryName()));
        return evaluation != null && evaluation.policyText().equals(repo.getLifecyclePolicyText())
                ? evaluation.evaluatedAt() : null;
    }

    /**
     * Applies the lifecycle policy of every repository that has one, in every account and Region, as ECR does in the
     * background. Nothing is done while the backing registry is not running: the sweep never starts it. A repository
     * that fails is retried by the next sweep, after the others have been applied.
     */
    void applyLifecyclePolicies(Instant now) {
        if (isDisabled() || !registryManager.isStarted() || registryManager.httpClient() == null) {
            return;
        }
        List<AccountAwareStorageBackend.AccountEntry<Repository>> withPolicies = new ArrayList<>();
        for (AccountAwareStorageBackend.AccountEntry<Repository> entry : repositoriesInEveryAccount()) {
            if (entry.key().split("::", 3).length == 3 && entry.value().getLifecyclePolicyText() != null) {
                withPolicies.add(entry);
            }
        }
        if (withPolicies.isEmpty()) {
            return;
        }
        List<String> catalog;
        try {
            catalog = registryManager.httpClient().catalogStrict();
        } catch (IOException | JacksonException e) {
            throw new IllegalStateException("ECR lifecycle sweep could not read the registry catalog", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("ECR lifecycle sweep was interrupted reading the registry catalog", e);
        }
        List<String> failedRepositories = new ArrayList<>();
        List<RuntimeException> failures = new ArrayList<>();
        for (AccountAwareStorageBackend.AccountEntry<Repository> entry : withPolicies) {
            String[] scope = entry.key().split("::", 3);
            String region = scope[0];
            String account = scope[1];
            String name = scope[2];
            try {
                RequestScopes.runAs(account, region, () -> applyLifecyclePolicy(account, region, name, catalog, now));
            } catch (RuntimeException e) {
                failedRepositories.add(entry.key());
                failures.add(e);
            }
        }
        if (!failures.isEmpty()) {
            IllegalStateException failure = new IllegalStateException(
                    "ECR lifecycle sweep failed for repositories " + failedRepositories);
            failures.forEach(failure::addSuppressed);
            throw failure;
        }
    }

    private List<AccountAwareStorageBackend.AccountEntry<Repository>> repositoriesInEveryAccount() {
        if (repoStore instanceof AccountAwareStorageBackend<Repository> aware) {
            return aware.scanAllAccountEntries(key -> true);
        }
        List<AccountAwareStorageBackend.AccountEntry<Repository>> repositories = new ArrayList<>();
        for (String key : repoStore.keys()) {
            repoStore.get(key).ifPresent(repo -> repositories.add(
                    new AccountAwareStorageBackend.AccountEntry<>(repo.getRegistryId(), key, repo)));
        }
        return repositories;
    }

    /**
     * Applies one repository's policy under its lifecycle lock, so neither the policy nor the repository changes while
     * it is applied. The images are read and evaluated without the repository's write lock, which is taken only to
     * expire what the policy selects, and only if the repository had no write since the images were read; otherwise
     * the next sweep applies the policy. A policy stored before PutLifecyclePolicy checked every rule, and that it now
     * refuses, is left unapplied.
     */
    private void applyLifecyclePolicy(String account, String region, String name, List<String> catalog, Instant now) {
        String key = key(region, account, name);
        lockLifecycle(key);
        try {
            String text = repoStore.get(key).map(Repository::getLifecyclePolicyText).orElse(null);
            if (text == null) {
                return;
            }
            EcrLifecyclePolicy policy;
            try {
                policy = EcrLifecyclePolicy.parse(text);
            } catch (AwsException e) {
                LOG.warnv("Not applying the lifecycle policy of ECR repository {0}/{1}/{2}, which PutLifecyclePolicy "
                        + "refuses: {3}", region, account, name, e.getMessage());
                return;
            }
            String internal = resolveRegistryRepoName(account, region, name, catalog);
            long writes = repositoryWriteCount(internal);
            // What the registry never stored holds no image, and it answers each question about it with an error.
            Map<String, String> expired = catalog.contains(internal)
                    ? imagesToExpire(account, region, name, internal, policy, now) : Map.of();
            if (!expired.isEmpty() && !expire(account, region, name, internal, expired, writes)) {
                return;
            }
            lifecycleEvaluations.put(key, new LifecycleEvaluation(text, now));
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("Could not apply the lifecycle policy of ECR repository " + region + "/"
                    + account + "/" + name + ": " + e.getMessage(), e);
        } finally {
            unlockLifecycle(key);
        }
    }

    /**
     * Deletes the expired manifests, subjects before the artifacts naming them, under the repository's write lock;
     * false, deleting nothing, when the repository had a write since its images were read. A registry error stops the
     * deletes, so no artifact goes while the image it names is still there.
     */
    private boolean expire(String account, String region, String name, String internal, Map<String, String> expired,
                           long writesWhenRead) throws IOException, InterruptedException {
        RegistryHttpClient http = registryManager.httpClient();
        lockRepositoryWrites(internal);
        try {
            if (repositoryWriteCount(internal) != writesWhenRead) {
                LOG.debugv("ECR repository {0}/{1}/{2} was written while its lifecycle policy was evaluated; the next "
                        + "sweep applies it", region, account, name);
                return false;
            }
            for (Map.Entry<String, String> image : expired.entrySet()) {
                if (http.deleteManifestStrict(internal, image.getKey())) {
                    removeImagePush(account, region, name, image.getKey());
                    LOG.infov("ECR lifecycle policy expired image {0} of repository {1}/{2}/{3} ({4})",
                            image.getKey(), region, account, name, image.getValue());
                }
            }
            return true;
        } finally {
            unlockRepositoryWrites(internal);
        }
    }

    /**
     * What the policy expires among the images the registry holds for the repository, each tagged digest with its
     * tags and every other manifest untagged, with why. A digest a held manifest list names is kept until the list
     * goes. An artifact naming another image as its {@code subject} is selected by no rule while that image is held,
     * and expires once it is gone, whether the policy expires it now or it was deleted, as ECR expires reference
     * artifacts.
     */
    private Map<String, String> imagesToExpire(String account, String region, String name, String internal,
                                               EcrLifecyclePolicy policy, Instant now)
            throws IOException, InterruptedException {
        LifecycleImages read = lifecycleImages(account, region, name, internal, now);
        Map<String, String> expired = new LinkedHashMap<>();
        for (EcrLifecycleEvaluator.Expiry expiry : EcrLifecycleEvaluator.expiries(policy, read.images(), now)) {
            expired.put(expiry.digest(), "rule " + expiry.rulePriority());
        }
        boolean added = true;
        while (added) {
            added = false;
            for (Map.Entry<String, String> referrer : read.subjects().entrySet()) {
                String subject = referrer.getValue();
                if (!expired.containsKey(referrer.getKey())
                        && (!read.held().contains(subject) || expired.containsKey(subject))) {
                    expired.put(referrer.getKey(), "an artifact of image " + subject + ", which is gone");
                    added = true;
                }
            }
        }
        return expired;
    }

    /**
     * The repository's images as one state of it held them, for a preview, which unlike the sweep keeps what it reads.
     * The images are read without the write lock, as the sweep reads them, and read again when a write ended or was
     * under way meanwhile: a push between the tag listing and the manifest listing would otherwise show its tagged
     * image as untagged, and a delete after the manifest listing would fail the read of the manifest it took. A read
     * that failed with no write to explain it is not repeated. After {@link #PREVIEW_OPTIMISTIC_READS} reads that
     * each overlapped a write, the images are read holding the write lock, so writes that never pause still let a
     * preview finish. Taking the lock only to look at the write count is not a write, so it does not count as one and
     * the sweep's own check is undisturbed.
     */
    private LifecycleImages stableLifecycleImages(String account, String region, String name, String internal,
                                                  Instant now) throws IOException, InterruptedException {
        for (int read = 0; read < PREVIEW_OPTIMISTIC_READS; read++) {
            long writes = repositoryWriteCount(internal);
            LifecycleImages images = null;
            IOException failure = null;
            try {
                images = lifecycleImages(account, region, name, internal, now);
            } catch (IOException e) {
                failure = e;
            }
            lockRepositoryWrites(internal);
            try {
                if (repositoryWriteCount(internal) == writes) {
                    if (failure != null) {
                        throw failure;
                    }
                    return images;
                }
            } finally {
                repositoryWriteLocks.release(internal);
            }
        }
        lockRepositoryWrites(internal);
        try {
            return lifecycleImages(account, region, name, internal, now);
        } finally {
            repositoryWriteLocks.release(internal);
        }
    }

    /**
     * The repository's images as the lifecycle rules see them: every manifest the registry holds, with the digests
     * that name another as their {@code subject}, which no rule selects while that image is held.
     */
    private record LifecycleImages(Set<String> held, Map<String, String> subjects,
                                   List<EcrLifecycleEvaluator.Image> images) {}

    private LifecycleImages lifecycleImages(String account, String region, String name, String internal, Instant now)
            throws IOException, InterruptedException {
        RegistryHttpClient http = registryManager.httpClient();
        Map<String, List<String>> tagsByDigest = new LinkedHashMap<>();
        for (String tag : http.listTagsStrict(internal)) {
            String digest = http.headManifestDigestStrict(internal, tag, null);
            if (digest != null) {
                tagsByDigest.computeIfAbsent(digest, ignored -> new ArrayList<>()).add(tag);
            }
        }
        for (String digest : registryManager.heldManifestDigests(internal)) {
            tagsByDigest.putIfAbsent(digest, List.of());
        }

        Map<String, ManifestReferences> known = manifestReferences.getOrDefault(internal, Map.of());
        Map<String, ManifestReferences> references = new HashMap<>();
        Set<String> listed = new HashSet<>();
        Map<String, String> subjects = new LinkedHashMap<>();
        for (String digest : tagsByDigest.keySet()) {
            ManifestReferences read = known.get(digest);
            if (read == null) {
                read = readReferences(http, internal, digest);
            }
            references.put(digest, read);
            listed.addAll(read.listed());
            if (read.subject() != null) {
                subjects.put(digest, read.subject());
            }
        }
        manifestReferences.put(internal, references);

        List<EcrLifecycleEvaluator.Image> images = new ArrayList<>();
        for (Map.Entry<String, List<String>> image : tagsByDigest.entrySet()) {
            String digest = image.getKey();
            String subject = subjects.get(digest);
            if (subject == null || !tagsByDigest.containsKey(subject)) {
                Instant pushedAt = describeImagePush(account, region, name, digest).getPushedAt();
                images.add(new EcrLifecycleEvaluator.Image(digest, image.getValue(),
                        pushedAt != null ? pushedAt : now, listed.contains(digest)));
            }
        }
        return new LifecycleImages(tagsByDigest.keySet(), subjects, images);
    }

    private static ManifestReferences readReferences(RegistryHttpClient http, String internal, String digest)
            throws IOException, InterruptedException {
        RegistryHttpClient.ManifestResult manifest = http.getManifest(internal, digest, null);
        if (manifest == null || manifest.body() == null) {
            throw new IOException("the registry did not return manifest " + digest);
        }
        JsonNode body = MAPPER.readTree(manifest.body());
        Set<String> listed = new HashSet<>();
        for (JsonNode child : body.path("manifests")) {
            if (child.path("digest").isString()) {
                listed.add(JsonNodes.asText(child.path("digest")));
            }
        }
        JsonNode subject = body.path("subject").path("digest");
        return new ManifestReferences(Set.copyOf(listed), subject.isString() ? JsonNodes.asText(subject) : null);
    }

    public Repository setRepositoryPolicy(String repoName, String registryId, String policyText, String region) {
        Repository repo = requireRepo(repoName, registryId, region);
        policies.requireOfRepository(policyText);
        return modifyRepository(repo, region, next -> givePolicy(next, policyText));
    }

    /** Puts back a policy the repository had, which SetRepositoryPolicy may no longer take. */
    public Repository restoreRepositoryPolicy(String repoName, String policyText, String region) {
        Repository repo = requireRepo(repoName, null, region);
        return modifyRepository(repo, region, next -> givePolicy(next, policyText));
    }

    public Repository getRepositoryPolicy(String repoName, String registryId, String region) {
        Repository repo = requireRepo(repoName, registryId, region);
        if (repo.getRepositoryPolicyText() == null) {
            throw new AwsException("RepositoryPolicyNotFoundException",
                    "Repository policy does not exist for the repository with name '" + repoName + "'", 400);
        }
        return repo;
    }

    public Repository deleteRepositoryPolicy(String repoName, String registryId, String region) {
        Repository repo = getRepositoryPolicy(repoName, registryId, region);
        return modifyRepository(repo, region, next -> givePolicy(next, null));
    }

    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (Repository repo : repoStore.scan(k -> true)) {
            String arn = repo.getRepositoryArn();
            if (arn == null) {
                continue;
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            resources.add(new ExplorerResource(
                    arn, "ecr:repository", "ecr",
                    parsed.region(), parsed.accountId(),
                    repo.getCreatedAt() != null ? repo.getCreatedAt() : Instant.now(),
                    repo.getTags() != null ? repo.getTags() : Map.of()));
        }
        return resources;
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(new SupportedResourceType("ecr:repository", "ecr", true));
    }

    record PreviewRepository(String outerAccount, String region, String key, Repository repository) {
        String scope() { return outerAccount + "/" + key; }
    }

    PreviewRepository previewRepository(String name, String registryId, String region) {
        validateRepoName(name);
        String caller = callerAccount();
        if (registryId != null && !caller.equals(registryId)) {
            throw new AwsException("InvalidParameterException",
                    "Lifecycle previews support only the caller's registry", 400);
        }
        String logicalKey = key(region, caller, name);
        Repository repo = readPreviewRepository(caller, logicalKey, region, name)
                .orElseThrow(() -> notFound(name, caller));
        return new PreviewRepository(caller, region, logicalKey, new Repository(repo));
    }

    private Optional<Repository> readPreviewRepository(String account, String logicalKey, String region, String name) {
        Optional<Repository> result;
        if (repoStore instanceof AccountAwareStorageBackend<Repository> aware) {
            result = aware.getForAccount(account, logicalKey);
            if (result.isEmpty()) {
                result = aware.getLegacyForAccount(account, logicalKey);
            }
        } else {
            result = repoStore.get(logicalKey);
        }
        String expected = AwsArnUtils.Arn.of("ecr", region, account, EcrResourceType.REPOSITORY.prefix() + name).toString();
        return result.filter(repo -> account.equals(repo.getRegistryId()) && name.equals(repo.getRepositoryName())
                && expected.equals(repo.getRepositoryArn()));
    }

    private String callerAccount() {
        return repoStore instanceof AccountAwareStorageBackend<?> aware
                ? aware.accountId() : regionResolver.getAccountId();
    }

    private Object repositoryMonitor(String account, String logicalKey) {
        return repositoryMonitors.computeIfAbsent(account + "/" + logicalKey, ignored -> new Object());
    }

    private Object repositoryMonitor(Repository repo, String region) {
        return repositoryMonitor(repo.getRegistryId(), key(region, repo.getRegistryId(), repo.getRepositoryName()));
    }

    private static boolean sameLifetime(Repository expected, Repository current) {
        return Objects.equals(expected.getRepositoryGeneration(), current.getRepositoryGeneration())
                && Objects.equals(expected.getRepositoryArn(), current.getRepositoryArn())
                && Objects.equals(expected.getRepositoryName(), current.getRepositoryName())
                && Objects.equals(expected.getRegistryId(), current.getRegistryId())
                && Objects.equals(expected.getCreatedAt(), current.getCreatedAt());
    }

    private static void requireSamePhysical(Repository expected, Repository current) {
        if (!sameLifetime(expected, current)
                || !Objects.equals(expected.getRegistryRepositoryName(), current.getRegistryRepositoryName())) {
            throw new AwsException("ServerException", "Repository changed while the operation was pending", 500);
        }
    }

    Repository revalidatePreview(PreviewRepository captured) {
        Repository current = readPreviewRepository(captured.outerAccount(), captured.key(), captured.region(),
                captured.repository().getRepositoryName())
                .orElseThrow(() -> notFound(captured.repository().getRepositoryName(), captured.outerAccount()));
        requireSamePhysical(captured.repository(), current);
        return new Repository(current);
    }

    boolean matchesPreview(PreviewRepository captured, PreviewRepository current) {
        return captured.scope().equals(current.scope()) && sameLifetime(captured.repository(), current.repository())
                && Objects.equals(captured.repository().getRegistryRepositoryName(),
                        current.repository().getRegistryRepositoryName());
    }

    String previewPhysical(PreviewRepository captured, List<String> catalog) {
        Repository repo = captured.repository();
        String namespaced = registryManager.internalRepoName(repo.getRegistryId(), captured.region(),
                repo.getRepositoryName());
        if (repo.getRegistryRepositoryName() != null && !repo.getRegistryRepositoryName().isBlank()) {
            String physical = repo.getRegistryRepositoryName();
            if (!physical.equals(namespaced) && !physical.equals(repo.getRepositoryName())
                    || storageOfAnotherRepository(physical, repo.getRegistryId(), captured.region(),
                            repo.getRepositoryName())) {
                throw new AwsException("ServerException", "Repository has an unsupported registry namespace", 500);
            }
            if (physical.equals(repo.getRepositoryName()) && otherPreviewScopeClaims(captured)) {
                throw new AwsException("ServerException", "Legacy registry namespace ownership is ambiguous", 500);
            }
            return physical;
        }
        if (catalog.contains(namespaced)) {
            return namespaced;
        }
        if (catalog.contains(repo.getRepositoryName())
                && !storageOfAnotherRepository(repo.getRepositoryName(), repo.getRegistryId(), captured.region(),
                        repo.getRepositoryName())
                && !otherPreviewScopeClaims(captured)) {
            return repo.getRepositoryName();
        }
        return namespaced;
    }

    private boolean otherPreviewScopeClaims(PreviewRepository captured) {
        String suffix = "::" + captured.repository().getRepositoryName();
        if (repoStore instanceof AccountAwareStorageBackend<Repository> aware) {
            for (Map.Entry<String, Repository> row : aware.scanAllAccountsWithRawKeys().entrySet()) {
                String raw = row.getKey();
                boolean scoped = raw.matches("[0-9]{12}/.*");
                String logical = scoped ? raw.substring(13) : raw;
                if (logical.endsWith(suffix) && (!logical.equals(captured.key())
                        || (scoped && !raw.startsWith(captured.outerAccount() + "/"))
                        || !sameLifetime(captured.repository(), row.getValue()))) {
                    return true;
                }
            }
            return false;
        }
        return repoStore.keys().stream().anyMatch(k -> k.endsWith(suffix) && !k.equals(captured.key()));
    }

    /**
     * What the policy expires among the images the registry holds for the repository, evaluated as the lifecycle sweep
     * evaluates it, in the order the rules mark them. Nothing the repository holds changes. Only the images a rule
     * marks are listed: an artifact the sweep removes because the image it names is gone is not, as no rule applies
     * to it.
     */
    List<LifecyclePolicyPreview.Result> previewResults(PreviewRepository captured, EcrLifecyclePolicy policy,
                                                       Instant now) {
        requireRegistry();
        LifecycleImages read = callRegistry(() -> {
            String physical = previewPhysical(captured, registryManager.httpClient().catalogStrict());
            revalidatePreview(captured);
            LifecycleImages images = stableLifecycleImages(captured.outerAccount(), captured.region(),
                    captured.repository().getRepositoryName(), physical, now);
            if (!physical.equals(previewPhysical(captured, registryManager.httpClient().catalogStrict()))) {
                throw new AwsException("ServerException", "Registry namespace changed during preview", 500);
            }
            return images;
        }, EcrService::registryUnavailable);
        Map<String, EcrLifecycleEvaluator.Image> byDigest = new HashMap<>();
        read.images().forEach(image -> byDigest.put(image.digest(), image));
        return EcrLifecycleEvaluator.expiries(policy, read.images(), now).stream()
                .map(expiry -> {
                    EcrLifecycleEvaluator.Image image = byDigest.get(expiry.digest());
                    return new LifecyclePolicyPreview.Result(image.digest(), image.pushedAt(), image.tags(),
                            expiry.rulePriority());
                })
                .toList();
    }

    LifecyclePolicyPreview completePreview(PreviewRepository captured, String policy, Instant evaluatedAt,
                                            List<LifecyclePolicyPreview.Result> results) {
        synchronized (repositoryMonitor(captured.outerAccount(), captured.key())) {
            Repository next = revalidatePreview(captured);
            if (next.getRepositoryGeneration() == null) {
                next.setRepositoryGeneration(UUID.randomUUID().toString());
            }
            LifecyclePolicyPreview preview = new LifecyclePolicyPreview(UUID.randomUUID().toString(),
                    next.getRepositoryGeneration(), policy, evaluatedAt, results);
            next.setLifecyclePolicyPreview(preview);
            if (repoStore instanceof AccountAwareStorageBackend<Repository> aware) {
                // Authorized migration is separate from the following atomic replacement.
                aware.getForAccountMigratingLegacy(captured.outerAccount(), captured.key(),
                        value -> sameLifetime(captured.repository(), value));
                aware.putAllAtomicallyForAccount(captured.outerAccount(), Map.of(captured.key(), next));
            } else {
                repoStore.putAllAtomically(Map.of(captured.key(), next));
            }
            return preview;
        }
    }

    private Repository currentRepository(Repository captured, String region, boolean physical) {
        Repository current = registryRepository(captured.getRepositoryName(), captured.getRegistryId(), region)
                .orElseThrow(() -> notFound(captured.getRepositoryName(), captured.getRegistryId()));
        if (physical) {
            requireSamePhysical(captured, current);
        } else if (!sameLifetime(captured, current)) {
            throw new AwsException("ServerException", "Repository lifetime changed while the operation was pending", 500);
        }
        return new Repository(current);
    }

    private Repository modifyRepository(Repository captured, String region, Consumer<Repository> change) {
        synchronized (repositoryMonitor(captured, region)) {
            Repository next = currentRepository(captured, region, false);
            change.accept(next);
            saveRepository(next, region);
            return new Repository(next);
        }
    }

    private void saveRepository(Repository repo, String region) {
        Map<String, Repository> values = Map.of(key(region, repo.getRegistryId(), repo.getRepositoryName()), repo);
        if (repoStore instanceof AccountAwareStorageBackend<Repository> aware) {
            aware.putAllAtomicallyForAccount(repo.getRegistryId(), values);
        } else {
            repoStore.putAllAtomically(values);
        }
    }

    private Repository nativeRepository(Repository captured, String region) {
        synchronized (repositoryMonitor(captured, region)) {
            Repository current = currentRepository(captured, region, true);
            if (current.getRepositoryGeneration() == null) {
                current.setRepositoryGeneration(UUID.randomUUID().toString());
                saveRepository(current, region);
            }
            return current;
        }
    }

    private void removeImageMetadata(Repository captured, String region, String digest) {
        synchronized (repositoryMonitor(captured, region)) {
            currentRepository(captured, region, true);
            synchronized (imageMetaStore) {
                String account = captured.getRegistryId();
                String logical = imageMetaKey(region, account, captured.getRepositoryName(), digest);
                ImageMetadata value = AccountAwareStorageBackend.readInAccount(imageMetaStore, account, logical).orElse(null);
                if (value != null && belongsToGeneration(value, captured)) {
                    deleteImageMetadataKeys(account, Set.of(logical));
                }
                ImageMetadata pending = pendingImagePushes.get(logical);
                if (pending != null && belongsToGeneration(pending, captured)) {
                    pendingImagePushes.remove(logical);
                }
            }
        }
    }

    private static boolean belongsToGeneration(ImageMetadata value, Repository repo) {
        return value.getRepositoryGeneration() == null
                || Objects.equals(value.getRepositoryGeneration(), repo.getRepositoryGeneration());
    }

    private void deleteImageMetadataKeys(String account, Set<String> keys) {
        if (imageMetaStore instanceof AccountAwareStorageBackend<ImageMetadata> aware) {
            for (String logical : keys) {
                aware.getForAccountMigratingLegacy(account, logical, value -> logical.endsWith("::" + value.getDigest()));
            }
            aware.deleteAllAtomicallyForAccounts(Map.of(account, keys));
        } else {
            imageMetaStore.deleteAllAtomically(keys);
        }
    }

    // ============================================================
    // Result records
    // ============================================================

    public record DescribeImagesResult(List<ImageDetail> imageDetails, List<ImageFailure> failures, String nextToken) {
        public DescribeImagesResult(List<ImageDetail> imageDetails, List<ImageFailure> failures) {
            this(imageDetails, failures, null);
        }
    }
    public record BatchGetImageResult(List<Image> images, List<ImageFailure> failures) {}
    public record BatchDeleteImageResult(List<ImageIdentifier> imageIds, List<ImageFailure> failures) {}

    // ============================================================
    // Helpers
    // ============================================================

    /** Read the selected registry owner without trusting the HTTP caller's account namespace. */
    public Optional<Repository> registryRepository(String name, String account, String region) {
        String repositoryKey = key(region, account, name);
        return AccountAwareStorageBackend.readInAccount(repoStore, account, repositoryKey);
    }

    private Repository requireRepo(String name, String registryId, String region) {
        String account = effectiveAccount(registryId);
        Repository repo = registryRepository(name, account, region).orElseThrow(() -> notFound(name, account));
        return refreshRepositoryUri(repo, region);
    }

    private ImageMetadata recordImageMetadata(Repository repo, String region, String digest, Instant pushedAt,
                                               boolean nativeFirstPush, boolean allowPending) {
        String account = repo.getRegistryId();
        String logical = imageMetaKey(region, account, repo.getRepositoryName(), digest);
        synchronized (imageMetaStore) {
            ImageMetadata stored = AccountAwareStorageBackend.readInAccount(imageMetaStore, account, logical).orElse(null);
            String generation = repo.getRepositoryGeneration();
            if (stored != null && Objects.equals(generation, stored.getRepositoryGeneration())) {
                return stored;
            }
            ImageMetadata pending = pendingImagePushes.get(logical);
            ImageMetadata previous = stored != null && stored.getRepositoryGeneration() == null ? stored : pending;
            if (previous != null && previous.getRepositoryGeneration() != null
                    && !Objects.equals(generation, previous.getRepositoryGeneration())) {
                previous = null;
            }
            ImageMetadata next;
            if (previous == null) {
                next = new ImageMetadata(digest, pushedAt, generation, nativeFirstPush);
            } else {
                next = new ImageMetadata(digest, previous.getPushedAt(), generation,
                        Objects.equals(generation, previous.getRepositoryGeneration()) && previous.isNativeFirstPush());
            }
            pendingImagePushes.put(logical, next);
            try {
                if (imageMetaStore instanceof AccountAwareStorageBackend<ImageMetadata> aware) {
                    aware.getForAccountMigratingLegacy(account, logical, value -> digest.equals(value.getDigest()));
                    aware.putAllAtomicallyForAccount(account, Map.of(logical, next));
                } else {
                    imageMetaStore.putAllAtomically(Map.of(logical, next));
                }
                pendingImagePushes.remove(logical);
                return next;
            } catch (RuntimeException storageFailure) {
                if (!allowPending) {
                    throw storageFailure;
                }
                LOG.debugv(storageFailure, "Using pending ECR push time for {0} in {1}", digest, repo.getRepositoryName());
                return next;
            }
        }
    }

    public ImageMetadata recordImagePush(String account, String region, String repositoryName,
                                         String digest, Instant pushedAt) {
        String key = imageMetaKey(region, account, repositoryName, digest);
        synchronized (imageMetaStore) {
            Optional<ImageMetadata> existing = imageMetaStore instanceof AccountAwareStorageBackend<ImageMetadata> aware
                    ? aware.getForAccountMigratingLegacy(account, key, metadata -> digest.equals(metadata.getDigest()))
                    : imageMetaStore.get(key);
            ImageMetadata metadata = existing.orElseGet(() -> {
                ImageMetadata pending = pendingImagePushes.computeIfAbsent(key,
                        ignored -> new ImageMetadata(digest, pushedAt));
                AccountAwareStorageBackend.putInAccount(imageMetaStore, account, key, pending);
                return pending;
            });
            pendingImagePushes.remove(key);
            return metadata;
        }
    }

    private ImageMetadata describeImagePush(String account, String region, String repositoryName, String digest) {
        synchronized (imageMetaStore) {
            try {
                return recordImagePush(account, region, repositoryName, digest, Instant.now());
            } catch (RuntimeException storageFailure) {
                ImageMetadata pending = pendingImagePushes.get(imageMetaKey(region, account, repositoryName, digest));
                if (pending == null) {
                    throw storageFailure;
                }
                LOG.debugv(storageFailure, "Using pending ECR push time for {0} in {1}", digest, repositoryName);
                return pending;
            }
        }
    }

    public void removeImagePush(String account, String region, String repositoryName, String digest) {
        String key = imageMetaKey(region, account, repositoryName, digest);
        synchronized (imageMetaStore) {
            pendingImagePushes.remove(key);
            if (imageMetaStore instanceof AccountAwareStorageBackend<ImageMetadata> aware) {
                aware.getForAccountMigratingLegacy(account, key, metadata -> digest.equals(metadata.getDigest()));
                aware.deleteForAccount(account, key);
            } else {
                imageMetaStore.delete(key);
            }
        }
    }

    @Override
    public void clear() {
        synchronized (imageMetaStore) {
            pendingImagePushes.clear();
        }
        lifecycleEvaluations.clear();
        manifestReferences.clear();
        purgedAccounts.clear();
    }

    /**
     * Deletes the account's images from the registry, which would otherwise bring their repositories back as it next
     * starts, and forgets its open uploads, unwritten push times and lifecycle evaluations.
     */
    @Override
    public void purgeAccount(String accountId) {
        if (!purgedAccounts.contains(accountId)) {
            purgeImages(accountId);
            purgedAccounts.add(accountId);
        }
        layerUploads.forget(repositoryKey -> isIn(accountId, repositoryKey));
        synchronized (imageMetaStore) {
            pendingImagePushes.keySet().removeIf(imageKey -> isIn(accountId, imageKey));
        }
        lifecycleEvaluations.keySet().removeIf(repositoryKey -> isIn(accountId, repositoryKey));
    }

    private void purgeImages(String accountId) {
        List<AccountAwareStorageBackend.AccountEntry<Repository>> owned =
                repositories(repositoryKey -> isIn(accountId, repositoryKey));
        // With the registry not started and no push recorded there is nothing to delete, so none is started for it:
        // Floci may have no Docker to start it with.
        if (owned.isEmpty() || isDisabled() || (!registryManager.isStarted() && !hasPushedImages(accountId))) {
            return;
        }
        requireRegistry();
        AccountPurgeable.purgeEach(owned, row -> purgeImages(accountId, row.key(), row.value()));
        synchronized (creationPruneGate) {
            synchronized (registryManager) {
                if (repositories(repositoryKey -> !isIn(accountId, repositoryKey)).isEmpty()) {
                    registryManager.pruneStorage();
                }
            }
        }
    }

    private List<AccountAwareStorageBackend.AccountEntry<Repository>> repositories(Predicate<String> keyFilter) {
        return AccountAwareStorageBackend.entriesInEveryAccount(repoStore, regionResolver.getDefaultAccountId(),
                keyFilter);
    }

    private void purgeImages(String accountId, String repositoryKey, Repository repository) {
        String region = repositoryKey.substring(0, repositoryKey.indexOf("::"));
        lockLifecycle(repositoryKey);
        try {
            String physical = resolveRegistryRepoNameStrict(accountId, region, repository.getRepositoryName());
            lockRepositoryWrites(physical);
            try {
                registryManager.deleteRepositoryStorageByInternalName(physical);
            } finally {
                unlockRepositoryWrites(physical);
            }
            repositoryWrites.remove(physical);
            manifestReferences.remove(physical);
        } catch (Exception e) {
            throw registryFailure(repository.getRepositoryName(), e);
        } finally {
            unlockLifecycle(repositoryKey);
        }
    }

    private boolean hasPushedImages(String accountId) {
        synchronized (imageMetaStore) {
            return pendingImagePushes.keySet().stream().anyMatch(imageKey -> isIn(accountId, imageKey))
                    || !AccountAwareStorageBackend.valuesInEveryAccount(imageMetaStore,
                            imageKey -> isIn(accountId, imageKey)).isEmpty();
        }
    }

    /** Whether a repository's or an image's key, {@code region::account::repository...}, names the account. */
    private static boolean isIn(String accountId, String key) {
        String[] scope = key.split("::", 3);
        return scope.length == 3 && accountId.equals(scope[1]);
    }

    private static String imageMetaKey(String region, String account, String repoName, String digest) {
        return key(region, account, repoName) + "::" + digest;
    }

    private static String pullThroughCacheRuleKey(String region, String account, String prefix) {
        return region + "::" + account + "::" + prefix;
    }


    /**
     * Gate for the ECR data plane, which cannot be emulated without the backing
     * registry container. Surfaces ECR's modelled {@code ServerException} instead of
     * letting the Docker client's {@code SocketException} escape as an InternalFailure.
     */
    private void requireRegistry() {
        if (!registryManager.tryEnsureStarted()) {
            throw new AwsException("ServerException",
                    "The ECR backing registry is unavailable: " + registryManager.unavailableReason()
                            + ". Repository metadata operations are supported; image push, "
                            + "pull and image queries require the registry.", 500);
        }
    }

    private Repository refreshRepositoryUri(Repository repo, String region) {
        String uri = registryManager.getRepositoryUri(repo.getRegistryId(), region, repo.getRepositoryName());
        synchronized (repositoryMonitor(repo, region)) {
            Repository stored = registryRepository(repo.getRepositoryName(), repo.getRegistryId(), region).orElse(null);
            // A describe can finish with its captured row after deletion, without restoring it
            // or refreshing a replacement repository's URI from the old lifetime.
            if (stored == null || !sameLifetime(repo, stored)) {
                return new Repository(repo);
            }
            Repository current = new Repository(stored);
            if (!Objects.equals(uri, current.getRepositoryUri())) {
                current.setRepositoryUri(uri);
                saveRepository(current, region);
            }
            return current;
        }
    }

    /** Writes {@code repo} in the account whose registry holds it, which a call naming its registryId need not be. */
    private void storeRepository(Repository repo, String region) {
        AccountAwareStorageBackend.putInAccount(repoStore, repo.getRegistryId(),
                key(region, repo.getRegistryId(), repo.getRepositoryName()), repo);
    }

    /**
     * Whether {@code storageName} is the storage of a repository other than {@code repositoryName} in {@code account}
     * and {@code region}, so that no two repositories share storage whoever owns them. A name in the form of an
     * account's storage is that account's and Region's storage, which is another repository's unless it names this
     * one: for the account and Region of the repository itself, it is the storage of the repository it spells while
     * that repository exists, and a bare name from before storage was namespaced when it does not.
     */
    public boolean storageOfAnotherRepository(String storageName, String account, String region,
                                              String repositoryName) {
        return storageOfAnotherRepository(storageName, account, region, repositoryName, false);
    }

    private boolean storageOfAnotherRepository(String storageName, String account, String region,
                                               String repositoryName, boolean migrating) {
        Optional<EcrStorageNames.Scope> scope = EcrStorageNames.scopeOf(storageName);
        if (scope.isEmpty()) {
            return false;
        }
        if (!scope.get().account().equals(account) || !scope.get().region().equals(region)) {
            return true;
        }
        String owner = scope.get().repositoryName();
        if (owner.equals(repositoryName)) {
            return false;
        }
        return migrating ? repositoryInAccount(account, key(region, account, owner)).isPresent()
                : registryRepository(owner, account, region).isPresent();
    }

    /**
     * Whether the repository keeps its images in the storage its own name spells, as one from before storage was
     * namespaced does: by the registry name stored for it, or, with none stored, by the registry holding that bare
     * name and no namespaced one. A repository of that name made since has its namespaced storage. A registry that
     * cannot be read cannot say, and the repository would find its bare name again once it can, so it counts as
     * using it.
     */
    private boolean usesStorageNamedLikeItself(Repository repo, String region) {
        String stored = repo.getRegistryRepositoryName();
        if (stored != null && !stored.isBlank()) {
            return stored.equals(repo.getRepositoryName());
        }
        try {
            return usesStorageNamedLikeItself(repo, region, registryManager.httpClient().catalogStrict());
        } catch (Exception e) {
            LOG.debugv("Could not read the registry catalog to tell where {0} keeps its images: {1}",
                    repo.getRepositoryName(), e.getMessage());
            return true;
        }
    }

    /** {@link #usesStorageNamedLikeItself(Repository, String)} against a catalog already read. */
    private boolean usesStorageNamedLikeItself(Repository repo, String region, List<String> catalog) {
        String stored = repo.getRegistryRepositoryName();
        if (stored != null && !stored.isBlank()) {
            return stored.equals(repo.getRepositoryName());
        }
        return repo.getRepositoryName().equals(resolveRegistryRepoName(repo.getRegistryId(), region,
                repo.getRepositoryName(), catalog));
    }

    /**
     * The registry name the repository's own storage has, as the API calls use it. A mapping stored before storage
     * of another repository was refused is never followed: the repository's own namespaced name is used.
     */
    private String registryRepositoryName(Repository repo, String region) {
        String stored = storedRegistryRepositoryName(repo, region);
        if (storageOfAnotherRepository(stored, repo.getRegistryId(), region, repo.getRepositoryName())) {
            LOG.warnv("Ignoring the stored registry name of repository {0}: it is storage of another repository",
                    repo.getRepositoryName());
            return registryManager.internalRepoName(repo.getRegistryId(), region, repo.getRepositoryName());
        }
        return stored;
    }

    /** The registry name stored for the repository, or its namespaced name when none is, whoever it belongs to. */
    private String storedRegistryRepositoryName(Repository repo, String region) {
        String registryRepositoryName = repo.getRegistryRepositoryName();
        if (registryRepositoryName != null && !registryRepositoryName.isBlank()) {
            return registryRepositoryName;
        }
        return registryManager.internalRepoName(repo.getRegistryId(), region, repo.getRepositoryName());
    }

    private List<String> listTagsBestEffort(Repository repo, String region) {
        try {
            return registryManager.httpClient()
                    .listTags(resolveRegistryRepoName(repo.getRegistryId(), region, repo.getRepositoryName()));
        } catch (Exception e) {
            LOG.debugv("Could not list tags for {0} (registry not available): {1}",
                    repo.getRepositoryName(), e.getMessage());
            return List.of();
        }
    }

    /**
     * Deletes registry storage for the repository under the name it was
     * actually pushed as. Hostname-style pushes land under the bare name,
     * which {@code internalRepoName} alone never addresses (issue #2444).
     */
    private void deleteRepositoryStorageResolved(String account, String region, String repositoryName) {
        String internal = resolveRegistryRepoName(account, region, repositoryName);
        try {
            registryManager.deleteRepositoryStorageByInternalName(internal);
        } catch (Exception e) {
            throw registryFailure(repositoryName, e);
        }
    }

    private boolean hasRepositories() {
        if (repoStore instanceof AccountAwareStorageBackend<?> accountAware) {
            return !accountAware.scanAllAccountsWithRawKeys().isEmpty();
        }
        return !repoStore.scan(k -> true).isEmpty();
    }

    private AwsException registryFailure(String repositoryName, Exception cause) {
        LOG.warnv("Could not delete ECR repository {0} from the backing registry: {1}",
                repositoryName, cause.getMessage());
        return new AwsException("ServerException",
                "Could not delete images from repository '" + repositoryName + "'", 500);
    }

    /**
     * Whether the registry still holds a manifest of the repository, for a repository with no tags.
     * The registry cannot list manifests, so candidates come from the push record every manifest
     * write leaves in {@code imageMetaStore}, plus a push whose record could not be written yet
     * ({@code pendingImagePushes}); one counts only while the registry has its manifest.
     */
    private boolean holdsImage(String account, String region, String repositoryName, String internal)
            throws IOException, InterruptedException {
        return !heldDigests(registryManager.httpClient(), internal,
                recordedDigests(account, region, repositoryName), 1).isEmpty();
    }

    /** The first {@code limit} candidates whose manifest the registry still holds. */
    private static List<String> heldDigests(RegistryHttpClient http, String internal, Set<String> candidates,
                                            int limit) throws IOException, InterruptedException {
        List<String> held = new ArrayList<>();
        for (String digest : candidates) {
            if (held.size() == limit) {
                break;
            }
            if (http.headManifestDigestStrict(internal, digest, null) != null) {
                held.add(digest);
            }
        }
        return held;
    }

    /** Digests the push records and the pending pushes name for one repository; candidates, not proof. */
    private Set<String> recordedDigests(String account, String region, String repositoryName) {
        String metaPrefix = key(region, account, repositoryName) + "::";
        Set<String> digests = new LinkedHashSet<>();
        synchronized (imageMetaStore) {
            storedImageRecords(account, metaPrefix).forEach(meta -> digests.add(meta.getDigest()));
            pendingImagePushes.forEach((k, meta) -> {
                if (k.startsWith(metaPrefix)) {
                    digests.add(meta.getDigest());
                }
            });
        }
        return digests;
    }

    /**
     * The push records of one repository in {@code account}. A record written before the store was
     * account-aware sits under its bare key; its key names the account, so it is moved to the
     * account's partition here, as {@link #recordImagePush} and {@link #removeImagePush} do for one digest.
     */
    private List<ImageMetadata> storedImageRecords(String account, String metaPrefix) {
        synchronized (imageMetaStore) {
            if (imageMetaStore instanceof AccountAwareStorageBackend<ImageMetadata> aware) {
                for (ImageMetadata legacy : aware.scanRaw(
                        k -> !AccountAwareStorageBackend.hasAccountPrefix(k) && k.startsWith(metaPrefix))) {
                    String digest = legacy.getDigest();
                    aware.getForAccountMigratingLegacy(account, metaPrefix + digest, m -> digest.equals(m.getDigest()));
                }
                return aware.scanForAccount(account, k -> k.startsWith(metaPrefix));
            }
            return imageMetaStore.scan(k -> k.startsWith(metaPrefix));
        }
    }

    /**
     * Resolves the repository name as stored in the backing registry.
     * Hostname-style URIs ({@code <account>.dkr.ecr.<region>.localhost:<port>/<repo>})
     * reach the raw registry, so docker pushes land under the bare repo name,
     * while path-style URIs land under {@code <account>/<region>/<repo>}.
     * Resolution uses catalog membership (not tag listing) so untagged,
     * digest-only repositories resolve correctly. The namespaced form wins
     * when both exist.
     *
     * <p>Ambiguity guard: a bare-name entry can only be claimed when no
     * <em>other</em> account/region has metadata for the same repository name.
     * Otherwise the bare entry's owning scope is unknown and resolving to it
     * would let one scope read or delete another scope's images, so the call
     * falls back to the (empty) namespaced form.
     */
    private String resolveRegistryRepoName(String account, String region, String repoName) {
        try {
            return resolveRegistryRepoNameStrict(account, region, repoName);
        } catch (Exception e) {
            LOG.debugv("Registry lookup failed while resolving {0}: {1}", repoName, e.getMessage());
            return registryManager.internalRepoName(account, region, repoName);
        }
    }

    private String resolveRegistryRepoNameStrict(String account, String region, String repoName) throws Exception {
        return resolveRegistryRepoName(account, region, repoName, registryManager.httpClient().catalogStrict());
    }

    /** {@link #resolveRegistryRepoNameStrict} against a catalog already read. */
    private String resolveRegistryRepoName(String account, String region, String repoName, List<String> catalog) {
        String internal = registryManager.internalRepoName(account, region, repoName);
        if (catalog.contains(internal)) {
            return internal;
        }
        if (catalog.contains(repoName) && storageOfAnotherRepository(repoName, account, region, repoName)) {
            // The entry is storage of another repository, so it is never this repository's bare name.
            LOG.warnv("Registry entry {0} is storage of another repository; resolving it to {1}",
                    repoName, internal);
            return internal;
        }
        if (catalog.contains(repoName)) {
            String currentKey = region + "::" + account + "::" + repoName;
            // An entry that spells this account and Region is theirs alone: another scope's repository of that name
            // never resolves to it, by the check above.
            boolean spellsThisScope = EcrStorageNames.scopeOf(repoName)
                    .filter(spelled -> spelled.account().equals(account) && spelled.region().equals(region))
                    .isPresent();
            boolean otherScopeClaimsIt = !spellsThisScope && hasOtherScopeClaim(repoName, currentKey);
            if (!otherScopeClaimsIt) {
                return repoName;
            }
            LOG.warnv("Bare registry entry {0} claimed by another account/region; "
                    + "resolving {0} to its namespaced form", repoName, internal);
        }
        return internal;
    }

    private boolean hasOtherScopeClaim(String repoName, String currentKey) {
        String suffix = "::" + repoName;
        if (repoStore instanceof AccountAwareStorageBackend<?> aware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<Repository> typed = (AccountAwareStorageBackend<Repository>) aware;
            return typed.scanAllAccountEntries(k -> k.endsWith(suffix) && !k.equals(currentKey))
                    .stream().findAny().isPresent();
        }
        return repoStore.keys().stream()
                .anyMatch(k -> k.endsWith(suffix) && !k.equals(currentKey));
    }

    private static boolean isRegistryUnreachable(Throwable e) {
        // Only genuine connectivity failures qualify. An NPE or an "is null"
        // message means a bug or an answered error body, those must abort
        // the delete, never masquerade as an outage.
        Throwable t = e;
        while (t != null) {
            if (t instanceof java.net.ConnectException || t instanceof java.net.UnknownHostException
                    || t instanceof java.net.SocketTimeoutException) {
                return true;
            }
            String msg = t.getMessage();
            if (msg != null && (msg.contains("Connection refused") || msg.contains("Connection reset")
                    || msg.contains("Failed to connect") || msg.contains("Connection timed out"))) {
                return true;
            }
            t = t.getCause();
        }
        return false;
    }

    private static String key(String region, String account, String repoName) {
        return region + "::" + account + "::" + repoName;
    }

    private String effectiveAccount(String registryId) {
        if (registryId != null && !registryId.isBlank()) {
            return registryId;
        }
        return regionResolver.getAccountId();
    }

    private static String normalizePullThroughCachePrefix(String prefix) {
        if (prefix == null || prefix.isBlank() || "ROOT".equals(prefix)) {
            return prefix;
        }
        return prefix.endsWith("/") ? prefix.substring(0, prefix.length() - 1) : prefix;
    }

    /** A rule's prefix without the slash ECR assumes behind it. */
    private static String cachePrefix(String asked) {
        String prefix = normalizePullThroughCachePrefix(asked);
        requireRuleMember("ecrRepositoryPrefix", prefix == null ? "" : prefix);
        return prefix;
    }

    private static void requireRuleMember(String member, String value) {
        EcrRequestShapes.checkMember("CreatePullThroughCacheRule", member, value);
    }

    private static void validateUpstreamRegistryUrl(String upstreamRegistryUrl) {
        if (upstreamRegistryUrl == null || upstreamRegistryUrl.isBlank()) {
            throw new AwsException("InvalidParameterException",
                    "upstreamRegistryUrl must not be empty", 400);
        }
    }

    private static String resolveUpstreamRegistry(String upstreamRegistry, String upstreamRegistryUrl) {
        if (upstreamRegistry != null && !upstreamRegistry.isBlank()) {
            if (!UPSTREAM_REGISTRIES.contains(upstreamRegistry)) {
                throw unsupportedUpstreamRegistry("The upstream registry '" + upstreamRegistry + "' is not supported");
            }
            return upstreamRegistry;
        }
        String host = upstreamHost(upstreamRegistryUrl);
        if (host.equals("registry-1.docker.io")) {
            return "docker-hub";
        }
        if (host.equals("public.ecr.aws")) { // partition-literal: ECR Public's fixed registry host; the service exists only in the commercial partition
            return "ecr-public";
        }
        if (host.equals("quay.io")) {
            return "quay";
        }
        if (host.equals("registry.k8s.io")) {
            return "k8s";
        }
        if (host.equals("ghcr.io")) {
            return "github-container-registry";
        }
        if (host.equals("registry.gitlab.com")) {
            return "gitlab-container-registry";
        }
        if (host.endsWith(".azurecr.io")) {
            return "azure-container-registry";
        }
        if (host.equals("cgr.dev")) {
            return "chainguard";
        }
        if (ECR_UPSTREAM_HOST.matcher(host).matches()) {
            return "ecr";
        }
        throw unsupportedUpstreamRegistry("The upstream registry URL " + upstreamRegistryUrl
                + " is invalid. Specify a valid upstream registry URL and try again");
    }

    private static String upstreamHost(String upstreamRegistryUrl) {
        String host = upstreamRegistryUrl.toLowerCase(Locale.ROOT);
        if (host.startsWith("https://")) {
            host = host.substring("https://".length());
        } else if (host.startsWith("http://")) {
            host = host.substring("http://".length());
        }
        while (host.endsWith("/")) {
            host = host.substring(0, host.length() - 1);
        }
        return host;
    }

    private static AwsException unsupportedUpstreamRegistry(String message) {
        return new AwsException("UnsupportedUpstreamRegistryException", message, 400);
    }

    private static void validateRepoName(String name) {
        if (name == null || name.isBlank()) {
            throw new AwsException("InvalidParameterException",
                    "Repository name must not be empty", 400);
        }
        if (name.length() > MAX_REPO_NAME_LENGTH) {
            throw new AwsException("InvalidParameterException",
                    "Repository name exceeds " + MAX_REPO_NAME_LENGTH + " characters", 400);
        }
        if (!isRepositoryName(name)) {
            throw new AwsException("InvalidParameterException",
                    "Repository name '" + name + "' does not match the required pattern", 400);
        }
    }

    /** Whether {@code name} is written as ECR writes a repository's name, whatever its length. */
    public static boolean isRepositoryName(String name) {
        return REPO_NAME.matcher(name).matches();
    }

    private static AwsException notFound(String name, String account) {
        return new AwsException("RepositoryNotFoundException",
                "The repository with name '" + name + "' does not exist in the registry with id '"
                        + account + "'", 400);
    }
}
