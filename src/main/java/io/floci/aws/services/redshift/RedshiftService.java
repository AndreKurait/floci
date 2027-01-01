package io.floci.aws.services.redshift;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.ArnResourcePrefix;
import io.floci.aws.core.common.AvailabilityZoneIds;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.ContainerTeardowns;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.common.concurrent.ResetGate;
import io.floci.aws.core.common.docker.ContainerRejectedException;
import io.floci.aws.core.common.docker.VpcResource;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.MemoryRunDirectory;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.TagCommits;
import io.floci.aws.services.dynamodb.DynamoDbResourceType;
import io.floci.aws.services.dynamodb.backend.DynamoDbStreamReader;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.VpcResources;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.kms.KmsResourceType;
import io.floci.aws.services.rds.proxy.PasswordValidator;
import io.floci.aws.services.redshift.RedshiftEventCatalog.EventInfo;
import io.floci.aws.services.redshift.container.RedshiftContainerHandle;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.metrics.RedshiftMetricTarget;
import io.floci.aws.services.redshift.model.AutomatedSnapshotState;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.model.ClusterParameterGroup;
import io.floci.aws.services.redshift.model.ClusterSubnetGroup;
import io.floci.aws.services.redshift.model.Endpoint;
import io.floci.aws.services.redshift.model.EndpointAccess;
import io.floci.aws.services.redshift.model.EventSubscription;
import io.floci.aws.services.redshift.model.Integration;
import io.floci.aws.services.redshift.model.Parameter;
import io.floci.aws.services.redshift.model.RedshiftEvent;
import io.floci.aws.services.redshift.model.ResizeStatus;
import io.floci.aws.services.redshift.model.Snapshot;
import io.floci.aws.services.redshift.model.SnapshotCopyGrant;
import io.floci.aws.services.redshift.model.SnapshotSchedule;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.secretsmanager.ManagedSecretRotator;
import io.floci.aws.services.secretsmanager.RandomPasswordGenerator;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.core.docker.DockerHostResolver;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageJson;
import io.floci.core.storage.StorageSettings;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static io.floci.aws.core.common.Strings.blankToNull;

@ApplicationScoped
public class RedshiftService implements ManagedSecretRotator, AccountPurgeable, Resettable {
    private static final Logger LOG = Logger.getLogger(RedshiftService.class);
    private static final String DUMPS = "redshift-dumps";

    // The group every cluster starts on until one is named.
    static final String DEFAULT_PARAMETER_GROUP_NAME = "default.redshift-1.0";
    private static final int MAX_RESET_PARAMETERS = 20;
    // The alias of the AWS-managed key a snapshot copy grant gets when it names none.
    private static final String DEFAULT_SNAPSHOT_COPY_GRANT_KEY = KmsResourceType.ALIAS.resource("aws/redshift");

    private final AccountAwareStorageBackend<Cluster> clusters;
    private final AccountAwareStorageBackend<Snapshot> snapshots;
    // Snapshots copied into another Region, keyed region::identifier because the store above has no Region.
    private final AccountAwareStorageBackend<Snapshot> snapshotCopies;
    private final AccountAwareStorageBackend<ClusterParameterGroup> parameterGroups;
    private final AccountAwareStorageBackend<ClusterSubnetGroup> subnetGroups;
    private static final String S3_EVENT_SOURCE_TYPE = "s3-event-notifications";
    private static final int MAX_S3_INTEGRATIONS_PER_TARGET = 50;
    private static final int MAX_INTEGRATION_DESCRIPTION = 1000;
    private static final int MAX_INTEGRATION_NAME = 63;
    // Modelled constraint on CreateIntegration.IntegrationName: a letter first, then alphanumeric
    // groups joined by single hyphens. No leading digit, underscore, or trailing hyphen.
    private static final String INTEGRATION_NAME_PATTERN = "^[a-zA-Z][a-zA-Z0-9]*(-[a-zA-Z0-9]+)*$";
    private static final Pattern INTEGRATION_NAME = Pattern.compile(INTEGRATION_NAME_PATTERN);

    private final AccountAwareStorageBackend<Integration> integrations;
    private final AccountAwareStorageBackend<SnapshotCopyGrant> snapshotCopyGrants;
    private final AccountAwareStorageBackend<SnapshotSchedule> snapshotSchedules;
    private final AccountAwareStorageBackend<AutomatedSnapshotState> automatedSnapshotStates;
    private final RedshiftContainerManager containerManager;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final RedshiftProxyManager proxyManager;
    private final DockerHostResolver dockerHostResolver;
    private final RedshiftCredentialBroker credentialBroker;
    private final SecretsManagerService secretsManagerService;
    private final RedshiftManagedSecretAccess secretAccess;
    /** Whether the snapshots' records are in memory. */
    private final boolean inMemory;
    private final ObjectMapper objectMapper;
    private final DynamoDbStreamReader streamReader;
    private final RedshiftAuditLogPublisher auditLogPublisher;
    private final RedshiftEventService events;
    private final RedshiftIntegrationEventPublisher integrationEvents;
    private final Ec2Service ec2Service;
    private final RedshiftZeroEtlEndpoints zeroEtlEndpoints;
    private final S3Service s3Service;
    private final ServiceCallAuthorizer serviceCallAuthorizer;
    private final RedshiftS3AutoCopyConsumer autoCopyConsumer;
    // Proxy ports currently handed out, so allocateProxyPort never double-assigns within this JVM.
    private final Set<Integer> usedPorts = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<ResourceKey, ResourceLock> resourceLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ResourceKey> managedRotationReservations = new ConcurrentHashMap<>();
    private final List<BiConsumer<String, String>> clusterRemovalListeners = new CopyOnWriteArrayList<>();
    private volatile EndpointVpcs endpointVpcs = (accountId, region, clusterIdentifier) -> List.of();
    // The accounts closed since the last reset: nothing takes a lock of theirs to change a resource any more.
    private final Set<String> purgedAccounts = ConcurrentHashMap.newKeySet();
    // What changes a resource does so inside, so that a reset or a purge can wait for it.
    ResetGate gate = new ResetGate("Redshift");

    private final Map<String, TagStore> tagStores = new ConcurrentSkipListMap<>();
    private volatile Predicate<String> scheduledActionExists = name -> false;

    /**
     * The tags of one resource type that another service stores, which CreateTags, DeleteTags and
     * DescribeTags reach through the type in the resource's ARN.
     */
    public interface TagStore {

        /** The tags of {@code id} in the request's account and Region; ResourceNotFoundFault when there is none. */
        Map<String, String> tags(String id);

        void replaceTags(String id, Map<String, String> tags);

        /** The tags of every such resource of the request's account and Region, by id. */
        Map<String, Map<String, String>> tagsById();

        /** The tags stored under {@code id} in {@code accountId} and {@code region}, read in place; null when none. */
        Map<String, String> storedTags(String accountId, String region, String id);
    }

    private record ResourceKey(String accountId, String kind, String identifier) { }

    private static final class ResourceLock {
        private final ReentrantLock lock = new ReentrantLock();
        private int users;
    }

    private <T> T withResourceLock(String kind, String identifier, Supplier<T> work) {
        return withResourceLock(clusters.accountId(), kind, identifier, work);
    }

    <T> T withResourceLock(String accountId, String kind, String identifier, Supplier<T> work) {
        return withLockUnchecked(new ResourceKey(accountId, kind, identifier), () -> gate.call(accountId, () -> {
            if (purgedAccounts.contains(accountId)) {
                boolean snapshot = RedshiftResourceType.SNAPSHOT.stem().equals(kind);
                throw new AwsException(snapshot ? "ClusterSnapshotNotFound" : "ClusterNotFound",
                        (snapshot ? "Snapshot " : "Cluster ") + identifier + " not found: its account is closed", 404);
            }
            return work.get();
        }));
    }

    private <T> T withLockUnchecked(ResourceKey key, Supplier<T> work) {
        ResourceLock scoped = resourceLocks.compute(key, (ignored, existing) -> {
            ResourceLock selected = existing == null ? new ResourceLock() : existing;
            selected.users++;
            return selected;
        });
        scoped.lock.lock();
        try {
            return work.get();
        } finally {
            scoped.lock.unlock();
            resourceLocks.compute(key, (ignored, existing) -> --scoped.users == 0 ? null : scoped);
        }
    }

    // Acquire resource locks before the service monitor; snapshot I/O never takes the monitor.
    private <T> T mutateCluster(String identifier, Supplier<T> mutation) {
        return withResourceLock(RedshiftResourceType.CLUSTER.stem(), identifier, () -> {
            ensureNoManagedRotation(clusters.accountId(), identifier);
            return mutate(mutation);
        });
    }

    /**
     * Refuses a change to the request Region's cluster {@code identifier} while its managed master password is being
     * rotated. A cluster of another Region is left to the change's own lookup, which answers ClusterNotFound there, so
     * its rotation is not seen from other Regions.
     */
    private void ensureNoManagedRotation(String accountId, String identifier) {
        ResourceKey key = new ResourceKey(accountId, RedshiftResourceType.CLUSTER.stem(), identifier);
        if (managedRotationReservations.containsValue(key) && regionalCluster(identifier).isPresent()) {
            throw new AwsException("InvalidRequestException",
                    "The cluster's managed master password is being rotated. Try again after rotation completes.", 400);
        }
    }

    private synchronized <T> T mutate(Supplier<T> mutation) {
        return mutation.get();
    }

    static final DateTimeFormatter EVENT_MESSAGE_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneOffset.UTC);

    static String eventTime(Instant at) {
        return EVENT_MESSAGE_TIME.format(at) + " UTC";
    }

    private static String eventTime() {
        return eventTime(Instant.now());
    }

    private void emitEvent(EventInfo info, String sourceIdentifier, String message) {
        if (events != null) {
            events.record(info, sourceIdentifier, message);
        }
    }

    private void emitSnapshotEvent(String accountId, String region, EventInfo info, String sourceIdentifier, String message) {
        if (events != null) {
            events.recordForAccount(accountId, region, info, sourceIdentifier, message);
        }
    }

    /** The VPCs of the clusters, for their listeners; set by CDI. */
    @Inject
    VpcResources vpcResources;

    @Inject
    public RedshiftService(StorageFactory storageFactory, RedshiftContainerManager containerManager,
                            EmulatorConfig config, RegionResolver regionResolver,
                            RedshiftProxyManager proxyManager, DockerHostResolver dockerHostResolver,
                            RedshiftCredentialBroker credentialBroker,
                            SecretsManagerService secretsManagerService, ObjectMapper objectMapper,
                            DynamoDbStreamReader streamReader, RedshiftAuditLogPublisher auditLogPublisher,
                            RedshiftEventService events, RedshiftIntegrationEventPublisher integrationEvents,
                            Ec2Service ec2Service, RedshiftZeroEtlEndpoints zeroEtlEndpoints,
                            S3Service s3Service, ServiceCallAuthorizer serviceCallAuthorizer,
                            RedshiftS3AutoCopyConsumer autoCopyConsumer, RedshiftManagedSecretAccess secretAccess,
                            ServiceConfigAccess serviceConfigAccess) {
        this(storageFactory, containerManager, config, regionResolver, proxyManager, dockerHostResolver,
                credentialBroker, secretsManagerService, objectMapper, streamReader, auditLogPublisher, events,
                integrationEvents, ec2Service, zeroEtlEndpoints, s3Service, serviceCallAuthorizer, autoCopyConsumer,
                secretAccess, StorageSettings.MEMORY.equals(serviceConfigAccess.storageMode("redshift")));
    }

    RedshiftService(StorageFactory storageFactory, RedshiftContainerManager containerManager,
                    EmulatorConfig config, RegionResolver regionResolver,
                    RedshiftProxyManager proxyManager, DockerHostResolver dockerHostResolver,
                    RedshiftCredentialBroker credentialBroker,
                    SecretsManagerService secretsManagerService, ObjectMapper objectMapper,
                    DynamoDbStreamReader streamReader, RedshiftAuditLogPublisher auditLogPublisher,
                    RedshiftEventService events, RedshiftIntegrationEventPublisher integrationEvents,
                    Ec2Service ec2Service, RedshiftZeroEtlEndpoints zeroEtlEndpoints,
                    S3Service s3Service, ServiceCallAuthorizer serviceCallAuthorizer,
                    RedshiftS3AutoCopyConsumer autoCopyConsumer, RedshiftManagedSecretAccess secretAccess,
                    boolean inMemory) {
        this.secretAccess = secretAccess;
        this.inMemory = inMemory;
        this.clusters = storageFactory.create("redshift", "redshift-clusters.json", new TypeReference<Map<String, Cluster>>() {});
        this.snapshots = storageFactory.create("redshift", "redshift-snapshots.json", new TypeReference<Map<String, Snapshot>>() {});
        this.snapshotCopies = storageFactory.create("redshift", "redshift-snapshot-copies.json", new TypeReference<Map<String, Snapshot>>() {});
        this.parameterGroups = storageFactory.create("redshift", "redshift-parameter-groups.json", new TypeReference<Map<String, ClusterParameterGroup>>() {});
        this.subnetGroups = storageFactory.create("redshift", "redshift-subnet-groups.json", new TypeReference<Map<String, ClusterSubnetGroup>>() {});
        this.integrations = storageFactory.create("redshift", "redshift-integrations.json", new TypeReference<Map<String, Integration>>() {});
        this.snapshotCopyGrants = storageFactory.create("redshift", "redshift-snapshot-copy-grants.json", new TypeReference<Map<String, SnapshotCopyGrant>>() {});
        this.snapshotSchedules = storageFactory.create("redshift", "redshift-snapshot-schedules.json", new TypeReference<Map<String, SnapshotSchedule>>() {});
        this.automatedSnapshotStates = storageFactory.create("redshift", "redshift-automated-snapshot-state.json",
                new TypeReference<Map<String, AutomatedSnapshotState>>() {});
        this.containerManager = containerManager;
        this.config = config;
        this.regionResolver = regionResolver;
        this.proxyManager = proxyManager;
        this.dockerHostResolver = dockerHostResolver;
        this.credentialBroker = credentialBroker;
        this.secretsManagerService = secretsManagerService;
        this.objectMapper = objectMapper;
        this.streamReader = streamReader;
        this.auditLogPublisher = auditLogPublisher;
        this.events = events;
        this.integrationEvents = integrationEvents;
        this.ec2Service = ec2Service;
        this.zeroEtlEndpoints = zeroEtlEndpoints;
        this.s3Service = s3Service;
        this.serviceCallAuthorizer = Objects.requireNonNull(serviceCallAuthorizer);
        this.autoCopyConsumer = autoCopyConsumer;
        if (this.auditLogPublisher != null) {
            this.auditLogPublisher.setDeliveryStatusListener(this::recordAuditDeliveryOutcome);
        }
    }

    public RedshiftService(StorageFactory storageFactory, RedshiftContainerManager containerManager,
                           EmulatorConfig config, RegionResolver regionResolver,
                           RedshiftProxyManager proxyManager, DockerHostResolver dockerHostResolver,
                           RedshiftCredentialBroker credentialBroker,
                           SecretsManagerService secretsManagerService, ObjectMapper objectMapper,
                           DynamoDbStreamReader streamReader, RedshiftAuditLogPublisher auditLogPublisher,
                           RedshiftEventService events, RedshiftIntegrationEventPublisher integrationEvents,
                           Ec2Service ec2Service, RedshiftZeroEtlEndpoints zeroEtlEndpoints,
                           S3Service s3Service, ServiceCallAuthorizer serviceCallAuthorizer) {
        this(storageFactory, containerManager, config, regionResolver, proxyManager, dockerHostResolver,
                credentialBroker, secretsManagerService, objectMapper, streamReader, auditLogPublisher, events,
                integrationEvents, ec2Service, zeroEtlEndpoints, s3Service, serviceCallAuthorizer, null, null,
                false);
    }

    RedshiftService(StorageFactory storageFactory, RedshiftContainerManager containerManager,
                    EmulatorConfig config, RegionResolver regionResolver, RedshiftProxyManager proxyManager,
                    DockerHostResolver dockerHostResolver, RedshiftCredentialBroker credentialBroker,
                    SecretsManagerService secretsManagerService, ObjectMapper objectMapper,
                    DynamoDbStreamReader streamReader, RedshiftAuditLogPublisher auditLogPublisher,
                    RedshiftEventService events, RedshiftIntegrationEventPublisher integrationEvents,
                    RedshiftZeroEtlEndpoints zeroEtlEndpoints, RedshiftS3AutoCopyConsumer autoCopyConsumer,
                    ServiceCallAuthorizer serviceCallAuthorizer) {
        this(storageFactory, containerManager, config, regionResolver, proxyManager, dockerHostResolver,
                credentialBroker, secretsManagerService, objectMapper, streamReader, auditLogPublisher, events,
                integrationEvents, null, zeroEtlEndpoints, null, serviceCallAuthorizer, autoCopyConsumer, null,
                false);
    }

    RedshiftService(StorageFactory storageFactory, RedshiftContainerManager containerManager,
                    EmulatorConfig config, RegionResolver regionResolver, RedshiftProxyManager proxyManager,
                    DockerHostResolver dockerHostResolver, RedshiftCredentialBroker credentialBroker,
                    SecretsManagerService secretsManagerService, ObjectMapper objectMapper,
                    DynamoDbStreamReader streamReader, RedshiftAuditLogPublisher auditLogPublisher,
                    RedshiftEventService events,
                    ServiceCallAuthorizer serviceCallAuthorizer) {
        this(storageFactory, containerManager, config, regionResolver, proxyManager, dockerHostResolver,
                credentialBroker, secretsManagerService, objectMapper, streamReader, auditLogPublisher, events,
                null, null, null, serviceCallAuthorizer);
    }

    RedshiftService(StorageFactory storageFactory, RedshiftContainerManager containerManager,
                    EmulatorConfig config, RegionResolver regionResolver, RedshiftProxyManager proxyManager,
                    DockerHostResolver dockerHostResolver, RedshiftCredentialBroker credentialBroker,
                    SecretsManagerService secretsManagerService, ObjectMapper objectMapper,
                    DynamoDbStreamReader streamReader, RedshiftAuditLogPublisher auditLogPublisher,
                    ServiceCallAuthorizer serviceCallAuthorizer) {
        this(storageFactory, containerManager, config, regionResolver, proxyManager, dockerHostResolver,
                credentialBroker, secretsManagerService, objectMapper, streamReader, auditLogPublisher, null,
                serviceCallAuthorizer);
    }

    RedshiftService(StorageFactory storageFactory, RedshiftContainerManager containerManager,
                    EmulatorConfig config, RegionResolver regionResolver, RedshiftProxyManager proxyManager,
                    DockerHostResolver dockerHostResolver, RedshiftCredentialBroker credentialBroker,
                    SecretsManagerService secretsManagerService, ObjectMapper objectMapper,
                    DynamoDbStreamReader streamReader,
                    ServiceCallAuthorizer serviceCallAuthorizer) {
        this(storageFactory, containerManager, config, regionResolver, proxyManager, dockerHostResolver,
                credentialBroker, secretsManagerService, objectMapper, streamReader, null, serviceCallAuthorizer);
    }

    RedshiftService(StorageFactory storageFactory, RedshiftContainerManager containerManager,
                    EmulatorConfig config, RegionResolver regionResolver,
                    RedshiftProxyManager proxyManager, DockerHostResolver dockerHostResolver,
                    RedshiftCredentialBroker credentialBroker,
                    ServiceCallAuthorizer serviceCallAuthorizer) {
        this(storageFactory, containerManager, config, regionResolver, proxyManager, dockerHostResolver,
                credentialBroker, null, JacksonConfig.jsonMapper(), null, serviceCallAuthorizer);
    }

    /**
     * Moves the Regional records stored before they were Regional onto their Regional keys when the bean is made, as
     * {@code AmazonMqService} moves its brokers: before {@link #onStart} and before any sweep runs, such as the
     * snapshot-copy sweep that starts at startup on its own thread and reads a copy grant by its Regional key.
     */
    @PostConstruct
    void migrateRegionalRecords() {
        // The clusters are read once, and only when a store has records to move.
        migrateLegacyRegionalRecords(new Supplier<>() {
            private List<AccountAwareStorageBackend.AccountEntry<Cluster>> read;

            @Override
            public List<AccountAwareStorageBackend.AccountEntry<Cluster>> get() {
                if (read == null) {
                    read = clusters.scanAllAccountEntries(k -> true);
                }
                return read;
            }
        });
    }

    /** Refuses new work and waits for what is under way, so that nothing starts a container or writes a dump later. */
    @Override
    public void checkReset() {
        gate.close();
    }

    @Override
    public void cancelResetCheck() {
        gate.open();
    }

    /**
     * Removes every account's clusters while their records still name them. One that could not be stopped stays on
     * record with its port and fails the reset, which can then run again.
     */
    @Override
    public void beforeReset() {
        ContainerTeardowns.stopForReset(clusterPurges(accountId -> true, containerManager::stopForReset),
                Runnable::run);
        AccountPurgeable.purgeEach(containerManager.accountIds(), this::purgeUnrecordedBackends);
    }

    /** Deletes the dumps, which no record names any more, and lets an account that was closed have clusters again. */
    @Override
    public void clear() {
        SnapshotDumpDirectories.deleteAllForReset(config, DUMPS, inMemory);
        purgedAccounts.clear();
    }

    @Override
    public void afterReset() {
        gate.open();
    }

    /**
     * Removes the account's clusters with their containers, proxies and ports, and the dumps of its snapshots. A
     * cluster whose proxy or container could not be stopped stays on record with its port and fails the purge, which
     * then runs again.
     */
    @Override
    public void purgeAccount(String accountId) {
        purgedAccounts.add(accountId);
        // What is inside began before and ends first; what comes in from here on is refused.
        if (!gate.awaitWork(accountId::equals)) {
            throw new IllegalStateException("Work on Redshift resources of account " + accountId
                    + " is still in progress");
        }
        List<Runnable> owned = new ArrayList<>(clusterPurges(accountId::equals, containerManager::stop));
        owned.add(() -> purgeUnrecordedBackends(accountId));
        owned.add(() -> SnapshotDumpDirectories.deleteOfAccount(config, DUMPS, inMemory, accountId));
        AccountPurgeable.purgeEach(owned, Runnable::run);
    }

    private List<Runnable> clusterPurges(Predicate<String> ofAccount, BiConsumer<String, String> stopContainer) {
        return clusters.scanAllAccountEntries(key -> true).stream()
                .filter(entry -> ofAccount.test(entry.accountId()))
                .<Runnable>map(entry -> () -> withLockUnchecked(clusterKey(entry), () -> {
                    purgeCluster(entry.accountId(), entry.key(), stopContainer);
                    return null;
                })).toList();
    }

    private static ResourceKey clusterKey(AccountAwareStorageBackend.AccountEntry<Cluster> entry) {
        return new ResourceKey(entry.accountId(), RedshiftResourceType.CLUSTER.stem(), entry.key());
    }

    /** Called with the cluster's lock. The record is read again, as the recovery at startup may have changed it. */
    private void purgeCluster(String accountId, String key, BiConsumer<String, String> stopContainer) {
        Cluster cluster = AccountAwareStorageBackend.readInAccount(clusters, accountId, key).orElse(null);
        if (cluster == null) {
            return;
        }
        String identifier = cluster.getClusterIdentifier();
        stopBackend(accountId, identifier, stopContainer);
        if (auditLogPublisher != null) {
            auditLogPublisher.unregister(accountId, identifier);
        }
        // Off the record before its port is free, so that a purge that runs again frees no port that is taken anew.
        AccountAwareStorageBackend.deleteInRecordAccount(clusters, accountId, key);
        clusters.flush();
        releaseProxyPort(cluster.getProxyPort());
    }

    /** Stops what a failed create could not, for which no cluster is on record. Workgroups are Serverless's to stop. */
    private void purgeUnrecordedBackends(String accountId) {
        AccountPurgeable.purgeEach(containerManager.clusterIdentifiers(accountId).stream()
                .filter(identifier -> !identifier.startsWith(RedshiftContainerManager.SERVERLESS_PREFIX)).toList(),
                identifier -> stopBackend(accountId, identifier, containerManager::stop));
    }

    private void stopBackend(String accountId, String identifier, BiConsumer<String, String> stopContainer) {
        proxyManager.stopProxy(relayKey(accountId, identifier));
        stopContainer.accept(accountId, identifier);
        proxyManager.forgetSpectrumRuntime(relayKey(accountId, identifier));
    }

    /** Nobody knows the snapshots of a memory run after its stop, so their dumps go with it. */
    void onStop(@Observes ShutdownEvent event) {
        SnapshotDumpDirectories.deleteOfMemoryRun(config, DUMPS, inMemory);
    }

    // Recreate Docker containers for persisted clusters on app restart (across every account, not just default)
    void onStart(@Observes StartupEvent event) {
        SnapshotDumpDirectories.deleteOfMemoryRun(config, DUMPS, inMemory);
        List<AccountAwareStorageBackend.AccountEntry<Cluster>> persistedClusters =
                clusters.scanAllAccountEntries(k -> true);
        if (inMemory) {
            persistedClusters.forEach(entry ->
                    containerManager.seeded(entry.accountId(), entry.value().getClusterIdentifier()));
        }
        for (AccountAwareStorageBackend.AccountEntry<Cluster> entry : persistedClusters) {
            if (entry.value().getProxyPort() > 0) {
                usedPorts.add(entry.value().getProxyPort());
            }
        }
        for (AccountAwareStorageBackend.AccountEntry<Cluster> entry : persistedClusters) {
            if ("creating".equals(entry.value().getClusterStatus())) {
                withLockUnchecked(clusterKey(entry), () -> {
                    failInterruptedCreation(entry);
                    return null;
                });
            }
        }
        List<AccountAwareStorageBackend.AccountEntry<Cluster>> availableClusters =
                persistedClusters.stream()
                        .filter(entry -> "available".equals(entry.value().getClusterStatus()))
                        .toList();
        for (AccountAwareStorageBackend.AccountEntry<Cluster> entry : availableClusters) {
            // Under the cluster's lock, which a purge or a reset takes before it removes the cluster.
            withLockUnchecked(clusterKey(entry), () -> {
                if (!purgedAccounts.contains(entry.accountId())
                        && AccountAwareStorageBackend.readInAccount(clusters, entry.accountId(), entry.key())
                                .isPresent()) {
                    recoverCluster(entry);
                }
                return null;
            });
        }
        clusters.flush();
    }

    /** Nobody goes on with a creation that the end of Floci interrupted, and what a snapshot gave it may be a part. */
    private void failInterruptedCreation(AccountAwareStorageBackend.AccountEntry<Cluster> entry) {
        if (purgedAccounts.contains(entry.accountId())
                || AccountAwareStorageBackend.readInAccount(clusters, entry.accountId(), entry.key()).isEmpty()) {
            return;
        }
        LOG.warnv("Floci stopped while cluster {0} was made. It is failed now: delete it and make it again",
                entry.value().getClusterIdentifier());
        entry.value().setClusterStatus("failed");
        clusters.putForAccount(entry.accountId(), entry.key(), entry.value());
    }

    private void recoverCluster(AccountAwareStorageBackend.AccountEntry<Cluster> entry) {
        Cluster cluster = entry.value();
        registerAuditLogging(entry.accountId(), cluster);
        if (containerManager.getContainer(entry.accountId(), cluster.getClusterIdentifier()).isPresent()) {
            return;
        }
        String password = cluster.getMasterPassword() != null ? cluster.getMasterPassword() : "admin";
        try {
            LOG.infov("Recovering container for persisted cluster: {0}", cluster.getClusterIdentifier());
            RedshiftContainerHandle handle = containerManager.adoptOrStart(
                    entry.accountId(), cluster.getClusterIdentifier(), cluster.getMasterUsername(), password,
                    CLUSTER_DB_NAME, cluster.getNodeType());

            // A cluster persisted before the auth proxy existed has proxyPort == 0. Allocate one
            // now; its endpoint changes exactly once after this upgrade. Existing clusters keep
            // their stored port so the endpoint is stable across restarts.
            int proxyPort = cluster.getProxyPort() > 0 ? cluster.getProxyPort() : allocateProxyPort();
            usedPorts.add(proxyPort);
            Endpoint endpoint = proxyEndpoint(proxyPort);
            cluster.setProxyPort(proxyPort);
            proxyManager.startProxy(
                    relayKey(entry.accountId(), cluster.getClusterIdentifier()), proxyPort,
                    handle.getHost(), handle.getPort(), endpoint.getAddress(),
                    cluster.getMasterUsername(), password, CLUSTER_DB_NAME,
                    passwordValidatorFor(entry.accountId(), cluster.getClusterIdentifier()),
                    cluster.getIamRoleArns(), cluster.getDefaultIamRoleArn(),
                    clusterArn(entry.accountId(), cluster));
            cluster.setContainerHost(handle.getHost());
            cluster.setContainerPort(handle.getPort());
            cluster.setEndpoint(endpoint);
            clusters.putForAccount(entry.accountId(), entry.key(), cluster);
        } catch (Exception e) {
            LOG.warnv(e, "Failed to recover container for cluster {0}, marking as unavailable",
                    cluster.getClusterIdentifier());
            try {
                proxyManager.stopProxy(relayKey(entry.accountId(), cluster.getClusterIdentifier()));
            } catch (Exception ex) {
                LOG.warnv(ex, "Failed to stop proxy during recovery rollback for cluster {0}", cluster.getClusterIdentifier());
            }
            try {
                containerManager.rollbackStartup(entry.accountId(), cluster.getClusterIdentifier());
            } catch (Exception ex) {
                LOG.warnv(ex, "Failed to stop container during recovery rollback for cluster {0}", cluster.getClusterIdentifier());
            }
            cluster.setClusterStatus("unavailable");
            clusters.putForAccount(entry.accountId(), entry.key(), cluster);
        }
    }

    public Cluster createCluster(String identifier, String nodeType, String username, String password) {
        return createCluster(identifier, nodeType, username, password, null, List.of(), List.of());
    }

    // Cluster lifecycle mutations take the scoped resource lock before the service monitor.
    public Cluster createCluster(String identifier, String nodeType, String username, String password,
                                  String clusterSubnetGroupName, List<String> vpcSecurityGroupIds) {
        return createCluster(identifier, nodeType, username, password, clusterSubnetGroupName,
                vpcSecurityGroupIds, List.of());
    }

    public Cluster createCluster(String identifier, String nodeType, String username, String password,
                                               String clusterSubnetGroupName, List<String> vpcSecurityGroupIds,
                                               List<String> iamRoleArns) {
        return createCluster(identifier, nodeType, username, password, clusterSubnetGroupName,
                vpcSecurityGroupIds, iamRoleArns, null);
    }

    public Cluster createCluster(String identifier, String nodeType, String username, String password,
                                               String clusterSubnetGroupName, List<String> vpcSecurityGroupIds,
                                               List<String> iamRoleArns, String defaultIamRoleArn) {
        return createCluster(identifier, nodeType, username, password, clusterSubnetGroupName,
                vpcSecurityGroupIds, iamRoleArns, defaultIamRoleArn, null);
    }

    public Cluster createCluster(String identifier, String nodeType, String username, String password,
                                 String clusterSubnetGroupName, List<String> vpcSecurityGroupIds,
                                 List<String> iamRoleArns, String defaultIamRoleArn, Integer automatedRetention) {
        return createCluster(identifier, nodeType, username, password, clusterSubnetGroupName,
                vpcSecurityGroupIds, iamRoleArns, defaultIamRoleArn, automatedRetention, null);
    }

    public Cluster createCluster(String identifier, String nodeType, String username, String password,
                                 String clusterSubnetGroupName, List<String> vpcSecurityGroupIds,
                                 List<String> iamRoleArns, String defaultIamRoleArn, Integer automatedRetention,
                                 Map<String, String> tags) {
        validateAutomatedRetention(nodeType, automatedRetention == null ? 1 : automatedRetention);
        RedshiftTags.validate(tags);
        // The event is recorded under the cluster lock so a queued delete or reboot cannot log first.
        return mutateCluster(identifier, () -> {
            Cluster cluster = createClusterLocked(identifier, nodeType, username, password,
                    clusterSubnetGroupName, vpcSecurityGroupIds, iamRoleArns, defaultIamRoleArn,
                    automatedRetention, tags);
            emitClusterCreated(identifier);
            return cluster;
        });
    }

    private void emitClusterCreated(String identifier) {
        emitEvent(RedshiftEventCatalog.CLUSTER_CREATED, identifier, "Amazon Redshift cluster '" + identifier
                + "' has been created at " + eventTime() + " and is ready for use.");
    }

    private Cluster createClusterLocked(String identifier, String nodeType, String username, String password,
                                               String clusterSubnetGroupName, List<String> vpcSecurityGroupIds,
                                               List<String> iamRoleArns, String defaultIamRoleArn,
                                               Integer automatedRetention, Map<String, String> tags) {
        if (clusters.get(identifier).isPresent()) {
            throw new AwsException("ClusterAlreadyExists", "Cluster " + identifier + " already exists", 400);
        }
        List<String> roles = iamRoleArns == null ? List.of() : List.copyOf(iamRoleArns);
        String defaultRole = validateDefaultIamRole(defaultIamRoleArn, roles);
        // A previous cluster with this identifier may have been deleted without its temp
        // credentials being cleared; drop them so the new cluster starts with none.
        credentialBroker.revokeCluster(clusters.accountId(), identifier);

        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier(identifier);
        cluster.setNodeType(nodeType);
        cluster.setAutomatedSnapshotRetentionPeriod(automatedRetention);
        cluster.setAutomatedSnapshotAnchor(Instant.now());
        cluster.setSnapshotGeneration(UUID.randomUUID().toString());
        cluster.setSnapshotRegion(regionResolver.getRegion());
        cluster.setMasterUsername(username);
        cluster.setMasterPassword(password);
        cluster.setClusterSubnetGroupName(clusterSubnetGroupName);
        cluster.setVpcSecurityGroupIds(vpcSecurityGroupIds != null ? vpcSecurityGroupIds : List.of());
        cluster.setIamRoleArns(roles);
        cluster.setDefaultIamRoleArn(defaultRole);
        // A group named at create time is applied afterwards via modifyCluster.
        cluster.setClusterParameterGroupName(DEFAULT_PARAMETER_GROUP_NAME);
        cluster.setUserActivityLoggingEnabled(userActivityLoggingEnabled(DEFAULT_PARAMETER_GROUP_NAME));
        if (tags != null && !tags.isEmpty()) {
            cluster.setTags(new LinkedHashMap<>(tags));
        }
        cluster.setClusterStatus("creating");
        clusters.put(identifier, cluster);
        clusters.flush();

        // Start container, then front it with an auth proxy so the advertised endpoint is
        // reachable from outside the Docker network.
        // Hoisted out of the try so a failure after allocateProxyPort() still returns the port.
        int proxyPort = -1;
        try {
            String accountId = clusters.accountId();
            RedshiftContainerHandle handle = containerManager.start(
                    accountId, identifier, username, password, CLUSTER_DB_NAME, cluster.getNodeType());
            proxyPort = allocateProxyPort();
            Endpoint endpoint = proxyEndpoint(proxyPort);
            cluster.setProxyPort(proxyPort);
            proxyManager.startProxy(relayKey(accountId, identifier), proxyPort,
                    handle.getHost(), handle.getPort(), endpoint.getAddress(),
                    username, password, CLUSTER_DB_NAME,
                    passwordValidatorFor(accountId, identifier), cluster.getIamRoleArns(), cluster.getDefaultIamRoleArn(),
                    clusterArn(accountId, cluster));
            cluster.setContainerHost(handle.getHost());
            cluster.setContainerPort(handle.getPort());
            cluster.setEndpoint(endpoint);
            cluster.setClusterStatus("available");
        } catch (AwsException e) {
            boolean proxyStopped = stopProxyAndReleasePortSafely(identifier, proxyPort);
            try { containerManager.rollbackStartup(clusters.accountId(), identifier); } catch (Exception ex) { LOG.warnv(ex, "Failed to stop container during rollback of cluster {0}", identifier); }
            if (proxyStopped) {
                clusters.delete(identifier);
                credentialBroker.revokeCluster(clusters.accountId(), identifier);
                notifyClusterRemoved(identifier);
            } else {
                cluster.setClusterStatus("failed");
                clusters.put(identifier, cluster);
            }
            clusters.flush();
            throw e;
        } catch (Exception e) {
            boolean proxyStopped = stopProxyAndReleasePortSafely(identifier, proxyPort);
            try { containerManager.rollbackStartup(clusters.accountId(), identifier); } catch (Exception ex) { LOG.warnv(ex, "Failed to stop container during rollback of cluster {0}", identifier); }
            if (proxyStopped) {
                clusters.delete(identifier);
                credentialBroker.revokeCluster(clusters.accountId(), identifier);
                notifyClusterRemoved(identifier);
            } else {
                cluster.setClusterStatus("failed");
                clusters.put(identifier, cluster);
            }
            clusters.flush();
            throw clusterStartFailure("Failed to start container: ", e);
        }

        clusters.put(identifier, cluster);
        clusters.flush();
        return cluster;
    }

    public Cluster createClusterWithManagedMasterPassword(
            String identifier, String nodeType, String username, String clusterSubnetGroupName,
            List<String> vpcSecurityGroupIds, List<String> iamRoleArns,
            String kmsKeyId, String region) {
        return createClusterWithManagedMasterPassword(identifier, nodeType, username, clusterSubnetGroupName,
                vpcSecurityGroupIds, iamRoleArns, kmsKeyId, region, null);
    }

    public Cluster createClusterWithManagedMasterPassword(
            String identifier, String nodeType, String username, String clusterSubnetGroupName,
            List<String> vpcSecurityGroupIds, List<String> iamRoleArns,
            String kmsKeyId, String region, String defaultIamRoleArn) {
        return createClusterWithManagedMasterPassword(identifier, nodeType, username, clusterSubnetGroupName,
                vpcSecurityGroupIds, iamRoleArns, kmsKeyId, region, defaultIamRoleArn, null);
    }

    public Cluster createClusterWithManagedMasterPassword(
            String identifier, String nodeType, String username, String clusterSubnetGroupName,
            List<String> vpcSecurityGroupIds, List<String> iamRoleArns,
            String kmsKeyId, String region, String defaultIamRoleArn, Integer automatedRetention) {
        return createClusterWithManagedMasterPassword(identifier, nodeType, username, clusterSubnetGroupName,
                vpcSecurityGroupIds, iamRoleArns, kmsKeyId, region, defaultIamRoleArn, automatedRetention, null, null);
    }

    /** As above, for {@code caller}; null where the request is made for none, who is checked for nothing. */
    public Cluster createClusterWithManagedMasterPassword(
            String identifier, String nodeType, String username, String clusterSubnetGroupName,
            List<String> vpcSecurityGroupIds, List<String> iamRoleArns,
            String kmsKeyId, String region, String defaultIamRoleArn, Integer automatedRetention,
            Map<String, String> tags, Caller caller) {
        validateAutomatedRetention(nodeType, automatedRetention == null ? 1 : automatedRetention);
        RedshiftTags.validate(tags);
        return mutateCluster(identifier, () -> createClusterWithManagedMasterPasswordLocked(identifier,
                nodeType, username, clusterSubnetGroupName, vpcSecurityGroupIds, iamRoleArns, kmsKeyId, region,
                defaultIamRoleArn, automatedRetention, tags, caller));
    }

    private Cluster createClusterWithManagedMasterPasswordLocked(
            String identifier, String nodeType, String username, String clusterSubnetGroupName,
            List<String> vpcSecurityGroupIds, List<String> iamRoleArns,
            String kmsKeyId, String region, String defaultIamRoleArn, Integer automatedRetention,
            Map<String, String> tags, Caller caller) {
        requireSecretsManager();
        requireCallerMayManage(identifier, kmsKeyId, region, caller);
        String password = RandomPasswordGenerator.generate(objectMapper.createObjectNode());
        // Runs under the cluster lock taken by the caller, which also covers the event recorded below.
        Cluster cluster = createClusterLocked(identifier, nodeType, username, password,
                clusterSubnetGroupName, vpcSecurityGroupIds, iamRoleArns, defaultIamRoleArn,
                automatedRetention, tags);
        if (region != null) {
            cluster.setSnapshotRegion(region);
        }
        try {
            Cluster created = createManagedMasterSecret(cluster, kmsKeyId, region, caller);
            emitClusterCreated(identifier);
            return created;
        } catch (RuntimeException e) {
            rollbackManagedMasterPasswordCluster(cluster);
            throw e;
        }
    }

    /** Whether {@code caller} is checked for the secret of a managed password. */
    private boolean checks(Caller caller) {
        return caller != null && secretAccess.checks(caller);
    }

    /** Refuses a checked {@code caller} that may not have the password of a new cluster {@code identifier} managed. */
    private void requireCallerMayManage(String identifier, String kmsKeyId, String region, Caller caller) {
        if (checks(caller)) {
            refusedAs("DependentServiceAccessDenied", 403, () -> {
                secretAccess.requireCallerMayCreate(caller, RedshiftManagedSecretAccess.REDSHIFT,
                        RedshiftManagedSecretAccess.secretName(identifier), kmsKeyId, region);
                return null;
            });
        }
    }

    /** What {@code request} gives, a refusal of the caller for the managed secret answered with {@code code}. */
    private static <T> T refusedAs(String code, int status, Supplier<T> request) {
        try {
            return request.get();
        } catch (AwsException e) {
            throw RedshiftManagedSecretAccess.ACCESS_DENIED.equals(e.getErrorCode())
                    ? new AwsException(code, e.getMessage(), status) : e;
        }
    }

    private void requireSecretsManager() {
        if (secretsManagerService == null) {
            throw new AwsException("InternalFailure", "Secrets Manager is unavailable", 500);
        }
    }

    private void storeCluster(Cluster cluster) {
        mutate(() -> {
            clusters.put(cluster.getClusterIdentifier(), cluster);
            clusters.flush();
            return null;
        });
    }

    private Cluster createManagedMasterSecret(Cluster cluster, String kmsKeyId, String region, Caller caller) {
        String identifier = cluster.getClusterIdentifier();
        String secretName = RedshiftManagedSecretAccess.secretName(identifier);
        String secretString = managedMasterSecret(cluster, cluster.getMasterPassword());
        String description = "Managed master user secret for Redshift cluster " + identifier;
        Secret secret = checks(caller)
                ? refusedAs("DependentServiceAccessDenied", 403, () -> secretAccess.create(caller, secretName,
                        secretString, description, kmsKeyId, region))
                : secretsManagerService.createSecret(secretName, secretString, null, description, kmsKeyId,
                        List.of(), "redshift", region);
        cluster.setMasterPasswordSecretArn(secret.getArn());
        cluster.setMasterPasswordSecretKmsKeyId(kmsKeyId);
        storeCluster(cluster);
        return cluster;
    }

    private void rollbackManagedMasterPasswordCluster(Cluster cluster) {
        boolean proxyStopped = stopProxyAndReleasePortSafely(
                cluster.getClusterIdentifier(), cluster.getProxyPort());
        try {
            containerManager.stop(clusters.accountId(), cluster.getClusterIdentifier());
        } catch (Exception e) {
            LOG.warnv(e, "Failed to stop managed-password cluster container {0} during rollback",
                    cluster.getClusterIdentifier());
        }
        if (proxyStopped) {
            clusters.delete(cluster.getClusterIdentifier());
            credentialBroker.revokeCluster(clusters.accountId(), cluster.getClusterIdentifier());
            notifyClusterRemoved(cluster.getClusterIdentifier());
        } else {
            cluster.setClusterStatus("failed");
            clusters.put(cluster.getClusterIdentifier(), cluster);
        }
        clusters.flush();
    }

    // ── Zero-ETL integrations ────────────────────────────────────
    //
    // The shape and the lower case status were captured from a live integration in us-west-2.

    public Integration createIntegration(String integrationName, String sourceArn, String targetArn,
                                         String kmsKeyId, String description,
                                         Map<String, String> additionalEncryptionContext,
                                         Map<String, String> tags, String region) {
        Integration integration = createIntegrationLocked(integrationName, sourceArn, targetArn, kmsKeyId,
                description, additionalEncryptionContext, tags, region);
        if (autoCopyConsumer != null && S3_EVENT_SOURCE_TYPE.equals(integration.getSourceType())) {
            autoCopyConsumer.markReconcile();
        }
        publishIntegrationEvents();
        return integration;
    }

    private synchronized Integration createIntegrationLocked(String integrationName, String sourceArn,
                                                             String targetArn, String kmsKeyId, String description,
                                                             Map<String, String> additionalEncryptionContext,
                                                             Map<String, String> tags, String region) {
        if (integrationName == null || integrationName.isBlank()) {
            throw new AwsException("InvalidParameterValue", "IntegrationName is required.", 400);
        }
        requireValidIntegrationName(integrationName);
        if (sourceArn == null || sourceArn.isBlank()) {
            throw new AwsException("InvalidParameterValue", "SourceArn is required.", 400);
        }
        if (targetArn == null || targetArn.isBlank()) {
            throw new AwsException("InvalidParameterValue", "TargetArn is required.", 400);
        }
        boolean s3Source = AwsArnUtils.isArnFor(sourceArn, "s3");
        String sourceStreamArn = null;
        if (s3Source) {
            requireS3SourceBucket(sourceArn, region);
        } else {
            // AWS takes a DynamoDB table as the source. A stream ARN is Floci's original form and is kept.
            AwsArnUtils.Arn source = parseZeroEtlArn(sourceArn, "DynamoDB table");
            if (!"dynamodb".equals(source.service()) || !source.resource().startsWith(DynamoDbResourceType.TABLE.prefix())) {
                throw new AwsException("InvalidParameterValue",
                        "SourceArn must identify a DynamoDB table or stream.", 400);
            }
            if (RedshiftZeroEtlEndpoints.isStreamArn(sourceArn)) {
                if (streamReader == null) {
                    throw new AwsException("InternalFailure", "DynamoDB stream service is unavailable.", 500);
                }
                streamReader.describeStream(DynamoDbStreamReader.Stream.of(sourceArn), null, null);
                sourceStreamArn = sourceArn;
            } else {
                TableDefinition table = requireZeroEtlEndpoints().sourceTable(integrations.accountId(), sourceArn);
                // Changes are read from the table's latest stream; the consumer follows one enabled later.
                sourceStreamArn = table.getStreamArn();
            }
        }
        // AWS takes a Redshift Serverless namespace as the target. A provisioned cluster ARN is
        // Floci's original form and is kept.
        AwsArnUtils.Arn target = parseZeroEtlArn(targetArn, "Redshift");
        String clusterIdentifier = null;
        if (RedshiftZeroEtlEndpoints.isNamespaceArn(targetArn)) {
            requireZeroEtlEndpoints().requireTargetNamespace(targetArn);
        } else if ("redshift".equals(target.service()) && target.resource().startsWith(RedshiftResourceType.CLUSTER.prefix())) {
            clusterIdentifier = target.resource().substring(RedshiftResourceType.CLUSTER.prefix().length());
            if (clusterIdentifier.isBlank()) {
                throw new AwsException("InvalidParameterValue", "TargetArn must identify a Redshift cluster.", 400);
            }
            if (findClusterByArn(targetArn).isEmpty()) {
                throw new AwsException("IntegrationTargetNotFoundFault",
                        "The specified integration target can't be found.", 404);
            }
        } else {
            throw new AwsException("InvalidParameterValue",
                    "TargetArn must identify a Redshift Serverless namespace or a provisioned Redshift cluster.",
                    400);
        }
        requireValidIntegrationDescription(description);
        // AdditionalEncryptionContext only means anything alongside a customer managed key.
        if (additionalEncryptionContext != null && !additionalEncryptionContext.isEmpty()
                && (kmsKeyId == null || kmsKeyId.isBlank())) {
            throw new AwsException("InvalidParameterValue",
                    "AdditionalEncryptionContext is only valid when KMSKeyId is supplied.", 400);
        }

        requireFreeIntegrationName(integrationName, region);

        if (s3Source) {
            requireRoomForS3Integration(sourceArn, targetArn);
        }

        String integrationId = UUID.randomUUID().toString();
        Integration integration = new Integration();
        integration.setAccountId(integrations.accountId());
        integration.setIntegrationArn(AwsArnUtils.Arn.of("redshift", region, regionResolver.getAccountId(),
                RedshiftResourceType.INTEGRATION.prefix() + integrationId).toString());
        integration.setIntegrationName(integrationName);
        integration.setSourceArn(sourceArn);
        integration.setTargetArn(targetArn);
        integration.setSourceStreamArn(sourceStreamArn);
        integration.setTargetClusterIdentifier(clusterIdentifier);
        integration.setRetryCount(0);
        integration.setLastError(null);
        if (s3Source) {
            // Nothing is replicated by a poll: the files an S3 event integration loads come from S3 events.
            integration.setSourceType(S3_EVENT_SOURCE_TYPE);
            integration.setPollingEnabled(false);
            // Floci approximation: AWS reports `creating` first, and there is no setup here to wait for.
            integration.setStatus("active");
        } else {
            integration.setLandingTableName("floci_zetl_" + integrationId.replace('-', '_'));
            integration.setPollingEnabled(true);
            // Floci approximation: report `syncing` while the backfill scan runs, then `active`.
            integration.setStatus("syncing");
        }
        integration.setKmsKeyId(kmsKeyId);
        integration.setCreateTime(DateTimeFormatter.ISO_INSTANT.format(Instant.now()));
        integration.setDescription(description);
        integration.setAdditionalEncryptionContext(additionalEncryptionContext);
        integration.setTags(tags);
        integrations.put(integrationId, integration);
        LOG.infov("Created Redshift integration: {0}", integration.getIntegrationArn());
        if (!s3Source) {
            queueIntegrationEvent(RedshiftIntegrationEventPublisher.IntegrationEvent.SYNCHRONIZING, integration);
        }
        return integration;
    }

    private static void requireValidIntegrationName(String integrationName) {
        if (integrationName.length() > MAX_INTEGRATION_NAME
                || !INTEGRATION_NAME.matcher(integrationName).matches()) {
            throw new AwsException("InvalidParameterValue",
                    "IntegrationName must match " + INTEGRATION_NAME_PATTERN
                            + " and be at most " + MAX_INTEGRATION_NAME + " characters.", 400);
        }
    }

    private static void requireValidIntegrationDescription(String description) {
        if (description != null && description.length() > MAX_INTEGRATION_DESCRIPTION) {
            throw new AwsException("InvalidParameterValue",
                    "Description must be at most " + MAX_INTEGRATION_DESCRIPTION + " characters.", 400);
        }
    }

    /** A name belongs to one integration of an account in a Region. */
    private void requireFreeIntegrationName(String integrationName, String region) {
        boolean nameTaken = integrations.scan(k -> true).stream()
                .filter(existing -> region.equals(regionResolver.regionOf(existing.getIntegrationArn())))
                .anyMatch(existing -> integrationName.equals(existing.getIntegrationName()));
        if (nameTaken) {
            throw new AwsException("IntegrationAlreadyExistsFault",
                    "The integration " + integrationName + " already exists.", 400);
        }
    }

    /**
     * AWS takes the bucket of an S3 event integration as {@code arn:aws:s3:::bucket}. The bucket has to exist,
     * to be in the Region of the integration, and to have no period in its name.
     */
    private void requireS3SourceBucket(String sourceArn, String region) {
        AwsArnUtils.Arn source = parseZeroEtlArn(sourceArn, "S3 bucket");
        String bucket = source.resource();
        if (!source.region().isEmpty() || !source.accountId().isEmpty()
                || !source.partition().equals(regionResolver.partitionForRegion(region))
                || bucket.isBlank() || bucket.contains("/") || bucket.contains(":")) {
            throw new AwsException("InvalidParameterValue", "SourceArn must identify an Amazon S3 bucket.", 400);
        }
        if (bucket.indexOf('.') >= 0) {
            throw new AwsException("InvalidParameterValue",
                    "An S3 event integration cannot use a bucket whose name contains a period.", 400);
        }
        String bucketRegion = requireZeroEtlEndpoints().sourceBucketRegion(integrations.accountId(), region, bucket);
        if (!bucketRegion.equals(region)) {
            throw new AwsException("InvalidParameterValue",
                    "The source bucket and the integration must be in the same Region.", 400);
        }
    }

    /** One S3 event integration joins a bucket to a target, and a target takes at most 50 of them. */
    private void requireRoomForS3Integration(String sourceArn, String targetArn) {
        List<Integration> onTarget = integrations.scan(k -> true).stream()
                .filter(existing -> S3_EVENT_SOURCE_TYPE.equals(existing.getSourceType())
                        && targetArn.equals(existing.getTargetArn()))
                .toList();
        if (onTarget.stream().anyMatch(existing -> sourceArn.equals(existing.getSourceArn()))) {
            throw new AwsException("IntegrationConflictOperationFault",
                    "An S3 event integration between this bucket and this target already exists.", 400);
        }
        if (onTarget.size() >= MAX_S3_INTEGRATIONS_PER_TARGET) {
            throw new AwsException("IntegrationQuotaExceededFault",
                    "A target can have at most " + MAX_S3_INTEGRATIONS_PER_TARGET + " S3 event integrations.", 400);
        }
    }

    private RedshiftZeroEtlEndpoints requireZeroEtlEndpoints() {
        if (zeroEtlEndpoints == null) {
            throw new AwsException("InternalFailure", "Zero-ETL endpoint resolution is unavailable.", 500);
        }
        return zeroEtlEndpoints;
    }

    private static AwsArnUtils.Arn parseZeroEtlArn(String arn, String resourceType) {
        try {
            return AwsArnUtils.parse(arn);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterValue", resourceType + " ARN is invalid.", 400);
        }
    }

    /**
     * Lists integrations with the documented filters and marker pagination.
     *
     * <p>An unknown {@code IntegrationArn} is {@code IntegrationNotFoundFault}, measured against
     * real Redshift. An account with no integrations at all is an empty list rather than an error,
     * and no {@code Marker} is emitted on the terminal page.
     */
    public IntegrationPage describeIntegrations(String integrationArn, Integer maxRecords, String marker,
                                                List<IntegrationFilter> filters) {
        List<Integration> all = integrations.scan(k -> true).stream()
                .filter(this::isInRequestRegion)
                .sorted(Comparator.comparing(Integration::getIntegrationArn))
                .toList();

        if (integrationArn != null && !integrationArn.isBlank()) {
            Integration match = all.stream()
                    .filter(integration -> integrationArn.equals(integration.getIntegrationArn()))
                    .findFirst()
                    .orElseThrow(() -> new AwsException("IntegrationNotFoundFault",
                            "The requested integration doesn't exist.", 404));
            all = List.of(match);
        }

        for (IntegrationFilter filter : filters == null ? List.<IntegrationFilter>of() : filters) {
            all = all.stream().filter(integration -> matchesFilter(integration, filter)).toList();
        }

        int pageSize = RedshiftPaging.maxRecords(maxRecords);
        int from = 0;
        if (marker != null && !marker.isBlank()) {
            int previous = -1;
            for (int i = 0; i < all.size(); i++) {
                if (marker.equals(all.get(i).getIntegrationArn())) {
                    previous = i;
                    break;
                }
            }
            if (previous < 0) {
                throw new AwsException("InvalidParameterValue", "Invalid Marker specified.", 400);
            }
            from = previous + 1;
        }

        List<Integration> page = all.subList(Math.min(from, all.size()), Math.min(from + pageSize, all.size()));
        boolean more = from + pageSize < all.size();
        // The marker is the last ARN already returned, so a page resumes after a known record
        // rather than at an offset a concurrent create could shift.
        String next = more && !page.isEmpty() ? page.get(page.size() - 1).getIntegrationArn() : null;
        return new IntegrationPage(List.copyOf(page), next);
    }

    public List<Integration> listDynamoDbZeroEtlIntegrations() {
        return integrations.scanAllAccountEntries(key -> true).stream()
                // A table source without a stream still has its backfill to run.
                .filter(entry -> "dynamodb".equals(sourceType(entry.value().getSourceArn()))
                        || entry.value().getSourceStreamArn() != null
                        && !entry.value().getSourceStreamArn().isBlank())
                .map(entry -> {
                    Integration integration = entry.value();
                    if (integration.getAccountId() == null) {
                        integration.setAccountId(entry.accountId());
                    }
                    return integration;
                })
                .toList();
    }

    /** Whether {@code accountId} holds the integration, which is gone once it is deleted. */
    public boolean integrationExists(String accountId, String integrationId) {
        return integrations.getForAccount(accountId, integrationId).isPresent();
    }

    public List<Integration> listS3AutoCopyIntegrations() {
        return integrations.scanAllAccountEntries(key -> true).stream()
                .filter(entry -> S3_EVENT_SOURCE_TYPE.equals(entry.value().getSourceType()))
                .map(entry -> {
                    Integration integration = entry.value();
                    integration.setAccountId(entry.accountId());
                    return integration;
                }).toList();
    }

    public void updateIntegrationRuntime(String accountId, String integrationArn,
                                         Map<String, String> shardSequenceNumbers,
                                         boolean successful, String error) {
        updateIntegrationRuntimeLocked(accountId, integrationArn, shardSequenceNumbers, successful, error, false);
        publishIntegrationEvents();
    }

    /** Recovers idle polling health without replacing checkpoints or persisting unchanged state. */
    public void recoverIntegrationRuntime(String accountId, String integrationArn) {
        updateIntegrationRuntimeLocked(accountId, integrationArn, null, true, null, true);
        publishIntegrationEvents();
    }

    private synchronized void updateIntegrationRuntimeLocked(String accountId, String integrationArn,
                                                              Map<String, String> shardSequenceNumbers,
                                                              boolean successful, String error, boolean recoveryOnly) {
        for (String key : integrations.keysForAccount(accountId)) {
            Optional<Integration> stored = integrations.getForAccount(accountId, key);
            if (stored.isEmpty() || !integrationArn.equals(stored.get().getIntegrationArn())) {
                continue;
            }
            Integration integration = stored.get();
            String targetIdentifier = integration.getTargetClusterIdentifier();
            if (!successful && targetIdentifier != null && clusters.getForAccount(accountId, targetIdentifier)
                    .filter(cluster -> "paused".equals(cluster.getClusterStatus())).isPresent()) {
                return;
            }
            String previousStatus = integration.getStatus();
            if (recoveryOnly && "active".equals(previousStatus)
                    && integration.getRetryCount() == 0 && integration.getLastError() == null) {
                return;
            }
            if (successful) {
                if (!recoveryOnly) {
                    integration.setShardSequenceNumbers(shardSequenceNumbers);
                }
                integration.setRetryCount(0);
                integration.setLastError(null);
                integration.setStatus("active");
            } else {
                integration.setRetryCount(integration.getRetryCount() + 1);
                integration.setLastError(error);
                integration.setStatus("failed");
            }
            integrations.putForAccount(accountId, key, integration);
            queueStatusChange(integration, previousStatus);
            return;
        }
        throw new AwsException("IntegrationNotFoundFault", "The requested integration doesn't exist.", 404);
    }

    /**
     * Records whether the integration's current-state table holds its source's items: true once a backfill has
     * filled it, false while it is being rebuilt. It is not an integration state, so no event is sent.
     */
    public synchronized void updateIntegrationCurrentState(String accountId, String integrationArn,
                                                           boolean projected) {
        for (String key : integrations.keysForAccount(accountId)) {
            Optional<Integration> stored = integrations.getForAccount(accountId, key);
            if (stored.isEmpty() || !integrationArn.equals(stored.get().getIntegrationArn())) {
                continue;
            }
            Integration integration = stored.get();
            if (integration.isCurrentStateProjected() != projected) {
                integration.setCurrentStateProjected(projected);
                integrations.putForAccount(accountId, key, integration);
            }
            return;
        }
        throw new AwsException("IntegrationNotFoundFault", "The requested integration doesn't exist.", 404);
    }

    /** Records that the integration now reads {@code sourceStreamArn}, from its trim horizon. */
    public synchronized void updateIntegrationSourceStream(String accountId, String integrationArn,
                                                           String sourceStreamArn) {
        for (String key : integrations.keysForAccount(accountId)) {
            Optional<Integration> stored = integrations.getForAccount(accountId, key);
            if (stored.isEmpty() || !integrationArn.equals(stored.get().getIntegrationArn())) {
                continue;
            }
            Integration integration = stored.get();
            integration.setSourceStreamArn(sourceStreamArn);
            integration.setShardSequenceNumbers(null);
            integrations.putForAccount(accountId, key, integration);
            return;
        }
        throw new AwsException("IntegrationNotFoundFault", "The requested integration doesn't exist.", 404);
    }

    public void updateIntegrationBackfillProgress(String accountId, String integrationArn,
                                                  String backfillLastEvaluatedKey, boolean backfillCompleted) {
        updateIntegrationBackfillProgressLocked(accountId, integrationArn, backfillLastEvaluatedKey,
                backfillCompleted);
        publishIntegrationEvents();
    }

    private synchronized void updateIntegrationBackfillProgressLocked(String accountId, String integrationArn,
                                                                       String backfillLastEvaluatedKey,
                                                                       boolean backfillCompleted) {
        for (String key : integrations.keysForAccount(accountId)) {
            Optional<Integration> stored = integrations.getForAccount(accountId, key);
            if (stored.isEmpty() || !integrationArn.equals(stored.get().getIntegrationArn())) {
                continue;
            }
            Integration integration = stored.get();
            String previousStatus = integration.getStatus();
            boolean backfillJustCompleted = !integration.isBackfillCompleted() && backfillCompleted;
            integration.setBackfillLastEvaluatedKey(backfillLastEvaluatedKey);
            integration.setBackfillCompleted(backfillCompleted);
            integration.setRetryCount(0);
            integration.setLastError(null);
            integration.setStatus(backfillCompleted ? "active" : "syncing");
            integrations.putForAccount(accountId, key, integration);
            if (backfillJustCompleted) {
                queueIntegrationEvent(RedshiftIntegrationEventPublisher.IntegrationEvent.CREATED_ACTIVE, integration);
            } else {
                queueStatusChange(integration, previousStatus);
            }
            return;
        }
        throw new AwsException("IntegrationNotFoundFault", "The requested integration doesn't exist.", 404);
    }

    /** One page of integrations plus the marker to continue with, or {@code null} at the end. */
    public record IntegrationPage(List<Integration> integrations, String marker) {}

    /** One {@code Filters.DescribeIntegrationsFilter.N} entry. */
    public record IntegrationFilter(String name, List<String> values) {}

    private static boolean matchesFilter(Integration integration, IntegrationFilter filter) {
        String name = filter.name() == null ? "" : filter.name();
        List<String> values = filter.values() == null ? List.of() : filter.values();
        String actual = switch (name) {
            case "integration-arn" -> integration.getIntegrationArn();
            case "source-arn" -> integration.getSourceArn();
            case "status" -> integration.getStatus();
            // source-types filters on the source's AWS service, which the ARN's third field names.
            case "source-types" -> integration.getSourceType() != null ? integration.getSourceType()
                    : sourceType(integration.getSourceArn());
            default -> throw new AwsException("InvalidParameterValue",
                    "Unrecognized filter name: " + name, 400);
        };
        return actual != null && values.contains(actual);
    }

    private static String sourceType(String sourceArn) {
        return AwsArnUtils.isArn(sourceArn) ? AwsArnUtils.parse(sourceArn).service() : null;
    }

    /**
     * Renames an integration or changes its description. A member the request leaves out keeps its value, and a
     * name the integration already has is not a conflict with itself.
     *
     * <p>Floci approximation: the change is applied within the call, so the integration is modified in whatever
     * state it is in and never reports {@code modifying}.
     */
    public synchronized Integration modifyIntegration(String integrationArn, String integrationName,
                                                      String description) {
        if (integrationArn == null || integrationArn.isBlank()) {
            throw new AwsException("InvalidParameterValue", "IntegrationArn is required.", 400);
        }
        if (integrationName != null) {
            requireValidIntegrationName(integrationName);
        }
        requireValidIntegrationDescription(description);
        Map.Entry<String, Integration> stored = requireStoredIntegration(integrationArn);
        Integration integration = stored.getValue();
        if (integrationName != null && !integrationName.equals(integration.getIntegrationName())) {
            requireFreeIntegrationName(integrationName, regionResolver.regionOf(integrationArn));
            integration.setIntegrationName(integrationName);
        }
        if (description != null) {
            integration.setDescription(description);
        }
        integrations.put(stored.getKey(), integration);
        LOG.infov("Modified Redshift integration: {0}", integrationArn);
        return integration;
    }

    /** The integration of the request's Region with this ARN, under the key it is stored with. */
    private Map.Entry<String, Integration> requireStoredIntegration(String integrationArn) {
        for (String key : integrations.keys()) {
            Optional<Integration> stored = integrations.get(key);
            if (stored.isPresent() && integrationArn.equals(stored.get().getIntegrationArn())
                    && isInRequestRegion(stored.get())) {
                return Map.entry(key, stored.get());
            }
        }
        throw new AwsException("IntegrationNotFoundFault", "The requested integration doesn't exist.", 404);
    }

    public Integration deleteIntegration(String integrationArn) {
        if (integrationArn == null || integrationArn.isBlank()) {
            throw new AwsException("InvalidParameterValue", "IntegrationArn is required.", 400);
        }
        if (autoCopyConsumer != null) {
            integrations.keys().stream().map(integrations::get).flatMap(Optional::stream)
                    .filter(this::isInRequestRegion)
                    .filter(integration -> integrationArn.equals(integration.getIntegrationArn())
                            && S3_EVENT_SOURCE_TYPE.equals(integration.getSourceType()))
                    .findFirst().ifPresent(autoCopyConsumer::disable);
        }
        Integration deleted = deleteIntegrationLocked(integrationArn);
        publishIntegrationEvents();
        return deleted;
    }

    private synchronized Integration deleteIntegrationLocked(String integrationArn) {
        if (integrationArn == null || integrationArn.isBlank()) {
            throw new AwsException("InvalidParameterValue", "IntegrationArn is required.", 400);
        }
        Map.Entry<String, Integration> stored = requireStoredIntegration(integrationArn);
        Integration integration = stored.getValue();
        integrations.delete(stored.getKey());
        LOG.infov("Deleted Redshift zero-ETL integration: {0}", integrationArn);
        if (integration.getSourceType() == null) {
            // Deletion is immediate here, so both the start and the end of it are reported.
            queueIntegrationEvent(RedshiftIntegrationEventPublisher.IntegrationEvent.DELETION_INITIATED, integration);
            queueIntegrationEvent(RedshiftIntegrationEventPublisher.IntegrationEvent.DELETED, integration);
        }
        return integration;
    }

    private void queueIntegrationEvent(RedshiftIntegrationEventPublisher.IntegrationEvent event,
                                       Integration integration) {
        if (integrationEvents != null) {
            integrationEvents.queue(event, integration, AwsArnUtils.parse(integration.getIntegrationArn()).region(),
                    Instant.now());
        }
    }

    /** Queues the event for a move into syncing, active or failed; any other change is silent. */
    private void queueStatusChange(Integration integration, String previousStatus) {
        String status = integration.getStatus();
        if (status == null || status.equals(previousStatus)) {
            return;
        }
        switch (status) {
            case "syncing" -> queueIntegrationEvent(
                    RedshiftIntegrationEventPublisher.IntegrationEvent.SYNCHRONIZING, integration);
            case "active" -> queueIntegrationEvent(
                    RedshiftIntegrationEventPublisher.IntegrationEvent.ACTIVE, integration);
            case "failed" -> queueIntegrationEvent(
                    RedshiftIntegrationEventPublisher.IntegrationEvent.FAILED, integration);
            default -> { }
        }
    }

    private void publishIntegrationEvents() {
        if (integrationEvents != null) {
            integrationEvents.publishQueued();
        }
    }

    /**
     * Registers a callback run with the account id and identifier of every cluster that is deleted. It runs
     * while the cluster's resource lock is held, so it must not wait for locks of its own.
     */
    public void onClusterRemoved(BiConsumer<String, String> listener) {
        clusterRemovalListeners.add(listener);
    }

    /**
     * The endpoints that lead to a cluster from other VPCs, each with the account that holds it and its VPC, as the
     * cluster's listener asks for them on each connection.
     */
    @FunctionalInterface
    interface EndpointVpcs {
        List<AccountAwareStorageBackend.AccountEntry<EndpointAccess>> leadingTo(String accountId, String region,
                                                                                String clusterIdentifier);
    }

    void endpointVpcs(EndpointVpcs endpointVpcs) {
        this.endpointVpcs = endpointVpcs;
    }

    /** Registers the store of the resources whose ARN carries {@code resourceType}, such as {@code usagelimit}. */
    public void registerTagStore(String resourceType, TagStore store) {
        tagStores.put(resourceType, store);
    }

    /** Registers the check for a scheduled action in the request's account and region, which another service stores. */
    public void registerScheduledActionLookup(Predicate<String> exists) {
        scheduledActionExists = exists;
    }

    public boolean clusterExists(String accountId, String identifier) {
        return clusters.getForAccount(accountId, identifier).isPresent();
    }

    /** The region the cluster was created in, or empty when the account has no such cluster. */
    public Optional<String> clusterRegion(String accountId, String identifier) {
        return clusters.getForAccount(accountId, identifier).map(this::clusterRegion);
    }

    public Optional<String> clusterDefaultIamRoleArn(String accountId, String identifier) {
        return clusters.getForAccount(accountId, identifier).map(Cluster::getDefaultIamRoleArn);
    }

    /** A failing listener must not abort the removal: the cluster is already gone by now. */
    private void notifyClusterRemoved(String identifier) {
        for (BiConsumer<String, String> listener : clusterRemovalListeners) {
            try {
                listener.accept(clusters.accountId(), identifier);
            } catch (RuntimeException e) {
                LOG.warnv(e, "Cluster removal listener failed for cluster {0}", identifier);
            }
        }
    }

    public List<Cluster> describeClusters(String identifier) {
        if (identifier != null) {
            return List.of(requireCluster(identifier));
        }
        return regionalClusters();
    }

    public PaginatedResult<Cluster> describeClusters(String identifier, Integer maxRecords, String marker) {
        boolean hasIdentifier = identifier != null && !identifier.isBlank();
        boolean hasMarker = marker != null && !marker.isBlank();
        if (hasIdentifier && hasMarker) {
            throw new AwsException("InvalidParameterCombination",
                    "You can specify either ClusterIdentifier or Marker, but not both.", 400);
        }
        int pageSize = RedshiftPaging.maxRecords(maxRecords);
        return Pagination.paginate(describeClusters(identifier), Cluster::getClusterIdentifier,
                pageSize, marker, RedshiftPaging.MAX_MAX_RECORDS, RedshiftPaging.MAX_MAX_RECORDS,
                "InvalidParameterValue", "Marker");
    }

    /** The caller's cluster {@code identifier}, when the request's Region has it. */
    public Optional<Cluster> findCluster(String identifier) {
        return regionalCluster(identifier);
    }

    /** The cluster {@code identifier} of {@code accountId}, when {@code region} has it. */
    public Optional<Cluster> findCluster(String accountId, String region, String identifier) {
        return clusters.getForAccount(accountId, identifier)
                .filter(cluster -> clusterRegion(cluster).equals(region));
    }

    /** The caller's cluster an ARN names, when the ARN is exactly that cluster's in this Region. */
    public Optional<Cluster> findClusterByArn(String clusterArn) {
        return findClusterByArn(clusterArn, regionResolver.getRegion());
    }

    /** The caller's cluster an ARN names, when the ARN is exactly that cluster's in {@code region}. */
    public Optional<Cluster> findClusterByArn(String clusterArn, String region) {
        if (!AwsArnUtils.looksLikeArn(clusterArn)) {
            return Optional.empty();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(clusterArn);
        if (!"redshift".equals(arn.service()) || !arn.resource().startsWith(RedshiftResourceType.CLUSTER.prefix())) {
            return Optional.empty();
        }
        String effectiveRegion = region != null && !region.isBlank() ? region : regionResolver.getRegion();
        String identifier = arn.resource().substring(RedshiftResourceType.CLUSTER.prefix().length());
        String expectedArn = regionResolver.buildArn("redshift", effectiveRegion, RedshiftResourceType.CLUSTER.prefix() + identifier);
        return clusters.get(identifier)
                .filter(cluster -> clusterRegion(cluster).equals(effectiveRegion))
                .filter(cluster -> clusterArn.equals(expectedArn));
    }

    /** Sets, or with {@code null} removes, the resource policy of the caller's cluster an ARN names. */
    public synchronized Optional<Cluster> setClusterResourcePolicy(String clusterArn, String policy) {
        return setClusterResourcePolicy(clusterArn, policy, null);
    }

    /**
     * Sets, or with {@code null} removes, the resource policy of the caller's cluster an ARN names, with the unique id
     * it keeps each role or user it names by.
     */
    public synchronized Optional<Cluster> setClusterResourcePolicy(String clusterArn, String policy,
                                                                   Map<String, String> principalIds) {
        Optional<Cluster> cluster = findClusterByArn(clusterArn);
        cluster.ifPresent(found -> {
            found.setResourcePolicy(policy);
            found.setResourcePolicyPrincipalIds(principalIds);
            clusters.put(found.getClusterIdentifier(), found);
        });
        return cluster;
    }

    public List<Cluster> describeClustersForAccount(String accountId, String identifier) {
        if (identifier != null) {
            Optional<Cluster> cluster = clusters.getForAccount(accountId, identifier);
            if (cluster.isEmpty()) {
                throw new AwsException("ClusterNotFound", "Cluster " + identifier + " not found", 404);
            }
            return List.of(cluster.get());
        }
        return clusters.scanForAccount(accountId, k -> true);
    }

    /** The available clusters of every account, for the AWS/Redshift metrics publisher. */
    public List<RedshiftMetricTarget> availableMetricTargets() {
        return clusters.scanAllAccountEntries(k -> true).stream()
                .filter(entry -> "available".equals(entry.value().getClusterStatus()))
                .map(entry -> new RedshiftMetricTarget(entry.accountId(), clusterRegion(entry.value()),
                        entry.value(), relayKey(entry.accountId(), entry.value().getClusterIdentifier())))
                .toList();
    }

    /** Internal deletion used by provisioner cleanup, which explicitly skips the final snapshot. */
    public Cluster deleteCluster(String identifier) {
        return deleteCluster(identifier, true, null, null);
    }

    /**
     * Deletes a cluster that whoever created it can't finish, unless it has gone by now. It goes by the generation its
     * create gave it: someone may have deleted it meanwhile and made another one of its name.
     */
    public void deleteCreated(Cluster created) {
        if (hasGone(created)) {
            return;
        }
        String identifier = created.getClusterIdentifier();
        withResourceLock(RedshiftResourceType.CLUSTER.stem(), identifier, () -> {
            if (!hasGone(created)) {
                deleteCluster(identifier);
            }
            return null;
        });
    }

    /** Refuses to go on with a cluster that has gone since its create. */
    public void requireCreated(Cluster created) {
        if (hasGone(created)) {
            throw new AwsException("ClusterNotFound", "Cluster " + created.getClusterIdentifier() + " not found", 404);
        }
    }

    /** Whether {@code created} has gone since its create, whether or not another one has its name. */
    public boolean hasGone(Cluster created) {
        return clusters.get(created.getClusterIdentifier())
                .filter(stored -> Objects.equals(stored.getSnapshotGeneration(), created.getSnapshotGeneration()))
                .isEmpty();
    }

    public Cluster deleteCluster(String identifier, Boolean skipFinalClusterSnapshot,
                                               String finalSnapshotIdentifier, Integer finalSnapshotRetentionPeriod) {
        return withResourceLock(RedshiftResourceType.CLUSTER.stem(), identifier, () -> {
            ensureNoManagedRotation(clusters.accountId(), identifier);
            Supplier<Cluster> deletion = () -> deleteClusterWithFinalSnapshot(identifier, skipFinalClusterSnapshot,
                    finalSnapshotIdentifier, finalSnapshotRetentionPeriod);
            return Boolean.TRUE.equals(skipFinalClusterSnapshot) ? deletion.get()
                    : withResourceLock(RedshiftResourceType.SNAPSHOT.stem(), finalSnapshotIdentifier, deletion);
        });
    }

    private Cluster deleteClusterWithFinalSnapshot(String identifier, Boolean skipFinalClusterSnapshot,
                                                   String finalSnapshotIdentifier, Integer finalSnapshotRetentionPeriod) {
        boolean skipSnapshot = Boolean.TRUE.equals(skipFinalClusterSnapshot);
        if (skipSnapshot && finalSnapshotIdentifier != null) {
            throw new AwsException("InvalidParameterCombination",
                    "FinalClusterSnapshotIdentifier cannot be supplied when SkipFinalClusterSnapshot is true", 400);
        }
        if (!skipSnapshot && (finalSnapshotIdentifier == null || finalSnapshotIdentifier.isBlank())) {
            throw new AwsException("InvalidParameterCombination",
                    "FinalClusterSnapshotIdentifier is required unless SkipFinalClusterSnapshot is true", 400);
        }
        int retentionPeriod = finalSnapshotRetentionPeriod == null ? -1 : finalSnapshotRetentionPeriod;
        if (retentionPeriod != -1 && (retentionPeriod < 1 || retentionPeriod > 3653)) {
            throw new AwsException("InvalidRetentionPeriodFault",
                    "FinalClusterSnapshotRetentionPeriod must be -1 or between 1 and 3653", 400);
        }
        Cluster cluster = requireCluster(identifier);

        if (!skipSnapshot) {
            if (!"available".equals(cluster.getClusterStatus())) {
                throw new AwsException("InvalidClusterState", "Cluster must be available to create a final snapshot", 400);
            }
            createSnapshot(finalSnapshotIdentifier, identifier, retentionPeriod, null);
        }

        Cluster removed = mutate(() -> {
            try {
                stopProxyBeforeRemoval(identifier, cluster);
            } catch (RuntimeException e) {
                if (!skipSnapshot) {
                    discardUnusedFinalSnapshot(finalSnapshotIdentifier, e);
                }
                throw e;
            }
            return removeCluster(identifier, cluster);
        });
        emitEvent(RedshiftEventCatalog.CLUSTER_DELETED, identifier, "Amazon Redshift cluster '" + identifier
                + "' has been deleted at " + eventTime() + ". A final snapshot was "
                + (skipSnapshot ? "not " : "") + "saved.");
        return removed;
    }

    // Only valid before the container is touched: the database is intact, the caller will retry with the
    // same final snapshot identifier, and a leftover snapshot would turn that retry into
    // ClusterSnapshotAlreadyExists. Once the container teardown starts the snapshot may be the only copy.
    private void discardUnusedFinalSnapshot(String finalSnapshotIdentifier, RuntimeException deletionFailure) {
        try {
            removeSnapshot(finalSnapshotIdentifier, null);
        } catch (RuntimeException cleanupFailure) {
            deletionFailure.addSuppressed(cleanupFailure);
        }
    }

    // Tear down the auth proxy and return its port before stopping the container.
    // If it fails, abort deletion so the metadata remains and the user can retry.
    private void stopProxyBeforeRemoval(String identifier, Cluster cluster) {
        if (!stopProxyAndReleasePortSafely(identifier, cluster.getProxyPort())) {
            throw new AwsException("InternalFailure",
                    "Failed to stop auth proxy; cluster " + identifier + " was not deleted", 500);
        }
    }

    private Cluster removeCluster(String identifier, Cluster cluster) {
        // Stored before the container, which holds the only copy of the data, is touched: when the delete fails after
        // that, no restart brings the cluster back empty, and a retry can tell that a snapshot taken before is good.
        cluster.setClusterStatus("deleting");
        clusters.put(identifier, cluster);
        clusters.flush();
        containerManager.stop(clusters.accountId(), identifier);
        proxyManager.forgetSpectrumRuntime(relayKey(clusters.accountId(), identifier));
        clusters.delete(identifier);
        clusters.flush();
        if (auditLogPublisher != null) {
            auditLogPublisher.unregister(clusters.accountId(), identifier);
        }
        // Invalidate any GetClusterCredentials passwords so a cluster later recreated with this
        // identifier does not accept them as master-equivalent.
        credentialBroker.revokeCluster(clusters.accountId(), identifier);
        notifyClusterRemoved(identifier);

        if (cluster.getMasterPasswordSecretArn() != null && secretsManagerService != null) {
            try {
                secretsManagerService.deleteSecret(cluster.getMasterPasswordSecretArn(), null, true,
                        regionResolver.getRegion());
            } catch (AwsException e) {
                LOG.warnv(e, "Failed to remove managed master secret for cluster {0}", identifier);
            }
        }

        return cluster;
    }

    public Cluster modifyCluster(String clusterIdentifier, String nodeType, Integer numberOfNodes,
                                 String masterUserPassword, String clusterParameterGroupName,
                                 List<String> vpcSecurityGroupIds) {
        return modifyCluster(clusterIdentifier, nodeType, numberOfNodes, masterUserPassword,
                clusterParameterGroupName, vpcSecurityGroupIds, null);
    }

    public Cluster modifyCluster(String clusterIdentifier, String nodeType, Integer numberOfNodes,
                                               String masterUserPassword, String clusterParameterGroupName,
                                               List<String> vpcSecurityGroupIds, Boolean multiAZ) {
        return modifyCluster(clusterIdentifier, nodeType, numberOfNodes, masterUserPassword, clusterParameterGroupName,
                vpcSecurityGroupIds, multiAZ, null);
    }

    public Cluster modifyCluster(String clusterIdentifier, String nodeType, Integer numberOfNodes,
                                 String masterUserPassword, String clusterParameterGroupName,
                                 List<String> vpcSecurityGroupIds, Boolean multiAZ, Integer automatedRetention) {
        return modifyCluster(clusterIdentifier, nodeType, numberOfNodes, masterUserPassword, clusterParameterGroupName,
                vpcSecurityGroupIds, multiAZ, automatedRetention, null);
    }

    /** Changes what is given and leaves the rest of the cluster as it is. */
    public Cluster modifyCluster(String clusterIdentifier, String nodeType, Integer numberOfNodes,
                                 String masterUserPassword, String clusterParameterGroupName,
                                 List<String> vpcSecurityGroupIds, Boolean multiAZ, Integer automatedRetention,
                                 Boolean publiclyAccessible) {
        return modifyCluster(clusterIdentifier, nodeType, numberOfNodes, masterUserPassword, clusterParameterGroupName,
                vpcSecurityGroupIds, multiAZ, automatedRetention, publiclyAccessible, null);
    }

    /** As above, for {@code caller}; null where the request is made for none, who is checked for nothing. */
    public Cluster modifyCluster(String clusterIdentifier, String nodeType, Integer numberOfNodes,
                                 String masterUserPassword, String clusterParameterGroupName,
                                 List<String> vpcSecurityGroupIds, Boolean multiAZ, Integer automatedRetention,
                                 Boolean publiclyAccessible, Caller caller) {
        return withResourceLock(RedshiftResourceType.CLUSTER.stem(), clusterIdentifier, () -> {
            Cluster cluster = mutate(() -> modifyClusterLocked(clusterIdentifier, nodeType,
                    numberOfNodes, masterUserPassword, clusterParameterGroupName, vpcSecurityGroupIds, multiAZ,
                    automatedRetention, publiclyAccessible, caller));
            if (automatedRetention != null) {
                expireAutomatedSnapshots(clusters.accountId(), clusterIdentifier, cluster, Instant.now());
            }
            return cluster;
        });
    }

    private Cluster modifyClusterLocked(String clusterIdentifier, String nodeType, Integer numberOfNodes,
                                               String masterUserPassword, String clusterParameterGroupName,
                                               List<String> vpcSecurityGroupIds, Boolean multiAZ,
                                               Integer automatedRetention, Boolean publiclyAccessible,
                                               Caller caller) {
        Cluster cluster = requireCluster(clusterIdentifier);
        rejectPausedCluster(cluster);
        RedshiftClusterSettings.requireANode(numberOfNodes);
        validateAutomatedRetention(nodeType == null ? cluster.getNodeType() : nodeType,
                automatedRetention == null ? cluster.getAutomatedSnapshotRetentionPeriod() : automatedRetention);
        boolean parameterGroupChanged = clusterParameterGroupName != null && !clusterParameterGroupName.isBlank();
        if (parameterGroupChanged) {
            requireParameterGroup(clusterParameterGroupName);
        }

        boolean passwordChanged = masterUserPassword != null && !masterUserPassword.isBlank();
        boolean securityGroupsChanged = vpcSecurityGroupIds != null && !vpcSecurityGroupIds.isEmpty();
        // alterUserPassword runs before any mutation of the cluster object (a live reference
        // from HybridStorage, not a copy); if it throws, no metadata has been changed yet.
        if (passwordChanged && cluster.getMasterPasswordSecretArn() != null && checks(caller)) {
            String previousPassword = cluster.getMasterPassword();
            refusedAs("UnauthorizedOperation", 400, () -> {
                secretAccess.replaceValue(caller, RedshiftManagedSecretAccess.REDSHIFT,
                        cluster.getMasterPasswordSecretArn(), regionResolver.getRegion(), () -> {
                            changeMasterPassword(cluster, masterUserPassword);
                            return managedMasterSecret(cluster, masterUserPassword);
                        }, () -> changeMasterPassword(cluster, previousPassword));
                return null;
            });
        } else if (passwordChanged) {
            changeMasterPassword(cluster, masterUserPassword);
            updateManagedMasterSecret(cluster, masterUserPassword);
        }

        // NodeType and NumberOfNodes only update metadata: they do not resize the underlying Postgres container.
        String previousNodeType = cluster.getNodeType();
        int previousNodes = cluster.getNumberOfNodes();
        if (nodeType != null && !nodeType.isBlank()) {
            cluster.setNodeType(nodeType);
        }
        if (numberOfNodes != null) {
            cluster.setNumberOfNodes(numberOfNodes);
        }
        if (!Objects.equals(cluster.getNodeType(), previousNodeType)
                || cluster.getNumberOfNodes() != previousNodes) {
            cluster.setLastResize(completedResize(cluster.getNodeType(), cluster.getNumberOfNodes(),
                    "ClassicResize"));
        }
        if (parameterGroupChanged) {
            cluster.setClusterParameterGroupName(clusterParameterGroupName);
            cluster.setUserActivityLoggingEnabled(userActivityLoggingEnabled(clusterParameterGroupName));
        }
        if (vpcSecurityGroupIds != null && !vpcSecurityGroupIds.isEmpty()) {
            cluster.setVpcSecurityGroupIds(vpcSecurityGroupIds);
        }
        if (multiAZ != null) {
            cluster.setMultiAZ(multiAZ);
        }
        if (publiclyAccessible != null) {
            cluster.setPubliclyAccessible(publiclyAccessible);
        }
        if (automatedRetention != null) {
            if (cluster.getAutomatedSnapshotRetentionPeriod() == 0 && automatedRetention > 0) {
                cluster.setAutomatedSnapshotAnchor(Instant.now());
            }
            cluster.setAutomatedSnapshotRetentionPeriod(automatedRetention);
        }

        clusters.put(clusterIdentifier, cluster);
        clusters.flush();
        registerAuditLogging(clusters.accountId(), cluster);
        if (passwordChanged) {
            emitEvent(RedshiftEventCatalog.ADMIN_CREDENTIALS_UPDATED, clusterIdentifier,
                    "Your admin credentials for your Amazon Redshift cluster: " + clusterIdentifier
                            + " were updated at " + eventTime() + ".");
        }
        if (parameterGroupChanged) {
            emitEvent(RedshiftEventCatalog.CLUSTER_PARAMETER_GROUP_CHANGED, clusterIdentifier,
                    "Your Amazon Redshift cluster " + clusterIdentifier + " was modified to use parameter group "
                            + clusterParameterGroupName + " at " + eventTime() + ".");
        }
        if (securityGroupsChanged) {
            emitEvent(RedshiftEventCatalog.CLUSTER_SECURITY_GROUPS_UPDATED, clusterIdentifier,
                    "VPC security groups for cluster " + clusterIdentifier + " updated at " + eventTime() + ".");
        }
        return cluster;
    }

    /**
     * The number of nodes that a ModifyCluster naming {@code clusterType} gives the cluster; null leaves it as it is.
     *
     * @throws AwsException {@code InvalidParameterValue} for a type and a number that do not go together
     */
    public Integer nodesToModify(String clusterIdentifier, String clusterType, Integer numberOfNodes) {
        return RedshiftClusterSettings.nodesToModify(clusterType, numberOfNodes,
                requireCluster(clusterIdentifier).getNumberOfNodes());
    }

    /** Stores the settings that are given and leaves the rest of the cluster as it is. */
    public Cluster applyClusterSettings(String clusterIdentifier, RedshiftClusterSettings settings) {
        return mutateCluster(clusterIdentifier, () -> {
            Cluster cluster = requireCluster(clusterIdentifier);
            rejectPausedCluster(cluster);
            if (settings.encrypted() != null) {
                cluster.setEncrypted(settings.encrypted());
            }
            if (settings.kmsKeyId() != null) {
                cluster.setKmsKeyId(settings.kmsKeyId());
            }
            if (settings.preferredMaintenanceWindow() != null) {
                cluster.setPreferredMaintenanceWindow(settings.preferredMaintenanceWindow());
            }
            if (settings.allowVersionUpgrade() != null) {
                cluster.setAllowVersionUpgrade(settings.allowVersionUpgrade());
            }
            if (settings.enhancedVpcRouting() != null) {
                cluster.setEnhancedVpcRouting(settings.enhancedVpcRouting());
            }
            if (settings.availabilityZone() != null) {
                cluster.setAvailabilityZone(settings.availabilityZone());
            }
            if (settings.availabilityZoneRelocation() != null) {
                cluster.setAvailabilityZoneRelocation(settings.availabilityZoneRelocation());
            }
            if (settings.maintenanceTrackName() != null) {
                cluster.setMaintenanceTrackName(settings.maintenanceTrackName());
            }
            if (settings.numberOfNodes() != null) {
                cluster.setNumberOfNodes(settings.numberOfNodes());
            }
            if (settings.clusterVersion() != null) {
                cluster.setClusterVersion(settings.clusterVersion());
            }
            clusters.put(clusterIdentifier, cluster);
            clusters.flush();
            return cluster;
        });
    }

    public Cluster modifyClusterIamRoles(String clusterIdentifier, List<String> addIamRoles,
                                                      List<String> removeIamRoles) {
        return modifyClusterIamRoles(clusterIdentifier, addIamRoles, removeIamRoles, null);
    }

    public Cluster modifyClusterIamRoles(String clusterIdentifier, List<String> addIamRoles,
                                                      List<String> removeIamRoles, String defaultIamRoleArn) {
        return mutateCluster(clusterIdentifier, () -> modifyClusterIamRolesLocked(clusterIdentifier,
                addIamRoles, removeIamRoles, defaultIamRoleArn));
    }

    private Cluster modifyClusterIamRolesLocked(String clusterIdentifier, List<String> addIamRoles,
                                                      List<String> removeIamRoles, String defaultIamRoleArn) {
        Cluster cluster = requireCluster(clusterIdentifier);

        // Validate every ARN before mutating: the cluster object is a live reference from HybridStorage.
        addIamRoles.forEach(RedshiftService::requireIamRoleArn);
        removeIamRoles.forEach(RedshiftService::requireIamRoleArn);

        Set<String> roles = new LinkedHashSet<>(cluster.getIamRoleArns());
        roles.addAll(addIamRoles);
        roles.removeAll(removeIamRoles);
        String defaultRole = defaultIamRoleArn == null ? cluster.getDefaultIamRoleArn() : defaultIamRoleArn;
        if (defaultIamRoleArn == null && !roles.contains(defaultRole)) {
            defaultRole = null;
        }
        defaultRole = validateDefaultIamRole(defaultRole, List.copyOf(roles));
        cluster.setIamRoleArns(List.copyOf(roles));
        cluster.setDefaultIamRoleArn(defaultRole);

        proxyManager.updateIamRoles(relayKey(clusters.accountId(), clusterIdentifier), cluster.getIamRoleArns(), defaultRole);
        clusters.put(clusterIdentifier, cluster);
        clusters.flush();
        registerAuditLogging(clusters.accountId(), cluster);
        return cluster;
    }

    private static String validateDefaultIamRole(String defaultIamRoleArn, List<String> iamRoleArns) {
        if (defaultIamRoleArn == null || defaultIamRoleArn.isBlank()) {
            return null;
        }
        requireIamRoleArn(defaultIamRoleArn);
        if (!iamRoleArns.contains(defaultIamRoleArn)) {
            throw new AwsException("InvalidParameterValue",
                    "Default IAM role must be associated with the cluster: " + defaultIamRoleArn, 400);
        }
        return defaultIamRoleArn;
    }

    private static void requireIamRoleArn(String arn) {
        AwsArnUtils.Arn parsed;
        try {
            parsed = AwsArnUtils.parse(arn);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterValue", "Invalid IAM role ARN: " + arn, 400);
        }
        if (!"iam".equals(parsed.service()) || !parsed.resource().startsWith(IamResourceType.ROLE.prefix())) {
            throw new AwsException("InvalidParameterValue", "Not an IAM role ARN: " + arn, 400);
        }
    }

    private void changeMasterPassword(Cluster cluster, String password) {
        String clusterIdentifier = cluster.getClusterIdentifier();
        containerManager.alterUserPassword(clusters.accountId(), clusterIdentifier, cluster.getMasterUsername(),
                password);
        cluster.setMasterPassword(password);
        // Keep the proxy's password check in sync so new connections use the new secret.
        proxyManager.updateMasterPassword(relayKey(clusters.accountId(), clusterIdentifier), password);
    }

    private void updateManagedMasterSecret(Cluster cluster, String password) {
        if (cluster.getMasterPasswordSecretArn() == null || secretsManagerService == null) {
            return;
        }
        secretsManagerService.putSecretValue(cluster.getMasterPasswordSecretArn(),
                        managedMasterSecret(cluster, password), null, null, regionResolver.getRegion(),
                        List.of("AWSCURRENT"));
    }

    private String managedMasterSecret(Cluster cluster, String password) {
        try {
            return objectMapper.createObjectNode()
                    .put("engine", "redshift")
                    .put("username", cluster.getMasterUsername())
                    .put("password", password)
                    .put("host", cluster.getEndpoint() == null ? "" : cluster.getEndpoint().getAddress())
                    .put("port", cluster.getEndpoint() == null ? 0 : cluster.getEndpoint().getPort())
                    .put("dbname", CLUSTER_DB_NAME)
                    .toString();
        } catch (RuntimeException e) {
            throw new AwsException("InternalFailure", "Failed to encode managed master secret", 500);
        }
    }

    @Override
    public boolean supports(String secretArn, String region) {
        if (!AwsArnUtils.isArn(secretArn) || !region.equals(AwsArnUtils.parse(secretArn).region())) {
            return false;
        }
        return clusters.scanAllAccountEntries(key -> true).stream()
                .anyMatch(entry -> secretArn.equals(entry.value().getMasterPasswordSecretArn()));
    }

    @Override
    public void rotate(String secretArn, String region, ManagedSecretRotator.Rotation rotation) {
        AccountAwareStorageBackend.AccountEntry<Cluster> entry = clusters.scanAllAccountEntries(key -> true).stream()
                .filter(candidate -> secretArn.equals(candidate.value().getMasterPasswordSecretArn()))
                .findFirst()
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "The Redshift cluster for this managed secret no longer exists.", 400));
        withResourceLock(entry.accountId(), RedshiftResourceType.CLUSTER.stem(), entry.key(), () -> mutate(() -> {
            Cluster cluster = clusters.getForAccount(entry.accountId(), entry.key())
                    .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                            "The Redshift cluster for this managed secret no longer exists.", 400));
            if (!secretArn.equals(cluster.getMasterPasswordSecretArn())) {
                throw new AwsException("ResourceNotFoundException",
                        "The Redshift cluster for this managed secret no longer exists.", 400);
            }
            if (!"available".equals(cluster.getClusterStatus())) {
                throw new AwsException("InvalidRequestException",
                        "The Redshift cluster must be available to rotate its master password.", 400);
            }
            String oldPassword = cluster.getMasterPassword();
            String newPassword = RandomPasswordGenerator.generate(objectMapper.createObjectNode()
                    .put("ExcludeCharacters", "'\"/@\\"));
            rotation.commit(() -> {
                containerManager.alterUserPassword(entry.accountId(), cluster.getClusterIdentifier(),
                        cluster.getMasterUsername(), newPassword);
                proxyManager.updateMasterPassword(
                        relayKey(entry.accountId(), cluster.getClusterIdentifier()), newPassword);
                cluster.setMasterPassword(newPassword);
                clusters.putForAccount(entry.accountId(), cluster.getClusterIdentifier(), cluster);
                clusters.flush();
                return managedMasterSecret(cluster, newPassword);
            }, () -> {
                containerManager.alterUserPassword(entry.accountId(), cluster.getClusterIdentifier(),
                        cluster.getMasterUsername(), oldPassword);
                proxyManager.updateMasterPassword(
                        relayKey(entry.accountId(), cluster.getClusterIdentifier()), oldPassword);
                cluster.setMasterPassword(oldPassword);
                clusters.putForAccount(entry.accountId(), cluster.getClusterIdentifier(), cluster);
                clusters.flush();
            });
            return null;
        }));
    }

    @Override
    public void reserve(String secretArn, String region) {
        AccountAwareStorageBackend.AccountEntry<Cluster> entry = clusters.scanAllAccountEntries(key -> true).stream()
                .filter(candidate -> secretArn.equals(candidate.value().getMasterPasswordSecretArn()))
                .findFirst()
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "The Redshift cluster for this managed secret no longer exists.", 400));
        ResourceKey key = new ResourceKey(entry.accountId(), RedshiftResourceType.CLUSTER.stem(), entry.key());
        withResourceLock(entry.accountId(), RedshiftResourceType.CLUSTER.stem(), entry.key(), () -> {
            Cluster cluster = clusters.getForAccount(entry.accountId(), entry.key())
                    .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                            "The Redshift cluster for this managed secret no longer exists.", 400));
            if (!secretArn.equals(cluster.getMasterPasswordSecretArn())) {
                throw new AwsException("ResourceNotFoundException",
                        "The Redshift cluster for this managed secret no longer exists.", 400);
            }
            if (!"available".equals(cluster.getClusterStatus())) {
                throw new AwsException("InvalidRequestException",
                        "The Redshift cluster must be available to rotate its master password.", 400);
            }
            if (managedRotationReservations.putIfAbsent(secretArn, key) != null) {
                throw new AwsException("InvalidRequestException",
                        "The cluster's managed master password is already being rotated.", 400);
            }
            return null;
        });
    }

    @Override
    public void release(String secretArn, String region) {
        ResourceKey key = managedRotationReservations.get(secretArn);
        if (key != null) {
            withLockUnchecked(key, () -> {
                managedRotationReservations.remove(secretArn, key);
                return null;
            });
        }
    }

    public Cluster describeLoggingStatus(String clusterIdentifier) {
        return requireCluster(clusterIdentifier);
    }

    public Cluster enableLogging(String clusterIdentifier, String bucketName, String s3KeyPrefix,
                                              String logDestinationType, List<String> logExports) {
        return enableLogging(clusterIdentifier, bucketName, s3KeyPrefix, logDestinationType, logExports, null, null);
    }

    public Cluster enableLogging(String clusterIdentifier, String bucketName, String s3KeyPrefix,
                                              String logDestinationType, List<String> logExports,
                                              String s3TableKmsKeyId, String s3TableGranularity) {
        return mutateCluster(clusterIdentifier, () -> enableLoggingLocked(clusterIdentifier, bucketName,
                s3KeyPrefix, logDestinationType, logExports, s3TableKmsKeyId, s3TableGranularity));
    }

    private Cluster enableLoggingLocked(String clusterIdentifier, String bucketName, String s3KeyPrefix,
                                              String logDestinationType, List<String> logExports,
                                              String s3TableKmsKeyId, String s3TableGranularity) {
        Cluster cluster = requireCluster(clusterIdentifier);

        String destination = "s3";
        if (logDestinationType != null && !logDestinationType.isBlank()) {
            destination = logDestinationType.trim().toLowerCase();
            if (!List.of("cloudwatch", "s3", "s3table").contains(destination)) {
                throw new AwsException("InvalidParameterValue",
                        "LogDestinationType must be one of: cloudwatch, s3, s3table", 400);
            }
        }

        boolean cloudWatch = "cloudwatch".equals(destination);
        boolean s3Table = "s3table".equals(destination);
        if (s3Table && s3TableGranularity != null
                && !List.of("cluster", "account").contains(s3TableGranularity)) {
            throw new AwsException("InvalidParameterValue",
                    "S3TableGranularity must be cluster or account", 400);
        }
        if (!s3Table && (s3TableKmsKeyId != null || s3TableGranularity != null)) {
            throw new AwsException("InvalidParameterCombination",
                    "S3-table logging settings are valid only when LogDestinationType is s3table", 400);
        }
        if (!cloudWatch && !s3Table) {
            if (bucketName == null || bucketName.isBlank()) {
                throw new AwsException("InvalidParameterValue", "BucketName is required for an S3 log destination", 400);
            }
            if (s3KeyPrefix != null && s3KeyPrefix.startsWith("/")) {
                throw new AwsException("InvalidS3KeyPrefixFault",
                        "The S3 key prefix cannot start with a forward slash (/)", 400);
            }
            validateS3BucketLogging(clusters.accountId(), cluster, bucketName, s3KeyPrefix, regionResolver.getRegion());
        }
        cluster.setLoggingEnabled(true);
        cluster.setLoggingGeneration(cluster.getLoggingGeneration() + 1);
        cluster.setLoggingBucketName(cloudWatch || s3Table ? null : bucketName);
        cluster.setLoggingDestinationType(destination);
        cluster.setLoggingRegion(regionResolver.getRegion());
        cluster.setLoggingExports(logExports == null || logExports.isEmpty() ? null : List.copyOf(logExports));
        cluster.setLoggingS3KeyPrefix(cloudWatch || s3Table ? null : s3KeyPrefix);
        cluster.setLoggingS3TableKmsKeyId(s3Table ? s3TableKmsKeyId : null);
        cluster.setLoggingS3TableGranularity(s3Table ? s3TableGranularity : null);
        clusters.put(clusterIdentifier, cluster);
        clusters.flush();
        registerAuditLogging(clusters.accountId(), cluster);
        return cluster;
    }

    private void validateS3BucketLogging(String accountId, Cluster cluster, String bucketName,
                                        String s3KeyPrefix, String region) {
        if (s3Service == null) {
            return;
        }
        if (!s3Service.bucketExists(bucketName)) {
            throw new AwsException("BucketNotFoundFault",
                    "Could not find the specified S3 bucket", 400);
        }
        String partition = s3Service.bucketPartition(bucketName);
        String sampleKey = RedshiftAuditLogPublisher.s3DeliveryKey(s3KeyPrefix, accountId, region,
                cluster.getClusterIdentifier(), "connectionlog", Instant.now());
        String bucketArn = S3ResourceArns.bucket(partition, bucketName);
        String objectArn = S3ResourceArns.object(partition, bucketName, sampleKey);
        String clusterArn = AwsArnUtils.Arn.of("redshift", region, accountId,
                RedshiftResourceType.CLUSTER.prefix() + cluster.getClusterIdentifier()).toString();
        Map<String, List<String>> requestKeys = IamConditionContextResolver.regionCalledContext(region);

        List<String> actions = IamAuthorizedActions.grantedTo("redshift", "s3");
        boolean granted = !actions.isEmpty() && actions.stream()
                .allMatch(action -> serviceCallAuthorizer.authorize("redshift", action,
                        S3ResourceArns.isOnObject(action) ? objectArn : bucketArn, clusterArn, accountId,
                        requestKeys) == Decision.ALLOW);
        if (!granted) {
            throw new AwsException("InsufficientS3BucketPolicyFault",
                    "The cluster does not have read bucket or put object permissions on the S3 bucket specified when enabling logging.", 400);
        }
    }

    public void recordAuditDeliveryOutcome(String accountId, String clusterIdentifier, long generation,
                                           Instant timestamp, boolean success, String failureMessage) {
        try {
            withResourceLock(accountId, RedshiftResourceType.CLUSTER.stem(), clusterIdentifier, () -> mutate(() -> {
                Optional<Cluster> existing = clusters.getForAccount(accountId, clusterIdentifier);
                if (existing.isEmpty()) {
                    return null;
                }
                Cluster cluster = existing.get();
                if (!cluster.isLoggingEnabled() || cluster.getLoggingGeneration() != generation) {
                    return null;
                }
                if (success) {
                    cluster.setLastSuccessfulDeliveryTime(timestamp);
                } else {
                    cluster.setLastFailureTime(timestamp);
                    cluster.setLastFailureMessage(failureMessage);
                }
                clusters.putForAccount(accountId, clusterIdentifier, cluster);
                clusters.flush();
                return null;
            }));
        } catch (Exception e) {
            LOG.warnv(e, "Failed to record audit delivery outcome for cluster {0}", clusterIdentifier);
        }
    }

    public Cluster disableLogging(String clusterIdentifier) {
        return mutateCluster(clusterIdentifier, () -> disableLoggingLocked(clusterIdentifier));
    }

    private Cluster disableLoggingLocked(String clusterIdentifier) {
        Cluster cluster = requireCluster(clusterIdentifier);
        cluster.setLoggingEnabled(false);
        cluster.setLoggingGeneration(cluster.getLoggingGeneration() + 1);
        cluster.setLoggingBucketName(null);
        cluster.setLoggingS3KeyPrefix(null);
        cluster.setLoggingDestinationType(null);
        cluster.setLoggingRegion(null);
        cluster.setLoggingExports(null);
        cluster.setLoggingS3TableKmsKeyId(null);
        cluster.setLoggingS3TableGranularity(null);
        cluster.setLastSuccessfulDeliveryTime(null);
        cluster.setLastFailureTime(null);
        cluster.setLastFailureMessage(null);
        clusters.put(clusterIdentifier, cluster);
        clusters.flush();
        registerAuditLogging(clusters.accountId(), cluster);
        return cluster;
    }

    /**
     * Refuses what {@link #pauseCluster} refuses, for an update that pauses the cluster once it keeps its automated
     * snapshots for {@code automatedRetention} days.
     */
    public void requirePausable(String clusterIdentifier, int automatedRetention) {
        clusterInState(clusterIdentifier, "available");
        rejectPauseWithoutSnapshots(automatedRetention);
    }

    private static void rejectPauseWithoutSnapshots(int automatedRetention) {
        if (automatedRetention == 0) {
            throw new AwsException("InvalidClusterState",
                    "Clusters with automated snapshots disabled cannot be paused", 400);
        }
    }

    public Cluster resizeCluster(String clusterIdentifier, String clusterType, String nodeType,
                                 Integer numberOfNodes, Boolean classic) {
        return mutateCluster(clusterIdentifier, () -> {
            Cluster cluster = clusterInState(clusterIdentifier, "available");
            String normalizedClusterType = requireResizable(clusterType, numberOfNodes);
            String normalizedNodeType = nodeType == null || nodeType.isBlank() ? null : nodeType;

            if (normalizedClusterType == null && normalizedNodeType == null && numberOfNodes == null) {
                throw new AwsException("UnsupportedOptionFault",
                        "At least one of ClusterType, NodeType, or NumberOfNodes must be specified", 400);
            }

            int currentNodes = cluster.getNumberOfNodes();
            int targetNodes;
            if (RedshiftClusterCatalog.SINGLE_NODE.equals(normalizedClusterType)) {
                targetNodes = 1;
            } else if (RedshiftClusterCatalog.MULTI_NODE.equals(normalizedClusterType)) {
                if (numberOfNodes != null) {
                    targetNodes = numberOfNodes;
                } else if (currentNodes >= 2) {
                    targetNodes = currentNodes;
                } else {
                    throw new AwsException("UnsupportedOptionFault",
                            "NumberOfNodes is required for a multi-node cluster", 400);
                }
            } else {
                targetNodes = numberOfNodes != null ? numberOfNodes : currentNodes;
            }

            String targetNodeType = normalizedNodeType != null ? normalizedNodeType : cluster.getNodeType();
            if (Objects.equals(targetNodeType, cluster.getNodeType()) && targetNodes == currentNodes) {
                throw new AwsException("UnsupportedOptionFault",
                        "Requested cluster configuration matches current cluster configuration", 400);
            }
            validateAutomatedRetention(targetNodeType, cluster.getAutomatedSnapshotRetentionPeriod());

            ResizeStatus resize = completedResize(targetNodeType, targetNodes,
                    Boolean.TRUE.equals(classic) ? "ClassicResize" : "ElasticResize");

            cluster.setNodeType(targetNodeType);
            cluster.setNumberOfNodes(targetNodes);
            cluster.setLastResize(resize);
            clusters.put(clusterIdentifier, cluster);
            clusters.flush();
            return cluster;
        });
    }

    private static String requireResizable(String clusterType, Integer numberOfNodes) {
        String normalizedClusterType = clusterType == null || clusterType.isBlank() ? null : clusterType;
        boolean single = RedshiftClusterCatalog.SINGLE_NODE.equals(normalizedClusterType);
        boolean multi = RedshiftClusterCatalog.MULTI_NODE.equals(normalizedClusterType);
        if (normalizedClusterType != null && !single && !multi) {
            throw new AwsException("UnsupportedOptionFault",
                    "Unsupported cluster type: " + normalizedClusterType, 400);
        }
        if (numberOfNodes != null && numberOfNodes < 1) {
            throw new AwsException("UnsupportedOptionFault", "NumberOfNodes must be at least 1", 400);
        }
        if (single && numberOfNodes != null && numberOfNodes != 1) {
            throw new AwsException("UnsupportedOptionFault",
                    "A single-node cluster must have exactly 1 node", 400);
        }
        if (multi && numberOfNodes != null && numberOfNodes < 2) {
            throw new AwsException("UnsupportedOptionFault",
                    "A multi-node cluster must have at least 2 nodes", 400);
        }
        return normalizedClusterType;
    }

    private static ResizeStatus completedResize(String targetNodeType, int targetNodes, String resizeType) {
        ResizeStatus resize = new ResizeStatus();
        resize.setTargetNodeType(targetNodeType);
        resize.setTargetNumberOfNodes(targetNodes);
        resize.setTargetClusterType(targetNodes == 1 ? RedshiftClusterCatalog.SINGLE_NODE
                : RedshiftClusterCatalog.MULTI_NODE);
        resize.setStatus("SUCCEEDED");
        resize.setResizeType(resizeType);
        resize.setMessage("Resize completed.");
        resize.setAllowCancelResize(false);
        resize.setDataTransferProgressPercent(100.0);
        return resize;
    }

    public ResizeStatus describeResize(String clusterIdentifier) {
        Cluster cluster = requireCluster(clusterIdentifier);
        ResizeStatus resize = cluster.getLastResize();
        if (resize == null) {
            throw new AwsException("ResizeNotFound",
                    "Resize not found for cluster " + clusterIdentifier, 404);
        }
        return resize;
    }

    public ResizeStatus cancelResize(String clusterIdentifier) {
        return mutateCluster(clusterIdentifier, () -> {
            Cluster cluster = requireCluster(clusterIdentifier);
            ResizeStatus resize = cluster.getLastResize();
            if (resize == null) {
                throw new AwsException("ResizeNotFound",
                        "Resize not found for cluster " + clusterIdentifier, 404);
            }
            if (!"resizing".equals(cluster.getClusterStatus()) || !"IN_PROGRESS".equals(resize.getStatus())) {
                throw new AwsException("InvalidClusterState",
                        "Cluster " + clusterIdentifier + " is not currently resizing", 400);
            }
            if (!resize.isAllowCancelResize()) {
                throw new AwsException("UnsupportedOperation",
                        "Resize cannot be canceled for cluster " + clusterIdentifier, 400);
            }
            resize.setStatus("CANCELLING");
            resize.setAllowCancelResize(false);
            resize.setMessage("Resize cancelling.");
            cluster.setClusterStatus("available");
            clusters.put(clusterIdentifier, cluster);
            clusters.flush();
            return resize;
        });
    }

    public Cluster pauseCluster(String clusterIdentifier) {
        return mutateCluster(clusterIdentifier, () -> {
            Cluster cluster = clusterInState(clusterIdentifier, "available");
            rejectPauseWithoutSnapshots(cluster.getAutomatedSnapshotRetentionPeriod());
            String accountId = clusters.accountId();
            try {
                proxyManager.stopProxy(relayKey(accountId, clusterIdentifier));
            } catch (RuntimeException failure) {
                LOG.warnv(failure, "Failed to stop auth proxy while pausing cluster {0}", clusterIdentifier);
                persistClusterWithoutBackend(cluster, "unavailable");
                throw new AwsException("InternalFailure", "Failed to stop auth proxy for cluster "
                        + clusterIdentifier, 500);
            }
            try {
                containerManager.pause(accountId, clusterIdentifier);
                persistClusterWithoutBackend(cluster, "paused");
                return cluster;
            } catch (RuntimeException failure) {
                boolean restored = false;
                try {
                    RedshiftContainerHandle handle = containerManager.resume(accountId, clusterIdentifier,
                            cluster.getMasterUsername(), CLUSTER_DB_NAME);
                    startResumedProxy(accountId, cluster, handle);
                    cluster.setClusterStatus("available");
                    restored = true;
                } catch (RuntimeException rollbackFailure) {
                    LOG.warnv(rollbackFailure, "Failed to restore cluster {0} after unsuccessful pause", clusterIdentifier);
                }
                if (restored) {
                    clusters.put(clusterIdentifier, cluster);
                    clusters.flush();
                } else {
                    persistClusterWithoutBackend(cluster, "unavailable");
                }
                LOG.warnv(failure, "Failed to pause Redshift cluster {0}", clusterIdentifier);
                throw new AwsException("InternalFailure", "Failed to pause cluster " + clusterIdentifier, 500);
            }
        });
    }

    public Cluster resumeCluster(String clusterIdentifier) {
        return mutateCluster(clusterIdentifier, () -> {
            Cluster cluster = clusterInState(clusterIdentifier, "paused");
            String accountId = clusters.accountId();
            try {
                startAgain(accountId, cluster);
                return cluster;
            } catch (RuntimeException failure) {
                cluster.setClusterStatus("paused");
                try {
                    proxyManager.stopProxy(relayKey(accountId, clusterIdentifier));
                } catch (RuntimeException rollbackFailure) {
                    LOG.warnv(rollbackFailure, "Failed to stop proxy during resume rollback for cluster {0}", clusterIdentifier);
                    cluster.setClusterStatus("unavailable");
                }
                try {
                    containerManager.pause(accountId, clusterIdentifier);
                } catch (RuntimeException rollbackFailure) {
                    LOG.warnv(rollbackFailure, "Failed to return cluster {0} to paused state", clusterIdentifier);
                    cluster.setClusterStatus("unavailable");
                }
                persistClusterWithoutBackend(cluster, cluster.getClusterStatus());
                if (failure instanceof AwsException awsFailure) {
                    throw awsFailure;
                }
                LOG.warnv(failure, "Failed to resume Redshift cluster {0}", clusterIdentifier);
                throw new AwsException("InternalFailure", "Failed to resume cluster " + clusterIdentifier, 500);
            }
        });
    }

    /** Starts the cluster's stopped container with its proxy and stores the cluster as available. */
    private void startAgain(String accountId, Cluster cluster) {
        RedshiftContainerHandle handle = containerManager.resume(accountId, cluster.getClusterIdentifier(),
                cluster.getMasterUsername(), CLUSTER_DB_NAME);
        startResumedProxy(accountId, cluster, handle);
        cluster.setClusterStatus("available");
        clusters.put(cluster.getClusterIdentifier(), cluster);
        clusters.flush();
        registerAuditLogging(accountId, cluster);
        if (autoCopyConsumer != null) {
            autoCopyConsumer.markReconcile();
        }
    }

    private void persistClusterWithoutBackend(Cluster cluster, String status) {
        cluster.setClusterStatus(status);
        cluster.setContainerHost(null);
        cluster.setContainerPort(0);
        clusters.put(cluster.getClusterIdentifier(), cluster);
        clusters.flush();
    }

    private Cluster clusterInState(String identifier, String requiredState) {
        Cluster cluster = requireCluster(identifier);
        if (!requiredState.equals(cluster.getClusterStatus())) {
            throw new AwsException("InvalidClusterState", "Cluster " + identifier
                    + " must be " + requiredState + " for this operation", 400);
        }
        return cluster;
    }

    /** One that a stop of Floci interrupted, or that could not be made, may have only a part of its snapshot. */
    private static void rejectUnfinishedCluster(Cluster cluster) {
        if ("creating".equals(cluster.getClusterStatus()) || "failed".equals(cluster.getClusterStatus())) {
            throw new AwsException("InvalidClusterState", "Cluster " + cluster.getClusterIdentifier()
                    + " is " + cluster.getClusterStatus() + " and may not have all its data", 400);
        }
    }

    private static void rejectPausedCluster(Cluster cluster) {
        if ("paused".equals(cluster.getClusterStatus())) {
            throw new AwsException("InvalidClusterState", "Cluster " + cluster.getClusterIdentifier()
                    + " must be resumed before this operation", 400);
        }
    }

    private void startResumedProxy(String accountId, Cluster cluster, RedshiftContainerHandle handle) {
        int port = cluster.getProxyPort() > 0 ? cluster.getProxyPort() : allocateProxyPort();
        usedPorts.add(port);
        cluster.setProxyPort(port);
        Endpoint endpoint = cluster.getEndpoint() != null ? cluster.getEndpoint() : proxyEndpoint(port);
        String password = cluster.getMasterPassword() != null ? cluster.getMasterPassword() : "admin";
        proxyManager.startProxy(relayKey(accountId, cluster.getClusterIdentifier()), port,
                handle.getHost(), handle.getPort(), endpoint.getAddress(), cluster.getMasterUsername(), password,
                CLUSTER_DB_NAME, passwordValidatorFor(accountId, cluster.getClusterIdentifier()),
                cluster.getIamRoleArns(), cluster.getDefaultIamRoleArn(),
                clusterArn(accountId, cluster));
        cluster.setContainerHost(handle.getHost());
        cluster.setContainerPort(handle.getPort());
        cluster.setEndpoint(endpoint);
    }

    public Cluster rebootCluster(String clusterIdentifier) {
        return mutateCluster(clusterIdentifier, () -> rebootClusterLocked(clusterIdentifier));
    }

    /**
     * Restarts the cluster's own container, so its databases, users and grants stay. A cluster that does not come back
     * keeps its container and can be rebooted again.
     */
    private Cluster rebootClusterLocked(String clusterIdentifier) {
        Cluster cluster = requireCluster(clusterIdentifier);
        rejectPausedCluster(cluster);
        rejectUnfinishedCluster(cluster);
        String accountId = clusters.accountId();
        try {
            proxyManager.stopProxy(relayKey(accountId, clusterIdentifier));
            containerManager.pause(accountId, clusterIdentifier);
            startAgain(accountId, cluster);
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "Failed to reboot Redshift cluster {0}; its container is kept", clusterIdentifier);
            try {
                proxyManager.stopProxy(relayKey(accountId, clusterIdentifier));
            } catch (RuntimeException cleanupFailure) {
                LOG.warnv(cleanupFailure, "Failed to stop proxy after the failed reboot of cluster {0}",
                        clusterIdentifier);
            }
            persistClusterWithoutBackend(cluster, "unavailable");
            throw failure instanceof AwsException refused ? refused : new AwsException("InternalFailure",
                    "Failed to reboot cluster " + clusterIdentifier + ": " + failure.getMessage(), 500);
        }
        emitEvent(RedshiftEventCatalog.CLUSTER_REBOOTED, clusterIdentifier, "Your Amazon Redshift cluster "
                + clusterIdentifier + " was rebooted at " + eventTime() + ".");
        return cluster;
    }

    // ── Snapshot Operations ──────────────────────────────────────────────────

    // AWS constrains a snapshot identifier to 1-255 characters, first a letter, then
    // letters, digits or single hyphens (no trailing or doubled hyphen). Enforcing that
    // here also keeps the value safe to splice into the dump file path below: '.', '/'
    // and '\' can never appear, so it cannot escape the account's dump directory.
    private static void validateSnapshotIdentifier(String id) {
        if (id == null || !id.matches("[a-zA-Z][a-zA-Z0-9-]{0,254}")
                || id.contains("--") || id.endsWith("-")) {
            throw new AwsException("InvalidParameterValue",
                    "SnapshotIdentifier must be 1-255 characters, start with a letter, and contain "
                    + "only letters, digits and non-consecutive hyphens", 400);
        }
    }

    /** Absolute, normalised directory of the account for the dumps this run writes and deletes. */
    private Path accountDumpDir(String accountId) {
        return dumpRoot(inMemory).resolve(accountId).normalize();
    }

    /**
     * The account's directory to read {@code storedPath} from. In memory mode a seeded record names a dump that another
     * run keeps in {@code <persistentPath>/redshift-dumps/<accountId>}.
     */
    private Path readDumpDir(String accountId, String storedPath) {
        Path stored = Paths.get(storedPath).toAbsolutePath().normalize();
        return MemoryRunDirectory.readFrom(accountDumpDir(accountId), dumpRoot(false).resolve(accountId).normalize(),
                stored::startsWith);
    }

    private Path dumpRoot(boolean inMemory) {
        return SnapshotDumpDirectories.root(config, DUMPS, inMemory);
    }

    /**
     * A stored {@code sqlDump} path is trusted only if it still resolves inside this account's
     * dump directory. Guards restore against a path persisted by an older, unvalidated
     * createSnapshot (or by a different account).
     */
    private boolean isTrustedDumpPath(String storedPath) {
        return isTrustedDumpPath(storedPath, clusters.accountId());
    }

    private boolean isTrustedDumpPath(String storedPath, String ownerAccount) {
        if (storedPath == null || storedPath.isBlank()) {
            return false;
        }
        return Paths.get(storedPath).toAbsolutePath().normalize().startsWith(readDumpDir(ownerAccount, storedPath));
    }

    public Snapshot createSnapshot(String snapshotIdentifier, String clusterIdentifier) {
        return createSnapshot(snapshotIdentifier, clusterIdentifier, null);
    }

    public Snapshot createSnapshot(String snapshotIdentifier, String clusterIdentifier, Map<String, String> tags) {
        return withResourceLock(RedshiftResourceType.CLUSTER.stem(), clusterIdentifier, () -> withResourceLock(RedshiftResourceType.SNAPSHOT.stem(), snapshotIdentifier,
                () -> createSnapshot(snapshotIdentifier, clusterIdentifier, null, tags)));
    }

    private Snapshot createSnapshot(String snapshotIdentifier, String clusterIdentifier, Integer retentionPeriod,
                                    Map<String, String> tags) {
        validateSnapshotIdentifier(snapshotIdentifier);
        return createSnapshot(clusters.accountId(), snapshotIdentifier, requireCluster(clusterIdentifier),
                retentionPeriod, Instant.now(), null, tags);
    }

    private Snapshot createSnapshot(String accountId, String snapshotIdentifier, Cluster cluster,
                                     Integer retentionPeriod, Instant now, Instant scheduledTime,
                                     Map<String, String> tags) {
        rejectPausedCluster(cluster);
        rejectUnfinishedCluster(cluster);
        validateSnapshotIdentifier(snapshotIdentifier);
        String clusterIdentifier = cluster.getClusterIdentifier();
        boolean shadowedByCopy = scheduledTime == null
                && snapshotCopies.get(regionalKey(snapshotIdentifier)).isPresent();
        if (shadowedByCopy || (scheduledTime == null ? snapshots.get(snapshotIdentifier)
                : snapshots.getForAccount(accountId, snapshotIdentifier)).isPresent()) {
            throw new AwsException("ClusterSnapshotAlreadyExists", "Snapshot " + snapshotIdentifier + " already exists", 400);
        }

        Snapshot snapshot = new Snapshot();
        snapshot.setSnapshotIdentifier(snapshotIdentifier);
        snapshot.setClusterIdentifier(clusterIdentifier);
        snapshot.setStatus("available");
        snapshot.setNodeType(cluster.getNodeType());
        snapshot.setNumberOfNodes(cluster.getNumberOfNodes());
        snapshot.setMasterUsername(cluster.getMasterUsername());
        snapshot.setMasterPassword(cluster.getMasterPassword());
        snapshot.setSnapshotArn(scheduledTime == null ? snapshotArn(clusterIdentifier, snapshotIdentifier)
                : AwsArnUtils.Arn.of("redshift", clusterRegion(cluster), accountId,
                        RedshiftResourceType.SNAPSHOT.prefix() + clusterIdentifier + "/" + snapshotIdentifier).toString());
        snapshot.setSnapshotCreateTime(now);
        snapshot.setManualSnapshotRetentionPeriod(retentionPeriod);
        snapshot.setSnapshotType(scheduledTime == null ? "manual" : "automated");
        snapshot.setScheduledTime(scheduledTime);
        snapshot.setClusterGeneration(cluster.getSnapshotGeneration());
        if (tags != null) {
            snapshot.setTags(new LinkedHashMap<>(tags));
        }
        if (scheduledTime != null) {
            snapshot.setAutomatedSnapshotRetentionPeriod(cluster.getAutomatedSnapshotRetentionPeriod());
        }
        if (cluster.getEndpoint() != null) {
            snapshot.setPort(cluster.getEndpoint().getPort());
        } else {
            snapshot.setPort(5439);
        }

        Path dumpDir = accountDumpDir(accountId);
        // Defence in depth: validateSnapshotIdentifier already rejects path separators,
        // but keep the containment check so the dump can never land outside the account dir.
        Path dumpFile = dumpDir.resolve(snapshotIdentifier + ".sql").normalize();
        if (!dumpFile.startsWith(dumpDir)) {
            throw new AwsException("InvalidParameterValue", "Invalid snapshot identifier", 400);
        }
        boolean finalSnapshot = retentionPeriod != null;
        String eventRegion = scheduledTime == null ? regionResolver.getRegion() : clusterRegion(cluster);
        emitSnapshotEvent(accountId, eventRegion,
                finalSnapshot ? RedshiftEventCatalog.FINAL_SNAPSHOT_STARTED : RedshiftEventCatalog.SNAPSHOT_STARTED,
                snapshotIdentifier, (finalSnapshot ? "The final snapshot '" : "A user snapshot '") + snapshotIdentifier
                        + "' for Amazon Redshift cluster '" + clusterIdentifier + "' started at " + eventTime() + ".");
        boolean committed = false;
        try {
            Files.createDirectories(dumpDir);
            containerManager.takeSnapshot(accountId, clusterIdentifier, cluster.getMasterUsername(), dumpFile);
            snapshot.setSqlDump(dumpFile.toString());
            if (scheduledTime == null) {
                snapshots.putAllAtomically(Map.of(snapshotIdentifier, snapshot));
            } else {
                snapshots.putAllAtomicallyForAccount(accountId, Map.of(snapshotIdentifier, snapshot));
            }
            committed = true;
            snapshots.flush();
        } catch (Exception e) {
            if (!committed) {
                try {
                    Files.deleteIfExists(dumpFile);
                } catch (IOException cleanupFailure) {
                    e.addSuppressed(cleanupFailure);
                }
            }
            emitSnapshotEvent(accountId, eventRegion,
                    finalSnapshot ? RedshiftEventCatalog.FINAL_SNAPSHOT_FAILED : RedshiftEventCatalog.SNAPSHOT_FAILED,
                    snapshotIdentifier, (finalSnapshot ? "The final snapshot '" : "The user snapshot '")
                            + snapshotIdentifier + "' for your Amazon Redshift cluster '" + clusterIdentifier
                            + "' failed at " + eventTime() + ".");
            if (e instanceof AwsException awsFailure) {
                throw awsFailure;
            }
            AwsException failure = new AwsException("InternalFailure",
                    "Failed to take snapshot for cluster " + clusterIdentifier + ": " + e.getMessage(), 500);
            failure.initCause(e);
            throw failure;
        }

        emitSnapshotEvent(accountId, eventRegion,
                finalSnapshot ? RedshiftEventCatalog.FINAL_SNAPSHOT_COMPLETED : RedshiftEventCatalog.SNAPSHOT_COMPLETED,
                snapshotIdentifier, (finalSnapshot ? "The final snapshot '" : "The user snapshot '")
                        + snapshotIdentifier + "' for your Amazon Redshift cluster '" + clusterIdentifier
                        + "' completed successfully at " + eventTime() + ".");
        return snapshot;
    }

    public List<Snapshot> describeSnapshots(String snapshotIdentifier, String clusterIdentifier) {
        if (snapshotIdentifier != null && !snapshotIdentifier.isBlank()) {
            Optional<Snapshot> snapshot = findSnapshot(snapshotIdentifier)
                    .filter(found -> takenFrom(found, clusterIdentifier));
            if (snapshot.isEmpty()) {
                throw new AwsException("ClusterSnapshotNotFound", "Snapshot " + snapshotIdentifier + " not found.", 404);
            }
            return List.of(snapshot.get());
        }
        List<Snapshot> visible = new ArrayList<>(snapshots.scan(k -> true));
        visible.removeIf(snapshot -> !isInRequestRegion(snapshot));
        // A copy in this Region stands in for the snapshot of the same name it was copied from.
        List<Snapshot> copies = copiesInRegion(regionResolver.getRegion());
        Set<String> copied = new LinkedHashSet<>();
        copies.forEach(copy -> copied.add(copy.getSnapshotIdentifier()));
        visible.removeIf(snapshot -> copied.contains(snapshot.getSnapshotIdentifier()));
        visible.addAll(copies);
        if (clusterIdentifier != null && !clusterIdentifier.isBlank()) {
            return visible.stream().filter(s -> clusterIdentifier.equals(s.getClusterIdentifier())).toList();
        }
        return visible;
    }

    /**
     * The storage key of the Regional record {@code name} in {@code region}: a snapshot copy, cluster parameter
     * group, subnet group, snapshot copy grant or snapshot schedule. Each is Regional, so the same name can be
     * used in each Region of an account.
     */
    static String regionalKey(String region, String name) {
        return region + KEY_SEPARATOR + name;
    }

    /** Separates the Region from the name in a {@link #regionalKey}. */
    private static final String KEY_SEPARATOR = "::";

    /**
     * Moves the cluster parameter groups, subnet groups, snapshot schedules and snapshot copy grants stored before
     * they became Regional from their bare name onto {@link #regionalKey} keys. They recorded no Region, and every
     * Region saw them. Each moves to the Region it shows it was made in, when it shows one: a subnet group to its
     * subnets' Region, a copy grant to its KMS key's. Any other moves to the default Region. Every other Region where
     * one of its account's clusters uses it gets a copy of its own, so those clusters keep finding it.
     */
    private void migrateLegacyRegionalRecords(
            Supplier<List<AccountAwareStorageBackend.AccountEntry<Cluster>>> persistedClusters) {
        migrateLegacyRegionalRecords(parameterGroups, ClusterParameterGroup::getParameterGroupName, group -> null,
                persistedClusters, Cluster::getClusterParameterGroupName, this::clusterRegion, (copy, region) -> { });
        migrateLegacyRegionalRecords(subnetGroups, ClusterSubnetGroup::getClusterSubnetGroupName,
                RedshiftService::regionOfSubnets, persistedClusters, Cluster::getClusterSubnetGroupName,
                this::clusterRegion, (copy, region) -> { });
        migrateLegacyRegionalRecords(snapshotSchedules, SnapshotSchedule::getScheduleIdentifier, schedule -> null,
                persistedClusters, Cluster::getSnapshotScheduleIdentifier, this::clusterRegion, (copy, region) -> { });
        migrateLegacyRegionalRecords(snapshotCopyGrants, SnapshotCopyGrant::getSnapshotCopyGrantName,
                RedshiftService::regionOfKey, persistedClusters, Cluster::getSnapshotCopyGrantName,
                Cluster::getSnapshotCopyDestinationRegion, this::useTheDefaultKeyOfItsRegion);
    }

    /** The Region of the zones EC2 placed a subnet group's subnets in, when they are all in one. */
    private static String regionOfSubnets(ClusterSubnetGroup group) {
        Map<String, String> zones = group.getSubnetZones();
        if (zones == null || zones.isEmpty()) {
            return null;
        }
        Set<String> regions = new LinkedHashSet<>();
        for (String zone : zones.values()) {
            String region = AvailabilityZoneIds.regionOf(zone);
            regions.add(region != null && Ec2Service.isModelledAvailabilityZone(region, zone) ? region : null);
        }
        return regions.size() == 1 ? regions.iterator().next() : null;
    }

    /** The Region of a copy grant's KMS key, when its key is a KMS ARN: a key is of one Region, the grant's. */
    private static String regionOfKey(SnapshotCopyGrant grant) {
        String key = grant.getKmsKeyId();
        if (!AwsArnUtils.isArnFor(key, "kms")) {
            return null;
        }
        String region = AwsArnUtils.parse(key).region();
        return region.isEmpty() ? null : region;
    }

    /**
     * A grant copied to {@code region} that holds another Region's AWS-managed Redshift key, the one a grant created
     * without {@code KmsKeyId} gets, holds {@code region}'s instead, as a grant created there would. A stored grant
     * records no difference between that key given and defaulted, so both are changed; any other key is kept.
     */
    private void useTheDefaultKeyOfItsRegion(SnapshotCopyGrant grant, String region) {
        String key = grant.getKmsKeyId();
        if (key == null || !AwsArnUtils.isArn(key)) {
            return;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(key);
        if ("kms".equals(arn.service()) && DEFAULT_SNAPSHOT_COPY_GRANT_KEY.equals(arn.resource())
                && !region.equals(arn.region())) {
            grant.setKmsKeyId(regionResolver.buildArn("kms", region, arn.accountId(), DEFAULT_SNAPSHOT_COPY_GRANT_KEY));
        }
    }

    /**
     * Moves {@code store}'s records without a Region in their key to the Region {@code regionMadeIn} gives, or to the
     * default Region. The clusters that use one name it through {@code nameUsed}, in the Region {@code regionOfUse}
     * gives, and each of those Regions gets a copy, which {@code forRegion} fits to it.
     */
    private <V> void migrateLegacyRegionalRecords(AccountAwareStorageBackend<V> store, Function<V, String> name,
                                                  Function<V, String> regionMadeIn,
                                                  Supplier<List<AccountAwareStorageBackend.AccountEntry<Cluster>>> persistedClusters,
                                                  Function<Cluster, String> nameUsed,
                                                  Function<Cluster, String> regionOfUse,
                                                  BiConsumer<V, String> forRegion) {
        Predicate<String> legacy = key -> !key.contains(KEY_SEPARATOR);
        List<AccountAwareStorageBackend.AccountEntry<V>> entries = store.scanAllAccountEntries(legacy);
        if (entries.isEmpty()) {
            return;
        }
        String defaultRegion = regionResolver.getDefaultRegion();
        Function<V, String> home = value -> Optional.ofNullable(regionMadeIn.apply(value)).orElse(defaultRegion);
        for (AccountAwareStorageBackend.AccountEntry<V> entry : entries) {
            String recordName = name.apply(entry.value());
            String recordHome = home.apply(entry.value());
            for (AccountAwareStorageBackend.AccountEntry<Cluster> cluster : persistedClusters.get()) {
                String region = regionOfUse.apply(cluster.value());
                if (recordName == null || region == null || region.equals(recordHome)
                        || !cluster.accountId().equals(entry.accountId())
                        || !recordName.equals(nameUsed.apply(cluster.value()))) {
                    continue;
                }
                if (store.getForAccount(entry.accountId(), regionalKey(region, recordName)).isEmpty()) {
                    V copy = StorageJson.copy(entry.value());
                    forRegion.accept(copy, region);
                    store.putForAccount(entry.accountId(), regionalKey(region, recordName), copy);
                }
            }
        }
        store.migrateLegacyEntriesInAllAccounts(legacy,
                value -> name.apply(value) == null ? null : regionalKey(home.apply(value), name.apply(value)));
        store.flush();
    }

    /** {@link #regionalKey(String, String)} in the request's Region. */
    private String regionalKey(String name) {
        return regionalKey(regionResolver.getRegion(), name);
    }

    /** Whether a key is of the request's Region, its prefix built once for a whole scan. */
    private Predicate<String> inRequestRegion() {
        String prefix = regionResolver.getRegion() + KEY_SEPARATOR;
        return key -> key.startsWith(prefix);
    }

    private List<Snapshot> copiesInRegion(String region) {
        return snapshotCopies.scan(key -> key.startsWith(region + KEY_SEPARATOR));
    }

    /**
     * The snapshot of this request's Region: the copy that is kept there if there is one, otherwise the one that was
     * taken there. Snapshots are Regional like clusters, and their identifiers stay unique across an account's Regions
     * as those of clusters do.
     */
    private Optional<Snapshot> findSnapshot(String snapshotIdentifier) {
        return snapshotCopies.get(regionalKey(snapshotIdentifier))
                .or(() -> snapshots.get(snapshotIdentifier).filter(this::isInRequestRegion));
    }

    public List<Snapshot> describeSnapshots(String snapshotIdentifier) {
        return describeSnapshots(snapshotIdentifier, null);
    }

    /** Whether {@code ownerAccount} names an account other than the caller's. */
    public boolean isOtherAccount(String ownerAccount) {
        return ownerAccount != null && !ownerAccount.isBlank() && !ownerAccount.equals(clusters.accountId());
    }

    /**
     * The snapshots {@code ownerAccount} has authorized the caller to restore, narrowed as
     * {@link #describeSnapshots(String, String)} is. One the owner has not shared is left out of a listing, and
     * reported as not found when named.
     */
    public List<Snapshot> describeSharedSnapshots(String ownerAccount, String snapshotIdentifier,
                                                  String clusterIdentifier) {
        List<Snapshot> shared = snapshots.scanForAccount(ownerAccount, key -> true).stream()
                .filter(this::isSharedWithCaller)
                .filter(this::isInRequestRegion)
                .filter(snapshot -> takenFrom(snapshot, clusterIdentifier))
                .toList();
        if (snapshotIdentifier == null || snapshotIdentifier.isBlank()) {
            return shared;
        }
        List<Snapshot> named = shared.stream()
                .filter(snapshot -> snapshotIdentifier.equals(snapshot.getSnapshotIdentifier())).toList();
        if (named.isEmpty()) {
            throw new AwsException("ClusterSnapshotNotFound", "Snapshot " + snapshotIdentifier + " not found.", 404);
        }
        return named;
    }

    /**
     * The calling account's cluster {@code identifier}, when it is in the request's Region. Clusters are
     * Regional, each in the Region it was created in ({@link #clusterRegion(Cluster)}); identifiers stay unique
     * across an account's Regions, so the checks that a new one is free still look in every Region.
     */
    private Optional<Cluster> regionalCluster(String identifier) {
        return clusters.get(identifier).filter(this::isInRequestRegion);
    }

    /** {@link #regionalCluster}, answering ClusterNotFound when the request's Region has no such cluster. */
    private Cluster requireCluster(String clusterIdentifier) {
        return regionalCluster(clusterIdentifier)
                .orElseThrow(() -> new AwsException("ClusterNotFound", "Cluster " + clusterIdentifier + " not found", 404));
    }

    /** The calling account's clusters in the request's Region. */
    private List<Cluster> regionalClusters() {
        return clusters.scan(k -> true).stream().filter(this::isInRequestRegion).toList();
    }

    private boolean isInRequestRegion(Cluster cluster) {
        return clusterRegion(cluster).equals(regionResolver.getRegion());
    }

    private boolean isInRequestRegion(Integration integration) {
        return regionResolver.inRequestRegion(integration.getIntegrationArn());
    }

    /**
     * The snapshot an ARN names in its account, as a restore finds it, a cluster the ARN leaves open ({@code *})
     * matching any: in the caller's account the copy kept in the ARN's Region before the snapshot taken there, and in
     * another account the snapshot taken there alone, as a shared one is restored.
     */
    public Optional<Snapshot> findSnapshotAt(String snapshotArn) {
        if (!AwsArnUtils.isArnFor(snapshotArn, "redshift")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(snapshotArn);
        String resource = arn.resource();
        int slash = resource.indexOf('/');
        if (!resource.startsWith(RedshiftResourceType.SNAPSHOT.prefix()) || slash < 0) {
            return Optional.empty();
        }
        String cluster = resource.substring(RedshiftResourceType.SNAPSHOT.prefix().length(), slash);
        String identifier = resource.substring(slash + 1);
        Predicate<Snapshot> ofCluster = snapshot -> "*".equals(cluster) || cluster.equals(snapshot.getClusterIdentifier());
        Optional<Snapshot> takenThere = snapshots.getForAccount(arn.accountId(), identifier).filter(ofCluster)
                .filter(snapshot -> snapshot.getSnapshotArn() == null
                        || AwsArnUtils.parse(snapshot.getSnapshotArn()).region().equals(arn.region()));
        if (!arn.accountId().equals(clusters.accountId())) {
            return takenThere;
        }
        return snapshotCopies.getForAccount(arn.accountId(), regionalKey(arn.region(), identifier)).filter(ofCluster)
                .or(() -> takenThere);
    }

    /** One stored before snapshots recorded an ARN counts as of every Region but those it was copied to. */
    private boolean isInRequestRegion(Snapshot snapshot) {
        if (snapshot.getSnapshotArn() == null) {
            return !snapshot.getCopiedToRegions().contains(regionResolver.getRegion());
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(snapshot.getSnapshotArn());
        return arn.region().equals(regionResolver.getRegion())
                && arn.partition().equals(regionResolver.getPartition());
    }

    private boolean isSharedWithCaller(Snapshot snapshot) {
        return snapshot.getAccountsWithRestoreAccess().contains(clusters.accountId());
    }

    /**
     * Lets {@code accountId} restore the manual snapshot, as AuthorizeSnapshotAccess does. The grant lives on the
     * snapshot record, so a snapshot deleted and taken again under the same name starts with none.
     */
    public Snapshot authorizeSnapshotAccess(String snapshotIdentifier, String snapshotClusterIdentifier,
                                            String accountId) {
        requireAccountId(accountId, "AccountWithRestoreAccess");
        return withResourceLock(RedshiftResourceType.SNAPSHOT.stem(), snapshotIdentifier, () -> {
            Snapshot snapshot = shareableSnapshot(snapshotIdentifier, snapshotClusterIdentifier);
            if (!snapshot.getAccountsWithRestoreAccess().add(accountId)) {
                throw new AwsException("AuthorizationAlreadyExists",
                        "The specified AccountId is already authorized to restore " + snapshotIdentifier, 400);
            }
            saveSnapshot(snapshot);
            return snapshot;
        });
    }

    /** Takes the restore access of {@code accountId} away, as RevokeSnapshotAccess does. */
    public Snapshot revokeSnapshotAccess(String snapshotIdentifier, String snapshotClusterIdentifier,
                                         String accountId) {
        requireAccountId(accountId, "AccountWithRestoreAccess");
        return withResourceLock(RedshiftResourceType.SNAPSHOT.stem(), snapshotIdentifier, () -> {
            Snapshot snapshot = shareableSnapshot(snapshotIdentifier, snapshotClusterIdentifier);
            if (!snapshot.getAccountsWithRestoreAccess().remove(accountId)) {
                throw new AwsException("AuthorizationNotFound",
                        "The specified AccountId is not authorized to restore " + snapshotIdentifier, 404);
            }
            saveSnapshot(snapshot);
            return snapshot;
        });
    }

    static void requireAccountId(String accountId, String parameterName) {
        if (!AccountResolver.isAccountId(accountId)) {
            throw new AwsException("InvalidParameterValue",
                    parameterName + " must be a 12-digit AWS account ID.", 400);
        }
    }

    private Snapshot shareableSnapshot(String snapshotIdentifier, String snapshotClusterIdentifier) {
        String copyKey = regionalKey(snapshotIdentifier);
        if (snapshotCopies.get(copyKey).isPresent()) {
            throw new AwsException("InvalidClusterSnapshotState",
                    "Snapshot " + snapshotIdentifier + " is not an available manual snapshot, which is the only kind"
                            + " that can be shared", 400);
        }
        Snapshot snapshot = snapshots.get(snapshotIdentifier)
                .filter(this::isInRequestRegion)
                .filter(found -> takenFrom(found, snapshotClusterIdentifier))
                .orElseThrow(() -> new AwsException("ClusterSnapshotNotFound",
                        "Snapshot " + snapshotIdentifier + " not found.", 404));
        if (!"available".equals(snapshot.getStatus()) || !"manual".equals(snapshot.getSnapshotType())) {
            throw new AwsException("InvalidClusterSnapshotState",
                    "Snapshot " + snapshotIdentifier + " is not an available manual snapshot, which is the only kind"
                            + " that can be shared", 400);
        }
        return snapshot;
    }

    private void saveSnapshot(Snapshot snapshot) {
        String identifier = snapshot.getSnapshotIdentifier();
        snapshots.putAllAtomically(Map.of(identifier, snapshot));
        snapshots.flush();
    }

    public Optional<Snapshot> getSnapshot(String snapshotIdentifier) {
        return findSnapshot(snapshotIdentifier);
    }

    /**
     * Whether the snapshot was taken from the cluster a request names, or the request names none. A request naming the
     * cluster a snapshot was taken from is authorized on {@code snapshot:<cluster>/<name>}, so a snapshot of another
     * cluster is not acted on, as if it did not exist.
     */
    private static boolean takenFrom(Snapshot snapshot, String clusterIdentifier) {
        return clusterIdentifier == null || clusterIdentifier.isBlank()
                || clusterIdentifier.equals(snapshot.getClusterIdentifier());
    }

    public Snapshot modifyClusterSnapshot(String snapshotIdentifier, Integer manualSnapshotRetentionPeriod) {
        return modifyClusterSnapshot(snapshotIdentifier, manualSnapshotRetentionPeriod, null);
    }

    public Snapshot modifyClusterSnapshot(String snapshotIdentifier, Integer manualSnapshotRetentionPeriod, Boolean force) {
        if (manualSnapshotRetentionPeriod != null) {
            validateManualRetention(manualSnapshotRetentionPeriod);
        }
        String region = regionResolver.getRegion();

        return withResourceLock(RedshiftResourceType.SNAPSHOT.stem(), snapshotIdentifier, () -> {
            Snapshot snapshot = findSnapshot(snapshotIdentifier).orElseThrow(() -> new AwsException(
                    "ClusterSnapshotNotFound", "ClusterSnapshot not found: " + snapshotIdentifier, 404));
            if (!"available".equals(snapshot.getStatus())) {
                throw new AwsException("InvalidClusterSnapshotState",
                        "Snapshot " + snapshotIdentifier + " is not available", 400);
            }
            if (!"manual".equals(snapshot.getSnapshotType())) {
                throw new AwsException("InvalidClusterSnapshotState",
                        "Cannot modify an automated snapshot: " + snapshotIdentifier
                                + ". Only manual snapshots can be modified.", 400);
            }

            if (manualSnapshotRetentionPeriod == null) {
                return snapshot;
            }
            if (isManualRetentionElapsed(snapshot, manualSnapshotRetentionPeriod, Instant.now())) {
                if (!Boolean.TRUE.equals(force)) {
                    throw new AwsException("InvalidRetentionPeriodFault",
                            "The retention period of " + manualSnapshotRetentionPeriod + " days has already passed for snapshot "
                                    + snapshotIdentifier + ". Use Force to delete it.", 400);
                }
                // Force overrides the fault: the snapshot is already past its new deadline, so it goes now.
                return mutate(() -> removeSnapshot(snapshotIdentifier, snapshot.getClusterIdentifier()));
            }

            snapshot.setManualSnapshotRetentionPeriod(manualSnapshotRetentionPeriod);
            String copyKey = regionalKey(region, snapshotIdentifier);
            if (snapshotCopies.get(copyKey).isPresent()) {
                snapshotCopies.putAllAtomically(Map.of(copyKey, snapshot));
                snapshotCopies.flush();
            } else {
                snapshots.putAllAtomically(Map.of(snapshotIdentifier, snapshot));
                snapshots.flush();
            }

            return snapshot;
        });
    }

    public Snapshot copyClusterSnapshot(String sourceSnapshotIdentifier, String targetSnapshotIdentifier,
                                        String sourceSnapshotClusterIdentifier, Integer manualRetention) {
        validateSnapshotIdentifier(targetSnapshotIdentifier);
        if (manualRetention != null) {
            validateManualRetention(manualRetention);
        }
        String accountId = clusters.accountId();
        String region = regionResolver.getRegion();

        return withResourceLock(RedshiftResourceType.SNAPSHOT.stem(), targetSnapshotIdentifier, () -> {
            boolean shadowedByCopy = snapshotCopies.get(regionalKey(region, targetSnapshotIdentifier)).isPresent();
            if (shadowedByCopy || snapshots.get(targetSnapshotIdentifier).isPresent()) {
                throw new AwsException("ClusterSnapshotAlreadyExists",
                        "Snapshot " + targetSnapshotIdentifier + " already exists", 400);
            }

            Snapshot source = findSnapshot(sourceSnapshotIdentifier)
                    .filter(found -> takenFrom(found, sourceSnapshotClusterIdentifier))
                    .orElseThrow(() -> new AwsException("ClusterSnapshotNotFound",
                            "ClusterSnapshot not found: " + sourceSnapshotIdentifier, 404));
            if (!"available".equals(source.getStatus())) {
                throw new AwsException("InvalidClusterSnapshotState",
                        "Snapshot " + sourceSnapshotIdentifier + " is not available", 400);
            }
            if (!"automated".equals(source.getSnapshotType())) {
                throw new AwsException("InvalidClusterSnapshotState",
                        "Cannot copy a manual snapshot: " + sourceSnapshotIdentifier
                                + ". Only automated snapshots can be copied.", 400);
            }

            Snapshot copy = new Snapshot(source);
            copy.setSnapshotIdentifier(targetSnapshotIdentifier);
            copy.setSnapshotType("manual");
            copy.setSnapshotCreateTime(Instant.now());
            copy.setManualSnapshotRetentionPeriod(
                    manualRetention != null ? manualRetention : RETAIN_MANUAL_SNAPSHOTS_INDEFINITELY);
            copy.setAutomatedSnapshotRetentionPeriod(null);
            copy.setScheduledTime(null);
            copy.setSnapshotArn(snapshotArn(source.getClusterIdentifier(), targetSnapshotIdentifier));
            copy.setCopiedToRegions(new LinkedHashSet<>());
            copy.setAccountsWithRestoreAccess(new LinkedHashSet<>());
            copy.setSqlDump(null);

            Path copiedDump = null;
            if (source.getSqlDump() != null && !source.getSqlDump().isBlank()) {
                try {
                    copiedDump = SnapshotDumpCopier.copy(Paths.get(source.getSqlDump()),
                            readDumpDir(accountId, source.getSqlDump()), accountDumpDir(accountId));
                } catch (IOException e) {
                    LOG.warnv(e, "Could not copy the dump of snapshot {0}", sourceSnapshotIdentifier);
                    throw new AwsException("InternalFailure", "Failed to copy snapshot dump", 500);
                }
                copy.setSqlDump(copiedDump.toString());
            }

            try {
                snapshots.putAllAtomically(Map.of(targetSnapshotIdentifier, copy));
                snapshots.flush();
            } catch (RuntimeException e) {
                deleteQuietly(copiedDump, e);
                throw e;
            }

            emitSnapshotEvent(accountId, region, RedshiftEventCatalog.SNAPSHOT_STARTED,
                    targetSnapshotIdentifier, "A user snapshot '" + targetSnapshotIdentifier
                            + "' for Amazon Redshift cluster '" + source.getClusterIdentifier()
                            + "' was copied from snapshot '" + sourceSnapshotIdentifier + "'.");

            return copy;
        });
    }

    private static void deleteQuietly(Path file, Exception cause) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException cleanupFailure) {
            cause.addSuppressed(cleanupFailure);
        }
    }

    public Snapshot deleteSnapshot(String snapshotIdentifier) {
        return deleteSnapshot(snapshotIdentifier, null);
    }

    /** Deletes the snapshot, which must have been taken from {@code snapshotClusterIdentifier} when one is given. */
    public Snapshot deleteSnapshot(String snapshotIdentifier, String snapshotClusterIdentifier) {
        return withResourceLock(RedshiftResourceType.SNAPSHOT.stem(), snapshotIdentifier,
                () -> mutate(() -> removeSnapshot(snapshotIdentifier, snapshotClusterIdentifier)));
    }

    private Snapshot removeSnapshot(String snapshotIdentifier, String snapshotClusterIdentifier) {
        String copyKey = regionalKey(snapshotIdentifier);
        Optional<Snapshot> snapshotOpt = findSnapshot(snapshotIdentifier)
                .filter(found -> takenFrom(found, snapshotClusterIdentifier));
        if (snapshotOpt.isEmpty()) {
            throw new AwsException("ClusterSnapshotNotFound", "ClusterSnapshot not found: " + snapshotIdentifier, 404);
        }
        Snapshot snapshot = snapshotOpt.get();
        if ("automated".equals(snapshot.getSnapshotType())) {
            throw new AwsException("InvalidClusterSnapshotState", "Automated snapshots cannot be deleted manually", 400);
        }
        if (snapshotCopies.get(copyKey).isPresent()) {
            snapshotCopies.delete(copyKey);
            snapshotCopies.flush();
        } else {
            snapshots.delete(snapshotIdentifier);
            snapshots.flush();
        }
        deleteSnapshotDump(clusters.accountId(), snapshot.getSqlDump());
        snapshot.setStatus("deleted");
        emitEvent(RedshiftEventCatalog.SNAPSHOT_DELETED, snapshotIdentifier, "The cluster snapshot '"
                + snapshotIdentifier + "' for Amazon Redshift cluster '" + snapshot.getClusterIdentifier()
                + "' was deleted at " + eventTime() + ".");
        return snapshot;
    }

    /** Whether the caller's account has a cluster named {@code identifier}. */
    public boolean hasCluster(String identifier) {
        return clusters.get(identifier).isPresent();
    }

    /** What a table restore reads from and writes into: the cluster, the snapshot dump and the database it covers. */
    public record TableRestoreSource(Cluster cluster, Path dump, String database) {
    }

    /**
     * Resolves the cluster and the snapshot of it a table is restored from. Like AWS, the snapshot must have been
     * taken from the cluster, and both must be available.
     */
    public TableRestoreSource tableRestoreSource(String clusterIdentifier, String snapshotIdentifier) {
        Cluster cluster = clusters.get(clusterIdentifier).orElseThrow(
                () -> new AwsException("ClusterNotFound", "Cluster " + clusterIdentifier + " not found", 404));
        Snapshot snapshot = findSnapshot(snapshotIdentifier)
                .filter(found -> clusterIdentifier.equals(found.getClusterIdentifier()))
                .orElseThrow(() -> new AwsException("ClusterSnapshotNotFound",
                        "Snapshot " + snapshotIdentifier + " not found", 404));
        if (!"available".equals(cluster.getClusterStatus())) {
            throw new AwsException("InvalidClusterState",
                    "Cluster " + clusterIdentifier + " is not in the available state.", 400);
        }
        String sqlDump = snapshot.getSqlDump();
        if (!"available".equals(snapshot.getStatus()) || !isTrustedDumpPath(sqlDump)
                || !Files.exists(Paths.get(sqlDump))) {
            throw new AwsException("InvalidClusterSnapshotState",
                    "Snapshot " + snapshotIdentifier + " is not in the available state.", 400);
        }
        return new TableRestoreSource(cluster, Paths.get(sqlDump), CLUSTER_DB_NAME);
    }

    public Cluster restoreFromClusterSnapshot(String clusterIdentifier, String snapshotIdentifier) {
        return restoreFromClusterSnapshot(clusterIdentifier, snapshotIdentifier, null);
    }

    public Cluster restoreFromClusterSnapshot(String clusterIdentifier, String snapshotIdentifier, String nodeType) {
        return restoreFromClusterSnapshot(clusterIdentifier, snapshotIdentifier, null, nodeType);
    }

    /** Restores the snapshot, which must have been taken from {@code snapshotClusterIdentifier} when one is given. */
    public Cluster restoreFromClusterSnapshot(String clusterIdentifier, String snapshotIdentifier,
                                              String snapshotClusterIdentifier, String nodeType) {
        return restoreFromClusterSnapshot(clusterIdentifier, snapshotIdentifier, snapshotClusterIdentifier, nodeType,
                null);
    }

    /**
     * Restores the snapshot {@code ownerAccount} owns, when it has authorized the caller to restore it. Without an
     * owner, or with the caller's own account, the snapshot is the caller's.
     */
    public Cluster restoreFromClusterSnapshot(String clusterIdentifier, String snapshotIdentifier,
                                              String snapshotClusterIdentifier, String nodeType,
                                              String ownerAccount) {
        if (ownerAccount != null && !ownerAccount.isBlank() && !ownerAccount.matches("[0-9]{12}")) {
            throw new AwsException("InvalidParameterValue", "OwnerAccount must be a 12 digit account id", 400);
        }
        String snapshotOwner = isOtherAccount(ownerAccount) ? ownerAccount : clusters.accountId();
        return withResourceLock(RedshiftResourceType.CLUSTER.stem(), clusterIdentifier, () -> {
            ensureNoManagedRotation(clusters.accountId(), clusterIdentifier);
            return withResourceLock(snapshotOwner, RedshiftResourceType.SNAPSHOT.stem(), snapshotIdentifier, () -> mutate(
                    () -> restoreSnapshot(clusterIdentifier, snapshotIdentifier, snapshotClusterIdentifier, nodeType,
                            snapshotOwner)));
        });
    }

    public Cluster restoreFromClusterSnapshot(String clusterIdentifier, String snapshotIdentifier, String nodeType,
                                             String clusterSubnetGroupName, boolean manageMasterPassword,
                                             String kmsKeyId, String region) {
        return restoreFromClusterSnapshot(clusterIdentifier, snapshotIdentifier, nodeType, clusterSubnetGroupName,
                manageMasterPassword, kmsKeyId, region, null);
    }

    /** As above, for {@code caller}; null where the request is made for none, who is checked for nothing. */
    public Cluster restoreFromClusterSnapshot(String clusterIdentifier, String snapshotIdentifier, String nodeType,
                                             String clusterSubnetGroupName, boolean manageMasterPassword,
                                             String kmsKeyId, String region, Caller caller) {
        return restoreFromClusterSnapshot(clusterIdentifier, snapshotIdentifier, null, null, nodeType,
                clusterSubnetGroupName, manageMasterPassword, kmsKeyId, region, caller);
    }

    /**
     * As above, for the snapshot {@code ownerAccount} owns and has authorized the caller to restore, taken from
     * {@code snapshotClusterIdentifier} when one is given.
     */
    public Cluster restoreFromClusterSnapshot(String clusterIdentifier, String snapshotIdentifier,
                                             String snapshotClusterIdentifier, String ownerAccount, String nodeType,
                                             String clusterSubnetGroupName, boolean manageMasterPassword,
                                             String kmsKeyId, String region, Caller caller) {
        if (ownerAccount != null && !ownerAccount.isBlank() && !ownerAccount.matches("[0-9]{12}")) {
            throw new AwsException("InvalidParameterValue", "OwnerAccount must be a 12 digit account id", 400);
        }
        String snapshotOwner = isOtherAccount(ownerAccount) ? ownerAccount : clusters.accountId();
        if (manageMasterPassword) {
            requireSecretsManager();
            requireCallerMayManage(clusterIdentifier, kmsKeyId, region, caller);
        }
        return withResourceLock(RedshiftResourceType.CLUSTER.stem(), clusterIdentifier, () -> withResourceLock(snapshotOwner, RedshiftResourceType.SNAPSHOT.stem(), snapshotIdentifier,
                () -> {
                    ensureNoManagedRotation(clusters.accountId(), clusterIdentifier);
                    Cluster cluster = restoreSnapshot(clusterIdentifier, snapshotIdentifier, snapshotClusterIdentifier,
                            nodeType, snapshotOwner);
                    try {
                        // Under the lock the subnet group's delete takes, so the group is either refused here or
                        // seen by the delete's in-use check once the cluster is stored with it.
                        mutate(() -> {
                            if (clusterSubnetGroupName != null && !clusterSubnetGroupName.isBlank()) {
                                requireSubnetGroup(clusterSubnetGroupName);
                            }
                            cluster.setClusterSubnetGroupName(clusterSubnetGroupName);
                            storeCluster(cluster);
                            return cluster;
                        });
                        if (manageMasterPassword) {
                            String password = RandomPasswordGenerator.generate(objectMapper.createObjectNode());
                            modifyCluster(clusterIdentifier, null, null, password, null, List.of());
                            return createManagedMasterSecret(cluster, kmsKeyId, region, caller);
                        }
                        storeCluster(cluster);
                        return cluster;
                    } catch (RuntimeException failure) {
                        try {
                            deleteCluster(clusterIdentifier);
                        } catch (RuntimeException cleanupFailure) {
                            failure.addSuppressed(cleanupFailure);
                            LOG.warnv(cleanupFailure, "Failed to clean up restored cluster {0}", clusterIdentifier);
                        }
                        throw failure;
                    }
                }));
    }

    private void rollbackSnapshotRestore(Cluster cluster, int proxyPort) {
        String identifier = cluster.getClusterIdentifier();
        boolean proxyStopped = stopProxyAndReleasePortSafely(identifier, proxyPort);
        try {
            containerManager.rollbackStartup(clusters.accountId(), identifier);
        } catch (Exception cleanupFailure) {
            LOG.warnv(cleanupFailure, "Failed to stop container during rollback of cluster {0}", identifier);
        }
        mutate(() -> {
            if (proxyStopped) {
                clusters.delete(identifier);
                notifyClusterRemoved(identifier);
            } else {
                cluster.setClusterStatus("failed");
                clusters.put(identifier, cluster);
            }
            clusters.flush();
            return null;
        });
    }

    private Cluster restoreSnapshot(String clusterIdentifier, String snapshotIdentifier,
                                    String snapshotClusterIdentifier, String nodeType, String snapshotOwner) {
        if (clusters.get(clusterIdentifier).isPresent()) {
            throw new AwsException("ClusterAlreadyExists", "Cluster " + clusterIdentifier + " already exists", 400);
        }

        boolean shared = !snapshotOwner.equals(clusters.accountId());
        Optional<Snapshot> snapshotOpt = (shared ? snapshots.getForAccount(snapshotOwner, snapshotIdentifier)
                : findSnapshot(snapshotIdentifier))
                .filter(found -> takenFrom(found, snapshotClusterIdentifier))
                .filter(found -> !shared || isInRequestRegion(found));
        if (snapshotOpt.isEmpty()) {
            throw new AwsException("ClusterSnapshotNotFound", "Snapshot not found: " + snapshotIdentifier, 404);
        }

        Snapshot snapshot = snapshotOpt.get();
        if (shared && !isSharedWithCaller(snapshot)) {
            throw new AwsException("AccessToSnapshotDenied", "The owner of snapshot " + snapshotIdentifier
                    + " has not authorized your account to restore it", 400);
        }

        // Validate the stored dump location up front, before any provisioning. A snapshot whose
        // sqlDump was written by pre-validation code could point outside this account's dump dir;
        // rejecting it here (rather than mid-restore) avoids leaving a half-created cluster record
        // and an orphaned container behind.
        String sqlDump = snapshot.getSqlDump();
        boolean hasDump = sqlDump != null && !sqlDump.isBlank();
        if (hasDump && !isTrustedDumpPath(sqlDump, snapshotOwner)) {
            throw new AwsException("InvalidParameterValue",
                    "Snapshot " + snapshotIdentifier + " has an unusable dump location", 400);
        }

        String effectiveNodeType;
        if (nodeType != null && !nodeType.isBlank()) {
            effectiveNodeType = nodeType;
        } else if (snapshot.getNodeType() != null && !snapshot.getNodeType().isBlank()) {
            effectiveNodeType = snapshot.getNodeType();
        } else {
            effectiveNodeType = "dc2.large";
        }
        String username = snapshot.getMasterUsername() != null ? snapshot.getMasterUsername() : "admin";
        String sourceCluster = snapshot.getClusterIdentifier();
        String password = Optional.ofNullable(snapshot.getMasterPassword())
                .filter(p -> !p.isBlank())
                .or(() -> (shared ? clusters.getForAccount(snapshotOwner, sourceCluster) : clusters.get(sourceCluster))
                        .map(Cluster::getMasterPassword))
                .filter(p -> p != null && !p.isBlank())
                .orElse("admin");

        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier(clusterIdentifier);
        cluster.setNodeType(effectiveNodeType);
        cluster.setNumberOfNodes(snapshot.getNumberOfNodes());
        cluster.setAutomatedSnapshotAnchor(Instant.now());
        cluster.setSnapshotGeneration(UUID.randomUUID().toString());
        cluster.setSnapshotRegion(regionResolver.getRegion());
        cluster.setMasterUsername(username);
        cluster.setMasterPassword(password);
        cluster.setClusterParameterGroupName(DEFAULT_PARAMETER_GROUP_NAME);
        cluster.setUserActivityLoggingEnabled(userActivityLoggingEnabled(DEFAULT_PARAMETER_GROUP_NAME));
        cluster.setClusterStatus("creating");
        storeCluster(cluster);
        emitEvent(RedshiftEventCatalog.CLUSTER_RESTORE_STARTED, clusterIdentifier,
                "Your restore operation to create a new Amazon Redshift cluster '" + clusterIdentifier
                        + "' snapshot '" + snapshotIdentifier + "' was started at " + eventTime() + ".");

        // Hoisted out of the try so a failure after allocateProxyPort() still returns the port.
        int proxyPort = -1;
        try {
            String accountId = clusters.accountId();
            RedshiftContainerHandle handle = containerManager.start(
                    accountId, clusterIdentifier, username, password, CLUSTER_DB_NAME, cluster.getNodeType());
            proxyPort = allocateProxyPort();
            Endpoint endpoint = proxyEndpoint(proxyPort);
            cluster.setProxyPort(proxyPort);
            if (hasDump) {
                // Before the proxy, so the master user cannot sign in to a half filled database either.
                containerManager.restoreSnapshot(accountId, clusterIdentifier, username, Paths.get(sqlDump));
            }
            proxyManager.startProxy(relayKey(accountId, clusterIdentifier), proxyPort,
                    handle.getHost(), handle.getPort(), endpoint.getAddress(),
                    username, password, CLUSTER_DB_NAME,
                    passwordValidatorFor(accountId, clusterIdentifier), cluster.getIamRoleArns(), cluster.getDefaultIamRoleArn(),
                    clusterArn(accountId, cluster));
            cluster.setContainerHost(handle.getHost());
            cluster.setContainerPort(handle.getPort());
            cluster.setEndpoint(endpoint);
            cluster.setClusterStatus("available");
        } catch (AwsException e) {
            rollbackSnapshotRestore(cluster, proxyPort);
            emitClusterRestoreFailure(clusterIdentifier, snapshotIdentifier);
            throw e;
        } catch (Exception e) {
            rollbackSnapshotRestore(cluster, proxyPort);
            emitClusterRestoreFailure(clusterIdentifier, snapshotIdentifier);
            throw clusterStartFailure("Failed to restore cluster from snapshot: ", e);
        }

        storeCluster(cluster);
        emitEvent(RedshiftEventCatalog.CLUSTER_RESTORED, clusterIdentifier, "Amazon Redshift cluster '"
                + clusterIdentifier + "' was successfully created from snapshot '" + snapshotIdentifier
                + "' and is available for use.");
        return cluster;
    }

    // ── Parameter Group Operations ───────────────────────────────────────────

    public ClusterParameterGroup createClusterParameterGroup(String parameterGroupName, String parameterGroupFamily, String description) {
        return createClusterParameterGroup(parameterGroupName, parameterGroupFamily, description, null);
    }

    public ClusterParameterGroup createClusterParameterGroup(String parameterGroupName, String parameterGroupFamily,
                                                             String description, Map<String, String> tags) {
        if (DEFAULT_PARAMETER_GROUP_NAME.equals(parameterGroupName)) {
            throw new AwsException("InvalidParameterValue", "The default parameter group name is reserved.", 400);
        }
        ClusterParameterGroup group = new ClusterParameterGroup(parameterGroupName, parameterGroupFamily, description);
        if (tags != null) {
            group.setTags(new LinkedHashMap<>(tags));
        }
        // The free-name check and the write under the service's lock (mutate), so two creates of one name can't both
        // pass the check; the event is emitted after it.
        mutate(() -> {
            if (parameterGroups.get(regionalKey(parameterGroupName)).isPresent()) {
                throw new AwsException("ClusterParameterGroupAlreadyExists",
                        "Cluster parameter group " + parameterGroupName + " already exists", 400);
            }
            parameterGroups.put(regionalKey(parameterGroupName), group);
            parameterGroups.flush();
            return group;
        });
        emitEvent(RedshiftEventCatalog.PARAMETER_GROUP_CREATED, parameterGroupName,
                "Cluster parameter group '" + parameterGroupName + "' was created.");
        return group;
    }

    public List<ClusterParameterGroup> describeClusterParameterGroups(String parameterGroupName) {
        if (parameterGroupName != null && !parameterGroupName.isBlank()) {
            Optional<ClusterParameterGroup> group = parameterGroups.get(regionalKey(parameterGroupName));
            if (group.isEmpty() && DEFAULT_PARAMETER_GROUP_NAME.equals(parameterGroupName)) {
                return List.of(defaultParameterGroup());
            }
            if (group.isEmpty()) {
                throw new AwsException("ClusterParameterGroupNotFound", "Cluster parameter group " + parameterGroupName + " not found", 404);
            }
            return List.of(group.get());
        }
        List<ClusterParameterGroup> all = new ArrayList<>(parameterGroups.scan(inRequestRegion()));
        if (all.stream().noneMatch(g -> DEFAULT_PARAMETER_GROUP_NAME.equals(g.getParameterGroupName()))) {
            all.add(0, defaultParameterGroup());
        }
        return all;
    }

    // The implicit group every cluster references; not persisted, so it can't be deleted or drift.
    private static ClusterParameterGroup defaultParameterGroup() {
        return new ClusterParameterGroup(DEFAULT_PARAMETER_GROUP_NAME, "redshift-1.0",
                "Default parameter group for redshift-1.0");
    }

    public Optional<ClusterParameterGroup> getClusterParameterGroup(String parameterGroupName) {
        return parameterGroups.get(regionalKey(parameterGroupName));
    }

    public List<Parameter> describeClusterParameters(String parameterGroupName) {
        ClusterParameterGroup group = parameterGroups.get(regionalKey(parameterGroupName))
                .or(() -> DEFAULT_PARAMETER_GROUP_NAME.equals(parameterGroupName)
                        ? Optional.of(defaultParameterGroup()) : Optional.empty())
                .orElseThrow(() -> new AwsException("ClusterParameterGroupNotFound",
                        "Cluster parameter group " + parameterGroupName + " not found", 404));
        return group.getParameters().stream().map(RedshiftService::copyParameterWithSource).toList();
    }

    public synchronized ClusterParameterGroup modifyClusterParameterGroup(
            String parameterGroupName, List<Parameter> updates) {
        requireMutableParameterGroup(parameterGroupName);
        ClusterParameterGroup group = parameterGroups.get(regionalKey(parameterGroupName))
                .orElseThrow(() -> new AwsException("ClusterParameterGroupNotFound",
                        "Cluster parameter group " + parameterGroupName + " not found", 404));

        List<Parameter> current = new ArrayList<>(group.getParameters().stream()
                .map(RedshiftService::copyParameterWithSource).toList());
        for (Parameter update : updates) {
            boolean matched = false;
            for (int i = 0; i < current.size(); i++) {
                Parameter existing = current.get(i);
                if (existing.getParameterName().equals(update.getParameterName())) {
                    // Preserve metadata (description, dataType) from existing parameter if not provided in update
                    existing.setParameterValue(update.getParameterValue());
                    existing.setSource("user");
                    if (update.getDescription() != null) {
                        existing.setDescription(update.getDescription());
                    }
                    if (update.getDataType() != null) {
                        existing.setDataType(update.getDataType());
                    }
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                Parameter added = copyParameterWithSource(update);
                added.setSource("user");
                current.add(added);
            }
        }
        group.setParameters(current);
        parameterGroups.put(regionalKey(parameterGroupName), group);
        parameterGroups.flush();
        refreshClustersForActivityParameter(parameterGroupName, group);
        emitParameterGroupUpdated(parameterGroupName);
        return group;
    }

    private void emitParameterGroupUpdated(String parameterGroupName) {
        emitEvent(RedshiftEventCatalog.PARAMETER_GROUP_UPDATED, parameterGroupName, "Cluster parameter group '"
                + parameterGroupName + "' was updated at " + eventTime() + ".");
    }

    private boolean userActivityLoggingEnabled(String parameterGroupName) {
        ClusterParameterGroup group = parameterGroups.get(regionalKey(parameterGroupName))
                .or(() -> DEFAULT_PARAMETER_GROUP_NAME.equals(parameterGroupName)
                        ? Optional.of(defaultParameterGroup()) : Optional.empty())
                .orElse(null);
        return group != null && userActivityLoggingEnabled(group);
    }

    private static boolean userActivityLoggingEnabled(ClusterParameterGroup group) {
        return group.getParameters().stream()
                .filter(parameter -> "enable_user_activity_logging".equalsIgnoreCase(parameter.getParameterName()))
                .map(Parameter::getParameterValue)
                .anyMatch(value -> Boolean.parseBoolean(value));
    }

    public synchronized void resetClusterParameterGroup(String parameterGroupName, boolean resetAllParameters,
                                                        List<String> parameterNames) {
        requireMutableParameterGroup(parameterGroupName);
        if (resetAllParameters && !parameterNames.isEmpty()) {
            throw new AwsException("InvalidParameterCombination",
                    "Parameters cannot be specified when ResetAllParameters is true.", 400);
        }
        if (!resetAllParameters && parameterNames.isEmpty()) {
            throw new AwsException("InvalidParameterCombination",
                    "At least one parameter is required when ResetAllParameters is false.", 400);
        }
        if (parameterNames.size() > MAX_RESET_PARAMETERS) {
            throw new AwsException("InvalidParameterValue", "A maximum of 20 parameters can be reset.", 400);
        }
        ClusterParameterGroup group = parameterGroups.get(regionalKey(parameterGroupName))
                .orElseThrow(() -> new AwsException("ClusterParameterGroupNotFound",
                        "Cluster parameter group " + parameterGroupName + " not found", 404));
        Set<String> names = new LinkedHashSet<>();
        for (String name : parameterNames) {
            if (name == null || name.isBlank() || group.getParameters().stream()
                    .noneMatch(parameter -> name.equals(parameter.getParameterName()))) {
                throw new AwsException("InvalidParameterValue", "Unknown parameter: " + name, 400);
            }
            names.add(name);
        }
        List<Parameter> defaults = ClusterParameterGroup.defaultParameters();
        List<Parameter> reset = defaults;
        if (!resetAllParameters) {
            reset = new ArrayList<>();
            for (Parameter parameter : group.getParameters()) {
                if (names.contains(parameter.getParameterName())) {
                    defaults.stream().filter(candidate -> candidate.getParameterName().equals(parameter.getParameterName()))
                            .findFirst().ifPresent(reset::add);
                } else {
                    reset.add(copyParameterWithSource(parameter));
                }
            }
        }
        group.setParameters(reset);
        parameterGroups.put(regionalKey(parameterGroupName), group);
        parameterGroups.flush();
        refreshClustersForActivityParameter(parameterGroupName, group);
        emitParameterGroupUpdated(parameterGroupName);
    }

    private void refreshClustersForActivityParameter(String parameterGroupName, ClusterParameterGroup group) {
        boolean enabled = userActivityLoggingEnabled(group);
        String accountId = clusters.accountId();
        List<Cluster> affected = regionalClusters().stream()
                .filter(cluster -> parameterGroupName.equals(cluster.getClusterParameterGroupName())).toList();
        for (Cluster cluster : affected) {
            cluster.setUserActivityLoggingEnabled(enabled);
            clusters.putForAccount(accountId, cluster.getClusterIdentifier(), cluster);
            registerAuditLogging(accountId, cluster);
        }
        clusters.flush();
    }

    private void registerAuditLogging(String accountId, Cluster cluster) {
        if (auditLogPublisher != null) {
            String region = cluster.getLoggingRegion() != null ? cluster.getLoggingRegion() : regionResolver.getRegion();
            auditLogPublisher.register(accountId, region, cluster);
        }
    }

    /**
     * Refuses a parameter group name this Region holds no group of, as Redshift refuses a cluster naming one; the
     * default group, which Describe lists, is always there. Callers check under {@link #mutate}, the lock the
     * group's delete takes, so a group deleted meanwhile is either refused here or kept by the delete's in-use check.
     */
    private void requireParameterGroup(String name) {
        if (!DEFAULT_PARAMETER_GROUP_NAME.equals(name) && parameterGroups.get(regionalKey(name)).isEmpty()) {
            throw new AwsException("ClusterParameterGroupNotFound", "Cluster parameter group " + name + " not found", 404);
        }
    }

    /** As {@link #requireParameterGroup}, for a subnet group. */
    private void requireSubnetGroup(String name) {
        if (subnetGroups.get(regionalKey(name)).isEmpty()) {
            throw new AwsException("ClusterSubnetGroupNotFoundFault", "Cluster subnet group " + name + " not found", 400);
        }
    }

    private void requireMutableParameterGroup(String name) {
        if (name == null || name.isBlank()) {
            throw new AwsException("InvalidParameterValue", "ParameterGroupName is required", 400);
        }
        if (DEFAULT_PARAMETER_GROUP_NAME.equals(name) && parameterGroups.get(regionalKey(name)).isEmpty()) {
            throw new AwsException("InvalidParameterValue", "The default parameter group cannot be modified.", 400);
        }
    }

    private static Parameter copyParameterWithSource(Parameter parameter) {
        Parameter copy = new Parameter(parameter.getParameterName(), parameter.getParameterValue(),
                parameter.getDescription(), parameter.getDataType());
        String source = parameter.getSource();
        if (source == null) {
            // Older persisted groups do not record whether a value was explicitly set to its default.
            boolean engineDefault = ClusterParameterGroup.defaultParameters().stream().anyMatch(candidate ->
                    candidate.getParameterName().equals(parameter.getParameterName())
                            && candidate.getParameterValue().equals(parameter.getParameterValue()));
            source = engineDefault ? "engine-default" : "user";
        }
        copy.setSource(source);
        return copy;
    }

    public ClusterParameterGroup deleteClusterParameterGroup(String parameterGroupName) {
        // The read and the delete under the service's lock (mutate), which modifyClusterParameterGroup and
        // resetClusterParameterGroup hold from their read to their write, so a delete can't land in between and be
        // undone by their write; the event is emitted after it.
        ClusterParameterGroup group = mutate(() -> {
            // As Redshift answers (measured on AWS): the default group, which is answered for without being stored,
            // can't be deleted (a custom group an older Floci stored under its name stays deletable, as it stays
            // modifiable), and a group a cluster of the Region still uses is refused, checked under the lock cluster
            // changes hold too.
            Optional<ClusterParameterGroup> stored = parameterGroups.get(regionalKey(parameterGroupName));
            if (stored.isEmpty() && DEFAULT_PARAMETER_GROUP_NAME.equals(parameterGroupName)) {
                throw new AwsException("InvalidParameterValue",
                        "The Cluster Parameter Group cannot be deleted: " + parameterGroupName, 400);
            }
            ClusterParameterGroup found = stored.orElseThrow(() -> new AwsException("ClusterParameterGroupNotFound",
                    "Cluster parameter group " + parameterGroupName + " not found", 404));
            if (regionalClusters().stream().anyMatch(c -> parameterGroupName.equals(c.getClusterParameterGroupName()))) {
                throw new AwsException("InvalidClusterParameterGroupState", "One or more Clusters are still members of "
                        + "this parameter group " + parameterGroupName + ", so the group cannot be deleted", 400);
            }
            parameterGroups.delete(regionalKey(parameterGroupName));
            parameterGroups.flush();
            return found;
        });
        emitEvent(RedshiftEventCatalog.PARAMETER_GROUP_DELETED, parameterGroupName,
                "Cluster parameter group '" + parameterGroupName + "' was deleted at " + eventTime() + ".");
        return group;
    }

    // ── Event Operations ─────────────────────────────────────────────────────

    private RedshiftEventService eventService() {
        if (events == null) {
            throw new IllegalStateException("Redshift events are not available in this service instance");
        }
        return events;
    }

    private void emitClusterRestoreFailure(String clusterIdentifier, String snapshotIdentifier) {
        emitEvent(RedshiftEventCatalog.CLUSTER_RESTORE_FAILED, clusterIdentifier,
                "The restore operation to create Amazon Redshift cluster '" + clusterIdentifier
                        + "' from snapshot '" + snapshotIdentifier + "' failed at " + eventTime() + ".");
    }

    /** Whether the named source exists; Floci does not model cluster security groups. */
    private boolean eventSourceExists(String sourceType, String sourceIdentifier) {
        return switch (sourceType) {
            case RedshiftEventCatalog.CLUSTER -> regionalCluster(sourceIdentifier).isPresent();
            case RedshiftEventCatalog.PARAMETER_GROUP -> DEFAULT_PARAMETER_GROUP_NAME.equals(sourceIdentifier)
                    || parameterGroups.get(regionalKey(sourceIdentifier)).isPresent();
            case RedshiftEventCatalog.SNAPSHOT -> findSnapshot(sourceIdentifier).isPresent();
            case RedshiftEventCatalog.SCHEDULED_ACTION -> scheduledActionExists.test(sourceIdentifier);
            default -> false;
        };
    }

    public PaginatedResult<RedshiftEvent> describeEvents(String sourceIdentifier, String sourceType,
                                                         Instant startTime, Instant endTime, Integer duration,
                                                         Integer maxRecords, String marker) {
        return eventService().describeEvents(sourceIdentifier, sourceType, startTime, endTime, duration,
                maxRecords, marker);
    }

    public Map<String, List<EventInfo>> describeEventCategories(String sourceType) {
        return eventService().describeEventCategories(sourceType);
    }

    public EventSubscription createEventSubscription(String name, String snsTopicArn, String sourceType,
                                                     List<String> sourceIds, List<String> categories,
                                                     String severity, Boolean enabled, Map<String, String> tags) {
        return eventService().createSubscription(name, snsTopicArn, sourceType, sourceIds, categories, severity,
                enabled, tags, this::eventSourceExists);
    }

    public EventSubscription modifyEventSubscription(String name, String snsTopicArn, String sourceType,
                                                     List<String> sourceIds, List<String> categories,
                                                     String severity, Boolean enabled) {
        return eventService().modifySubscription(name, snsTopicArn, sourceType, sourceIds, categories, severity,
                enabled, this::eventSourceExists);
    }

    public void deleteEventSubscription(String name) {
        eventService().deleteSubscription(name);
    }

    public EventSubscription reconcileEventSubscription(String name, String snsTopicArn, String sourceType,
                                                         List<String> sourceIds, List<String> categories,
                                                         String severity, Boolean enabled, Map<String, String> tags) {
        return eventService().reconcileSubscription(name, snsTopicArn, sourceType, sourceIds, categories,
                severity, enabled, tags, this::eventSourceExists);
    }

    public EventSubscription restoreEventSubscription(String name, String snsTopicArn, String sourceType,
                                                       List<String> sourceIds, List<String> categories,
                                                       String severity, Boolean enabled, Map<String, String> tags,
                                                       String status) {
        return eventService().restoreSubscription(name, snsTopicArn, sourceType, sourceIds, categories,
                severity, enabled, tags, status);
    }

    public PaginatedResult<EventSubscription> describeEventSubscriptions(String name, List<String> tagKeys,
                                                                         List<String> tagValues, Integer maxRecords,
                                                                         String marker) {
        return eventService().describeSubscriptions(name, tagKeys, tagValues, maxRecords, marker);
    }

    // ── Cluster Subnet Group Operations ──────────────────────────────────────

    public ClusterSubnetGroup createClusterSubnetGroup(String name, String description, String vpcId, List<String> subnetIds) {
        return createClusterSubnetGroup(name, description, vpcId, subnetIds, null);
    }

    public ClusterSubnetGroup createClusterSubnetGroup(String name, String description, String vpcId,
                                                       List<String> subnetIds, Map<String, String> tags) {
        // A name taken already is refused before EC2 is asked about the subnets, as before.
        requireFreeSubnetGroupName(name);
        ClusterSubnetGroup group = new ClusterSubnetGroup(name, description, vpcId, subnetIds);
        if (tags != null) {
            group.setTags(new LinkedHashMap<>(tags));
        }
        resolveSubnets(group);
        // The free-name check again, with the write, under the service's lock (mutate), so two creates of one name
        // can't both pass it; EC2 is asked about the subnets before it.
        return mutate(() -> {
            requireFreeSubnetGroupName(name);
            subnetGroups.put(regionalKey(name), group);
            subnetGroups.flush();
            return group;
        });
    }

    private void requireFreeSubnetGroupName(String name) {
        if (subnetGroups.get(regionalKey(name)).isPresent()) {
            throw new AwsException("ClusterSubnetGroupAlreadyExists",
                    "Cluster subnet group " + name + " already exists", 400);
        }
    }

    /**
     * Fills the VPC and per-subnet zones from EC2. Subnets EC2 does not know stay unresolved
     * rather than failing the call, as this has always accepted arbitrary subnet ids.
     */
    private void resolveSubnets(ClusterSubnetGroup group) {
        if (ec2Service == null || group.getSubnetIds() == null || group.getSubnetIds().isEmpty()) {
            return;
        }
        Map<String, String> zones = new LinkedHashMap<>();
        for (Subnet subnet : ec2Service.describeSubnets(regionResolver.getRegion(), group.getSubnetIds(), Map.of())) {
            zones.put(subnet.getSubnetId(), subnet.getAvailabilityZone());
            if (group.getVpcId() == null) {
                group.setVpcId(subnet.getVpcId());
            }
        }
        group.setSubnetZones(zones);
    }

    public List<ClusterSubnetGroup> describeClusterSubnetGroups(String name) {
        if (name != null && !name.isBlank()) {
            // The Terraform AWS provider matches this exact "...Fault" code to detect a missing group.
            ClusterSubnetGroup group = subnetGroups.get(regionalKey(name))
                    .orElseThrow(() -> new AwsException("ClusterSubnetGroupNotFoundFault", "Cluster subnet group " + name + " not found", 400));
            return List.of(group);
        }
        return subnetGroups.scan(inRequestRegion());
    }

    public synchronized ClusterSubnetGroup modifyClusterSubnetGroup(String name, String description, List<String> subnetIds) {
        ClusterSubnetGroup group = subnetGroups.get(regionalKey(name))
                .orElseThrow(() -> new AwsException("ClusterSubnetGroupNotFoundFault", "Cluster subnet group " + name + " not found", 400));
        if (description != null) {
            group.setDescription(description);
        }
        if (subnetIds != null && !subnetIds.isEmpty()) {
            group.setSubnetIds(subnetIds);
            group.setVpcId(null);
            resolveSubnets(group);
        }
        subnetGroups.put(regionalKey(name), group);
        subnetGroups.flush();
        return group;
    }

    public ClusterSubnetGroup deleteClusterSubnetGroup(String name) {
        // The read and the delete under the service's lock (mutate), which modifyClusterSubnetGroup holds from its
        // read to its write, so a delete can't land in between and be undone by that write.
        return mutate(() -> {
            ClusterSubnetGroup group = subnetGroups.get(regionalKey(name))
                    .orElseThrow(() -> new AwsException("ClusterSubnetGroupNotFoundFault",
                            "Cluster subnet group " + name + " not found", 400));
            // A group a cluster of the Region still uses is refused, naming one such cluster, as Redshift answers
            // (measured on AWS).
            regionalClusters().stream().filter(c -> name.equals(c.getClusterSubnetGroupName()))
                    .map(Cluster::getClusterIdentifier).sorted().findFirst().ifPresent(cluster -> {
                        throw new AwsException("InvalidClusterSubnetGroupStateFault", "Cannot delete the subnet group '"
                                + name + "' because at least one Cluster: " + cluster + " is still using it.", 400);
                    });
            subnetGroups.delete(regionalKey(name));
            subnetGroups.flush();
            return group;
        });
    }

    // ── Snapshot Copy Grant Operations ───────────────────────────────────────

    /**
     * AWS-managed Redshift key an account gets when CreateSnapshotCopyGrant omits KmsKeyId.
     * Floci has no per-account default key, so the alias ARN stands in for it: the value only
     * has to round-trip through Describe, which is what Terraform reads back.
     */
    private String defaultSnapshotCopyGrantKey() {
        return regionResolver.buildArn("kms", regionResolver.getRegion(), DEFAULT_SNAPSHOT_COPY_GRANT_KEY);
    }

    /**
     * AWS constrains a snapshot copy grant name to 1-63 characters, first a lowercase letter,
     * then lowercase letters, digits or single hyphens (no trailing or doubled hyphen). Names
     * Redshift rejects must not create here either, or Terraform sees a grant that cannot
     * exist upstream.
     */
    private static void validateSnapshotCopyGrantName(String name) {
        if (name == null || !name.matches("[a-z][a-z0-9-]{0,62}")
                || name.contains("--") || name.endsWith("-")) {
            throw new AwsException("InvalidParameterValue",
                    "SnapshotCopyGrantName must be 1-63 characters, start with a lowercase letter, "
                    + "and contain only lowercase letters, digits and non-consecutive hyphens", 400);
        }
    }

    // synchronized like createCluster: the free-name check and the write must not interleave,
    // or two concurrent creates of the same name both succeed and the second overwrites the first.
    public synchronized SnapshotCopyGrant createSnapshotCopyGrant(String name, String kmsKeyId, Map<String, String> tags) {
        validateSnapshotCopyGrantName(name);
        if (snapshotCopyGrants.get(regionalKey(name)).isPresent()) {
            throw new AwsException("SnapshotCopyGrantAlreadyExistsFault",
                    "Snapshot copy grant " + name + " already exists", 400);
        }
        String effectiveKey = (kmsKeyId != null && !kmsKeyId.isBlank()) ? kmsKeyId : defaultSnapshotCopyGrantKey();
        SnapshotCopyGrant grant = new SnapshotCopyGrant(name, effectiveKey);
        if (tags != null && !tags.isEmpty()) {
            grant.setTags(new LinkedHashMap<>(tags));
        }
        snapshotCopyGrants.put(regionalKey(name), grant);
        snapshotCopyGrants.flush();
        return grant;
    }

    /**
     * Pages grants by name, which is their primary key, so the order is stable across calls
     * and a marker stays resumable when grants are created or deleted between pages.
     *
     * <p>AWS documents SnapshotCopyGrantName and Marker as mutually exclusive, but models no
     * error for sending both, so this filters first and then paginates rather than rejecting
     * the combination: a name matches at most one grant, which fits in any page.
     */
    public PaginatedResult<SnapshotCopyGrant> describeSnapshotCopyGrants(String name, Integer maxRecords, String marker) {
        int pageSize = RedshiftPaging.maxRecords(maxRecords);

        List<SnapshotCopyGrant> matching;
        if (name != null && !name.isBlank()) {
            SnapshotCopyGrant grant = snapshotCopyGrants.get(regionalKey(name))
                    .orElseThrow(() -> new AwsException("SnapshotCopyGrantNotFoundFault",
                            "Snapshot copy grant " + name + " not found", 400));
            matching = List.of(grant);
        } else {
            matching = snapshotCopyGrants.scan(inRequestRegion());
        }

        return Pagination.paginate(matching, SnapshotCopyGrant::getSnapshotCopyGrantName,
                pageSize, marker, RedshiftPaging.MAX_MAX_RECORDS, RedshiftPaging.MAX_MAX_RECORDS,
                "InvalidParameterValue", "Marker");
    }

    public synchronized SnapshotCopyGrant deleteSnapshotCopyGrant(String name) {
        SnapshotCopyGrant grant = snapshotCopyGrants.get(regionalKey(name))
                .orElseThrow(() -> new AwsException("SnapshotCopyGrantNotFoundFault",
                        "Snapshot copy grant " + name + " not found", 400));
        boolean inUse = clusters.scan(k -> true).stream()
                .anyMatch(c -> name.equals(c.getSnapshotCopyGrantName())
                        && regionResolver.getRegion().equals(c.getSnapshotCopyDestinationRegion()));
        if (inUse) {
            throw new AwsException("InvalidSnapshotCopyGrantStateFault",
                    "Snapshot copy grant " + name + " is used by one or more clusters", 400);
        }
        snapshotCopyGrants.delete(regionalKey(name));
        snapshotCopyGrants.flush();
        return grant;
    }

    // ── Snapshot Copy Operations ─────────────────────────────────────────────

    public static final int DEFAULT_SNAPSHOT_COPY_RETENTION_DAYS = 7;
    // AWS reports -1 ("retain indefinitely") when ManualSnapshotRetentionPeriod is not given.
    private static final int RETAIN_MANUAL_SNAPSHOTS_INDEFINITELY = -1;

    /** Refuses a retention that the copies of automated snapshots cannot have: 1 to 35 days. */
    public static void validateSnapshotCopyRetention(int days) {
        if (days < 1 || days > 35) {
            throw new AwsException("InvalidRetentionPeriodFault",
                    "RetentionPeriod must be between 1 and 35 days.", 400);
        }
    }

    // Manual snapshots: -1 (indefinitely) or 1 to 3653 days.
    private static void validateManualRetention(int days) {
        if (days != RETAIN_MANUAL_SNAPSHOTS_INDEFINITELY && (days < 1 || days > 3653)) {
            throw new AwsException("InvalidRetentionPeriodFault",
                    "ManualSnapshotRetentionPeriod must be -1 or between 1 and 3653 days.", 400);
        }
    }

    /** Records the copy on the cluster; {@link #runSnapshotCopies} carries the snapshots to the destination. */
    public Cluster enableSnapshotCopy(String clusterIdentifier, String destinationRegion,
                                                   Integer retentionPeriod, Integer manualRetentionPeriod,
                                                   String snapshotCopyGrantName) {
        return mutateCluster(clusterIdentifier, () -> enableSnapshotCopyLocked(clusterIdentifier,
                destinationRegion, retentionPeriod, manualRetentionPeriod, snapshotCopyGrantName));
    }

    private Cluster enableSnapshotCopyLocked(String clusterIdentifier, String destinationRegion,
                                                   Integer retentionPeriod, Integer manualRetentionPeriod,
                                                   String snapshotCopyGrantName) {
        Cluster cluster = requireCluster(clusterIdentifier);
        if (cluster.getSnapshotCopyDestinationRegion() != null) {
            throw new AwsException("SnapshotCopyAlreadyEnabledFault",
                    "Snapshot copy is already enabled on cluster " + clusterIdentifier + ".", 400);
        }
        requireSnapshotCopyTarget(cluster, destinationRegion, retentionPeriod, manualRetentionPeriod,
                snapshotCopyGrantName);
        cluster.setSnapshotCopyDestinationRegion(destinationRegion);
        cluster.setSnapshotCopyRetentionPeriod(retentionPeriod == null ? DEFAULT_SNAPSHOT_COPY_RETENTION_DAYS
                : retentionPeriod);
        cluster.setSnapshotCopyManualRetentionPeriod(manualRetentionPeriod == null
                ? RETAIN_MANUAL_SNAPSHOTS_INDEFINITELY : manualRetentionPeriod);
        cluster.setSnapshotCopyGrantName(blankToNull(snapshotCopyGrantName));
        cluster.setSnapshotCopyEnabledAt(Instant.now());
        clusters.put(clusterIdentifier, cluster);
        clusters.flush();
        return cluster;
    }

    /**
     * Refuses what {@link #enableSnapshotCopy} refuses of the target, for an update that turns the copy to another
     * one off first.
     */
    public void requireSnapshotCopyTarget(String clusterIdentifier, String destinationRegion, Integer retentionPeriod,
                                          Integer manualRetentionPeriod, String snapshotCopyGrantName) {
        requireSnapshotCopyTarget(requireCluster(clusterIdentifier), destinationRegion, retentionPeriod,
                manualRetentionPeriod, snapshotCopyGrantName);
    }

    private void requireSnapshotCopyTarget(Cluster cluster, String destinationRegion, Integer retentionPeriod,
                                           Integer manualRetentionPeriod, String snapshotCopyGrantName) {
        if (!AwsRegions.isRegionId(destinationRegion)) {
            throw new AwsException("UnknownSnapshotCopyRegionFault",
                    "Unknown destination region: " + destinationRegion, 404);
        }
        if (destinationRegion.equals(clusterRegion(cluster))) {
            // A copy in the cluster's own Region would shadow the snapshots it was copied from.
            throw new AwsException("UnknownSnapshotCopyRegionFault",
                    "The destination region must differ from the cluster's region: " + destinationRegion, 404);
        }
        if (retentionPeriod != null) {
            validateSnapshotCopyRetention(retentionPeriod);
        }
        if (manualRetentionPeriod != null) {
            validateManualRetention(manualRetentionPeriod);
        }
        if (blankToNull(snapshotCopyGrantName) != null
                && snapshotCopyGrants.get(regionalKey(destinationRegion, snapshotCopyGrantName)).isEmpty()) {
            throw new AwsException("SnapshotCopyGrantNotFoundFault",
                    "Snapshot copy grant " + snapshotCopyGrantName + " not found", 400);
        }
    }

    public Cluster disableSnapshotCopy(String clusterIdentifier) {
        return mutateCluster(clusterIdentifier, () -> disableSnapshotCopyLocked(clusterIdentifier));
    }

    private Cluster disableSnapshotCopyLocked(String clusterIdentifier) {
        Cluster cluster = requireCluster(clusterIdentifier);
        if (cluster.getSnapshotCopyDestinationRegion() == null) {
            throw new AwsException("SnapshotCopyAlreadyDisabledFault",
                    "Snapshot copy is not enabled on cluster " + clusterIdentifier + ".", 400);
        }
        cluster.setSnapshotCopyDestinationRegion(null);
        cluster.setSnapshotCopyRetentionPeriod(null);
        cluster.setSnapshotCopyManualRetentionPeriod(null);
        cluster.setSnapshotCopyGrantName(null);
        cluster.setSnapshotCopyEnabledAt(null);
        clusters.put(clusterIdentifier, cluster);
        clusters.flush();
        return cluster;
    }

    public Cluster modifySnapshotCopyRetentionPeriod(String clusterIdentifier, int retentionPeriod,
                                                                  boolean manual) {
        return mutateCluster(clusterIdentifier,
                () -> modifySnapshotCopyRetentionPeriodLocked(clusterIdentifier, retentionPeriod, manual));
    }

    private Cluster modifySnapshotCopyRetentionPeriodLocked(String clusterIdentifier, int retentionPeriod,
                                                                  boolean manual) {
        Cluster cluster = requireCluster(clusterIdentifier);
        // SnapshotCopyDisabledFault, not ...AlreadyDisabledFault: the model lists only this one here.
        if (cluster.getSnapshotCopyDestinationRegion() == null) {
            throw new AwsException("SnapshotCopyDisabledFault",
                    "Snapshot copy is not enabled on cluster " + clusterIdentifier + ".", 400);
        }
        if (manual) {
            validateManualRetention(retentionPeriod);
            cluster.setSnapshotCopyManualRetentionPeriod(retentionPeriod);
        } else {
            validateSnapshotCopyRetention(retentionPeriod);
            cluster.setSnapshotCopyRetentionPeriod(retentionPeriod);
        }
        clusters.put(clusterIdentifier, cluster);
        clusters.flush();
        return cluster;
    }

    // ── Snapshot Schedule Operations ─────────────────────────────────────────

    private static final int SNAPSHOT_SCHEDULE_PAGE_MAX = 100;

    /** Refuses a retention of automated snapshots that a cluster of {@code nodeType} cannot have. */
    public static void validateAutomatedRetention(String nodeType, int retention) {
        boolean required = nodeType != null && (nodeType.startsWith("ra3.") || nodeType.startsWith("rg."));
        if (retention < 0 || retention > 35 || required && retention == 0) {
            throw new AwsException("InvalidParameterValue", "AutomatedSnapshotRetentionPeriod must be "
                    + (required ? "1" : "0") + " to 35 days", 400);
        }
    }

    /** A deterministic sweep; the lifecycle scheduler supplies now, tests supply a fixed instant. */
    void runSnapshotSchedules(Instant now) {
        for (AccountAwareStorageBackend.AccountEntry<Cluster> entry : clusters.scanAllAccountEntries(key -> true)) {
            if (Thread.currentThread().isInterrupted()) {
                return;
            }
            try {
                withResourceLock(entry.accountId(), RedshiftResourceType.CLUSTER.stem(), entry.key(), () -> {
                    Cluster cluster = clusters.getForAccount(entry.accountId(), entry.key()).orElse(null);
                    if (cluster != null) {
                        try {
                            runSnapshotSchedule(entry.accountId(), cluster, now);
                        } finally {
                            // Retention must not depend on the next dump succeeding.
                            expireAutomatedSnapshots(entry.accountId(), cluster.getClusterIdentifier(), cluster, now);
                        }
                    }
                    return null;
                });
            } catch (RuntimeException e) {
                LOG.warnv(e, "Could not process automated snapshots for account {0}, cluster {1}",
                        entry.accountId(), entry.key());
            }
        }
        for (AccountAwareStorageBackend.AccountEntry<Snapshot> entry : snapshots.scanAllAccountEntries(key -> true)) {
            if (!"automated".equals(entry.value().getSnapshotType())) {
                continue;
            }
            String clusterId = entry.value().getClusterIdentifier();
            try {
                withResourceLock(entry.accountId(), RedshiftResourceType.CLUSTER.stem(), clusterId, () -> {
                    if (clusters.getForAccount(entry.accountId(), clusterId).isEmpty()) {
                        removeAutomatedSnapshot(entry.accountId(), entry.key());
                    }
                    return null;
                });
            } catch (RuntimeException e) {
                LOG.warnv(e, "Could not clean up automated snapshot {0} in account {1}", entry.key(), entry.accountId());
            }
        }
        for (AccountAwareStorageBackend.AccountEntry<AutomatedSnapshotState> entry
                : automatedSnapshotStates.scanAllAccountEntries(key -> true)) {
            try {
                withResourceLock(entry.accountId(), RedshiftResourceType.CLUSTER.stem(), entry.key(), () -> {
                    if (clusters.getForAccount(entry.accountId(), entry.key()).isEmpty()) {
                        automatedSnapshotStates.deleteForAccount(entry.accountId(), entry.key());
                    }
                    return null;
                });
            } catch (RuntimeException e) {
                LOG.warnv(e, "Could not remove the automated snapshot checkpoint of cluster {0} in account {1}",
                        entry.key(), entry.accountId());
            }
        }
        expireManualSnapshots(now);
    }

    private static boolean isManualRetentionElapsed(Snapshot snapshot, int retentionDays, Instant now) {
        return retentionDays > 0 && snapshot.getSnapshotCreateTime() != null
                && !now.isBefore(snapshot.getSnapshotCreateTime().plus(retentionDays, ChronoUnit.DAYS));
    }

    /** Expires finite-retention manual snapshots, including final snapshots and CopyClusterSnapshot targets. */
    private void expireManualSnapshots(Instant now) {
        expireSnapshots(snapshots, (entry, snapshot) -> isManualSnapshotExpired(snapshot, now));
    }

    private void expireSnapshots(AccountAwareStorageBackend<Snapshot> store,
                                 BiPredicate<AccountAwareStorageBackend.AccountEntry<Snapshot>, Snapshot> expired) {
        for (AccountAwareStorageBackend.AccountEntry<Snapshot> entry : store.scanAllAccountEntries(key -> true)) {
            if (Thread.currentThread().isInterrupted()) {
                return;
            }
            try {
                withResourceLock(entry.accountId(), RedshiftResourceType.SNAPSHOT.stem(), entry.value().getSnapshotIdentifier(), () -> mutate(() -> {
                    // Read again under the lock: the scanned snapshot may have been modified or deleted meanwhile.
                    Snapshot current = store.getForAccount(entry.accountId(), entry.key()).orElse(null);
                    if (current == null || !expired.test(entry, current)) {
                        return null;
                    }
                    store.deleteAllAtomicallyForAccounts(Map.of(entry.accountId(), Set.of(entry.key())));
                    store.flush();
                    deleteSnapshotDump(entry.accountId(), current.getSqlDump());
                    return null;
                }));
            } catch (RuntimeException e) {
                LOG.warnv(e, "Could not expire Redshift snapshot {0} of account {1}; will retry",
                        entry.key(), entry.accountId());
            }
        }
    }

    private static boolean isManualSnapshotExpired(Snapshot snapshot, Instant now) {
        return "manual".equals(snapshot.getSnapshotType())
                && isManualRetentionElapsed(snapshot, snapshot.getManualSnapshotRetentionPeriod(), now);
    }

    private void runSnapshotSchedule(String accountId, Cluster cluster, Instant now) {
        if (!"available".equals(cluster.getClusterStatus()) || cluster.getAutomatedSnapshotRetentionPeriod() == 0) {
            return;
        }
        SnapshotSchedule schedule = cluster.getSnapshotScheduleIdentifier() == null ? null
                : snapshotSchedules.getForAccount(accountId,
                        regionalKey(clusterRegion(cluster), cluster.getSnapshotScheduleIdentifier())).orElseThrow(
                        () -> new AwsException("SnapshotScheduleNotFound", "The cluster's snapshot schedule is missing", 400));
        List<String> definitions = schedule == null ? List.of("rate(8 hours)")
                : List.copyOf(schedule.getScheduleDefinitions());
        Instant activation = cluster.getAutomatedSnapshotAnchor();
        if (schedule != null && schedule.getUpdatedAt() != null
                && (activation == null || schedule.getUpdatedAt().isAfter(activation))) {
            activation = schedule.getUpdatedAt();
        }
        String scheduleKey = cluster.getSnapshotGeneration() + "|" + cluster.getSnapshotScheduleIdentifier()
                + "|" + definitions + "|" + activation;
        String clusterId = cluster.getClusterIdentifier();
        AutomatedSnapshotState state = automatedSnapshotStates.getForAccount(accountId, clusterId).orElse(null);
        if (state == null || !scheduleKey.equals(state.scheduleKey())) {
            state = new AutomatedSnapshotState(scheduleKey, activation == null ? now : activation, null);
            automatedSnapshotStates.putAllAtomicallyForAccount(accountId, Map.of(clusterId, state));
        }
        Optional<Instant> due = RedshiftSnapshotSchedule.latestDue(definitions, state.anchor(), now);
        if (due.isEmpty()) {
            return;
        }
        Instant scheduled = due.get();
        String identity = clusterId + "|" + state.anchor() + "|" + scheduled;
        String snapshotId = "rs-auto-" + UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8));
        Instant last = state.lastScheduledTime();
        // The checkpoint lives in a separate store, so it can outlive a snapshot whose metadata never reached disk.
        if (last != null && (scheduled.isBefore(last)
                || scheduled.equals(last) && snapshots.getForAccount(accountId, snapshotId).isPresent())) {
            return;
        }
        boolean tooSoon = snapshots.scanForAccount(accountId, key -> true).stream()
                .filter(snapshot -> "automated".equals(snapshot.getSnapshotType()))
                .filter(snapshot -> clusterId.equals(snapshot.getClusterIdentifier()))
                .map(Snapshot::getSnapshotCreateTime).filter(time -> time != null)
                .anyMatch(time -> time.plus(Duration.ofHours(1)).isAfter(now));
        boolean completed = withResourceLock(accountId, RedshiftResourceType.SNAPSHOT.stem(), snapshotId, () -> {
            Snapshot existing = snapshots.getForAccount(accountId, snapshotId).orElse(null);
            if (existing == null) {
                if (tooSoon) {
                    return false;
                }
                createSnapshot(accountId, snapshotId, cluster, null, now, scheduled, null);
            } else if (!"automated".equals(existing.getSnapshotType())
                    || !clusterId.equals(existing.getClusterIdentifier()) || !scheduled.equals(existing.getScheduledTime())) {
                throw new AwsException("ClusterSnapshotAlreadyExists", "Snapshot identifier is already in use", 400);
            }
            return true;
        });
        if (!completed) {
            return;
        }
        automatedSnapshotStates.putAllAtomicallyForAccount(accountId, Map.of(clusterId,
                new AutomatedSnapshotState(scheduleKey, state.anchor(), scheduled)));
    }

    /** The Region the cluster was created in; the default Region for a cluster stored before clusters kept one. */
    private String clusterRegion(Cluster cluster) {
        return cluster.getSnapshotRegion() == null ? regionResolver.getDefaultRegion() : cluster.getSnapshotRegion();
    }

    private void expireAutomatedSnapshots(String accountId, String clusterId, Cluster cluster, Instant now) {
        List<Snapshot> automated = snapshots.scanForAccount(accountId, key -> true).stream()
                .filter(snapshot -> "automated".equals(snapshot.getSnapshotType()))
                .filter(snapshot -> clusterId.equals(snapshot.getClusterIdentifier()))
                .filter(snapshot -> snapshot.getSnapshotCreateTime() != null).toList();
        Snapshot latest = automated.stream().max(Comparator.comparing(Snapshot::getSnapshotCreateTime)
                .thenComparing(Snapshot::getSnapshotIdentifier)).orElse(null);
        for (Snapshot snapshot : automated) {
            boolean replacedCluster = cluster.getSnapshotGeneration() != null
                    && !Objects.equals(cluster.getSnapshotGeneration(), snapshot.getClusterGeneration());
            if (replacedCluster || cluster.getAutomatedSnapshotRetentionPeriod() == 0 || snapshot != latest
                    && !snapshot.getSnapshotCreateTime().plus(Duration.ofDays(cluster.getAutomatedSnapshotRetentionPeriod()))
                            .isAfter(now)) {
                removeAutomatedSnapshot(accountId, snapshot.getSnapshotIdentifier());
            }
        }
    }

    /**
     * One copy sweep: carries the snapshots of every copy-enabled cluster to its destination Region,
     * then removes the copies whose retention has run out. One snapshot failing is logged and retried
     * by the next sweep without stopping the rest.
     */
    void runSnapshotCopies(Instant now) {
        for (AccountAwareStorageBackend.AccountEntry<Cluster> entry : clusters.scanAllAccountEntries(key -> true)) {
            if (Thread.currentThread().isInterrupted()) {
                return;
            }
            if (entry.value().getSnapshotCopyDestinationRegion() != null) {
                copySnapshotsOf(entry.accountId(), entry.key(), now);
            }
        }
        expireSnapshotCopies(now);
    }

    private void copySnapshotsOf(String accountId, String clusterId, Instant now) {
        Cluster cluster = clusters.getForAccount(accountId, clusterId).orElse(null);
        if (cluster == null || cluster.getSnapshotCopyDestinationRegion() == null) {
            return;
        }
        if (cluster.getSnapshotCopyEnabledAt() == null) {
            // Enabled before the enable time was recorded: copy from now on rather than the whole history.
            cluster = backfillSnapshotCopyEnabledAt(accountId, clusterId, now);
            if (cluster == null) {
                return;
            }
        }
        String destination = cluster.getSnapshotCopyDestinationRegion();
        Instant enabledAt = cluster.getSnapshotCopyEnabledAt();
        List<String> candidates = snapshots.scanForAccount(accountId, key -> true).stream()
                .filter(snapshot -> clusterId.equals(snapshot.getClusterIdentifier()))
                .filter(snapshot -> "available".equals(snapshot.getStatus()))
                .filter(snapshot -> !snapshot.getCopiedToRegions().contains(destination))
                .filter(snapshot -> snapshot.getSnapshotCreateTime() != null
                        && !snapshot.getSnapshotCreateTime().isBefore(enabledAt))
                .map(Snapshot::getSnapshotIdentifier)
                .toList();
        for (String snapshotId : candidates) {
            try {
                copySnapshotToRegion(accountId, snapshotId, cluster);
            } catch (RuntimeException e) {
                // Without the stack: a snapshot that cannot be copied fails again every sweep.
                LOG.warnv("Could not copy Redshift snapshot {0} of account {1} to {2}; will retry: {3}",
                        snapshotId, accountId, destination, e.getMessage());
                LOG.debugv(e, "Copy failure of snapshot {0}", snapshotId);
            }
        }
    }

    private Cluster backfillSnapshotCopyEnabledAt(String accountId, String clusterId, Instant now) {
        return withResourceLock(accountId, RedshiftResourceType.CLUSTER.stem(), clusterId, () -> mutate(() -> {
            Cluster current = clusters.getForAccount(accountId, clusterId).orElse(null);
            if (current == null || current.getSnapshotCopyDestinationRegion() == null) {
                return null;
            }
            if (current.getSnapshotCopyEnabledAt() == null) {
                current.setSnapshotCopyEnabledAt(now);
                clusters.putForAccount(accountId, clusterId, current);
                clusters.flush();
            }
            return current;
        }));
    }

    private void copySnapshotToRegion(String accountId, String snapshotId, Cluster cluster) {
        String destination = cluster.getSnapshotCopyDestinationRegion();
        withResourceLock(accountId, RedshiftResourceType.SNAPSHOT.stem(), snapshotId, () -> {
            Snapshot source = snapshots.getForAccount(accountId, snapshotId).orElse(null);
            if (source == null || !"available".equals(source.getStatus())
                    || source.getCopiedToRegions().contains(destination)) {
                return null;
            }
            // The candidates were chosen before the locks: copying may since have been disabled, re-enabled
            // (which moves the enable time past this snapshot) or the cluster recreated.
            Cluster current = clusters.getForAccount(accountId, cluster.getClusterIdentifier()).orElse(null);
            if (current == null || !destination.equals(current.getSnapshotCopyDestinationRegion())
                    || current.getSnapshotCopyEnabledAt() == null || source.getSnapshotCreateTime() == null
                    || source.getSnapshotCreateTime().isBefore(current.getSnapshotCopyEnabledAt())) {
                return null;
            }
            String key = regionalKey(destination, snapshotId);
            Snapshot existing = snapshotCopies.getForAccount(accountId, key).orElse(null);
            if (existing != null) {
                if (Objects.equals(source.getSnapshotCreateTime(), existing.getSourceSnapshotCreateTime())) {
                    // A previous sweep committed this very copy and died before marking the source.
                    mutate(() -> markCopied(accountId, snapshotId, destination));
                } else {
                    // The source was deleted and recreated under the same name: the retained copy is an
                    // independent backup and must not be replaced.
                    LOG.warnv("Not copying Redshift snapshot {0} of account {1} to {2}: the destination already "
                            + "holds a retained copy of an earlier snapshot with this identifier",
                            snapshotId, accountId, destination);
                }
                return null;
            }
            Path dump;
            try {
                dump = copyDump(accountId, source, destination);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            Snapshot copy = buildSnapshotCopy(accountId, source, current, dump);
            try {
                mutate(() -> {
                    snapshotCopies.putAllAtomicallyForAccount(accountId, Map.of(key, copy));
                    // Hybrid flushes log instead of throwing: write the copy before the source marker that
                    // makes later sweeps skip it, so the marker never reaches disk ahead of the copy.
                    snapshotCopies.flush();
                    markCopied(accountId, snapshotId, destination);
                    snapshots.flush();
                    return null;
                });
            } catch (RuntimeException e) {
                // The records change in memory before they are flushed, so undo them before the dump goes.
                rollbackSnapshotCopy(accountId, key, source);
                deleteSnapshotDump(accountId, dump == null ? null : dump.toString());
                throw e;
            }
            return null;
        });
    }

    private void rollbackSnapshotCopy(String accountId, String key, Snapshot source) {
        try {
            mutate(() -> {
                snapshotCopies.deleteAllAtomicallyForAccounts(Map.of(accountId, Set.of(key)));
                snapshots.putAllAtomicallyForAccount(accountId, Map.of(source.getSnapshotIdentifier(), source));
                // The copy may already have been flushed before the failure.
                snapshotCopies.flush();
                snapshots.flush();
                return null;
            });
        } catch (RuntimeException rollbackFailure) {
            LOG.warnv(rollbackFailure, "Could not undo the failed copy of snapshot {0} to {1}", source.getSnapshotIdentifier(), key);
        }
    }

    private Snapshot buildSnapshotCopy(String accountId, Snapshot source, Cluster cluster, Path dump) {
        String destination = cluster.getSnapshotCopyDestinationRegion();
        Snapshot copy = new Snapshot(source);
        copy.setSnapshotArn(AwsArnUtils.Arn.of("redshift", destination, accountId,
                RedshiftResourceType.SNAPSHOT.prefix() + source.getClusterIdentifier() + "/" + source.getSnapshotIdentifier()).toString());
        copy.setSourceRegion(clusterRegion(cluster));
        copy.setSourceSnapshotArn(source.getSnapshotArn());
        copy.setSourceSnapshotCreateTime(source.getSnapshotCreateTime());
        copy.setSqlDump(dump == null ? null : dump.toString());
        copy.setCopiedToRegions(new LinkedHashSet<>());
        copy.setTags(new LinkedHashMap<>());
        copy.setAccountsWithRestoreAccess(new LinkedHashSet<>());
        copy.setKmsKeyId(Optional.ofNullable(cluster.getSnapshotCopyGrantName())
                .flatMap(name -> snapshotCopyGrants.getForAccount(accountId,
                        regionalKey(cluster.getSnapshotCopyDestinationRegion(), name)))
                .map(SnapshotCopyGrant::getKmsKeyId).orElse(null));
        if ("automated".equals(source.getSnapshotType())) {
            copy.setAutomatedSnapshotRetentionPeriod(cluster.getSnapshotCopyRetentionPeriod());
        } else {
            copy.setManualSnapshotRetentionPeriod(cluster.getSnapshotCopyManualRetentionPeriod());
        }
        return copy;
    }

    /** Copies the source dump into the destination Region's directory, or returns {@code null} for a metadata-only snapshot. */
    private Path copyDump(String accountId, Snapshot source, String destination) throws IOException {
        String stored = source.getSqlDump();
        if (stored == null || stored.isBlank()) {
            return null;
        }
        Path accountDir = accountDumpDir(accountId);
        Path destinationDir = accountDir.resolve("copies").resolve(destination).normalize();
        if (!destinationDir.startsWith(accountDir)) {
            throw new IOException("Invalid destination Region: " + destination);
        }
        return SnapshotDumpCopier.copy(Paths.get(stored), readDumpDir(accountId, stored), destinationDir);
    }

    /** Records that the snapshot has been carried to the Region, so a deleted or expired copy stays gone. */
    private Void markCopied(String accountId, String snapshotId, String destination) {
        Snapshot current = snapshots.getForAccount(accountId, snapshotId).orElse(null);
        if (current != null) {
            Snapshot marked = new Snapshot(current);
            marked.getCopiedToRegions().add(destination);
            snapshots.putAllAtomicallyForAccount(accountId, Map.of(snapshotId, marked));
        }
        return null;
    }

    private void expireSnapshotCopies(Instant now) {
        expireSnapshots(snapshotCopies,
                (entry, snapshot) -> isSnapshotCopyExpired(entry.accountId(), entry.key(), snapshot, now));
    }

    /**
     * Copied automated snapshots follow the source cluster's current copy retention, as
     * ModifySnapshotCopyRetentionPeriod changes existing ones; copied manual snapshots keep the
     * retention they were copied with.
     */
    private boolean isSnapshotCopyExpired(String accountId, String key, Snapshot copy, Instant now) {
        if (copy.getSnapshotCreateTime() == null) {
            return false;
        }
        int retention;
        if ("automated".equals(copy.getSnapshotType())) {
            String region = key.substring(0, key.indexOf(KEY_SEPARATOR));
            // A cluster recreated under the same name has a new generation and no say over the old copies.
            Integer current = clusters.getForAccount(accountId, copy.getClusterIdentifier())
                    .filter(cluster -> region.equals(cluster.getSnapshotCopyDestinationRegion()))
                    .filter(cluster -> Objects.equals(cluster.getSnapshotGeneration(), copy.getClusterGeneration()))
                    .map(Cluster::getSnapshotCopyRetentionPeriod).orElse(null);
            Integer stored = copy.getAutomatedSnapshotRetentionPeriod();
            retention = current != null ? current : stored != null ? stored : DEFAULT_SNAPSHOT_COPY_RETENTION_DAYS;
        } else {
            retention = copy.getManualSnapshotRetentionPeriod();
        }
        return isManualRetentionElapsed(copy, retention, now);
    }

    /** Deletes a snapshot's dump if it still lies in the account's directory; a failure is logged and the file left. */
    private void deleteSnapshotDump(String accountId, String stored) {
        if (stored == null || stored.isBlank()) {
            return;
        }
        Path file = Paths.get(stored).toAbsolutePath().normalize();
        if (!file.startsWith(accountDumpDir(accountId))) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            LOG.warnv(e, "Could not delete the dump file {0} of a Redshift snapshot", file);
        }
    }

    private void removeAutomatedSnapshot(String accountId, String snapshotId) {
        withResourceLock(accountId, RedshiftResourceType.SNAPSHOT.stem(), snapshotId, () -> mutate(() -> {
            Snapshot current = snapshots.getForAccount(accountId, snapshotId).orElse(null);
            if (current == null || !"automated".equals(current.getSnapshotType())) {
                return null;
            }
            snapshots.deleteAllAtomicallyForAccounts(Map.of(accountId, Set.of(snapshotId)));
            // Hybrid storage flushes lazily; a crash after the dump is gone would resurrect a dump-less snapshot.
            snapshots.flush();
            if (current.getSqlDump() != null) {
                Path file = Paths.get(current.getSqlDump()).toAbsolutePath().normalize();
                if (file.startsWith(accountDumpDir(accountId))) {
                    try {
                        Files.deleteIfExists(file);
                    } catch (IOException e) {
                        LOG.warnv(e, "Could not delete the dump of automated snapshot {0}", snapshotId);
                    }
                }
            }
            return null;
        }));
    }

    // The API reference allows only alphanumerics; the management guide's own example uses a hyphen.
    private static final Pattern SCHEDULE_IDENTIFIER = Pattern.compile("[A-Za-z0-9-]+");

    private static void validateScheduleDefinitions(List<String> definitions) {
        RedshiftSnapshotSchedule.validate(definitions);
    }

    private SnapshotSchedule requireSnapshotSchedule(String scheduleIdentifier) {
        return snapshotSchedules.get(regionalKey(scheduleIdentifier))
                .orElseThrow(() -> new AwsException("SnapshotScheduleNotFound",
                        "Snapshot schedule " + scheduleIdentifier + " not found", 400));
    }

    public synchronized SnapshotSchedule createSnapshotSchedule(String scheduleIdentifier, String description,
                                                                List<String> definitions, Map<String, String> tags) {
        return createSnapshotSchedule(scheduleIdentifier, description, definitions, tags, false);
    }

    /**
     * As above; with {@code dryRun}, returns the schedule the call would create after every check it makes, and
     * stores nothing, as AWS answers a dry run (measured in us-east-1).
     */
    public synchronized SnapshotSchedule createSnapshotSchedule(String scheduleIdentifier, String description,
                                                                List<String> definitions, Map<String, String> tags,
                                                                boolean dryRun) {
        String id = (scheduleIdentifier == null || scheduleIdentifier.isBlank())
                ? UUID.randomUUID().toString().replace("-", "")
                : scheduleIdentifier;
        if (!SCHEDULE_IDENTIFIER.matcher(id).matches()) {
            throw new AwsException("InvalidParameterValue",
                    "ScheduleIdentifier may contain only letters, digits and hyphens: " + id, 400);
        }
        if (snapshotSchedules.get(regionalKey(id)).isPresent()) {
            throw new AwsException("SnapshotScheduleAlreadyExists", "Snapshot schedule " + id + " already exists", 400);
        }
        validateScheduleDefinitions(definitions);
        SnapshotSchedule schedule = new SnapshotSchedule(id, description, definitions);
        schedule.setUpdatedAt(Instant.now());
        if (tags != null && !tags.isEmpty()) {
            schedule.setTags(new LinkedHashMap<>(tags));
        }
        if (dryRun) {
            return schedule;
        }
        snapshotSchedules.put(regionalKey(id), schedule);
        snapshotSchedules.flush();
        return schedule;
    }

    /**
     * Every filter given must match. An unknown schedule or cluster yields an empty list rather
     * than a fault: the model lists no errors for this operation.
     */
    public PaginatedResult<SnapshotSchedule> describeSnapshotSchedules(String scheduleIdentifier,
                                                                       String clusterIdentifier,
                                                                       List<String> tagKeys, List<String> tagValues,
                                                                       Integer maxRecords, String marker) {
        String clusterSchedule = null;
        if (clusterIdentifier != null && !clusterIdentifier.isBlank()) {
            clusterSchedule = regionalCluster(clusterIdentifier).map(Cluster::getSnapshotScheduleIdentifier).orElse(null);
            if (clusterSchedule == null) {
                return new PaginatedResult<>(List.of(), null);
            }
        }
        String byCluster = clusterSchedule;
        List<SnapshotSchedule> matching = snapshotSchedules.scan(inRequestRegion()).stream()
                .filter(s -> scheduleIdentifier == null || scheduleIdentifier.isBlank()
                        || scheduleIdentifier.equals(s.getScheduleIdentifier()))
                .filter(s -> byCluster == null || byCluster.equals(s.getScheduleIdentifier()))
                .filter(s -> RedshiftTags.hasAnyTag(s.getTags(), tagKeys, tagValues))
                .toList();
        return Pagination.paginate(matching, SnapshotSchedule::getScheduleIdentifier, maxRecords, marker,
                SNAPSHOT_SCHEDULE_PAGE_MAX, SNAPSHOT_SCHEDULE_PAGE_MAX, "InvalidParameterValue", "Marker");
    }

    /** Identifiers of the clusters currently using the schedule, sorted for a stable response. */
    public List<String> clustersUsingSnapshotSchedule(String scheduleIdentifier) {
        return regionalClusters().stream()
                .filter(c -> scheduleIdentifier.equals(c.getSnapshotScheduleIdentifier()))
                .map(Cluster::getClusterIdentifier)
                .sorted()
                .toList();
    }

    public synchronized SnapshotSchedule modifySnapshotSchedule(String scheduleIdentifier, List<String> definitions) {
        SnapshotSchedule current = requireSnapshotSchedule(scheduleIdentifier);
        validateScheduleDefinitions(definitions);
        SnapshotSchedule schedule = new SnapshotSchedule(scheduleIdentifier, current.getScheduleDescription(), definitions);
        schedule.setTags(new LinkedHashMap<>(current.getTags()));
        schedule.setUpdatedAt(Instant.now());
        snapshotSchedules.put(regionalKey(scheduleIdentifier), schedule);
        snapshotSchedules.flush();
        return schedule;
    }

    public synchronized void deleteSnapshotSchedule(String scheduleIdentifier) {
        requireSnapshotSchedule(scheduleIdentifier);
        if (!clustersUsingSnapshotSchedule(scheduleIdentifier).isEmpty()) {
            throw new AwsException("InvalidClusterSnapshotScheduleState",
                    "Snapshot schedule " + scheduleIdentifier + " is associated with one or more clusters.", 400);
        }
        snapshotSchedules.delete(regionalKey(scheduleIdentifier));
        snapshotSchedules.flush();
    }

    public Cluster modifyClusterSnapshotSchedule(String clusterIdentifier, String scheduleIdentifier,
                                                              boolean disassociate) {
        return mutateCluster(clusterIdentifier, () -> modifyClusterSnapshotScheduleLocked(clusterIdentifier,
                scheduleIdentifier, disassociate));
    }

    private Cluster modifyClusterSnapshotScheduleLocked(String clusterIdentifier, String scheduleIdentifier,
                                                              boolean disassociate) {
        Cluster cluster = requireCluster(clusterIdentifier);
        if (disassociate) {
            cluster.setSnapshotScheduleIdentifier(null);
        } else {
            if (scheduleIdentifier == null || scheduleIdentifier.isBlank()) {
                throw new AwsException("InvalidParameterValue",
                        "ScheduleIdentifier is required unless DisassociateSchedule is true", 400);
            }
            requireSnapshotSchedule(scheduleIdentifier);
            cluster.setSnapshotScheduleIdentifier(scheduleIdentifier);
        }
        cluster.setAutomatedSnapshotAnchor(Instant.now());
        clusters.put(clusterIdentifier, cluster);
        clusters.flush();
        return cluster;
    }

    // ── Tagging Operations ───────────────────────────────────────────────────

    /** A resolved tag target: its current tags plus a sink that persists an updated map. */
    private record TagHandle(Map<String, String> tags, Consumer<Map<String, String>> save,
                             Consumer<Map<String, String>> restore) {}

    public record TaggedResource(String resourceName, String resourceType, String tagKey, String tagValue) {}

    public Map<String, String> listTagsForResource(String resourceName) {
        return Map.copyOf(resolveTagHandle(resourceName).tags());
    }

    /**
     * The tags held on the cluster, snapshot, parameter group, subnet group, snapshot copy grant, snapshot schedule,
     * event subscription or integration stored under {@code arn}, or on a resource of a registered {@link TagStore},
     * in the account and Region it names, read in place and matched on the whole ARN; empty for an ARN naming nothing
     * stored.
     */
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "redshift")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String resource = parsed.resource();
        int sep = resource.indexOf(':');
        if (sep < 0 || parsed.region().isBlank() || !arn.equals(AwsArnUtils.Arn.of("redshift", parsed.region(),
                parsed.accountId(), resource).toString())) {
            return Map.of();
        }
        String account = parsed.accountId();
        String region = parsed.region();
        String id = resource.substring(sep + 1);
        Map<String, String> tags = switch (ArnResourcePrefix.forStem(
                RedshiftResourceType.values(), resource.substring(0, sep))) {
            case CLUSTER -> AccountAwareStorageBackend.readInAccount(clusters, account, id)
                    .filter(cluster -> clusterRegion(cluster).equals(region)).map(Cluster::getTags).orElse(null);
            case SNAPSHOT -> storedSnapshot(arn, account, region, id).map(Snapshot::getTags).orElse(null);
            case PARAMETER_GROUP -> AccountAwareStorageBackend.readInAccount(parameterGroups, account,
                    regionalKey(region, id)).map(ClusterParameterGroup::getTags).orElse(null);
            case SUBNET_GROUP -> AccountAwareStorageBackend.readInAccount(subnetGroups, account,
                    regionalKey(region, id)).map(ClusterSubnetGroup::getTags).orElse(null);
            case SNAPSHOT_COPY_GRANT -> AccountAwareStorageBackend.readInAccount(snapshotCopyGrants, account,
                    regionalKey(region, id)).map(SnapshotCopyGrant::getTags).orElse(null);
            case SNAPSHOT_SCHEDULE -> AccountAwareStorageBackend.readInAccount(snapshotSchedules, account,
                    regionalKey(region, id)).map(SnapshotSchedule::getTags).orElse(null);
            case EVENT_SUBSCRIPTION -> events == null ? null : events.storedTags(account, region, id);
            case INTEGRATION -> AccountAwareStorageBackend.readInAccount(integrations, account, id)
                    .filter(integration -> arn.equals(integration.getIntegrationArn()))
                    .map(Integration::getTags).orElse(null);
            case null, default -> {
                TagStore store = tagStores.get(resource.substring(0, sep));
                yield store == null ? null : store.storedTags(account, region, id);
            }
        };
        Map<String, String> held = new LinkedHashMap<>();
        if (tags != null) {
            tags.forEach((key, value) -> {
                if (key != null && value != null) {
                    held.put(key, value);
                }
            });
        }
        return held;
    }

    /**
     * The snapshot {@code <cluster>/<name>} names in {@code account}, read in place: the copy kept in {@code region}
     * before the snapshot itself, as tagging finds it, each only when its ARN is {@code arn} (one recording none, from
     * before snapshots did, when it is of that cluster).
     */
    private Optional<Snapshot> storedSnapshot(String arn, String account, String region, String id) {
        String name = id.substring(id.indexOf('/') + 1);
        Predicate<Snapshot> named = isNamed(arn, id);
        return AccountAwareStorageBackend.readInAccount(snapshotCopies, account, regionalKey(region, name))
                .filter(named)
                .or(() -> AccountAwareStorageBackend.readInAccount(snapshots, account, name).filter(named));
    }

    /** Whether {@code arn}, whose resource ends in {@code id}, a {@code <cluster>/<name>}, is a snapshot's own ARN. */
    private static Predicate<Snapshot> isNamed(String arn, String id) {
        return snapshot -> snapshot.getSnapshotArn() == null
                ? id.equals(snapshot.getClusterIdentifier() + "/" + snapshot.getSnapshotIdentifier())
                : arn.equals(snapshot.getSnapshotArn());
    }

    public synchronized void createTags(String resourceName, Map<String, String> tags) {
        String subscriptionName = eventSubscriptionTagName(resourceName);
        if (subscriptionName != null) {
            eventService().addSubscriptionTags(subscriptionName, tags);
            return;
        }
        TagHandle handle = resolveTagHandle(resourceName);
        commitTags(handle, TagCommits.with(handle.tags(), tags));
    }

    public synchronized void deleteTags(String resourceName, Collection<String> tagKeys) {
        String subscriptionName = eventSubscriptionTagName(resourceName);
        if (subscriptionName != null) {
            eventService().deleteSubscriptionTags(subscriptionName, tagKeys);
            return;
        }
        TagHandle handle = resolveTagHandle(resourceName);
        commitTags(handle, TagCommits.without(handle.tags(), tagKeys));
    }

    /**
     * Gives the resource the handle names its new tags and stores it; if the store refuses the write the resource is
     * given the tags it had back, so the tags IAM reads are the ones the store accepted.
     */
    private static void commitTags(TagHandle handle, Map<String, String> updated) {
        TagCommits.commit(() -> handle.save().accept(updated), handle.tags(), handle.restore());
    }

    public List<TaggedResource> describeTags(String resourceName, String resourceType,
                                             List<String> tagKeys, List<String> tagValues) {
        BiPredicate<String, String> tagFilter = RedshiftTags.filter(tagKeys, tagValues);
        List<TaggedResource> result = new ArrayList<>();
        if (resourceName != null && !resourceName.isBlank()) {
            TagHandle handle = resolveTagHandle(resourceName);
            String type = arnResourceType(resourceName);
            addTaggedResources(result, resourceName, type, handle.tags(), tagFilter);
            return result;
        }
        if (resourceType == null || RedshiftResourceType.CLUSTER.stem().equalsIgnoreCase(resourceType)) {
            for (Cluster c : regionalClusters()) {
                addTaggedResources(result, clusterArn(c.getClusterIdentifier()), RedshiftResourceType.CLUSTER.stem(), c.getTags(), tagFilter);
            }
        }
        if (resourceType == null || RedshiftResourceType.SNAPSHOT.stem().equalsIgnoreCase(resourceType)) {
            for (Snapshot s : snapshots.scan(k -> true)) {
                if (!isInRequestRegion(s)
                        || snapshotCopies.get(regionalKey(s.getSnapshotIdentifier())).isPresent()) {
                    continue;
                }
                addTaggedResources(result, snapshotArn(s.getClusterIdentifier(), s.getSnapshotIdentifier()),
                        RedshiftResourceType.SNAPSHOT.stem(), s.getTags(), tagFilter);
            }
            for (Snapshot s : copiesInRegion(regionResolver.getRegion())) {
                addTaggedResources(result, s.getSnapshotArn(), RedshiftResourceType.SNAPSHOT.stem(), s.getTags(), tagFilter);
            }
        }
        if (resourceType == null || RedshiftResourceType.PARAMETER_GROUP.stem().equalsIgnoreCase(resourceType)) {
            for (ClusterParameterGroup g : parameterGroups.scan(inRequestRegion())) {
                addTaggedResources(result, parameterGroupArn(g.getParameterGroupName()),
                        RedshiftResourceType.PARAMETER_GROUP.stem(), g.getTags(), tagFilter);
            }
        }
        if (resourceType == null || RedshiftResourceType.SUBNET_GROUP.stem().equalsIgnoreCase(resourceType)) {
            for (ClusterSubnetGroup g : subnetGroups.scan(inRequestRegion())) {
                addTaggedResources(result, subnetGroupArn(g.getClusterSubnetGroupName()),
                        RedshiftResourceType.SUBNET_GROUP.stem(), g.getTags(), tagFilter);
            }
        }
        if (resourceType == null || RedshiftResourceType.SNAPSHOT_COPY_GRANT.stem().equalsIgnoreCase(resourceType)) {
            for (SnapshotCopyGrant g : snapshotCopyGrants.scan(inRequestRegion())) {
                addTaggedResources(result, snapshotCopyGrantArn(g.getSnapshotCopyGrantName()),
                        RedshiftResourceType.SNAPSHOT_COPY_GRANT.stem(), g.getTags(), tagFilter);
            }
        }
        if (resourceType == null || RedshiftResourceType.SNAPSHOT_SCHEDULE.stem().equalsIgnoreCase(resourceType)) {
            for (SnapshotSchedule s : snapshotSchedules.scan(inRequestRegion())) {
                addTaggedResources(result, snapshotScheduleArn(s.getScheduleIdentifier()),
                        RedshiftResourceType.SNAPSHOT_SCHEDULE.stem(), s.getTags(), tagFilter);
            }
        }
        if (resourceType == null || RedshiftResourceType.INTEGRATION.stem().equalsIgnoreCase(resourceType)) {
            for (Integration integration : integrations.scan(k -> true)) {
                if (isInRequestRegion(integration)) {
                    addTaggedResources(result, integration.getIntegrationArn(), RedshiftResourceType.INTEGRATION.stem(),
                            integration.getTags(), tagFilter);
                }
            }
        }
        if (events != null && (resourceType == null || RedshiftResourceType.EVENT_SUBSCRIPTION.stem().equalsIgnoreCase(resourceType))) {
            for (EventSubscription subscription : events.describeSubscriptions(null, null, null, null, null).items()) {
                addTaggedResources(result, regionResolver.buildArn("redshift", regionResolver.getRegion(),
                                RedshiftResourceType.EVENT_SUBSCRIPTION.resource(subscription.getCustSubscriptionId())),
                        RedshiftResourceType.EVENT_SUBSCRIPTION.stem(), subscription.getTags(), tagFilter);
            }
        }
        for (Map.Entry<String, TagStore> store : tagStores.entrySet()) {
            if (resourceType == null || store.getKey().equalsIgnoreCase(resourceType)) {
                store.getValue().tagsById().forEach((id, tags) -> addTaggedResources(result,
                        regionResolver.buildArn("redshift", regionResolver.getRegion(), store.getKey() + ":" + id),
                        store.getKey(), tags, tagFilter));
            }
        }
        return result;
    }

    private void addTaggedResources(List<TaggedResource> out, String arn, String type,
                                     Map<String, String> tags, BiPredicate<String, String> tagFilter) {
        for (Map.Entry<String, String> e : tags.entrySet()) {
            if (!tagFilter.test(e.getKey(), e.getValue())) {
                continue;
            }
            out.add(new TaggedResource(arn, type, e.getKey(), e.getValue()));
        }
    }

    private String arnResourceType(String resourceName) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resourceName);
        String resource = arn.resource();
        int sep = resource.indexOf(':');
        return resource.substring(0, sep);
    }

    /** The ARN of a cluster of the request's account and Region, as Redshift's tag calls take it. */
    public String clusterArn(String clusterIdentifier) {
        return regionResolver.buildArn("redshift", regionResolver.getRegion(), RedshiftResourceType.CLUSTER.prefix() + clusterIdentifier);
    }

    /** The ARN of a cluster of {@code accountId}, in the Region it was created in. */
    private String clusterArn(String accountId, Cluster cluster) {
        String region = clusterRegion(cluster);
        return new AwsArnUtils.Arn(regionResolver.partitionForRegion(region), "redshift", region, accountId,
                RedshiftResourceType.CLUSTER.resource(cluster.getClusterIdentifier())).toString();
    }

    private String snapshotArn(String clusterIdentifier, String snapshotIdentifier) {
        return regionResolver.buildArn("redshift", regionResolver.getRegion(),
                RedshiftResourceType.SNAPSHOT.prefix() + clusterIdentifier + "/" + snapshotIdentifier);
    }

    /** The ARN of a cluster parameter group of the request's account and Region, as the tag calls take it. */
    public String parameterGroupArn(String parameterGroupName) {
        return regionResolver.buildArn("redshift", regionResolver.getRegion(), RedshiftResourceType.PARAMETER_GROUP.prefix() + parameterGroupName);
    }

    /** The ARN of a cluster subnet group of the request's account and Region, as the tag calls take it. */
    public String subnetGroupArn(String name) {
        return regionResolver.buildArn("redshift", regionResolver.getRegion(), RedshiftResourceType.SUBNET_GROUP.prefix() + name);
    }

    /** The ARN of an event subscription of the request's account and Region, as the tag calls take it. */
    public String eventSubscriptionArn(String name) {
        return regionResolver.buildArn("redshift", regionResolver.getRegion(),
                RedshiftResourceType.EVENT_SUBSCRIPTION.resource(name));
    }

    private String snapshotCopyGrantArn(String name) {
        return regionResolver.buildArn("redshift", regionResolver.getRegion(), RedshiftResourceType.SNAPSHOT_COPY_GRANT.resource(name));
    }

    private String snapshotScheduleArn(String scheduleIdentifier) {
        return regionResolver.buildArn("redshift", regionResolver.getRegion(), RedshiftResourceType.SNAPSHOT_SCHEDULE.resource(scheduleIdentifier));
    }

    /**
     * Resolves a tagging ResourceName to its backing resource.
     *
     * Redshift ARNs have the shape {@code arn:aws:redshift:<region>:<account>:<type>:<id>},
     * where {@code <type>} is one of {@code cluster}, {@code snapshot} (id shape
     * {@code <clusterId>/<snapshotId>}), {@code parametergroup}, {@code subnetgroup},
     * {@code snapshotcopygrant}, {@code snapshotschedule} or {@code integration}. Unlike RDS's tag
     * resolution, there is no bare-name fallback: Redshift tagging is new, so there is no
     * existing caller to stay backward compatible with.
     */
    private AwsArnUtils.Arn requireTagArn(String resourceName) {
        if (resourceName == null || resourceName.isBlank()) {
            throw new AwsException("InvalidParameterValue", "ResourceName is required.", 400);
        }
        if (!AwsArnUtils.looksLikeArn(resourceName)) {
            throw new AwsException("InvalidParameterValue", "ResourceName must be a Redshift ARN: " + resourceName, 400);
        }
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(resourceName);
        } catch (IllegalArgumentException malformed) {
            throw new AwsException("InvalidParameterValue", "Invalid resource name: " + resourceName, 400);
        }
        if (!"redshift".equals(arn.service())) {
            throw new AwsException("InvalidParameterValue", "Invalid resource name: " + resourceName, 400);
        }
        // Resources here are stored per caller account and their ARNs minted in the caller's
        // partition and region, so an ARN naming another partition, account or region, or leaving
        // one out, cannot be a local resource. ResourceNotFoundFault (404) is the not-found fault
        // CreateTags/DeleteTags/DescribeTags all model; resolving by id alone would tag the
        // local resource of the same name.
        if (!regionResolver.getPartition().equals(arn.partition())
                || !regionResolver.getAccountId().equals(arn.accountId())
                || !regionResolver.getRegion().equals(arn.region())) {
            throw new AwsException("ResourceNotFoundFault", "Resource " + resourceName + " not found", 404);
        }
        return arn;
    }

    private String eventSubscriptionTagName(String resourceName) {
        String resource = requireTagArn(resourceName).resource();
        String prefix = RedshiftResourceType.EVENT_SUBSCRIPTION.prefix();
        return resource.startsWith(prefix) ? resource.substring(prefix.length()) : null;
    }

    private TagHandle resolveTagHandle(String resourceName) {
        AwsArnUtils.Arn arn = requireTagArn(resourceName);
        String resource = arn.resource();
        int sep = resource.indexOf(':');
        if (sep < 0) {
            throw new AwsException("InvalidParameterValue", "Invalid resource name: " + resourceName, 400);
        }
        String type = resource.substring(0, sep);
        String id = resource.substring(sep + 1);

        return switch (ArnResourcePrefix.forStem(RedshiftResourceType.values(), type)) {
            case EVENT_SUBSCRIPTION -> {
                if (id.isBlank()) {
                    throw new AwsException("InvalidParameterValue", "Invalid resource name: " + resourceName, 400);
                }
                EventSubscription subscription = eventService().describeSubscriptions(id, null, null, null, null)
                        .items().getFirst();
                yield new TagHandle(subscription.getTags(), updated -> eventService().replaceSubscriptionTags(id, updated),
                        updated -> { });
            }
            case CLUSTER -> {
                Cluster cluster = requireCluster(id);
                yield new TagHandle(cluster.getTags(), updated -> {
                    cluster.setTags(updated);
                    clusters.put(id, cluster);
                    clusters.flush();
                }, cluster::setTags);
            }
            case SNAPSHOT -> {
                String snapshotId = id.substring(id.indexOf('/') + 1);
                String copyKey = regionalKey(arn.region(), snapshotId);
                Snapshot copy = snapshotCopies.get(copyKey).filter(isNamed(resourceName, id)).orElse(null);
                if (copy != null) {
                    yield new TagHandle(copy.getTags(), updated -> {
                        copy.setTags(updated);
                        snapshotCopies.put(copyKey, copy);
                        snapshotCopies.flush();
                    }, copy::setTags);
                }
                Snapshot snapshot = snapshots.get(snapshotId).filter(isNamed(resourceName, id))
                        .orElseThrow(() -> new AwsException("ClusterSnapshotNotFound", "Snapshot " + snapshotId + " not found", 404));
                yield new TagHandle(snapshot.getTags(), updated -> {
                    snapshot.setTags(updated);
                    snapshots.put(snapshotId, snapshot);
                    snapshots.flush();
                }, snapshot::setTags);
            }
            case PARAMETER_GROUP -> {
                ClusterParameterGroup group = parameterGroups.get(regionalKey(id))
                        .orElseThrow(() -> new AwsException("ClusterParameterGroupNotFound", "Cluster parameter group " + id + " not found", 404));
                yield new TagHandle(group.getTags(), updated -> {
                    group.setTags(updated);
                    parameterGroups.put(regionalKey(id), group);
                    parameterGroups.flush();
                }, group::setTags);
            }
            case SUBNET_GROUP -> {
                ClusterSubnetGroup group = subnetGroups.get(regionalKey(id))
                        .orElseThrow(() -> new AwsException("ClusterSubnetGroupNotFoundFault", "Cluster subnet group " + id + " not found", 400));
                yield new TagHandle(group.getTags(), updated -> {
                    group.setTags(updated);
                    subnetGroups.put(regionalKey(id), group);
                    subnetGroups.flush();
                }, group::setTags);
            }
            case SNAPSHOT_COPY_GRANT -> {
                // ResourceNotFoundFault, not SnapshotCopyGrantNotFoundFault: this path is only
                // reached from CreateTags/DeleteTags/DescribeTags, and those three list
                // ResourceNotFoundFault (404) for a missing resource and do not list the
                // grant-specific fault at all. The three sibling cases above are consistent
                // for the same reason -- ClusterNotFound, ClusterSnapshotNotFound and
                // ClusterParameterGroupNotFound are each modelled at 404. The grant fault is
                // modelled at 400, so emitting it here would pair a code with a status the
                // model never gives it.
                SnapshotCopyGrant grant = snapshotCopyGrants.get(regionalKey(id))
                        .orElseThrow(() -> new AwsException("ResourceNotFoundFault", "Snapshot copy grant " + id + " not found", 404));
                yield new TagHandle(grant.getTags(), updated -> {
                    grant.setTags(updated);
                    snapshotCopyGrants.put(regionalKey(id), grant);
                    snapshotCopyGrants.flush();
                }, grant::setTags);
            }
            case SNAPSHOT_SCHEDULE -> {
                // ResourceNotFoundFault for the same reason as snapshotcopygrant above.
                SnapshotSchedule schedule = snapshotSchedules.get(regionalKey(id))
                        .orElseThrow(() -> new AwsException("ResourceNotFoundFault", "Snapshot schedule " + id + " not found", 404));
                yield new TagHandle(schedule.getTags(), updated -> {
                    schedule.setTags(updated);
                    snapshotSchedules.put(regionalKey(id), schedule);
                    snapshotSchedules.flush();
                }, schedule::setTags);
            }
            case INTEGRATION -> {
                // ResourceNotFoundFault for the same reason as snapshotcopygrant above.
                Integration integration = integrations.get(id)
                        .filter(stored -> resourceName.equals(stored.getIntegrationArn()))
                        .orElseThrow(() -> new AwsException("ResourceNotFoundFault",
                                "Integration " + id + " not found", 404));
                yield new TagHandle(integration.getTags(), updated -> {
                    integration.setTags(updated);
                    integrations.put(id, integration);
                    integrations.flush();
                }, integration::setTags);
            }
            case null, default -> {
                TagStore store = tagStores.get(type);
                if (store == null) {
                    throw new AwsException("InvalidParameterValue",
                            "Tagging for resource type '" + type + "' is not supported: " + resourceName, 400);
                }
                yield new TagHandle(store.tags(id), updated -> store.replaceTags(id, updated),
                        previous -> { });
            }
        };
    }

    // ── Proxy Helpers (shared with modify/reboot/restore) ────────────────────

    private static final String CLUSTER_DB_NAME = "dev";

    private static AwsException clusterStartFailure(String context, Exception e) {
        if (e instanceof ContainerRejectedException) {
            // A 500 makes SDKs retry the same rejected create for minutes.
            return new AwsException("InsufficientClusterCapacity", e.getMessage(), 400);
        }
        return new AwsException("InternalFailure", context + e.getMessage(), 500);
    }

    private int allocateProxyPort() {
        int base = config.services().redshift().proxyBasePort();
        int max = config.services().redshift().proxyMaxPort();
        for (int port = base; port <= max; port++) {
            if (usedPorts.add(port)) {
                return port;
            }
        }
        throw new AwsException("InsufficientClusterCapacity",
                "No available Redshift proxy ports in range " + base + "-" + max, 503);
    }

    private boolean stopProxyAndReleasePortSafely(String identifier, int proxyPort) {
        boolean proxyStopped = false;
        try {
            proxyManager.stopProxy(relayKey(clusters.accountId(), identifier));
            proxyStopped = true;
        } catch (Exception ex) {
            LOG.warnv(ex, "Failed to stop proxy for cluster {0}; leaking proxy port {1} to prevent reallocation", identifier, proxyPort);
        }
        if (proxyStopped) {
            releaseProxyPort(proxyPort);
        }
        return proxyStopped;
    }

    public void releaseProxyPort(int port) {
        if (port > 0) {
            usedPorts.remove(port);
        }
    }

    /**
     * Hands out a proxy port from the shared pool. Redshift Serverless workgroups draw from the same
     * range as provisioned clusters, so both must reserve through this service or they could be given
     * the same port.
     */
    public int reserveProxyPort() {
        return allocateProxyPort();
    }

    /** Reserves a specific port, e.g. one persisted before a restart. Returns false if it is taken. */
    public boolean reserveProxyPort(int port) {
        return port > 0 && usedPorts.add(port);
    }

    /** The address and port clients use to reach a proxy bound to {@code proxyPort}. */
    public Endpoint advertisedEndpoint(int proxyPort) {
        return proxyEndpoint(proxyPort);
    }

    private Endpoint proxyEndpoint(int proxyPort) {
        String host = config.services().redshift().endpointHost()
                .filter(h -> !h.isBlank())
                .orElseGet(dockerHostResolver::resolve);
        return new Endpoint(host, proxyPort);
    }

    private String relayKey(String accountId, String clusterIdentifier) {
        return accountId + ":" + clusterIdentifier;
    }

    // Classifies a proxy login against current cluster state: the master pair and any live
    // GetClusterCredentials credential both run the backend leg as the cluster master, a known
    // broker user with a stale password is rejected, everyone else passes through to the backend.
    // Reading cluster state per call means a ModifyCluster password change takes effect for new
    // connections without a proxy restart.
    private PasswordValidator passwordValidatorFor(String accountId, String clusterIdentifier) {
        return PasswordValidator.in(() -> clusterVpc(accountId, clusterIdentifier), (user, password) -> {
            Optional<Cluster> cluster = clusters.getForAccount(accountId, clusterIdentifier);
            if (cluster.isEmpty()) {
                // No cluster row to validate against: vouch for nothing. Falling through to the
                // broker would classify an unknown user as PASSTHROUGH, and the wire proxy reads
                // isMaster from its own start-time config, so a PASSTHROUGH there still opens the
                // backend as master, authenticating any password for the master username.
                return PasswordValidator.AuthResult.REJECT;
            }
            Cluster c = cluster.get();
            if (user.equals(c.getMasterUsername())) {
                // The master username is authoritative here: a wrong password must be rejected,
                // never handed to the broker (which only knows minted DbUsers) and never passed
                // through as if the user were unknown.
                return password.equals(c.getMasterPassword())
                        ? PasswordValidator.AuthResult.MASTER_EQUIVALENT
                        : PasswordValidator.AuthResult.REJECT;
            }
            return switch (credentialBroker.classify(accountId, clusterIdentifier, user, password)) {
                case MASTER_EQUIVALENT -> PasswordValidator.AuthResult.MASTER_EQUIVALENT;
                case REJECT -> PasswordValidator.AuthResult.REJECT;
                case PASSTHROUGH -> PasswordValidator.AuthResult.PASSTHROUGH;
            };
        });
    }

    /**
     * Where a cluster is: in its subnet group's VPC, or without one in the default VPC, as Redshift puts it, and in
     * the VPC of each endpoint that leads to it, which reports its address. A group that is not there tells no VPC.
     * Null for a publicly accessible one, which any VPC reaches.
     */
    private VpcResource clusterVpc(String accountId, String clusterIdentifier) {
        Cluster cluster = clusters.getForAccount(accountId, clusterIdentifier).orElse(null);
        if (cluster == null) {
            return VpcResource.UNKNOWN;
        }
        if (cluster.isPubliclyAccessible()) {
            return null;
        }
        String region = clusterRegion(cluster);
        VpcResource vpc = subnetGroupVpc(accountId, region, cluster.getClusterSubnetGroupName());
        for (AccountAwareStorageBackend.AccountEntry<EndpointAccess> entry
                : endpointVpcs.leadingTo(accountId, region, clusterIdentifier)) {
            EndpointAccess endpoint = entry.value();
            vpc = vpc.and(vpcResources.in(entry.accountId(), region, endpoint.getVpcId(), endpoint
                    .getNetworkInterfaces().stream().map(EndpointAccess.NetworkInterface::subnetId).toList()));
        }
        return vpc;
    }

    private VpcResource subnetGroupVpc(String accountId, String region, String name) {
        if (name == null || name.isBlank()) {
            return vpcResources.in(accountId, region, null, List.of());
        }
        return subnetGroups.getForAccount(accountId, regionalKey(region, name))
                .map(group -> vpcResources.in(accountId, region, group.getVpcId(), group.getSubnetIds()))
                .orElse(VpcResource.UNKNOWN);
    }

    // Package-private hook for tests: passwordValidatorFor is otherwise private.
    PasswordValidator passwordValidatorForTesting(String accountId, String clusterIdentifier) {
        return passwordValidatorFor(accountId, clusterIdentifier);
    }
}
