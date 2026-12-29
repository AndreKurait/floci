package io.floci.aws.services.amazonmq;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.common.StripedLocks;
import io.floci.aws.core.common.concurrent.ResetGate;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.amazonmq.model.MqConfiguration;
import io.floci.aws.services.amazonmq.model.MqConfiguration.Revision;
import io.floci.aws.services.amazonmq.model.MqEngine;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/** Amazon MQ's broker configurations: their revisions, their tags and the brokers holding them. */
@ApplicationScoped
public class AmazonMqConfigurationService implements ResourceProvider, Resettable {

    private static final String CONFIGURATION_ID = "configuration-id";
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9._~-]{1,150}");
    private static final String DEFAULT_STRATEGY = "simple";
    private static final List<String> STRATEGIES = List.of(DEFAULT_STRATEGY, "ldap", "config_managed");
    private static final int MIN_PAGE_SIZE = 5;
    private static final int MAX_PAGE_SIZE = 100;
    private static final int DEFAULT_PAGE_SIZE = 20;
    /** The revisions a configuration can have, a quota of the developer guide. */
    private static final int MAX_REVISIONS = 300;
    private static final String EMPTY_BROKER = "<broker xmlns=\"http://activemq.apache.org/schema/core\"/>";
    /** What the first revision of a RabbitMQ configuration holds, as recorded with AWS. */
    private static final String RABBITMQ_DEFAULTS = """
            # Management header is set to true to enable Content-Type-Options, Frame-Options, and HSTS headers by default
            secure.management.http.headers.enabled = true
            # Default RabbitMQ delivery acknowledgement timeout is 30 minutes
            consumer_timeout = 1800000
            """;

    private final AmazonMqConfigurationStore storage;
    private final RegionResolver regionResolver;
    private final Clock clock;
    private final Supplier<String> ids;
    private final StripedLocks locks = new StripedLocks(64);
    private final SignedMarkers markers = new SignedMarkers();
    /** How many brokers being created hold each configuration, by account and key, until they are stored themselves. */
    private final Map<String, Integer> reserved = new ConcurrentHashMap<>();
    /** What stores a configuration is inside, so that one a reset overtakes is not there after it. */
    private final ResetGate gate = new ResetGate("Amazon MQ configuration");

    @Inject
    public AmazonMqConfigurationService(StorageFactory storageFactory, RegionResolver regionResolver, Clock clock) {
        this(new AmazonMqConfigurationStore(storageFactory), regionResolver, clock, () -> "c-" + UUID.randomUUID());
    }

    AmazonMqConfigurationService(AmazonMqConfigurationStore storage, RegionResolver regionResolver, Clock clock,
                                 Supplier<String> ids) {
        this.storage = storage;
        this.regionResolver = regionResolver;
        this.clock = clock;
        this.ids = ids;
    }

    /** What {@code UpdateConfiguration} stored, and what it took out of the data. */
    public record Update(MqConfiguration configuration, List<ActiveMqConfigurationXml.Warning> warnings) {
    }

    /** A configuration and revision a broker being created takes, kept from being deleted until it is closed. */
    public interface Reservation extends AutoCloseable {

        /** The configuration as the broker reports it: its id and revision. */
        Map<String, Object> reference();

        @Override
        void close();
    }

    /** As {@code CreateConfiguration}; {@code authorizeTags} refuses the tags, if any, of the ARN it is given. */
    public MqConfiguration create(String name, String engineType, String engineVersion, String authenticationStrategy,
                                  Map<String, String> tags, Consumer<String> authorizeTags) {
        return stored(() -> make(name, engineType, engineVersion, authenticationStrategy, tags, authorizeTags));
    }

    private MqConfiguration make(String name, String engineType, String engineVersion, String authenticationStrategy,
                                 Map<String, String> tags, Consumer<String> authorizeTags) {
        if (name == null || !NAME.matcher(name).matches()) {
            throw AmazonMqErrors.badRequest("Make sure your Configuration name only contains valid characters.",
                    "name");
        }
        MqEngine engine = Arrays.stream(MqEngine.values())
                .filter(candidate -> candidate.name().equalsIgnoreCase(engineType))
                .findFirst()
                .orElseThrow(() -> AmazonMqErrors.badRequest("Broker engine type [" + engineType
                        + "] is invalid. Valid values are: " + Arrays.toString(MqEngine.values()), "engineType"));
        List<String> versions = ConfigurationRules.versionsOf(engine);
        String version = engineVersion == null ? versions.getFirst() : engineVersion;
        if (!versions.contains(version)) {
            throw AmazonMqErrors.badRequest("Broker engine version [" + version
                    + "] is invalid for broker engine type ["
                    + engine + "]. Valid values: " + versions + ".", "engineVersion");
        }
        String strategy = authenticationStrategy == null
                ? DEFAULT_STRATEGY : authenticationStrategy.toLowerCase(Locale.ROOT);
        if (!STRATEGIES.contains(strategy)) {
            throw AmazonMqErrors.badRequest("Authentication strategy [" + authenticationStrategy
                    + "] is invalid. Valid values: " + STRATEGIES, "authenticationStrategy");
        }
        String id = ids.get();
        String region = regionResolver.getRegion();
        Instant now = clock.instant();
        MqConfiguration configuration = new MqConfiguration(id,
                arn(regionResolver.getPartition(), region, regionResolver.getAccountId(), id), name, engine, version,
                strategy, now, new LinkedHashMap<>(tags), List.of(firstRevision(name, engine, version, now)), false);
        if (!tags.isEmpty()) {
            authorizeTags.accept(configuration.arn());
        }
        storage.put(key(region, id), configuration);
        return configuration;
    }

    /** What Amazon MQ puts in a configuration it makes. */
    static Revision firstRevision(String name, MqEngine engine, String version, Instant created) {
        return new Revision(1, created, "Auto-generated default for " + name + " on " + engine.displayName()
                + " " + version, encoded(engine == MqEngine.ACTIVEMQ
                ? ActiveMqConfigurationXml.sanitize(EMPTY_BROKER).xml() : RABBITMQ_DEFAULTS));
    }

    static String arn(String partition, String region, String accountId, String id) {
        return new AwsArnUtils.Arn(partition, "mq", region, accountId,
                AmazonMqResourceType.CONFIGURATION.resource(id)).toString();
    }

    public MqConfiguration describe(String id) {
        return find(id).orElseThrow(
                () -> AmazonMqErrors.notFound(cannotBeFoundMessage(id), CONFIGURATION_ID));
    }

    public PaginatedResult<MqConfiguration> list(int maxResults, String nextToken) {
        String prefix = regionResolver.getRegion() + AmazonMqConfigurationStore.KEY_SEPARATOR;
        List<MqConfiguration> configurations = storage.list(regionResolver.getRegion()).stream()
                .filter(configuration -> !configuration.deleted())
                .toList();
        return Pagination.slice(configurations,
                configuration -> "%020d".formatted(configuration.created().toEpochMilli()) + configuration.id(),
                maxResults, nextToken, markers, regionResolver.getAccountId() + ":" + prefix,
                AmazonMqConfigurationService::invalidToken);
    }

    public PaginatedResult<Revision> listRevisions(String id, int maxResults, String nextToken) {
        MqConfiguration configuration = describe(id);
        return Pagination.slice(configuration.revisions(), revision -> "%010d".formatted(revision.revision()),
                maxResults, nextToken, markers, configuration.arn(), AmazonMqConfigurationService::invalidToken);
    }

    /** The page size a list request asks for, within the bounds Amazon MQ holds it to. */
    static int pageSize(Integer maxResults) {
        if (maxResults != null && (maxResults < MIN_PAGE_SIZE || maxResults > MAX_PAGE_SIZE)) {
            throw AmazonMqErrors.badRequest("Max results value [" + maxResults + "] must be between [" + MIN_PAGE_SIZE
                    + "] and [" + MAX_PAGE_SIZE + "].", "maxResults");
        }
        return maxResults == null ? DEFAULT_PAGE_SIZE : maxResults;
    }

    public Revision describeRevision(String id, String revision) {
        return find(describe(id), revision,
                message -> AmazonMqErrors.notFound(message, "configuration-revision"));
    }

    private static Revision find(MqConfiguration configuration, String number,
                                 Function<String, AwsException> refusal) {
        return configuration.revisions().stream()
                .filter(revision -> String.valueOf(revision.revision()).equals(number))
                .findFirst()
                .orElseThrow(() -> refusal.apply("Revision [" + number + "] of configuration [" + configuration.id()
                        + "] can't be found. Make sure it exists."));
    }

    /** Adds a revision holding {@code data}, the Base64 of the engine's own format. */
    public Update update(String id, String data, String description) {
        return stored(() -> revise(id, data, description));
    }

    private Update revise(String id, String data, String description) {
        String key = key(regionResolver.getRegion(), id);
        synchronized (lock(key)) {
            MqConfiguration configuration = storage.get(key).orElseThrow(() -> AmazonMqErrors.notFound(
                    "Configuration ID [" + id + "] could not be found. Check the ID and try again.", CONFIGURATION_ID));
            if (configuration.deleted()) {
                throw AmazonMqErrors.conflict("Concurrent update to Configuration [" + id
                        + "]. Retry to create a new revision.", CONFIGURATION_ID);
            }
            Accepted accepted = accepted(configuration.engine(), data);
            int next = configuration.latest().revision() + 1;
            if (next > MAX_REVISIONS) {
                throw AmazonMqErrors.badRequest("Configuration ID [" + id + "] already has " + MAX_REVISIONS
                        + " revisions, the most a configuration can have.", CONFIGURATION_ID);
            }
            MqConfiguration updated = configuration.withRevision(
                    new Revision(next, clock.instant(), description, accepted.data()));
            storage.put(key, updated);
            return new Update(updated, accepted.warnings());
        }
    }

    /** Whether the latest revision is what {@link #update} would add; a null description stands for any. */
    public boolean holds(String id, String data, String description) {
        MqConfiguration configuration = describe(id);
        Revision latest = configuration.latest();
        return accepted(configuration.engine(), data).data().equals(latest.data())
                && (description == null || description.equals(latest.description()));
    }

    /** What a revision keeps of the data of a request, and what was taken out of it. */
    private record Accepted(String data, List<ActiveMqConfigurationXml.Warning> warnings) {
    }

    private static Accepted accepted(MqEngine engine, String data) {
        String text = decoded(data);
        if (engine == MqEngine.ACTIVEMQ) {
            ActiveMqConfigurationXml.Sanitized sanitized = ActiveMqConfigurationXml.sanitize(text);
            return new Accepted(encoded(sanitized.xml()), sanitized.warnings());
        }
        RabbitMqConfigurationData.check(text);
        return new Accepted(encoded(text), List.of());
    }

    /**
     * Puts the data of revision {@code latest} back, for the rollback of a stack that added a revision at
     * {@code added}, or null when that is not known. Its own revision is taken off again when no other came after
     * {@code latest}. One that someone else added stays, as a broker may name it, also when it has the number of the
     * stack's, taken off before: the former data then comes back as a new revision, also past the
     * {@link #MAX_REVISIONS} a request can reach.
     */
    public void undoUpdate(String id, int latest, Instant added) {
        String key = key(regionResolver.getRegion(), id);
        stored(() -> {
            synchronized (lock(key)) {
                MqConfiguration configuration = describe(id);
                List<Revision> former = configuration.revisions().stream()
                        .filter(revision -> revision.revision() <= latest).toList();
                List<Instant> since = configuration.revisions().stream()
                        .filter(revision -> revision.revision() > latest).map(Revision::created).toList();
                if (since.isEmpty()) {
                    return null;
                }
                if (added != null && since.equals(List.of(added))) {
                    storage.put(key, configuration.withRevisions(former));
                    return null;
                }
                Revision before = former.getLast();
                Revision now = configuration.latest();
                if (!before.data().equals(now.data()) || !Objects.equals(before.description(), now.description())) {
                    storage.put(key, configuration.withRevision(new Revision(now.revision() + 1, clock.instant(),
                            before.description(), before.data())));
                }
            }
            return null;
        });
    }

    /** Deletes a configuration no broker holds, as {@code held} says of the stored ones. */
    void delete(String id, Predicate<String> held) {
        stored(() -> {
            remove(id, held);
            return null;
        });
    }

    private void remove(String id, Predicate<String> held) {
        String key = key(regionResolver.getRegion(), id);
        synchronized (lock(key)) {
            MqConfiguration configuration = describe(id);
            if (reserved.containsKey(accountKey(key)) || held.test(id)) {
                throw AmazonMqErrors.conflict("Configuration ID [" + id + "] is already in use. Remove the "
                        + "configuration from all brokers and retry the request.", CONFIGURATION_ID);
            }
            storage.put(key, configuration.asDeleted());
        }
    }

    /**
     * Keeps the configuration a {@code CreateBroker} request for a RabbitMQ broker names from being deleted while the
     * broker starts, and settles the revision it takes, the latest one when it names none.
     */
    Reservation reserve(Map<String, Object> requested, String engineVersion) {
        if (!(requested.get("id") instanceof String id)) {
            throw AmazonMqErrors.badRequest("Specify the ID of the configuration.", "configuration");
        }
        String key = key(regionResolver.getRegion(), id);
        String accountKey = accountKey(key);
        synchronized (lock(key)) {
            MqConfiguration configuration = find(id)
                    .orElseThrow(() -> AmazonMqErrors.badRequest(cannotBeFoundMessage(id), "configuration"));
            if (configuration.engine() != MqEngine.RABBITMQ) {
                throw AmazonMqErrors.badRequest("Configuration ID [" + id + "] is for broker engine type ["
                        + configuration.engine().displayName() + "], not [" + MqEngine.RABBITMQ.displayName() + "].",
                        "configuration");
            }
            Revision revision = requestedRevision(configuration, requested.get("revision"));
            if (engineVersion.startsWith("3.") && RabbitMqConfigurationData.hasSection(decoded(revision.data()))) {
                throw AmazonMqErrors.badRequest("Configuration ID [" + id + "] has sections, which RabbitMQ ["
                        + engineVersion + "] does not support.", "configuration");
            }
            reserved.merge(accountKey, 1, Integer::sum);
            Map<String, Object> reference = Map.of("id", id, "revision", revision.revision());
            return new Reservation() {
                @Override
                public Map<String, Object> reference() {
                    return reference;
                }

                @Override
                public void close() {
                    reserved.computeIfPresent(accountKey, (held, count) -> count == 1 ? null : count - 1);
                }
            };
        }
    }

    private static Revision requestedRevision(MqConfiguration configuration, Object requested) {
        if (requested == null) {
            return configuration.latest();
        }
        if (!(requested instanceof Integer number)) {
            throw AmazonMqErrors.badRequest("The revision of the configuration must be a number.", "configuration");
        }
        return find(configuration, number.toString(),
                message -> AmazonMqErrors.badRequest(message, "configuration"));
    }

    /** The tags of the configuration an ARN names: none once it is deleted. */
    Map<String, String> tags(String arn) {
        return named(arn).tags();
    }

    /** Changes the tags of the configuration of the calling account and the request's Region an ARN names. */
    public void changeTags(String arn, UnaryOperator<Map<String, String>> change) {
        stored(() -> {
            putTags(arn, change);
            return null;
        });
    }

    private void putTags(String arn, UnaryOperator<Map<String, String>> change) {
        synchronized (lock(key(regionResolver.getRegion(), idOf(arn)))) {
            MqConfiguration configuration = named(arn);
            if (configuration.deleted()) {
                throw AmazonMqErrors.badRequest("The resource name (ARN) [" + arn + "] does not exist",
                        "resource-arn");
            }
            storage.put(key(regionResolver.getRegion(), configuration.id()),
                    configuration.withTags(change.apply(configuration.tags())));
        }
    }

    /** The configuration, deleted or not, of the calling account and the request's Region whose whole ARN this is. */
    private MqConfiguration named(String arn) {
        return storage.get(key(regionResolver.getRegion(), idOf(arn)))
                .filter(configuration -> arn.equals(configuration.arn()))
                .orElseThrow(AmazonMqErrors::resourceNotFound);
    }

    /** The tags on the configuration an ARN names, read in the account and Region it names; empty for any other ARN. */
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "mq")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        return storage.readInAccount(parsed.accountId(), key(parsed.region(), idOf(arn)))
                .filter(configuration -> arn.equals(configuration.arn()))
                .map(MqConfiguration::tags)
                .orElse(Map.of());
    }

    @Override
    public List<ExplorerResource> getResources() {
        return storage.readable().stream()
                .filter(configuration -> !configuration.deleted())
                .map(configuration -> {
                    AwsArnUtils.Arn arn = AwsArnUtils.parse(configuration.arn());
                    return new ExplorerResource(configuration.arn(), "mq:configuration", "mq", arn.region(),
                            arn.accountId(), configuration.created(), configuration.tags());
                })
                .toList();
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(new SupportedResourceType("mq:configuration", "mq", true));
    }

    private Optional<MqConfiguration> find(String id) {
        return storage.get(key(regionResolver.getRegion(), id)).filter(configuration -> !configuration.deleted());
    }

    private static String idOf(String arn) {
        String resource = AwsArnUtils.parse(arn).resource();
        String prefix = AmazonMqResourceType.CONFIGURATION.prefix();
        return resource.startsWith(prefix) ? resource.substring(prefix.length()) : "";
    }

    private static String cannotBeFoundMessage(String id) {
        return "Configuration ID [" + id + "] can't be found. Make sure it exists.";
    }

    private static AwsException invalidToken(String token) {
        return AmazonMqErrors.badRequest("Invalid next token [" + token
                + "]. Make sure you copied the token correctly.", "nextToken");
    }

    private static String encoded(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String decoded(String data) {
        try {
            return new String(Base64.getDecoder().decode(data.strip()), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw AmazonMqErrors.unparsed("the data is not Base64");
        }
    }

    private Object lock(String key) {
        return locks.lockFor(accountKey(key));
    }

    private String accountKey(String key) {
        return regionResolver.getAccountId() + ":" + key;
    }

    private static String key(String region, String id) {
        return AmazonMqConfigurationStore.key(region, id);
    }

    private <T> T stored(Supplier<T> write) {
        return gate.call(regionResolver.getAccountId(), write);
    }

    @Override
    public void checkReset() {
        gate.close();
    }

    @Override
    public void cancelResetCheck() {
        gate.open();
    }

    @Override
    public void clear() {
        // The reset empties the store itself.
    }

    @Override
    public void afterReset() {
        gate.open();
    }
}
