package io.floci.aws.services.eventbridge;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ArnResourcePrefix;
import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestShapeCheck;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.StarWildcard;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.common.StripedLocks;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.TagCommits;
import io.floci.aws.services.eventbridge.EventBridgeKeyAccess.KeyUse;
import io.floci.aws.services.eventbridge.model.ApiDestination;
import io.floci.aws.services.eventbridge.model.ApiDestinationState;
import io.floci.aws.services.eventbridge.model.Archive;
import io.floci.aws.services.eventbridge.model.ArchiveState;
import io.floci.aws.services.eventbridge.model.ArchivedEvent;
import io.floci.aws.services.eventbridge.model.Connection;
import io.floci.aws.services.eventbridge.model.ConnectionState;
import io.floci.aws.services.eventbridge.model.EcsParameters;
import io.floci.aws.services.eventbridge.model.EventBus;
import io.floci.aws.services.eventbridge.model.RedshiftDataParameters;
import io.floci.aws.services.eventbridge.model.Replay;
import io.floci.aws.services.eventbridge.model.ReplayState;
import io.floci.aws.services.eventbridge.model.Rule;
import io.floci.aws.services.eventbridge.model.RuleState;
import io.floci.aws.services.eventbridge.model.Target;
import io.floci.aws.services.eventbridgev2.EventBridgeV2ResourceType;
import io.floci.aws.services.eventbridgev2.EventBridgeV2Service;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.StoredPolicyPrincipals;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.pipes.PipesFilterMatcher;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService;
import io.floci.aws.services.secretsmanager.SecretsManagerResourceType;
import io.floci.core.storage.StorageBackend;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.core.storage.AccountAwareStorageBackend.getInAccount;
import static io.floci.aws.core.storage.AccountAwareStorageBackend.putInAccount;
import static io.floci.aws.core.storage.AccountAwareStorageBackend.readInAccount;
import static io.floci.aws.core.storage.AccountAwareStorageBackend.scanInAccount;

@ApplicationScoped
public class EventBridgeService implements ResourceProvider, StoredResourceArns {

    private static final Logger LOG = Logger.getLogger(EventBridgeService.class);
    private static final int MAX_LIST_LIMIT = 100;
    private static final int MAX_IP_ADDRESS_LENGTH = 45;
    private static final String ARCHIVE_KEY_PREFIX = "archive:";
    private static final String ARCHIVED_EVENTS_KEY_PREFIX = "archivedEvents:";
    private static final List<String> REQUIRED_TEST_EVENT_FIELDS =
            List.of("id", "detail-type", "source", "account", "time", "region");
    private static final List<String> REQUIRED_ENTRY_FIELDS = List.of("Source", "DetailType", "Detail");
    /** What the source of an AWS service's event starts with. AWS takes no such event of a caller. */
    private static final String SERVICE_SOURCE = "aws.";
    /** Marks an event a Floci service sends, which alone meets a managed rule. */
    private static final String SERVICE_EVENT = "ServiceEvent";
    /**
     * What a PutPermission naming no action permits, as botocore documents the operation: "permits the specified Amazon
     * Web Services account or Amazon Web Services organization to put events to the specified event bus".
     */
    private static final String PUT_EVENTS = IamAuthorizedActions.actionFor("events", "PutEvents");
    private static final Set<String> NUMERIC_OPERATORS = Set.of("=", ">", ">=", "<", "<=");
    private static final List<String> ANYTHING_BUT_OPERATORS =
            List.of("prefix", "suffix", "equals-ignore-case", "wildcard");
    /** Envelope fields an event pattern can match, each with the entry key that holds its value. */
    private static final Map<String, String> ENVELOPE_FIELDS = Map.of("version", "Version", "id", "Id", "time", "Time");
    /** The fields {@link #matchesPattern} reads from an entry's own keys; it reads any other from {@link #OTHER_FIELDS}. */
    private static final Set<String> ENTRY_FIELDS = Stream.concat(ENVELOPE_FIELDS.keySet().stream(),
            Stream.of("source", "detail-type", "account", "region", "resources", "detail"))
            .collect(Collectors.toUnmodifiableSet());
    /** Entry key of an object with the event's top-level fields that have no entry key of their own. */
    static final String OTHER_FIELDS = "OtherFields";
    /** Entry key of the ARNs of the rules an entry goes to alone, as a replay's {@code FilterArns} name them. */
    static final String ONLY_RULES = "OnlyRules";
    /** The field of an event that names the replay it comes from. */
    static final String REPLAY_NAME = "replay-name";
    /** How the name of the rule begins that EventBridge manages for an archive. */
    private static final String ARCHIVE_RULE = "Events-Archive-";

    private final StorageBackend<String, EventBus> busStore;
    private final StorageBackend<String, Rule> ruleStore;
    private final StorageBackend<String, List<Target>> targetStore;
    private final StorageBackend<String, Archive> archiveStore;
    private final StorageBackend<String, List<ArchivedEvent>> archivedEventStore;
    private final StripedLocks archiveLocks = new StripedLocks(256);
    /**
     * One lock per bus, taken by every writer of a stored bus: create, update, delete, the permission writes and the
     * tag writes. The store is the only thing locked while it is held, apart from the rule scan a delete does, so it
     * takes no part in a deadlock.
     */
    private final StripedLocks busLocks = new StripedLocks(256);
    /**
     * One lock per rule, taken by every writer of a stored rule and of its targets: putRule, the managed-rule writes,
     * enable, disable, the target writes, delete and the tag writes. Like the bus lock it holds only the stores: the
     * scheduler, the tagging service and the dispatcher are called outside it. No writer takes a bus lock while
     * holding a rule lock or the other way round, so the two cannot take part in a deadlock.
     */
    private final StripedLocks ruleLocks = new StripedLocks(256);
    private final StorageBackend<String, Replay> replayStore;
    private final StorageBackend<String, Connection> connectionStore;
    private final StorageBackend<String, ApiDestination> apiDestinationStore;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final RuleScheduler ruleScheduler;
    private final TargetDispatcher dispatcher;
    private final ResourceGroupsTaggingService resourceGroupsTaggingService;
    private final ReplayDispatcher replayDispatcher;
    private final Object replayLock = new Object();
    private final AppSyncTargetValidator appSyncTargetValidator;
    private final EventBridgeTargetLookup targetLookup;
    private final Clock clock;
    private final Instance<EventBridgeV2Service> v2Service;
    private final Instance<KmsService> kmsService;
    private final Instance<ConnectionSecrets> connectionSecrets;
    /** One lock per connection, taken by every writer of a stored connection and of its secret. */
    private final StripedLocks connectionLocks = new StripedLocks(256);
    private final ServiceRoleAuthorizer serviceRoles;
    private StoredPolicyPrincipals policyPrincipals = StoredPolicyPrincipals.NONE;

    public EventBridgeService(StorageFactory storageFactory,
                              EmulatorConfig config,
                              RegionResolver regionResolver,
                              ObjectMapper objectMapper,
                              RuleScheduler ruleScheduler,
                              TargetDispatcher dispatcher,
                              ReplayDispatcher replayDispatcher,
                              ResourceGroupsTaggingService resourceGroupsTaggingService,
                              AppSyncTargetValidator appSyncTargetValidator,
                              Instance<EventBridgeV2Service> v2Service,
                              ServiceRoleAuthorizer serviceRoles) {
        this(storageFactory, config, regionResolver, objectMapper, ruleScheduler, dispatcher, replayDispatcher,
                resourceGroupsTaggingService, appSyncTargetValidator, v2Service, null, null, serviceRoles);
    }

    @Inject
    public EventBridgeService(StorageFactory storageFactory,
                              EmulatorConfig config,
                              RegionResolver regionResolver,
                              ObjectMapper objectMapper,
                              RuleScheduler ruleScheduler,
                              TargetDispatcher dispatcher,
                              ReplayDispatcher replayDispatcher,
                              ResourceGroupsTaggingService resourceGroupsTaggingService,
                              AppSyncTargetValidator appSyncTargetValidator,
                              Instance<EventBridgeV2Service> v2Service,
                              Instance<KmsService> kmsService,
                              Instance<ConnectionSecrets> connectionSecrets,
                              ServiceRoleAuthorizer serviceRoles) {
        this(
                storageFactory.create("eventbridge", "eventbridge-buses.json",
                        new TypeReference<Map<String, EventBus>>() {}),
                storageFactory.create("eventbridge", "eventbridge-rules.json",
                        new TypeReference<Map<String, Rule>>() {}),
                storageFactory.create("eventbridge", "eventbridge-targets.json",
                        new TypeReference<Map<String, List<Target>>>() {}),
                storageFactory.create("eventbridge", "eventbridge-archives.json",
                        new TypeReference<Map<String, Archive>>() {}),
                storageFactory.create("eventbridge", "eventbridge-archived-events.json",
                        new TypeReference<Map<String, List<ArchivedEvent>>>() {}),
                storageFactory.create("eventbridge", "eventbridge-replays.json",
                        new TypeReference<Map<String, Replay>>() {}),
                storageFactory.create("eventbridge", "eventbridge-connections.json",
                        new TypeReference<Map<String, Connection>>() {}),
                storageFactory.create("eventbridge", "eventbridge-api-destinations.json",
                        new TypeReference<Map<String, ApiDestination>>() {}),
                regionResolver, objectMapper, ruleScheduler, dispatcher, replayDispatcher,
                resourceGroupsTaggingService, appSyncTargetValidator, v2Service, kmsService, connectionSecrets,
                Clock.systemUTC(), serviceRoles
        );
    }

    EventBridgeService(StorageBackend<String, EventBus> busStore,
                       StorageBackend<String, Rule> ruleStore,
                       StorageBackend<String, List<Target>> targetStore,
                       StorageBackend<String, Archive> archiveStore,
                       StorageBackend<String, List<ArchivedEvent>> archivedEventStore,
                       StorageBackend<String, Replay> replayStore,
                       StorageBackend<String, Connection> connectionStore,
                       StorageBackend<String, ApiDestination> apiDestinationStore,
                       RegionResolver regionResolver,
                       ObjectMapper objectMapper,
                       RuleScheduler ruleScheduler,
                       TargetDispatcher dispatcher,
                       ReplayDispatcher replayDispatcher,
                       ResourceGroupsTaggingService resourceGroupsTaggingService,
                       AppSyncTargetValidator appSyncTargetValidator,
                       ServiceRoleAuthorizer serviceRoles) {
        this(busStore, ruleStore, targetStore, archiveStore, archivedEventStore, replayStore, connectionStore,
                apiDestinationStore, regionResolver, objectMapper, ruleScheduler, dispatcher, replayDispatcher,
                resourceGroupsTaggingService, appSyncTargetValidator, null, Clock.systemUTC(), serviceRoles);
    }

    EventBridgeService(StorageBackend<String, EventBus> busStore,
                       StorageBackend<String, Rule> ruleStore,
                       StorageBackend<String, List<Target>> targetStore,
                       StorageBackend<String, Archive> archiveStore,
                       StorageBackend<String, List<ArchivedEvent>> archivedEventStore,
                       StorageBackend<String, Replay> replayStore,
                       StorageBackend<String, Connection> connectionStore,
                       StorageBackend<String, ApiDestination> apiDestinationStore,
                       RegionResolver regionResolver,
                       ObjectMapper objectMapper,
                       RuleScheduler ruleScheduler,
                       TargetDispatcher dispatcher,
                       ReplayDispatcher replayDispatcher,
                       ResourceGroupsTaggingService resourceGroupsTaggingService,
                       AppSyncTargetValidator appSyncTargetValidator,
                       Clock clock,
                       ServiceRoleAuthorizer serviceRoles) {
        this(busStore, ruleStore, targetStore, archiveStore, archivedEventStore, replayStore, connectionStore,
                apiDestinationStore, regionResolver, objectMapper, ruleScheduler, dispatcher, replayDispatcher,
                resourceGroupsTaggingService, appSyncTargetValidator, null, clock, serviceRoles);
    }

    EventBridgeService(StorageBackend<String, EventBus> busStore,
                       StorageBackend<String, Rule> ruleStore,
                       StorageBackend<String, List<Target>> targetStore,
                       StorageBackend<String, Archive> archiveStore,
                       StorageBackend<String, List<ArchivedEvent>> archivedEventStore,
                       StorageBackend<String, Replay> replayStore,
                       StorageBackend<String, Connection> connectionStore,
                       StorageBackend<String, ApiDestination> apiDestinationStore,
                       RegionResolver regionResolver,
                       ObjectMapper objectMapper,
                       RuleScheduler ruleScheduler,
                       TargetDispatcher dispatcher,
                       ReplayDispatcher replayDispatcher,
                       ResourceGroupsTaggingService resourceGroupsTaggingService,
                       AppSyncTargetValidator appSyncTargetValidator,
                       Instance<EventBridgeV2Service> v2Service,
                       ServiceRoleAuthorizer serviceRoles) {
        this(busStore, ruleStore, targetStore, archiveStore, archivedEventStore, replayStore, connectionStore,
                apiDestinationStore, regionResolver, objectMapper, ruleScheduler, dispatcher, replayDispatcher,
                resourceGroupsTaggingService, appSyncTargetValidator, v2Service, Clock.systemUTC(), serviceRoles);
    }

    EventBridgeService(StorageBackend<String, EventBus> busStore,
                       StorageBackend<String, Rule> ruleStore,
                       StorageBackend<String, List<Target>> targetStore,
                       StorageBackend<String, Archive> archiveStore,
                       StorageBackend<String, List<ArchivedEvent>> archivedEventStore,
                       StorageBackend<String, Replay> replayStore,
                       StorageBackend<String, Connection> connectionStore,
                       StorageBackend<String, ApiDestination> apiDestinationStore,
                       RegionResolver regionResolver,
                       ObjectMapper objectMapper,
                       RuleScheduler ruleScheduler,
                       TargetDispatcher dispatcher,
                       ReplayDispatcher replayDispatcher,
                       ResourceGroupsTaggingService resourceGroupsTaggingService,
                       AppSyncTargetValidator appSyncTargetValidator,
                       Instance<EventBridgeV2Service> v2Service,
                       Clock clock,
                       ServiceRoleAuthorizer serviceRoles) {
        this(busStore, ruleStore, targetStore, archiveStore, archivedEventStore, replayStore, connectionStore,
                apiDestinationStore, regionResolver, objectMapper, ruleScheduler, dispatcher, replayDispatcher,
                resourceGroupsTaggingService, appSyncTargetValidator, v2Service, null, null, clock, serviceRoles);
    }

    EventBridgeService(StorageBackend<String, EventBus> busStore,
                       StorageBackend<String, Rule> ruleStore,
                       StorageBackend<String, List<Target>> targetStore,
                       StorageBackend<String, Archive> archiveStore,
                       StorageBackend<String, List<ArchivedEvent>> archivedEventStore,
                       StorageBackend<String, Replay> replayStore,
                       StorageBackend<String, Connection> connectionStore,
                       StorageBackend<String, ApiDestination> apiDestinationStore,
                       RegionResolver regionResolver,
                       ObjectMapper objectMapper,
                       RuleScheduler ruleScheduler,
                       TargetDispatcher dispatcher,
                       ReplayDispatcher replayDispatcher,
                       ResourceGroupsTaggingService resourceGroupsTaggingService,
                       AppSyncTargetValidator appSyncTargetValidator,
                       Instance<EventBridgeV2Service> v2Service,
                       Instance<KmsService> kmsService,
                       Instance<ConnectionSecrets> connectionSecrets,
                       Clock clock,
                       ServiceRoleAuthorizer serviceRoles) {
        this.clock = clock;
        this.serviceRoles = serviceRoles;
        this.busStore = busStore;
        this.ruleStore = ruleStore;
        this.targetStore = targetStore;
        this.archiveStore = archiveStore;
        this.archivedEventStore = archivedEventStore;
        this.replayStore = replayStore;
        this.connectionStore = connectionStore;
        this.apiDestinationStore = apiDestinationStore;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
        this.ruleScheduler = ruleScheduler;
        this.dispatcher = dispatcher;
        this.replayDispatcher = replayDispatcher;
        this.resourceGroupsTaggingService = resourceGroupsTaggingService;
        this.appSyncTargetValidator = appSyncTargetValidator;
        this.targetLookup = new EventBridgeTargetLookup(busStore, ruleStore, targetStore, regionResolver);
        this.v2Service = v2Service;
        this.kmsService = kmsService;
        this.connectionSecrets = connectionSecrets;
    }

    @Inject
    void policyPrincipals(StoredPolicyPrincipals policyPrincipals) {
        this.policyPrincipals = policyPrincipals;
    }

    /**
     * A resource saved before accounts kept their own, under a key with no account prefix, belongs to the account its
     * ARN names, and moves there before the first request, so a read by name in another account finds none of them
     * instead of taking it into its own. Targets and archived events name no owner and go with their rule and their
     * archive, before it; those without one, as any resource whose ARN names no account, are the default account's.
     * Connections and API destinations were first saved after accounts kept their own, so none is without one.
     */
    void registerLegacyOwners() {
        Function<Rule, String> ruleOwner = rule -> AwsArnUtils.accountOrDefault(rule.getArn(), rule.getAccountId());
        AccountAwareStorageBackend.moveLegacyFollowers(ruleStore, ruleOwner, targetStore, (key, rule) -> key);
        AccountAwareStorageBackend.registerLegacyOwner(ruleStore, ruleOwner);
        AccountAwareStorageBackend.registerLegacyOwner(targetStore, targets -> null);
        Function<Archive, String> archiveOwner = archive -> AwsArnUtils.accountOrDefault(archive.getArchiveArn(), null);
        AccountAwareStorageBackend.moveLegacyFollowers(archiveStore, archiveOwner, archivedEventStore,
                (key, archive) -> ARCHIVED_EVENTS_KEY_PREFIX + key.substring(ARCHIVE_KEY_PREFIX.length()));
        AccountAwareStorageBackend.registerLegacyOwner(archiveStore, archiveOwner);
        AccountAwareStorageBackend.registerLegacyOwner(archivedEventStore, events -> null);
        AccountAwareStorageBackend.registerLegacyOwner(busStore,
                bus -> AwsArnUtils.accountOrDefault(bus.getArn(), null));
        AccountAwareStorageBackend.registerLegacyOwner(replayStore,
                replay -> AwsArnUtils.accountOrDefault(replay.getReplayArn(), replay.getAccountId()));
    }

    @PostConstruct
    void init() {
        registerLegacyOwners();
        if (ruleScheduler != null) {
            List<Rule> allRules = ruleStore instanceof AccountAwareStorageBackend<Rule> aware
                    ? aware.scanAllAccounts()
                    : ruleStore.scan(k -> true);
            allRules.forEach(this::startSchedulerIfNeeded);
            LOG.infov("EventBridge initialized, {0} scheduler(s) restored", ruleScheduler.getActiveSchedulerCount());
        }
    }

    // ──────────────────────────── Event Buses ────────────────────────────

    public EventBus getOrCreateDefaultBus(String region) {
        return getOrCreateDefaultBus(region, null);
    }

    /** The default bus of {@code accountId}, created if missing, or of the caller's account when it is null. */
    private EventBus getOrCreateDefaultBus(String region, String accountId) {
        String key = busKey(region, "default");
        return getInAccount(busStore, accountId, key).orElseGet(() -> {
            String owner = accountId != null ? accountId : regionResolver.getAccountId();
            EventBus bus = new EventBus(
                    "default",
                    regionResolver.buildArn("events", region, owner, EventBridgeResourceType.EVENT_BUS.resource("default")),
                    null,
                    clock.instant()
            );
            putInAccount(busStore, accountId, key, bus);
            return bus;
        });
    }

    public EventBus createEventBus(String name, String description,
                                   Map<String, String> tags, String region) {
        return createEventBus(name, null, description, tags, region);
    }

    public EventBus createEventBus(String name, String eventSourceName, String description,
                                   Map<String, String> tags, String region) {
        return createEventBus(name, eventSourceName, description, null, KeyUse.UNASKED, null, null, tags, region);
    }

    /**
     * Creates a custom bus with the KMS key, dead-letter queue and log configuration the request
     * gives, as {@code CreateEventBus} takes them; a null member leaves the bus without it. The
     * dead-letter and log configurations are stored as their JSON, as {@link #updateEventBus} does.
     * A non-null {@code eventSourceName} makes it a partner bus, which takes the source's name.
     *
     * @param keyUse asked for the key before the bus is made with it
     */
    public EventBus createEventBus(String name, String eventSourceName, String description,
                                   String kmsKeyIdentifier, KeyUse keyUse, String deadLetterConfig, String logConfig,
                                   Map<String, String> tags, String region) {
        if (eventSourceName == null) {
            validateCustomEventBusName(name);
        } else {
            validatePartnerEventBusName(name, eventSourceName);
        }
        validateEventBusDescription(description);
        validateKeyIdentifier(kmsKeyIdentifier);
        String deadLetterArn = deadLetterArn(deadLetterConfig);
        if (deadLetterArn != null && !AwsArnUtils.isArn(deadLetterArn)) {
            throw EventBridgeErrors.malformedArn(deadLetterArn);
        }
        String key = busKey(region, name);
        String arn = regionResolver.buildArn("events", region, EventBridgeResourceType.EVENT_BUS.prefix() + name);
        if (busStore.get(key).isPresent()) {
            throw EventBridgeErrors.busAlreadyExists(name);
        }
        keyUse.requireNamed(arn, kmsKeyIdentifier);
        EventBus bus;
        synchronized (busLock(region, name)) {
            if (busStore.get(key).isPresent()) {
                throw EventBridgeErrors.busAlreadyExists(name);
            }
            bus = new EventBus(
                    name,
                    arn,
                    description,
                    clock.instant()
            );
            bus.setKmsKeyIdentifier(busKeyArn(kmsKeyIdentifier, arn));
            if (deadLetterConfig != null && !deadLetterConfig.isBlank()) {
                bus.setDeadLetterConfig(deadLetterConfig);
            }
            if (logConfig != null && !logConfig.isBlank()) {
                bus.setLogConfig(logConfig);
            }
            if (tags != null) {
                bus.getTags().putAll(tags);
            }
            busStore.put(key, bus);
        }
        // Told outside the bus's lock: the tagging service takes its own lock, and may call back into a tag write.
        if (tags != null) {
            resourceGroupsTaggingService.tagResources(List.of(bus.getArn()), tags, region);
        }
        LOG.infov("Created event bus: {0} in region {1}", name, region);
        return bus;
    }

    public void deleteEventBus(String nameOrArn, String region) {
        if (nameOrArn == null || nameOrArn.isBlank()) {
            throw new AwsException("ValidationException", "EventBus name is required.", 400);
        }
        // The API models a name alone. The ARN of a bus of this account and Region is taken too; any other is refused
        // by the pattern of a name.
        EventBusReference named = busNamedBy(nameOrArn, region);
        String name = named.elsewhere() ? nameOrArn : named.name();
        validateEventBusNameForMutation(name);
        if ("default".equals(name)) {
            throw EventBridgeErrors.cannotDeleteDefaultBus();
        }
        String key = busKey(region, name);
        EventBus bus;
        synchronized (busLock(region, name)) {
            bus = busStore.get(key).orElse(null);
            if (bus == null) {
                return;
            }
            String rulePrefix = ruleKeyPrefix(region, name);
            boolean hasRules = ruleStore.scan(k -> k.startsWith(rulePrefix)).stream()
                    .anyMatch(rule -> name.equals(rule.getEventBusName()));
            if (hasRules) {
                throw EventBridgeErrors.busHasRules();
            }
            busStore.delete(key);
            policyPrincipals.keep(bus.getArn(), null);
        }
        resourceGroupsTaggingService.deleteResources(List.of(bus.getArn()), region);
        LOG.infov("Deleted event bus: {0}", name);
    }

    public EventBus describeEventBus(String name, String region) {
        String effectiveName = busNameHere(name, region);
        if ("default".equals(effectiveName)) {
            return getOrCreateDefaultBus(region);
        }
        return busStore.get(busKey(region, effectiveName))
                .orElseThrow(() -> EventBridgeErrors.busNotFound(effectiveName));
    }

    /** The key an event bus reports for the one a request gives: its ARN or its alias's, null for an empty one. */
    private static String busKeyArn(String kmsKeyIdentifier, String busArn) {
        return kmsKeyIdentifier == null || kmsKeyIdentifier.isEmpty() ? null
                : EventBridgeKeyAccess.arnOf(kmsKeyIdentifier, busArn);
    }

    /**
     * Changes what the request gives of a bus. An empty {@code kmsKeyIdentifier} takes the bus's key off it.
     *
     * @param keyUse asked for the key the request gives or takes off, before anything of the bus changes
     */
    public EventBus updateEventBus(String name,
                                   String description,
                                   String kmsKeyIdentifier,
                                   KeyUse keyUse,
                                   String deadLetterConfig,
                                   String logConfig,
                                   String region) {
        validateEventBusDescription(description);
        validateKeyIdentifier(kmsKeyIdentifier);
        if (name != null) {
            validateEventBusNameForMutation(name);
        }
        // Name identifies the bus; never mutated (AWS does not support rename).
        String effectiveName = name == null ? "default" : name;
        if (kmsKeyIdentifier != null) {
            EventBus bus = describeEventBus(effectiveName, region);
            keyUse.requireNamed(bus.getArn(), kmsKeyIdentifier);
            if (kmsKeyIdentifier.isEmpty() && bus.getKmsKeyIdentifier() != null) {
                keyUse.requireTakenOff(bus.getArn(), bus.getKmsKeyIdentifier());
            }
        }
        synchronized (busLock(region, effectiveName)) {
            return updateEventBusLocked(effectiveName, description, kmsKeyIdentifier, deadLetterConfig, logConfig,
                    region);
        }
    }

    private EventBus updateEventBusLocked(String effectiveName, String description, String kmsKeyIdentifier,
                                          String deadLetterConfig, String logConfig, String region) {
        EventBus bus = "default".equals(effectiveName)
                ? getOrCreateDefaultBus(region)
                : busStore.get(busKey(region, effectiveName))
                        .orElseThrow(() -> EventBridgeErrors.busNotFound(effectiveName));

        // Description accepts an explicit empty string so callers can clear it. A null value means
        // the field was omitted and must remain unchanged.
        boolean dirty = false;
        if (description != null && !description.equals(bus.getDescription())) {
            bus.setDescription(description);
            dirty = true;
        }
        String busKey = busKeyArn(kmsKeyIdentifier, bus.getArn());
        if (kmsKeyIdentifier != null && !Objects.equals(busKey, bus.getKmsKeyIdentifier())) {
            bus.setKmsKeyIdentifier(busKey);
            dirty = true;
        }
        if (deadLetterConfig != null && !deadLetterConfig.isBlank()) {
            // An empty ARN takes the dead-letter queue away.
            String kept = "".equals(deadLetterArn(deadLetterConfig)) ? null : deadLetterConfig;
            if (!Objects.equals(kept, bus.getDeadLetterConfig())) {
                bus.setDeadLetterConfig(kept);
                dirty = true;
            }
        }
        if (logConfig != null && !logConfig.isBlank()
                && !logConfig.equals(bus.getLogConfig())) {
            bus.setLogConfig(logConfig);
            dirty = true;
        }

        if (dirty) {
            busStore.put(busKey(region, effectiveName), bus);
            LOG.infov("Updated event bus: {0} (arn={1}) in region {2}",
                    effectiveName, bus.getArn(), region);
        }
        return bus;
    }

    /**
     * Puts a bus's KMS key, dead-letter configuration and log configuration back to the values given,
     * exactly: unlike {@link #updateEventBus} a null clears the setting. Used by a failed
     * CloudFormation update to undo an in-place update.
     */
    public EventBus restoreEventBusConfiguration(String name, String kmsKeyIdentifier, String deadLetterConfig,
                                                 String logConfig, String region) {
        String key = busKey(region, name);
        synchronized (busLock(region, name)) {
            EventBus bus = busStore.get(key).orElseThrow(() -> EventBridgeErrors.busNotFound(name));
            bus.setKmsKeyIdentifier(kmsKeyIdentifier);
            bus.setDeadLetterConfig(deadLetterConfig);
            bus.setLogConfig(logConfig);
            busStore.put(key, bus);
            LOG.infov("Restored event bus configuration: {0} in region {1}", name, region);
            return bus;
        }
    }

    /** Puts a bus's description back, exactly: unlike {@link #updateEventBus} a null removes it. */
    public void restoreEventBusDescription(String name, String description, String region) {
        String key = busKey(region, name);
        synchronized (busLock(region, name)) {
            EventBus bus = busStore.get(key).orElseThrow(() -> EventBridgeErrors.busNotFound(name));
            bus.setDescription(description);
            busStore.put(key, bus);
        }
    }

    /** Puts back the policy a bus had before a CloudFormation update that failed, none for null. */
    public void restoreEventBusPolicy(String name, String policy, String region) {
        String key = busKey(region, name);
        synchronized (busLock(region, name)) {
            storePolicy(key, busStore.get(key).orElseThrow(() -> EventBridgeErrors.busNotFound(name)), policy);
        }
        LOG.infov("Restored the policy of event bus {0} in region {1}", name, region);
    }

    private void validateCustomEventBusName(String name) {
        if (name == null || name.isBlank()) {
            throw new AwsException("ValidationException", "EventBus name is required.", 400);
        }
        if (name.length() > 256
                || !name.matches("[.\\-_A-Za-z0-9]+")
                || "default".equals(name)) {
            throw new AwsException("ValidationException",
                    "Invalid custom event bus name: " + name, 400);
        }
    }

    public static final Pattern PARTNER_EVENT_SOURCE_NAME =
            Pattern.compile("aws\\.partner(/[\\.\\-_A-Za-z0-9]+){2,}");
    private static final Pattern EVENT_BUS_NAME = Pattern.compile("[/\\.\\-_A-Za-z0-9]+");

    private void validatePartnerEventBusName(String name, String eventSourceName) {
        List<String> violations = new ArrayList<>(nameViolations("name", name, 256, EVENT_BUS_NAME));
        violations.addAll(nameViolations("eventSourceName", eventSourceName, 256, PARTNER_EVENT_SOURCE_NAME));
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
        if (!eventSourceName.equals(name)) {
            throw new AwsException("ValidationException",
                    "Partner event bus name must match its event source name: " + eventSourceName, 400);
        }
    }

    private void validateEventBusDescription(String description) {
        if (description != null && description.length() > 512) {
            throw new AwsException("ValidationException",
                    "EventBus description must not exceed 512 characters.", 400);
        }
    }

    private void validateEventBusNameForMutation(String name) {
        if (name.isEmpty()
                || name.length() > 256
                || !name.matches("[/\\.\\-_A-Za-z0-9]+")) {
            throw new AwsException("ValidationException",
                    "Invalid event bus name: " + name, 400);
        }
    }

    public List<EventBus> listEventBuses(String namePrefix, String region) {
        getOrCreateDefaultBus(region);
        String storagePrefix = "bus:" + region + ":";
        List<EventBus> result = busStore.scan(k -> {
            if (!k.startsWith(storagePrefix)) return false;
            if (namePrefix == null || namePrefix.isBlank()) return true;
            String busName = k.substring(storagePrefix.length());
            return busName.startsWith(namePrefix);
        });
        return result;
    }

    public PaginatedResult<EventBus> listEventBuses(String namePrefix, Integer limit, String nextToken,
                                                    String region) {
        validatePageRequest(limit, nextToken);
        String filter = namePrefix == null || namePrefix.isBlank() ? "" : namePrefix;
        String scope = "buses:" + Digests.sha256Hex(regionResolver.getAccountId() + ":" + region + ":" + filter);
        return paginate(listEventBuses(namePrefix, region), EventBus::getName, limit, nextToken, scope);
    }

    // ──────────────────────────── Rules ────────────────────────────

    public Rule putRule(String name, String busName, String eventPattern,
                        String scheduleExpression, RuleState state, String description,
                        String roleArn, Map<String, String> tags, String region) {
        return putRule(name, busName, eventPattern, scheduleExpression, state, description, roleArn, tags, region,
                null);
    }

    /**
     * {@link #putRule(String, String, String, String, RuleState, String, String, Map, String)} for a request of
     * {@code creatorAccount}, which a new rule records as its creator: another account than the one the rule is put
     * in, for a rule on that account's event bus, or null for that account itself.
     */
    Rule putRule(String name, String busName, String eventPattern,
                 String scheduleExpression, RuleState state, String description,
                 String roleArn, Map<String, String> tags, String region, String creatorAccount) {
        requireRuleFields(name, scheduleExpression, eventPattern, description, roleArn);
        if ((eventPattern == null || eventPattern.isBlank())
                && (scheduleExpression == null || scheduleExpression.isBlank())) {
            throw new AwsException("ValidationException",
                    "Parameter(s) EventPattern or ScheduleExpression must be specified.", 400);
        }
        if (eventPattern != null && !eventPattern.isBlank()) {
            EventPatternValidation.requireOfRule(name, eventPattern);
        }
        if (scheduleExpression != null && !scheduleExpression.isBlank()) {
            try {
                ScheduleExpressionParser.validate(scheduleExpression);
            } catch (IllegalArgumentException e) {
                throw new AwsException("ValidationException", "Parameter ScheduleExpression is not valid.", 400);
            }
        }
        String effectiveBus = busNameHere(busName, region);
        ensureBusExists(effectiveBus, region);
        requireAssumableRole(roleArn, buildRuleArn(region, effectiveBus, name));

        String key = ruleKey(region, effectiveBus, name);
        Rule rule;
        boolean tagged;
        synchronized (ruleLock(region, effectiveBus, name)) {
            Optional<Rule> stored = ruleStore.get(key);
            if (stored.isPresent() && !effectiveBus.equals(stored.get().getEventBusName())) {
                throw new AwsException("ValidationException",
                        "Rule " + name + " on event bus " + effectiveBus + " conflicts with rule "
                                + stored.get().getName() + " on event bus " + stored.get().getEventBusName()
                                + ". Delete that rule first.", 400);
            }
            if (stored.isPresent() && stored.get().getManagedBy() != null) {
                throw EventBridgeErrors.managedRule(name);
            }
            rule = stored.orElse(new Rule());
            rule.setAccountId(regionResolver.getAccountId());
            rule.setName(name);
            rule.setArn(buildRuleArn(region, effectiveBus, name));
            rule.setEventBusName(effectiveBus);
            rule.setEventPattern(eventPattern);
            rule.setScheduleExpression(scheduleExpression);
            rule.setState(state != null ? state : RuleState.ENABLED);
            rule.setDescription(description);
            rule.setRoleArn(roleArn);
            // Only a new rule takes the request's tags, as in AWS; TagResource changes those of an existing one.
            tagged = stored.isEmpty() && tags != null && !tags.isEmpty();
            if (tagged) {
                rule.setTags(TagCommits.with(rule.getTags(), tags));
            }
            if (rule.getCreatedAt() == null) {
                rule.setCreatedAt(clock.instant());
            }
            if (stored.isEmpty()) {
                rule.setCreatedBy(creatorAccount == null ? regionResolver.getAccountId() : creatorAccount);
            }
            ruleStore.put(key, rule);
        }

        if (tagged) {
            resourceGroupsTaggingService.tagResources(List.of(rule.getArn()), tags, region);
        }

        if (ruleScheduler != null) {
            ruleScheduler.stopScheduler(rule.getArn());
            startSchedulerIfNeeded(rule);
        }

        LOG.infov("Put rule: {0} on bus {1}", name, effectiveBus);
        return rule;
    }

    /** With IAM enforcement on, refuses a rule role EventBridge cannot assume for the rule. */
    private void requireAssumableRole(String roleArn, String ruleArn) {
        if (roleArn == null || roleArn.isBlank()) {
            return;
        }
        String principal = ServicePrincipals.of("events");
        if (serviceRoles.refusal(roleArn, regionResolver.getAccountId(), principal, ruleArn, List.of()).isPresent()) {
            throw new AwsException("ValidationException", "Provided role '" + roleArn
                    + "' cannot be assumed by principal '" + principal + "'.", 400);
        }
    }

    /**
     * Creates or replaces a rule another AWS service manages on the default bus, with the one target it
     * forwards to. It bypasses the managed-rule refusals a caller of the public operations meets.
     */
    public Rule putManagedRule(String name, String managedBy, String eventPattern, Target target, String region) {
        getOrCreateDefaultBus(region);
        String key = ruleKey(region, "default", name);
        synchronized (ruleLock(region, "default", name)) {
            Rule rule = ruleStore.get(key).orElse(new Rule());
            rule.setAccountId(regionResolver.getAccountId());
            rule.setName(name);
            rule.setArn(buildRuleArn(region, "default", name));
            rule.setEventBusName("default");
            rule.setEventPattern(eventPattern);
            rule.setState(RuleState.ENABLED);
            rule.setManagedBy(managedBy);
            if (rule.getCreatedAt() == null) {
                rule.setCreatedAt(clock.instant());
            }
            ruleStore.put(key, rule);
            targetStore.put(key, new ArrayList<>(List.of(target)));
            return rule;
        }
    }

    /** Whether the default bus has a rule of this name that another service manages. */
    public boolean isManagedRule(String name, String region) {
        return ruleStore.get(ruleKey(region, "default", name)).filter(rule -> rule.getManagedBy() != null).isPresent();
    }

    /** Removes a managed rule and its targets. A rule that is already gone is not an error. */
    public void deleteManagedRule(String name, String region) {
        String key = ruleKey(region, "default", name);
        ruleStore.get(key).ifPresent(rule -> dispatcher.dropPendingRetries(rule.getArn(), List.of(name)));
        synchronized (ruleLock(region, "default", name)) {
            ruleStore.delete(key);
            targetStore.delete(key);
        }
    }

    private static final Pattern NON_PARTNER_NAME = Pattern.compile("[\\.\\-_A-Za-z0-9]+");

    static void validateRuleName(String member, String name) {
        List<String> violations = nameViolations(member, name, 64, NON_PARTNER_NAME);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }

    /** The constraints of PutRule's members, all violations reported together before any other check. */
    private static void requireRuleFields(String name, String scheduleExpression, String eventPattern,
                                          String description, String roleArn) {
        List<String> violations = new ArrayList<>(nameViolations("name", name, 64, NON_PARTNER_NAME));
        addLengthViolation(violations, "scheduleExpression", scheduleExpression, 0, 256);
        addLengthViolation(violations, "eventPattern", eventPattern, 0, 4096);
        addLengthViolation(violations, "description", description, 0, 512);
        addLengthViolation(violations, "roleArn", roleArn, 1, 1600);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }

    /** Adds the violation of a value outside its length bounds. A null value is absent and not checked. */
    private static void addLengthViolation(List<String> violations, String path, String value, int min, int max) {
        String violation = value == null ? null : SmithyValidationErrors.lengthOutOfRange(path, value, min, max);
        if (violation != null) {
            violations.add(violation);
        }
    }

    private void validateRuleReference(String member, String name, String busName, String region) {
        boolean legacyRuleOfBus = name != null
                && ruleStore.get(ruleKey(region, busName, name))
                        .map(rule -> busName.equals(rule.getEventBusName()))
                        .orElse(false);
        if (!legacyRuleOfBus) {
            validateRuleName(member, name);
        }
    }

    /**
     * Whether a request that gives {@code name} in its member {@code member} names a rule, a target of the rule
     * {@code ruleName}, an archive or a replay that is stored under exactly that name.
     */
    boolean isStored(String member, String name, String ruleName, String busName, String region) {
        return switch (member) {
            case "Name", "Rule" -> {
                String bus = busNameHere(busName, region);
                yield ruleOfBus(ruleKey(region, bus, name), bus).isPresent();
            }
            case "Ids" -> ruleName != null && targetStore.get(ruleKey(region, busNameHere(busName, region), ruleName))
                    .orElse(List.of()).stream().anyMatch(target -> name.equals(target.getId()));
            case "ArchiveName" -> archiveStore.get(archiveKey(region, name)).isPresent();
            case "ReplayName" -> replayStore.get(replayKey(region, name)).isPresent();
            default -> false;
        };
    }

    private static List<String> nameViolations(String path, String value, int maxLength, Pattern pattern) {
        if (value == null) {
            return List.of(SmithyValidationErrors.notNull(path));
        }
        List<String> violations = new ArrayList<>();
        String length = SmithyValidationErrors.lengthOutOfRange(path, value, 1, maxLength);
        if (length != null) {
            violations.add(length);
        }
        if (!pattern.matcher(value).matches()) {
            violations.add(SmithyValidationErrors.pattern(path, value, pattern.pattern()));
        }
        return violations;
    }

    public void deleteRule(String name, String busName, String region) {
        deleteRule(name, busName, false, region);
    }

    public void deleteRule(String name, String busName, boolean force, String region) {
        String effectiveBus = busNameHere(busName, region);
        validateRuleReference("name", name, effectiveBus, region);
        ensureBusExists(effectiveBus, region);
        String key = ruleKey(region, effectiveBus, name);
        Rule rule;
        synchronized (ruleLock(region, effectiveBus, name)) {
            rule = ruleOfBus(key, effectiveBus).orElse(null);
            if (rule == null) {
                return;
            }
            if (rule.getManagedBy() != null && !force) {
                throw EventBridgeErrors.managedRuleNeedsForce(name);
            }
            List<Target> targets = targetStore.get(key).orElse(List.of());
            if (!targets.isEmpty()) {
                throw EventBridgeErrors.ruleHasTargets();
            }
            ruleStore.delete(key);
        }

        if (ruleScheduler != null) {
            ruleScheduler.stopScheduler(rule.getArn());
        }
        resourceGroupsTaggingService.deleteResources(List.of(rule.getArn()), region);
        LOG.infov("Deleted rule: {0}", name);
    }

    /**
     * Whether a rule is stored under this exact name on the bus, without validating the name, so a
     * caller can tell a rule persisted before name validation from one that is already gone.
     */
    public boolean ruleExists(String name, String busName, String region) {
        String effectiveBus = busNameHere(busName, region);
        return name != null && ruleOfBus(ruleKey(region, effectiveBus, name), effectiveBus).isPresent();
    }

    public Rule describeRule(String name, String busName, String region) {
        String effectiveBus = busNameHere(busName, region);
        validateRuleReference("name", name, effectiveBus, region);
        return ruleOfBus(ruleKey(region, effectiveBus, name), effectiveBus)
                .orElseThrow(() -> EventBridgeErrors.ruleNotFound(name, effectiveBus));
    }

    public List<Rule> listRules(String busName, String namePrefix, String region) {
        String effectiveBus = busNameHere(busName, region);
        String prefix = ruleKeyPrefix(region, effectiveBus);
        String account = regionResolver.getAccountId();
        Set<String> keys = ruleStore instanceof AccountAwareStorageBackend<Rule> aware
                ? aware.keysIncludingLegacyForAccount(account, key -> key.startsWith(prefix))
                : ruleStore.keys();
        List<Rule> rules = new ArrayList<>();
        for (String key : keys) {
            if (!key.startsWith(prefix)) {
                continue;
            }
            String name = key.substring(prefix.length());
            if (namePrefix != null && !namePrefix.isBlank() && !name.startsWith(namePrefix)) {
                continue;
            }
            readInAccount(ruleStore, account, key)
                    .filter(rule -> name.equals(rule.getName()) && effectiveBus.equals(rule.getEventBusName()))
                    .ifPresent(rules::add);
        }
        return rules;
    }

    /**
     * One page of a bus's rules in name order. {@code limit} defaults to 100, the documented
     * per-page maximum, and the token is the shared opaque cursor, so a page stays resumable
     * when rules are added or removed between requests. A bus that does not exist answers
     * {@code ResourceNotFoundException}, as it does for ListRuleNamesByTarget, after the
     * {@code Limit} and {@code NextToken} constraints are checked.
     */
    public PaginatedResult<Rule> listRules(String busName, String namePrefix, Integer limit,
                                           String nextToken, String region) {
        validatePageRequest(limit, nextToken);
        requireBusForRead(busNameHere(busName, region), region);
        return paginate(listRules(busName, namePrefix, region), Rule::getName, limit, nextToken,
                EventBridgeResourceType.RULE.stem());
    }

    private static <T> PaginatedResult<T> paginate(List<T> items, Function<T, String> cursorOf, Integer limit,
                                                  String nextToken, String scope) {
        validatePageRequest(limit, nextToken);
        return Pagination.paginate(items, cursorOf, limit == null ? MAX_LIST_LIMIT : limit, nextToken, scope,
                token -> new AwsException("InvalidToken", "Invalid NextToken.", 400));
    }

    private static void validatePageRequest(Integer limit, String nextToken) {
        if (limit != null && (limit < 1 || limit > MAX_LIST_LIMIT)) {
            throw limitOutOfRange(limit.toString(), limit < 1);
        }
        if (nextToken != null && (nextToken.isEmpty() || nextToken.length() > 2048)) {
            throw new AwsException("ValidationException", "NextToken must contain 1 to 2048 characters.", 400);
        }
    }

    static AwsException limitOutOfRange(String value, boolean belowMinimum) {
        String constraint = belowMinimum
                ? "Member must have value greater than or equal to 1"
                : "Member must have value less than or equal to " + MAX_LIST_LIMIT;
        return SmithyValidationErrors.validationException(
                "Value '" + value + "' at 'limit' failed to satisfy constraint: " + constraint);
    }

    public void enableRule(String name, String busName, String region) {
        String effectiveBus = busNameHere(busName, region);
        validateRuleReference("name", name, effectiveBus, region);
        String key = ruleKey(region, effectiveBus, name);
        Rule rule;
        synchronized (ruleLock(region, effectiveBus, name)) {
            rule = ruleOfBus(key, effectiveBus)
                    .orElseThrow(() -> EventBridgeErrors.ruleNotFound(name, effectiveBus));
            requireNotManaged(rule);
            rule.setState(RuleState.ENABLED);
            ruleStore.put(key, rule);
        }
        startSchedulerIfNeeded(rule);
    }

    public void disableRule(String name, String busName, String region) {
        String effectiveBus = busNameHere(busName, region);
        validateRuleReference("name", name, effectiveBus, region);
        String key = ruleKey(region, effectiveBus, name);
        Rule rule;
        synchronized (ruleLock(region, effectiveBus, name)) {
            rule = ruleOfBus(key, effectiveBus)
                    .orElseThrow(() -> EventBridgeErrors.ruleNotFound(name, effectiveBus));
            requireNotManaged(rule);
            rule.setState(RuleState.DISABLED);
            ruleStore.put(key, rule);
        }

        if (ruleScheduler != null) {
            ruleScheduler.stopScheduler(rule.getArn());
        }
    }

    /**
     * Puts back the pattern, schedule, state, description and role a rule had, which it was accepted with, so its
     * role is not checked again.
     */
    public void restoreRule(String name, String busName, Rule before, String region) {
        String effectiveBus = busNameHere(busName, region);
        Rule rule;
        synchronized (ruleLock(region, effectiveBus, name)) {
            String key = ruleKey(region, effectiveBus, name);
            rule = ruleOfBus(key, effectiveBus)
                    .orElseThrow(() -> EventBridgeErrors.ruleNotFound(name, effectiveBus));
            requireNotManaged(rule);
            rule.setEventPattern(before.getEventPattern());
            rule.setScheduleExpression(before.getScheduleExpression());
            rule.setState(before.getState());
            rule.setDescription(before.getDescription());
            rule.setRoleArn(before.getRoleArn());
            ruleStore.put(key, rule);
        }
        if (ruleScheduler != null) {
            ruleScheduler.stopScheduler(rule.getArn());
            startSchedulerIfNeeded(rule);
        }
    }

    // ──────────────────────────── Targets ────────────────────────────

    public int putTargets(String ruleName, String busName, List<Target> newTargets, String region) {
        validateTargetSettings(newTargets);
        InputTransformerValidation.requireModel(newTargets);
        TargetValidation.require(newTargets, regionResolver.getAccountId());
        newTargets.forEach(EventBridgeService::requireOneInput);
        newTargets.forEach(InputTransformerValidation::validate);
        newTargets.forEach(appSyncTargetValidator::validate);
        return upsertTargets(ruleName, busName, newTargets, region, serviceRoles.enforces());
    }

    /**
     * {@link #putTargets(String, String, List, String)} for a request of {@code callerAccount}, or null for one of the
     * bus's own account. Another account's caller may have the rule deliver in the bus's account or to an event bus:
     * the EventBridge User Guide ("Sending events to an AWS service in another account in EventBridge") says "For
     * cross-account targets other than event buses, calling PutTarget from a different account than the event bus, even
     * if supplying an execution role from the calling account, is not supported." It documents no error for it.
     */
    int putTargets(String ruleName, String busName, List<Target> newTargets, String region, String callerAccount) {
        String busAccount = regionResolver.getAccountId();
        if (callerAccount != null && !callerAccount.equals(busAccount)) {
            for (Target target : newTargets) {
                if (namesAnotherAccountsService(target.getArn(), busAccount)) {
                    throw new AwsException("ValidationException", "Target " + target.getArn() + " is not supported: "
                            + "a target in another account than the event bus, other than an event bus, can be put "
                            + "only from the event bus's account.", 400);
                }
            }
        }
        return putTargets(ruleName, busName, newTargets, region);
    }

    private static void requireOneInput(Target target) {
        long inputs = Stream.of(target.getInput(), target.getInputPath(), target.getInputTransformer())
                .filter(Objects::nonNull).count();
        if (inputs > 1) {
            throw new AwsException("ValidationException", "Only one of Input, InputPath, or InputTransformer must be "
                    + "provided for target " + target.getId() + ".", 400);
        }
    }

    private static boolean namesAnotherAccountsService(String targetArn, String busAccount) {
        return AwsArnUtils.isArn(targetArn)
                && !AwsArnUtils.isArnFor(targetArn, "events", EventBridgeResourceType.EVENT_BUS.stem())
                && AwsArnUtils.isForeignAccount(AwsArnUtils.parse(targetArn), busAccount);
    }

    /**
     * Internal rollback path for previously accepted targets. Local shape checks still apply,
     * but restoring a snapshot must not depend on the GraphQL sidecar being available.
     */
    public int restoreAcceptedTargets(String ruleName, String busName, List<Target> targets, String region) {
        validateTargetSettings(targets);
        return upsertTargets(ruleName, busName, targets, region, false);
    }

    private int upsertTargets(String ruleName, String busName, List<Target> newTargets, String region,
                              boolean requiresRoles) {
        String effectiveBus = busNameHere(busName, region);
        validateRuleReference("rule", ruleName, effectiveBus, region);
        String key = ruleKey(region, effectiveBus, ruleName);
        synchronized (ruleLock(region, effectiveBus, ruleName)) {
            return upsertTargetsLocked(key, effectiveBus, ruleName, newTargets, requiresRoles);
        }
    }

    private int upsertTargetsLocked(String key, String effectiveBus, String ruleName, List<Target> newTargets,
                                    boolean requiresRoles) {
        Rule rule = ruleOfBus(key, effectiveBus)
                .orElseThrow(() -> EventBridgeErrors.ruleNotFound(ruleName, effectiveBus));
        requireNotManaged(rule);
        List<Target> existing = new ArrayList<>(targetStore.get(key).orElse(new ArrayList<>()));
        for (Target newTarget : newTargets) {
            applyKeptValues(newTarget, rule, existing);
            if (requiresRoles) {
                TargetValidation.requireRole(newTarget, accountOf(rule));
            }
            existing.removeIf(t -> t.getId().equals(newTarget.getId()));
            existing.add(newTarget);
        }
        targetStore.put(key, existing);
        LOG.infov("Put {0} targets on rule {1}", newTargets.size(), ruleName);
        return 0;
    }

    /** Gives {@code target} what {@code rule}, which has the targets {@code existing}, stores where it is left out. */
    public void applyKeptValues(Target target, Rule rule, List<Target> existing) {
        if (target.getEcsParameters() != null) {
            target.getEcsParameters().applyDefaults();
        }
        RedshiftDataParameters statement = target.getRedshiftDataParameters();
        if (statement != null && statement.getWithEvent() == null) {
            statement.setWithEvent(false);
        }
        if (target.getRoleArn() == null && isCrossAccountEventBus(target.getArn(), rule)) {
            existing.stream().filter(t -> t.getId().equals(target.getId()) && target.getArn().equals(t.getArn()))
                    .findFirst().ifPresent(t -> target.setRoleArn(t.getRoleArn()));
        }
    }

    private boolean isCrossAccountEventBus(String targetArn, Rule rule) {
        if (!AwsArnUtils.isArnFor(targetArn, "events")) {
            return false;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(targetArn);
        return arn.resource().startsWith(EventBridgeResourceType.EVENT_BUS.prefix())
                && AwsArnUtils.isForeignAccount(arn, accountOf(rule));
    }

    private String accountOf(Rule rule) {
        return rule.getAccountId() != null ? rule.getAccountId() : regionResolver.getAccountId();
    }

    private static void validateTargetSettings(List<Target> targets) {
        for (int i = 0; i < targets.size(); i++) {
            Target target = targets.get(i);
            String operation = target.getAppSyncParameters() == null
                    ? null : target.getAppSyncParameters().graphQLOperation();
            if (operation != null) {
                String violation = SmithyValidationErrors.Violations.WITHOUT_VALUES.lengthOutOfRange(
                        "targets." + (i + 1) + ".member.appSyncParameters.graphQLOperation", operation, 1, 1048576);
                if (violation != null) {
                    throw SmithyValidationErrors.validationException(violation);
                }
            }
            Target.KinesisParameters kinesisParameters = target.getKinesisParameters();
            if (kinesisParameters != null) {
                String path = kinesisParameters.partitionKeyPath();
                String field = "targets." + (i + 1) + ".member.kinesisParameters.partitionKeyPath";
                String violation = path == null ? SmithyValidationErrors.notNull(field)
                        : SmithyValidationErrors.Violations.WITHOUT_VALUES.lengthOutOfRange(field, path, 0, 256);
                if (violation != null) {
                    throw SmithyValidationErrors.validationException(violation);
                }
            }
            Integer attempts = target.getRetryPolicy() != null ? target.getRetryPolicy().maximumRetryAttempts() : null;
            Integer age = target.getRetryPolicy() != null ? target.getRetryPolicy().maximumEventAgeInSeconds() : null;
            String arn = target.getDeadLetterConfig() != null ? target.getDeadLetterConfig().arn() : null;
            Integer taskCount = target.getEcsParameters() != null ? target.getEcsParameters().getTaskCount() : null;
            String field = null;
            Object value = null;
            String constraint = null;
            if (taskCount != null && taskCount < 1) {
                field = "ecsParameters.taskCount";
                value = taskCount;
                constraint = "value greater than or equal to 1";
            } else if (attempts != null && (attempts < 0 || attempts > 185)) {
                field = "retryPolicy.maximumRetryAttempts";
                value = attempts;
                constraint = attempts < 0 ? "value greater than or equal to 0" : "value less than or equal to 185";
            } else if (age != null && (age < 60 || age > 86400)) {
                field = "retryPolicy.maximumEventAgeInSeconds";
                value = age;
                constraint = age < 60 ? "value greater than or equal to 60" : "value less than or equal to 86400";
            } else if (arn != null && (arn.isEmpty() || arn.length() > 1600)) {
                field = "deadLetterConfig.arn";
                value = arn;
                constraint = arn.isEmpty() ? "length greater than or equal to 1" : "length less than or equal to 1600";
            } else if (target.getRoleArn() != null
                    && (target.getRoleArn().isEmpty() || target.getRoleArn().length() > 1600)) {
                field = "roleArn";
                value = target.getRoleArn();
                constraint = target.getRoleArn().isEmpty()
                        ? "length greater than or equal to 1" : "length less than or equal to 1600";
            }
            if (field != null) {
                throw SmithyValidationErrors.validationException("Value '" + value
                        + "' at 'targets." + (i + 1) + ".member." + field
                        + "' failed to satisfy constraint: Member must have " + constraint);
            }
            if (target.getEcsParameters() != null) {
                requireList(target.getEcsParameters().getCapacityProviderStrategy());
                requireList(target.getEcsParameters().getTags());
                validateEcsTags(target.getEcsParameters().getTags(), "targets." + (i + 1) + ".member.");
            }
            validateTargetArn(target.getRoleArn(), "iam");
            validateTargetArn(arn, "sqs");
        }
    }

    /** Refuses a value the API models as a list when it has another shape, which {@code RunTask} would never see. */
    private static void requireList(JsonNode value) {
        if (value == null || value.isNull() || value.isArray()) {
            return;
        }
        RequestShapeCheck.Messages wording = RequestShapeCheck.UNMEASURED_WORDING;
        throw new AwsException(wording.errorCode(),
                value.isObject() ? wording.objectNotExpected() : wording.scalarForList().member(), 400);
    }

    /** Holds an ECS target's tags to the lengths the API model gives {@code TagKey} and {@code TagValue}. */
    private static void validateEcsTags(JsonNode tags, String path) {
        if (tags == null) {
            return;
        }
        for (int i = 0; i < tags.size(); i++) {
            String member = path + "ecsParameters.tags." + (i + 1) + ".member.";
            String violation = SmithyValidationErrors.lengthOutOfRange(
                    member + "key", JsonNodes.asText(tags.path(i).path("Key")), 1, 128);
            if (violation == null) {
                violation = SmithyValidationErrors.lengthOutOfRange(
                        member + "value", JsonNodes.asText(tags.path(i).path("Value")), 0, 256);
            }
            if (violation != null) {
                throw SmithyValidationErrors.validationException(violation);
            }
        }
    }

    private static void validateTargetArn(String arn, String service) {
        if (arn == null) {
            return;
        }
        if (AwsArnUtils.isArnFor(arn, service)) {
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            boolean resourceValid = "iam".equals(service)
                    ? AwsArnShapes.isIamRole(parsed) && !parsed.resource().endsWith("/")
                    : !parsed.region().isBlank() && AwsArnShapes.isSqsQueueName(parsed.resource());
            if (AwsPartitions.find(parsed.partition()).isPresent()
                    && parsed.accountId().matches("[0-9]{12}") && resourceValid) {
                return;
            }
        }
        throw EventBridgeErrors.malformedArn(arn);
    }

    public record RemoveTargetsResult(int successfulCount, int failedCount) {}

    public RemoveTargetsResult removeTargets(String ruleName, String busName,
                                             List<String> ids, String region) {
        return removeTargets(ruleName, busName, ids, false, region);
    }

    public RemoveTargetsResult removeTargets(String ruleName, String busName,
                                             List<String> ids, boolean force, String region) {
        String effectiveBus = busNameHere(busName, region);
        validateRuleReference("rule", ruleName, effectiveBus, region);
        String key = ruleKey(region, effectiveBus, ruleName);
        int removed = 0;
        synchronized (ruleLock(region, effectiveBus, ruleName)) {
            if (ruleStore.get(key).filter(rule -> !effectiveBus.equals(rule.getEventBusName())).isPresent()) {
                return new RemoveTargetsResult(0, ids.size());
            }
            if (!force && ruleStore.get(key).filter(rule -> rule.getManagedBy() != null).isPresent()) {
                throw EventBridgeErrors.managedRuleNeedsForce(ruleName);
            }
            List<Target> existing = new ArrayList<>(targetStore.get(key).orElse(new ArrayList<>()));
            for (String id : ids) {
                if (existing.removeIf(t -> t.getId().equals(id))) {
                    removed++;
                }
            }
            targetStore.put(key, existing);
        }
        ruleStore.get(key).ifPresent(rule -> dispatcher.dropPendingRetries(rule.getArn(), ids));
        return new RemoveTargetsResult(removed, ids.size() - removed);
    }

    public PaginatedResult<String> listRuleNamesByTarget(String targetArn, String busName, Integer limit,
                                                        String nextToken, String region) {
        if (targetArn == null || targetArn.isEmpty() || targetArn.length() > 1600) {
            throw new AwsException("ValidationException", "TargetArn must contain 1 to 1600 characters.", 400);
        }
        if (busName != null && (busName.isBlank() || busName.length() > 1600)) {
            throw new AwsException("ValidationException", "EventBusName must contain 1 to 1600 characters.", 400);
        }
        String effectiveBus = busNameHere(busName, region);
        if (!effectiveBus.matches("[/\\.\\-_A-Za-z0-9]+")) {
            throw new AwsException("ValidationException", "Invalid EventBridge event bus name.", 400);
        }
        requireBusForRead(effectiveBus, region);
        List<String> names = listRules(effectiveBus, null, region).stream()
                .filter(rule -> ruleTargetsArn(rule, effectiveBus, targetArn, region))
                .map(Rule::getName).toList();
        String scope = targetRuleCursorScope(targetArn, busName, effectiveBus, limit, region);
        return paginate(names, Function.identity(), limit, nextToken, scope);
    }

    private void requireBusForRead(String busName, String region) {
        Optional<EventBus> bus = readInAccount(busStore, regionResolver.getAccountId(), busKey(region, busName));
        if (bus.isEmpty() && !"default".equals(busName)) {
            throw EventBridgeErrors.busNotFound(busName);
        }
    }

    private boolean ruleTargetsArn(Rule rule, String busName, String targetArn, String region) {
        String account = regionResolver.getAccountId();
        if (rule.getAccountId() != null && !account.equals(rule.getAccountId())) {
            return false;
        }
        String expectedArn = buildRuleArn(region, busName, rule.getName());
        if (!expectedArn.equals(rule.getArn())) {
            return false;
        }
        String key = ruleKey(region, busName, rule.getName());
        List<Target> targets = new ArrayList<>(readInAccount(targetStore, account, key).orElse(List.of()));
        return targets.stream().anyMatch(target -> target != null && targetArn.equals(target.getArn()))
                && readInAccount(ruleStore, account, key).orElse(null) == rule;
    }

    private String targetRuleCursorScope(String targetArn, String suppliedBus, String effectiveBus,
                                         Integer limit, String region) {
        StringBuilder scope = new StringBuilder();
        for (String value : List.of(regionResolver.getAccountId(), regionResolver.partitionForRegion(region),
                region, effectiveBus, targetArn, limit == null ? "omitted" : limit.toString(),
                suppliedBus == null ? "" : suppliedBus)) {
            scope.append(value.length()).append(':').append(value);
        }
        return "target-rules:" + Digests.sha256Hex(scope.toString());
    }

    public List<Target> listTargetsByRule(String ruleName, String busName, String region) {
        String effectiveBus = busNameHere(busName, region);
        validateRuleReference("rule", ruleName, effectiveBus, region);
        String key = ruleKey(region, effectiveBus, ruleName);
        ruleOfBus(key, effectiveBus)
                .orElseThrow(() -> EventBridgeErrors.ruleNotFound(ruleName, effectiveBus));
        return targetStore.get(key).orElse(List.of());
    }

    /**
     * One page of a rule's targets in id order. The token is scoped to the rule's ARN, so a token
     * minted for one rule is refused on another instead of being read as a position in its list.
     */
    public PaginatedResult<Target> listTargetsByRule(String ruleName, String busName, Integer limit,
                                                     String nextToken, String region) {
        validatePageRequest(limit, nextToken);
        List<Target> targets = listTargetsByRule(ruleName, busName, region);
        String scope = "targets:" + Digests.sha256Hex(buildRuleArn(region, busNameHere(busName, region), ruleName));
        return paginate(targets, target -> Objects.requireNonNullElse(target.getId(), ""), limit, nextToken, scope);
    }

    // ──────────────────────────── Tags ────────────────────────────

    public Map<String, String> listTagsForResource(String resourceArn, String region) {
        validateTagResourceArn(resourceArn, region);
        String resource = AwsArnUtils.parse(resourceArn).resource();
        requireNotAnArchive(resource);
        if (EventBridgeResourceType.EVENT_BUS.resource("default").equals(resource)) {
            getOrCreateDefaultBus(region);
        }
        return requireTagResource(resourceArn, region, resource).tags();
    }

    private record TagResource(String arn, Map<String, String> tags, Consumer<Map<String, String>> setTags,
                               Runnable save) {}

    /** The lock a tag write of the resource takes: the one its other writers take, the bus's or the rule's. */
    private Object tagLock(String resource, String region) {
        if (resource.startsWith(EventBridgeResourceType.EVENT_BUS.prefix())) {
            return busLock(region, resource.substring(EventBridgeResourceType.EVENT_BUS.prefix().length()));
        }
        if (resource.startsWith(EventBridgeResourceType.RULE.prefix())) {
            RuleRef ref = parseRuleResource(resource);
            return ruleLock(region, ref.busName(), ref.ruleName());
        }
        return new Object();
    }

    private Optional<TagResource> findTagResource(String accountId, String region, String resource) {
        if (resource.startsWith(EventBridgeResourceType.EVENT_BUS.prefix())) {
            String key = busKey(region, resource.substring(EventBridgeResourceType.EVENT_BUS.prefix().length()));
            return getInAccount(busStore, accountId, key)
                    .map(bus -> new TagResource(bus.getArn(), bus.getTags(), bus::setTags,
                            () -> putInAccount(busStore, accountId, key, bus)));
        }
        if (resource.startsWith(EventBridgeResourceType.RULE.prefix())) {
            RuleRef ref = parseRuleResource(resource);
            String key = ruleKey(region, ref.busName(), ref.ruleName());
            return getInAccount(ruleStore, accountId, key)
                    .map(rule -> new TagResource(rule.getArn(), rule.getTags(), rule::setTags,
                            () -> putInAccount(ruleStore, accountId, key, rule)));
        }
        return Optional.empty();
    }

    private TagResource requireTagResource(String resourceArn, String region, String resource) {
        return findTagResource(regionResolver.getAccountId(), region, resource)
                .orElseThrow(() -> tagResourceNotFound(resourceArn, resource));
    }

    /** Words a missing tag target like the same resource missing from any other call. */
    private static AwsException tagResourceNotFound(String resourceArn, String resource) {
        if (resource.startsWith(EventBridgeResourceType.EVENT_BUS.prefix())) {
            return EventBridgeErrors.busNotFound(resource.substring(EventBridgeResourceType.EVENT_BUS.prefix().length()));
        }
        if (resource.startsWith(EventBridgeResourceType.RULE.prefix())) {
            RuleRef ref = parseRuleResource(resource);
            return EventBridgeErrors.ruleNotFound(ref.ruleName(), ref.busName());
        }
        // Only rules and event buses take tags in AWS; no answer is recorded for any other kind.
        return new AwsException("ResourceNotFoundException", "Resource not found: " + resourceArn, 400);
    }

    /** EventBridge tag operations only address resources in the caller's account and Region. */
    private void validateTagResourceArn(String resourceArn, String region) {
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(resourceArn);
        } catch (IllegalArgumentException e) {
            throw new AwsException("ResourceNotFoundException",
                    "Resource not found: " + resourceArn, 400);
        }
        if (!"events".equals(arn.service())
                || arn.partition().isBlank()
                || AwsArnUtils.isForeignPartition(arn, regionResolver.partitionForRegion(region))
                || !region.equals(arn.region())
                || arn.accountId().isBlank()
                || AwsArnUtils.isForeignAccount(arn, regionResolver.getAccountId())) {
            throw new AwsException("ResourceNotFoundException",
                    "Resource not found: " + resourceArn, 400);
        }
    }

    /** Resolves the bus and rule name from a {@code rule/...} ARN resource segment. */
    private record RuleRef(String busName, String ruleName) {}

    private static RuleRef parseRuleResource(String resource) {
        String afterRule = resource.substring(EventBridgeResourceType.RULE.prefix().length());
        int slashIdx = afterRule.lastIndexOf('/');
        if (slashIdx >= 0) {
            // Custom bus: rule/{busName}/{ruleName}
            return new RuleRef(afterRule.substring(0, slashIdx), afterRule.substring(slashIdx + 1));
        }
        // Default bus: rule/{ruleName}
        return new RuleRef("default", afterRule);
    }

    /** AWS does not tag archives, whether or not the archive exists. */
    private static void requireNotAnArchive(String resource) {
        if (resource.startsWith(EventBridgeResourceType.ARCHIVE.prefix())) {
            throw EventBridgeErrors.archiveTagsUnsupported();
        }
    }

    private void requireTaggable(String resource, String region) {
        if (!resource.startsWith(EventBridgeResourceType.RULE.prefix())) {
            return;
        }
        RuleRef ref = parseRuleResource(resource);
        boolean managed = ruleStore.get(ruleKey(region, ref.busName(), ref.ruleName()))
                .filter(rule -> rule.getManagedBy() != null).isPresent();
        if (managed) {
            throw EventBridgeErrors.managedRuleTags(ref.ruleName());
        }
    }

    private static void requireNotManaged(Rule rule) {
        if (rule.getManagedBy() != null) {
            throw EventBridgeErrors.managedRule(rule.getName());
        }
    }

    public void tagResource(String resourceArn, Map<String, String> tags, String region) {
        validateTagResourceArn(resourceArn, region);
        String resource = AwsArnUtils.parse(resourceArn).resource();
        requireNotAnArchive(resource);
        // A bus's tag write stores the bus, so it takes the bus's lock; the tagging service is told outside it.
        synchronized (tagLock(resource, region)) {
            TagResource target = requireTagResource(resourceArn, region, resource);
            requireTaggable(resource, region);
            Map<String, String> previous = target.tags();
            target.setTags().accept(TagCommits.with(previous, tags));
            TagCommits.commit(target.save(), previous, target.setTags());
        }
        resourceGroupsTaggingService.tagResources(List.of(resourceArn), tags, region);
    }

    public void untagResource(String resourceArn, List<String> tagKeys, String region) {
        validateTagResourceArn(resourceArn, region);
        String resource = AwsArnUtils.parse(resourceArn).resource();
        requireNotAnArchive(resource);
        synchronized (tagLock(resource, region)) {
            TagResource target = requireTagResource(resourceArn, region, resource);
            requireTaggable(resource, region);
            Map<String, String> previous = target.tags();
            target.setTags().accept(TagCommits.without(previous, tagKeys));
            TagCommits.commit(target.save(), previous, target.setTags());
        }
        resourceGroupsTaggingService.untagResources(List.of(resourceArn), tagKeys, region);
    }

    // ──────────────────────────── Permissions ────────────────────────────

    /**
     * Gives the bus the policy {@code policyJson}, or adds the statement that {@code principal} may put events on it.
     *
     * @param conditionJson the statement's IAM condition block, or null for none
     * @throws AwsException {@code ValidationException} for both forms at once, for neither, and for another action
     *                      than {@code events:PutEvents}, which a policy of its own may allow
     */
    public void putPermission(String busName, String action, String principal,
                              String statementId, String conditionJson, String policyJson, String region) {
        if (policyJson == null || policyJson.isBlank()) {
            requireGiven("Action", action);
            requireGiven("Principal", principal);
            requireGiven("StatementId", statementId);
            if (!PUT_EVENTS.equals(action)) {
                throw EventBridgeErrors.validation("Provided value in parameter 'action' is not supported.");
            }
            restorePermission(busName, action, principal, statementId, conditionJson, region);
            return;
        }
        if (Stream.of(action, principal, statementId, conditionJson).anyMatch(Objects::nonNull)) {
            throw EventBridgeErrors.validation("Action, Principal, StatementId and Condition could not be combined "
                    + "with Policy parameter.");
        }
        changePolicy(busName, statementId, region, bus -> {
            parseClientJson(policyJson, "Policy");
            return policyJson;
        });
    }

    private static void requireGiven(String parameter, String value) {
        if (value == null || value.isBlank()) {
            throw EventBridgeErrors.validation("Parameter(s) " + parameter + " must be specified.");
        }
    }

    /** {@link #putPermission} for a statement a bus had before, which a rollback puts back whatever it says. */
    public void restorePermission(String busName, String action, String principal, String statementId,
                                  String conditionJson, String region) {
        changePolicy(busName, statementId, region, bus -> {
            ObjectNode statement = objectMapper.createObjectNode();
            statement.put("Sid", statementId);
            statement.put("Effect", "Allow");
            statement.set("Principal", permissionPrincipal(principal, bus.getArn()));
            statement.put("Action", action != null ? action : PUT_EVENTS);
            statement.put("Resource", bus.getArn());
            if (conditionJson != null && !conditionJson.isBlank()) {
                statement.set("Condition", parseClientJson(conditionJson, "Condition"));
            }
            return withStatement(policyOf(bus), statementId, statement);
        });
    }

    /** Puts {@code statement} into the bus's policy as {@code statementId}, and keeps the policy's other statements. */
    public void putPolicyStatement(String busName, String statementId, ObjectNode statement, String region) {
        ObjectNode named = statement.deepCopy().put("Sid", statementId);
        changePolicy(busName, statementId, region, bus -> withStatement(policyOf(bus), statementId, named));
    }

    /** Whether the bus's policy has a statement of that ID. */
    public boolean hasStatement(String busName, String statementId, String region) {
        String policy = describeEventBus(nonPartnerBusName(busName), region).getPolicy();
        if (policy == null || policy.isBlank()) {
            return false;
        }
        for (JsonNode statement : objectMapper.readTree(policy).path("Statement")) {
            if (statementId.equals(JsonNodes.asText(statement.path("Sid"), null))) {
                return true;
            }
        }
        return false;
    }

    private String withStatement(String currentPolicy, String statementId, ObjectNode statement) {
        ObjectNode policy;
        if (currentPolicy != null && !currentPolicy.isBlank()) {
            policy = (ObjectNode) objectMapper.readTree(currentPolicy);
        } else {
            policy = objectMapper.createObjectNode();
            policy.put("Version", "2012-10-17");
        }
        ArrayNode statements = policy.withArray("Statement");
        for (int i = 0; i < statements.size(); i++) {
            if (statementId.equals(JsonNodes.asText(statements.get(i).path("Sid"), null))) {
                statements.remove(i);
                break;
            }
        }
        statements.add(statement);
        return objectMapper.writeValueAsString(policy);
    }

    /** Reads, changes and stores the bus's policy with its lock held, so that no call loses another's statement. */
    private void changePolicy(String busName, String statementId, String region, Function<EventBus, String> change) {
        String effectiveBus = nonPartnerBusName(busName);
        String key = busKey(region, effectiveBus);
        synchronized (busLock(region, effectiveBus)) {
            if ("default".equals(effectiveBus)) {
                getOrCreateDefaultBus(region);
            }
            EventBus bus = busStore.get(key)
                    .orElseThrow(() -> EventBridgeErrors.busNotFound(effectiveBus));

            String newPolicy;
            try {
                newPolicy = change.apply(bus);
            } catch (AwsException e) {
                throw e;
            } catch (Exception e) {
                throw new AwsException("InternalException", "Failed to process permission policy: " + e.getMessage(), 500);
            }

            storePolicy(key, bus, newPolicy);
        }
        LOG.infov("Put permission on bus {0}, statement {1}", effectiveBus, statementId);
    }

    /**
     * Stores the bus with {@code newPolicy}, giving it the policy it had back if the store refuses the write, so the
     * policy IAM reads is the one the store accepted, and keeps whom it names by their unique IDs. The caller holds the
     * bus's lock.
     */
    private void storePolicy(String key, EventBus bus, String newPolicy) {
        String previous = bus.getPolicy();
        bus.setPolicy(newPolicy);
        try {
            busStore.put(key, bus);
        } catch (RuntimeException failure) {
            bus.setPolicy(previous);
            throw failure;
        }
        policyPrincipals.keep(bus.getArn(), newPolicy);
    }

    /** The bus's resource policy as it is shown and evaluated, null for none. */
    public String policyOf(EventBus bus) {
        return policyPrincipals.shown(bus.getArn(), bus.getPolicy());
    }

    /**
     * The principal a {@code PutPermission} statement grants: every account for {@code *}, and otherwise the
     * account the request names, as its root in the bus's partition.
     */
    private static JsonNode permissionPrincipal(String principal, String busArn) {
        if (principal == null || "*".equals(principal)) {
            return StringNode.valueOf("*");
        }
        ObjectNode aws = JsonNodeFactory.instance.objectNode();
        aws.put("AWS", AwsArnUtils.Arn.global(AwsArnUtils.parse(busArn).partition(), "iam", principal, IamResourceType.ROOT.prefix())
                .toString());
        return aws;
    }

    /**
     * Parses client-supplied JSON (PutPermission Policy/Condition). Malformed input is a
     * client error; without this it fell into the catch-all and surfaced as a 500.
     */
    private JsonNode parseClientJson(String json, String field) {
        try {
            return objectMapper.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(json);
        } catch (JacksonException e) {
            throw new AwsException("ValidationException", field + " is not valid JSON.", 400);
        }
    }

    public void removePermission(String busName, String statementId, boolean removeAll, String region) {
        if (!removeAll) {
            requireGiven("StatementId", statementId);
        } else if (statementId != null) {
            throw EventBridgeErrors.validation("StatementId could not be combined with All parameter.");
        }
        String effectiveBus = nonPartnerBusName(busName);
        String key = busKey(region, effectiveBus);
        synchronized (busLock(region, effectiveBus)) {
            if ("default".equals(effectiveBus)) {
                getOrCreateDefaultBus(region);
            }
            EventBus bus = busStore.get(key)
                    .orElseThrow(() -> EventBridgeErrors.busNotFound(effectiveBus));

            String newPolicy;
            if (removeAll) {
                newPolicy = null;
            } else {
                try {
                    String currentPolicy = policyOf(bus);
                    if (currentPolicy == null || currentPolicy.isBlank()) {
                        throw statementNotFound();
                    }
                    ObjectNode policy = (ObjectNode) objectMapper.readTree(currentPolicy);
                    ArrayNode statements = (ArrayNode) policy.get("Statement");
                    boolean found = false;
                    for (int i = 0; i < statements.size(); i++) {
                        if (statementId.equals(JsonNodes.asText(statements.get(i).path("Sid"), null))) {
                            statements.remove(i);
                            found = true;
                            break;
                        }
                    }
                    if (!found) {
                        throw statementNotFound();
                    }
                    newPolicy = statements.isEmpty() ? null : objectMapper.writeValueAsString(policy);
                } catch (AwsException e) {
                    throw e;
                } catch (Exception e) {
                    throw new AwsException("InternalException", "Failed to process permission policy: " + e.getMessage(), 500);
                }
            }

            storePolicy(key, bus, newPolicy);
        }
        LOG.infov("Removed permission from bus {0}, statement {1}, removeAll {2}", effectiveBus, statementId, removeAll);
    }

    private static AwsException statementNotFound() {
        return new AwsException("ResourceNotFoundException", "Statement with the provided id does not exist.", 400);
    }

    // ──────────────────────────── PutEvents ────────────────────────────

    public record PutEventsResult(int failedCount, List<Map<String, String>> entries) {}

    /**
     * The entry an AWS service sends on its own behalf, for {@link #putEvents}. {@code Resources} is
     * always present, because rule matching reads it for any rule with a {@code resources} filter,
     * and holds {@code resourceArn} unless that is null or blank. With no {@code EventBusName} the
     * entry goes to the default bus; the map is mutable so a caller can name another.
     */
    public static Map<String, Object> serviceEventEntry(String source, String detailType, String detail,
                                                        String resourceArn) {
        ArrayNode resources = JsonNodeFactory.instance.arrayNode();
        if (resourceArn != null && !resourceArn.isBlank()) {
            resources.add(resourceArn);
        }
        Map<String, Object> entry = new HashMap<>();
        entry.put("Source", source);
        entry.put("DetailType", detailType);
        entry.put("Detail", detail);
        entry.put("Resources", resources);
        entry.put(SERVICE_EVENT, Boolean.TRUE);
        return entry;
    }

    /**
     * Publishes one event an AWS service sends on its own behalf to {@code region}'s default bus, in the
     * caller's account. Best effort, as the change it reports has already happened and its caller must
     * not see it fail: an entry the bus rejects, or any failure publishing it, is logged and goes no
     * further.
     */
    public void publishServiceEvent(String source, String detailType, String detail, String resourceArn,
                                    String region) {
        try {
            PutEventsResult result = putEvents(List.of(serviceEventEntry(source, detailType, detail, resourceArn)),
                    region);
            if (result.failedCount() > 0) {
                LOG.warnv("EventBridge rejected the {0} {1} event in {2}: {3}", source, detailType, region,
                        result.entries());
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "EventBridge could not publish the {0} {1} event in {2}", source, detailType, region);
        }
    }

    public PutEventsResult putEvents(List<Map<String, Object>> entries, String region) {
        return putEvents(entries, region, null);
    }

    /**
     * Publishes entries to a bus, optionally naming the account the bus lives in.
     *
     * @param accountId account owning the target bus, or {@code null} to resolve against the
     *                  caller's request context. Only {@code null} carries the un-prefixed
     *                  legacy-key fallback in {@link AccountAwareStorageBackend#get}, so pass
     *                  {@code null} whenever the target is in the caller's own account. An entry
     *                  naming a bus of another account or Region than these by its ARN fails.
     */
    public PutEventsResult putEvents(List<Map<String, Object>> entries, String region, String accountId) {
        return putEvents(entries, region, accountId, false, false);
    }

    /**
     * Publishes the entries of a {@code PutEvents} request. As {@link #putEvents(List, String)}, except that
     * an entry for an event bus that does not exist is answered as published, with an event id and not
     * counted as failed, and goes no further, as the EventBridge User Guide gives it: "If you use PutEvents
     * to publish an event to an event bus that does not exist, EventBridge event matching will not find a
     * corresponding rule and will drop the event. Although EventBridge will send a 200 response, it will not
     * fail the request or include the event in the FailedEntryCount value of the request response." Floci's
     * own deliveries to a bus, for a rule, a pipe or a schedule, go through {@link #putEvents} and still fail
     * such an entry: the guide's sentence is about the action, and no document says how AWS answers them.
     *
     * <p>An entry whose {@code EventBusName} is an ARN is published to that bus, in the account and Region of the ARN,
     * which the caller has to have been allowed there; its event keeps the account and Region it was sent from.
     */
    public PutEventsResult putEventsFromRequest(List<Map<String, Object>> entries, String region) {
        return putEventsFromRequest(entries, region, false);
    }

    /**
     * {@link #putEventsFromRequest(List, String)} for the {@code PutEvents} request of a caller. With IAM enforcement
     * on, an entry in the name of an AWS service, whose source starts with {@code aws.}, is refused as AWS refuses it.
     * With it off it is published, so that a test can send a service's event itself.
     */
    PutEventsResult putEventsOfCaller(List<Map<String, Object>> entries, String region) {
        return putEventsFromRequest(entries, region, serviceRoles.enforces());
    }

    private PutEventsResult putEventsFromRequest(List<Map<String, Object>> entries, String region,
                                                 boolean refusesServiceSources) {
        long size = 0;
        for (Map<String, Object> entry : entries) {
            if (entry.get("Time") != null) {
                size += 14;
            }
            for (String field : List.of("Source", "DetailType", "Detail")) {
                String value = (String) entry.get(field);
                if (value != null) {
                    size += value.getBytes(StandardCharsets.UTF_8).length;
                }
            }
            if (entry.get("Resources") instanceof ArrayNode resources) {
                for (JsonNode resource : resources) {
                    if (!resource.isNull()) {
                        size += JsonNodes.asText(resource).getBytes(StandardCharsets.UTF_8).length;
                    }
                }
            }
            if (size > 1_048_576) {
                throw new AwsException("ValidationException",
                        "Total size of the entries in the request is over the limit.", 400);
            }
        }
        return putEvents(entries, region, null, true, refusesServiceSources);
    }

    private PutEventsResult putEvents(List<Map<String, Object>> entries, String callRegion,
                                      String callAccountId, boolean fromRequest, boolean refusesServiceSources) {
        int failed = 0;
        List<Map<String, String>> resultEntries = new ArrayList<>();

        for (Map<String, Object> originalEntry : entries) {
            // Defensive copy: callers may pass Map.of(...) (immutable) and we don't want to
            // mutate caller state regardless. Normalize Region / Account from the PutEvents
            // call context up front so matchesPattern, buildEventEnvelope, and the archive
            // capture all see the same values — without this, a pattern's region/account
            // filter would fall back to the resolver default in matchesPattern while the
            // delivered envelope would correctly carry the call's region/account, giving an
            // inconsistent observable.
            Map<String, Object> entry = new HashMap<>(originalEntry);

            String missingRequiredField = null;
            for(String field : REQUIRED_ENTRY_FIELDS) {
                if(entry.get(field) == null) {
                    missingRequiredField = field;
                    break;
                }
            }

            if(missingRequiredField != null) {
                Map<String, String> errorEntry = new HashMap<>();
                errorEntry.put("ErrorCode", "InvalidArgument");
                errorEntry.put("ErrorMessage",
                        "Parameter " + missingRequiredField +  " is not valid. Reason: " + missingRequiredField + " is a required argument.");
                resultEntries.add(errorEntry);
                failed++;
                continue;
            }
            if (refusesServiceSources && ((String) entry.get("Source")).startsWith(SERVICE_SOURCE)) {
                resultEntries.add(Map.of("ErrorCode", "NotAuthorizedForSourceException",
                        "ErrorMessage", "Not authorized for the source."));
                failed++;
                continue;
            }
            if (!isValidDetailJson(entry)) {
                Map<String, String> errorEntry = new HashMap<>();
                errorEntry.put("ErrorCode", "MalformedDetail");
                errorEntry.put("ErrorMessage", "Detail is malformed.");
                resultEntries.add(errorEntry);
                failed++;

                continue;
            }
            if (isBlank(entry.get("Region"))) {
                entry.put("Region", isBlank(callRegion) ? regionResolver.getDefaultRegion() : callRegion);
            }
            String callAccount = isBlank(callAccountId) ? regionResolver.getAccountId() : callAccountId;
            if (isBlank(entry.get("Account"))) {
                entry.put("Account", callAccount);
            }

            String eventBusNameRaw = (String) entry.get("EventBusName");
            String effectiveBus = resolvedBusName(eventBusNameRaw);
            Optional<EventBusReference> named = findBusReference(eventBusNameRaw, callRegion, callAccount);
            boolean elsewhere = named.isPresent() && named.get().elsewhere();
            if (elsewhere && !fromRequest) {
                AwsException refusal = EventBridgeErrors.busElsewhere(eventBusNameRaw);
                resultEntries.add(Map.of("ErrorCode", refusal.getErrorCode(), "ErrorMessage", refusal.getMessage()));
                failed++;
                continue;
            }
            String region = elsewhere ? named.get().region() : callRegion;
            String accountId = elsewhere ? named.get().accountId() : callAccountId;
            String busStoreKey = busKey(region, effectiveBus);

            if (named.isPresent() && "default".equals(effectiveBus)) {
                getOrCreateDefaultBus(region, accountId);
            } else if (named.isEmpty() || getInAccount(busStore, accountId, busStoreKey).isEmpty()) {
                if (fromRequest) {
                    LOG.infov("PutEvents dropped an event for event bus {0}, which does not exist in {1}",
                            effectiveBus, region);
                    resultEntries.add(Map.of("EventId", UUID.randomUUID().toString()));
                    continue;
                }
                failed++;
                Map<String, String> errorEntry = new HashMap<>();
                errorEntry.put("ErrorCode", "InvalidArgument");
                errorEntry.put("ErrorMessage", "EventBus not found: " + effectiveBus);
                resultEntries.add(errorEntry);
                continue;
            }

            String eventId = UUID.randomUUID().toString();
            // A pattern's version, id and time fields match the values the delivered envelope carries.
            entry.put("Version", "0");
            entry.put("Id", eventId);
            if (!(entry.get("Time") instanceof Instant)) {
                entry.put("Time", clock.instant().truncatedTo(ChronoUnit.SECONDS));
            }
            EventBus targetBus = getInAccount(busStore, accountId, busStoreKey).orElse(null);
            Optional<KmsService.KeyRefusal> keyRefusal = busKeyRefusal(targetBus, region);
            if (keyRefusal.isPresent()) {
                deadLetterForTheBusKey(targetBus, keyRefusal.get(), buildEventEnvelope(entry, eventId, region, accountId),
                        region);
                resultEntries.add(Map.of("EventId", eventId));
                continue;
            }
            String rulePrefix = ruleKeyPrefix(region, effectiveBus);
            List<Rule> candidateRules = scanInAccount(ruleStore, accountId, k -> isRuleKeyOfBus(k, rulePrefix));
            Rule firstMatchedRule = null;

            for (Rule rule : candidateRules) {
                if (!effectiveBus.equals(rule.getEventBusName()) || rule.getState() != RuleState.ENABLED) {
                    continue;
                }
                // A rule without an event pattern is a schedule rule: it never matches put events.
                if (rule.getEventPattern() == null || rule.getEventPattern().isBlank()) {
                    continue;
                }
                if (rule.getManagedBy() != null && !Boolean.TRUE.equals(entry.get(SERVICE_EVENT))) {
                    continue;
                }
                if (entry.get(ONLY_RULES) instanceof List<?> only && !only.contains(rule.getArn())) {
                    continue;
                }
                if (matchesPattern(entry, rule.getEventPattern())) {
                    dispatcher.ruleMatched(rule);
                    if (firstMatchedRule == null) {
                        firstMatchedRule = rule;
                    }
                    String ruleKey = ruleKey(region, effectiveBus, rule.getName());
                    List<Target> targets = getInAccount(targetStore, accountId, ruleKey).orElse(List.of());
                    String eventJson = buildEventEnvelope(entry, eventId, region, accountId);
                    Supplier<List<Target>> currentTargets =
                            () -> getInAccount(targetStore, accountId, ruleKey).orElse(List.of());
                    for (Target target : targets) {
                        if (rule.getManagedBy() != null) {
                            dispatcher.dispatchManaged(rule.getArn(), target, eventJson, region, currentTargets);
                        } else {
                            dispatcher.dispatch(rule.getArn(), target, eventJson, region, currentTargets);
                        }
                    }
                }
            }

            if (firstMatchedRule != null) {
                dispatcher.eventMatched(firstMatchedRule);
            }

            captureToArchives(entry, busStoreKey, eventId, region, accountId);

            Map<String, String> successEntry = new HashMap<>();
            successEntry.put("EventId", eventId);
            resultEntries.add(successEntry);
        }

        return new PutEventsResult(failed, resultEntries);
    }

    /**
     * Why an event put on {@code bus} cannot be processed, when the bus is encrypted with a customer managed key that
     * is missing, disabled or pending deletion. The guide's "Dead-letter queue" page for such a bus says: "A
     * non-retriable error is one where user action is required to resolve the underlying issue, such as the specified
     * customer managed key being disabled or missing." and "If a non-retriable encryption or decryption error occurs
     * while EventBridge is processing the event on the event bus, the event is sent to the DLQ for the event bus, if
     * one is specified." A key refused for its kind, or by its policy, is not decided here: the page names neither.
     * Empty for a bus with no key, or when no key service is there to ask.
     */
    private Optional<KmsService.KeyRefusal> busKeyRefusal(EventBus bus, String region) {
        if (bus == null || bus.getKmsKeyIdentifier() == null || bus.getKmsKeyIdentifier().isBlank()
                || kmsService == null || !kmsService.isResolvable()) {
            return Optional.empty();
        }
        String busAccount = AwsArnUtils.parse(bus.getArn()).accountId();
        return kmsService.get().dataKeyRefusal(bus.getKmsKeyIdentifier(), busAccount, region)
                .filter(refusal -> refusal.keyState() != null || "NotFoundException".equals(refusal.error().getErrorCode()));
    }

    /**
     * Sends an event {@code bus} could not process because of its key to the bus's dead-letter queue, if it has one,
     * and drops it otherwise: the event is not matched against the bus's rules and not kept in its archives. The
     * call that put it is answered as for an event it took, the page saying nothing of one that fails.
     */
    private void deadLetterForTheBusKey(EventBus bus, KmsService.KeyRefusal refusal, String eventJson, String region) {
        String queueArn = null;
        if (bus.getDeadLetterConfig() != null && !bus.getDeadLetterConfig().isBlank()) {
            try {
                queueArn = deadLetterArn(bus.getDeadLetterConfig());
            } catch (JacksonException e) {
                LOG.warnv("Event bus {0} has a dead-letter configuration that cannot be read: {1}",
                        bus.getArn(), e.getMessage());
            }
        }
        dispatcher.deadLetterBusEvent(bus.getArn(), AwsArnUtils.parse(bus.getArn()).accountId(), queueArn, eventJson,
                region, "EVENT_ENCRYPTION_FAILURE", refusal.error().getMessage());
    }

    /** The ARN in a bus's dead-letter configuration, or null where it gives none. */
    private String deadLetterArn(String deadLetterConfig) {
        return deadLetterConfig == null || deadLetterConfig.isBlank() ? null
                : JsonNodes.asText(objectMapper.readTree(deadLetterConfig).path("Arn"), null);
    }

    private boolean isValidDetailJson(Map<String, Object> detail) {
        Object raw = detail.get("Detail");
        if (!(raw instanceof String jsonString) || jsonString.trim().isEmpty()) {
            return false;
        }

        try {
            // AWS ignores any text after the first JSON object, even malformed text.
            return objectMapper.readTree(jsonString).isObject();
        } catch (JacksonException e) {
            return false;
        }
    }

    // ──────────────────────────── Pattern Matching ────────────────────────────

    /**
     * Tests whether a sample event matches a given event pattern, without firing any
     * targets. Mirrors the AWS {@code TestEventPattern} API: callers pass the full event
     * envelope (lowercase {@code source} / {@code detail-type} / {@code detail} /
     * {@code resources}) as JSON; we adapt it to the internal entry shape and delegate
     * to {@link #matchesPattern(Map, String)}.
     */
    public boolean testEventPattern(String eventPattern, String eventJson) {
        if (eventPattern == null || eventPattern.isBlank()) {
            throw new AwsException("InvalidEventPatternException", "EventPattern is required.", 400);
        }
        if (eventJson == null || eventJson.isBlank()) {
            throw new AwsException("InvalidEventPatternException", "Event is required.", 400);
        }
        validateEventPattern(eventPattern);
        JsonNode event = readTestEvent(eventJson);
        Map<String, Object> entry = new HashMap<>();
        if (event.hasNonNull("source")) {
            entry.put("Source", JsonNodes.asText(event.get("source")));
        }
        if (event.hasNonNull("detail-type")) {
            entry.put("DetailType", JsonNodes.asText(event.get("detail-type")));
        }
        if (event.hasNonNull("detail")) {
            JsonNode detail = event.get("detail");
            entry.put("Detail", detail.isString() ? JsonNodes.asText(detail) : detail.toString());
        }
        if (event.hasNonNull("resources") && event.get("resources").isArray()) {
            entry.put("Resources", event.get("resources"));
        }
        if (event.hasNonNull("account")) {
            entry.put("Account", JsonNodes.asText(event.get("account")));
        }
        if (event.hasNonNull("region")) {
            entry.put("Region", JsonNodes.asText(event.get("region")));
        }
        ENVELOPE_FIELDS.forEach((field, key) -> {
            if (event.hasNonNull(field)) {
                entry.put(key, JsonNodes.asText(event.get(field)));
            }
        });
        entry.put(OTHER_FIELDS, otherFields(event));
        return matchesPattern(entry, eventPattern);
    }

    /**
     * The event of TestEventPattern. Amazon EventBridge API Reference, TestEventPattern, Event: "the following fields
     * are mandatory: id, account, source, time, region, resources, detail-type". AWS takes one without resources.
     */
    private JsonNode readTestEvent(String eventJson) {
        String invalid = "Parameter Event is not valid.";
        JsonNode event;
        try {
            event = objectMapper.readTree(eventJson);
        } catch (JacksonException e) {
            LOG.debugv("The event of TestEventPattern is not JSON: {0}", e.getMessage());
            throw new AwsException("ValidationException", invalid, 400);
        }
        if (!event.isObject() || !REQUIRED_TEST_EVENT_FIELDS.stream().allMatch(event::hasNonNull)) {
            throw new AwsException("ValidationException", invalid, 400);
        }
        try {
            OffsetDateTime.parse(JsonNodes.asText(event.get("time")));
        } catch (DateTimeParseException e) {
            LOG.debugv("The time of TestEventPattern''s event is none: {0}", e.getMessage());
            throw new AwsException("ValidationException", invalid + " Reason: Invalid time.", 400);
        }
        return event;
    }

    public void validateEventPattern(String eventPattern) {
        EventPatternValidation.require(eventPattern);
    }

    boolean matchesPattern(Map<String, Object> event, String eventPattern) {
        if (eventPattern == null || eventPattern.isBlank()) {
            return true;
        }
        try {
            JsonNode pattern = objectMapper.readTree(eventPattern);
            JsonNode orClauses = pattern.get(EventPatternValidation.OR);
            if (EventPatternValidation.isOrRelationship(orClauses)) {
                boolean anyMatches = false;
                for (JsonNode subPattern : orClauses) {
                    if (matchesPattern(event, objectMapper.writeValueAsString(subPattern))) {
                        anyMatches = true;
                        break;
                    }
                }
                if (!anyMatches) {
                    return false;
                }
            }
            JsonNode sourceField = pattern.get("source");
            if (sourceField != null && sourceField.isArray()) {
                String eventSource = (String) event.get("Source");
                if (!matchesArrayField(sourceField, eventSource)) {
                    return false;
                }
            }
            JsonNode detailTypeField = pattern.get("detail-type");
            if (detailTypeField != null && detailTypeField.isArray()) {
                String eventDetailType = (String) event.get("DetailType");
                if (!matchesArrayField(detailTypeField, eventDetailType)) {
                    return false;
                }
            }
            JsonNode accountField = pattern.get("account");
            if (accountField != null && accountField.isArray()) {
                // Prefer the entry's Account (set by TestEventPattern from the
                // supplied event envelope); fall back to the caller's account
                // for PutEvents rule dispatch, where the event always belongs
                // to the caller.
                String eventAccount = (String) event.getOrDefault(
                        "Account", regionResolver.getAccountId());
                if (!matchesArrayField(accountField, eventAccount)) {
                    return false;
                }
            }
            JsonNode regionField = pattern.get("region");
            if (regionField != null && regionField.isArray()) {
                String eventRegion = (String) event.getOrDefault(
                        "Region", regionResolver.getDefaultRegion());
                if (!matchesArrayField(regionField, eventRegion)) {
                    return false;
                }
            }
            // Amazon EventBridge User Guide, Comparison operators for use in event patterns, Prefix
            // matching: {"time": [{"prefix": "2017-10-02"}]} matches an event whose time starts with
            // 2017-10-02. The envelope's version and id are matched the same way.
            for (Map.Entry<String, String> envelopeField : ENVELOPE_FIELDS.entrySet()) {
                JsonNode fieldPattern = pattern.get(envelopeField.getKey());
                if (fieldPattern != null && fieldPattern.isArray()
                        && !matchesArrayField(fieldPattern, envelopeText(event.get(envelopeField.getValue())))) {
                    return false;
                }
            }
            // A field the event does not have is absent, so only an exists filter can match it.
            JsonNode otherPattern = otherFields(pattern);
            if (!otherPattern.isEmpty()) {
                JsonNode otherFields = event.get(OTHER_FIELDS) instanceof JsonNode fields
                        ? fields : objectMapper.createObjectNode();
                if (!matchesDetailNode(otherFields, otherPattern)) {
                    return false;
                }
            }
            JsonNode detailPattern = pattern.get("detail");
            if (detailPattern != null && detailPattern.isObject()) {
                Object eventDetail = event.get("Detail");
                String detailStr = eventDetail instanceof String s ? s : null;
                if (detailStr == null) {
                    return false;
                }
                JsonNode detailNode = objectMapper.readTree(detailStr);
                if (!matchesDetailNode(detailNode, detailPattern)) {
                    return false;
                }
            }
            JsonNode resourcesPattern = pattern.get("resources");
            if (resourcesPattern != null && resourcesPattern.isArray()) {
                Iterator<JsonNode> resources = ((ArrayNode) event.get("Resources")).values().iterator();
                while (resources.hasNext()) {
                    String resource = JsonNodes.asText(resources.next(), null);
                    if (matchesArrayField(resourcesPattern, resource)) {
                        return true;
                    }
                }
                return false;
            }
            return true;
        } catch (Exception e) {
            LOG.warnv("Failed to parse event pattern: {0}", e.getMessage());
            return false;
        }
    }

    /**
     * The top-level fields of an event or a pattern that are not {@link #ENTRY_FIELDS}, without the {@code $or} that
     * joins a pattern's branches.
     */
    static ObjectNode otherFields(JsonNode node) {
        ObjectNode others = JsonNodeFactory.instance.objectNode();
        for (Map.Entry<String, JsonNode> field : node.properties()) {
            if (!ENTRY_FIELDS.contains(field.getKey()) && !(EventPatternValidation.OR.equals(field.getKey())
                    && EventPatternValidation.isOrRelationship(field.getValue()))) {
                others.set(field.getKey(), field.getValue());
            }
        }
        return others;
    }

    private boolean matchesNestedDetail(JsonNode actual, JsonNode pattern) {
        if (actual.isArray()) {
            if (actual.isEmpty()) {
                return matchesDetailNode(JsonNodeFactory.instance.nullNode(), pattern);
            }
            for (JsonNode element : actual) {
                if (matchesDetailNode(element, pattern)) {
                    return true;
                }
            }
            return false;
        }
        return matchesDetailNode(actual, pattern);
    }

    private boolean matchesDetailNode(JsonNode actual, JsonNode pattern) {
        if (pattern.isEmpty()) {
            return actual != null && actual.isObject();
        }
        JsonNode orClauses = pattern.get(EventPatternValidation.OR);
        boolean orRelationship = EventPatternValidation.isOrRelationship(orClauses);
        if (orRelationship) {
            boolean anyMatches = false;
            for (JsonNode subPattern : orClauses) {
                if (matchesDetailNode(actual, subPattern)) {
                    anyMatches = true;
                    break;
                }
            }
            if (!anyMatches) {
                return false;
            }
        }
        Iterator<Map.Entry<String, JsonNode>> fields = pattern.properties().iterator();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            if (orRelationship && EventPatternValidation.OR.equals(field.getKey())) {
                continue;
            }
            JsonNode expected = field.getValue();
            JsonNode actualField = actual.get(field.getKey());
            if (expected.isArray()) {
                JsonNode leaf = actualField != null && actualField.isArray() && actualField.isEmpty()
                        ? null : actualField;
                if (!matchesArrayField(expected, leaf)) {
                    return false;
                }
            } else if (expected.isObject()) {
                JsonNode nestedActual = actualField == null
                        ? JsonNodeFactory.instance.nullNode() : actualField;
                if (nestedActual.isString()) {
                    try {
                        nestedActual = objectMapper.readTree(JsonNodes.asText(nestedActual));
                    } catch (Exception e) {
                        nestedActual = JsonNodeFactory.instance.nullNode();
                    }
                }
                if (!matchesNestedDetail(nestedActual, expected)) {
                    return false;
                }
            }
        }
        return true;
    }

    private boolean matchesArrayField(JsonNode arrayNode, String value) {
        JsonNode actual = value != null ? StringNode.valueOf(value) : null;
        return matchesArrayField(arrayNode, actual);
    }

    private boolean matchesArrayField(JsonNode arrayNode, JsonNode actual) {
        return matchesArrayField(arrayNode, actual, true);
    }

    private boolean matchesArrayField(JsonNode arrayNode, JsonNode actual, boolean checkExists) {
        if (actual != null && actual.isArray()) {
            if (checkExists) {
                for (JsonNode element : arrayNode) {
                    if (element.isObject() && element.has("exists")
                            && matchesSingleElement(element, actual)) {
                        return true;
                    }
                }
            }
            for (JsonNode value : actual) {
                if (matchesArrayField(arrayNode, value, false)) {
                    return true;
                }
            }
            return false;
        }
        for (JsonNode element : arrayNode) {
            if (!checkExists && element.isObject() && element.has("exists")) {
                continue;
            }
            if (matchesSingleElement(element, actual)) {
                return true;
            }
        }
        return false;
    }

    private boolean matchesSingleElement(JsonNode element, JsonNode actual) {
        // Content filter object
        if (element.isObject()) {
            String value = actual != null && actual.isString() ? JsonNodes.asText(actual) : null;
            if (element.has("prefix")) {
                return actual != null && PipesFilterMatcher.matchesAffix(element.get("prefix"), actual, true);
            }
            if (element.has("suffix")) {
                return actual != null && PipesFilterMatcher.matchesAffix(element.get("suffix"), actual, false);
            }
            // Amazon EventBridge User Guide, Comparison operators for use in event patterns,
            // Matching using wildcards: each * matches any run of characters in a string value,
            // and \* and \\ stand for a literal * and \.
            if (element.has("wildcard")) {
                JsonNode wildcard = element.get("wildcard");
                return value != null && wildcard.isString()
                        && StarWildcard.matchesEscaped(JsonNodes.documentText(wildcard), value);
            }
            if (element.has("cidr")) {
                return value != null && value.length() <= MAX_IP_ADDRESS_LENGTH
                        && CidrFilter.matches(element.get("cidr"), value);
            }
            if (element.has("equals-ignore-case")) {
                return value != null && value.equalsIgnoreCase(JsonNodes.documentText(element.get("equals-ignore-case")));
            }
            if (element.has("exactly")) {
                return value != null && value.equals(JsonNodes.documentText(element.get("exactly")));
            }
            if (element.has("numeric")) {
                JsonNode comparisons = element.get("numeric");
                return actual != null && isValidNumericFilter(comparisons)
                        && PipesFilterMatcher.matchesNumeric(comparisons, actual);
            }
            // As above, Anything-but matching: it matches anything except what the rule names, so a null, a boolean
            // or a number matches where only strings are named.
            if (element.has("anything-but")) {
                return actual != null && actual.isValueNode() && !isExcluded(element.get("anything-but"), actual);
            }
            if (element.has("exists")) {
                boolean shouldExist = JsonNodes.asBoolean(element.get("exists"), false);
                boolean present = containsLeafValue(actual);
                return shouldExist == present;
            }
            return false;
        }
        // Exact literal match (string, null, boolean, number)
        return matchesExactValue(element, actual);
    }

    /** Whether {@code actual} is one of the values {@code anythingBut} names; an unknown operator names all of them. */
    private boolean isExcluded(JsonNode anythingBut, JsonNode actual) {
        if (anythingBut.isObject()) {
            return ANYTHING_BUT_OPERATORS.stream().noneMatch(anythingBut::has)
                    || actual.isString() && matchesAnythingButOperator(anythingBut, JsonNodes.asText(actual));
        }
        if (anythingBut.isArray()) {
            for (JsonNode excluded : anythingBut) {
                if (matchesExactValue(excluded, actual)) {
                    return true;
                }
            }
            return false;
        }
        return matchesExactValue(anythingBut, actual);
    }

    /**
     * Whether {@code value} is one that an {@code anything-but} object excludes. Amazon EventBridge User Guide,
     * Comparison operators for use in event patterns: {@code anything-but} takes {@code prefix}, {@code suffix},
     * {@code equals-ignore-case} and {@code wildcard}, each as a single string or a list of strings, and a value
     * is excluded when any listed string matches.
     */
    private static boolean matchesAnythingButOperator(JsonNode anythingBut, String value) {
        if (anythingBut.has("prefix")) {
            return matchesAnyOperand(anythingBut.get("prefix"), value, (operand, text) -> text.startsWith(operand));
        }
        if (anythingBut.has("suffix")) {
            return matchesAnyOperand(anythingBut.get("suffix"), value, (operand, text) -> text.endsWith(operand));
        }
        if (anythingBut.has("equals-ignore-case")) {
            return matchesAnyOperand(anythingBut.get("equals-ignore-case"), value,
                    (operand, text) -> text.equalsIgnoreCase(operand));
        }
        return matchesAnyOperand(anythingBut.get("wildcard"), value, StarWildcard::matchesEscaped);
    }

    private static boolean matchesAnyOperand(JsonNode operands, String value, BiPredicate<String, String> matcher) {
        if (operands.isArray()) {
            for (JsonNode operand : operands) {
                if (matcher.test(JsonNodes.documentText(operand), value)) {
                    return true;
                }
            }
            return false;
        }
        return matcher.test(JsonNodes.documentText(operands), value);
    }

    /** An envelope field's value as the delivered event carries it. */
    private static String envelopeText(Object value) {
        return value instanceof Instant time ? time.toString() : (String) value;
    }

    private boolean containsLeafValue(JsonNode actual) {
        if (actual == null || actual.isObject()) {
            return false;
        }
        if (actual.isArray()) {
            for (JsonNode element : actual) {
                if (containsLeafValue(element)) {
                    return true;
                }
            }
            return false;
        }
        return actual.isValueNode();
    }

    private boolean isValidNumericFilter(JsonNode comparisons) {
        if (!comparisons.isArray() || (comparisons.size() != 2 && comparisons.size() != 4)) {
            return false;
        }
        for (int i = 0; i < comparisons.size(); i += 2) {
            JsonNode operator = comparisons.get(i);
            if (!operator.isString() || !NUMERIC_OPERATORS.contains(operator.stringValue(null))
                    || !comparisons.get(i + 1).isNumber()) {
                return false;
            }
        }
        if (comparisons.size() == 2) {
            return true;
        }
        String lowerOperator = comparisons.get(0).stringValue(null);
        String upperOperator = comparisons.get(2).stringValue(null);
        return (">".equals(lowerOperator) || ">=".equals(lowerOperator))
                && ("<".equals(upperOperator) || "<=".equals(upperOperator))
                && JsonNodes.decimalValue(comparisons.get(1)).compareTo(JsonNodes.decimalValue(comparisons.get(3))) < 0;
    }

    private boolean matchesExactValue(JsonNode expected, JsonNode actual) {
        if (expected.isNull()) {
            return actual != null && actual.isNull();
        }
        if (actual == null) {
            return false;
        }
        if (expected.isString()) {
            return actual.isString() && JsonNodes.asText(expected).equals(JsonNodes.asText(actual));
        }
        if (expected.isBoolean()) {
            return actual.isBoolean() && expected.booleanValue() == actual.booleanValue();
        }
        if (expected.isNumber()) {
            // AWS normalizes numbers before comparing: 300, 300.0 and 3.0e2
            // are all considered equal.
            return actual.isNumber() && expected.decimalValue().compareTo(actual.decimalValue()) == 0;
        }
        return false;
    }

    // ──────────────────────────── Target Routing ────────────────────────────


    private String buildEventEnvelope(Map<String, Object> entry, String eventId,
                                      String callRegion, String callAccountId) {
        try {
            String source = (String) entry.getOrDefault("Source", "");
            String detailType = (String) entry.getOrDefault("DetailType", "");
            String detail = (String) entry.getOrDefault("Detail", "{}");
            ArrayNode resources = (ArrayNode) entry.getOrDefault("Resources", objectMapper.createArrayNode());
            // Envelope region/account precedence: entry-supplied "Region"/"Account" (set by
            // archive replay paths and cross-region producers) wins; otherwise stamp the
            // region/account the PutEvents call was made against. Only when neither is
            // available do we fall back to the RegionResolver defaults. This keeps the
            // envelope consistent with matchesPattern() which also reads entry.Region with
            // the same fallback chain.
            String envelopeRegion = (String) entry.get("Region");
            if (isBlank(envelopeRegion)) {
                envelopeRegion = isBlank(callRegion) ? regionResolver.getDefaultRegion() : callRegion;
            }
            String envelopeAccount = (String) entry.get("Account");
            if (isBlank(envelopeAccount)) {
                envelopeAccount = isBlank(callAccountId) ? regionResolver.getAccountId() : callAccountId;
            }
            ObjectNode node = objectMapper.createObjectNode();
            node.put("version", "0");
            node.put("id", eventId);
            node.put("source", source);
            node.put("detail-type", detailType);
            node.put("account", envelopeAccount);
            Instant time = entry.get("Time") instanceof Instant supplied
                    ? supplied : clock.instant().truncatedTo(ChronoUnit.SECONDS);
            node.put("time", time.toString());
            node.put("region", envelopeRegion);
            node.putArray("resources").addAll(resources);
            if (entry.get(OTHER_FIELDS) instanceof ObjectNode otherFields) {
                node.setAll(otherFields);
            }
            node.set("detail", objectMapper.readTree(detail));
            return objectMapper.writeValueAsString(node);
        } catch (Exception e) {
            return "{}";
        }
    }

    // ──────────────────────────── Helpers ────────────────────────────

    private boolean isRuleEnabled(String ruleStoreKey) {
        return ruleStore.get(ruleStoreKey)
                .map(r -> r.getState() == RuleState.ENABLED)
                .orElse(false);
    }

    private void ensureBusExists(String busName, String region) {
        if ("default".equals(busName)) {
            getOrCreateDefaultBus(region);
            return;
        }
        busStore.get(busKey(region, busName))
                .orElseThrow(() -> EventBridgeErrors.busNotFound(busName));
    }

    private static boolean isBlank(Object value) {
        return !(value instanceof String s) || s.isBlank();
    }

    /**
     * The ARN of the event bus a {@code PutEvents} entry's {@code EventBusName} reaches, as
     * {@link #putEventsFromRequest} looks it up: the bus of that name in the {@code account} and {@code region} the
     * call runs in, or the one its ARN names, in its own. Empty for an ARN that request refuses as malformed.
     */
    public static Optional<String> eventBusArn(String eventBusName, String partition, String region, String account) {
        try {
            AwsArnUtils.Arn arn = parseBusArn(eventBusName);
            return Optional.of(new AwsArnUtils.Arn(arn == null ? partition : arn.partition(), "events",
                    arn == null || arn.region().isBlank() ? region : arn.region(),
                    arn == null || arn.accountId().isBlank() ? account : arn.accountId(),
                    EventBridgeResourceType.EVENT_BUS.prefix() + resolvedBusName(eventBusName)).toString());
        } catch (AwsException e) {
            LOG.debugv("EventBusName {0} is malformed, so it names no bus: {1}", eventBusName, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * The resource policy of the event bus {@code busArn} names, in the account and Region of that ARN.
     * Empty when the bus does not exist or has no policy; the default bus has none until one is put on it.
     */
    public Optional<String> findBusPolicy(String busArn) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(busArn);
        String name = arn.resourceAfterType();
        return getInAccount(busStore, arn.accountId(), busKey(arn.region(), name))
                .map(this::policyOf)
                .filter(policy -> !policy.isBlank());
    }

    /**
     * The event bus {@code busName} names ({@link #busNamedBy}), when it is encrypted with a customer managed KMS key.
     * Read in place, so a bus saved before accounts were kept apart stays where it is: empty for a bus that does not
     * exist, and for the default bus nothing has created yet, as for one with no key.
     */
    public Optional<EventBus> findEncryptedBus(String busName, String region) {
        EventBusReference named = busNamedBy(busName, region);
        return readInAccount(busStore, named.accountId(), busKey(named.region(), named.name()))
                .filter(bus -> bus.getKmsKeyIdentifier() != null && !bus.getKmsKeyIdentifier().isBlank());
    }

    /**
     * The bus a permission call addresses. {@code PutPermission} and {@code RemovePermission} model the name as
     * {@code NonPartnerEventBusName}, so an ARN, and a partner bus, whose name holds a slash, are refused there as AWS
     * refuses them.
     */
    private static String nonPartnerBusName(String busName) {
        if (busName == null || busName.isBlank()) {
            return "default";
        }
        List<String> violations = nameViolations("eventBusName", busName, 256, NON_PARTNER_NAME);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
        return busName;
    }

    /**
     * The event bus {@code busName} (a name or an ARN, the default bus when blank) names in a request made from the
     * caller's account in {@code region}.
     *
     * @throws AwsException {@code ValidationException} for a malformed ARN and {@code ResourceNotFoundException} for
     *         one of another partition, whose event buses no request here reaches
     */
    EventBusReference busNamedBy(String busName, String region) {
        return findBusReference(busName, region, regionResolver.getAccountId())
                .orElseThrow(() -> EventBridgeErrors.busNotFound(busName));
    }

    private Optional<EventBusReference> findBusReference(String busName, String region, String account) {
        AwsArnUtils.Arn arn = parseBusArn(busName);
        if (arn == null) {
            return Optional.of(new EventBusReference(account, region,
                    busName == null || busName.isBlank() ? "default" : busName, account, region));
        }
        String busRegion = arn.region().isBlank() ? region : arn.region();
        String partition = regionResolver.partitionForRegion(region);
        if (!arn.partition().equals(partition) || !partition.equals(regionResolver.partitionForRegion(busRegion))) {
            return Optional.empty();
        }
        return Optional.of(new EventBusReference(arn.accountId().isBlank() ? account : arn.accountId(), busRegion,
                nameInBusArn(arn), account, region));
    }

    /**
     * The name of the bus {@code busName} names, which is one of the account and Region the call runs in: its callers
     * look it up there. An ARN of another account or Region is refused, so a path that has not decided whether that
     * bus may be used, and entered its account ({@link EventBusReference#call}), acts on no bus.
     */
    private String busNameHere(String busName, String region) {
        EventBusReference bus = busNamedBy(busName, region);
        if (bus.elsewhere()) {
            throw EventBridgeErrors.busElsewhere(busName);
        }
        return bus.name();
    }

    /** The name {@code busName} gives its bus, a name or an ARN, whichever account and Region the ARN names. */
    public static String resolvedBusName(String busName) {
        AwsArnUtils.Arn arn = parseBusArn(busName);
        if (arn != null) {
            return nameInBusArn(arn);
        }
        return busName == null || busName.isBlank() ? "default" : busName;
    }

    /**
     * The partition-tolerant form of {@code startsWith("arn:aws:events:")}: it matches a prefix,
     * not a whole ARN, so a truncated {@code arn:aws:events:} is still read as an ARN and
     * reported as a malformed one rather than silently taken as a literal bus name.
     */
    private static final Pattern EVENT_BUS_ARN_PREFIX =
            Pattern.compile("^arn:" + AwsArnUtils.PARTITION_REGEX + ":events:");

    /** Whether {@code busName} is read as an ARN, a malformed one too, and not as a name. */
    static boolean isBusArn(String busName) {
        return busName != null && EVENT_BUS_ARN_PREFIX.matcher(busName).lookingAt();
    }

    /** {@code busName} as {@code arn:<partition>:events:<region>:<account>:event-bus/<name>}, or null for a name. */
    private static AwsArnUtils.Arn parseBusArn(String busName) {
        if (!isBusArn(busName)) {
            return null;
        }
        try {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(busName);
            if (arn.resource().startsWith(EventBridgeResourceType.EVENT_BUS.prefix())
                    && (arn.accountId().isBlank() || arn.accountId().matches("[0-9]{12}"))) {
                return arn;
            }
        } catch (IllegalArgumentException e) {
            LOG.debugv("{0} is no ARN: {1}", busName, e.getMessage());
        }
        throw new AwsException("ValidationException", "Invalid EventBridge event bus ARN: " + busName, 400);
    }

    private static String nameInBusArn(AwsArnUtils.Arn arn) {
        return arn.resource().substring(EventBridgeResourceType.EVENT_BUS.prefix().length());
    }

    private Object ruleLock(String region, String busName, String ruleName) {
        return ruleLocks.lockFor(regionResolver.getAccountId() + "/" + ruleKey(region, busName, ruleName));
    }

    private Object busLock(String region, String busName) {
        return busLocks.lockFor(regionResolver.getAccountId() + "/" + busKey(region, busName));
    }

    private static String busKey(String region, String name) {
        return "bus:" + region + ":" + name;
    }

    private static String ruleKeyPrefix(String region, String busName) {
        return "rule:" + region + ":" + busName + "/";
    }

    private Optional<Rule> ruleOfBus(String key, String busName) {
        return ruleStore.get(key).filter(rule -> busName.equals(rule.getEventBusName()));
    }

    /** The account that created the rule, its own for one stored before the creator was kept. */
    static String creatorOf(Rule rule) {
        return rule.getCreatedBy() != null ? rule.getCreatedBy()
                : AwsArnUtils.accountOrDefault(rule.getArn(), rule.getAccountId());
    }

    private static boolean isRuleKeyOfBus(String key, String rulePrefix) {
        return key.startsWith(rulePrefix) && key.indexOf('/', rulePrefix.length()) < 0;
    }

    private static String ruleKey(String region, String busName, String ruleName) {
        return ruleKeyPrefix(region, busName) + ruleName;
    }

    private String buildRuleArn(String region, String busName, String ruleName) {
        if ("default".equals(busName)) {
            return regionResolver.buildArn("events", region, EventBridgeResourceType.RULE.prefix() + ruleName);
        }
        return regionResolver.buildArn("events", region, EventBridgeResourceType.RULE.prefix() + busName + "/" + ruleName);
    }

    // ──────────────────────────── Archives ────────────────────────────

    public Archive createArchive(String archiveName, String eventSourceArn, String description,
                                 String eventPattern, int retentionDays, String region) {
        return createArchive(archiveName, eventSourceArn, description, eventPattern, retentionDays, null,
                KeyUse.UNASKED, region);
    }

    /**
     * The customer managed key is stored and returned by DescribeArchive as given, and an empty one is no key.
     *
     * @param keyUse asked for the key, for the event bus the archive is of, before the archive is made with it
     */
    public Archive createArchive(String archiveName, String eventSourceArn, String description,
                                 String eventPattern, int retentionDays, String kmsKeyIdentifier, KeyUse keyUse,
                                 String region) {
        requireArchiveFields(description, eventPattern, kmsKeyIdentifier, retentionDays);
        if (archiveName == null || archiveName.isBlank()) {
            throw new AwsException("ValidationException", "ArchiveName is required.", 400);
        }
        if (eventSourceArn == null || eventSourceArn.isBlank()) {
            throw new AwsException("ValidationException", "EventSourceArn is required.", 400);
        }
        requireArchiveSource(eventSourceArn, region);
        String key = archiveKey(region, archiveName);
        requireFreeArchiveName(archiveName, key);
        keyUse.requireNamed(eventSourceArn, kmsKeyIdentifier);
        Archive archive;
        // The archive lock, which the archive's tag writes, the capture of events and the delete take: the check that the
        // name is free and the store are one step under it.
        synchronized (archiveLock(null, key)) {
            requireFreeArchiveName(archiveName, key);
            archive = new Archive();
            archive.setArchiveName(archiveName);
            archive.setArchiveArn(regionResolver.buildArn("events", region,
                    EventBridgeResourceType.ARCHIVE.prefix() + archiveName));
            archive.setEventSourceArn(eventSourceArn);
            archive.setDescription(description);
            archive.setEventPattern(eventPattern);
            archive.setKmsKeyIdentifier(kmsKeyIdentifier == null || kmsKeyIdentifier.isEmpty() ? null : kmsKeyIdentifier);
            archive.setRetentionDays(retentionDays);
            archive.setState(ArchiveState.ENABLED);
            archive.setCreationTime(clock.instant());
            archiveStore.put(key, archive);
        }
        LOG.infov("Created archive: {0} for source {1}", archiveName, eventSourceArn);
        return archive;
    }

    /** Refuses the name of an archive that exists, once a write to that archive in flight has ended. */
    private void requireFreeArchiveName(String archiveName, String key) {
        synchronized (archiveLock(null, key)) {
            if (archiveStore.get(key).isPresent()) {
                throw EventBridgeErrors.archiveAlreadyExists(archiveName);
            }
        }
    }

    /**
     * The request constraints CreateArchive and UpdateArchive enforce before any other check, all
     * violations reported together in AWS's order, then the event pattern. A null argument is absent and not checked.
     */
    private void requireArchiveFields(String description, String eventPattern, String kmsKeyIdentifier,
                                      Integer retentionDays) {
        List<String> violations = new ArrayList<>();
        if (retentionDays != null && retentionDays < 0) {
            violations.add("Value '" + retentionDays + "' at 'retentionDays' failed to satisfy constraint: "
                    + "Member must have value greater than or equal to 0");
        }
        addLengthViolation(violations, "description", description, 0, 512);
        addLengthViolation(violations, "eventPattern", eventPattern, 0, 4096);
        addKeyIdentifierViolations(violations, kmsKeyIdentifier);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
        if (eventPattern != null && !eventPattern.isBlank()) {
            EventPatternValidation.require(eventPattern);
        }
    }

    /** The {@code KmsKeyIdentifier} of an event bus, an archive or a connection: a key ID, an alias or an ARN. */
    private static final Pattern KMS_KEY_IDENTIFIER = Pattern.compile("^[a-zA-Z0-9_\\-/:]*$");
    private static final int KMS_KEY_IDENTIFIER_MAX_LENGTH = 2048;

    private static void addKeyIdentifierViolations(List<String> violations, String kmsKeyIdentifier) {
        if (kmsKeyIdentifier != null) {
            addLengthViolation(violations, "kmsKeyIdentifier", kmsKeyIdentifier, 0, KMS_KEY_IDENTIFIER_MAX_LENGTH);
            if (!KMS_KEY_IDENTIFIER.matcher(kmsKeyIdentifier).matches()) {
                violations.add(SmithyValidationErrors.pattern("kmsKeyIdentifier", kmsKeyIdentifier,
                        KMS_KEY_IDENTIFIER.pattern()));
            }
        }
    }

    private static void validateKeyIdentifier(String kmsKeyIdentifier) {
        List<String> violations = new ArrayList<>();
        addKeyIdentifierViolations(violations, kmsKeyIdentifier);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }

    /**
     * Checked as AWS does, before the name: the source's account, then its region, then that it is
     * the ARN of an existing bus. Anything else, a malformed ARN included, is reported as a missing
     * bus, since an archive on it could never capture an event.
     */
    private void requireArchiveSource(String eventSourceArn, String region) {
        String accountId = regionResolver.getAccountId();
        AwsArnUtils.Arn source = AwsArnUtils.isArn(eventSourceArn) ? AwsArnUtils.parse(eventSourceArn) : null;
        if (source != null && !accountId.equals(source.accountId())) {
            throw new AwsException("AccessDeniedException", "Archive event source " + eventSourceArn
                    + " does not belong to account " + accountId + ".", 400);
        }
        if (source != null && !region.equals(source.region())) {
            throw new AwsException("ValidationException",
                    "Parameter EventSourceArn is not valid. Reason: Creating cross-region archive is not permitted.",
                    400);
        }
        String busName = source != null && source.resource().startsWith(EventBridgeResourceType.EVENT_BUS.prefix())
                ? source.resource().substring(EventBridgeResourceType.EVENT_BUS.prefix().length()) : eventSourceArn;
        EventBus bus = "default".equals(busName)
                ? getOrCreateDefaultBus(region)
                : busStore.get(busKey(region, busName)).orElse(null);
        if (bus == null || !eventSourceArn.equals(bus.getArn())) {
            throw EventBridgeErrors.busNotFound(busName);
        }
    }

    public Archive describeArchive(String archiveName, String region) {
        return archiveStore.get(archiveKey(region, archiveName))
                .orElseThrow(() -> EventBridgeErrors.archiveNotFound(archiveName));
    }

    public Archive updateArchive(String archiveName, String description,
                                 String eventPattern, Integer retentionDays, String region) {
        return updateArchive(archiveName, description, eventPattern, null, KeyUse.UNASKED, retentionDays, region);
    }

    /**
     * A partial update, as on AWS: a null argument leaves the stored value alone, and an empty
     * description, event pattern or key identifier clears it.
     *
     * @param keyUse asked for the key, when the request gives one, before anything of the archive changes
     */
    public Archive updateArchive(String archiveName, String description, String eventPattern,
                                 String kmsKeyIdentifier, KeyUse keyUse, Integer retentionDays, String region) {
        requireArchiveFields(description, eventPattern, kmsKeyIdentifier, retentionDays);
        String key = archiveKey(region, archiveName);
        keyUse.requireNamed(describeArchive(archiveName, region).getEventSourceArn(), kmsKeyIdentifier);
        // The archive lock, with the archive read under it, so the update neither overwrites another update's change nor is
        // overwritten by it.
        synchronized (archiveLock(null, key)) {
            Archive archive = archiveStore.get(key)
                    .orElseThrow(() -> EventBridgeErrors.archiveNotFound(archiveName));
            if (description != null) {
                archive.setDescription(description.isEmpty() ? null : description);
            }
            if (eventPattern != null) {
                archive.setEventPattern(eventPattern.isEmpty() ? null : eventPattern);
            }
            if (kmsKeyIdentifier != null) {
                archive.setKmsKeyIdentifier(kmsKeyIdentifier.isEmpty() ? null : kmsKeyIdentifier);
            }
            if (retentionDays != null) {
                archive.setRetentionDays(retentionDays);
            }
            archiveStore.put(key, archive);
            return archive;
        }
    }

    /**
     * Puts an archive back to the configuration it had before an update, an empty description, event pattern or key
     * identifier as none. Nothing is checked: the archive may hold an event pattern from before Floci refused it.
     */
    public void restoreArchive(String archiveName, String description, String eventPattern, String kmsKeyIdentifier,
                               int retentionDays, String region) {
        String key = archiveKey(region, archiveName);
        synchronized (archiveLock(null, key)) {
            Archive archive = archiveStore.get(key)
                    .orElseThrow(() -> EventBridgeErrors.archiveNotFound(archiveName));
            archive.setDescription(description.isEmpty() ? null : description);
            archive.setEventPattern(eventPattern.isEmpty() ? null : eventPattern);
            archive.setKmsKeyIdentifier(kmsKeyIdentifier.isEmpty() ? null : kmsKeyIdentifier);
            archive.setRetentionDays(retentionDays);
            archiveStore.put(key, archive);
        }
    }

    public void deleteArchive(String archiveName, String region) {
        String key = archiveKey(region, archiveName);
        Archive archive;
        synchronized (archiveLock(null, key)) {
            archive = archiveStore.get(key)
                    .orElseThrow(() -> EventBridgeErrors.archiveNotFound(archiveName));
            archiveStore.delete(key);
            archivedEventStore.delete(archivedEventKey(region, archiveName));
        }
        resourceGroupsTaggingService.deleteResources(List.of(archive.getArchiveArn()), region);
        LOG.infov("Deleted archive: {0}", archiveName);
    }

    public List<Archive> listArchives(String namePrefix, String eventSourceArn,
                                      ArchiveState state, String region) {
        String prefix = ARCHIVE_KEY_PREFIX + region + ":";
        return archiveStore.scan(k -> {
            if (!k.startsWith(prefix)) return false;
            Archive a = archiveStore.get(k).orElse(null);
            if (a == null) return false;
            if (namePrefix != null && !namePrefix.isBlank()
                    && !a.getArchiveName().startsWith(namePrefix)) {
                return false;
            }
            if (eventSourceArn != null && !eventSourceArn.isBlank()
                    && !eventSourceArn.equals(a.getEventSourceArn())) {
                return false;
            }
            if (state != null && state != a.getState()) {
                return false;
            }
            return true;
        });
    }

    private String filteredListScope(String operation, String region, String namePrefix, String eventSourceArn,
                                    Enum<?> state) {
        String[] parts = {regionResolver.getAccountId(), region, blankToEmpty(namePrefix),
                blankToEmpty(eventSourceArn), state == null ? "" : state.name()};
        StringBuilder scope = new StringBuilder("events:").append(operation);
        for (String part : parts) {
            scope.append(':').append(part.length()).append(':').append(part);
        }
        return scope.toString();
    }

    private static String blankToEmpty(String value) {
        return value == null || value.isBlank() ? "" : value;
    }

    public PaginatedResult<Archive> listArchives(String namePrefix, String eventSourceArn, ArchiveState state,
                                                 Integer limit, String nextToken, String region) {
        String scope = filteredListScope("ListArchives", region, namePrefix, eventSourceArn, state);
        List<Archive> sorted = listArchives(namePrefix, eventSourceArn, state, region).stream()
                .sorted(Comparator.comparing(Archive::getArchiveName)).toList();
        return paginate(sorted, Archive::getArchiveName, limit, nextToken, scope);
    }

    // ──────────────────────────── Connections ────────────────────────────

    private static final Pattern CONNECTION_NAME_PATTERN =
            Pattern.compile("[\\.\\-_A-Za-z0-9]+");

    /** @param keyUse asked for the secret the connection's authorization is in, and its key, before that is made */
    public Connection createConnection(String name, String description, String authorizationType,
                                       String authParameters, String invocationConnectivityParameters,
                                       String kmsKeyIdentifier, KeyUse keyUse, String region) {
        validateKeyIdentifier(kmsKeyIdentifier);
        validateConnectionName(name);
        validateAuthorizationType(authorizationType);
        if (authParameters == null) {
            throw new AwsException("ValidationException", "AuthParameters is required.", 400);
        }
        String key = connectionKey(region, name);
        synchronized (connectionLocks.lockFor(key)) {
            return doCreateConnection(key, name, description, authorizationType, authParameters,
                    invocationConnectivityParameters, kmsKeyIdentifier, keyUse, region);
        }
    }

    private Connection doCreateConnection(String key, String name, String description, String authorizationType,
                                          String authParameters, String invocationConnectivityParameters,
                                          String kmsKeyIdentifier, KeyUse keyUse, String region) {
        if (ownConnection(key).isPresent()) {
            // AWS's wording for this duplicate is not recorded, so it keeps Floci's own.
            throw new AwsException("ResourceAlreadyExistsException",
                    "Connection " + name + " already exists.", 400);
        }
        String connectionId = UUID.randomUUID().toString();
        String secretName = ConnectionSecrets.nameOf(name, connectionId);
        requireSecret(keyUse, secretName, null, kmsKeyIdentifier, region);
        Instant now = clock.instant();
        Connection connection = new Connection();
        connection.setName(name);
        connection.setConnectionArn(regionResolver.buildArn("events", region,
                EventBridgeResourceType.CONNECTION.prefix() + name + "/" + connectionId));
        connection.setDescription(description);
        connection.setAuthorizationType(authorizationType);
        connection.setAuthParameters(authParameters);
        connection.setInvocationConnectivityParameters(invocationConnectivityParameters);
        connection.setKmsKeyIdentifier(kmsKeyIdentifier);
        connection.setConnectionState(ConnectionState.AUTHORIZED);
        connection.setCreationTime(now);
        connection.setLastModifiedTime(now);
        connection.setLastAuthorizedTime(now);
        saveWithSecret(key, connection, secretName, null, region);
        LOG.infov("Created connection: {0} with authorization type {1}", name, authorizationType);
        return connection;
    }

    /** Empty where the service was made without Secrets Manager: its connections name a secret that isn't there. */
    private Optional<ConnectionSecrets> secrets() {
        return connectionSecrets != null && connectionSecrets.isResolvable() ? Optional.of(connectionSecrets.get())
                : Optional.empty();
    }

    /** The ARN of a secret about to be made, without the characters Secrets Manager adds. */
    private String secretArn(String secretName, String region) {
        return regionResolver.buildArn("secretsmanager", region,
                SecretsManagerResourceType.SECRET.resource(secretName));
    }

    /** Asks for the secret {@code secretArn} of a connection, or for null the one {@code secretName} it gets. */
    private void requireSecret(KeyUse keyUse, String secretName, String secretArn, String kmsKeyIdentifier,
                               String region) {
        keyUse.requireSecret(secretName, secretArn, kmsKeyIdentifier, region);
        keyUse.requireNamed(secretArn != null ? secretArn : secretArn(secretName, region), kmsKeyIdentifier);
    }

    /** Gives the secret of {@code connection} what the connection has now, or makes it one, stored with it. */
    private void saveWithSecret(String key, Connection connection, String secretName, String secretArn,
                                String region) {
        if (secretArn != null) {
            secrets().ifPresent(secrets -> secrets.update(secretArn, connection, region));
            connectionStore.put(key, connection);
            return;
        }
        connection.setSecretArn(secrets().map(secrets -> secrets.create(secretName, connection, region))
                .orElseGet(() -> secretArn(secretName, region)));
        try {
            connectionStore.put(key, connection);
        } catch (RuntimeException e) {
            secrets().ifPresent(secrets -> secrets.delete(connection, region));
            throw e;
        }
    }

    @Override
    public String namespace() {
        return "events";
    }

    /** The tags of the exact bus, rule or EventBridge V2 resource ARN, read without changing the stored resource. */
    @Override
    public Map<String, String> storedTags(String resourceArn) {
        if (!AwsArnUtils.isArnFor(resourceArn, "events")) {
            return Map.of();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resourceArn);
        if (!regionResolver.inRegionPartition(arn)) {
            return Map.of();
        }
        if (arn.resource().startsWith(EventBridgeV2ResourceType.EVENT_BUS.prefix()) || arn.resource().startsWith(EventBridgeV2ResourceType.SUBSCRIBER.prefix())
                || arn.resource().startsWith(EventBridgeV2ResourceType.EVENT_SOURCE.prefix())) {
            return v2Service != null && v2Service.isResolvable() && !v2Service.get().isDisabled()
                    ? v2Service.get().storedTags(resourceArn) : Map.of();
        }
        if (!arn.resource().startsWith(EventBridgeResourceType.EVENT_BUS.prefix()) && !arn.resource().startsWith(EventBridgeResourceType.RULE.prefix())) {
            return Map.of();
        }
        return findTagResource(arn.accountId(), arn.region(), arn.resource())
                .filter(target -> resourceArn.equals(target.arn()))
                .map(TagResource::tags).map(LinkedHashMap::new).orElseGet(LinkedHashMap::new);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Of a bus or a rule, read in place in the account and Region the ARN names. The default bus is there in every
     * account and Region, whether or not a request has made Floci store it. Of any other resource it can't tell.
     */
    @Override
    public Optional<Boolean> holds(String resourceArn) {
        if (!AwsArnUtils.isArnFor(resourceArn, "events")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resourceArn);
        String resource = arn.resource();
        if (arn.accountId().isBlank() || arn.region().isBlank() || !regionResolver.inRegionPartition(arn)) {
            return Optional.empty();
        }
        if (EventBridgeResourceType.EVENT_BUS.resource("default").equals(resource)) {
            return Optional.of(true);
        }
        if (resource.startsWith(EventBridgeResourceType.EVENT_BUS.prefix())) {
            String name = resource.substring(EventBridgeResourceType.EVENT_BUS.prefix().length());
            return StoredResourceArns.held(readInAccount(busStore, arn.accountId(), busKey(arn.region(), name)),
                    bus -> resourceArn.equals(bus.getArn()));
        }
        if (resource.startsWith(EventBridgeResourceType.RULE.prefix())) {
            RuleRef ref = parseRuleResource(resource);
            return StoredResourceArns.held(readInAccount(ruleStore, arn.accountId(),
                    ruleKey(arn.region(), ref.busName(), ref.ruleName())), rule -> resourceArn.equals(rule.getArn()));
        }
        return StoredResourceArns.super.holds(resourceArn);
    }

    /**
     * What a resource stored in the account and Region {@code arn} names records in {@code member}, as botocore names
     * it: the account that created a rule, for {@code CreatedBy} of {@code DescribeRule}'s output, and the secret a
     * connection held under that whole ARN keeps its credentials in, for {@code SecretArn} of
     * {@code DescribeConnection}'s. Empty for any other member or an ARN naming neither. A connection the default
     * account saved before stores kept accounts apart is found where it is, as the HTTP call that uses it finds it.
     */
    @Override
    public Optional<String> recorded(String arn, String member) {
        if (!AwsArnUtils.isArnFor(arn, "events")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if ("CreatedBy".equals(member) && parsed.resource().startsWith(EventBridgeResourceType.RULE.prefix())) {
            RuleRef ref = parseRuleResource(parsed.resource());
            return getInAccount(ruleStore, parsed.accountId(), ruleKey(parsed.region(), ref.busName(), ref.ruleName()))
                    .map(EventBridgeService::creatorOf);
        }
        if (!"SecretArn".equals(member)) {
            return Optional.empty();
        }
        return connectionNamedBy(arn, parsed.region(), parsed.accountId())
                .map(Connection::getSecretArn)
                .filter(secret -> !secret.isBlank());
    }

    /** The Region's default event bus, which a request naming no bus acts on. */
    @Override
    public Optional<String> findDefault(String type, String region) {
        return EventBridgeResourceType.EVENT_BUS.stem().equals(type) ? Optional.of(regionResolver.buildArn("events", region, EventBridgeResourceType.EVENT_BUS.resource("default")))
                : Optional.empty();
    }

    /**
     * The ARN of the caller's connection or API destination of the one name in the Region, which follows the name
     * with the id it was minted with, as its handlers look it up.
     */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        if (names.size() != 1) {
            return Optional.empty();
        }
        String name = names.getFirst();
        return switch (ArnResourcePrefix.forStem(
                EventBridgeResourceType.values(), Objects.requireNonNull(type))) {
            case CONNECTION -> ownConnection(connectionKey(region, name)).map(Connection::getConnectionArn);
            case API_DESTINATION -> ownApiDestination(apiDestinationKey(region, name)).map(ApiDestination::getArn);
            case null, default -> Optional.empty();
        };
    }

    public Connection describeConnection(String name, String region) {
        return ownConnection(connectionKey(region, name))
                .orElseThrow(() -> EventBridgeErrors.connectionNotFound("describe", name));
    }

    /** @param keyUse asked for the secret, and the key when the request gives one, before anything changes */
    public Connection updateConnection(String name, String description, String authorizationType,
                                       String authParameters, String invocationConnectivityParameters,
                                       String kmsKeyIdentifier, KeyUse keyUse, String region) {
        return updateConnection(name, description, authorizationType, authParameters,
                invocationConnectivityParameters, kmsKeyIdentifier, keyUse, Set.of(), region);
    }

    /**
     * As {@link #updateConnection(String, String, String, String, String, String, KeyUse, String)}, and the
     * settings named in {@code cleared} ({@code InvocationConnectivityParameters} or
     * {@code KmsKeyIdentifier}) are removed, as a CloudFormation update that drops them does.
     */
    public Connection updateConnection(String name, String description, String authorizationType,
                                       String authParameters, String invocationConnectivityParameters,
                                       String kmsKeyIdentifier, KeyUse keyUse, Set<String> cleared,
                                       String region) {
        validateKeyIdentifier(kmsKeyIdentifier);
        String key = connectionKey(region, name);
        synchronized (connectionLocks.lockFor(key)) {
            return doUpdateConnection(key, name, description, authorizationType, authParameters,
                    invocationConnectivityParameters, kmsKeyIdentifier, keyUse, cleared, region);
        }
    }

    private Connection doUpdateConnection(String key, String name, String description, String authorizationType,
                                          String authParameters, String invocationConnectivityParameters,
                                          String kmsKeyIdentifier, KeyUse keyUse, Set<String> cleared,
                                          String region) {
        // A copy: the stored one stays as it is where its secret can't be written.
        Connection connection = objectMapper.convertValue(ownConnection(key)
                .orElseThrow(() -> EventBridgeErrors.connectionNotFound("update", name)), Connection.class);
        String secretName = ConnectionSecrets.nameOf(name, UUID.randomUUID().toString());
        // One an earlier version of Floci made has no secret yet.
        String secretArn = usableSecret(connection, region);
        requireSecret(keyUse, secretName, secretArn, kmsKeyIdentifier, region);
        if (authorizationType != null) {
            validateAuthorizationType(authorizationType);
            if (!authorizationType.equals(connection.getAuthorizationType()) && authParameters == null) {
                throw new AwsException("ValidationException",
                        "AuthParameters must be provided when changing AuthorizationType.", 400);
            }
            connection.setAuthorizationType(authorizationType);
        }
        if (description != null) {
            // An empty description clears it, as the stack update that sets one does
            connection.setDescription(description.isEmpty() ? null : description);
        }
        if (authParameters != null) {
            connection.setAuthParameters(authParameters);
        }
        if (invocationConnectivityParameters != null) {
            connection.setInvocationConnectivityParameters(invocationConnectivityParameters);
        }
        if (kmsKeyIdentifier != null) {
            connection.setKmsKeyIdentifier(kmsKeyIdentifier);
        }
        if (cleared.contains("InvocationConnectivityParameters")) {
            connection.setInvocationConnectivityParameters(null);
        }
        if (cleared.contains("KmsKeyIdentifier")) {
            connection.setKmsKeyIdentifier(null);
        }
        Instant now = clock.instant();
        connection.setConnectionState(ConnectionState.AUTHORIZED);
        connection.setLastModifiedTime(now);
        connection.setLastAuthorizedTime(now);
        requireWrite(keyUse, kmsKeyIdentifier, connection, secretName, secretArn, region);
        saveWithSecret(key, connection, secretName, secretArn, region);
        return connection;
    }

    /** Asks for the key {@code connection} keeps, where the request names none and has a new value put under it. */
    private void requireWrite(KeyUse keyUse, String requestedKey, Connection connection, String secretName,
                              String secretArn, String region) {
        String kept = connection.getKmsKeyIdentifier();
        if (requestedKey == null && kept != null && !kept.isBlank() && (secretArn == null
                || secrets().map(secrets -> !secrets.holdsValueOf(connection, secretArn, region)).orElse(false))) {
            keyUse.requireWrite(secretArn != null ? secretArn : secretArn(secretName, region), kept);
        }
    }

    /** The ARN of the secret of {@code connection}, null where it needs a new one. */
    private String usableSecret(Connection connection, String region) {
        return secrets().map(secrets -> Optional.ofNullable(secrets.usable(connection, region)))
                .orElseGet(() -> Optional.ofNullable(connection.getSecretArn())).orElse(null);
    }

    /**
     * Puts a connection's mutable settings back to the values {@code previous} carries, exactly:
     * unlike {@link #updateConnection} a null clears the field, and the authorization state and
     * timestamps come back with it, and so do the secret's value and key. The ARN, secret ARN and
     * creation time are the stored connection's own and stay. Used by a failed CloudFormation update
     * to undo an in-place update.
     */
    public Connection restoreConnection(Connection previous, String region) {
        String key = connectionKey(region, previous.getName());
        synchronized (connectionLocks.lockFor(key)) {
            return doRestoreConnection(key, previous, region);
        }
    }

    private Connection doRestoreConnection(String key, Connection previous, String region) {
        Connection connection = objectMapper.convertValue(ownConnection(key)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Connection " + previous.getName() + " does not exist.", 400)), Connection.class);
        connection.setDescription(previous.getDescription());
        connection.setAuthorizationType(previous.getAuthorizationType());
        connection.setAuthParameters(previous.getAuthParameters());
        connection.setInvocationConnectivityParameters(previous.getInvocationConnectivityParameters());
        connection.setKmsKeyIdentifier(previous.getKmsKeyIdentifier());
        connection.setConnectionState(previous.getConnectionState());
        connection.setStateReason(previous.getStateReason());
        connection.setLastModifiedTime(previous.getLastModifiedTime());
        connection.setLastAuthorizedTime(previous.getLastAuthorizedTime());
        saveWithSecret(key, connection, ConnectionSecrets.nameOf(previous.getName(), UUID.randomUUID().toString()),
                usableSecret(connection, region), region);
        LOG.infov("Restored connection: {0}", previous.getName());
        return connection;
    }

    public Connection deleteConnection(String name, String region) {
        String key = connectionKey(region, name);
        synchronized (connectionLocks.lockFor(key)) {
            Connection connection = ownConnection(key)
                    // AWS's delete wording is not recorded (the suite covers describe, update and create), so it keeps
                    // Floci's own.
                    .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                            "Connection " + name + " does not exist.", 400));
            connectionStore.delete(key);
            secrets().ifPresent(secrets -> secrets.delete(connection, region));
            LOG.infov("Deleted connection: {0}", name);
            return connection;
        }
    }

    public List<Connection> listConnections(String namePrefix, ConnectionState state, String region) {
        String prefix = "connection:" + region + ":";
        return connectionStore.scan(k -> {
            if (!k.startsWith(prefix)) return false;
            Connection c = ownConnection(k).orElse(null);
            if (c == null) return false;
            if (namePrefix != null && !namePrefix.isBlank()
                    && !c.getName().startsWith(namePrefix)) {
                return false;
            }
            if (state != null && state != c.getConnectionState()) {
                return false;
            }
            return true;
        });
    }

    public PaginatedResult<Connection> listConnections(String namePrefix, ConnectionState state, Integer limit,
                                                       String nextToken, String region) {
        String effectivePrefix = namePrefix == null || namePrefix.isBlank() ? "" : namePrefix;
        String scope = "events:ListConnections:" + regionResolver.getAccountId() + ":" + region
                + ":" + effectivePrefix + ":" + (state == null ? "" : state.name());
        return paginate(listConnections(namePrefix, state, region), Connection::getName, limit, nextToken, scope);
    }

    private static void validateConnectionName(String name) {
        if (name == null || name.isBlank()) {
            throw new AwsException("ValidationException", "Connection name is required.", 400);
        }
        if (name.length() > 64 || !CONNECTION_NAME_PATTERN.matcher(name).matches()) {
            throw new AwsException("ValidationException",
                    "Connection name must match [\\.\\-_A-Za-z0-9]+ and be at most 64 characters.", 400);
        }
    }

    private static void validateAuthorizationType(String authorizationType) {
        if (authorizationType == null || authorizationType.isBlank()) {
            throw new AwsException("ValidationException", "AuthorizationType is required.", 400);
        }
        switch (authorizationType) {
            case "BASIC", "OAUTH_CLIENT_CREDENTIALS", "API_KEY" -> { }
            default -> throw new AwsException("ValidationException",
                    "AuthorizationType must be one of BASIC, OAUTH_CLIENT_CREDENTIALS, API_KEY.", 400);
        }
    }

    // ──────────────────────────── Api Destinations ────────────────────────────

    private static final Pattern API_DESTINATION_NAME_PATTERN =
            Pattern.compile("[\\.\\-_A-Za-z0-9]+");
    private static final Set<String> ALLOWED_HTTP_METHODS =
            Set.of("GET", "HEAD", "POST", "OPTIONS", "PUT", "DELETE", "PATCH");

    public synchronized ApiDestination createApiDestination(String name, String description, String connectionArn,
                                                            String invocationEndpoint, String httpMethod,
                                                            Integer invocationRateLimitPerSecond, String region) {
        validateApiDestinationName(name);
        if (connectionArn == null || connectionArn.isBlank()) {
            throw new AwsException("ValidationException", "ConnectionArn is required.", 400);
        }
        connectionByArn(connectionArn, region, "create");
        if (invocationEndpoint == null || invocationEndpoint.isBlank()) {
            throw new AwsException("ValidationException", "InvocationEndpoint is required.", 400);
        }
        validateInvocationEndpoint(invocationEndpoint);
        validateHttpMethod(httpMethod);
        if (invocationRateLimitPerSecond != null && invocationRateLimitPerSecond < 1) {
            throw new AwsException("ValidationException",
                    "InvocationRateLimitPerSecond must be at least 1.", 400);
        }

        String key = apiDestinationKey(region, name);
        if (ownApiDestination(key).isPresent()) {
            // AWS's wording for this duplicate is not recorded, so it keeps Floci's own.
            throw new AwsException("ResourceAlreadyExistsException",
                    "ApiDestination " + name + " already exists.", 400);
        }

        String destinationId = UUID.randomUUID().toString();
        Instant now = clock.instant();
        ApiDestination destination = new ApiDestination();
        destination.setName(name);
        destination.setArn(regionResolver.buildArn("events", region,
                EventBridgeResourceType.API_DESTINATION.prefix() + name + "/" + destinationId));
        destination.setDescription(description);
        destination.setConnectionArn(connectionArn);
        destination.setInvocationEndpoint(invocationEndpoint);
        destination.setHttpMethod(httpMethod);
        destination.setInvocationRateLimitPerSecond(invocationRateLimitPerSecond);
        destination.setApiDestinationState(ApiDestinationState.ACTIVE);
        destination.setCreationTime(now);
        destination.setLastModifiedTime(now);

        apiDestinationStore.put(key, destination);
        LOG.infov("Created API Destination: {0} with endpoint {1}", name, invocationEndpoint);
        return destination;
    }

    public ApiDestination describeApiDestination(String name, String region) {
        return ownApiDestination(apiDestinationKey(region, name))
                .orElseThrow(() -> EventBridgeErrors.apiDestinationNotFound("describe", name));
    }

    public synchronized ApiDestination updateApiDestination(String name, String description, String connectionArn,
                                                            String invocationEndpoint, String httpMethod,
                                                            Integer invocationRateLimitPerSecond, String region) {
        String key = apiDestinationKey(region, name);
        ApiDestination destination = ownApiDestination(key)
                .orElseThrow(() -> EventBridgeErrors.apiDestinationNotFound("update", name));

        // Validate everything before assigning: the in-memory store returns the same instance, so a rejected update must not leave partial changes
        if (connectionArn != null) {
            connectionByArn(connectionArn, region, "update");
        }
        if (invocationEndpoint != null) {
            validateInvocationEndpoint(invocationEndpoint);
        }
        if (httpMethod != null) {
            validateHttpMethod(httpMethod);
        }
        if (invocationRateLimitPerSecond != null && invocationRateLimitPerSecond < 1) {
            throw new AwsException("ValidationException",
                    "InvocationRateLimitPerSecond must be at least 1.", 400);
        }

        if (connectionArn != null) {
            destination.setConnectionArn(connectionArn);
        }
        if (description != null) {
            destination.setDescription(description);
        }
        if (invocationEndpoint != null) {
            destination.setInvocationEndpoint(invocationEndpoint);
        }
        if (httpMethod != null) {
            destination.setHttpMethod(httpMethod);
        }
        if (invocationRateLimitPerSecond != null) {
            destination.setInvocationRateLimitPerSecond(invocationRateLimitPerSecond);
        }
        Instant now = clock.instant();
        destination.setLastModifiedTime(now);
        apiDestinationStore.put(key, destination);
        LOG.infov("Updated API Destination: {0}", name);
        return destination;
    }

    // Puts back a prior configuration verbatim, including unset fields that updateApiDestination cannot clear
    public synchronized ApiDestination restoreApiDestination(String name, String description, String connectionArn,
                                                             String invocationEndpoint, String httpMethod,
                                                             Integer invocationRateLimitPerSecond, String region) {
        String key = apiDestinationKey(region, name);
        ApiDestination destination = ownApiDestination(key)
                .orElseThrow(() -> EventBridgeErrors.apiDestinationNotFound("update", name));
        destination.setDescription(description);
        destination.setConnectionArn(connectionArn);
        destination.setInvocationEndpoint(invocationEndpoint);
        destination.setHttpMethod(httpMethod);
        destination.setInvocationRateLimitPerSecond(invocationRateLimitPerSecond);
        destination.setLastModifiedTime(clock.instant());
        apiDestinationStore.put(key, destination);
        LOG.infov("Restored API Destination: {0}", name);
        return destination;
    }

    public synchronized ApiDestination deleteApiDestination(String name, String region) {
        String key = apiDestinationKey(region, name);
        ApiDestination destination = ownApiDestination(key)
                // AWS's delete wording is not recorded (the suite covers describe, update and create), so it keeps Floci's own.
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "ApiDestination " + name + " does not exist.", 400));
        apiDestinationStore.delete(key);
        LOG.infov("Deleted API Destination: {0}", name);
        return destination;
    }

    public List<ApiDestination> listApiDestinations(String namePrefix, String connectionArn, String region) {
        String prefix = "api-destination:" + region + ":";
        List<ApiDestination> destinations = new ArrayList<>(apiDestinationStore.scan(k -> {
            if (!k.startsWith(prefix)) {
                return false;
            }
            ApiDestination dest = ownApiDestination(k).orElse(null);
            if (dest == null) {
                return false;
            }
            if (namePrefix != null && !namePrefix.isBlank()
                    && !dest.getName().startsWith(namePrefix)) {
                return false;
            }
            if (connectionArn != null && !connectionArn.isBlank()
                    && !connectionArn.equals(dest.getConnectionArn())) {
                return false;
            }
            return true;
        }));
        destinations.sort(Comparator.comparing(ApiDestination::getName));
        return destinations;
    }

    public Optional<Connection> connection(String connectionArn, String region) {
        return connectionNamedBy(connectionArn, region, null);
    }

    public Connection findConnectionByArn(String connectionArn, String region) {
        return connectionByArn(connectionArn, region, null);
    }

    /**
     * The connection {@code connectionArn} names, looked up by its name in the ARN's Region ({@code region} when the ARN
     * names none) and held under that whole ARN: the ARN carries a generated id, so one for a connection deleted and
     * recreated under the same name does not match. {@code accountId} reads it in that account, in place, also finding
     * one the default account saved before stores kept accounts apart; null reads it in the request's account, moving
     * such a legacy connection into that account only when it is the account the ARN names. A connection belongs to
     * the account its ARN names, so a request of another account finds none, which keeps this lookup and the one in
     * the ARN's account, which an HTTP task's secret permissions read, in agreement.
     */
    private Optional<Connection> connectionNamedBy(String connectionArn, String region, String accountId) {
        if (!AwsArnUtils.isArn(connectionArn)) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(connectionArn);
        if (!parsed.resource().startsWith(EventBridgeResourceType.CONNECTION.prefix())) {
            return Optional.empty();
        }
        String reader = accountId == null ? regionResolver.getAccountId() : accountId;
        if (!reader.equals(parsed.accountId())) {
            return Optional.empty();
        }
        String remainder = parsed.resource().substring(EventBridgeResourceType.CONNECTION.prefix().length());
        int slash = remainder.indexOf('/');
        String name = slash > 0 ? remainder.substring(0, slash) : remainder;
        String key = connectionKey(parsed.region().isEmpty() ? region : parsed.region(), name);
        Optional<Connection> stored;
        if (accountId != null) {
            stored = readInAccount(connectionStore, accountId, key);
        } else if (connectionStore instanceof AccountAwareStorageBackend<Connection> accounts) {
            stored = accounts.getForAccountMigratingLegacy(reader, key,
                    legacy -> connectionArn.equals(legacy.getConnectionArn()));
        } else {
            stored = connectionStore.get(key);
        }
        return stored.filter(connection -> connectionArn.equals(connection.getConnectionArn()));
    }

    /** {@code verb} names the failing api-destination call in the not-found message, as AWS words it; null keeps the plain wording for internal callers. */
    private Connection connectionByArn(String connectionArn, String region, String verb) {
        if (connectionArn == null || connectionArn.isBlank()) {
            throw new AwsException("ResourceNotFoundException", "Connection ARN is required.", 400);
        }
        Optional<Connection> named = connectionNamedBy(connectionArn, region, null);
        if (named.isPresent()) {
            return named.get();
        }
        if (AwsArnUtils.isArn(connectionArn)
                && !regionResolver.getAccountId().equals(AwsArnUtils.parse(connectionArn).accountId())) {
            throw verb == null
                    ? EventBridgeErrors.plainConnectionNotFound(connectionArn)
                    : EventBridgeErrors.apiDestinationConnectionNotFound(verb, connectionArn);
        }
        return connectionStore.scan(k -> {
            Connection c = ownConnection(k).orElse(null);
            return c != null && connectionArn.equals(c.getConnectionArn());
        }).stream().findFirst().orElseThrow(() -> verb == null
                ? EventBridgeErrors.plainConnectionNotFound(connectionArn)
                : EventBridgeErrors.apiDestinationConnectionNotFound(verb, connectionArn));
    }

    public ApiDestination findApiDestinationByArn(String arn, String region) {
        if (arn == null || arn.isBlank()) {
            return null;
        }
        if (AwsArnUtils.isArn(arn)) {
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            String resource = parsed.resource();
            if (resource.startsWith(EventBridgeResourceType.API_DESTINATION.prefix())) {
                String remainder = resource.substring(EventBridgeResourceType.API_DESTINATION.prefix().length());
                int slash = remainder.indexOf('/');
                String name = slash > 0 ? remainder.substring(0, slash) : remainder;
                String destRegion = parsed.region().isEmpty() ? region : parsed.region();
                Optional<ApiDestination> opt = ownApiDestination(apiDestinationKey(destRegion, name));
                // Same as connections: an ARN for a destination deleted and recreated under the same name is stale
                if (opt.isPresent() && arn.equals(opt.get().getArn())) {
                    return opt.get();
                }
            }
        }
        return apiDestinationStore.scan(k -> {
            ApiDestination d = ownApiDestination(k).orElse(null);
            return d != null && arn.equals(d.getArn());
        }).stream().findFirst().orElse(null);
    }

    /**
     * The connection under {@code key} in the request's account. One the default account saved before stores kept
     * accounts apart sits under the bare key; it moves into the request's account only when its ARN names that
     * account, so a call of another account naming it neither finds nor takes it.
     */
    private Optional<Connection> ownConnection(String key) {
        return readOwned(connectionStore, key, Connection::getConnectionArn);
    }

    /** As {@link #ownConnection(String)}, for an API destination. */
    private Optional<ApiDestination> ownApiDestination(String key) {
        return readOwned(apiDestinationStore, key, ApiDestination::getArn);
    }

    private <V> Optional<V> readOwned(StorageBackend<String, V> store, String key, Function<V, String> arnOf) {
        if (store instanceof AccountAwareStorageBackend<V> accounts) {
            String account = regionResolver.getAccountId();
            return accounts.getForAccountMigratingLegacy(account, key, legacy -> {
                String arn = arnOf.apply(legacy);
                return AwsArnUtils.isArn(arn) && account.equals(AwsArnUtils.parse(arn).accountId());
            });
        }
        return store.get(key);
    }

    private static String apiDestinationKey(String region, String name) {
        return "api-destination:" + region + ":" + name;
    }

    private static void validateApiDestinationName(String name) {
        if (name == null || name.isBlank()) {
            throw new AwsException("ValidationException", "Name is required.", 400);
        }
        if (name.length() > 64 || !API_DESTINATION_NAME_PATTERN.matcher(name).matches()) {
            throw new AwsException("ValidationException",
                    "Name must match [\\.\\-_A-Za-z0-9]+ and be at most 64 characters.", 400);
        }
    }

    private static void validateInvocationEndpoint(String invocationEndpoint) {
        URI uri;
        try {
            uri = new URI(invocationEndpoint);
        } catch (URISyntaxException e) {
            throw new AwsException("ValidationException", "InvocationEndpoint is not a valid URL.", 400);
        }
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw new AwsException("ValidationException",
                    "InvocationEndpoint must be an HTTP or HTTPS URL.", 400);
        }
        // getHost() is null for a missing host (https://:8080), and for a '*' in the host, which AWS only allows in the path
        if (uri.getHost() == null) {
            throw new AwsException("ValidationException",
                    "InvocationEndpoint must include a valid host, and a '*' wildcard is only allowed in the path.", 400);
        }
    }

    private static void validateHttpMethod(String httpMethod) {
        if (httpMethod == null || httpMethod.isBlank()) {
            throw new AwsException("ValidationException", "HttpMethod is required.", 400);
        }
        if (!ALLOWED_HTTP_METHODS.contains(httpMethod)) {
            throw new AwsException("ValidationException",
                    "HttpMethod must be one of GET, HEAD, POST, OPTIONS, PUT, DELETE, PATCH.", 400);
        }
    }

    private void captureToArchives(Map<String, Object> entry, String busStoreKey,
                                   String eventId, String region, String accountId) {
        // The rule AWS manages for an archive leaves out what a replay sends, or each replay would add to the archive.
        if (entry.get(OTHER_FIELDS) instanceof ObjectNode fields && fields.has(REPLAY_NAME)) {
            return;
        }
        EventBus bus = getInAccount(busStore, accountId, busStoreKey).orElse(null);
        if (bus == null) {
            return;
        }
        String busArn = bus.getArn();
        String archivePrefix = ARCHIVE_KEY_PREFIX + region + ":";
        List<Archive> candidates = scanInAccount(archiveStore, accountId, k -> k.startsWith(archivePrefix));
        for (Archive candidate : candidates) {
            if (!isEnabledForBus(candidate, busArn)) {
                continue;
            }
            String key = archiveKey(region, candidate.getArchiveName());
            synchronized (archiveLock(accountId, key)) {
                Archive archive = getInAccount(archiveStore, accountId, key).orElse(null);
                if (archive == null || !isEnabledForBus(archive, busArn)
                        || !matchesPattern(entry, archive.getEventPattern())) {
                    continue;
                }
                String evKey = archivedEventKey(region, archive.getArchiveName());
                List<ArchivedEvent> stored = new ArrayList<>(
                        getInAccount(archivedEventStore, accountId, evKey).orElse(new ArrayList<>()));
                ArchivedEvent ae = new ArchivedEvent(
                        eventId,
                        clock.instant(),
                        (String) entry.get("Source"),
                        (String) entry.get("DetailType"),
                        (String) entry.get("Detail"),
                        busArn
                );
                if (entry.get("Time") instanceof Instant time) {
                    ae.setEnvelopeTime(time);
                }
                if (entry.get("Resources") instanceof ArrayNode resources) {
                    ae.setResources(resources.valueStream().map(JsonNodes::asText).toList());
                }
                stored.add(ae);
                putInAccount(archivedEventStore, accountId, evKey, stored);
                archive.setEventCount(archive.getEventCount() + 1);
                putInAccount(archiveStore, accountId, key, archive);
            }
        }
    }

    private static boolean isEnabledForBus(Archive archive, String busArn) {
        return archive.getState() == ArchiveState.ENABLED && busArn.equals(archive.getEventSourceArn());
    }

    private Object archiveLock(String accountId, String key) {
        if (archiveStore instanceof AccountAwareStorageBackend<?> accounts) {
            String owner = accountId != null ? accountId : accounts.accountId();
            return archiveLocks.lockFor(AccountAwareStorageBackend.rawKey(owner, key));
        }
        return archiveLocks.lockFor(key);
    }

    // ──────────────────────────── Replays ────────────────────────────

    public Replay startReplay(String replayName, String description, String eventSourceArn,
                              Instant eventStartTime, Instant eventEndTime,
                              String destinationArn, String region) {
        return startReplay(replayName, description, eventSourceArn, eventStartTime, eventEndTime, destinationArn,
                List.of(), region);
    }

    /** @param filterArns the rules of the event bus the events go to; empty for all of them */
    public Replay startReplay(String replayName, String description, String eventSourceArn,
                              Instant eventStartTime, Instant eventEndTime,
                              String destinationArn, List<String> filterArns, String region) {
        if (replayName == null || replayName.isBlank()) {
            throw new AwsException("ValidationException", "ReplayName is required.", 400);
        }
        String key = replayKey(region, replayName);
        if (replayStore.get(key).isPresent()) {
            throw EventBridgeErrors.replayAlreadyExists(replayName);
        }

        String archiveName = archiveNameFromArn(eventSourceArn);
        String accountId = regionResolver.getAccountId();
        requireReplayBus(destinationArn, region, accountId);
        Archive archive = archiveStore.get(archiveKey(region, archiveName))
                .filter(stored -> accountId.equals(AwsArnUtils.accountOrDefault(eventSourceArn, accountId))
                        && region.equals(AwsArnUtils.regionOrDefault(eventSourceArn, region)))
                .orElseThrow(() -> EventBridgeErrors.replaySourceArchiveNotFound(archiveName));
        requireArchivedBus(destinationArn, archive, region, accountId);
        if (eventStartTime != null && eventEndTime != null && !eventStartTime.isBefore(eventEndTime)) {
            throw EventBridgeErrors.validation("Parameter EventEndTime is not valid. Reason: EventStartTime must be "
                    + "before EventEndTime.");
        }
        filterArns.forEach(arn -> requireReplayRule(arn, archive.getEventSourceArn(), region));

        List<ArchivedEvent> events = archivedEventStore
                .get(archivedEventKey(region, archiveName))
                .orElse(List.of());

        Replay replay = new Replay();
        replay.setReplayName(replayName);
        replay.setReplayArn(regionResolver.buildArn("events", region, EventBridgeResourceType.REPLAY.resource(replayName)));
        replay.setDescription(description);
        replay.setEventSourceArn(eventSourceArn);
        replay.setDestinationArn(destinationArn);
        replay.setFilterArns(filterArns.isEmpty() ? null : List.copyOf(filterArns));
        replay.setEventStartTime(eventStartTime);
        replay.setEventEndTime(eventEndTime);
        replay.setState(ReplayState.STARTING);
        replay.setReplayStartTime(clock.instant());
        replay.setAccountId(accountId);
        replayStore.put(key, replay);

        replayDispatcher.dispatch(
                replay,
                events,
                entries -> putEvents(entries, region, accountId),
                (name, state) -> updateReplayStateForAccount(accountId, name, state, region),
                time -> updateReplayLastReplayedForAccount(accountId, replayName, time, region)
        );

        LOG.infov("Started replay: {0} from archive {1}", replayName, archiveName);
        return replay;
    }

    /** Checked before the archive, as AWS does. A bus elsewhere is left to {@link #requireArchivedBus}. */
    private void requireReplayBus(String destinationArn, String region, String accountId) {
        if (!isBusArn(destinationArn)) {
            throw EventBridgeErrors.replayDestinationNotAllowed("Must contain an event bus ARN.");
        }
        AwsArnUtils.Arn bus = parseBusArn(destinationArn);
        if (region.equals(bus.region()) && accountId.equals(bus.accountId())) {
            ensureBusExists(resolvedBusName(destinationArn), region);
        }
    }

    /** Refuses a {@code FilterArns} entry that is no rule a caller made on the event bus {@code busArn}. */
    private void requireReplayRule(String ruleArn, String busArn, String region) {
        if (!AwsArnUtils.isArnFor(ruleArn, "events", EventBridgeResourceType.RULE.stem())) {
            throw EventBridgeErrors.replayFilterNotAllowed("Must contain rules ARNs.");
        }
        RuleRef named = parseRuleResource(AwsArnUtils.parse(ruleArn).resource());
        String bus = resolvedBusName(busArn);
        if (!ruleArn.equals(buildRuleArn(region, bus, named.ruleName()))) {
            throw EventBridgeErrors.replayFilterNotAllowed("Rule must be on the destination event bus.");
        }
        Optional<Rule> rule = ruleOfBus(ruleKey(region, bus, named.ruleName()), bus);
        if (named.ruleName().startsWith(ARCHIVE_RULE) || rule.filter(r -> r.getManagedBy() != null).isPresent()) {
            throw EventBridgeErrors.replayFilterNotAllowed("Must not be service rule.");
        }
        if (rule.isEmpty()) {
            throw EventBridgeErrors.ruleNotFound(named.ruleName(), bus);
        }
    }

    /**
     * The EventBridge API reference on {@code ReplayDestination}: "You can replay events only to the event bus
     * specified to create the archive", so another bus is refused, one of another account or Region too.
     */
    private void requireArchivedBus(String destinationArn, Archive archive, String region, String accountId) {
        eventBusArn(destinationArn, regionResolver.partitionForRegion(region), region, accountId)
                .filter(archive.getEventSourceArn()::equals)
                .orElseThrow(() -> EventBridgeErrors.replayDestinationNotAllowed(
                        "Cross event bus replay is not permitted."));
    }

    public Replay describeReplay(String replayName, String region) {
        return replayStore.get(replayKey(region, replayName))
                .orElseThrow(() -> EventBridgeErrors.replayNotFound(replayName));
    }

    public Replay cancelReplay(String replayName, String region) {
        String key = replayKey(region, replayName);
        synchronized (replayLock) {
            Replay replay = describeReplay(replayName, region);
            if (replay.getState() != ReplayState.RUNNING && replay.getState() != ReplayState.STARTING) {
                throw EventBridgeErrors.replayNotCancellable(replayName);
            }
            if (!replayDispatcher.requestCancel(replay.getReplayArn())) {
                return replay;
            }
            Replay cancelling = copy(replay);
            cancelling.setState(ReplayState.CANCELLING);
            cancelling.setStateReason("Cancellation requested.");
            replayStore.put(key, cancelling);
            return cancelling;
        }
    }

    public List<Replay> listReplays(String namePrefix, String eventSourceArn,
                                    ReplayState state, String region) {
        String prefix = "replay:" + region + ":";
        return replayStore.scan(k -> {
            if (!k.startsWith(prefix)) return false;
            Replay r = replayStore.get(k).orElse(null);
            if (r == null) return false;
            if (namePrefix != null && !namePrefix.isBlank()
                    && !r.getReplayName().startsWith(namePrefix)) {
                return false;
            }
            if (eventSourceArn != null && !eventSourceArn.isBlank()
                    && !eventSourceArn.equals(r.getEventSourceArn())) {
                return false;
            }
            if (state != null && state != r.getState()) {
                return false;
            }
            return true;
        });
    }

    public PaginatedResult<Replay> listReplays(String namePrefix, String eventSourceArn, ReplayState state,
                                               Integer limit, String nextToken, String region) {
        String scope = filteredListScope("ListReplays", region, namePrefix, eventSourceArn, state);
        List<Replay> sorted = listReplays(namePrefix, eventSourceArn, state, region).stream()
                .sorted(Comparator.comparing(Replay::getReplayName)).toList();
        return paginate(sorted, Replay::getReplayName, limit, nextToken, scope);
    }

    void updateReplayState(String replayName, ReplayState state, String region) {
        updateReplayStateForAccount(null, replayName, state, region);
    }

    private void updateReplayStateForAccount(String accountId, String replayName,
                                             ReplayState state, String region) {
        changeReplay(accountId, replayName, region, replay -> {
            replay.setState(state);
            if (state == ReplayState.COMPLETED || state == ReplayState.CANCELLED
                    || state == ReplayState.FAILED) {
                replay.setReplayEndTime(clock.instant());
            }
        });
        LOG.debugv("Replay {0} transitioned to {1}", replayName, state);
    }

    void updateReplayLastReplayed(String replayName, Instant eventTime, String region) {
        updateReplayLastReplayedForAccount(null, replayName, eventTime, region);
    }

    private void updateReplayLastReplayedForAccount(String accountId, String replayName,
                                                    Instant eventTime, String region) {
        changeReplay(accountId, replayName, region, replay -> replay.setEventLastReplayedTime(eventTime));
    }

    /**
     * Stores a changed copy of the replay. A replay is handed out as it is stored, so one that a response is written
     * from never shows an end state without its end time. Under the lock a cancel takes, which could otherwise put
     * CANCELLING over the state the replay has just ended in.
     */
    private void changeReplay(String accountId, String replayName, String region, Consumer<Replay> change) {
        String key = replayKey(region, replayName);
        synchronized (replayLock) {
            getInAccount(replayStore, accountId, key).ifPresent(replay -> {
                Replay changed = copy(replay);
                change.accept(changed);
                putInAccount(replayStore, accountId, key, changed);
            });
        }
    }

    private Replay copy(Replay replay) {
        return objectMapper.convertValue(replay, Replay.class);
    }

    // ──────────────────────────── Storage key helpers ────────────────────────────

    private static String archiveKey(String region, String archiveName) {
        return ARCHIVE_KEY_PREFIX + region + ":" + archiveName;
    }

    private static String archivedEventKey(String region, String archiveName) {
        return ARCHIVED_EVENTS_KEY_PREFIX + region + ":" + archiveName;
    }

    private static String replayKey(String region, String replayName) {
        return "replay:" + region + ":" + replayName;
    }

    private static String connectionKey(String region, String connectionName) {
        return "connection:" + region + ":" + connectionName;
    }

    private static String archiveNameFromArn(String arn) {
        if (arn == null) {
            return null;
        }
        return AwsArnUtils.resourceIfArnFor(arn, "events")
                .filter(resource -> resource.startsWith(EventBridgeResourceType.ARCHIVE.prefix()))
                .map(resource -> resource.substring(EventBridgeResourceType.ARCHIVE.prefix().length()))
                .orElse(arn);
    }

    private void startSchedulerIfNeeded(Rule rule) {
        if (ruleScheduler != null
                && rule.getState() == RuleState.ENABLED
                && rule.getScheduleExpression() != null
                && !rule.getScheduleExpression().isBlank()) {
            String region = rule.getRegion() != null ? rule.getRegion() : regionResolver.getDefaultRegion();
            String key = ruleKey(region, rule.getEventBusName(), rule.getName());
            String accountId = rule.getAccountId();
            ruleScheduler.startScheduler(
                rule.getArn(),
                rule.getScheduleExpression(),
                () -> {
                    Rule r = getInAccount(ruleStore, accountId, key).orElse(null);
                    List<Target> t = getInAccount(targetStore, accountId, key).orElse(List.of());
                    return new RuleScheduler.ScheduleData(r, t);
                }
            );
        }
    }

    // ─── Resource Explorer 2 ───────────────────────────────────────────────────

    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (EventBus bus : busStore.scan(k -> true)) {
            addExplorerResource(resources, bus.getArn(), "events:event-bus",
                    bus.getCreatedTime(), bus.getTags());
        }
        for (Rule rule : ruleStore.scan(k -> true)) {
            addExplorerResource(resources, rule.getArn(), "events:rule",
                    rule.getCreatedAt(), rule.getTags());
        }
        return resources;
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(
                new SupportedResourceType("events:event-bus", "events", true),
                new SupportedResourceType("events:rule", "events", true));
    }

    private void addExplorerResource(List<ExplorerResource> out, String arn, String resourceType,
                                     Instant createdAt, Map<String, String> tags) {
        if (arn == null) {
            return;
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        out.add(new ExplorerResource(arn, resourceType, "events",
                parsed.region(), parsed.accountId(),
                createdAt != null ? createdAt : clock.instant(),
                tags != null ? tags : Map.of()));
    }
}
