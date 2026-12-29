package io.floci.aws.services.secretsmanager;

import com.fasterxml.jackson.annotation.JsonFormat;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.common.SystemTags;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.PolicyPrincipalIds;
import io.floci.aws.services.kms.KmsResourceType;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.lambda.LambdaArnUtils;
import io.floci.aws.services.lambda.LambdaResourceType;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.scheduler.SchedulerExpressionParser;
import io.floci.aws.services.secretsmanager.SecretKeyAccess.EncryptedValue;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import io.floci.core.storage.StorageBackend;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@ApplicationScoped
public class SecretsManagerService implements ResourceProvider, StoredResourceArns {

    private static final Logger LOG = Logger.getLogger(SecretsManagerService.class);

    private static final String AWSCURRENT = "AWSCURRENT";
    private static final String AWSPREVIOUS = "AWSPREVIOUS";
    private static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    /** The random characters Secrets Manager adds after a hyphen at the end of a secret's ARN. */
    private static final int RANDOM_SUFFIX_LENGTH = 6;
    /** What stands for the hyphen and those characters where a create is checked, before the secret has any. */
    private static final String UNASSIGNED_SUFFIX = "-" + "?".repeat(RANDOM_SUFFIX_LENGTH);
    /** The most characters the {@code Type} of CreateSecret and UpdateSecret takes. */
    private static final int MAX_TYPE_LENGTH = 256;
    private static final int MAX_TAGS = 50;
    /**
     * The labels Secrets Manager moves itself. A change of the secret's key encrypts their versions again ({@link
     * #changeKey}), and they don't count towards the labels a secret may have.
     */
    private static final Set<String> AWS_STAGES = Set.of(AWSCURRENT, "AWSPENDING", AWSPREVIOUS);
    /** Secrets Manager's quota "Staging labels attached across all versions of a secret". */
    private static final int MAX_CUSTOM_STAGES = 20;
    /** Secrets Manager's quota for a secret value. */
    private static final int MAX_VALUE_BYTES = 65_536;
    private static final String AWS_MANAGED_KEY = "aws/secretsmanager";
    private static final String AWS_MANAGED_KEY_ALIAS = KmsResourceType.ALIAS.prefix() + AWS_MANAGED_KEY;
    /** KMS's error code for a key it holds nothing under. */
    private static final String KEY_NOT_FOUND = "NotFoundException";
    private static final Pattern ENDS_IN_RANDOM_SUFFIX = Pattern.compile(".+-[a-zA-Z0-9]{" + RANDOM_SUFFIX_LENGTH + "}");
    private static final Pattern WORD_BOUNDARY = Pattern.compile(
            "[^\\p{Alnum}]+|(?<=\\p{Lower})(?=\\p{Upper})|(?<=\\p{Alpha})(?=\\p{Digit})");

    public static final String SCHEDULED_DELETION_ERROR_MESSAGE =
        "You can't perform this operation on the secret because it was marked for deletion.";

    private final Clock clock;
    private final StorageBackend<String, Secret> store;
    private final int defaultRecoveryWindowDays;
    private final RegionResolver regionResolver;
    /** Null where a test builds the service without functions, so that a rotation invokes none. */
    private final RotationFunctions rotationFunctions;
    private final ObjectMapper objectMapper;
    private final KmsService kmsService;
    private final List<ManagedSecretRotator> managedSecretRotators;
    private final CrossAccountReplicator crossAccount;
    /** Holds the principals resource policies name; null where nothing does, as in tests of the secrets alone. */
    private IamService iamService;

    // Fixed threads with an unbounded queue: a burst of rotations is queued, not rejected,
    // because RotateSecret documents no overload error.
    static final int ROTATION_EXECUTOR_POOL_SIZE = Math.max(4, Runtime.getRuntime().availableProcessors());
    private final ExecutorService rotationExecutor =
            Executors.newFixedThreadPool(ROTATION_EXECUTOR_POOL_SIZE, new RotationThreadFactory());

    // Fixed stripes instead of one lock per ARN, which was never removed. Secrets that share a
    // stripe only contend; no lock is held while a rotation Lambda runs.
    private static final int ROTATION_LOCK_STRIPE_COUNT = 32;
    private final Object[] rotationLockStripes = newLockStripes(ROTATION_LOCK_STRIPE_COUNT);
    // Names outlive ARNs across deletion and recreation. Hold these after any ARN lock, never before it.
    private static final int NAME_LOCK_STRIPE_COUNT = 32;
    private final Object[] nameLockStripes = newLockStripes(NAME_LOCK_STRIPE_COUNT);
    // Entries exist only while a service owner changes backend credentials outside the stripe.
    private final Set<String> managedReleases = ConcurrentHashMap.newKeySet();
    private final Map<String, String> managedRotationTokens = new ConcurrentHashMap<>();
    /** By secret ARN, the token of the rotation its rotation function is running. */
    private final Map<String, String> runningRotations = new ConcurrentHashMap<>();
    /** By secret ARN, the token of the version its rotation function is tested with, which is gone afterwards. */
    private final Map<String, String> rotationTests = new ConcurrentHashMap<>();

    private static Object[] newLockStripes(int count) {
        Object[] stripes = new Object[count];
        for (int i = 0; i < count; i++) {
            stripes[i] = new Object();
        }
        return stripes;
    }

    Object lockFor(String secretArn) {
        int index = Math.floorMod(secretArn.hashCode(), rotationLockStripes.length);
        return rotationLockStripes[index];
    }

    /** The time the service's changes are dated, the clock it was built with. */
    Instant now() {
        return clock.instant();
    }

    /**
     * The lock for a change to a secret that a replica in another account also takes, or is the replica of: the
     * primary's, so that the copy a primary makes to its replica and a write to the replica's own tags or policy
     * never race. Every write to either side of a cross-account link is made under it.
     */
    private Object lockForChange(Secret secret) {
        return lockFor(secret.getCrossAccountPrimary() == null ? secret.getArn()
                : secret.getCrossAccountPrimary().primarySecretArn());
    }

    private Object nameLockFor(String accountId, String region, String name) {
        int index = Math.floorMod(Objects.hash(accountId, region, name), nameLockStripes.length);
        return nameLockStripes[index];
    }

    /** Names rotation threads for diagnostics. */
    private static final class RotationThreadFactory implements ThreadFactory {
        private final AtomicInteger nextId = new AtomicInteger(1);

        @Override
        public Thread newThread(Runnable runnable) {
            // Set explicitly: a new thread otherwise inherits these from whichever thread grows the
            // pool, and a daemon rotation thread could be cut off mid-rotation at JVM exit.
            Thread thread = new Thread(runnable, "secretsmanager-rotation-" + nextId.getAndIncrement());
            thread.setDaemon(false);
            thread.setPriority(Thread.NORM_PRIORITY);
            return thread;
        }
    }

    @Inject
    public SecretsManagerService(StorageFactory factory, EmulatorConfig config, RegionResolver regionResolver,
                                 LambdaService lambdaService, ObjectMapper objectMapper,
                                 KmsService kmsService, Instance<ManagedSecretRotator> managedSecretRotators,
                                 ServiceCallAuthorizer serviceCalls, ReplicationAccess replicationAccess) {
        this(factory.create("secretsmanager", "secretsmanager-secrets.json",
                        new TypeReference<Map<String, Secret>>() {}),
                config.services().secretsmanager().defaultRecoveryWindowDays(),
                regionResolver, new RotationFunctions(lambdaService, serviceCalls), objectMapper, kmsService,
                managedSecretRotators.stream().toList(), replicationAccess);
    }

    public SecretsManagerService(StorageFactory factory, EmulatorConfig config, RegionResolver regionResolver,
                                 RotationFunctions rotationFunctions, ObjectMapper objectMapper,
                                 KmsService kmsService) {
        this(factory, config, regionResolver, rotationFunctions, objectMapper, kmsService, List.of());
    }

    private SecretsManagerService(StorageFactory factory, EmulatorConfig config, RegionResolver regionResolver,
                                  RotationFunctions rotationFunctions, ObjectMapper objectMapper,
                                  KmsService kmsService, List<ManagedSecretRotator> managedSecretRotators) {
        this(factory.create("secretsmanager", "secretsmanager-secrets.json",
                        new TypeReference<Map<String, Secret>>() {}),
                config.services().secretsmanager().defaultRecoveryWindowDays(),
                regionResolver, rotationFunctions, objectMapper, kmsService, managedSecretRotators);
    }

    SecretsManagerService(StorageBackend<String, Secret> store, int defaultRecoveryWindowDays) {
        this(store, defaultRecoveryWindowDays, new RegionResolver("us-east-1", "000000000000"), null, // partition-literal: test-shaped constructor default
                JacksonConfig.jsonMapper(), null);
    }

    SecretsManagerService(StorageBackend<String, Secret> store, int defaultRecoveryWindowDays,
                          RegionResolver regionResolver, RotationFunctions rotationFunctions, ObjectMapper objectMapper) {
        this(store, defaultRecoveryWindowDays, regionResolver, rotationFunctions, objectMapper, null);
    }

    SecretsManagerService(StorageBackend<String, Secret> store, int defaultRecoveryWindowDays,
                          RegionResolver regionResolver, RotationFunctions rotationFunctions,
                          ObjectMapper objectMapper, KmsService kmsService) {
        this(store, defaultRecoveryWindowDays, regionResolver, rotationFunctions, objectMapper, kmsService, List.of());
    }

    SecretsManagerService(StorageBackend<String, Secret> store, int defaultRecoveryWindowDays,
                          RegionResolver regionResolver, RotationFunctions rotationFunctions,
                          ObjectMapper objectMapper, KmsService kmsService,
                          List<ManagedSecretRotator> managedSecretRotators) {
        this(store, defaultRecoveryWindowDays, regionResolver, rotationFunctions, objectMapper, kmsService,
                managedSecretRotators, Clock.systemUTC(), null);
    }

    /** Package-private so tests can stamp and schedule secrets on a clock they control. */
    SecretsManagerService(StorageBackend<String, Secret> store, int defaultRecoveryWindowDays,
                          RegionResolver regionResolver, RotationFunctions rotationFunctions,
                          ObjectMapper objectMapper, KmsService kmsService,
                          List<ManagedSecretRotator> managedSecretRotators, Clock clock) {
        this(store, defaultRecoveryWindowDays, regionResolver, rotationFunctions, objectMapper, kmsService,
                managedSecretRotators, clock, null);
    }

    SecretsManagerService(StorageBackend<String, Secret> store, int defaultRecoveryWindowDays,
                          RegionResolver regionResolver, RotationFunctions rotationFunctions,
                          ObjectMapper objectMapper, KmsService kmsService,
                          List<ManagedSecretRotator> managedSecretRotators, ReplicationAccess replicationAccess) {
        this(store, defaultRecoveryWindowDays, regionResolver, rotationFunctions, objectMapper, kmsService,
                managedSecretRotators, Clock.systemUTC(), replicationAccess);
    }

    SecretsManagerService(StorageBackend<String, Secret> store, int defaultRecoveryWindowDays,
                          RegionResolver regionResolver, RotationFunctions rotationFunctions,
                          ObjectMapper objectMapper, KmsService kmsService,
                          List<ManagedSecretRotator> managedSecretRotators, Clock clock,
                          ReplicationAccess replicationAccess) {
        this.clock = clock;
        this.store = store;
        AccountAwareStorageBackend.registerLegacyOwner(store,
                secret -> AwsArnUtils.accountOrDefault(secret.getArn(), null));
        this.defaultRecoveryWindowDays = defaultRecoveryWindowDays;
        this.regionResolver = regionResolver;
        this.rotationFunctions = rotationFunctions;
        this.objectMapper = objectMapper;
        this.kmsService = kmsService;
        this.managedSecretRotators = List.copyOf(managedSecretRotators);
        this.crossAccount = new CrossAccountReplicator(this, kmsService, replicationAccess);
    }

    @PreDestroy
    void shutdown() {
        rotationExecutor.shutdown();
    }

    public Secret createSecret(String name, String secretString, String secretBinary,
                               String description, String kmsKeyId, List<Secret.Tag> tags, String region) {
        return createSecret(name, secretString, secretBinary, description, kmsKeyId, tags, null, null, region);
    }

    /**
     * Creates a secret, optionally owned by an AWS service such as {@code rds}. A service-owned
     * secret is rotated by that service rather than by a rotation Lambda, so callers cannot supply
     * one for it. Only other floci services set {@code owningService}; the wire API cannot.
     */
    public Secret createSecret(String name, String secretString, String secretBinary,
                               String description, String kmsKeyId, List<Secret.Tag> tags,
                               String owningService, String region) {
        return createSecret(name, secretString, secretBinary, description, kmsKeyId, tags,
                owningService, null, region);
    }

    /**
     * Creates a secret whose initial version carries {@code clientRequestToken} as its version id.
     * AWS documents that token as becoming the {@code VersionId} of the new version, which is what
     * makes CreateSecret idempotent and lets a caller address the version it just wrote without
     * a follow-up DescribeSecret. A {@code null} token falls back to a generated UUID, matching
     * what the SDKs do on the client side.
     */
    public Secret createSecret(String name, String secretString, String secretBinary,
                               String description, String kmsKeyId, List<Secret.Tag> tags,
                               String owningService, String clientRequestToken, String region) {
        return createSecret(name, secretString, secretBinary, description, kmsKeyId, tags, owningService,
                clientRequestToken, region, SecretKeyAccess.UNCHECKED);
    }

    /** Creates a secret of {@code type}, the partner that holds a managed external secret, or null for none. */
    public Secret createSecretOfType(String name, String secretString, String secretBinary, String description,
                                     String kmsKeyId, String type, List<Secret.Tag> tags, String region) {
        return createSecret(name, secretString, secretBinary, description, kmsKeyId, type, tags, null, null, region,
                SecretKeyAccess.UNCHECKED);
    }

    Secret createSecret(String name, String secretString, String secretBinary, String description, String kmsKeyId,
                        List<Secret.Tag> tags, String owningService, String clientRequestToken, String region,
                        SecretKeyAccess access) {
        return createSecret(name, secretString, secretBinary, description, kmsKeyId, null, tags, owningService,
                clientRequestToken, region, access);
    }

    /**
     * As {@link #createSecret(String, String, String, String, String, List, String, String, String)}, {@code access}
     * asked first for the key the request names, the one its value is stored under, and the value a repeated request's
     * is compared with.
     */
    Secret createSecret(String name, String secretString, String secretBinary, String description, String kmsKeyId,
                        String type, List<Secret.Tag> tags, String owningService, String clientRequestToken,
                        String region, SecretKeyAccess access) {
        return createSecret(name, secretString, secretBinary, description, kmsKeyId, type, tags, owningService,
                clientRequestToken, null, region, access);
    }

    /**
     * Creates the replica of {@code primaryArn}, a secret of another account, holding no value until that account
     * associates it. A replica "cannot use the AWS managed key", which no other account can use. {@code access} is
     * asked first for the replica's key, as for any secret that names one.
     */
    Secret createCrossAccountReplica(String name, String primaryArn, String kmsKeyId, List<Secret.Tag> tags,
                                     String clientRequestToken, String region, SecretKeyAccess access) {
        Secret.CrossAccountPrimary primary =
                CrossAccountReplicator.pendingFrom(primaryArn, currentAccountId(), region,
                        regionResolver.partitionForRegion(region));
        if (namesAwsManagedKey(kmsKeyId) || kmsService != null
                && kmsService.findKeyArnOfAccount(kmsKeyId, currentAccountId(), region)
                        .filter(kmsService::isAwsManagedKey).isPresent()) {
            throw new AwsException("InvalidParameterException",
                    "You must specify a customer managed KMS key for a cross-account replica secret.", 400);
        }
        return createSecret(name, null, null, null, kmsKeyId, null, tags, null, clientRequestToken, primary, region,
                access);
    }

    private String currentAccountId() {
        return store instanceof AccountAwareStorageBackend<Secret> aware
                ? aware.accountId() : regionResolver.getAccountId();
    }

    private Secret createSecret(String name, String secretString, String secretBinary, String description,
                                String kmsKeyId, String type, List<Secret.Tag> tags, String owningService,
                                String clientRequestToken, Secret.CrossAccountPrimary crossAccountPrimary,
                                String region, SecretKeyAccess access) {
        requireTokenLength(clientRequestToken);
        requireTypeLength(type);
        validateKmsKey(kmsKeyId, null, region, access.request());

        synchronized (nameLockFor(currentAccountId(), region, name)) {
            return createSecretLocked(name, secretString, secretBinary, description, kmsKeyId, type, tags,
                    owningService, clientRequestToken, crossAccountPrimary, region, access);
        }
    }

    private Secret createSecretLocked(String name, String secretString, String secretBinary,
                                      String description, String kmsKeyId, String type, List<Secret.Tag> tags,
                                      String owningService, String clientRequestToken,
                                      Secret.CrossAccountPrimary crossAccountPrimary, String region,
                                      SecretKeyAccess access) {
        String storageKey = regionKey(region, name);
        Secret existing = store.get(storageKey).orElse(null);

        if (existing != null) {
            // A name inside its recovery window is still taken: the secret is recoverable via
            // RestoreSecret, so reusing the name has to be refused rather than allowed to
            // overwrite it. Without this the create would replace the stored secret at the same
            // key AND clear its deletedDate, so the original value became unrecoverable and
            // RestoreSecret had nothing left to restore - silent data loss.
            if (existing.getDeletedDate() != null) {
                throw new AwsException("InvalidRequestException", "You can't create this secret because a secret with "
                        + "this name is already scheduled for deletion.", 400);
            }

            // ClientRequestToken makes CreateSecret idempotent: AWS ignores a repeat that names
            // the same version and carries the same value, so a client retrying after a dropped
            // response gets the original secret back rather than ResourceExistsException.
            SecretVersion tokenVersion = clientRequestToken != null && existing.getVersions() != null
                    ? existing.getVersions().get(clientRequestToken) : null;
            if (tokenVersion != null) {
                // Before the comparison: either answer tells the caller whether it holds the value.
                access.decrypt(encrypted(existing, tokenVersion));
                if (Objects.equals(tokenVersion.getSecretString(), secretString)
                        && Objects.equals(tokenVersion.getSecretBinary(), secretBinary)) {
                    return existing;
                }
            }

            throw new AwsException("ResourceExistsException",
                    "The operation failed because the secret " + name + " already exists.", 400);
        }
        throwIfBothSecretValues(secretString, secretBinary);
        requireValueSize(secretString);

        String arn = buildSecretArn(region, name);
        String key = encryptionKey(kmsKeyId, arn);
        if (kmsKeyId != null) {
            access.establish(key, arn);
        }
        Instant now = clock.instant();

        // AWS creates the first version only when the request carries a value; a secret created
        // without one has no version until its first PutSecretValue.
        Map<String, SecretVersion> versions = new HashMap<>();
        String versionId = null;
        if (secretString != null || secretBinary != null) {
            versionId = clientRequestToken != null ? clientRequestToken : UUID.randomUUID().toString();
            SecretVersion version = new SecretVersion();
            version.setVersionId(versionId);
            version.setSecretString(secretString);
            version.setSecretBinary(secretBinary);
            version.setVersionStages(List.of(AWSCURRENT));
            version.setCreatedDate(now);
            version.setKmsKey(key);
            access.encrypt(key, arn, versionId);
            versions.put(versionId, version);
        }

        Secret secret = new Secret();
        secret.setName(name);
        secret.setArn(arn);
        secret.setDescription(description);
        secret.setKmsKeyId(kmsKeyId);
        secret.setRotationEnabled(false);
        secret.setCreatedDate(now);
        secret.setLastChangedDate(now);
        secret.setTags(tags == null || tags.isEmpty() ? null : new ArrayList<>(tags));
        secret.setVersions(versions);
        secret.setCurrentVersionId(versionId);
        secret.setOwningService(owningService);
        secret.setType(type);
        secret.setCrossAccountPrimary(crossAccountPrimary);

        store.put(storageKey, secret);
        LOG.infov("Created secret: {0} in region {1}", name, region);
        return secret;
    }

    public SecretVersion getSecretValue(String secretId, String versionId, String versionStage, String region) {
        return getSecretValue(secretId, versionId, versionStage, region, SecretKeyAccess.UNCHECKED);
    }

    /** As {@link #getSecretValue(String, String, String, String)}, {@code access} asked for the version first. */
    SecretVersion getSecretValue(String secretId, String versionId, String versionStage, String region,
                                 SecretKeyAccess access) {
        Secret secret = resolveSecret(secretId, region);
        SecretVersion version = readableVersion(secret, versionId, versionStage, access);

        // AWS records the access as the UTC day, truncated to midnight.
        Instant accessedDay = clock.instant().truncatedTo(ChronoUnit.DAYS);
        version.setLastAccessedDate(accessedDay);
        secret.setLastAccessedDate(accessedDay);
        // Deliberately not persist(): reading a secret is not a change to replicate, and pushing
        // the primary out to every replica on each read would rebuild them constantly and
        // clobber each replica's own last-accessed bookkeeping.
        putSecret(region, secret);

        return version;
    }

    /** Refuses what {@link #getSecretValue(String, String, String, String, SecretKeyAccess)} does, reading nothing. */
    void requireReadable(String secretId, String versionId, String versionStage, String region,
                         SecretKeyAccess access) {
        readableVersion(resolveSecret(secretId, region), versionId, versionStage, access);
    }

    /** The version of {@code secret} the selectors name, the current one for none, once {@code access} decrypts it. */
    private SecretVersion readableVersion(Secret secret, String versionId, String versionStage,
                                          SecretKeyAccess access) {
        throwIfPendingDeletion(secret);
        SecretVersion version;
        if (versionId != null && !versionId.isEmpty()) {
            version = secret.getVersions().get(versionId);
            if (version == null) {
                throw new AwsException("ResourceNotFoundException",
                        "Secrets Manager can't find the specified secret value for VersionId: " + versionId, 400);
            }
            // When both selectors are supplied they must name the same version.
            if (versionStage != null && !versionStage.isEmpty()
                    && (version.getVersionStages() == null
                            || !version.getVersionStages().contains(versionStage))) {
                throw new AwsException("InvalidRequestException",
                        "You provided a VersionStage that is not associated to the provided VersionId.", 400);
            }
        } else {
            String stage = (versionStage != null && !versionStage.isEmpty()) ? versionStage : AWSCURRENT;
            version = findVersionByStage(secret, stage);
            if (version == null) {
                throw new AwsException("ResourceNotFoundException",
                        "Secrets Manager can't find the specified secret value for staging label: " + stage, 400);
            }
        }
        access.decrypt(encrypted(secret, version));
        return version;
    }

    public SecretVersion putSecretValue(String secretId, String secretString,
                                        String secretBinary, String clientRequestToken, String region,
                                        List<String> versionStages) {
        return putSecretValue(secretId, secretString, secretBinary, clientRequestToken, region, versionStages,
                SecretKeyAccess.UNCHECKED);
    }

    /**
     * As {@link #putSecretValue(String, String, String, String, String, List)}, {@code access} asked for the key the
     * value is stored under first, and for a version the request repeats: "Secrets Manager decrypts the existing secret
     * value and compares it to the secret value in the request", which tells the caller whether it holds the value.
     */
    SecretVersion putSecretValue(String secretId, String secretString, String secretBinary, String clientRequestToken,
                                 String region, List<String> versionStages, SecretKeyAccess access) {
        return putSecretValue(secretId, secretString, secretBinary, clientRequestToken, region, versionStages, null,
                access);
    }

    /** As above, the value stored under {@code checkedKey}, or for null the key the secret names. */
    private SecretVersion putSecretValue(String secretId, String secretString, String secretBinary,
                                         String clientRequestToken, String region, List<String> versionStages,
                                         String checkedKey, SecretKeyAccess access) {
        Secret secret = resolveSecret(secretId, region);
        throwIfPendingDeletion(secret);
        throwIfReplica(secret);
        throwIfBothSecretValues(secretString, secretBinary);
        requireValueSize(secretString);

        requireTokenLength(clientRequestToken);

        synchronized (lockFor(secret.getArn())) {
            throwIfManagedRelease(secret.getArn());
            String key = checkedKey != null ? checkedKey : encryptionKey(secret);
            String newVersionId = clientRequestToken != null ? clientRequestToken : UUID.randomUUID().toString();
            access.encrypt(key, secret.getArn(), newVersionId);
            if (clientRequestToken != null && secret.getVersions() != null && secret.getVersions().containsKey(clientRequestToken)) {
                SecretVersion existingVersion = secret.getVersions().get(clientRequestToken);
                boolean isPendingPlaceholder = existingVersion.getSecretString() == null
                        && existingVersion.getSecretBinary() == null
                        && existingVersion.getVersionStages() != null
                        && existingVersion.getVersionStages().contains("AWSPENDING");
                if (!isPendingPlaceholder) {
                    requireSameValue(secret, existingVersion, secretString, secretBinary, access);
                    return existingVersion;
                }
            }

            Instant now = clock.instant();

            List<String> stages;
            if (versionStages != null) {
                if (versionStages.isEmpty() || versionStages.size() > 20) {
                    throw new AwsException("ValidationException", "Invalid length for parameter VersionStages", 400);
                }
                if (versionStages.stream()
                        .anyMatch(stage -> stage == null
                                || stage.isEmpty()
                                || stage.length() > 256)) {
                    throw new AwsException("ValidationException", "Member must have length less than or equal to 256, Member must have length greater than or equal to 1", 400);
                }
                stages = versionStages;
            } else {
                stages = List.of(AWSCURRENT);
            }

            SecretVersion previousCurrent = stages.contains(AWSCURRENT) ? findVersionByStage(secret, AWSCURRENT) : null;

            for (String stage : stages) {
                SecretVersion version = findVersionByStage(secret, stage);
                // A version carrying the id being written is replaced wholesale below, so moving
                // the stage off it first would only leave that stage briefly unassigned to a
                // reader, which is how a rotation loses track of its own AWSPENDING version.
                if (version == null || newVersionId.equals(version.getVersionId())) {
                    continue;
                }
                List<String> newStages = new ArrayList<>(version.getVersionStages());
                // if stage is AWSCURRENT, the previous AWSCURRENT will become
                // AWSPREVIOUS, and the previous AWSPREVIOUS will drop that stage
                // name
                if (stage.equals(AWSCURRENT)) {
                    SecretVersion previous = findVersionByStage(secret, AWSPREVIOUS);
                    if (previous != null) {
                        List<String> oldPrevious = new ArrayList<>(previous.getVersionStages());
                        oldPrevious.remove(AWSPREVIOUS);
                        previous.setVersionStages(oldPrevious);
                    }
                    newStages.add(AWSPREVIOUS);
                }
                newStages.remove(stage);

                version.setVersionStages(newStages);
            }

            if (previousCurrent != null) {
                for (SecretVersion version : secret.getVersions().values()) {
                    List<String> assignedStages = version.getVersionStages();
                    if (assignedStages == null || !assignedStages.contains(AWSPREVIOUS)) {
                        continue;
                    }
                    List<String> newStages = new ArrayList<>(assignedStages);
                    newStages.removeIf(AWSPREVIOUS::equals);
                    version.setVersionStages(newStages);
                }

                if (!stages.contains(AWSPREVIOUS)) {
                    List<String> newStages = new ArrayList<>(previousCurrent.getVersionStages());
                    newStages.add(AWSPREVIOUS);
                    previousCurrent.setVersionStages(newStages);
                }
            }

            SecretVersion newVersion = new SecretVersion();
            newVersion.setVersionId(newVersionId);
            newVersion.setSecretString(secretString);
            newVersion.setSecretBinary(secretBinary);
            newVersion.setVersionStages(stages);
            newVersion.setCreatedDate(now);
            if (holdsValue(newVersion)) {
                newVersion.setKmsKey(key);
            }

            secret.getVersions().put(newVersionId, newVersion);
            if (stages.contains(AWSCURRENT)) {
                secret.setCurrentVersionId(newVersionId);
            }
            secret.setLastChangedDate(now);

            persist(secret, region);
            LOG.infov("Put secret value for: {0}", secret.getName());
            return newVersion;
        }
    }

    /**
     * Refuses a request that names {@code version} by its token and gives it another value; {@code access} is asked for
     * the one it has first, as either answer tells the caller whether it holds that value.
     */
    private void requireSameValue(Secret secret, SecretVersion version, String secretString, String secretBinary,
                                  SecretKeyAccess access) {
        if (holdsValue(version)) {
            access.decrypt(encrypted(secret, version));
        }
        if (!Objects.equals(version.getSecretString(), secretString)
                || !Objects.equals(version.getSecretBinary(), secretBinary)) {
            throw new AwsException("ResourceExistsException",
                    "You can't use ClientRequestToken " + version.getVersionId()
                            + " because that value is already in use for a version of secret " + secret.getArn() + ".",
                    400);
        }
    }

    private static void requireTokenLength(String clientRequestToken) {
        if (clientRequestToken != null && (clientRequestToken.length() < 32 || clientRequestToken.length() > 64)) {
            throw new AwsException("InvalidParameterException",
                    "ClientRequestToken must be between 32 and 64 characters long.", 400);
        }
    }

    private static void requireTypeLength(String type) {
        if (type != null && type.length() > MAX_TYPE_LENGTH) {
            throw new AwsException("InvalidParameterException",
                    "Type must be at most " + MAX_TYPE_LENGTH + " characters long.", 400);
        }
    }

    public Secret updateSecret(String secretId, String description, String kmsKeyId, String region) {
        return updateSecret(secretId, description, kmsKeyId, null, region);
    }

    /** Changes what is given of a secret's description, key and type; null keeps each. */
    public Secret updateSecret(String secretId, String description, String kmsKeyId, String type, String region) {
        return updateSecret(secretId, description, kmsKeyId, type, null, null, null, region,
                SecretKeyAccess.UNCHECKED).secret();
    }

    /** What an UpdateSecret request changed: the secret, and the version holding the value it carried, or null. */
    record UpdatedSecret(Secret secret, SecretVersion version) {
    }

    /**
     * UpdateSecret as a request makes it, its value stored in the same step. {@code access} is asked first for the key
     * the request names and the one its value is stored under, which is then the key used, whatever an alias names by
     * then; the existing versions it does not permit to be encrypted again are left on their keys ({@link #changeKey}).
     * A token that names a version of that very value changes no version, as with PutSecretValue; one that names a
     * version of another is refused, as an existing version can never be modified.
     */
    UpdatedSecret updateSecret(String secretId, String description, String kmsKeyId, String type,
                               String secretString, String secretBinary, String clientRequestToken, String region,
                               SecretKeyAccess access) {
        String arn = resolveSecret(secretId, region).getArn();
        synchronized (lockFor(arn)) {
            String versionId = clientRequestToken != null ? clientRequestToken : UUID.randomUUID().toString();
            boolean storesValue = secretString != null || secretBinary != null;
            AtomicReference<String> key = new AtomicReference<>();
            Secret secret = rewriteSecret(arn, kmsKeyId, region, access.request(), stored -> {
                requireTokenLength(clientRequestToken);
                requireTypeLength(type);
                throwIfBothSecretValues(secretString, secretBinary);
                requireValueSize(secretString);
                key.set(kmsKeyId == null ? encryptionKey(stored) : encryptionKey(kmsKeyId, arn));
                if (kmsKeyId != null) {
                    access.establish(key.get(), arn);
                }
                if (storesValue) {
                    access.encrypt(key.get(), arn, versionId);
                }
                if (clientRequestToken != null && stored.getVersions() != null
                        && stored.getVersions().containsKey(clientRequestToken)) {
                    requireSameValue(stored, stored.getVersions().get(clientRequestToken), secretString, secretBinary,
                            access);
                }
                if (description != null) {
                    stored.setDescription(description);
                }
                if (type != null) {
                    stored.setType(type);
                }
                if (kmsKeyId != null) {
                    // AWS: "If you set this to an empty string, Secrets Manager uses the AWS managed key
                    // aws/secretsmanager" - which DescribeSecret reports by omitting KmsKeyId entirely.
                    changeKey(stored, kmsKeyId.isEmpty() ? null : kmsKeyId, key.get(), access);
                }
            });
            LOG.infov("Updated secret metadata: {0}", secret.getName());
            return new UpdatedSecret(secret, !storesValue ? null : putSecretValue(arn, secretString, secretBinary,
                    versionId, region, null, key.get(), SecretKeyAccess.UNCHECKED));
        }
    }

    /**
     * Encrypts new versions of {@code secret} with {@code kmsKeyId}, "as well as any existing versions with the staging
     * labels AWSCURRENT, AWSPENDING, or AWSPREVIOUS" (UpdateSecret's {@code KmsKeyId}); {@code to} is the key it names.
     * A version encrypted again is still decrypted with the key it was under too. One with none of the labels, one
     * {@code access} does not permit, and one whose keys KMS no longer decrypts with stay under their own alone.
     */
    private void changeKey(Secret secret, String kmsKeyId, String to, SecretKeyAccess access) {
        if (secret.getVersions() != null) {
            for (SecretVersion version : secret.getVersions().values()) {
                if (!holdsValue(version)) {
                    continue;
                }
                List<String> from = encryptionKeys(secret, version);
                boolean labelled = version.getVersionStages() != null
                        && version.getVersionStages().stream().anyMatch(AWS_STAGES::contains);
                version.setKmsKey(from.getFirst());
                if (!from.getFirst().equals(to) && labelled && decryptable(secret, version)
                        && access.reencrypts(encrypted(secret, version), to, secret.getArn())) {
                    version.setPreviousKmsKey(from.getFirst());
                    version.setKmsKey(to);
                }
            }
        }
        secret.setKmsKeyId(kmsKeyId);
    }

    private static boolean holdsValue(SecretVersion version) {
        return version.getSecretString() != null || version.getSecretBinary() != null;
    }

    /** Updates a service-owned secret's key and its owner's record together, restoring the secret on failure. */
    public void updateManagedSecretKey(String secretId, String kmsKeyId, String region, Runnable storeOwner) {
        updateManagedSecretKey(secretId, kmsKeyId, region, storeOwner, SecretKeyAccess.UNCHECKED);
    }

    /**
     * As above, {@code access} asked for the keys first, as an UpdateSecret changing the key is. A null key, which an
     * UpdateSecret keeps the key for, is refused: the owner's record would name a key the secret does not have.
     */
    void updateManagedSecretKey(String secretId, String kmsKeyId, String region, Runnable storeOwner,
                                SecretKeyAccess access) {
        if (kmsKeyId == null) {
            throw new IllegalArgumentException("A managed secret's new key must be named, the AWS managed key by \"\"");
        }
        Secret secret = resolveSecret(secretId, region);
        synchronized (lockFor(secret.getArn())) {
            Secret current = resolveSecret(secretId, region);
            if (current.getOwningService() == null) {
                throw new IllegalArgumentException("A managed secret must have an owning service");
            }
            Secret snapshot = objectMapper.rebuild().findAndAddModules().build().convertValue(current, Secret.class);
            try {
                updateSecret(secretId, null, kmsKeyId, null, null, null, null, region, access);
                storeOwner.run();
            } catch (RuntimeException failure) {
                try {
                    restoreManagedSecret(snapshot, region);
                } catch (RuntimeException rollbackFailure) {
                    if (rollbackFailure != failure) {
                        failure.addSuppressed(rollbackFailure);
                    }
                }
                throw failure;
            }
        }
    }

    /**
     * Writes the description exactly as given, null included, which {@link #updateSecret} reads as
     * "keep". Only a CloudFormation update that drops the description calls it.
     */
    public Secret replaceSecretDescription(String secretId, String description, String region) {
        Secret secret = rewriteSecret(secretId, null, region, false, stored -> stored.setDescription(description));
        LOG.infov("Replaced secret description: {0}", secret.getName());
        return secret;
    }

    /** Puts back the description, key and type a secret had, none included, which UpdateSecret cannot. */
    public void restoreSecretSettings(String secretId, String description, String kmsKeyId, String type,
                                      String region) {
        String arn = resolveSecret(secretId, region).getArn();
        synchronized (lockFor(arn)) {
            if (!Objects.equals(resolveSecret(arn, region).getKmsKeyId(), kmsKeyId)) {
                updateSecret(arn, null, kmsKeyId == null ? "" : kmsKeyId, region);
            }
            rewriteSecret(arn, null, region, false, stored -> {
                stored.setDescription(description);
                stored.setType(type);
            });
        }
    }

    /**
     * Checks the secret and {@code kmsKeyId} (null for none; {@code request} as in {@link #validateKmsKey}), then under
     * the secret's lock applies {@code change} to it, stamps the change date and persists it.
     */
    private Secret rewriteSecret(String secretId, String kmsKeyId, String region, boolean request,
                                 Consumer<Secret> change) {
        Secret secret = resolveSecret(secretId, region);
        throwIfPendingDeletion(secret);
        throwIfReplica(secret);

        validateKmsKey(kmsKeyId, secret.getArn(), region, request);

        synchronized (lockFor(secret.getArn())) {
            throwIfManagedRelease(secret.getArn());
            change.accept(secret);
            secret.setLastChangedDate(clock.instant());

            persist(secret, region);
            return secret;
        }
    }

    public Secret describeSecret(String secretId, String region) {
        Secret secret = resolveSecret(secretId, region);
        return secret;
    }

    @Override
    public String namespace() {
        return "secretsmanager";
    }

    /**
     * What IAM asks Secrets Manager of a request's resources: the ARN, random suffix included, of the caller's secret
     * a name or an ARN names, a partial one included ({@link #findArn}). Reads only.
     */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return "Secret".equals(type) && names.size() == 1
                ? findArn(regionResolver.getAccountId(), names.getFirst(), region) : Optional.empty();
    }

    /**
     * As {@link #find}, for a secret {@code account} holds rather than the caller's: the ARN, random suffix included,
     * of the secret a name or an ARN names there ({@link #findArn}). Reads only.
     */
    @Override
    public Optional<String> findInAccount(String type, List<String> names, String account, String region) {
        return "Secret".equals(type) && names.size() == 1
                ? findArn(account, names.getFirst(), region) : Optional.empty();
    }

    /**
     * The secret an ARN names, a partial one included, as the operations read it ({@link #resolveSecret}): the
     * caller's, in the Region the ARN names ({@link #findArn}), else the one the account the ARN names holds under
     * that full ARN. Reads only.
     */
    @Override
    public Optional<String> resolveStoredArn(String arn) {
        AwsArnUtils.Arn parsed = parseOrNull(arn);
        if (parsed == null || secretNameOrNull(parsed) == null) {
            return Optional.empty();
        }
        return findArn(regionResolver.getAccountId(), arn, parsed.region())
                .or(() -> Optional.ofNullable(findByArnInAccount(arn, parsed)).map(Secret::getArn));
    }

    /**
     * The full ARN of the secret {@code secretId} names in the given account, or empty when there is
     * none, resolved in the order the operations resolve it: a name in {@code region}, or an ARN,
     * matched exactly before it is read as a partial ARN without the random suffix, unless it ends as
     * a full one does ({@link #endsLikeAnArn}). An ARN that matches neither way in this account is
     * empty, and the caller authorizes the ARN as given, which is the secret the operations then look
     * for in the account the ARN names. IAM enforcement reads it before the request runs: AWS
     * authorizes a request against the secret's ARN, random suffix included, however the request
     * names the secret.
     */
    public Optional<String> findArn(String accountId, String secretId, String region) {
        if (!AwsArnUtils.looksLikeArn(secretId)) {
            return findArnByName(accountId, secretId, region);
        }
        AwsArnUtils.Arn arn = parseOrNull(secretId);
        String nameFromArn = secretNameOrNull(arn);
        if (nameFromArn == null) {
            return Optional.empty();
        }
        if (findByArnInAccount(accountId, secretId, arn) != null) {
            return Optional.of(secretId);
        }
        return endsLikeAnArn(nameFromArn) ? Optional.empty() : findArnByName(accountId, nameFromArn, arn.region());
    }

    /**
     * Whether an ARN with {@code name} for its secret is read as a full one, which no secret of that name is looked for
     * under. AWS: "If your secret name ends with a hyphen and six characters, using only part of the ARN can appear to
     * Secrets Manager as though you are specifying a full ARN."
     */
    private static boolean endsLikeAnArn(String name) {
        return ENDS_IN_RANDOM_SUFFIX.matcher(name).matches();
    }

    /**
     * The tags of the secret stored under the full ARN {@code arn}, in the account and Region it names, or of the one
     * that has the name a create gives ({@link #UNASSIGNED_SUFFIX}); empty when there is none ({@link #storedByArn}).
     * It reads no value and leaves the secret's last-accessed date as it is.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        Secret secret = storedUnder(arn).filter(found -> isNamedBy(found, arn)).orElse(null);
        if (secret == null || secret.getTags() == null) {
            return Map.of();
        }
        Map<String, String> tags = new LinkedHashMap<>();
        for (Secret.Tag tag : secret.getTags()) {
            tags.put(tag.key(), tag.value() == null ? "" : tag.value());
        }
        return tags;
    }

    /**
     * {@inheritDoc}
     *
     * <p>A create names its secret with {@link #UNASSIGNED_SUFFIX}, which one of that name is there under already. An
     * ARN without its random characters may be that of a secret whose name ends as they do, so it can't tell.
     */
    @Override
    public Optional<Boolean> holds(String arn) {
        AwsArnUtils.Arn parsed = parseOrNull(arn);
        String name = secretNameOrNull(parsed);
        if (nameBeforeSuffix(name) == null
                || findArnByName(parsed.accountId(), name, parsed.region()).isPresent()) {
            return Optional.empty();
        }
        return StoredResourceArns.held(storedUnder(arn), found -> isNamedBy(found, arn));
    }

    /** Whether {@code arn} is the secret's, or names it as the create of a secret of its name does. */
    private static boolean isNamedBy(Secret secret, String arn) {
        return arn.equals(secret.getArn()) || arn.endsWith(UNASSIGNED_SUFFIX) && secret.getArn() != null
                && secret.getArn().startsWith(arn.substring(0, arn.length() - RANDOM_SUFFIX_LENGTH));
    }

    /**
     * The resource policy of the secret stored under the full ARN {@code arn}, in the account and Region it names,
     * whichever account asks, read as {@link #storedTags} reads its tags; empty when there is none, or the secret has
     * no policy.
     */
    public Optional<String> storedResourcePolicy(String arn) {
        return storedByArn(arn).map(this::shownResourcePolicy);
    }

    /**
     * The policy put on {@code secret} as it is shown and evaluated ({@link PolicyPrincipalIds#shownBy}). The ids are
     * read before the policy and set after it, so no policy is read with the ids of a later one.
     */
    public String shownResourcePolicy(Secret secret) {
        Map<String, String> ids = secret.getPolicyPrincipalIds();
        return PolicyPrincipalIds.shownBy(iamService, secret.getResourcePolicy(), ids);
    }

    @Inject
    void policyPrincipals(IamService iamService) {
        this.iamService = iamService;
    }

    /**
     * The policy Secrets Manager keeps itself on the secret stored under {@code arn} while it is a cross-account
     * replica, letting its primary's account replicate to it, beside {@link #storedResourcePolicy}.
     */
    Optional<String> storedManagedPolicy(String arn) {
        return storedByArn(arn).flatMap(SecretsManagerService::managedPolicy);
    }

    static Optional<String> managedPolicy(Secret secret) {
        return Optional.ofNullable(secret.getCrossAccountPrimary())
                .map(primary -> ReplicationAccess.replication().policy()
                        .of(AwsArnUtils.parse(primary.primarySecretArn())).toString());
    }

    /**
     * What decrypting the current value of the secret stored under the full ARN {@code arn} takes, read as
     * {@link #storedTags} reads its tags: for {@code KmsKeyId} the key it is encrypted with ({@link #encryptionKeys},
     * the newest), whatever an alias naming it points at since, {@code alias/aws/secretsmanager} for the AWS managed
     * key and the secret's own for a secret without a value; for {@code SecretVersionId} that value's version. Empty
     * for another member, and when there is no such secret or value. For {@code CrossAccountPrimary}, the ARN of the
     * secret in another account a replica is of. For {@code RotationLambdaARN}, {@code Type} and
     * {@code PrimaryRegion}, what DescribeSecret answers in the member of that name.
     */
    @Override
    public Optional<String> recorded(String arn, String member) {
        Optional<Secret> secret = storedByArn(arn);
        Optional<SecretVersion> current = secret.map(found -> findVersionByStage(found, AWSCURRENT));
        return switch (member) {
            case "KmsKeyId" -> secret.map(found -> current.map(version -> encryptionKeys(found, version).getFirst())
                    .orElseGet(() -> encryptionKey(found)));
            case "SecretVersionId" -> current.map(SecretVersion::getVersionId);
            case "CrossAccountPrimary" -> secret.map(Secret::getCrossAccountPrimary)
                    .map(Secret.CrossAccountPrimary::primarySecretArn);
            case "RotationLambdaARN" -> secret.map(Secret::getRotationLambdaArn);
            case "Type" -> secret.map(Secret::getType);
            case "PrimaryRegion" -> secret.flatMap(found -> primaryRegion(found, AwsArnUtils.parse(arn).region()));
            default -> Optional.empty();
        };
    }

    /**
     * The Region of the primary of {@code secret}, held in {@code region}: a replica's primary's, and its own for a
     * secret replicated to other Regions. Empty for a secret in one Region alone: AWS answers only fields "that have a
     * value", and that one has none.
     */
    static Optional<String> primaryRegion(Secret secret, String region) {
        return secret.isReplica() ? Optional.of(secret.getPrimaryRegion())
                : isReplicated(secret) ? Optional.of(region) : Optional.empty();
    }

    /** True when this primary has at least one replica. */
    static boolean isReplicated(Secret secret) {
        return secret.getReplicationStatus() != null && !secret.getReplicationStatus().isEmpty();
    }

    /**
     * The secret stored under the full ARN {@code arn}, in the account and Region it names. It is stored by the ARN's
     * name without the hyphen and random characters Secrets Manager adds, so this reads that one entry and matches it
     * on the whole ARN, never scanning the store.
     */
    Optional<Secret> storedByArn(String arn) {
        return storedUnder(arn).filter(candidate -> arn.equals(candidate.getArn()));
    }

    /** The secret of the name the full ARN {@code arn} gives, whatever its random characters. */
    private Optional<Secret> storedUnder(String arn) {
        AwsArnUtils.Arn parsed = parseOrNull(arn);
        String name = nameBeforeSuffix(secretNameOrNull(parsed));
        return name == null ? Optional.empty() : stored(parsed.accountId(), regionKey(parsed.region(), name));
    }

    /** {@code name}, a full ARN's, without the hyphen and random characters it ends in, or null where it has none. */
    private static String nameBeforeSuffix(String name) {
        int named = name == null ? -1 : name.length() - RANDOM_SUFFIX_LENGTH - 1;
        return named < 1 || name.charAt(named) != '-' ? null : name.substring(0, named);
    }

    /** The full ARN of the secret with this name in the given account and region, or empty when there is none. */
    Optional<String> findArnByName(String accountId, String name, String region) {
        return stored(accountId, regionKey(region, name)).map(Secret::getArn);
    }

    /** The secret the account holds under the storage key, a legacy entry included. */
    private Optional<Secret> stored(String accountId, String key) {
        return store instanceof AccountAwareStorageBackend<Secret> aware
                ? aware.getForAccount(accountId, key).or(() -> aware.getLegacyForAccount(accountId, key))
                : store.get(key);
    }

    /**
     * Marks the secret with this ARN as owned by an AWS service, so that it rotates the way a
     * service-managed secret does. Ownership is normally set when the owning service creates the
     * secret; this backfills secrets persisted before floci tracked it. A secret that is already
     * owned, or that no longer exists, is left as it is.
     *
     * <p>A backfill runs outside any request, so the account cannot come from the request context:
     * the secret's own ARN names the account whose store holds it, and that is the store this
     * addresses. Passing a name instead of an ARN would read the wrong account.
     */
    public void markOwnedByService(String secretArn, String owningService) {
        if (!AwsArnUtils.looksLikeArn(secretArn)) {
            return;
        }
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(secretArn);
        } catch (IllegalArgumentException e) {
            LOG.debugv("Ignoring malformed secret ARN during ownership backfill: {0}", secretArn);
            return;
        }

        synchronized (lockFor(secretArn)) {
            Secret secret = findByArnInAccount(secretArn, arn);
            if (secret == null || secret.getOwningService() != null) {
                return;
            }
            secret.setOwningService(owningService);
            String key = regionKey(arn.region(), secret.getName());
            if (store instanceof AccountAwareStorageBackend<Secret> aware) {
                aware.putForAccount(arn.accountId(), key, secret);
            } else {
                store.put(key, secret);
            }
            LOG.infov("Marked secret {0} in account {1} as owned by {2}",
                    secret.getName(), arn.accountId(), owningService);
        }
    }

    /**
     * Has the service that owns {@code secretArn} rotate it every {@code days} days from now on. The value the owner
     * made the secret with counts as its first rotation, as AWS dates it.
     */
    public void enableManagedRotation(String secretArn, int days, String region) {
        synchronized (lockFor(secretArn)) {
            Secret secret = resolveSecret(secretArn, region);
            Instant now = clock.instant();
            secret.setRotationRules(new Secret.RotationRules(days, null, null));
            secret.setRotationEnabled(true);
            secret.setLastRotatedDate(now);
            secret.setNextRotationDate(computeNextRotationDate(secret.getRotationRules(), now));
            persist(secret, region);
        }
    }

    /** Finds a secret by full ARN within the account and region that ARN names. */
    private Secret findByArnInAccount(String secretArn, AwsArnUtils.Arn arn) {
        return findByArnInAccount(arn.accountId(), secretArn, arn);
    }

    /** Finds a secret by full ARN within the given account and the region that ARN names. */
    private Secret findByArnInAccount(String accountId, String secretArn, AwsArnUtils.Arn arn) {
        Predicate<String> inRegion = key -> key.startsWith(arn.region() + "::");
        List<Secret> candidates = store instanceof AccountAwareStorageBackend<Secret> aware
                ? aware.scanForAccount(accountId, inRegion)
                : store.scan(inRegion);
        return candidates.stream()
                .filter(s -> secretArn.equals(s.getArn()))
                .findFirst()
                .orElse(null);
    }

    /**
     * Claims the single Secrets Manager target-attachment slot for a CloudFormation resource.
     *
     * @return {@code true} when this call created the claim, or {@code false} when the same
     *         resource already owned it.
     */
    public boolean claimTargetAttachment(String secretId, String attachmentOwner, String region) {
        Secret resolved = resolveSecret(secretId, region);
        synchronized (lockFor(resolved.getArn())) {
            Secret secret = resolveSecret(resolved.getArn(), region);
            throwIfPendingDeletion(secret);

            String existingOwner = secret.getTargetAttachmentOwner();
            if (existingOwner != null && !existingOwner.equals(attachmentOwner)) {
                throw new AwsException("ResourceExistsException",
                        "A target is already attached to secret " + secret.getArn() + ".", 400);
            }
            if (existingOwner != null) {
                return false;
            }

            secret.setTargetAttachmentOwner(attachmentOwner);
            persist(secret, region);
            return true;
        }
    }

    /**
     * Returns whether an attachment may mutate this secret. Unclaimed secrets remain manageable
     * so target attachments persisted before ownership tracking was introduced can still detach.
     */
    public boolean canManageTargetAttachment(String secretId, String attachmentOwner, String region) {
        Secret resolved;
        try {
            resolved = resolveSecret(secretId, region);
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                return true;
            }
            throw e;
        }

        synchronized (lockFor(resolved.getArn())) {
            Secret secret = resolveSecret(resolved.getArn(), region);
            String existingOwner = secret.getTargetAttachmentOwner();
            return existingOwner == null
                    || attachmentOwner != null && attachmentOwner.equals(existingOwner);
        }
    }

    /** Releases a target-attachment claim only when it is still owned by the caller. */
    public void releaseTargetAttachment(String secretId, String attachmentOwner, String region) {
        if (attachmentOwner == null || attachmentOwner.isBlank()) {
            return;
        }

        Secret resolved;
        try {
            resolved = resolveSecret(secretId, region);
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                return;
            }
            throw e;
        }

        synchronized (lockFor(resolved.getArn())) {
            Secret secret = resolveSecret(resolved.getArn(), region);
            if (!attachmentOwner.equals(secret.getTargetAttachmentOwner())) {
                return;
            }
            secret.setTargetAttachmentOwner(null);
            persist(secret, region);
        }
    }

    public List<Secret> listSecrets(String region) {
        return listSecrets(region, null, false);
    }

    public List<Secret> listSecrets(String region, List<Filter> filters) {
        return listSecrets(region, filters, false);
    }

    /**
     * Lists the region's secrets, by default hiding the ones inside their recovery window the way
     * AWS does. {@code includePlannedDeletion} surfaces those too, carrying their DeletedDate so a
     * caller can tell them apart.
     */
    public List<Secret> listSecrets(String region, List<Filter> filters, boolean includePlannedDeletion) {
        String prefix = region + "::";
        List<Secret> allSecrets = store.scan(key -> key.startsWith(prefix) && store.get(key)
                .map(s -> includePlannedDeletion || s.getDeletedDate() == null)
                .orElse(false));
        if (filters == null || filters.isEmpty()) {
            return allSecrets;
        }
        List<Secret> result = new ArrayList<>();
        for (Secret secret : allSecrets) {
            if (matchesFilters(secret, filters, region)) {
                result.add(secret);
            }
        }
        return result;
    }

    public List<BatchSecretValue> batchGetSecretValueByFilters(List<Filter> filters, String region) {
        List<BatchSecretValue> result = new ArrayList<>();
        List<Secret> allSecrets = listSecrets(region);
        for (Secret secret : allSecrets) {
            if (matchesFilters(secret, filters, region)) {
                SecretVersion version = findVersionByStage(secret, AWSCURRENT);
                if (version != null) {
                    result.add(new BatchSecretValue(
                            secret.getArn(),
                            secret.getName(),
                            version.getSecretString(),
                            version.getSecretBinary(),
                            version.getVersionId(),
                            version.getVersionStages(),
                            version.getCreatedDate(),
                            encrypted(secret, version)
                    ));
                }
            }
        }
        // Stable order (created date, then name) so offset-based pagination in the handler
        // never skips or duplicates entries across calls — same contract as ListSecrets.
        result.sort(Comparator.comparing(BatchSecretValue::createdDate,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(BatchSecretValue::name, Comparator.nullsLast(Comparator.naturalOrder())));
        return result;
    }

    private boolean matchesFilters(Secret secret, List<Filter> filters, String region) {
        if (filters == null || filters.isEmpty()) {
            return true;
        }
        for (Filter filter : filters) {
            if (!matchesFilter(secret, filter, region)) {
                return false;
            }
        }
        return true;
    }

    private boolean matchesFilter(Secret secret, Filter filter, String region) {
        String key = filter.key();
        List<String> values = filter.values();
        if (values == null || values.isEmpty()) {
            return true;
        }

        for (String val : values) {
            if (matchesValue(secret, key, val, region)) {
                return true;
            }
        }
        return false;
    }

    private boolean matchesValue(Secret secret, String key, String filterVal, String region) {
        boolean negate = filterVal.startsWith("!");
        String targetVal = negate ? filterVal.substring(1) : filterVal;

        boolean matched = matchesTarget(secret, key, targetVal, region);
        return negate ? !matched : matched;
    }

    private boolean matchesTarget(Secret secret, String key, String targetVal, String region) {
        return switch (key) {
            case "name" -> secret.getName() != null && secret.getName().startsWith(targetVal);
            case "description" -> secret.getDescription() != null
                    && (secret.getDescription().toLowerCase().startsWith(targetVal.toLowerCase())
                            || holdsPhrase(secret.getDescription(), targetVal));
            case "tag-key" -> secret.getTags() != null && secret.getTags().stream().anyMatch(t -> t.key() != null && t.key().startsWith(targetVal));
            case "tag-value" -> secret.getTags() != null && secret.getTags().stream().anyMatch(t -> t.value() != null && t.value().startsWith(targetVal));
            case "primary-region" -> primaryRegion(secret, region)
                    .filter(primary -> primary.startsWith(targetVal)).isPresent();
            case "owning-service" -> secret.getOwningService() != null
                    && secret.getOwningService().startsWith(targetVal);
            case "all" -> {
                List<String> words = splitWords(targetVal);
                if (words.isEmpty()) {
                    // A value with no words is a prefix of every name, as it was before word splitting.
                    yield secret.getName() != null;
                }
                yield matchesAnyWord(secret.getName(), words)
                        || matchesAnyWord(secret.getDescription(), words)
                        || (secret.getTags() != null && secret.getTags().stream()
                                .anyMatch(t -> matchesAnyWord(t.key(), words) || matchesAnyWord(t.value(), words)));
            }
            default -> false;
        };
    }

    private static List<String> splitWords(String text) {
        List<String> words = new ArrayList<>();
        for (String word : WORD_BOUNDARY.split(text)) {
            if (!word.isEmpty()) {
                words.add(word.toLowerCase());
            }
        }
        return words;
    }

    /** Whether {@code text} has the words of {@code phrase} one after another, the last of them as far as it goes. */
    private static boolean holdsPhrase(String text, String phrase) {
        List<String> words = splitWords(text);
        List<String> asked = splitWords(phrase);
        if (asked.isEmpty()) {
            return false;
        }
        int last = asked.size() - 1;
        for (int start = 0; start + last < words.size(); start++) {
            if (words.subList(start, start + last).equals(asked.subList(0, last))
                    && words.get(start + last).startsWith(asked.get(last))) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesAnyWord(String attribute, List<String> filterWords) {
        if (attribute == null) {
            return false;
        }
        List<String> attributeWords = splitWords(attribute);
        for (String filterWord : filterWords) {
            for (String attributeWord : attributeWords) {
                if (attributeWord.startsWith(filterWord)) {
                    return true;
                }
            }
        }
        return false;
    }

    public record Filter(String key, List<String> values) {}

    /**
     * Reserves release under the secret monitor, then changes backend credentials without holding
     * a shared stripe. Replication and deletion refuse a reserved secret until the action finishes.
     * Returns false without running the action when replicas prevent deletion.
     */
    public boolean deleteManagedSecretAfter(String secretArn, String region, Runnable changeCredentials) {
        boolean secretExists = true;
        synchronized (lockFor(secretArn)) {
            throwIfManagedRelease(secretArn);
            Secret secret = null;
            try {
                secret = resolveSecret(secretArn, region);
            } catch (AwsException e) {
                if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                    throw e;
                }
                // An already removed secret does not prevent its owner from releasing management.
                secretExists = false;
            }
            if (secret != null) {
                throwIfReplica(secret);
                if (secret.getReplicationStatus() != null && !secret.getReplicationStatus().isEmpty()
                        || secret.getCrossAccountReplica() != null) {
                    return false;
                }
            }
            managedReleases.add(secretArn);
        }
        boolean credentialsChanged = false;
        try {
            changeCredentials.run();
            credentialsChanged = true;
            return true;
        } finally {
            synchronized (lockFor(secretArn)) {
                managedReleases.remove(secretArn);
                if (credentialsChanged && secretExists) {
                    deleteSecret(secretArn, null, true, region);
                }
            }
        }
    }

    /** Publishes a service-owned credential only after its backend accepts it, with rollback on publication failure. */
    public void rotateManagedSecretAfter(String secretArn, String owningService, String region,
                                          Supplier<String> changeCredentials, Runnable rollbackCredentials) {
        rotateManagedSecretAfter(secretArn, owningService, region, changeCredentials, rollbackCredentials,
                SecretKeyAccess.UNCHECKED);
    }

    /** As above, {@code access} asked for the key of the new value before {@code changeCredentials} runs. */
    void rotateManagedSecretAfter(String secretArn, String owningService, String region,
                                  Supplier<String> changeCredentials, Runnable rollbackCredentials,
                                  SecretKeyAccess access) {
        String versionId = UUID.randomUUID().toString();
        String key;
        Secret secret;
        Map<String, SecretVersion> previousVersions = new HashMap<>();
        String previousCurrent;
        Instant previousChanged;
        Instant previousRotated;
        synchronized (lockFor(secretArn)) {
            secret = rotatableManagedSecret(secretArn, owningService, region);
            key = encryptionKey(secret);
            access.encrypt(key, secret.getArn(), versionId);
            secret.getVersions().forEach((id, version) ->
                    previousVersions.put(id, copyVersion(version, version.getKmsKey(), version)));
            previousCurrent = secret.getCurrentVersionId();
            previousChanged = secret.getLastChangedDate();
            previousRotated = secret.getLastRotatedDate();
            managedReleases.add(secretArn);
        }
        boolean credentialsChanged = false;
        try {
            String value = changeCredentials.get();
            credentialsChanged = true;
            synchronized (lockFor(secretArn)) {
                putManagedRotationVersion(secret, versionId, previousCurrent, value, key);
                secret.setLastChangedDate(clock.instant());
                secret.setLastRotatedDate(clock.instant());
                persist(secret, region);
            }
        } catch (RuntimeException failure) {
            if (credentialsChanged) {
                try {
                    rollbackCredentials.run();
                } catch (RuntimeException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                synchronized (lockFor(secretArn)) {
                    secret.setVersions(previousVersions);
                    secret.setCurrentVersionId(previousCurrent);
                    secret.setLastChangedDate(previousChanged);
                    secret.setLastRotatedDate(previousRotated);
                    try {
                        persist(secret, region);
                    } catch (RuntimeException rollbackFailure) {
                        failure.addSuppressed(rollbackFailure);
                    }
                }
            }
            throw failure;
        } finally {
            synchronized (lockFor(secretArn)) {
                managedReleases.remove(secretArn);
            }
        }
    }

    /**
     * Has {@code rotate} rotate the secret {@code secretArn} of {@code owningService} at once, as RotateSecret has a
     * {@link ManagedSecretRotator} do it later. Where an earlier rotation is incomplete, it goes on with that one.
     */
    public void rotateManagedSecret(String secretArn, String owningService, String region,
                                    Consumer<ManagedSecretRotator.Rotation> rotate) {
        String token;
        synchronized (lockFor(secretArn)) {
            String incomplete = incompleteRotation(rotatableManagedSecret(secretArn, owningService, region));
            token = incomplete != null ? incomplete : UUID.randomUUID().toString();
            managedReleases.add(secretArn);
        }
        try {
            runManagedRotation(secretArn, token, region, rotate);
        } finally {
            synchronized (lockFor(secretArn)) {
                managedReleases.remove(secretArn);
            }
        }
    }

    /**
     * Whether a rotation of the secret {@code secretArn} began and is incomplete: its owner may have given the backend
     * the value that is AWSPENDING. False where there is no such secret.
     */
    public boolean hasIncompleteRotation(String secretArn, String region) {
        try {
            synchronized (lockFor(secretArn)) {
                return incompleteRotation(resolveSecret(secretArn, region)) != null;
            }
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                return false;
            }
            throw e;
        }
    }

    /** The secret {@code owningService} may rotate now. The caller holds the secret's lock. */
    private Secret rotatableManagedSecret(String secretArn, String owningService, String region) {
        Secret secret = resolveSecret(secretArn, region);
        throwIfManagedRelease(secretArn);
        throwIfPendingDeletion(secret);
        throwIfReplica(secret);
        if (!owningService.equals(secret.getOwningService()) || managedRotationTokens.containsKey(secretArn)) {
            throw new AwsException("InvalidRequestException", "The managed secret cannot be rotated now.", 400);
        }
        return secret;
    }

    private void throwIfManagedRelease(String secretArn) {
        if (managedReleases.contains(secretArn)) {
            throw new AwsException("InvalidRequestException",
                    "The secret's managed credentials are being released. Try again after the release completes.", 400);
        }
    }

    public Secret deleteSecret(String secretId, Integer recoveryWindowInDays, boolean forceDelete, String region) {
        // Parameters are checked before the secret is resolved, the way AWS orders it: an invalid
        // window is reported as such even when the secret does not exist, or beside a forced delete.
        // AWS accepts 7-30 only. Zero used to fall through to the force-delete branch below, which
        // silently turned "delete with no recovery window" into an unrecoverable delete; a negative
        // value produced a DeletionDate already in the past.
        if (recoveryWindowInDays != null && (recoveryWindowInDays < 7 || recoveryWindowInDays > 30)) {
            throw new AwsException("InvalidParameterException",
                    "The RecoveryWindowInDays value must be between 7 and 30 days (inclusive).", 400);
        }
        if (forceDelete && recoveryWindowInDays != null) {
            throw new AwsException("InvalidParameterException",
                    "You can't use ForceDeleteWithoutRecovery in conjunction with RecoveryWindowInDays.", 400);
        }

        Secret resolved = resolveSecret(secretId, region);
        synchronized (lockFor(resolved.getArn())) {
            Secret secret = resolveSecret(resolved.getArn(), region);
            throwIfManagedRelease(secret.getArn());
            throwIfReplica(secret);
            // AWS: "You can't delete a primary secret that is replicated to other Regions. You must
            // first delete the replicas." Deleting it here would strand every replica with no primary
            // to sync from and no way to remove them.
            if (secret.getReplicationStatus() != null && !secret.getReplicationStatus().isEmpty()) {
                throw new AwsException("InvalidParameterException", "You can't delete secret " + secret.getArn()
                        + " that still has replica regions " + secret.getReplicationStatus().stream()
                                .map(Secret.ReplicaStatus::region).toList() + ".", 400);
            }
            if (secret.getCrossAccountReplica() != null) {
                throw new AwsException("InvalidRequestException",
                        "You can't delete a secret that has a cross-account replica. "
                                + "Remove the replica with DisassociateCrossAccountReplica first.", 400);
            }
            String storageKey = regionKey(region, secret.getName());

            if (forceDelete) {
                store.delete(storageKey);
                LOG.infov("Force-deleted secret: {0}", secret.getName());
                secret.setDeletedDate(clock.instant());
                return secret;
            }

            // A secret already scheduled gets a new window from now on, as on AWS.
            int windowDays = (recoveryWindowInDays != null) ? recoveryWindowInDays : defaultRecoveryWindowDays;
            Instant now = clock.instant();
            Instant deletedDate = now.plusSeconds((long) windowDays * 86400);
            secret.setDeletedDate(deletedDate);
            secret.setDeletionRequestedDate(now);
            // Restoring the secret doesn't turn its rotation on again; its function and rules are kept for RotateSecret.
            secret.setRotationEnabled(false);
            secret.setNextRotationDate(null);
            store.put(storageKey, secret);
            LOG.infov("Scheduled deletion of secret: {0} at {1}", secret.getName(), deletedDate);
            return secret;
        }
    }

    /**
     * A secret as DeleteSecret answers for one that {@code secretId} names and that doesn't exist, when it is told to
     * delete without recovery: its name with a new ARN, and nothing stored. Empty where {@code secretId} is no name a
     * secret can have, or an ARN of another account or Region.
     */
    Optional<Secret> deletedWithoutTrace(String secretId, String region) {
        String name = secretId;
        if (AwsArnUtils.looksLikeArn(secretId)) {
            AwsArnUtils.Arn arn = parseOrNull(secretId);
            String named = secretNameOrNull(arn);
            if (named == null || !region.equals(arn.region()) || !currentAccountId().equals(arn.accountId())) {
                return Optional.empty();
            }
            name = endsLikeAnArn(named) ? nameBeforeSuffix(named) : named;
        }
        if (SecretsManagerRequestShapes.refusalOfSecretId(name).isPresent()) {
            return Optional.empty();
        }
        Secret secret = new Secret();
        secret.setName(name);
        secret.setArn(buildSecretArn(region, name));
        secret.setDeletedDate(clock.instant());
        return Optional.of(secret);
    }

    // ─── Multi-region replication ──────────────────────────────────────────────

    static final String STATUS_IN_SYNC = "InSync";
    private static final String STATUS_FAILED = "Failed";

    /**
     * When the next rotation is due, given the rules and a starting point.
     *
     * <p>{@code ScheduleExpression} wins over {@code AutomaticallyAfterDays} because RotateSecret
     * refuses a rules object carrying both. Returns null when the rules schedule nothing, which is
     * how a rotation-enabled secret with no schedule stays manual-only.
     *
     * @throws AwsException if the expression is not a form AWS accepts
     */
    /** {@code Duration} is a whole number of hours, "3h" style, 2-3 characters long. */
    private static final Pattern DURATION_PATTERN = Pattern.compile("[0-9]{1,2}h");

    /**
     * Secrets Manager accepts a narrower {@code rate()} than EventBridge Scheduler does: hours or
     * days only, where the scheduler also takes minutes and weeks.
     */
    private static final Pattern ROTATION_RATE_PATTERN =
            Pattern.compile("rate\\(\\s*(\\d{1,9})\\s+(hour|day)s?\\s*\\)", Pattern.CASE_INSENSITIVE);

    /**
     * A cron expression "must have 0 in the minutes field" and "* in the year field" (User Guide, "Cron expression
     * requirements in Secrets Manager"), every hour of the day is more often than a secret is rotated, and of the two
     * day fields one is "?".
     */
    private static final Pattern ROTATION_CRON_PATTERN =
            Pattern.compile("cron\\((?=.*\\?)\\s*0\\s+(?!\\*\\s)\\S+\\s.*\\s\\*\\s*\\)", Pattern.CASE_INSENSITIVE);
    /** A cron expression for one hour of the day, whose schedule is one in days; any other hours field repeats. */
    private static final Pattern ROTATION_CRON_AT_ONE_HOUR =
            Pattern.compile("cron\\(\\s*\\S+\\s+(\\d{1,2})\\s.*", Pattern.CASE_INSENSITIVE);

    /** Enforces the documented bounds on a RotationRules structure. */
    public static void validateRotationRules(Secret.RotationRules rules) {
        if (rules == null) {
            return;
        }
        Integer days = rules.automaticallyAfterDays();
        if (days != null && (days < 1 || days > 1000)) {
            throw new AwsException("InvalidParameterException",
                    "AutomaticallyAfterDays must be between 1 and 1000.", 400);
        }
        String duration = rules.duration();
        if (duration != null && !DURATION_PATTERN.matcher(duration).matches()) {
            throw new AwsException("InvalidParameterException",
                    "Duration must be a number of hours, for example 3h.", 400);
        }
        if (duration != null && (hours(duration) < 1 || hours(duration) > 24)) {
            throw new AwsException("InvalidParameterException",
                    "Duration must be at least 1 hour, at most 24 hour.", 400);
        }
        String expression = rules.scheduleExpression();
        if (expression != null) {
            if (expression.isEmpty() || expression.length() > 256) {
                throw new AwsException("InvalidParameterException",
                        "ScheduleExpression must be between 1 and 256 characters.", 400);
            }
            validateScheduleExpression(expression, duration);
        } else if (duration != null && days == null) {
            throw new AwsException("InvalidParameterException", "You must provide a schedule expression or rotation "
                    + "frequency when using the duration option.", 400);
        }
    }

    private static void validateScheduleExpression(String expression, String duration) {
        Matcher rate = ROTATION_RATE_PATTERN.matcher(expression.trim());
        if (rate.matches()) {
            int value = Integer.parseInt(rate.group(1));
            if ("hour".equalsIgnoreCase(rate.group(2))) {
                validateHourlyRate(value, duration);
            } else if (value < 1 || value > 1000) {
                throw new AwsException("InvalidParameterException",
                        "Rate in day should be greater than 0 and less than 1000.", 400);
            }
            return;
        }
        if (!ROTATION_CRON_PATTERN.matcher(expression.trim()).matches()) {
            throw invalidScheduleExpression();
        }
        try {
            SchedulerExpressionParser.validate(expression, null);
        } catch (IllegalArgumentException e) {
            throw invalidScheduleExpression();
        }
        Matcher atOneHour = ROTATION_CRON_AT_ONE_HOUR.matcher(expression.trim());
        if (duration != null && atOneHour.matches()
                && Integer.parseInt(atOneHour.group(1)) + hours(duration) > 24) {
            throw new AwsException("InvalidParameterException",
                    "Starting hour and duration must be within a day.", 400);
        }
    }

    private static int hours(String duration) {
        return Integer.parseInt(duration.substring(0, duration.length() - 1));
    }

    /**
     * When the window of a rotation due at {@code start} closes, which is the NextRotationDate an answer gives: after
     * its {@code Duration}, else "after one hour for a rotation schedule in hours, and at the end of the day for a
     * rotation schedule in days" (User Guide, "Rotation windows"). No window reaches into the next UTC day.
     */
    static Instant rotationWindowEnd(Secret.RotationRules rules, Instant start) {
        Instant endOfDay = start.truncatedTo(ChronoUnit.DAYS).plus(1, ChronoUnit.DAYS);
        Instant end = endOfDay;
        if (rules.duration() != null && DURATION_PATTERN.matcher(rules.duration()).matches()) {
            end = start.plus(hours(rules.duration()), ChronoUnit.HOURS);
        } else if (rules.scheduleExpression() != null && isInHours(rules.scheduleExpression().trim())) {
            end = start.plus(1, ChronoUnit.HOURS);
        }
        return (end.isAfter(endOfDay) ? endOfDay : end).minusSeconds(1);
    }

    private static boolean isInHours(String expression) {
        Matcher rate = ROTATION_RATE_PATTERN.matcher(expression);
        return rate.matches() ? "hour".equalsIgnoreCase(rate.group(2))
                : !ROTATION_CRON_AT_ONE_HOUR.matcher(expression).matches();
    }

    private static void validateHourlyRate(int hours, String duration) {
        if (hours < 4 || hours >= 24) {
            throw new AwsException("InvalidParameterException",
                    "Rate in hour should be least 4 and less than 24.", 400);
        }
        if (duration != null && hours(duration) > hours) {
            throw new AwsException("InvalidParameterException", "Duration cannot be greater than Rate in hour.", 400);
        }
    }

    private static AwsException invalidScheduleExpression() {
        return new AwsException("InvalidParameterException", "Invalid schedule expression.", 400);
    }

    public static Instant computeNextRotationDate(Secret.RotationRules rules, Instant from) {
        if (rules == null) {
            return null;
        }
        String expression = rules.scheduleExpression();
        if (expression != null && !expression.isBlank()) {
            try {
                return switch (SchedulerExpressionParser.classify(expression)) {
                    case RATE -> from.plusMillis(SchedulerExpressionParser.parseRateMillis(expression));
                    case CRON -> SchedulerExpressionParser.nextCronFire(expression, from, null);
                    // at() is an EventBridge Scheduler form; Secrets Manager accepts only
                    // rate() and cron(), so it is rejected rather than silently honoured.
                    case AT -> throw new IllegalArgumentException(
                            "Secrets Manager rotation supports only rate() and cron() expressions.");
                };
            } catch (IllegalArgumentException | IllegalStateException e) {
                throw new AwsException("InvalidParameterException",
                        "Invalid ScheduleExpression: " + e.getMessage(), 400);
            }
        }
        if (rules.automaticallyAfterDays() != null) {
            return from.plusSeconds((long) rules.automaticallyAfterDays() * 86400);
        }
        return null;
    }

    /**
     * The days between rotations of {@code secret}: those its rules give, or for a schedule expression those from one
     * rotation to the next, one at least. Empty where the rules schedule nothing or the schedule ends.
     */
    Optional<Integer> daysBetweenRotations(Secret secret) {
        Secret.RotationRules rules = secret.getRotationRules();
        if (rules.scheduleExpression() == null || rules.scheduleExpression().isBlank()) {
            return Optional.ofNullable(rules.automaticallyAfterDays());
        }
        try {
            Instant rotation = secret.getNextRotationDate() != null ? secret.getNextRotationDate()
                    : computeNextRotationDate(rules, clock.instant());
            Instant following = computeNextRotationDate(rules, rotation);
            return Optional.of((int) Math.max(1, Math.round(Duration.between(rotation, following).toHours() / 24.0)));
        } catch (AwsException e) {
            LOG.debugv("No two rotations left in the schedule of {0}: {1}", secret.getName(), e.getMessage());
            return Optional.empty();
        }
    }

    /** A secret paired with the region whose store holds it, for background sweeps. */
    public record RegionalSecret(String region, Secret secret) {
    }

    /**
     * Every stored secret with its region, across every account.
     *
     * <p>Used by {@link SecretRotationScheduler}, which runs on a background thread. That matters
     * for the account: {@code store.keys()} resolves the account from the in-flight request, and
     * a sweep has none, so it would silently see only the default account's secrets and never
     * rotate anyone else's. {@code scanAllAccountEntries} is the explicit-account form built for
     * exactly this.
     */
    public List<RegionalSecret> listAllSecrets() {
        List<RegionalSecret> all = new ArrayList<>();
        if (store instanceof AccountAwareStorageBackend<Secret> aware) {
            for (AccountAwareStorageBackend.AccountEntry<Secret> entry
                    : aware.scanAllAccountEntries(k -> k.contains("::"))) {
                String keyRegion = entry.key().substring(0, entry.key().indexOf("::"));
                all.add(new RegionalSecret(keyRegion, entry.value()));
            }
            return all;
        }
        for (String key : store.keys()) {
            int separator = key.indexOf("::");
            if (separator < 0) {
                continue;
            }
            String keyRegion = key.substring(0, separator);
            store.get(key).ifPresent(secret -> all.add(new RegionalSecret(keyRegion, secret)));
        }
        return all;
    }

    public boolean supportsManagedRotation(String secretArn, String region) {
        return managedSecretRotators.stream().anyMatch(rotator -> rotator.supports(secretArn, region));
    }

    /** A replication target: the region to copy into, and optionally the KMS key to record. */
    public record ReplicaRegion(String region, String kmsKeyId) {
    }

    /**
     * Copies the secret into each target region and records the outcome per region.
     *
     * <p>Real AWS replicates asynchronously and reports {@code InProgress} first; floci copies
     * synchronously, so a region is {@code InSync} by the time this returns. A region whose name
     * is already taken comes back {@code Failed} rather than throwing, because AWS reports
     * per-region outcomes and the other regions in the same call still succeed.
     */
    public Secret replicateSecretToRegions(String secretId, List<ReplicaRegion> targets,
                                           boolean forceOverwrite, String region) {
        return replicateSecretToRegions(secretId, targets, forceOverwrite, region, SecretKeyAccess.UNCHECKED);
    }

    /**
     * As {@link #replicateSecretToRegions(String, List, boolean, String)}, a Region whose copy {@code access} does not
     * permit coming back {@code Failed}.
     */
    Secret replicateSecretToRegions(String secretId, List<ReplicaRegion> targets, boolean forceOverwrite,
                                    String region, SecretKeyAccess access) {
        if (targets == null || targets.isEmpty()) {
            throw new AwsException("InvalidParameterException",
                    "AddReplicaRegions must contain at least one Region.", 400);
        }

        Secret resolved = resolveSecret(secretId, region);
        synchronized (lockFor(resolved.getArn())) {
            Secret primary = resolveSecret(resolved.getArn(), region);
            throwIfManagedRelease(primary.getArn());
            throwIfPendingDeletion(primary);
            throwIfReplica(primary);
            requireReplicaRegions(targets, region);
            List<Secret.ReplicaStatus> statuses = primary.getReplicationStatus() != null
                    ? new ArrayList<>(primary.getReplicationStatus()) : new ArrayList<>();

            for (ReplicaRegion target : targets) {
                Secret.ReplicaStatus replicated = replicateInto(primary, target, forceOverwrite, region, access);
                // One refused changes nothing in a Region that already holds a replica: it keeps its key, and new
                // values keep reaching it.
                if (STATUS_FAILED.equals(replicated.status()) && statuses.stream().anyMatch(held ->
                        held.region().equals(target.region()) && STATUS_IN_SYNC.equals(held.status()))) {
                    continue;
                }
                statuses.removeIf(s -> s.region().equals(target.region()));
                statuses.add(replicated);
            }

            primary.setReplicationStatus(statuses);
            primary.setLastChangedDate(clock.instant());
            putSecret(region, primary);
            return primary;
        }
    }

    /** Refuses to replicate a secret of {@code region} to that Region, or to one AWS has not. */
    static void requireReplicaRegions(List<ReplicaRegion> targets, String region) {
        for (ReplicaRegion target : targets) {
            if (target.region() == null || !isReplicaRegion(target.region(), region)) {
                throw invalidReplicaRegion();
            }
        }
    }

    private static boolean isReplicaRegion(String target, String region) {
        return !target.equals(region) && AwsRegions.isRegionId(target);
    }

    private static AwsException invalidReplicaRegion() {
        return new AwsException("InvalidParameterException", "Invalid replica region.", 400);
    }

    /** Writes one replica, or reports why it could not be written. */
    private Secret.ReplicaStatus replicateInto(Secret primary, ReplicaRegion target,
                                               boolean forceOverwrite, String primaryRegionName,
                                               SecretKeyAccess access) {
        String replicaKey = regionKey(target.region(), primary.getName());
        Secret existing = store.get(replicaKey).orElse(null);
        // An unrelated secret already holding the name is only replaced when the caller asks;
        // overwriting it silently would destroy a secret this call never mentioned.
        if (existing != null && !existing.isReplica() && !forceOverwrite) {
            return new Secret.ReplicaStatus(target.region(), target.kmsKeyId(), STATUS_FAILED,
                    "A secret with this name already exists in this region.", null);
        }
        String key = encryptionKey(target.kmsKeyId(), replicaArn(primary.getArn(), target.region()));
        String keyRefusal = replicaKeyRefusal(primary, target, key, access);
        if (keyRefusal != null) {
            return new Secret.ReplicaStatus(target.region(), target.kmsKeyId(), STATUS_FAILED, keyRefusal, null);
        }

        putSecret(target.region(), buildReplica(primary, target, primaryRegionName, key, Map.of()));
        LOG.infov("Replicated secret {0} to region {1}", primary.getName(), target.region());
        return new Secret.ReplicaStatus(target.region(), target.kmsKeyId(), STATUS_IN_SYNC,
                "Replication succeeded", null);
    }

    /**
     * Why {@code primary}'s values can't be decrypted and encrypted again with {@code to} for the replica in
     * {@code target}, in KMS's words for {@code to} and else in those of the user guide's "Troubleshoot AWS Secrets
     * Manager replication"; null when they can. "Secrets Manager first decrypts the secret before re-encrypting with
     * the new KMS key in the replica Region", every version of it: a custom labelled one still encrypted with a
     * disabled or deleted key fails the replication too.
     */
    private String replicaKeyRefusal(Secret primary, ReplicaRegion target, String to, SecretKeyAccess access) {
        String arn = replicaArn(primary.getArn(), target.region());
        List<SecretVersion> copied = primary.getVersions() == null ? List.of()
                : primary.getVersions().values().stream().filter(SecretsManagerService::holdsValue).toList();
        Optional<AwsException> refusal = keyRefusal(to, arn);
        if (refusal.isPresent()) {
            return "Replication failed: " + encryptionFailure(refusal.get()).getMessage();
        }
        if (!copied.stream().allMatch(version -> decryptable(primary, version))) {
            return "The KMS key is disabled or not found";
        }
        return copied.stream().allMatch(version -> access.reencrypts(encrypted(primary, version), to, arn)) ? null
                : "No permissions available on the KMS key to complete the replication";
    }

    /**
     * Builds the replica copy. The ARN is the primary's with the region swapped, which is the
     * identity AWS gives a replica and what StopReplicationToReplica promises to return. Its values are encrypted with
     * {@code key}, but one of {@code held}, those the replica holds, that has not changed stays under the key it is.
     */
    private Secret buildReplica(Secret primary, ReplicaRegion target, String primaryRegionName, String key,
                                Map<String, SecretVersion> held) {
        Secret replica = new Secret();
        replica.setName(primary.getName());
        replica.setArn(replicaArn(primary.getArn(), target.region()));
        replica.setDescription(primary.getDescription());
        // ReplicaRegionType's KmsKeyId: "If you don't include this field, Secrets Manager uses aws/secretsmanager."
        replica.setKmsKeyId(target.kmsKeyId());
        replica.setCreatedDate(primary.getCreatedDate());
        replica.setLastChangedDate(primary.getLastChangedDate());
        replica.setLastRotatedDate(primary.getLastRotatedDate());
        replica.setRotationEnabled(primary.isRotationEnabled());
        replica.setRotationConfigured(primary.isRotationConfigured());
        replica.setRotationLambdaArn(primary.getRotationLambdaArn());
        replica.setRotationRules(primary.getRotationRules());
        replica.setNextRotationDate(primary.getNextRotationDate());
        replica.setOwningService(primary.getOwningService());
        replica.setType(primary.getType());
        replica.setTags(primary.getTags() != null ? new ArrayList<>(primary.getTags()) : null);
        replica.setCurrentVersionId(primary.getCurrentVersionId());
        replica.setPrimaryRegion(primaryRegionName);

        Map<String, SecretVersion> versions = new HashMap<>();
        if (primary.getVersions() != null) {
            primary.getVersions().forEach((id, version) -> versions.put(id, copyVersion(version, key, held.get(id))));
        }
        replica.setVersions(versions);
        return replica;
    }

    static SecretVersion copyVersion(SecretVersion source, String kmsKey, SecretVersion held) {
        SecretVersion copy = new SecretVersion();
        copy.setVersionId(source.getVersionId());
        copy.setSecretString(source.getSecretString());
        copy.setSecretBinary(source.getSecretBinary());
        copy.setCreatedDate(source.getCreatedDate());
        copy.setVersionStages(source.getVersionStages() != null
                ? new ArrayList<>(source.getVersionStages()) : null);
        if (held != null && Objects.equals(held.getSecretString(), source.getSecretString())
                && Objects.equals(held.getSecretBinary(), source.getSecretBinary())) {
            copy.setKmsKey(held.getKmsKey());
            copy.setPreviousKmsKey(held.getPreviousKmsKey());
        } else if (holdsValue(source)) {
            copy.setKmsKey(kmsKey);
        }
        return copy;
    }

    /** The primary ARN with only the region replaced, preserving the random name suffix. */
    private String replicaArn(String primaryArn, String replicaRegion) {
        AwsArnUtils.Arn parsed = parseOrNull(primaryArn);
        if (parsed == null) {
            return primaryArn;
        }
        return regionResolver.buildArn("secretsmanager", replicaRegion, parsed.resource());
    }

    /** Deletes the named replicas outright, as AWS does, and drops them from the primary. */
    public Secret removeRegionsFromReplication(String secretId, List<String> regionsToRemove, String region) {
        if (regionsToRemove == null || regionsToRemove.isEmpty()) {
            throw new AwsException("InvalidParameterException",
                    "RemoveReplicaRegions must contain at least one Region.", 400);
        }

        Secret resolved = resolveSecret(secretId, region);
        synchronized (lockFor(resolved.getArn())) {
            Secret primary = resolveSecret(resolved.getArn(), region);
            throwIfManagedRelease(primary.getArn());
            throwIfReplica(primary);
            List<Secret.ReplicaStatus> statuses = primary.getReplicationStatus() != null
                    ? new ArrayList<>(primary.getReplicationStatus()) : new ArrayList<>();

            // A replica that is held can be removed, also from a Region that would not be taken today.
            if (!regionsToRemove.stream().allMatch(target -> isReplicaRegion(target, region)
                    || statuses.stream().anyMatch(held -> held.region().equals(target)))) {
                throw invalidReplicaRegion();
            }
            for (String target : regionsToRemove) {
                Secret replica = store.get(regionKey(target, primary.getName())).orElse(null);
                // Only a replica of THIS secret is removed; an unrelated secret that happens to
                // share the name in that region is left alone.
                if (replica != null && region.equals(replica.getPrimaryRegion())) {
                    store.delete(regionKey(target, primary.getName()));
                    LOG.infov("Removed replica of {0} from region {1}", primary.getName(), target);
                }
                statuses.removeIf(s -> s.region().equals(target));
            }

            primary.setReplicationStatus(statuses);
            primary.setLastChangedDate(clock.instant());
            putSecret(region, primary);
            return primary;
        }
    }

    /**
     * Promotes the replica in {@code region} to a standalone primary, which is why this must be
     * called in the replica's own region rather than the primary's.
     */
    public Secret stopReplicationToReplica(String secretId, String region) {
        Secret replica = resolveSecret(secretId, region);
        if (replica.getCrossAccountPrimary() != null) {
            return crossAccount.stop(replica);
        }
        if (!replica.isReplica()) {
            throw notAReplica(replica);
        }

        String primaryRegionName = replica.getPrimaryRegion();
        Secret primary = store.get(regionKey(primaryRegionName, replica.getName())).orElse(null);

        // The primary's monitor, not the replica's: persist() writes a primary's replica slots
        // while holding only the primary's lock, so guarding the promotion with the replica's own
        // ARN would leave the two paths writing the same slot under different monitors. Both
        // halves of the promotion run inside one critical section for the same reason: a sync
        // landing between them would write the replica back over the copy just promoted.
        synchronized (lockFor(primary != null ? primary.getArn() : replica.getArn())) {
            // A removal or promotion may have completed while this call waited. Never write the
            // pre-lock objects back over a deletion or over a newly independent secret.
            replica = resolveSecret(replica.getArn(), region);
            if (!replica.isReplica() || !primaryRegionName.equals(replica.getPrimaryRegion())) {
                throw notAReplica(replica);
            }
            if (primary != null) {
                primary = resolveSecret(primary.getArn(), primaryRegionName);
                throwIfManagedRelease(primary.getArn());
            }
            throwIfManagedRelease(replica.getArn());
            replica.setPrimaryRegion(null);
            replica.setLastChangedDate(clock.instant());
            putSecret(region, replica);

            // Detach from the old primary too, so it stops syncing over the promoted copy and can
            // itself be deleted once no replicas remain.
            if (primary != null && primary.getReplicationStatus() != null) {
                List<Secret.ReplicaStatus> statuses = new ArrayList<>(primary.getReplicationStatus());
                statuses.removeIf(s -> s.region().equals(region));
                primary.setReplicationStatus(statuses);
                putSecret(primaryRegionName, primary);
            }
        }

        LOG.infov("Promoted replica of {0} in region {1} to a standalone secret",
                replica.getName(), region);
        return replica;
    }

    private static AwsException notAReplica(Secret secret) {
        boolean primary = secret.getReplicationStatus() != null && !secret.getReplicationStatus().isEmpty();
        return new AwsException("InvalidParameterException", primary
                ? "Operation not permitted on a primary secret. Call must be made in replica secret's region."
                : "Operation not permitted on a primary/standalone secret.", 400);
    }

    /** Associates a replica in another account with a primary of the caller's, and copies the secret to it. */
    Secret associateCrossAccountReplica(CrossAccountReplicator.Association asked, String region) {
        return crossAccount.associate(asked, currentAccountId(), region);
    }

    /** Ends the replication of a primary to its replica in another account, from the primary's side. */
    Secret disassociateCrossAccountReplica(String secretId, String replicaArn, String region) {
        return crossAccount.disassociate(secretId, replicaArn, region);
    }

    /**
     * Writes the secret to its Region and to each in-sync replica, undoing the change it made if a write is refused:
     * the secret is given its old value back and written again, so the primary and every replica that had taken the
     * new value hold the old one, and the failure is rethrown, with the second failure added to it if the store refuses
     * that too. The caller holds the secret's lock.
     */
    private void persistOrUndo(Secret updated, String updatedRegion, Runnable undo) {
        persistOrUndo(updated, updatedRegion, undo, this::persist);
    }

    /** As {@link #persistOrUndo(Secret, String, Runnable)}, for a change a replica in another account does not take. */
    private void persistToRegionsOrUndo(Secret updated, String updatedRegion, Runnable undo) {
        persistOrUndo(updated, updatedRegion, undo, this::persistToRegions);
    }

    private void persistOrUndo(Secret updated, String updatedRegion, Runnable undo,
                               BiConsumer<Secret, String> write) {
        try {
            write.accept(updated, updatedRegion);
        } catch (RuntimeException failure) {
            undo.run();
            try {
                write.accept(updated, updatedRegion);
            } catch (RuntimeException restoreFailure) {
                failure.addSuppressed(restoreFailure);
            }
            throw failure;
        }
    }

    /**
     * Persists a primary and pushes the change out to its replicas, in its own Region and in other accounts, so a
     * replica never serves a value the primary has moved past.
     */
    private void persist(Secret updated, String updatedRegion) {
        persistToRegions(updated, updatedRegion);
        crossAccount.propagate(updated);
    }

    /** As {@link #persist}, for a change a cross-account replica does not take: its tags and policy are its own. */
    private void persistToRegions(Secret updated, String updatedRegion) {
        putSecret(updatedRegion, updated);

        List<Secret.ReplicaStatus> statuses = updated.getReplicationStatus();
        if (statuses == null || statuses.isEmpty() || updated.isReplica()) {
            return;
        }
        for (Secret.ReplicaStatus status : statuses) {
            if (!STATUS_IN_SYNC.equals(status.status())) {
                continue;
            }
            String arn = replicaArn(updated.getArn(), status.region());
            Map<String, SecretVersion> held = stored(AwsArnUtils.parse(updated.getArn()).accountId(),
                    regionKey(status.region(), updated.getName()))
                    .filter(Secret::isReplica).map(Secret::getVersions).orElse(Map.of());
            putSecret(status.region(), buildReplica(updated, new ReplicaRegion(status.region(), status.kmsKeyId()),
                    updatedRegion, encryptionKey(status.kmsKeyId(), arn), held));
        }
    }

    /**
     * Writes a secret under the account its own ARN names rather than the ambient one.
     *
     * <p>In a request these are the same account, so this changes nothing there. On a background
     * thread they are not: the ambient account falls back to the default, so a plain
     * {@code store.put} would write a foreign account's secret into the default account's
     * namespace - a phantom copy, and the real secret left unrotated.
     */
    void putSecret(String region, Secret secret) {
        String key = regionKey(region, secret.getName());
        AwsArnUtils.Arn arn = parseOrNull(secret.getArn());
        if (arn != null && store instanceof AccountAwareStorageBackend<Secret> aware) {
            aware.putForAccount(arn.accountId(), key, secret);
        } else {
            store.put(key, secret);
        }
    }

    /** Refuses to replicate a secret to another account that is itself a replica, or on its way out. */
    void throwIfNotReplicable(Secret secret) {
        throwIfManagedRelease(secret.getArn());
        throwIfPendingDeletion(secret);
        throwIfReplica(secret);
    }

    /** Refuses a change a replica takes from its primary only, whichever Region or account that is in. */
    private static void throwIfReplica(Secret secret) {
        throwIfRegionReplica(secret);
        if (secret.getCrossAccountPrimary() != null) {
            throw new AwsException("InvalidRequestException",
                    "You can't perform this operation on a cross-account replica secret. Make the change in the "
                            + "primary secret, or call StopReplicationToReplica first.", 400);
        }
    }

    /** A replica is read-only; AWS directs the caller to the primary's region instead. */
    private static void throwIfRegionReplica(Secret secret) {
        if (secret.isReplica()) {
            throw new AwsException("InvalidParameterException",
                    "Operation not permitted on a replica secret. Call must be made in primary secret's region.", 400);
        }
    }

    /** Restores the exact service-owned secret, including its ARN and version labels, during rollback. */
    public void restoreManagedSecret(Secret snapshot, String region) {
        if (snapshot.getOwningService() == null) {
            throw new IllegalArgumentException("A managed secret snapshot must have an owning service");
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(snapshot.getArn());
        synchronized (lockFor(snapshot.getArn())) {
            synchronized (nameLockFor(arn.accountId(), region, snapshot.getName())) {
                throwIfManagedRelease(snapshot.getArn());
                String currentArn = findArnByName(arn.accountId(), snapshot.getName(), region).orElse(null);
                if (currentArn != null && !snapshot.getArn().equals(currentArn)) {
                    throw new AwsException("ResourceExistsException",
                            "Cannot restore managed secret " + snapshot.getArn()
                                    + " because another secret already uses the name " + snapshot.getName() + ".", 400);
                }
                persist(snapshot, region);
            }
        }
    }

    /** Takes a scheduled deletion back; a secret with none stays as it is, which AWS answers the same. */
    public Secret restoreSecret(String secretId, String region) {
        Secret resolved = resolveSecret(secretId, region);
        synchronized (lockFor(resolved.getArn())) {
            Secret secret = resolveSecret(resolved.getArn(), region);
            throwIfReplica(secret);
            if (secret.getDeletedDate() != null) {
                secret.setDeletedDate(null);
                secret.setDeletionRequestedDate(null);
                store.put(regionKey(region, secret.getName()), secret);
                LOG.infov("Restored secret: {0}", secret.getName());
            }
            return secret;
        }
    }

    /**
     * Rotation started by Floci itself, such as the scheduled sweep, with no caller to authorize.
     */
    public Secret rotateSecret(String secretId, String clientRequestToken, String rotationLambdaArn, Secret.RotationRules rotationRules,
                               boolean rotateImmediately, String region) {
        return rotateSecret(secretId, clientRequestToken, rotationLambdaArn, rotationRules, rotateImmediately, region,
                functionArn -> { });
    }

    /**
     * @param authorizeInvoke called with the full ARN of the rotation function this call will
     *                        invoke, before the function is looked up or the secret changed, so the
     *                        caller can be refused {@code lambda:InvokeFunction} on exactly that
     *                        function
     */
    public Secret rotateSecret(String secretId, String clientRequestToken, String rotationLambdaArn, Secret.RotationRules rotationRules,
                               boolean rotateImmediately, String region, Consumer<String> authorizeInvoke) {
        return startRotation(secretId, clientRequestToken, rotationLambdaArn, rotationRules, rotateImmediately, region,
                authorizeInvoke).secret();
    }

    /**
     * A secret whose rotation was turned on, and the version the rotation makes, or goes on with; the current one of a
     * secret another service owns where that service makes none now.
     */
    record StartedRotation(Secret secret, String versionId) {
    }

    /**
     * As {@link #rotateSecret}, which also tells the version. A rotation that failed on the way leaves its version
     * AWSPENDING, and no other can start beside it: the request that repeats its token, and any once rotation was
     * turned off, runs all its steps again under its own token.
     */
    StartedRotation startRotation(String secretId, String clientRequestToken, String rotationLambdaArn,
                                  Secret.RotationRules rotationRules, boolean rotateImmediately, String region,
                                  Consumer<String> authorizeInvoke) {
        Secret secret = resolveSecret(secretId, region);
        throwIfPendingDeletion(secret);
        throwIfReplica(secret);

        requireTokenLength(clientRequestToken);

        if (rotationRules != null && rotationRules.automaticallyAfterDays() != null && rotationRules.scheduleExpression() != null) {
            throw new AwsException("InvalidParameterException",
                    "You cannot specify both rotation frequency and schedule expression together.", 400);
        }
        validateRotationRules(rotationRules);

        // A service-managed secret is rotated by its owning service, so it has no rotation Lambda:
        // AWS rejects one here, and does not require one to enable rotation.
        String secretArn = secret.getArn();
        boolean serviceManaged = secret.getOwningService() != null;
        ManagedSecretRotator managedRotator = serviceManaged ? managedSecretRotators.stream()
                .filter(candidate -> candidate.supports(secretArn, region))
                .findFirst()
                .orElse(null) : null;
        if (serviceManaged && rotationLambdaArn != null) {
            throw new AwsException("InvalidRequestException",
                    "Rotation Lambda ARN is not supported for a service-managed secret.", 400);
        }

        String finalLambdaArn = rotationLambdaArn != null ? rotationLambdaArn : secret.getRotationLambdaArn();
        if (!serviceManaged && finalLambdaArn == null) {
            throw new AwsException("InvalidRequestException",
                    "No Lambda rotation function ARN is associated with this secret.", 400);
        }

        // One full ARN for the permission check, the lookup and the invoke, so all three reach the same
        // function: a name or partial ARN would otherwise be invoked in whatever account the rotation
        // thread resolves, which is not necessarily the one that was checked.
        String functionArn = serviceManaged ? null : rotationFunctionArn(finalLambdaArn, secret, region);
        if (!serviceManaged) {
            authorizeInvoke.accept(functionArn);
        }

        // A function that cannot be found, or whose policy does not let Secrets Manager invoke it, is reported
        // the way AWS reports it, AccessDeniedException with HTTP 400; any other reference Lambda refuses is
        // an invalid RotationLambdaARN. Either way the secret is left as it was. The function is looked up
        // where the rotation will invoke it: in the ARN's account, and as the version or alias the ARN names.
        if (!serviceManaged && rotationFunctions != null) {
            try {
                rotationFunctions.requireInvocable(functionArn, secretArn);
            } catch (AwsException e) {
                if (e.getHttpStatus() == 400 && !"AccessDeniedException".equals(e.getErrorCode())) {
                    throw invalidRotationFunction(e.getMessage());
                }
                throw e;
            }
        }

        String managedToken = serviceManaged && rotateImmediately
                ? clientRequestToken != null && !clientRequestToken.isEmpty()
                ? clientRequestToken : UUID.randomUUID().toString() : null;

        if (managedToken != null && managedRotator != null) {
            synchronized (lockFor(secret.getArn())) {
                Secret latest = resolveSecret(secret.getArn(), region);
                SecretVersion existing = latest.getVersions() == null ? null : latest.getVersions().get(managedToken);
                if (existing != null && !managedToken.equals(incompleteRotation(latest))) {
                    return new StartedRotation(latest, managedToken);
                }
                String activeToken = managedRotationTokens.get(secret.getArn());
                if (activeToken != null) {
                    if (activeToken.equals(managedToken)) {
                        return new StartedRotation(latest, managedToken);
                    }
                    throw previousRotationIncomplete();
                }
                throwIfManagedRelease(secret.getArn());
                managedRotationTokens.put(secret.getArn(), managedToken);
            }
        }

        boolean managedReservationAcquired = false;
        boolean rotationPrepared = false;
        String token = managedToken != null ? managedToken : clientRequestToken != null && !clientRequestToken.isEmpty()
                ? clientRequestToken : UUID.randomUUID().toString();
        boolean resumed = false;
        boolean running = false;
        try {
            if (managedToken != null && managedRotator != null) {
                managedRotator.reserve(secret.getArn(), region);
                managedReservationAcquired = true;
            }
            synchronized (lockFor(secret.getArn())) {
                if (managedToken != null && managedRotator != null) {
                    secret = resolveSecret(secret.getArn(), region);
                    if (secret.getVersions() != null && secret.getVersions().containsKey(managedToken)
                            && !managedToken.equals(incompleteRotation(secret))) {
                        return new StartedRotation(secret, managedToken);
                    }
                    managedReleases.add(secret.getArn());
                }
                String incomplete = incompleteRotation(secret);
                if (incomplete != null) {
                    boolean cancelled = secret.isRotationConfigured() && !secret.isRotationEnabled();
                    if (serviceManaged && (managedRotator == null || !incomplete.equals(managedToken))
                            || !rotateImmediately || !cancelled && !incomplete.equals(token)
                            || incomplete.equals(rotationTests.get(secretArn))) {
                        throw previousRotationIncomplete();
                    }
                    token = incomplete;
                    resumed = true;
                }
                String runningToken = rotateImmediately ? runningRotations.get(secretArn) : null;
                running = token.equals(runningToken);
                if (runningToken != null && !running && !isCurrent(secret, runningToken)) {
                    throw previousRotationIncomplete();
                }

                if (rotationLambdaArn != null) {
                    secret.setRotationLambdaArn(rotationLambdaArn);
                }
                if (rotationRules != null) {
                    secret.setRotationRules(rotationRules);
                }
                secret.setRotationEnabled(true);
                secret.setLastChangedDate(clock.instant());
                // Scheduled from now rather than from the rotation's completion on purpose: the
                // rotation itself runs asynchronously and may fail, and a schedule that only advanced
                // on success would leave the background sweep retrying it on every tick forever.
                secret.setNextRotationDate(computeNextRotationDate(secret.getRotationRules(), clock.instant()));
                persist(secret, region);
                // The rotation that runs already may have ended by now, and it alone takes its entry away.
                if (!serviceManaged && !running) {
                    (rotateImmediately ? runningRotations : rotationTests).put(secretArn, token);
                }
                rotationPrepared = true;
            }
        } finally {
            if (!rotationPrepared) {
                if (managedToken != null && managedRotator != null) {
                    clearManagedRotation(secret.getArn(), managedToken);
                }
                if (managedReservationAcquired) {
                    managedRotator.release(secret.getArn(), region);
                }
            }
        }

        if (serviceManaged) {
            if (managedRotator == null || !rotateImmediately) {
                LOG.infov("Enabled service-managed rotation for secret: {0}", secret.getName());
                return new StartedRotation(secret, secret.getCurrentVersionId() != null
                        ? secret.getCurrentVersionId() : token);
            }
            String arn = secret.getArn();
            try {
                rotationExecutor.submit(() -> executeManagedRotation(arn, managedToken, region, managedRotator));
            } catch (RuntimeException e) {
                clearManagedRotation(arn, managedToken);
                managedRotator.release(arn, region);
                throw e;
            }
            LOG.infov("Started service-managed rotation for secret: {0}", secret.getName());
            return new StartedRotation(secret, token);
        }
        if (running) {
            return new StartedRotation(secret, token);
        }

        String arn = secret.getArn();
        String finalToken = token;
        boolean allSteps = resumed;
        boolean isExistingVersion = secret.getVersions() != null && secret.getVersions().containsKey(finalToken);

        try {
            rotationExecutor.submit(() -> {
                try {
                    executeRotationLifecycle(arn, finalToken, functionArn, rotateImmediately, isExistingVersion, allSteps,
                            region);
                } catch (Exception e) {
                    LOG.errorv(e, "Rotation lifecycle failed for secret {0}", arn);
                } finally {
                    endRotation(arn, finalToken, rotateImmediately);
                }
            });
        } catch (RuntimeException e) {
            endRotation(arn, finalToken, rotateImmediately);
            throw e;
        }

        LOG.infov("Started background rotation for secret: {0}", secret.getName());
        return new StartedRotation(secret, token);
    }

    private void endRotation(String secretArn, String token, boolean rotatedImmediately) {
        (rotatedImmediately ? runningRotations : rotationTests).remove(secretArn, token);
    }

    /** Test seam: whether a rotation of the secret is still being run. */
    boolean isRotating(String secretArn) {
        return runningRotations.containsKey(secretArn);
    }

    /** The version an earlier rotation of {@code secret} left AWSPENDING, null when there is none but the current one. */
    static String incompleteRotation(Secret secret) {
        SecretVersion pending = findVersionByStage(secret, "AWSPENDING");
        return pending == null || isCurrent(secret, pending.getVersionId()) ? null : pending.getVersionId();
    }

    private static boolean isCurrent(Secret secret, String versionId) {
        SecretVersion current = findVersionByStage(secret, AWSCURRENT);
        return current != null && versionId.equals(current.getVersionId());
    }

    private static AwsException previousRotationIncomplete() {
        return new AwsException("InvalidRequestException",
                "A previous rotation isn't complete. That rotation will be reattempted.", 400);
    }

    private void executeManagedRotation(String secretArn, String token, String region,
                                        ManagedSecretRotator rotator) {
        try {
            runManagedRotation(secretArn, token, region, rotation -> rotator.rotate(secretArn, region, rotation));
        } catch (Exception e) {
            LOG.errorv(e, "Managed rotation failed for secret {0}", secretArn);
        } finally {
            clearManagedRotation(secretArn, token);
            rotator.release(secretArn, region);
        }
    }

    /**
     * Has {@code rotate} give the backend the value of the new version {@code token}, which is AWSCURRENT then. Where
     * it fails the version goes, unless the backend may have the value: it stays AWSPENDING then.
     */
    private void runManagedRotation(String secretArn, String token, String region,
                                    Consumer<ManagedSecretRotator.Rotation> rotate) {
        AtomicReference<String> pendingValue = new AtomicReference<>();
        AtomicBoolean keepsPending = new AtomicBoolean();
        try {
            AtomicInteger committed = new AtomicInteger();
            String staged = stagedValue(secretArn, token, region);
            // An earlier try may have given the backend this value, so it stays until a rotation is complete.
            pendingValue.set(staged);
            keepsPending.set(staged != null);
            rotate.accept(new ManagedSecretRotator.Rotation() {
                @Override
                public String staged() {
                    return staged;
                }

                @Override
                public void stage(String value) {
                    synchronized (lockFor(secretArn)) {
                        Secret current = resolveSecret(secretArn, region);
                        putPendingManagedVersion(current, token, value);
                        persist(current, region);
                    }
                    pendingValue.set(value);
                }

                @Override
                public void commit(Supplier<String> changeBackend, Runnable rollbackBackend) {
                    try {
                        String newValue = changeBackend.get();
                        pendingValue.set(newValue);
                        synchronized (lockFor(secretArn)) {
                            Secret current = resolveSecret(secretArn, region);
                            putManagedRotationVersion(current, token, current.getCurrentVersionId(), newValue,
                                    encryptionKey(current));
                            current.setLastRotatedDate(clock.instant());
                            current.setLastChangedDate(clock.instant());
                            persist(current, region);
                        }
                        committed.set(1);
                    } catch (RuntimeException e) {
                        try {
                            rollbackBackend.run();
                        } catch (RuntimeException rollbackError) {
                            rollbackError.addSuppressed(e);
                            keepsPending.set(true);
                            throw rollbackError;
                        }
                        throw e;
                    }
                }
            });
            if (committed.get() == 0) {
                throw new IllegalStateException("The managed secret rotator did not commit a new value");
            }
        } catch (RuntimeException e) {
            try {
                endFailedRotation(secretArn, token, region, keepsPending.get() ? pendingValue.get() : null);
            } catch (RuntimeException unsaved) {
                e.addSuppressed(unsaved);
            }
            throw e;
        }
    }

    /**
     * Takes the version {@code token} back, or for a {@code keptValue} the backend may have keeps it as AWSPENDING, so
     * that the new credential isn't lost. AWSCURRENT stays as it is.
     */
    private void endFailedRotation(String secretArn, String token, String region, String keptValue) {
        synchronized (lockFor(secretArn)) {
            Secret current = resolveSecret(secretArn, region);
            if (keptValue != null) {
                putPendingManagedVersion(current, token, keptValue);
                persist(current, region);
            } else if (current.getVersions() != null && current.getVersions().remove(token) != null) {
                persist(current, region);
            }
        }
    }

    /** The value version {@code token} has as AWSPENDING, null where the rotation of that name is a new one. */
    private String stagedValue(String secretArn, String token, String region) {
        synchronized (lockFor(secretArn)) {
            Secret secret = resolveSecret(secretArn, region);
            return token.equals(incompleteRotation(secret)) ? secret.getVersions().get(token).getSecretString() : null;
        }
    }

    private void putPendingManagedVersion(Secret secret, String token, String value) {
        if (secret.getVersions() == null) {
            secret.setVersions(new HashMap<>());
        }
        SecretVersion pending = secret.getVersions().get(token);
        if (pending == null) {
            pending = new SecretVersion();
            pending.setVersionId(token);
            pending.setVersionStages(List.of("AWSPENDING"));
            pending.setCreatedDate(clock.instant());
            secret.getVersions().put(token, pending);
        }
        pending.setSecretString(value);
        pending.setKmsKey(encryptionKey(secret));
    }

    private void clearManagedRotation(String secretArn, String token) {
        synchronized (lockFor(secretArn)) {
            if (managedRotationTokens.remove(secretArn, token)) {
                managedReleases.remove(secretArn);
            }
        }
    }

    private void putManagedRotationVersion(Secret secret, String token, String previousVersionId,
                                           String secretString, String key) {
        if (secret.getVersions() == null) {
            secret.setVersions(new HashMap<>());
        }
        // The backend has the new value now, so none that an incomplete rotation left is pending any more.
        for (SecretVersion version : secret.getVersions().values()) {
            if (version.getVersionStages().contains(AWSPREVIOUS)
                    || version.getVersionStages().contains("AWSPENDING")) {
                List<String> stages = new ArrayList<>(version.getVersionStages());
                stages.removeAll(List.of(AWSPREVIOUS, "AWSPENDING"));
                version.setVersionStages(stages);
            }
        }
        if (previousVersionId != null) {
            SecretVersion previous = secret.getVersions().get(previousVersionId);
            if (previous != null) {
                List<String> stages = new ArrayList<>(previous.getVersionStages());
                stages.remove(AWSCURRENT);
                if (!stages.contains(AWSPREVIOUS)) {
                    stages.add(AWSPREVIOUS);
                }
                previous.setVersionStages(stages);
            }
        }
        SecretVersion rotated = new SecretVersion();
        rotated.setVersionId(token);
        rotated.setSecretString(secretString);
        rotated.setVersionStages(List.of(AWSCURRENT));
        rotated.setCreatedDate(clock.instant());
        rotated.setKmsKey(key);
        secret.getVersions().put(token, rotated);
        secret.setCurrentVersionId(token);
    }

    /**
     * The full ARN of the rotation function {@code reference} names, in the secret's partition and
     * account unless the reference names its own. A reference Lambda cannot read is refused as Secrets
     * Manager refuses it ({@link #invalidRotationFunctionArn}).
     */
    private static String rotationFunctionArn(String reference, Secret secret, String region) {
        AwsArnUtils.Arn secretArn = AwsArnUtils.parse(secret.getArn());
        String functionArn;
        try {
            functionArn = LambdaArnUtils.functionArn(reference, secretArn.partition(), region, secretArn.accountId());
        } catch (AwsException e) {
            throw invalidRotationFunctionArn(region);
        }
        // Lambda refuses a function ARN from another Region; refusing it here keeps it with the other
        // bad references, ahead of the caller check.
        String functionRegion = AwsArnUtils.parse(functionArn).region();
        if (!region.equals(functionRegion)) {
            throw invalidRotationFunction(
                    "Region '" + functionRegion + "' in ARN does not match request region '" + region + "'");
        }
        return functionArn;
    }

    /** AWS's refusal of a {@code RotationLambdaARN} that is no ARN of a function. */
    static AwsException invalidRotationFunctionArn(String region) {
        return new AwsException("InvalidRequestException",
                "Invalid rotation Lambda ARN. Ensure the ARN matches format "
                        + AwsArnUtils.Arn.of("lambda", region, "<account>",
                                LambdaResourceType.FUNCTION.prefix() + "<functionName>") + ".", 400);
    }

    /**
     * RotateSecret's own error for a function reference Lambda refuses, keeping Lambda's reason: the
     * operation declares {@code InvalidParameterException} and none of Lambda's codes.
     */
    private static AwsException invalidRotationFunction(String reason) {
        return new AwsException("InvalidParameterException",
                "RotationLambdaARN is not a valid Lambda function reference: " + reason, 400);
    }

    /**
     * The outcome of {@link #cancelRotateSecret}: the secret with rotation turned off, plus the id
     * of the version a cancelled rotation left behind, or {@code null} when no rotation was in
     * flight.
     */
    public record CancelRotationResult(Secret secret, String pendingVersionId) {
    }

    /**
     * Turns automatic rotation off and reports the half-built version an in-flight rotation left
     * staged as AWSPENDING.
     *
     * <p>The staging labels are deliberately left alone, as AWS leaves them: rolling forward or
     * back is the caller's decision, made with UpdateSecretVersionStage. The returned version id
     * is the handle on that version, and it matters - the next {@link #rotateSecret} goes on with a
     * stale AWSPENDING that is not also AWSCURRENT rather than making a version of its own.
     *
     * <p>{@code RotationRules} and the Lambda ARN are kept so rotation can be switched back on
     * with a bare RotateSecret, which is what DescribeSecret's "previously had rotation turned on"
     * contract promises.
     */
    public CancelRotationResult cancelRotateSecret(String secretId, String region) {
        Secret secret = resolveSecret(secretId, region);
        throwIfPendingDeletion(secret);
        throwIfReplica(secret);

        synchronized (lockFor(secret.getArn())) {
            secret.setRotationEnabled(false);
            // From here on the secret reports that rotation is off, even where it was never on.
            secret.setRotationConfigured(true);
            // The schedule goes with the rotation; leaving it set would keep the background sweep
            // firing a rotation the caller just turned off.
            secret.setNextRotationDate(null);
            secret.setLastChangedDate(clock.instant());
            persist(secret, region);

            LOG.infov("Cancelled rotation for secret: {0}", secret.getName());
            // AWSPENDING sitting on the AWSCURRENT version is the signature of a rotation that
            // finished, not one that was interrupted, so there is nothing partial to report.
            return new CancelRotationResult(secret, incompleteRotation(secret));
        }
    }

    /** What {@link #rotateSecret} and {@link #cancelRotateSecret} set of a secret's rotation. */
    @RegisterForReflection
    public record RotationSettings(boolean enabled, boolean configured, String functionArn, Secret.RotationRules rules,
                                   @JsonFormat(shape = JsonFormat.Shape.STRING) Instant nextRotationDate) {

        public static RotationSettings of(Secret secret) {
            return new RotationSettings(secret.isRotationEnabled(), secret.isRotationConfigured(),
                    secret.getRotationLambdaArn(), secret.getRotationRules(), secret.getNextRotationDate());
        }
    }

    /** Puts a secret's rotation back to {@code earlier}, starting none and leaving one that runs alone. */
    public void restoreRotation(String secretId, RotationSettings earlier, String region) {
        String arn = resolveSecret(secretId, region).getArn();
        synchronized (lockFor(arn)) {
            Secret secret = resolveSecret(arn, region);
            throwIfPendingDeletion(secret);
            throwIfReplica(secret);
            secret.setRotationLambdaArn(earlier.functionArn());
            secret.setRotationRules(earlier.rules());
            secret.setRotationEnabled(earlier.enabled());
            secret.setRotationConfigured(earlier.configured());
            secret.setNextRotationDate(earlier.nextRotationDate());
            secret.setLastChangedDate(clock.instant());
            persist(secret, region);
        }
    }

    /** @param allSteps whether a rotation whose version exists runs createSecret and setSecret too, as one resumed does */
    private void executeRotationLifecycle(String secretArn, String clientRequestToken, String lambdaArn,
                                          boolean rotateImmediately, boolean isExistingVersion, boolean allSteps,
                                          String region) {
        if (!rotateImmediately) {
            // AWS tests the configuration against an AWSPENDING version it creates and then removes.
            // Without a Lambda there is no test step, so there is nothing to stage.
            boolean staged = rotationFunctions != null && !isExistingVersion
                    && stagePendingVersion(secretArn, clientRequestToken, region);
            try {
                invokeRotationLambda(secretArn, clientRequestToken, lambdaArn, "testSecret", region);
            } finally {
                if (staged) {
                    removeUntouchedPlaceholder(secretArn, clientRequestToken, region);
                }
            }

            synchronized (lockFor(secretArn)) {
                // Only this rotation's own version, or the current one a finished rotation left
                // AWSPENDING on: a version another rotation or client staged keeps its stage.
                Secret refreshed = resolveSecret(secretArn, region);
                List<SecretVersion> retirable = new ArrayList<>();
                if (refreshed.getVersions() != null && refreshed.getVersions().containsKey(clientRequestToken)) {
                    retirable.add(refreshed.getVersions().get(clientRequestToken));
                }
                SecretVersion current = findVersionByStage(refreshed, AWSCURRENT);
                if (current != null) {
                    retirable.add(current);
                }
                boolean retired = false;
                for (SecretVersion version : retirable) {
                    if (version.getVersionStages() != null && version.getVersionStages().contains("AWSPENDING")) {
                        List<String> stages = new ArrayList<>(version.getVersionStages());
                        stages.remove("AWSPENDING");
                        version.setVersionStages(stages);
                        retired = true;
                    }
                }
                if (retired) {
                    persist(refreshed, region);
                }
            }
            return;
        }

        try {
            if (allSteps || !isExistingVersion && stagePendingVersion(secretArn, clientRequestToken, region)) {
                invokeRotationLambda(secretArn, clientRequestToken, lambdaArn, "createSecret", region);
                invokeRotationLambda(secretArn, clientRequestToken, lambdaArn, "setSecret", region);
            }
            invokeRotationLambda(secretArn, clientRequestToken, lambdaArn, "testSecret", region);
            invokeRotationLambda(secretArn, clientRequestToken, lambdaArn, "finishSecret", region);

            synchronized (lockFor(secretArn)) {
                Secret refreshed = resolveSecret(secretArn, region);
                refreshed.setLastRotatedDate(clock.instant());
                persist(refreshed, region);
            }
        } catch (Exception e) {
            LOG.errorv(e, "Error during rotation steps for secret {0}", secretArn);
            throw e;
        }
    }

    /**
     * Adds an empty AWSPENDING version under the rotation token, unless a version with that id
     * already exists. Returns whether it added one.
     */
    private boolean stagePendingVersion(String secretArn, String clientRequestToken, String region) {
        synchronized (lockFor(secretArn)) {
            Secret secret = resolveSecret(secretArn, region);
            if (secret.getVersions() != null && secret.getVersions().containsKey(clientRequestToken)) {
                return false;
            }
            SecretVersion pendingVersion = new SecretVersion();
            pendingVersion.setVersionId(clientRequestToken);
            pendingVersion.setVersionStages(List.of("AWSPENDING"));
            pendingVersion.setCreatedDate(clock.instant());
            if (secret.getVersions() == null) {
                secret.setVersions(new HashMap<>());
            }
            secret.getVersions().put(clientRequestToken, pendingVersion);
            persist(secret, region);
            return true;
        }
    }

    /** Removes the version {@link #stagePendingVersion} added, unless it has since gained a value or another stage. */
    private void removeUntouchedPlaceholder(String secretArn, String versionId, String region) {
        synchronized (lockFor(secretArn)) {
            Secret secret = resolveSecret(secretArn, region);
            SecretVersion version = secret.getVersions() == null ? null : secret.getVersions().get(versionId);
            if (version == null || version.getSecretString() != null || version.getSecretBinary() != null
                    || version.getVersionStages().stream().anyMatch(stage -> !"AWSPENDING".equals(stage))) {
                return;
            }
            secret.getVersions().remove(versionId);
            persist(secret, region);
        }
    }

    private void invokeRotationLambda(String secretArn, String clientRequestToken, String lambdaArn, String step, String region) {
        if (rotationFunctions == null) {
            LOG.warnv("LambdaService is not available; skipping rotation lambda invocation for step {0}", step);
            return;
        }
        try {
            ObjectNode payload = objectMapper.createObjectNode();
            payload.put("Step", step);
            payload.put("SecretId", secretArn);
            payload.put("ClientRequestToken", clientRequestToken);
            // The same in every step, and of the one length PutSecretValue takes, which the request's token need not have.
            payload.put("RotationToken", UUID.nameUUIDFromBytes(
                    (secretArn + clientRequestToken).getBytes(StandardCharsets.UTF_8)).toString());

            String payloadStr = objectMapper.writeValueAsString(payload);

            InvokeResult result = rotationFunctions.invoke(lambdaArn, secretArn, region,
                    payloadStr.getBytes(StandardCharsets.UTF_8));
            if (result.getFunctionError() != null) {
                throw new AwsException("InternalServiceError",
                        "Rotation lambda returned an error during " + step + ": " + result.getFunctionError(), 500);
            }
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Failed to invoke rotation lambda for step " + step, e);
        }
    }

    public void tagResource(String secretId, List<Secret.Tag> tags, String region) {
        Secret resolved = resolveSecret(secretId, region);
        // The secret's lock, which its other writers take, and the secret read again under it.
        synchronized (lockForChange(resolved)) {
            Secret secret = resolveSecret(resolved.getArn(), region);
            throwIfPendingDeletion(secret);
            throwIfRegionReplica(secret);

            List<Secret.Tag> previous = secret.getTags();
            List<Secret.Tag> existing = previous != null ? new ArrayList<>(previous) : new ArrayList<>();
            for (Secret.Tag newTag : tags) {
                existing.removeIf(t -> t.key().equals(newTag.key()));
                existing.add(newTag);
            }
            requireTagCount(existing, previous != null ? previous : List.of());
            secret.setTags(existing);
            persistToRegionsOrUndo(secret, region, () -> secret.setTags(previous));
        }
    }

    /** Refuses {@code tags} for a secret that has {@code held}, where they are more than it can have and has. */
    static void requireTagCount(List<Secret.Tag> tags, List<Secret.Tag> held) {
        int count = countedTags(tags);
        if (count > MAX_TAGS && count > countedTags(held)) {
            throw new AwsException("InvalidRequestException", "The request included too many tags.", 400);
        }
    }

    private static int countedTags(List<Secret.Tag> tags) {
        return SystemTags.counted(tags.stream().map(Secret.Tag::key).toList());
    }

    public void untagResource(String secretId, List<String> tagKeys, String region) {
        Secret resolved = resolveSecret(secretId, region);
        synchronized (lockForChange(resolved)) {
            Secret secret = resolveSecret(resolved.getArn(), region);
            throwIfPendingDeletion(secret);
            throwIfRegionReplica(secret);

            List<Secret.Tag> previous = secret.getTags();
            List<Secret.Tag> existing = previous != null ? new ArrayList<>(previous) : new ArrayList<>();
            existing.removeIf(t -> tagKeys.contains(t.key()));
            secret.setTags(existing);
            persistToRegionsOrUndo(secret, region, () -> secret.setTags(previous));
        }
    }

    public Secret putResourcePolicy(String secretId, String resourcePolicy, String region) {
        return updateResourcePolicy(secretId, ignored -> resourcePolicy, region);
    }

    /**
     * {@link #putResourcePolicy} with what {@code update} makes of the secret's policy as it is shown, null when it has
     * none, so that a policy put meanwhile is not lost.
     */
    public Secret updateResourcePolicy(String secretId, UnaryOperator<String> update, String region) {
        Secret resolved = resolveSecret(secretId, region);
        synchronized (lockForChange(resolved)) {
            Secret secret = resolveSecret(resolved.getArn(), region);
            throwIfPendingDeletion(secret);
            throwIfRegionReplica(secret);
            changeResourcePolicy(secret, update.apply(shownResourcePolicy(secret)), region);
            LOG.infov("Put resource policy on secret: {0}", secret.getName());
            return secret;
        }
    }

    private void changeResourcePolicy(Secret secret, String policy, String region) {
        String previous = secret.getResourcePolicy();
        Map<String, String> previousIds = secret.getPolicyPrincipalIds();
        secret.setResourcePolicy(policy);
        secret.setPolicyPrincipalIds(PolicyPrincipalIds.keptBy(iamService, policy));
        persistToRegionsOrUndo(secret, region, () -> {
            secret.setPolicyPrincipalIds(previousIds);
            secret.setResourcePolicy(previous);
        });
    }

    // Real AWS rejects GetResourcePolicy on a secret in its recovery window the same way it
    // rejects the mutating ops; the terraform provider matches that InvalidRequestException's
    // "marked for deletion" message to treat the policy as gone, so the guard applies here too.
    public Secret getResourcePolicy(String secretId, String region) {
        Secret secret = resolveSecret(secretId, region);
        throwIfPendingDeletion(secret);
        return secret;
    }

    public Secret deleteResourcePolicy(String secretId, String region) {
        Secret resolved = resolveSecret(secretId, region);
        synchronized (lockForChange(resolved)) {
            Secret secret = resolveSecret(resolved.getArn(), region);
            throwIfPendingDeletion(secret);
            throwIfRegionReplica(secret);
            changeResourcePolicy(secret, null, region);
            LOG.infov("Deleted resource policy on secret: {0}", secret.getName());
            return secret;
        }
    }

    public Map<String, List<String>> listSecretVersionIds(String secretId, String region) {
        Secret secret = resolveSecret(secretId, region);

        Map<String, List<String>> result = new HashMap<>();
        if (secret.getVersions() != null) {
            for (Map.Entry<String, SecretVersion> entry : secret.getVersions().entrySet()) {
                SecretVersion version = entry.getValue();
                if (version.getSecretString() == null && version.getSecretBinary() == null) {
                    continue;
                }
                result.put(entry.getKey(), version.getVersionStages());
            }
        }
        return result;
    }

    public BatchGetSecretValueResult batchGetSecretValue(List<String> secretIdList, String region) {
        return batchGetSecretValue(secretIdList, region, secret -> { }, SecretKeyAccess.UNCHECKED);
    }

    /**
     * The secrets {@code secretIdList} names, each authorized by {@code authorizeEntry} once it resolves and
     * {@code access} asked for the version read: a secret either refuses goes to the result's errors under the id it
     * was requested as, as any other secret that cannot be read. A list that names one twice is refused as a whole.
     */
    BatchGetSecretValueResult batchGetSecretValue(List<String> secretIdList, String region,
                                                  Consumer<Secret> authorizeEntry, SecretKeyAccess access) {
        List<BatchSecretValue> secretValues = new ArrayList<>();
        List<BatchGetSecretValueError> errors = new ArrayList<>();

        if (secretIdList == null) {
            return BatchGetSecretValueResult.empty();
        }

        Set<String> ids = new HashSet<>();
        for (String secretId : secretIdList) {
            if (!ids.add(secretId)) {
                throw duplicateSecretId(secretId);
            }
        }
        Set<String> named = new HashSet<>();
        for (String secretId : secretIdList) {
            Secret secret;
            try {
                checkSecretId(secretId, region);
                secret = resolveSecret(secretId, region);
                authorizeEntry.accept(secret);
            } catch (AwsException e) {
                errors.add(new BatchGetSecretValueError(secretId, e.getErrorCode(), e.getMessage()));
                continue;
            }
            // The same secret by its name and by its ARN, told to a caller who may read it alone.
            if (!named.add(secret.getArn())) {
                throw duplicateSecretId(secretId);
            }
            try {
                if (secret.getDeletedDate() != null) {
                    errors.add(new BatchGetSecretValueError(secretId, "InvalidRequestException",
                            SCHEDULED_DELETION_ERROR_MESSAGE));
                    continue;
                }

                SecretVersion version = findVersionByStage(secret, AWSCURRENT);
                if (version == null) {
                    errors.add(new BatchGetSecretValueError(secretId, "ResourceNotFoundException",
                            "Secrets Manager can't find the specified secret value for staging label: " + AWSCURRENT));
                    continue;
                }
                access.decrypt(encrypted(secret, version));

                secretValues.add(new BatchSecretValue(
                        secret.getArn(),
                        secret.getName(),
                        version.getSecretString(),
                        version.getSecretBinary(),
                        version.getVersionId(),
                        version.getVersionStages(),
                        version.getCreatedDate(),
                        encrypted(secret, version)
                ));
            } catch (AwsException e) {
                errors.add(new BatchGetSecretValueError(secretId, e.getErrorCode(), e.getMessage()));
            }
        }

        return new BatchGetSecretValueResult(secretValues, errors);
    }

    private static AwsException duplicateSecretId(String secretId) {
        return new AwsException("InvalidRequestException", "Duplicate secret ID encountered: " + secretId
                + ". You cannot enter duplicate secrets in the secret ID list.", 400);
    }

    public Secret updateSecretVersionStage(String secretId, String moveToVersionId, String removeFromVersionId, String versionStage, String region) {

        if (secretId == null || secretId.isEmpty() || secretId.length() > 2048) {
            throw new AwsException("InvalidParameterException", "Parameter validation failed. Invalid SecretId.", 400);
        } else if (versionStage == null || versionStage.isEmpty() || versionStage.length() > 256) {
            throw new AwsException("InvalidParameterException", "Parameter validation failed. Invalid VersionStage.", 400);
        } else if (moveToVersionId != null && (moveToVersionId.length() < 32 || moveToVersionId.length() > 64)) {
            throw new AwsException("InvalidParameterException", "Parameter validation failed. Invalid MoveToVersionId.", 400);
        } else if (removeFromVersionId != null && (removeFromVersionId.length() < 32 || removeFromVersionId.length() > 64)) {
            throw new AwsException("InvalidParameterException", "Parameter validation failed. Invalid RemoveFromVersionId.", 400);
        }

        Secret secret = resolveSecret(secretId, region);
        throwIfPendingDeletion(secret);
        throwIfReplica(secret);

        synchronized (lockFor(secret.getArn())) {
            SecretVersion versionByStage = findVersionByStage(secret, versionStage);
            String currentVersionId = versionByStage != null
                    ? versionByStage.getVersionId() : null;

            if (currentVersionId != null) {

                // If the label is attached and you either do not specify
                // this parameter, or the version ID does not match, then the
                // operation fails.
                if (removeFromVersionId == null) {
                    throw new AwsException("InvalidParameterException",
                            ("The parameter RemoveFromVersionId can't be empty. Staging label %s is currently attached to "
                                + "version %s, so you must explicitly reference that version in RemoveFromVersionId.")
                            .formatted(versionStage, currentVersionId), 400);
                } else if (!Objects.equals(currentVersionId, removeFromVersionId)) {
                    throw new AwsException("InvalidParameterException",
                            ("When you move staging label %s, if you specify RemoveFromVersionId, it must be set to the "
                                + "version that currently has the staging label %s.")
                            .formatted(versionStage, currentVersionId), 400);
                }
            } else if (removeFromVersionId != null) {
                throw new AwsException("InvalidParameterException",
                        "Staging label %s isn't currently attached to version %s."
                                .formatted(versionStage, removeFromVersionId), 400);
            } else if (!AWS_STAGES.contains(versionStage) && customStages(secret) >= MAX_CUSTOM_STAGES) {
                throw new AwsException("LimitExceededException",
                        "You exceeded the maximum number of staging labels allowed on a secret.", 400);
            }

            // Validate the destination before any staging label is changed.
            if (moveToVersionId != null && !secret.getVersions().containsKey(moveToVersionId)) {
                throw new AwsException("ResourceNotFoundException",
                        "Secrets Manager can't find the specified secret value for VersionId: %s.".formatted(moveToVersionId),
                        400);
            }

            if (currentVersionId != null) {
                List<String> mutableStages = new ArrayList<>(secret.getVersions()
                        .get(removeFromVersionId).getVersionStages());
                mutableStages.remove(versionStage);

                if (AWSCURRENT.equals(versionStage)) {
                    mutableStages.add(AWSPREVIOUS);

                    // remove AWSPREVIOUS tag from the previous SecretVersion
                    SecretVersion previous = findVersionByStage(secret, AWSPREVIOUS);
                    if (previous != null) {
                        List<String> mutablePrevStages =
                                new ArrayList<>(previous.getVersionStages());
                        mutablePrevStages.remove(AWSPREVIOUS);
                        previous.setVersionStages(mutablePrevStages);
                    }

                    // we will set currentVersionId further down
                }
                secret.getVersions().get(removeFromVersionId).setVersionStages(mutableStages);
            }

            if (moveToVersionId != null) {
                // we are adding versionStage to this ID
                List<String> mutableStages = new ArrayList<>(secret.getVersions().get(moveToVersionId).getVersionStages());
                mutableStages.add(versionStage);
                secret.getVersions().get(moveToVersionId).setVersionStages(mutableStages);
            
                if (AWSCURRENT.equals(versionStage)) {
                    secret.setCurrentVersionId(moveToVersionId);
                }
            }

            persist(secret, region);

            return secret;
        }
    }

    public record BatchSecretValue(
            String arn,
            String name,
            String secretString,
            String secretBinary,
            String versionId,
            List<String> versionStages,
            Instant createdDate,
            EncryptedValue encrypted
    ) {
    }

    public record BatchGetSecretValueError(
            String secretId,
            String errorCode,
            String message
    ) {
    }

    public record BatchGetSecretValueResult(
        List<BatchSecretValue> values,
        List<BatchGetSecretValueError> errors
    ) {
        public static BatchGetSecretValueResult empty() {
            return new BatchGetSecretValueResult(Collections.emptyList(), Collections.emptyList());
        }
    }

    /**
     * A secret found by {@link #resolveSecret} with {@code deletedDate} set is on the
     * recovery-window path (still in {@code store}, still restorable) - {@link
     * #deleteSecret} force-deletes by removing the entry from {@code store} outright, so a
     * fully, permanently gone secret never reaches this check; {@code resolveSecret} throws
     * ResourceNotFoundException for that case on its own. Real AWS's error for the
     * recoverable case is InvalidRequestException, matching what {@code batchGetSecretValue}
     * already does correctly - the other call sites threw ResourceNotFoundException instead.
     */
    /**
     * The name of a secret the service {@code serviceId} manages: "Managed secrets use a naming convention that
     * includes the managing service ID", {@code ServiceID!MySecret} (Secrets Manager User Guide, "AWS Secrets Manager
     * secrets managed by other AWS services"). Policies name these secrets by it, as {@code rds!*}, and no request
     * creates one, for its {@code !} ({@link #validateSecretName}).
     */
    public static String managedSecretName(String serviceId, String secret) {
        return serviceId + "!" + secret;
    }

    /**
     * AWS accepts ASCII letters, numbers and {@code /_+=.@-} in a new secret's name. A {@code !} gets a refusal of its
     * own, since it is in the names of the secrets other services manage. The length is the API model's to check.
     *
     * <p>Enforced at the wire layer rather than here on purpose. The service API is also floci's
     * internal one: RDS creates {@code rds!db-...} secrets, whose {@code !} the public constraint
     * forbids, and the ARN resolver deliberately supports names containing colons for secrets
     * persisted by earlier versions. Validating here would make those unrepresentable.
     */
    public static void validateSecretName(String name) {
        if (!SecretsManagerRequestShapes.hasNameCharacters(name)) {
            throw SecretsManagerRequestShapes.invalidName();
        }
        if (name.contains("!")) {
            throw new AwsException("InvalidParameterException", "You provided an invalid name for the secret.", 400);
        }
    }

    /**
     * Refuses a {@code secretId} that is neither a name a secret can have nor the ARN of a secret. A secret an earlier
     * version stored under such a name goes on being found by it.
     */
    void checkSecretId(String secretId, String region) {
        Optional<AwsException> refusal = SecretsManagerRequestShapes.refusalOfSecretId(secretId);
        if (refusal.isPresent() && !finds(secretId, region)) {
            throw refusal.get();
        }
    }

    private boolean finds(String secretId, String region) {
        try {
            resolveSecret(secretId, region);
            return true;
        } catch (AwsException missing) {
            // Nothing is stored under it, so its form decides the answer.
            return false;
        }
    }

    /**
     * Checks that a caller-supplied KMS key exists and can actually encrypt.
     *
     * <p>Floci stores secret values in the clear - encrypting them with the emulator's own KMS
     * would protect nothing while making the store unreadable for debugging - so this validates
     * the key rather than using it. That covers the behaviour a caller can observe: AWS rejects a
     * key that is missing, disabled, or on its way out, and code under test should see the same
     * rejection here.
     *
     * <p>The AWS-managed {@code aws/secretsmanager} key is exempt: AWS creates it on demand, so
     * looking it up would fail on an emulator where nobody has created it.
     *
     * @param request whether the key is one a request to Secrets Manager names, which {@link #refusedKey} answers
     */
    private void validateKmsKey(String kmsKeyId, String secretArn, String region, boolean request) {
        if (kmsService == null || namesAwsManagedKey(kmsKeyId)) {
            return;
        }

        KmsKey key;
        try {
            // A key ID or alias on another account's secret names that account's key, as reading the secret reads it.
            key = secretArn == null || AwsArnUtils.looksLikeArn(kmsKeyId) ? kmsService.describeKey(kmsKeyId, region)
                    : RequestScopes.callAs(AwsArnUtils.parse(secretArn).accountId(),
                            () -> kmsService.describeKey(kmsKeyId, region));
        } catch (AwsException e) {
            throw new AwsException("InvalidParameterException",
                    "The operation failed because of an invalid KMS key: " + inSdkWords(e), 400);
        }
        if (!request) {
            requireEncryptable(key.getArn(), key.getArn());
            return;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(key.getArn());
        kmsService.dataKeyRefusal(key.getArn(), arn.accountId(), arn.region()).ifPresent(refusal -> {
            throw refusedKey(refusal.error());
        });
    }

    /** Secrets Manager's answer to a request whose KmsKeyId names a key KMS makes no data key with. */
    private static AwsException refusedKey(AwsException refusal) {
        return switch (refusal.getErrorCode()) {
            case "DisabledException" -> new AwsException("InvalidParameterException",
                    "The operation failed because the specified KMS key is disabled.", 400);
            case "KMSInvalidStateException" ->
                    new AwsException("PreconditionNotMetException", refusal.getMessage(), 400);
            default -> new AwsException("InvalidRequestException", refusal.getMessage(), 400);
        };
    }

    /** Whether {@code kmsKeyId}, a secret's, names the AWS managed key, as none does. */
    static boolean namesAwsManagedKey(String kmsKeyId) {
        return kmsKeyId == null || kmsKeyId.isBlank() || AWS_MANAGED_KEY.equals(kmsKeyId)
                || AWS_MANAGED_KEY_ALIAS.equals(kmsKeyId);
    }

    /**
     * The key a new version of {@code secret} is encrypted with: the ARN of the one the secret's {@code KmsKeyId} names
     * now, in the secret's account and Region, or {@code alias/aws/secretsmanager} for the AWS managed key. One KMS
     * holds nothing under is given as the secret names it.
     */
    String encryptionKey(Secret secret) {
        return encryptionKey(secret.getKmsKeyId(), secret.getArn());
    }

    /** As {@link #encryptionKey(Secret)}, for the secret {@code secretArn} with {@code kmsKeyId} for its key. */
    String encryptionKey(String kmsKeyId, String secretArn) {
        if (namesAwsManagedKey(kmsKeyId)) {
            return AWS_MANAGED_KEY_ALIAS;
        }
        AwsArnUtils.Arn secret = AwsArnUtils.parse(secretArn);
        return kmsService == null ? kmsKeyId
                : kmsService.findKeyArnOfAccount(kmsKeyId, secret.accountId(), secret.region()).orElse(kmsKeyId);
    }

    /**
     * The keys {@code version} is encrypted with, any of which decrypts it, the newest first: the one it was stored
     * with, whatever the secret names since, as an alias may point at another key by now, and, once a change of the
     * secret's key had it encrypted again, the new one before it. A version stored before its key was recorded has the
     * secret's.
     */
    private List<String> encryptionKeys(Secret secret, SecretVersion version) {
        if (version.getKmsKey() == null) {
            return List.of(encryptionKey(secret));
        }
        return version.getPreviousKmsKey() == null ? List.of(version.getKmsKey())
                : List.of(version.getKmsKey(), version.getPreviousKmsKey());
    }

    /** The {@code KmsKeyIds} ListSecretVersionIds gives for {@code version}; none for one that holds no value. */
    List<String> versionKeyIds(Secret secret, SecretVersion version) {
        return !holdsValue(version) ? List.of() : encryptionKeys(secret, version).stream()
                .map(key -> AWS_MANAGED_KEY_ALIAS.equals(key) ? "DefaultEncryptionKey" : key).toList();
    }

    /** The {@code KmsKeyId} of a replica, which names the AWS managed key where the replication named none. */
    static String replicaKeyId(String kmsKeyId) {
        return kmsKeyId == null || kmsKeyId.isEmpty() ? AWS_MANAGED_KEY_ALIAS : kmsKeyId;
    }

    private EncryptedValue encrypted(Secret secret, SecretVersion version) {
        return new EncryptedValue(secret.getArn(), version.getVersionId(), encryptionKeys(secret, version));
    }

    /** Whether KMS still decrypts {@code version} of {@code secret} with one of its keys. */
    private boolean decryptable(Secret secret, SecretVersion version) {
        return encryptionKeys(secret, version).stream().anyMatch(key -> !unusable(key, secret.getArn()));
    }

    /**
     * Refuses reading a value encrypted with {@code key} once KMS no longer decrypts with it (disabled, pending
     * deletion, or deleted), as AWS answers it: with KMS's own words. Applied at the wire layer, as
     * {@link #validateSecretName} is: another service reading its own secret through this API is answered as before.
     */
    void requireDecryptable(String key, String secretArn) {
        keyRefusal(key, secretArn).ifPresent(refusal -> {
            throw new AwsException("DecryptionFailure",
                    "Secrets Manager can't decrypt the secret value: " + inSdkWords(refusal), 400);
        });
    }

    /**
     * Refuses storing a new value encrypted with {@code key} once KMS no longer encrypts with it. A request naming that
     * key gets other words ({@link #refusedKey}). Applied at the wire layer, as {@link #requireDecryptable} is.
     */
    void requireEncryptable(String key, String secretArn) {
        keyRefusal(key, secretArn).ifPresent(refusal -> {
            throw encryptionFailure(refusal);
        });
    }

    /** Whether KMS refuses to use {@code key} ({@link #keyRefusal}). */
    boolean unusable(String key, String secretArn) {
        return keyRefusal(key, secretArn).isPresent();
    }

    /**
     * What KMS refuses to use {@code key} with, as {@link #encryptionKey} gives it, for its state, or as it holds no
     * such key: one deleted since, or an alias deleted from it. Empty when it uses it.
     */
    private Optional<AwsException> keyRefusal(String key, String secretArn) {
        if (kmsService == null || AWS_MANAGED_KEY_ALIAS.equals(key)) {
            return Optional.empty();
        }
        AwsArnUtils.Arn secret = AwsArnUtils.parse(secretArn);
        return kmsService.dataKeyRefusal(key, secret.accountId(), secret.region())
                .filter(refusal -> refusal.keyState() != null
                        || KEY_NOT_FOUND.equals(refusal.error().getErrorCode()))
                .map(KmsService.KeyRefusal::error);
    }

    /** {@code refusal}, KMS's, as Secrets Manager repeats it in its own: the text of an AWS SDK's exception. */
    private static String inSdkWords(AwsException refusal) {
        return "%s (Service: AWSKMS; Status Code: %d; Error Code: %s; Request ID: %s; Proxy: null)".formatted(
                refusal.getMessage(), refusal.getHttpStatus(), refusal.getErrorCode(), UUID.randomUUID());
    }

    private static AwsException encryptionFailure(AwsException refusal) {
        return new AwsException("EncryptionFailure",
                "Secrets Manager can't encrypt the secret value: " + inSdkWords(refusal), 400);
    }

    static AwsException decryptionFailure() {
        return new AwsException("DecryptionFailure",
                "Secrets Manager can't decrypt the protected secret text using the provided KMS key.", 400);
    }

    static AwsException encryptionFailure() {
        return new AwsException("EncryptionFailure",
                "Secrets Manager can't encrypt the protected secret text using the provided KMS key. "
                        + "Check that the KMS key is available, enabled, and not in an invalid state.", 400);
    }

    /** AWS: "Either SecretString or SecretBinary must have a value, but not both." */
    private static void throwIfBothSecretValues(String secretString, String secretBinary) {
        if (secretString != null && secretBinary != null) {
            throw new AwsException("InvalidParameterException", "You can't specify both a binary secret value and a "
                    + "string secret value in the same secret.", 400);
        }
    }

    /** Refuses a value of more than the 65,536 bytes a secret holds, whose characters may be fewer. */
    private static void requireValueSize(String secretString) {
        if (secretString != null && secretString.getBytes(StandardCharsets.UTF_8).length > MAX_VALUE_BYTES) {
            throw new AwsException("LimitExceededException",
                    "The secure secret must be between 1 and " + MAX_VALUE_BYTES + " bytes in size.", 400);
        }
    }

    /**
     * A secret another AWS service owns is managed through that service, so the public API refuses
     * to change it.
     *
     * <p>Applied at the wire layer, not here, for the same reason as {@link #validateSecretName}:
     * this service API is also floci's internal one, and the owning service has to keep managing
     * its own secret. RDS re-encrypts its managed master user secret in place on ModifyDBCluster
     * by calling {@link #updateSecret}; enforcing this here would break that.
     */
    public static void throwIfServiceManaged(Secret secret) {
        if (secret.getOwningService() != null) {
            throw new AwsException("InvalidRequestException", "rds".equals(secret.getOwningService())
                    ? "This secret is managed by Amazon RDS (service ID: rds), and you must use that service to update "
                    + "it. For more information, see "
                    + "https://docs.aws.amazon.com/secretsmanager/latest/userguide/service-linked-secrets.html."
                    : "The secret is managed by another service, and you must use that service to update it.", 400);
        }
    }

    /**
     * Refuses to delete a secret another service owns without a recovery window, as the backend may have no other copy
     * of its credential. With one, Secrets Manager deletes it for a caller too.
     */
    static void throwIfOwnedByAService(Secret secret) {
        if (secret.getOwningService() != null) {
            throw new AwsException("InvalidRequestException",
                    "Operation is not allowed on secret owned by " + secret.getOwningService(), 400);
        }
    }

    static void throwIfPendingDeletion(Secret secret) {
        if (secret.getDeletedDate() != null) {
            throw new AwsException("InvalidRequestException",
                    SCHEDULED_DELETION_ERROR_MESSAGE, 400);
        }
    }

    Secret resolveSecret(String secretId, String region) {
        if (AwsArnUtils.looksLikeArn(secretId)) {
            // 1. Exact full-ARN match
            List<Secret> found = store.scan(key -> {
                Secret s = store.get(key).orElse(null);
                return s != null && secretId.equals(s.getArn());
            });
            if (!found.isEmpty()) {
                return found.getFirst();
            }

            // 2. Partial-ARN fallback: extract region + name and do a name-based lookup.
            //    AWS supports ARNs without the trailing "-XXXXXX" random suffix, and takes one that
            //    ends like it for a full one.
            //    ARN format: arn:<partition>:secretsmanager:<region>:<account>:secret:<name>
            //    Parsed rather than matched against a literal prefix, because the ARN carries the
            //    region's own partition and a pinned "arn:aws:" refused a GovCloud or China
            //    secret its own ARN.
            AwsArnUtils.Arn parsedArn = parseOrNull(secretId);
            String nameFromArn = secretNameOrNull(parsedArn);
            if (nameFromArn != null && !endsLikeAnArn(nameFromArn)) {
                Secret byName = store.get(regionKey(parsedArn.region(), nameFromArn)).orElse(null);
                if (byName != null) {
                    return byName;
                }
            }

            // 3. The scans above resolve the account from the in-flight request, so a background
            //    worker looking up a full ARN would miss a secret that is not in the default
            //    account. The ARN names its own account, so address that one directly.
            if (parsedArn != null) {
                Secret inOwningAccount = findByArnInAccount(secretId, parsedArn);
                if (inOwningAccount != null) {
                    return inOwningAccount;
                }
            }

            throw new AwsException("ResourceNotFoundException",
                    "Secrets Manager can't find the specified secret.", 400);
        }

        String storageKey = regionKey(region, secretId);
        return store.get(storageKey)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Secrets Manager can't find the specified secret.", 400));
    }

    /** How many staging labels {@code secret} has of its own, over all its versions. */
    private static long customStages(Secret secret) {
        return secret.getVersions() == null ? 0 : secret.getVersions().values().stream()
                .filter(version -> version.getVersionStages() != null)
                .flatMap(version -> version.getVersionStages().stream())
                .filter(stage -> !AWS_STAGES.contains(stage)).count();
    }

    private static SecretVersion findVersionByStage(Secret secret, String stage) {
        if (secret.getVersions() == null) {
            return null;
        }
        for (SecretVersion v : secret.getVersions().values()) {
            if (v.getVersionStages() != null && v.getVersionStages().contains(stage)) {
                return v;
            }
        }
        return null;
    }

    private String buildSecretArn(String region, String name) {
        String suffix = randomSuffix();
        return regionResolver.buildArn("secretsmanager", region, SecretsManagerResourceType.SECRET.prefix() + name + "-" + suffix);
    }

    /** {@link AwsArnUtils#parse} result, or {@code null} when the value is not an ARN. */
    private static AwsArnUtils.Arn parseOrNull(String value) {
        try {
            return AwsArnUtils.parse(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** What the ARN of a secret says after {@code secret:}, or null for a value that is none. */
    static String nameInArnOrNull(String value) {
        return secretNameOrNull(parseOrNull(value));
    }

    /**
     * The secret name a Secrets Manager secret ARN carries, taken off the parsed resource without a
     * second split because a name may itself contain colons, or {@code null} for any other ARN.
     */
    private static String secretNameOrNull(AwsArnUtils.Arn arn) {
        String secretResourcePrefix = SecretsManagerResourceType.SECRET.prefix();
        if (arn == null || !"secretsmanager".equals(arn.service())
                || !arn.resource().startsWith(secretResourcePrefix)) {
            return null;
        }
        return arn.resource().substring(secretResourcePrefix.length());
    }

    private static String regionKey(String region, String name) {
        return region + "::" + name;
    }

    private static String randomSuffix() {
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        StringBuilder sb = new StringBuilder(RANDOM_SUFFIX_LENGTH);
        for (int i = 0; i < RANDOM_SUFFIX_LENGTH; i++) {
            sb.append(ALPHABET.charAt(rng.nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }

    // ─── Resource Explorer 2 ───────────────────────────────────────────────────

    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (Secret secret : store.scan(k -> true)) {
            String arn = secret.getArn();
            if (arn == null) {
                continue;
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            Map<String, String> tags = new LinkedHashMap<>();
            if (secret.getTags() != null) {
                for (Secret.Tag tag : secret.getTags()) {
                    tags.put(tag.key(), tag.value() != null ? tag.value() : "");
                }
            }
            resources.add(new ExplorerResource(
                    arn, "secretsmanager:secret", "secretsmanager",
                    parsed.region(), parsed.accountId(),
                    secret.getCreatedDate() != null ? secret.getCreatedDate() : clock.instant(),
                    tags));
        }
        return resources;
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(new SupportedResourceType("secretsmanager:secret", "secretsmanager", true));
    }
}
