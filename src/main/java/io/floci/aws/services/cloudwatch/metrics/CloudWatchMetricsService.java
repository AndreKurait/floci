package io.floci.aws.services.cloudwatch.metrics;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.StorageOperations;
import io.floci.aws.core.storage.TagCommits;
import io.floci.aws.core.storage.WriteProfile;
import io.floci.aws.services.cloudwatch.CloudWatchResourceType;
import io.floci.aws.services.cloudwatch.metrics.MetricKeyIndex.Day;
import io.floci.aws.services.cloudwatch.metrics.MetricKeyIndex.Hour;
import io.floci.aws.services.cloudwatch.metrics.model.Alarm;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmContributor;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmEvaluationCriteria;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmHistoryItem;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmMetricDataQuery;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmPromQlCriteria;
import io.floci.aws.services.cloudwatch.metrics.model.CompositeAlarm;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.cloudwatch.metrics.model.VendedResource;
import io.floci.aws.services.servicequotas.ServiceQuotasService;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@ApplicationScoped
public class CloudWatchMetricsService implements Resettable, AccountPurgeable {

    private static final Logger LOG = Logger.getLogger(CloudWatchMetricsService.class);

    private static final List<String> ALARM_TYPES = List.of("CompositeAlarm", "MetricAlarm", "LogAlarm");
    /** DescribeAlarms' StateValue enum, in the order AWS lists it when it refuses another value. */
    private static final List<String> STATE_VALUES = List.of("INSUFFICIENT_DATA", "ALARM", "OK");
    private static final List<String> HISTORY_ALARM_TYPES = List.of("MetricAlarm", "CompositeAlarm");
    private static final List<String> HISTORY_ITEM_TYPES = List.of("AlarmContributorAction",
            "AlarmContributorStateUpdate", "Action", "StateUpdate", "ConfigurationUpdate");
    private static final List<String> SCAN_BY = List.of("TimestampAscending", "TimestampDescending");
    private static final Duration HISTORY_RETENTION = Duration.ofDays(30);
    /** The contributor history items Floci keeps of an alarm; AWS documents no limit but the 30 days. */
    static final int MAX_CONTRIBUTOR_HISTORY = 10_000;
    /** A Metrics Insights query with a GROUP BY clause, whose series are each a contributor. */
    private static final Pattern GROUPED_INSIGHTS_QUERY = Pattern.compile("^\\s*SELECT\\b.*\\bGROUP\\s+BY\\b",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    /** The form of {@code java.util.Date#toString} in UTC, which AWS's date range error prints. */
    private static final DateTimeFormatter HISTORY_DATE_FORMAT = DateTimeFormatter
            .ofPattern("EEE MMM dd HH:mm:ss 'UTC' yyyy", Locale.ROOT).withZone(ZoneOffset.UTC);
    /** A child's transition time in a composite alarm's StateReason: "Monday 14 September, 2026 06:29:58 UTC". */
    private static final DateTimeFormatter REASON_TIME = DateTimeFormatter
            .ofPattern("EEEE dd MMMM, yyyy HH:mm:ss 'UTC'", Locale.ENGLISH).withZone(ZoneOffset.UTC);
    /** The most StateReasonData can hold, in Unicode code points as SetAlarmState's length check counts them. */
    private static final int MAX_STATE_REASON_DATA = 4000;
    private static final int LIST_METRICS_PAGE_SIZE = 500;
    /** The datapoints one GetMetricData page holds when {@code MaxDatapoints} is omitted, and at most. */
    private static final int MAX_DATAPOINTS = 100_800;
    private static final int DESCRIBE_ALARMS_PAGE_SIZE = 50;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapperBuilder()
            .changeDefaultPropertyInclusion(incl -> incl.withContentInclusion(JsonInclude.Include.NON_NULL).withValueInclusion(JsonInclude.Include.NON_NULL))
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    /** How old a datapoint is before it joins others in one entry, and how often that is done. */
    private static final int SETTLED_SECONDS = 300;
    /** Entries that are joined in one batch. Most stores copy all of their entries for each batch. */
    private static final int JOINED_AT_ONCE = 50_000;
    /** How long ago an hour has to be over before its datapoints go into the packed day. */
    private static final int PACKED_AFTER_HOURS = 3;
    /** Entries that are packed in one round, so that a store with many of them does not keep a round from ending. */
    private static final int PACKED_IN_A_ROUND = 200_000;
    /** How long CloudWatch keeps one-hour data, the longest that it keeps any. */
    static final int RETENTION_DAYS = 455;

    private final StorageBackend<String, MetricDatum> metricStore;
    private final MetricKeyIndex metricKeys = new MetricKeyIndex();
    /** Held for reading while datapoints are looked up, so that none is missed or found twice while it joins others. */
    private final ReadWriteLock joining = new ReentrantReadWriteLock();
    /** When settled datapoints are next joined, in epoch seconds, or 0 before the first datapoint. */
    private final AtomicLong nextJoin = new AtomicLong();
    /** Held by the one round that packs days. */
    private final Lock packing = new ReentrantLock();
    /** The packed days that could not be opened and that a warning has named. */
    private final Set<String> unreadableDays = ConcurrentHashMap.newKeySet();
    Executor joins = task -> Thread.ofVirtual().name("cloudwatch-metrics-join").start(task);
    private final StorageBackend<String, Alarm> alarmStore;
    private final StorageBackend<String, AlarmHistoryItem> historyStore;
    private final RegionResolver regionResolver;
    private final AlarmSnsNotifier alarmSnsNotifier;
    private final ServiceQuotasService serviceQuotas;
    private final Clock clock;
    private final boolean packWeightedValues;
    private final Duration retention;
    /** Told when SetAlarmState changes an alarm's state; {@link AlarmEvaluator} registers itself to dispatch actions. */
    private final List<Consumer<ForcedState>> forcedStateListeners = new CopyOnWriteArrayList<>();
    /** Republishes vended datapoints while OTel enrichment runs; null where nothing republishes them. */
    private final VendedMetricsEnrichment vendedEnrichment;
    /** Null where the service is made without its container: INSIGHT_RULE_METRIC has no data there. */
    @Inject
    LogInsightRules insightRuleMetrics;
    private long lastHistorySequence;
    private Instant nextHistoryPrune = Instant.MIN;
    /** How many contributor history items each alarm has, by its ARN, guarded by this service's monitor. */
    private final Map<String, Integer> contributorHistoryCounts = new HashMap<>();

    public CloudWatchMetricsService(StorageFactory storageFactory, RegionResolver regionResolver) {
        this(storageFactory, regionResolver, null);
    }

    public CloudWatchMetricsService(StorageFactory storageFactory, RegionResolver regionResolver,
                                    AlarmSnsNotifier alarmSnsNotifier) {
        this(storageFactory, regionResolver, alarmSnsNotifier, (ServiceQuotasService) null);
    }

    public CloudWatchMetricsService(StorageFactory storageFactory, RegionResolver regionResolver,
                                    AlarmSnsNotifier alarmSnsNotifier, ServiceQuotasService serviceQuotas) {
        this(storageFactory, regionResolver, alarmSnsNotifier, serviceQuotas, false, RETENTION_DAYS, null);
    }

    public CloudWatchMetricsService(StorageFactory storageFactory, RegionResolver regionResolver,
                                    AlarmSnsNotifier alarmSnsNotifier, ServiceQuotasService serviceQuotas,
                                    EmulatorConfig config) {
        this(storageFactory, regionResolver, alarmSnsNotifier, serviceQuotas,
                config.services().cloudwatchmetrics().packWeightedValues(),
                config.services().cloudwatchmetrics().retentionDays(), null);
    }

    public CloudWatchMetricsService(StorageFactory storageFactory, RegionResolver regionResolver,
                                    AlarmSnsNotifier alarmSnsNotifier, VendedMetricsEnrichment vendedEnrichment) {
        this(storageFactory, regionResolver, alarmSnsNotifier, null, false, RETENTION_DAYS, vendedEnrichment);
    }

    @Inject
    public CloudWatchMetricsService(StorageFactory storageFactory, RegionResolver regionResolver,
                                    AlarmSnsNotifier alarmSnsNotifier, ServiceQuotasService serviceQuotas,
                                    EmulatorConfig config, VendedMetricsEnrichment vendedEnrichment) {
        this(storageFactory, regionResolver, alarmSnsNotifier, serviceQuotas,
                config.services().cloudwatchmetrics().packWeightedValues(),
                config.services().cloudwatchmetrics().retentionDays(), vendedEnrichment);
    }

    private CloudWatchMetricsService(StorageFactory storageFactory, RegionResolver regionResolver,
                                     AlarmSnsNotifier alarmSnsNotifier, ServiceQuotasService serviceQuotas,
                                     boolean packWeightedValues, int retentionDays,
                                     VendedMetricsEnrichment vendedEnrichment) {
        // Services publish into this store every minute, SQS for every active queue, so under
        // persistent mode it is journaled rather than rewritten in full on every datum.
        this.metricStore = storageFactory.create("cloudwatchmetrics", "cwmetrics.json",
                new TypeReference<Map<String, MetricDatum>>() {}, WriteProfile.APPEND_HEAVY);
        this.alarmStore = storageFactory.create("cloudwatchmetrics", "cwalarms.json",
                new TypeReference<Map<String, Alarm>>() {});
        this.historyStore = storageFactory.create("cloudwatchmetrics", "cwalarmhistory.json",
                new TypeReference<Map<String, AlarmHistoryItem>>() {}, WriteProfile.APPEND_HEAVY);
        this.regionResolver = regionResolver;
        this.alarmSnsNotifier = alarmSnsNotifier;
        this.serviceQuotas = serviceQuotas;
        this.clock = Clock.systemUTC();
        this.packWeightedValues = packWeightedValues;
        this.retention = Duration.ofDays(retentionDays);
        this.vendedEnrichment = vendedEnrichment;
        registerLegacyOwners();
    }

    CloudWatchMetricsService(StorageBackend<String, MetricDatum> metricStore,
                             StorageBackend<String, Alarm> alarmStore,
                             RegionResolver regionResolver) {
        this(metricStore, alarmStore, regionResolver, null);
    }

    CloudWatchMetricsService(StorageBackend<String, MetricDatum> metricStore,
                             StorageBackend<String, Alarm> alarmStore,
                             RegionResolver regionResolver, boolean packWeightedValues) {
        this(metricStore, alarmStore, new InMemoryStorage<>(), regionResolver, null, Clock.systemUTC(),
                packWeightedValues, RETENTION_DAYS);
    }

    CloudWatchMetricsService(StorageBackend<String, MetricDatum> metricStore,
                             StorageBackend<String, Alarm> alarmStore,
                             RegionResolver regionResolver, AlarmSnsNotifier alarmSnsNotifier) {
        this(metricStore, alarmStore, new InMemoryStorage<>(), regionResolver, alarmSnsNotifier);
    }

    CloudWatchMetricsService(StorageBackend<String, MetricDatum> metricStore,
                             StorageBackend<String, Alarm> alarmStore,
                             StorageBackend<String, AlarmHistoryItem> historyStore,
                             RegionResolver regionResolver, AlarmSnsNotifier alarmSnsNotifier) {
        this(metricStore, alarmStore, historyStore, regionResolver, alarmSnsNotifier, Clock.systemUTC());
    }

    /** As above, with the clock that dates datums, alarms and alarm history and measures its retention. */
    CloudWatchMetricsService(StorageBackend<String, MetricDatum> metricStore,
                             StorageBackend<String, Alarm> alarmStore,
                             StorageBackend<String, AlarmHistoryItem> historyStore,
                             RegionResolver regionResolver, AlarmSnsNotifier alarmSnsNotifier, Clock clock) {
        this(metricStore, alarmStore, historyStore, regionResolver, alarmSnsNotifier, clock, false, RETENTION_DAYS);
    }

    /** As above, keeping datapoints for {@code retentionDays}. */
    CloudWatchMetricsService(StorageBackend<String, MetricDatum> metricStore, RegionResolver regionResolver,
                             Clock clock, int retentionDays) {
        this(metricStore, new InMemoryStorage<>(), new InMemoryStorage<>(), regionResolver, null, clock, false,
                retentionDays);
    }

    private CloudWatchMetricsService(StorageBackend<String, MetricDatum> metricStore,
                                     StorageBackend<String, Alarm> alarmStore,
                                     StorageBackend<String, AlarmHistoryItem> historyStore,
                                     RegionResolver regionResolver, AlarmSnsNotifier alarmSnsNotifier, Clock clock,
                                     boolean packWeightedValues, int retentionDays) {
        this.clock = clock;
        this.metricStore = metricStore;
        this.alarmStore = alarmStore;
        this.historyStore = historyStore;
        this.regionResolver = regionResolver;
        this.alarmSnsNotifier = alarmSnsNotifier;
        this.serviceQuotas = null;
        this.packWeightedValues = packWeightedValues;
        this.retention = Duration.ofDays(retentionDays);
        this.vendedEnrichment = null;
        registerLegacyOwners();
        // A store handed in directly has nothing left to load.
        buildMetricKeyIndex();
    }

    /**
     * An alarm saved before accounts kept their own, under a key with no account prefix, belongs to the account its
     * ARN names, and the default account's when that ARN names none. The alarm store is the only one of this
     * service that predates the account prefix.
     */
    private void registerLegacyOwners() {
        AccountAwareStorageBackend.registerLegacyOwner(alarmStore,
                alarm -> AwsArnUtils.accountOrDefault(alarm.getAlarmArn(), null));
    }

    /**
     * Adds the store's keys to the metric key index and starts reading through it.
     * {@code EmulatorLifecycle} calls it once storage has loaded; reads scan the store until then.
     */
    public void buildMetricKeyIndex() {
        if (metricStore instanceof AccountAwareStorageBackend<MetricDatum> aware) {
            aware.forEachKeyInAllAccounts(metricKeys::add);
        } else {
            String account = metricKeyAccount(null);
            metricStore.keys().forEach(key -> metricKeys.add(account, key));
        }
        metricKeys.markBuilt();
    }

    /** Empties the metric key index before storage is wiped, so a datum written after the wipe keeps its key. */
    @Override
    public void beforeReset() {
        betweenJoins(metricKeys::clear);
    }

    /** Runs {@code change} while no datapoints are joined, which could bring back what it takes away. */
    private void betweenJoins(Runnable change) {
        joining.writeLock().lock();
        try {
            change.run();
        } finally {
            joining.writeLock().unlock();
        }
    }

    @Override
    public synchronized void clear() {
        contributorHistoryCounts.clear();
    }

    @Override
    public void afterReset() {
        buildMetricKeyIndex();
    }

    /**
     * Forgets the account's metric keys and its alarms' contributor history counts, which the service keeps
     * outside its storage. The datums, alarms and history items themselves are the storage purge's.
     */
    @Override
    public void purgeAccount(String accountId) {
        String keyAccount = metricKeyAccount(accountId);
        betweenJoins(() -> metricKeys.removeAccount(keyAccount));
        synchronized (this) {
            contributorHistoryCounts.keySet()
                    .removeIf(arn -> accountId.equals(AwsArnUtils.accountOrDefault(arn, null)));
        }
    }

    /** The account whose index partition holds {@code accountId}'s keys; the request's when null. */
    private String metricKeyAccount(String accountId) {
        if (metricStore instanceof AccountAwareStorageBackend<?> aware) {
            return accountId != null ? accountId : aware.accountId();
        }
        return "";
    }

    public void putMetricData(String namespace, List<MetricDatum> datums, String region) {
        putMetricDataForAccount(null, namespace, datums, region);
    }

    /**
     * Stores the datums in {@code accountId}'s partition rather than the caller's, for writers that
     * run outside a request, such as a metric filter publishing for a log batch a container
     * streamed on another account's behalf. A null account is the caller's own.
     */
    public void putMetricDataForAccount(String accountId, String namespace, List<MetricDatum> datums, String region) {
        if (!packWeightedValues && datums.stream().anyMatch(MetricDatum::hasPackedSamples)) {
            datums = datums.stream().flatMap(MetricValues::expand).toList();
        }
        storeDatums(accountId, namespace, datums, region);
    }

    private void storeDatums(String accountId, String namespace, List<MetricDatum> datums, String region) {
        long nowSeconds = clock.instant().getEpochSecond();
        for (MetricDatum datum : datums) {
            datum.setNamespace(namespace);
            if (datum.getTimestamp() == 0) {
                datum.setTimestamp(nowSeconds);
            }
            // Synthesize StatisticValues if only a scalar value was provided
            if (!datum.hasSampleCount() && datum.getSum() == 0) {
                datum.setSampleCount(1);
                datum.setSum(datum.getValue());
                datum.setMinimum(datum.getValue());
                datum.setMaximum(datum.getValue());
            }

            storeDatum(accountId, namespace, datum, region, UUID.randomUUID().toString());
        }
        LOG.debugv("PutMetricData: {0} datums for namespace {1}", datums.size(), namespace);
        joinWhenDue(nowSeconds);
    }

    private void joinWhenDue(long nowSeconds) {
        long due = nextJoin.get();
        if (nowSeconds >= due && nextJoin.compareAndSet(due, nowSeconds + SETTLED_SECONDS) && due > 0) {
            joins.execute(this::tidy);
        }
    }

    /** What is done every {@link #SETTLED_SECONDS} while datapoints come in. */
    void tidy() {
        dropExpiredDatapoints();
        joinSettledDatapoints();
        packSettledDays();
    }

    /**
     * Drops the datapoints of every namespace that are older than the retention. The next call finds those that storage
     * could not drop.
     */
    private void dropExpiredDatapoints() {
        if (!metricKeys.isBuilt()) {
            return;
        }
        try {
            metricKeys.eachBefore(clock.instant().minus(retention).getEpochSecond(), JOINED_AT_ONCE,
                    expired -> betweenJoins(() -> exchange(Map.of(), expired)));
        } catch (RuntimeException e) {
            LOG.warnv(e, "Datapoints older than {0} days stay until they are dropped the next time", retention.toDays());
        }
    }

    /**
     * Joins the datapoints of a metric that are older than {@link #SETTLED_SECONDS}, so that those of one hour and unit
     * share an entry. An entry takes more than a kilobyte, nearly all of it for names, and a sample in it some twenty
     * bytes. Each keeps its second and its statistics, so no answer changes. Until then a datapoint has an entry of its
     * own, which a repeated publication replaces.
     */
    void joinSettledDatapoints() {
        if (!metricKeys.isBuilt()) {
            return;
        }
        try {
            metricKeys.eachHourWithSeveral(clock.instant().getEpochSecond() - SETTLED_SECONDS, JOINED_AT_ONCE,
                    hours -> betweenJoins(() -> join(hours)));
        } catch (RuntimeException e) {
            LOG.warn("The datapoints that are left keep an entry each until they are joined the next time", e);
        }
    }

    private void join(List<Hour> hours) {
        Map<String, Map<String, MetricDatum>> joined = new HashMap<>();
        Map<String, Set<String>> replaced = new HashMap<>();
        for (Hour hour : hours) {
            String series = MetricKeyIndex.seriesOf(hour.keys().getFirst());
            for (Map<String, MetricDatum> datums : datumsByUnit(hour.account(), hour.keys()).values()) {
                if (datums.size() == 1) {
                    continue;
                }
                try {
                    MetricDatum entry = MetricValues.joined(datums.values());
                    joined.computeIfAbsent(hour.account(), account -> new HashMap<>()).put(series
                            + MetricKeyIndex.timestampSegment(entry.getTimestamp()) + "::" + UUID.randomUUID(), entry);
                    replaced.computeIfAbsent(hour.account(), account -> new HashSet<>()).addAll(datums.keySet());
                } catch (RuntimeException e) {
                    // Such as a record that was changed by hand. The other metrics' datapoints are joined all the same.
                    LOG.warnv(e, "{0} datapoints keep an entry each: {1}", datums.size(), series);
                }
            }
        }
        if (!joined.isEmpty()) {
            exchange(joined, replaced);
        }
    }

    /**
     * Stores the entries of each account and drops the others, first in storage and then in the key index, so that what
     * storage refuses changes nothing. Only {@link #betweenJoins}.
     */
    private void exchange(Map<String, Map<String, MetricDatum>> stored, Map<String, Set<String>> dropped) {
        Map<String, StorageBatch<String, MetricDatum>> batches = new HashMap<>();
        dropped.forEach((account, keys) ->
                batches.put(account, StorageBatch.of(stored.getOrDefault(account, Map.of()), keys)));
        if (metricStore instanceof AccountAwareStorageBackend<MetricDatum> aware) {
            aware.applyBetweenReadsForAccounts(batches);
        } else {
            batches.values().forEach(batch ->
                    StorageOperations.applyAtomically(metricStore, batch.puts(), batch.deletes()));
        }
        stored.forEach((account, entries) -> entries.keySet().forEach(key -> metricKeys.add(account, key)));
        dropped.forEach((account, keys) -> keys.forEach(key -> metricKeys.remove(account, key)));
    }

    private Map<String, Map<String, MetricDatum>> datumsByUnit(String account, List<String> keys) {
        Map<String, Map<String, MetricDatum>> byUnit = new HashMap<>();
        for (String key : keys) {
            // One that a ceiling, a purge or a reset has taken since the keys were listed stays gone.
            if (metricKeys.contains(account, key)) {
                AccountAwareStorageBackend.readInAccount(metricStore, account, key).ifPresent(datum -> byUnit
                        .computeIfAbsent(String.valueOf(datum.getUnit()), unit -> new LinkedHashMap<>())
                        .put(key, datum));
            }
        }
        return byUnit;
    }

    /**
     * Packs the joined datapoints of a metric's day into one entry ({@link MetricDay}), a few hours at a time, and adds
     * those that come later. No answer changes: each sample keeps its second, its statistics and its place among those
     * of its unit. An entry that cannot be packed stays as it is, and so do those that would join a day that cannot be
     * opened or has {@link MetricDay#MAX_SAMPLES}.
     */
    void packSettledDays() {
        if (!metricKeys.isBuilt() || !packing.tryLock()) {
            return;
        }
        try {
            long hour = Math.floorDiv(clock.instant().getEpochSecond(), MetricKeyIndex.HOUR_SECONDS);
            metricKeys.eachDayToPack((hour - PACKED_AFTER_HOURS) * MetricKeyIndex.HOUR_SECONDS, JOINED_AT_ONCE,
                    PACKED_IN_A_ROUND, this::pack);
        } catch (RuntimeException e) {
            LOG.warn("The datapoints that are left keep an entry for each hour until they are packed the next time", e);
        } finally {
            packing.unlock();
        }
    }

    /** A day for {@code key} with the samples of {@code former}, null when there is none, and of {@code added}. */
    private record PackedDay(String account, String key, MetricDatum packed, MetricDatum former,
                             Map<String, MetricDatum> added) {}

    /** Reads and packs while others read and write, and then exchanges what nobody has changed meanwhile. */
    private void pack(List<Day> days) {
        List<PackedDay> packed = new ArrayList<>();
        for (Day day : days) {
            datumsByUnit(day.account(), day.keys()).forEach((unit, datumsByKey) -> {
                String key = dayKey(day.series(), day.start(), unit);
                MetricDatum former = AccountAwareStorageBackend.readInAccount(metricStore, day.account(), key)
                        .orElse(null);
                try {
                    Map<String, MetricDatum> added = withRoom(former, datumsByKey);
                    if (!added.isEmpty()) {
                        List<MetricDatum> datums = new ArrayList<>(added.values());
                        if (former != null) {
                            datums.addFirst(former);
                        }
                        packed.add(new PackedDay(day.account(), key, MetricDay.of(day.start(), datums), former, added));
                    }
                } catch (RuntimeException e) {
                    if (unreadableDays.add(day.account() + "/" + key)) {
                        LOG.warnv(e, "{0} entries stay beside the day that they cannot join: {1}",
                                datumsByKey.size(), key);
                    }
                }
            });
        }
        betweenJoins(() -> exchange(packed.stream().filter(this::isUnchanged).toList()));
    }

    /**
     * The first of {@code datums} that a day with the samples of {@code former} has room for. The others stay as they
     * are, and so does each behind them, since a day's samples come before those of its entries.
     */
    private static Map<String, MetricDatum> withRoom(MetricDatum former, Map<String, MetricDatum> datums) {
        Map<String, MetricDatum> added = new LinkedHashMap<>();
        int samples = former == null ? 0 : MetricDay.samples(former);
        for (Map.Entry<String, MetricDatum> datum : datums.entrySet()) {
            samples += MetricDay.samples(datum.getValue());
            if (samples > MetricDay.MAX_SAMPLES) {
                break;
            }
            added.put(datum.getKey(), datum.getValue());
        }
        return added;
    }

    /** Whether storage and the key index still have exactly the entries that {@code day} was made of. */
    private boolean isUnchanged(PackedDay day) {
        return isStored(day.account(), day.key(), day.former())
                && day.added().entrySet().stream()
                        .allMatch(entry -> isStored(day.account(), entry.getKey(), entry.getValue()));
    }

    private boolean isStored(String account, String key, MetricDatum datum) {
        return AccountAwareStorageBackend.readInAccount(metricStore, account, key).orElse(null) == datum
                && metricKeys.contains(account, key) == (datum != null);
    }

    private void exchange(List<PackedDay> days) {
        if (days.isEmpty()) {
            return;
        }
        Map<String, Map<String, MetricDatum>> stored = new HashMap<>();
        Map<String, Set<String>> dropped = new HashMap<>();
        for (PackedDay day : days) {
            stored.computeIfAbsent(day.account(), account -> new HashMap<>()).put(day.key(), day.packed());
            dropped.computeIfAbsent(day.account(), account -> new HashSet<>()).addAll(day.added().keySet());
        }
        boolean exchanged = false;
        try {
            exchange(stored, dropped);
            exchanged = true;
        } finally {
            if (!exchanged && metricStore instanceof AccountAwareStorageBackend<MetricDatum> aware
                    && aware.isInMemory()) {
                // On disk it is one commit. In memory a part can be done, and a day and its hours would count twice.
                days.forEach(day -> putBack(aware, day));
            }
        }
    }

    private void putBack(AccountAwareStorageBackend<MetricDatum> memory, PackedDay day) {
        day.added().forEach((key, datum) -> {
            memory.putForAccount(day.account(), key, datum);
            metricKeys.add(day.account(), key);
        });
        if (day.former() == null) {
            AccountAwareStorageBackend.deleteInAccount(memory, day.account(), day.key());
            metricKeys.remove(day.account(), day.key());
        } else {
            memory.putForAccount(day.account(), day.key(), day.former());
        }
    }

    /**
     * Stores the datums a service vends in {@code accountId}'s partition, as {@link #putMetricDataForAccount} does,
     * for the resource they measure, and has OTel enrichment republish them while it runs there. A datum of several
     * values is always one record: Floci publishes such ones every minute.
     */
    public void putVendedMetricData(String accountId, String namespace, List<MetricDatum> datums, String region,
                                    VendedResource resource) {
        storeDatums(accountId, namespace, datums, region);
        if (vendedEnrichment != null && resource != null) {
            vendedEnrichment.enrich(accountId, region, namespace, datums, resource);
        }
    }

    /**
     * Internal scalar publication, not an AWS PutMetricData operation. The publisher supplies a
     * canonical account, an explicit event timestamp (including epoch zero), and a stable ID for
     * this one contribution. Retrying a partially/ambiguously committed write replaces the same
     * key instead of appending another sample. Distinct contributions must have distinct IDs.
     * The caller's snapshot is never mutated or retained by the store.
     */
    public void publishMetricForAccount(String accountId, String namespace, MetricDatum datum,
                                        String region, String publicationId) {
        publishRepeatedMetricForAccount(accountId, namespace, datum, region, publicationId, 1, null);
    }

    /** Replace one internal publication with repeated identical samples, retaining recoverable percentiles. */
    public void publishRepeatedMetricForAccount(String accountId, String namespace, MetricDatum datum,
                                                String region, String publicationId, double sampleCount) {
        publishRepeatedMetricForAccount(accountId, namespace, datum, region, publicationId, sampleCount, null);
    }

    public void publishMetricForAccount(String accountId, String namespace, MetricDatum datum,
                                        String region, String publicationId, VendedResource resource) {
        publishRepeatedMetricForAccount(accountId, namespace, datum, region, publicationId, 1, resource);
    }

    private void publishRepeatedMetricForAccount(String accountId, String namespace, MetricDatum datum,
                                                 String region, String publicationId, double sampleCount,
                                                 VendedResource resource) {
        if (!(sampleCount > 0) || !Double.isFinite(sampleCount)
                || !Double.isFinite(datum.getValue() * sampleCount)) {
            throw new IllegalArgumentException("Repeated publication requires a positive finite count and finite sum");
        }
        if (accountId == null || accountId.isBlank() || publicationId == null || publicationId.isBlank()) {
            throw new IllegalArgumentException("Internal publication requires an explicit account and publication ID");
        }
        MetricDatum sample = new MetricDatum();
        sample.setNamespace(namespace);
        sample.setMetricName(datum.getMetricName());
        sample.setUnit(datum.getUnit());
        sample.setDimensions(List.copyOf(datum.getDimensions()));
        sample.setTimestamp(datum.getTimestamp());
        sample.setValue(datum.getValue());
        sample.setSampleCount(sampleCount);
        sample.setSum(datum.getValue() * sampleCount);
        sample.setMinimum(datum.getValue());
        sample.setMaximum(datum.getValue());
        storeDatum(accountId, namespace, sample, region, "publication-" + publicationId);
        joinWhenDue(clock.instant().getEpochSecond());
        if (vendedEnrichment != null && resource != null) {
            vendedEnrichment.enrich(accountId, region, namespace, List.of(sample), resource);
        }
    }

    private void storeDatum(String accountId, String namespace, MetricDatum datum, String region, String id) {
        String key = region + "::" + namespace + "::" + datum.getMetricName()
                + "::" + buildDimKey(datum.getDimensions()) + "::"
                + MetricKeyIndex.timestampSegment(datum.getTimestamp()) + "::" + id;
        if (accountId != null && metricStore instanceof AccountAwareStorageBackend<?> rawAware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<MetricDatum> aware = (AccountAwareStorageBackend<MetricDatum>) rawAware;
            aware.putForAccount(accountId, key, datum);
        } else {
            metricStore.put(key, datum);
        }
        metricKeys.add(metricKeyAccount(accountId), key);
    }

    /**
     * Drops the {@code namespace} datapoints stamped before {@code cutoff}, in every account. A service
     * that writes its own metrics each minute, such as SQS, calls it so that history stays bounded.
     * The datapoints of an entry go together, once the last of them can be that old. The key index finds them, so those
     * that storage has yet to load go with a later call.
     */
    public void deleteMetricDataBefore(String namespace, Instant cutoff) {
        betweenJoins(() -> deleteUnindexed(metricKeys.removeBefore(namespace, cutoff.getEpochSecond())));
    }

    /**
     * Drops the oldest {@code namespace} datapoints of every account holding more than {@code ceiling} entries of
     * them, each hour of a packed day being one, down to nine tenths of it so that the next calls find nothing to sort.
     * A service that writes
     * its own metrics each minute calls it: that history grows without a request, and would outgrow the
     * heap well inside the 15 days it is kept for. Counting reads the key index, so nothing is dropped
     * before storage has loaded.
     */
    public void deleteOldestMetricData(String namespace, int ceiling) {
        if (!metricKeys.isBuilt()) {
            return;
        }
        betweenJoins(() -> {
            MetricKeyIndex.Oldest oldest = metricKeys.removeOldest(namespace, ceiling, ceiling - ceiling / 10,
                    (account, key) -> AccountAwareStorageBackend.readInAccount(metricStore, account, key)
                            .map(MetricDay::hours).orElse(0));
            deleteUnindexed(oldest.removed());
            oldest.shortened().forEach((account, days) -> days.forEach((key, from) -> shorten(account, key, from)));
            oldest.removed().forEach((account, keys) -> LOG.debugv(
                    "Dropped the {0} oldest {1} entries and a part of {2} days of account {3}, over the ceiling of {4}",
                    keys.size(), namespace, oldest.shortened().get(account).size(), account, ceiling));
        });
    }

    /** Drops the samples of a packed day that were taken before the second {@code from}. */
    private void shorten(String account, String key, long from) {
        AccountAwareStorageBackend.readInAccount(metricStore, account, key).ifPresent(day -> {
            try {
                MetricDatum left = MetricDay.of(day.getTimestamp(),
                        MetricValues.expand(MetricDay.opened(day), from, Long.MAX_VALUE).toList());
                AccountAwareStorageBackend.putInAccount(metricStore, account, key, left);
            } catch (IllegalStateException e) {
                warnOfUnreadable(account, key, e);
            }
        });
    }

    private static <V> void deleteInEveryAccount(StorageBackend<String, V> store, Predicate<V> expired) {
        if (store instanceof AccountAwareStorageBackend<V> aware) {
            aware.deleteAllAccountsMatching(expired);
            return;
        }
        for (String key : List.copyOf(store.keys())) {
            store.get(key).filter(expired).ifPresent(ignored -> store.delete(key));
        }
    }

    /**
     * Deletes the datapoints of keys that the index no longer has. It comes after the index: a read skips a key whose
     * datum is gone, but cannot find a datum without a key. They go one by one: a batch copies the whole store, and
     * every datapoint that is published waits for it.
     */
    private void deleteUnindexed(Map<String, Set<String>> keysByAccount) {
        keysByAccount.forEach((account, keys) ->
                keys.forEach(key -> AccountAwareStorageBackend.deleteInAccount(metricStore, account, key)));
    }

    public record MetricIdentity(String namespace, String metricName, List<Dimension> dimensions) {}

    public List<MetricIdentity> listMetrics(String namespace, String metricName,
                                             List<Dimension> dimensions, String region) {
        String prefix = region + "::";
        if (namespace != null && !namespace.isBlank()) {
            prefix += namespace + "::";
        }

        final String finalPrefix = prefix;
        // The names of a packed day are beside what is packed.
        List<MetricDatum> all = metricStore.scan(
                k -> k.startsWith(finalPrefix) || k.startsWith(MetricKeyIndex.DAYS + finalPrefix));

        // De-duplicate by (namespace, metricName, dimKey)
        Map<String, MetricIdentity> deduped = new LinkedHashMap<>();
        for (MetricDatum d : all) {
            if (metricName != null && !metricName.isBlank() && !metricName.equals(d.getMetricName())) {
                continue;
            }
            if (dimensions != null && !dimensions.isEmpty() && !matchesDimensions(d.getDimensions(), dimensions)) {
                continue;
            }
            String identity = d.getNamespace() + "::" + d.getMetricName() + "::" + buildDimKey(d.getDimensions());
            deduped.putIfAbsent(identity, new MetricIdentity(d.getNamespace(), d.getMetricName(), d.getDimensions()));
        }
        return new ArrayList<>(deduped.values());
    }

    public PaginatedResult<MetricIdentity> listMetricsPage(String namespace, String metricName,
                                                            List<Dimension> dimensions, String nextToken,
                                                            String region) {
        ArrayNode scope = MAPPER.createArrayNode();
        scope.add(accountId()).add(region).add(namespace).add(metricName);
        appendMetricDimensions(scope, dimensions);
        return Pagination.paginate(listMetrics(namespace, metricName, dimensions, region),
                CloudWatchMetricsService::metricCursor, LIST_METRICS_PAGE_SIZE, nextToken,
                "cloudwatch-list-metrics-" + Digests.sha256Hex(scope.toString()),
                token -> CloudWatchMetricsException.invalidParameterValue("Invalid NextToken."));
    }

    private String accountId() {
        return metricStore instanceof AccountAwareStorageBackend<?> aware
                ? aware.accountId() : regionResolver.getAccountId();
    }

    static String metricCursor(MetricIdentity metric) {
        String identity = metric.namespace() + "::" + metric.metricName() + "::" + buildDimKey(metric.dimensions());
        return Digests.sha256Hex(identity);
    }

    private static void appendMetricDimensions(ArrayNode key, List<Dimension> dimensions) {
        if (dimensions == null) {
            return;
        }
        dimensions.stream().sorted(Comparator.comparing(Dimension::name,
                        Comparator.nullsFirst(String::compareTo))
                .thenComparing(Dimension::value, Comparator.nullsFirst(String::compareTo)))
                .forEach(dimension -> key.addArray().add(dimension.name()).add(dimension.value()));
    }

    public record Datapoint(Instant timestamp, double sampleCount, double sum,
                             double average, double minimum, double maximum, String unit,
                             Map<String, Double> extendedStatistics) {
        public Datapoint {
            Map<String, Double> orderedStatistics = new LinkedHashMap<>();
            extendedStatistics.forEach((statistic, value) -> orderedStatistics.put(
                    Objects.requireNonNull(statistic), Objects.requireNonNull(value)));
            extendedStatistics = Collections.unmodifiableMap(orderedStatistics);
        }

        public Datapoint(Instant timestamp, double sampleCount, double sum,
                         double average, double minimum, double maximum, String unit) {
            this(timestamp, sampleCount, sum, average, minimum, maximum, unit, Map.of());
        }

        /** The values of the statistics that a request named in {@code ExtendedStatistics}, in its order. */
        Map<String, Double> extended(List<String> requested) {
            Map<String, Double> known = new HashMap<>(extendedStatistics);
            known.putAll(Map.of("SampleCount", sampleCount, "Average", average, "Sum", sum, "Minimum", minimum,
                    "Maximum", maximum));
            Map<String, Double> values = new LinkedHashMap<>();
            requested.stream().filter(known::containsKey).forEach(name -> values.put(name, known.get(name)));
            return values;
        }
    }

    public record MetricStat(
            String namespace,
            String metricName,
            List<Dimension> dimensions,
            int period,
            String stat,
            String unit
    ) {}

    public record MetricDataQuery(
            String id,
            MetricStat metricStat,
            String expression,
            String label,
            boolean returnData,
            Integer period,
            String accountId
    ) {
        public MetricDataQuery(String id, MetricStat metricStat, String expression, String label, boolean returnData) {
            this(id, metricStat, expression, label, returnData, null, null);
        }
    }

    public record MetricDataResult(
            String id,
            String label,
            List<Instant> timestamps,
            List<Double> values,
            String statusCode
    ) {}

    public List<Datapoint> getMetricStatistics(String namespace, String metricName,
                                                List<Dimension> dimensions,
                                                Instant startTime, Instant endTime,
                                                int periodSeconds,
                                                List<String> statistics,
                                                String unit, String region) {
        List<String> percentiles = statistics == null ? List.of()
                : statistics.stream().filter(MetricPercentiles::isExtended).toList();
        percentiles.forEach(MetricPercentiles::percentile);
        Map<Long, List<MetricDatum>> buckets = periodBuckets(namespace, metricName, dimensions,
                startTime, endTime, periodSeconds, unit, region);

        List<Datapoint> result = new ArrayList<>();
        for (Map.Entry<Long, List<MetricDatum>> entry : buckets.entrySet()) {
            List<MetricDatum> group = entry.getValue();
            Map<String, Double> extended = MetricPercentiles.calculate(group, percentiles);
            if (!percentiles.isEmpty() && percentiles.size() == statistics.size() && extended.isEmpty()) {
                continue;
            }
            double sc = group.stream().mapToDouble(MetricDatum::getSampleCount).sum();
            double sum = group.stream().mapToDouble(MetricDatum::getSum).sum();
            double min = group.stream().mapToDouble(MetricDatum::getMinimum).min().orElse(0);
            double max = group.stream().mapToDouble(MetricDatum::getMaximum).max().orElse(0);
            double avg = sc > 0 ? sum / sc : 0;
            String resolvedUnit = group.stream()
                    .map(MetricDatum::getUnit)
                    .filter(u -> u != null && !u.isBlank())
                    .findFirst().orElse("None");
            result.add(new Datapoint(
                    Instant.ofEpochSecond(entry.getKey()),
                    sc, sum, avg, min, max, resolvedUnit, extended
            ));
        }
        result.sort(Comparator.comparing(Datapoint::timestamp));
        return result;
    }

    /**
     * Each period's value for the {@code pNN} statistics among those given, by period start and then by statistic
     * as the request spelled it. A period that has no percentile (see {@link #getMetricPercentiles}) has no entry.
     */
    public Map<Instant, Map<String, Double>> getMetricExtendedStatistics(String namespace, String metricName,
                                                                         List<Dimension> dimensions,
                                                                         Instant startTime, Instant endTime,
                                                                         int periodSeconds,
                                                                         List<String> extendedStatistics,
                                                                         String unit, String region) {
        List<String> selected = MetricPercentiles.selection(List.of(), extendedStatistics);
        Map<Instant, Map<String, Double>> result = new TreeMap<>();
        for (Datapoint point : getMetricStatistics(namespace, metricName, dimensions,
                startTime, endTime, periodSeconds, selected, unit, region)) {
            if (!point.extendedStatistics().isEmpty()) {
                result.put(point.timestamp(), point.extendedStatistics());
            }
        }
        return result;
    }

    /** One period's percentile and the number of samples it was taken over. */
    public record PercentileDatapoint(Instant timestamp, double value, double sampleCount) {}

    /** Percentiles share the same recoverable-sample calculation as GetMetricStatistics. */
    public List<PercentileDatapoint> getMetricPercentiles(String namespace, String metricName,
                                                          List<Dimension> dimensions,
                                                          Instant startTime, Instant endTime,
                                                          int periodSeconds, BigDecimal percentile,
                                                          String unit, String region) {
        String statistic = "p" + percentile.toPlainString();
        return getMetricStatistics(namespace, metricName, dimensions, startTime, endTime,
                periodSeconds, List.of(statistic), unit, region).stream()
                .filter(point -> point.extendedStatistics().containsKey(statistic))
                .map(point -> new PercentileDatapoint(point.timestamp(),
                        point.extendedStatistics().get(statistic), point.sampleCount()))
                .toList();
    }

    /**
     * The second at which the first period of a request begins, and each other one follows from there: a one-hour period
     * from 23:18 on gives datapoints of 23:18, 00:18 and so on, as in the CLI reference's example. "CloudWatch rounds the
     * specified time stamp" down "to the nearest whole minute", and for a shorter period to a multiple of that.
     */
    static long firstPeriod(Instant startTime, int periodSeconds) {
        int step = Math.min(periodSeconds, 60);
        return Math.floorDiv(startTime.getEpochSecond(), step) * step;
    }

    private Map<Long, List<MetricDatum>> periodBuckets(String namespace, String metricName,
                                                       List<Dimension> dimensions,
                                                       Instant startTime, Instant endTime,
                                                       int periodSeconds, String unit, String region) {
        String dimKey = dimensions != null ? buildDimKey(dimensions) : "";
        String prefix = region + "::" + namespace + "::" + metricName + "::" + dimKey + "::";

        long startEpoch = startTime != null ? firstPeriod(startTime, periodSeconds) : 0;
        // An end time with a fractional second includes datapoints stamped in that second.
        long endExclusive = endTime == null ? Long.MAX_VALUE
                : endTime.getEpochSecond() + (endTime.getNano() > 0 ? 1 : 0);

        // An entry that starts up to an hour before can hold datapoints of the period, and a packed day one that starts
        // up to a day before. What has come since a day was packed comes after it, as it does once it is packed too.
        List<MetricDatum> matching = new ArrayList<>();
        joining.readLock().lock();
        try {
            storedDatapoints(MetricKeyIndex.DAYS + prefix, startEpoch - MetricDay.SECONDS, endExclusive).stream()
                    .filter(day -> MetricDay.reaches(day, startEpoch, endExclusive)).forEach(matching::add);
            matching.addAll(storedDatapoints(prefix, startEpoch - MetricKeyIndex.HOUR_SECONDS, endExclusive));
        } finally {
            joining.readLock().unlock();
        }

        if (unit != null && !unit.isBlank() && !"None".equals(unit)) {
            matching = matching.stream()
                    .filter(d -> unit.equals(d.getUnit()))
                    .collect(Collectors.toList());
        }

        matching = matching.stream().map(datum -> opened(prefix, datum)).filter(Objects::nonNull)
                .flatMap(datum -> MetricValues.expand(datum, startEpoch, endExclusive))
                .sorted(Comparator.comparingLong(MetricDatum::getTimestamp)).toList();

        // Group by period bucket
        Map<Long, List<MetricDatum>> buckets = new LinkedHashMap<>();
        for (MetricDatum d : matching) {
            long bucket = startEpoch + (d.getTimestamp() - startEpoch) / periodSeconds * periodSeconds;
            buckets.computeIfAbsent(bucket, k -> new ArrayList<>()).add(d);
        }

        return buckets;
    }

    private List<MetricDatum> storedDatapoints(String prefix, long from, long endExclusive) {
        long firstEntry = Math.max(0, from);
        return metricKeys.isBuilt()
                ? indexedDatapoints(prefix, firstEntry, endExclusive)
                : scannedDatapoints(prefix, firstEntry, endExclusive);
    }

    /** {@code stored} with its samples apart, or null for a packed day that cannot be opened: no answer fails by it. */
    private MetricDatum opened(String prefix, MetricDatum stored) {
        try {
            return MetricDay.opened(stored);
        } catch (IllegalStateException e) {
            warnOfUnreadable(metricKeyAccount(null), dayKey(prefix, stored.getTimestamp(), stored.getUnit()), e);
            return null;
        }
    }

    private void warnOfUnreadable(String account, String dayKey, RuntimeException e) {
        if (unreadableDays.add(account + "/" + dayKey)) {
            LOG.warnv(e, "The datapoints of this day stay in storage and are left out of answers: {0}", dayKey);
        }
    }

    /** A metric has one day for each unit: the id is the unit's. */
    private static String dayKey(String series, long start, String unit) {
        return MetricKeyIndex.DAYS + series + MetricKeyIndex.timestampSegment(start) + "::"
                + URLEncoder.encode(String.valueOf(unit), StandardCharsets.UTF_8);
    }

    private List<MetricDatum> indexedDatapoints(String prefix, long startEpoch, long endExclusive) {
        List<MetricDatum> matching = new ArrayList<>();
        for (String key : metricKeys.keysBetween(metricKeyAccount(null), prefix, startEpoch, endExclusive)) {
            // A key deleted since the index listed it is skipped.
            metricStore.get(key).ifPresent(matching::add);
        }
        return matching;
    }

    private List<MetricDatum> scannedDatapoints(String prefix, long startEpoch, long endExclusive) {
        return metricStore.scan(k -> {
            if (!k.startsWith(prefix)) {
                return false;
            }
            String[] parts = k.split("::");
            if (parts.length < 6) {
                return false;
            }
            try {
                long ts = Long.parseLong(parts[parts.length - 2]);
                return ts >= startEpoch && ts < endExclusive;
            } catch (NumberFormatException e) {
                return false;
            }
        });
    }

    /**
     * One page of {@code GetMetricData}: at most {@code maxDatapoints} datapoints over all queries together, taken in
     * the order {@code scanBy} names, newest first for {@code TimestampDescending} and when it is null, oldest first
     * for {@code TimestampAscending}. {@code maxDatapoints} outside 1 to 100,800 is read as an omitted one. The first
     * page lists every query, a later one only those it holds datapoints of. A result is {@code PartialData} while
     * datapoints of it are left for a later page.
     */
    public PaginatedResult<MetricDataResult> getMetricData(
            List<MetricDataQuery> queries,
            Instant startTime,
            Instant endTime,
            String scanBy,
            Integer maxDatapoints,
            String nextToken,
            String region) {
        if (scanBy != null && !SCAN_BY.contains(scanBy)) {
            throw SmithyValidationErrors.validationError(SmithyValidationErrors.notInEnum(scanBy, "scanBy", SCAN_BY));
        }
        boolean ascending = "TimestampAscending".equals(scanBy);
        MetricMath plan = metricMath(queries);
        if (insightRuleMetrics != null) {
            plan.insightRules().forEach(rule -> insightRuleMetrics.requireReportAccess(rule, region));
        }
        List<MetricDataResult> results = metricMathData(plan, startTime, endTime, region);
        List<ResultDatapoint> datapoints = new ArrayList<>();
        for (int index = 0; index < results.size(); index++) {
            MetricDataResult result = results.get(index);
            for (int point = 0; point < result.timestamps().size(); point++) {
                Instant timestamp = result.timestamps().get(point);
                datapoints.add(new ResultDatapoint(datapointCursor(timestamp, index, ascending), index, timestamp,
                        result.values().get(point)));
            }
        }
        int limit = maxDatapoints == null || maxDatapoints < 1 || maxDatapoints > MAX_DATAPOINTS
                ? MAX_DATAPOINTS : maxDatapoints;
        PaginatedResult<ResultDatapoint> page = Pagination.paginate(datapoints, ResultDatapoint::cursor, limit,
                nextToken, metricDataTokenScope(queries, startTime, endTime, ascending, region),
                token -> new AwsException("InvalidNextToken", "Invalid NextToken : " + token, 400));

        boolean firstPage = nextToken == null || nextToken.isEmpty();
        Map<Integer, List<ResultDatapoint>> onPage = page.items().stream()
                .collect(Collectors.groupingBy(ResultDatapoint::result));
        List<MetricDataResult> pageResults = new ArrayList<>();
        for (int index = 0; index < results.size(); index++) {
            List<ResultDatapoint> own = onPage.getOrDefault(index, List.of());
            if (!firstPage && own.isEmpty()) {
                continue;
            }
            MetricDataResult result = results.get(index);
            boolean partial = false;
            if (page.nextToken() != null && !result.timestamps().isEmpty()) {
                Instant last = ascending ? result.timestamps().getLast() : result.timestamps().getFirst();
                partial = datapointCursor(last, index, ascending).compareTo(page.items().getLast().cursor()) > 0;
            }
            pageResults.add(new MetricDataResult(result.id(), result.label(),
                    own.stream().map(ResultDatapoint::timestamp).toList(),
                    own.stream().map(ResultDatapoint::value).toList(),
                    partial ? "PartialData" : result.statusCode()));
        }
        return new PaginatedResult<>(pageResults, page.nextToken());
    }

    /** A datapoint of the result at index {@code result}, at the place {@code cursor} gives it over all pages. */
    private record ResultDatapoint(String cursor, int result, Instant timestamp, double value) {}

    private static String datapointCursor(Instant timestamp, int result, boolean ascending) {
        long second = timestamp.getEpochSecond();
        return String.format("%020d:%05d", ascending ? second : Long.MAX_VALUE - second, result);
    }

    /** Binds a token to the queries, time range and order it continues, so another request's token is refused. */
    private String metricDataTokenScope(List<MetricDataQuery> queries, Instant startTime, Instant endTime,
                                        boolean ascending, String region) {
        ArrayNode scope = MAPPER.createArrayNode();
        scope.add(accountId()).add(region).add(String.valueOf(startTime)).add(String.valueOf(endTime)).add(ascending);
        for (MetricDataQuery query : queries) {
            ArrayNode member = scope.addArray().add(query.id()).add(query.expression()).add(query.label())
                    .add(query.returnData()).add(query.period()).add(query.accountId());
            MetricStat stat = query.metricStat();
            if (stat != null) {
                member.add(stat.namespace()).add(stat.metricName()).add(stat.period()).add(stat.stat())
                        .add(stat.unit());
                appendMetricDimensions(member, stat.dimensions());
            }
        }
        return "cloudwatch-get-metric-data-" + Digests.sha256Hex(scope.toString());
    }

    private MetricMath metricMath(List<MetricDataQuery> queries) {
        for (MetricDataQuery query : queries) {
            if (query != null && query.accountId() != null
                    && !query.accountId().equals(regionResolver.getAccountId())) {
                throw CloudWatchMetricsException.invalidParameterValue(
                        "Cross-account metric math is not currently supported.");
            }
        }
        MetricMath plan = new MetricMath(queries);
        plan.quotaMetrics().forEach(CloudWatchMetricsService::quotaFor);
        return plan;
    }

    /** The operators that the PutMetricAlarm reference keeps for alarms based on anomaly detection models. */
    private static final List<String> BAND_OPERATORS = List.of("LessThanLowerOrGreaterThanUpperThreshold",
            "LessThanLowerThreshold", "GreaterThanUpperThreshold");

    /** Metrics Insights SQL is stored for contributor metadata; it is not an arithmetic metric expression. */
    static boolean hasMetricsInsightsQuery(MetricAlarm alarm) {
        return alarm.getMetrics().stream().filter(Objects::nonNull)
                .anyMatch(query -> query.expression() != null
                        && query.expression().stripLeading().matches("(?is)SELECT\\b.*"));
    }

    MetricMath alarmMath(MetricAlarm alarm) {
        MetricMath plan = metricMath(queries(alarm.getMetrics()));
        plan.alarmPeriod(bandOf(alarm, plan));
        return plan;
    }

    /** Refuses queries that are no metric math: an expression that can't be read or names a query there isn't. */
    void requireMath(List<AlarmMetricDataQuery> metrics) {
        metricMath(queries(metrics));
    }

    private static List<MetricDataQuery> queries(List<AlarmMetricDataQuery> metrics) {
        List<MetricDataQuery> queries = new ArrayList<>();
        for (AlarmMetricDataQuery query : metrics) {
            if (query == null) {
                throw CloudWatchMetricsException.invalidParameterValue("Metric queries cannot be null.");
            }
            MetricStat stat = null;
            if (query.metricStat() != null) {
                AlarmMetricDataQuery.MetricStat supplied = query.metricStat();
                AlarmMetricDataQuery.Metric metric = supplied.metric();
                if (metric == null) {
                    throw CloudWatchMetricsException.invalidParameterValue("MetricStat requires a Metric.");
                }
                List<Dimension> dimensions = metric.dimensions() == null ? List.of()
                        : metric.dimensions().stream().map(dimension ->
                                new Dimension(dimension.name(), dimension.value())).toList();
                stat = new MetricStat(metric.namespace(), metric.metricName(), dimensions,
                        supplied.period() == null ? 0 : supplied.period(), supplied.stat(), supplied.unit());
            }
            queries.add(new MetricDataQuery(query.id(), stat, query.expression(), query.label(),
                    !Boolean.FALSE.equals(query.returnData()), query.period(), query.accountId()));
        }
        return queries;
    }

    /** The band of an alarm on an anomaly detection model, or null. */
    static String bandOf(MetricAlarm alarm, MetricMath plan) {
        String band = alarm.getThresholdMetricId();
        String operator = alarm.getComparisonOperator();
        boolean comparesWithBand = operator != null && BAND_OPERATORS.contains(operator);
        if (band == null || !plan.isBand(band)) {
            if (comparesWithBand) {
                throw CloudWatchMetricsException.invalidParameterValue("ComparisonOperator " + operator
                        + " is used only for alarms based on anomaly detection models.");
            }
            return null;
        }
        if (!comparesWithBand) {
            throw CloudWatchMetricsException.invalidParameterValue("The ComparisonOperator of an alarm based on an "
                    + "anomaly detection model must be one of " + String.join(", ", BAND_OPERATORS) + ".");
        }
        return band;
    }

    List<MetricDataResult> metricMathData(MetricMath plan, Instant startTime, Instant endTime, String region) {
        if (startTime == null || endTime == null || !startTime.isBefore(endTime)) {
            throw CloudWatchMetricsException.invalidParameterValue("StartTime must be before EndTime.");
        }
        return plan.evaluate(startTime, endTime, stat -> {
            Map<Instant, Double> values = new LinkedHashMap<>();
            for (Datapoint point : getMetricStatistics(stat.namespace(), stat.metricName(), stat.dimensions(),
                    startTime, endTime, stat.period(), List.of(stat.stat()), stat.unit(), region)) {
                values.put(point.timestamp(), resolveStatValue(point, stat.stat()));
            }
            return values;
        }, stat -> quotaValue(stat, region), (rule, metric, from, period) -> insightRuleMetrics == null ? Map.of()
                : insightRuleMetrics.metric(rule, metric, from, endTime, period, region));
    }

    /**
     * The quota {@code SERVICE_QUOTA(metric)} reads: the one whose Service Quotas
     * {@code UsageMetric} is this metric, namespace, name and dimensions alike. The function takes
     * "TS that is a usage metric" and "Returns the service quota for the given usage metric"
     * (CloudWatch User Guide, "Using metric math"). A metric no quota in Floci's catalog uses is
     * refused, since there is no quota to return.
     */
    private static ServiceQuotasService.QuotaReference quotaFor(MetricStat metric) {
        Map<String, String> dimensions = new LinkedHashMap<>();
        if (metric.dimensions() != null) {
            metric.dimensions().forEach(dimension -> dimensions.put(dimension.name(), dimension.value()));
        }
        return ServiceQuotasService.quotaForUsageMetric(metric.namespace(), metric.metricName(), dimensions)
                .orElseThrow(() -> CloudWatchMetricsException.invalidParameterValue(
                        "SERVICE_QUOTA requires a usage metric that a service quota tracks; no quota in "
                                + "Floci's Service Quotas catalog has the usage metric " + metric.namespace()
                                + " " + metric.metricName() + " " + dimensions + "."));
    }

    private double quotaValue(MetricStat metric, String region) {
        ServiceQuotasService.QuotaReference quota = quotaFor(metric);
        if (serviceQuotas == null) {
            throw CloudWatchMetricsException.invalidParameterValue("The Service Quotas reader is unavailable.");
        }
        return JsonNodes.asDouble(serviceQuotas.getServiceQuota(quota.serviceCode(), quota.quotaCode(), region,
                        regionResolver.getAccountId())
                .path("Quota").path("Value"), Double.NaN);
    }

    /** Shared with {@link AlarmEvaluator}, which resolves the same statistic against
     * freshly-fetched datapoints when evaluating an alarm's threshold. */
    public static double resolveStatValue(Datapoint dp, String stat) {
        return switch (stat) {
            case "Average" -> dp.average();
            case "Sum" -> dp.sum();
            case "Minimum" -> dp.minimum();
            case "Maximum" -> dp.maximum();
            case "SampleCount" -> dp.sampleCount();
            default -> {
                if (MetricPercentiles.isExtended(stat)) {
                    Double value = dp.extendedStatistics().get(stat);
                    if (value == null) {
                        throw CloudWatchMetricsException.invalidParameterValue(
                                "Percentile requires recoverable nonnegative samples.");
                    }
                    yield value;
                }
                yield dp.average();
            }
        };
    }

    /**
     * The members of a PutMetricAlarm request, as it sends them, that the alarm built from it does not keep as sent:
     * its {@code EvaluationInterval} and PromQL criteria, integers of any size, and which of
     * {@link #PROMQL_EXCLUDED_MEMBERS} it set, by their names on the wire.
     */
    public record AlarmEvaluation(BigInteger interval, PromQlCriteria promQl, Set<String> members) {

        public static final AlarmEvaluation NONE = new AlarmEvaluation(null, null, Set.of());

        public AlarmEvaluation {
            members = Set.copyOf(members);
        }
    }

    /** {@code EvaluationCriteria.PromQLCriteria} as a request sends it. */
    public record PromQlCriteria(String query, BigInteger pendingPeriod, BigInteger recoveryPeriod) {}

    /**
     * The PutMetricAlarm members a PromQL alarm cannot carry, in the order the API lists them: the reference names
     * all but {@code EvaluationWindow}, which it says no alarm based on a PromQL query can use.
     */
    public static final List<String> PROMQL_EXCLUDED_MEMBERS = List.of("MetricName", "Namespace", "Statistic",
            "ExtendedStatistic", "Dimensions", "Period", "Unit", "EvaluationPeriods", "DatapointsToAlarm", "Threshold",
            "ComparisonOperator", "Metrics", "ThresholdMetricId", "EvaluationWindow");

    /**
     * Creates or updates a metric alarm. An update keeps the alarm's state, so composite alarms
     * above it are not evaluated: one set with SetAlarmState returns to its actual state only once
     * a child changes state.
     */
    public synchronized void putMetricAlarm(MetricAlarm alarm, String region) {
        putMetricAlarm(alarm, region, AlarmEvaluation.NONE);
    }

    /** As {@link #putMetricAlarm(MetricAlarm, String, AlarmEvaluation)}, for a request with no PromQL criteria. */
    public synchronized void putMetricAlarm(MetricAlarm alarm, String region, BigInteger evaluationInterval) {
        putMetricAlarm(alarm, region, new AlarmEvaluation(evaluationInterval, null, Set.of()));
    }

    /**
     * Creates or updates a metric alarm, a PromQL alarm when the request carries PromQL criteria. What the model
     * constrains is checked first, the alarm name, the criteria and the interval together, then what AWS refuses
     * beyond it, as it answers: an interval needs criteria, criteria refuse the members of an alarm on a metric and
     * need an interval of 10, 20, 30 or a multiple of 60. A new PromQL alarm is in {@code OK}, as the PutMetricAlarm
     * reference says, with the reason AWS gives it.
     */
    public synchronized void putMetricAlarm(MetricAlarm alarm, String region, AlarmEvaluation evaluation) {
        PromQlCriteria promQl = evaluation.promQl();
        BigInteger interval = evaluation.interval();
        List<String> violations = new ArrayList<>();
        violations.add(alarmNameViolation(alarm.getAlarmName()));
        if (promQl != null) {
            violations.add(promQl.query() == null ? SmithyValidationErrors.notNull("evaluationCriteria.promQLCriteria.query")
                    : SmithyValidationErrors.lengthOutOfRange("evaluationCriteria.promQLCriteria.query",
                            promQl.query(), 1, 10000));
            violations.add(rangeViolation("evaluationCriteria.promQLCriteria.pendingPeriod", promQl.pendingPeriod(),
                    0, 86400));
            violations.add(rangeViolation("evaluationCriteria.promQLCriteria.recoveryPeriod",
                    promQl.recoveryPeriod(), 0, 86400));
        }
        violations.add(rangeViolation("evaluationInterval", interval, 10, 3600));
        violations.removeIf(Objects::isNull);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationError(violations);
        }
        if (promQl == null) {
            rejectEvaluationInterval(interval);
            rejectSingleMetricMembers(evaluation.members());
        } else {
            asPromQlAlarm(alarm, promQl, interval, evaluation.members());
        }
        if (alarm.getStatistic() != null && !alarm.getStatistic().isBlank()
                && alarm.getExtendedStatistic() != null && !alarm.getExtendedStatistic().isBlank()) {
            throw new AwsException("ValidationError",
                    "PutMetricAlarm request can not be made with both Statistic and ExtendedStatistic parameters. "
                            + "Only one of them should be present", 400);
        }
        if (!alarm.getMetrics().isEmpty() && !hasMetricsInsightsQuery(alarm)) {
            alarmMath(alarm);
        }
        if (alarm.getExtendedStatistic() != null && alarm.getExtendedStatistic().startsWith("p")) {
            MetricPercentiles.percentile(alarm.getExtendedStatistic());
        }
        String lowSampleCount = alarm.getEvaluateLowSampleCountPercentile();
        if (lowSampleCount != null && !MetricPercentiles.EVALUATE.equals(lowSampleCount)
                && !MetricPercentiles.IGNORE.equals(lowSampleCount)) {
            throw CloudWatchMetricsException.invalidParameterValue(
                    "EvaluateLowSampleCountPercentile must be evaluate or ignore.");
        }
        Alarm previous = alarmStore.get(region + "::" + alarm.getAlarmName()).orElse(null);
        if (alarm.promQlCriteria() != null) {
            if (previous == null) {
                alarm.setStateValue("OK");
                alarm.setStateReason(PromQlAlarmContributors.NONE_IN_ALARM);
            } else if (previous instanceof MetricAlarm before && before.promQlCriteria() != null) {
                // The update keeps the alarm's state, so it keeps the contributors that state stands on.
                alarm.setContributors(before.getContributors());
            }
        }
        alarm.setRevision(UUID.randomUUID().toString());
        putAlarm(alarm, region);
        if (previous == null) {
            evaluateComposites(region, Set.of(alarm.getAlarmName()));
        }
    }

    /**
     * Refuses an {@code EvaluationInterval} on an alarm without PromQL criteria, as AWS answers it: "EvaluationCriteria
     * is required when EvaluationInterval is specified". Public for the CloudFormation provisioner.
     */
    public static void rejectEvaluationInterval(BigInteger interval) {
        if (interval != null) {
            throw new AwsException("ValidationError", "EvaluationCriteria is required when EvaluationInterval is specified",
                    400);
        }
    }

    /**
     * The members of a single-metric alarm, in the order the API lists them, that a metric math alarm's
     * {@code Metrics} replaces: the PutMetricAlarm reference says a request with {@code Metrics} cannot include them.
     */
    private static final List<String> SINGLE_METRIC_MEMBERS = List.of("MetricName", "Namespace", "Statistic",
            "ExtendedStatistic", "Dimensions", "Period", "Unit");

    /** Refuses the first single-metric member a request sets beside {@code Metrics}, as AWS words it. */
    private static void rejectSingleMetricMembers(Set<String> members) {
        if (!members.contains("Metrics")) {
            return;
        }
        SINGLE_METRIC_MEMBERS.stream().filter(members::contains).findFirst().ifPresent(member -> {
            throw new AwsException("ValidationError", member + " should not be set if list of Metrics is set.", 400);
        });
    }

    /**
     * Makes {@code alarm} the PromQL alarm its criteria describe, refusing what AWS refuses with them: the members a
     * PromQL alarm cannot carry, by their names in the model, then a missing interval, then one AWS does not take.
     */
    private static void asPromQlAlarm(MetricAlarm alarm, PromQlCriteria promQl, BigInteger interval,
                                      Set<String> members) {
        List<String> unnecessary = PROMQL_EXCLUDED_MEMBERS.stream().filter(members::contains)
                .map(member -> Character.toLowerCase(member.charAt(0)) + member.substring(1)).toList();
        if (!unnecessary.isEmpty()) {
            throw new AwsException("ValidationError",
                    "Unnecessary parameters provided for Alarm configured on PromQL Criteria: " + unnecessary, 400);
        }
        if (interval == null) {
            throw new AwsException("ValidationError",
                    "EvaluationInterval is required when EvaluationCriteria is specified", 400);
        }
        int seconds = interval.intValueExact();
        if (seconds != 10 && seconds != 20 && seconds != 30 && seconds % 60 != 0) {
            throw new AwsException("ValidationError", "EvaluationInterval must be 10, 20, 30 or a multiple of 60", 400);
        }
        alarm.setEvaluationCriteria(new AlarmEvaluationCriteria(new AlarmPromQlCriteria(promQl.query(),
                promQl.pendingPeriod() == null ? null : promQl.pendingPeriod().intValueExact(),
                promQl.recoveryPeriod() == null ? null : promQl.recoveryPeriod().intValueExact())));
        alarm.setEvaluationInterval(seconds);
        // What the request handlers default for an alarm on a metric, which the request did not set.
        alarm.setPeriod(null);
        alarm.setEvaluationPeriods(0);
        alarm.setDimensions(new ArrayList<>());
    }

    /** The violation of a range constraint on {@code value}, an integer of any size, or null for none or no value. */
    private static String rangeViolation(String path, BigInteger value, long min, long max) {
        if (value == null) {
            return null;
        }
        if (value.compareTo(BigInteger.valueOf(min)) < 0) {
            return SmithyValidationErrors.valueTooSmall(path, value.toString(), min);
        }
        if (value.compareTo(BigInteger.valueOf(max)) > 0) {
            return SmithyValidationErrors.valueTooLarge(path, value.toString(), max);
        }
        return null;
    }

    public void putCompositeAlarm(CompositeAlarm alarm, String region) {
        putCompositeAlarm(alarm, region, true);
    }

    public synchronized void putCompositeAlarm(CompositeAlarm alarm, String region, boolean replaceExisting) {
        if (!replaceExisting && alarmStore.get(region + "::" + alarm.getAlarmName()).isPresent()) {
            throw new AwsException("AlreadyExists", "Alarm already exists: " + alarm.getAlarmName(), 400);
        }
        Set<String> references = alarmReferences(alarm, region);
        if (references.size() > 100) {
            throw new AwsException("LimitExceeded", "AlarmRule references more than 100 child alarms", 400);
        }
        List<CompositeAlarm> existing = describeCompositeAlarms(null, null, region);
        for (String reference : references) {
            long parents = existing.stream().filter(parent -> !parent.getAlarmName().equals(alarm.getAlarmName()))
                    .filter(parent -> alarmReferences(parent, region).contains(reference))
                    .count();
            if (parents >= 150) {
                throw new AwsException("LimitExceeded", "An alarm can be referenced by at most 150 composite alarms", 400);
            }
        }
        Map<String, Alarm> alarms = alarmIndex(region);
        List<String> missing = references.stream().filter(reference -> !alarms.containsKey(reference)).toList();
        if (!missing.isEmpty()) {
            throw new AwsException("ValidationError", "Could not save the composite alarm as alarms " + missing
                    + " in the alarm rule do not exist", 400);
        }
        boolean created = alarmStore.get(region + "::" + alarm.getAlarmName()).isEmpty();
        putAlarm(alarm, region);
        evaluateComposites(region, Set.of(), alarm.getAlarmName(), created);
    }

    /** The ARN of each alarm the rule names, in the order it first names them. */
    private Set<String> alarmReferences(CompositeAlarm alarm, String region) {
        return CompositeAlarmRule.parse(alarm.getAlarmRule()).references().stream()
                .map(reference -> AwsArnUtils.isArn(reference) ? reference
                        : regionResolver.buildArn("cloudwatch", region, CloudWatchResourceType.ALARM.prefix() + reference))
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /** The violation of the alarm name's constraints, or null for a name that meets them. */
    private static String alarmNameViolation(String name) {
        String violation = name == null ? SmithyValidationErrors.notNull("alarmName")
                : SmithyValidationErrors.lengthOutOfRange("alarmName", name, 1, 255);
        if (violation == null && name.isBlank()) {
            violation = SmithyValidationErrors.lengthTooShort("alarmName", name, 1);
        }
        return violation;
    }

    private void putAlarm(Alarm alarm, String region) {
        String name = alarm.getAlarmName();
        String violation = alarmNameViolation(name);
        if (violation != null) {
            throw SmithyValidationErrors.validationError(violation);
        }
        Alarm previous = alarmStore.get(region + "::" + name).orElse(null);
        ObjectNode before = previous == null ? null : snapshot(previous);
        long now = clock.instant().getEpochSecond();
        if (previous != null) {
            if (!previous.getClass().equals(alarm.getClass())) {
                throw new AwsException("ValidationError", "An alarm of another type already has this name", 400);
            }
            alarm.setStateValue(previous.getStateValue());
            alarm.setStateReason(previous.getStateReason());
            alarm.setStateReasonData(previous.getStateReasonData());
            alarm.setStateUpdatedTimestamp(previous.getStateUpdatedTimestamp());
            alarm.setStateTransitionedTimestamp(previous.getStateTransitionedTimestamp());
            alarm.setTags(new HashMap<>(previous.getTags()));
        } else {
            alarm.setStateUpdatedTimestamp(now);
            alarm.setStateTransitionedTimestamp(now);
        }
        if (alarm.getAlarmArn() == null) {
            alarm.setAlarmArn(regionResolver.buildArn("cloudwatch", region, CloudWatchResourceType.ALARM.prefix() + name));
        }
        alarm.setRegion(region);
        alarm.setAlarmConfigurationUpdatedTimestamp(now);
        alarmStore.put(region + "::" + name, alarm);
        ObjectNode after = snapshot(alarm);
        ObjectNode data = MAPPER.createObjectNode().put("version", "1.0");
        if (before == null) {
            data.put("type", "Create").set("createdAlarm", after);
            recordHistory(alarm, region, "ConfigurationUpdate", createdSummary(name), data);
        } else {
            data.put("type", "Update").set("updatedAlarm", after);
            ObjectNode original = data.putObject("originalUpdatedFields");
            Set<String> fields = new LinkedHashSet<>();
            before.propertyNames().iterator().forEachRemaining(fields::add);
            after.propertyNames().iterator().forEachRemaining(fields::add);
            for (String field : fields) {
                if (!Objects.equals(before.get(field), after.get(field))) {
                    original.set(field, before.has(field) ? before.get(field) : NullNode.getInstance());
                }
            }
            recordHistory(alarm, region, "ConfigurationUpdate", "Alarm \"" + name + "\" updated", data);
        }
        LOG.infov("Put {0}: {1} in {2}", alarm.getClass().getSimpleName(), name, region);
    }

    /** The alarm as history items show it: AWS's timestamp strings, without state reasons, tags or Floci's bookkeeping. */
    private static ObjectNode snapshot(Alarm alarm) {
        ObjectNode node = MAPPER.valueToTree(alarm);
        node.remove(List.of("region", "tags", "stateReason", "stateReasonData", "alarmType",
                "stateTransitionedTimestamp", "stateForcedTimestamp", "evaluationState", "contributors", "lastEvaluatedAt", "revision"));
        node.put("alarmConfigurationUpdatedTimestamp", AlarmSnsNotifier.TIMESTAMP_FORMAT.format(
                Instant.ofEpochSecond(alarm.getAlarmConfigurationUpdatedTimestamp())));
        node.put("stateUpdatedTimestamp", AlarmSnsNotifier.TIMESTAMP_FORMAT.format(
                Instant.ofEpochSecond(alarm.getStateUpdatedTimestamp())));
        return node;
    }

    /** The metric alarms of the caller's account. */
    public List<MetricAlarm> allAlarms() {
        return alarmStore.scan(k -> true).stream().filter(MetricAlarm.class::isInstance)
                .map(MetricAlarm.class::cast).toList();
    }

    /**
     * The metric alarms of every account, each with the account that owns it, for the evaluator,
     * which runs outside any request and so has no account of its own.
     */
    public List<AccountAwareStorageBackend.AccountEntry<MetricAlarm>> metricAlarmsInEveryAccount() {
        List<AccountAwareStorageBackend.AccountEntry<MetricAlarm>> alarms = new ArrayList<>();
        for (AccountAwareStorageBackend.AccountEntry<Alarm> entry : AccountAwareStorageBackend.entriesInEveryAccount(
                alarmStore, regionResolver.getDefaultAccountId(), k -> true)) {
            if (entry.value() instanceof MetricAlarm alarm) {
                alarms.add(new AccountAwareStorageBackend.AccountEntry<>(entry.accountId(), entry.key(), alarm));
            }
        }
        return alarms;
    }

    /**
     * Reads current action settings after metric evaluation. Handlers run outside this monitor;
     * disabling actions does not cancel work already admitted by this lookup.
     */
    public synchronized Optional<MetricAlarm> enabledMetricAlarm(String name, String region) {
        Alarm current = alarmStore.get(region + "::" + name).orElse(null);
        if (current instanceof MetricAlarm alarm && alarm.isActionsEnabled()) {
            return Optional.of(alarm);
        }
        return Optional.empty();
    }

    public List<MetricAlarm> describeAlarms(List<String> names, String prefix, String region) {
        return matchingAlarms(names, prefix, region).stream().filter(MetricAlarm.class::isInstance)
                .map(MetricAlarm.class::cast).toList();
    }

    /**
     * The DescribeAlarmsForMetric members: the metric by namespace, name and dimensions, and a null statistic,
     * extended statistic, period or unit when the request leaves that filter out.
     */
    public record MetricAlarmFilter(String namespace, String metricName, List<Dimension> dimensions, String statistic,
                                    String extendedStatistic, Integer period, String unit) {}

    /**
     * The alarms on one metric, by name: only standard alarms, so none defined with {@code Metrics} or with a
     * PromQL query, and no composite alarm. The metric is its namespace, name and whole set of dimensions; an
     * alarm on the same name with other dimensions watches another metric.
     */
    public List<MetricAlarm> describeAlarmsForMetric(MetricAlarmFilter filter, String region) {
        Set<Dimension> dimensions = Set.copyOf(filter.dimensions());
        return matchingAlarms(List.of(), null, region).stream()
                .filter(MetricAlarm.class::isInstance).map(MetricAlarm.class::cast)
                .filter(alarm -> alarm.getMetrics().isEmpty() && alarm.promQlCriteria() == null)
                .filter(alarm -> Objects.equals(filter.namespace(), alarm.getNamespace())
                        && Objects.equals(filter.metricName(), alarm.getMetricName())
                        && dimensions.equals(alarm.getDimensions() == null
                                ? Set.of() : Set.copyOf(alarm.getDimensions())))
                .filter(alarm -> filter.statistic() == null || filter.statistic().equals(alarm.getStatistic()))
                .filter(alarm -> filter.extendedStatistic() == null
                        || filter.extendedStatistic().equals(alarm.getExtendedStatistic()))
                .filter(alarm -> filter.period() == null || filter.period().equals(alarm.getPeriod()))
                .filter(alarm -> filter.unit() == null || filter.unit().equals(alarm.getUnit()))
                .sorted(Comparator.comparing(MetricAlarm::getAlarmName))
                .toList();
    }

    /** The DescribeAlarms members that choose the alarms it lists: a null string or an empty list when left out. */
    public record AlarmFilter(List<String> alarmNames, String alarmNamePrefix, List<String> alarmTypes,
                              String stateValue, String actionPrefix, String childrenOfAlarmName,
                              String parentsOfAlarmName) {}

    /** The metric and composite alarms one DescribeAlarms page lists, and the token of the next page, if any. */
    public record DescribedAlarms(List<MetricAlarm> metricAlarms, List<CompositeAlarm> compositeAlarms,
                                  String nextToken) {}

    /**
     * The alarms a DescribeAlarms request lists: the kinds {@code AlarmTypes} names, metric alarms when it
     * names none, narrowed by name, by {@code StateValue} and by {@code ActionPrefix}, which an alarm, OK or
     * insufficient-data action may start with. {@code ChildrenOfAlarmName} lists instead the alarms a
     * composite alarm's rule names, and {@code ParentsOfAlarmName} the composite alarms whose rules name the
     * alarm; neither lists the alarm it names, and either one is refused with any other member except
     * {@code MaxRecords} and {@code NextToken}. The alarms of every kind come back together in name order, at
     * most {@code maxRecords} of them, 50 when it is null. AWS never refuses a DescribeAlarms {@code NextToken}: one it
     * did not issue lists the first page, as does a token Floci issued for a request with other filters here.
     */
    public DescribedAlarms describeAlarms(AlarmFilter filter, String region) {
        validate(filter, null);
        List<Alarm> alarms = describedAlarms(filter, region);
        return new DescribedAlarms(
                alarms.stream().filter(MetricAlarm.class::isInstance).map(MetricAlarm.class::cast).toList(),
                alarms.stream().filter(CompositeAlarm.class::isInstance).map(CompositeAlarm.class::cast).toList(), null);
    }

    public DescribedAlarms describeAlarms(AlarmFilter filter, Integer maxRecords, String nextToken, String region) {
        validate(filter, maxRecords);
        String namespace = "describe-alarms-" + Digests.sha256Hex(alarmFilterScope(filter, region));
        String token = nextToken != null && Pagination.tokenStartsWith(nextToken, namespace + ":") ? nextToken : null;
        PaginatedResult<Alarm> page = Pagination.paginate(describedAlarms(filter, region), Alarm::getAlarmName,
                maxRecords == null ? DESCRIBE_ALARMS_PAGE_SIZE : maxRecords, token, namespace,
                invalid -> new AwsException("InvalidNextToken", "Invalid NextToken : " + invalid, 400));
        List<Alarm> alarms = page.items();
        return new DescribedAlarms(
                alarms.stream().filter(MetricAlarm.class::isInstance).map(MetricAlarm.class::cast).toList(),
                alarms.stream().filter(CompositeAlarm.class::isInstance).map(CompositeAlarm.class::cast).toList(),
                page.nextToken());
    }

    /** The filters a DescribeAlarms token is minted for, with nulls, strings and list entries kept apart. */
    private static String alarmFilterScope(AlarmFilter filter, String region) {
        ArrayNode scope = MAPPER.createArrayNode().add(region);
        ArrayNode names = scope.addArray();
        filter.alarmNames().forEach(names::add);
        scope.add(filter.alarmNamePrefix());
        ArrayNode types = scope.addArray();
        filter.alarmTypes().forEach(types::add);
        scope.add(filter.stateValue()).add(filter.actionPrefix()).add(filter.childrenOfAlarmName())
                .add(filter.parentsOfAlarmName());
        return scope.toString();
    }

    private List<Alarm> describedAlarms(AlarmFilter filter, String region) {
        if (filter.childrenOfAlarmName() != null) {
            return childrenOf(filter.childrenOfAlarmName(), region);
        }
        if (filter.parentsOfAlarmName() != null) {
            return parentsOf(filter.parentsOfAlarmName(), region);
        }
        List<String> types = filter.alarmTypes().isEmpty() ? List.of("MetricAlarm") : filter.alarmTypes();
        String actionPrefix = filter.actionPrefix();
        return matchingAlarms(filter.alarmNames(), filter.alarmNamePrefix(), region).stream()
                .filter(alarm -> types.contains(alarm.getAlarmType()))
                .filter(alarm -> filter.stateValue() == null || filter.stateValue().equals(alarm.getStateValue()))
                .filter(alarm -> actionPrefix == null || Stream.of(alarm.getAlarmActions(), alarm.getOkActions(),
                        alarm.getInsufficientDataActions()).flatMap(List::stream)
                        .anyMatch(action -> action.startsWith(actionPrefix)))
                .toList();
    }

    /**
     * Refuses an {@code AlarmTypes}, {@code ChildrenOfAlarmName}, {@code ParentsOfAlarmName}, {@code StateValue}
     * or {@code ActionPrefix} outside its modeled shape, and a {@code MaxRecords} outside 1 to 100, all reported
     * together as Smithy does, and then ChildrenOfAlarmName or ParentsOfAlarmName given with another filter.
     */
    private static void validate(AlarmFilter filter, Integer maxRecords) {
        List<String> violations = Stream.of(
                ALARM_TYPES.containsAll(filter.alarmTypes()) ? null
                        : SmithyValidationErrors.notAllInEnum(filter.alarmTypes(), "alarmTypes", ALARM_TYPES),
                filter.childrenOfAlarmName() == null ? null : SmithyValidationErrors.lengthOutOfRange(
                        "childrenOfAlarmName", filter.childrenOfAlarmName(), 1, 255),
                filter.parentsOfAlarmName() == null ? null : SmithyValidationErrors.lengthOutOfRange(
                        "parentsOfAlarmName", filter.parentsOfAlarmName(), 1, 255),
                filter.stateValue() == null || STATE_VALUES.contains(filter.stateValue()) ? null
                        : SmithyValidationErrors.notInEnum(filter.stateValue(), "stateValue", STATE_VALUES),
                filter.actionPrefix() == null ? null
                        : SmithyValidationErrors.lengthOutOfRange("actionPrefix", filter.actionPrefix(), 1, 1024),
                maxRecords == null ? null : SmithyValidationErrors.outOfRange("maxRecords", maxRecords, 1, 100))
                .filter(Objects::nonNull).toList();
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationError(violations);
        }
        String related = filter.childrenOfAlarmName() != null ? "ChildrenOfAlarmName"
                : filter.parentsOfAlarmName() != null ? "ParentsOfAlarmName" : null;
        boolean combined = filter.childrenOfAlarmName() != null && filter.parentsOfAlarmName() != null
                || !filter.alarmNames().isEmpty() || filter.alarmNamePrefix() != null
                || !filter.alarmTypes().isEmpty() || filter.stateValue() != null || filter.actionPrefix() != null;
        if (related != null && combined) {
            throw new AwsException("ValidationError", "If you specify " + related + ", you cannot specify any other "
                    + "parameters in the request except for MaxRecords and NextToken.", 400);
        }
    }

    /** The alarms a composite alarm's rule names, by name or ARN; none for a metric alarm or a missing one. */
    private List<Alarm> childrenOf(String name, String region) {
        if (!(alarmStore.get(region + "::" + name).orElse(null) instanceof CompositeAlarm parent)) {
            return List.of();
        }
        Set<String> children = alarmReferences(parent, region);
        return alarmStore.scan(k -> k.startsWith(region + "::")).stream()
                .filter(alarm -> !alarm.getAlarmName().equals(name) && children.contains(alarm.getAlarmArn()))
                .toList();
    }

    /** The composite alarms whose rules name the alarm, by name or ARN, whether or not it still exists. */
    private List<Alarm> parentsOf(String name, String region) {
        String arn = regionResolver.buildArn("cloudwatch", region, CloudWatchResourceType.ALARM.prefix() + name);
        return alarmStore.scan(k -> k.startsWith(region + "::")).stream()
                .filter(alarm -> alarm instanceof CompositeAlarm composite && !composite.getAlarmName().equals(name)
                        && alarmReferences(composite, region).contains(arn))
                .toList();
    }

    public List<CompositeAlarm> describeCompositeAlarms(List<String> names, String prefix, String region) {
        return matchingAlarms(names, prefix, region).stream().filter(CompositeAlarm.class::isInstance)
                .map(CompositeAlarm.class::cast).toList();
    }

    private List<Alarm> matchingAlarms(List<String> names, String prefix, String region) {
        return alarmStore.scan(k -> k.startsWith(region + "::")).stream()
                .filter(a -> names == null || names.isEmpty() || names.contains(a.getAlarmName()))
                .filter(a -> prefix == null || a.getAlarmName().startsWith(prefix)).toList();
    }

    private Map<String, Alarm> alarmIndex(String region) {
        Map<String, Alarm> alarms = new HashMap<>();
        for (Alarm alarm : alarmStore.scan(k -> k.startsWith(region + "::"))) {
            alarms.put(alarm.getAlarmName(), alarm);
            alarms.put(alarm.getAlarmArn(), alarm);
        }
        return alarms;
    }

    private void evaluateComposites(String region, Set<String> changedAlarmNames) {
        evaluateComposites(region, changedAlarmNames, null, false);
    }

    /**
     * Evaluates {@code newAlarm}, a composite alarm just created or updated, and the composite alarms
     * above it and above {@code changedAlarmNames}, each after its composite children and only when
     * one of its children changed. A composite alarm on a cycle is not evaluated; those above it
     * still are. A change of state carries the reason and the triggering children CloudWatch reports.
     */
    private void evaluateComposites(String region, Set<String> changedAlarmNames, String newAlarm, boolean created) {
        if (changedAlarmNames.isEmpty() && newAlarm == null) {
            return;
        }
        Map<String, Alarm> alarms = alarmIndex(region);
        Set<String> changed = new HashSet<>(changedAlarmNames);
        for (String name : changedAlarmNames) {
            changed.add(regionResolver.buildArn("cloudwatch", region, CloudWatchResourceType.ALARM.prefix() + name));
        }
        Map<String, CompositeAlarmRule.Rule> candidates = new HashMap<>();
        for (Alarm alarm : new HashSet<>(alarms.values())) {
            if (alarm instanceof CompositeAlarm composite && !changedAlarmNames.contains(alarm.getAlarmName())) {
                candidates.put(alarm.getAlarmName(), CompositeAlarmRule.parse(composite.getAlarmRule()));
            }
        }
        Set<String> affected = new HashSet<>(changed);
        Map<String, CompositeAlarmRule.Rule> pending = new HashMap<>();
        boolean discovered;
        do {
            discovered = false;
            Iterator<Map.Entry<String, CompositeAlarmRule.Rule>> iterator = candidates.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<String, CompositeAlarmRule.Rule> next = iterator.next();
                if (next.getKey().equals(newAlarm) || next.getValue().references().stream().anyMatch(affected::contains)) {
                    pending.put(next.getKey(), next.getValue());
                    affected.add(next.getKey());
                    affected.add(alarms.get(next.getKey()).getAlarmArn());
                    iterator.remove();
                    discovered = true;
                }
            }
        } while (discovered);
        Set<String> cycles = pending.keySet().stream()
                .filter(name -> isCyclic(name, alarms)).collect(Collectors.toSet());
        if (!cycles.isEmpty()) {
            // Not evaluated, and no longer pending, so the composite alarms above them still are.
            LOG.debugv("Composite alarms on a cycle are not evaluated: {0}", cycles);
            pending.keySet().removeAll(cycles);
        }
        Function<String, String> states = reference -> {
            Alarm child = alarms.get(reference);
            return child == null ? null : child.getStateValue();
        };
        Map<String, Long> stateOrder = null;
        boolean progress;
        do {
            progress = false;
            Iterator<Map.Entry<String, CompositeAlarmRule.Rule>> iterator = pending.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<String, CompositeAlarmRule.Rule> next = iterator.next();
                boolean blocked = next.getValue().references().stream().map(alarms::get)
                        .anyMatch(child -> child != null && pending.containsKey(child.getAlarmName()));
                if (blocked) {
                    continue;
                }
                if (!next.getKey().equals(newAlarm)
                        && next.getValue().references().stream().noneMatch(changed::contains)) {
                    iterator.remove();
                    progress = true;
                    continue;
                }
                Alarm alarm = alarms.get(next.getKey());
                CompositeAlarmRule.Rule rule = next.getValue();
                boolean triggered = rule.evaluate(states);
                String state = triggered ? "ALARM" : "OK";
                if (!state.equals(alarm.getStateValue())) {
                    if (stateOrder == null) {
                        stateOrder = stateOrder(region);
                    }
                    String reason = null;
                    Long since = null;
                    if (next.getKey().equals(newAlarm)) {
                        reason = alarm.getAlarmArn() + (created ? " was created and its alarm rule evaluates to "
                                : " was updated and its new alarm rule evaluates to ") + state;
                    } else {
                        Alarm trigger = latestChangedChild(rule, alarms, changed, stateOrder);
                        if (trigger != null) {
                            reason = trigger.getAlarmArn() + " transitioned to " + trigger.getStateValue() + " at "
                                    + REASON_TIME.format(Instant.ofEpochSecond(trigger.lastTransitionTimestamp()));
                            since = orderOf(alarm, stateOrder);
                        }
                    }
                    // Only a changed child stored under another ARN, which no API call writes, fails to
                    // resolve: nothing then explains a change, so the alarm keeps its state.
                    if (reason != null) {
                        String data = triggeringAlarms(rule.agreeing(states, triggered), alarms, stateOrder, since);
                        changeState(alarm, region, state, reason, data);
                        // The transition is now the newest history entry.
                        stateOrder.put(alarm.getAlarmName(), lastHistorySequence);
                        changed.add(alarm.getAlarmName());
                        changed.add(alarm.getAlarmArn());
                    }
                }
                iterator.remove();
                progress = true;
            }
        } while (progress && !pending.isEmpty());
        if (!pending.isEmpty()) {
            // A cycle the name lookup above misses, as when an alarm is named like another's ARN.
            LOG.debugv("Composite alarm evaluation stopped with alarms still pending: {0}", pending.keySet());
        }
    }

    /** The child {@code rule} names that changed state most recently in this evaluation, or null if none resolves. */
    private static Alarm latestChangedChild(CompositeAlarmRule.Rule rule, Map<String, Alarm> alarms, Set<String> changed,
                                            Map<String, Long> stateOrder) {
        return rule.references().stream().map(alarms::get).filter(Objects::nonNull)
                .filter(child -> changed.contains(child.getAlarmName()) || changed.contains(child.getAlarmArn()))
                .max(Comparator.comparingLong(child -> orderOf(child, stateOrder))).orElse(null);
    }

    /**
     * The StateReasonData of a composite alarm's change of state: the {@code agreeing} children,
     * the one whose state is newest first, each with its state and when it took it, within what
     * StateReasonData can hold. For a change a child caused, CloudWatch lists only the children that
     * changed state after the composite alarm last did, which was at {@code since}.
     */
    private static String triggeringAlarms(Set<String> agreeing, Map<String, Alarm> alarms,
                                           Map<String, Long> stateOrder, Long since) {
        Map<String, Alarm> children = new LinkedHashMap<>();
        for (String reference : agreeing) {
            Alarm child = alarms.get(reference);
            if (child != null && (since == null || orderOf(child, stateOrder) > since)) {
                children.putIfAbsent(child.getAlarmName(), child);
            }
        }
        List<Alarm> newestFirst = new ArrayList<>(children.values());
        newestFirst.sort(Comparator.comparingLong((Alarm child) -> orderOf(child, stateOrder)).reversed());
        ObjectNode data = MAPPER.createObjectNode();
        ArrayNode list = data.putArray("triggeringAlarms");
        for (Alarm child : newestFirst) {
            ObjectNode entry = list.addObject().put("arn", child.getAlarmArn());
            entry.putObject("state").put("value", child.getStateValue()).put("timestamp",
                    AlarmSnsNotifier.TIMESTAMP_FORMAT.format(Instant.ofEpochSecond(child.lastTransitionTimestamp())));
            String serialized = data.toString();
            if (serialized.codePointCount(0, serialized.length()) > MAX_STATE_REASON_DATA) {
                list.remove(list.size() - 1);
                break;
            }
        }
        return data.toString();
    }

    /**
     * The order in which the region's alarms took their current states, as alarm history sequences:
     * each alarm's latest StateUpdate entry, or its creation if its state never changed. History
     * orders state changes to the microsecond, where alarms keep their state times to the second.
     */
    private Map<String, Long> stateOrder(String region) {
        Map<String, Long> order = new HashMap<>();
        for (AlarmHistoryItem item : historyStore.scan(k -> k.startsWith(region + "::"))) {
            if ("StateUpdate".equals(item.historyItemType())
                    || createdSummary(item.alarmName()).equals(item.historySummary())) {
                order.merge(item.alarmName(), item.sequence(), Math::max);
            }
        }
        return order;
    }

    /** Where {@code alarm} falls in {@link #stateOrder}; one whose entries aged out of history, at its last transition. */
    private static long orderOf(Alarm alarm, Map<String, Long> stateOrder) {
        Long sequence = stateOrder.get(alarm.getAlarmName());
        return sequence != null ? sequence : epochMicros(Instant.ofEpochSecond(alarm.lastTransitionTimestamp()));
    }

    private static String createdSummary(String name) {
        return "Alarm \"" + name + "\" created";
    }

    /** Changes action execution for metric and composite alarms while preserving their state and other configuration. */
    public synchronized void setAlarmActionsEnabled(List<String> alarmNames, boolean enabled, String region) {
        String violation = alarmNames == null ? SmithyValidationErrors.notNull("alarmNames")
                : SmithyValidationErrors.sizeOutOfRange("alarmNames", alarmNames.size(), 0, 100);
        if (violation != null) {
            throw SmithyValidationErrors.validationError(violation);
        }
        for (int i = 0; i < alarmNames.size(); i++) {
            String name = alarmNames.get(i);
            String path = "alarmNames.member." + (i + 1);
            violation = name == null ? SmithyValidationErrors.notNull(path)
                    : SmithyValidationErrors.lengthOutOfRange(path, name, 1, 255);
            if (violation != null) {
                throw SmithyValidationErrors.validationError(violation);
            }
        }
        for (String name : new LinkedHashSet<>(alarmNames)) {
            Alarm alarm = alarmStore.get(region + "::" + name).orElse(null);
            if (alarm != null && alarm.isActionsEnabled() != enabled) {
                Alarm updated = MAPPER.convertValue(alarm, alarm.getClass());
                updated.setActionsEnabled(enabled);
                putAlarm(updated, region);
            }
        }
    }

    /**
     * Deletes the named alarms, or none of them: CloudWatch refuses a request that names more than one
     * composite alarm, or an alarm that a composite alarm's rule names, even when the request deletes
     * that composite alarm too. Names that match no alarm are ignored.
     */
    public synchronized void deleteAlarms(List<String> alarmNames, String region) {
        List<Alarm> existing = alarmNames.stream().distinct()
                .map(name -> alarmStore.get(region + "::" + name).orElse(null)).filter(Objects::nonNull).toList();
        long composites = existing.stream().filter(CompositeAlarm.class::isInstance).count();
        if (composites > 1) {
            throw new AwsException("ValidationError", "Cannot delete [" + composites
                    + "] Composite Alarms as only one composite alarm delete is allowed in single request", 400);
        }
        Map<String, Alarm> alarms = alarmIndex(region);
        Set<String> referenced = new HashSet<>();
        for (Alarm alarm : new HashSet<>(alarms.values())) {
            if (alarm instanceof CompositeAlarm composite) {
                CompositeAlarmRule.parse(composite.getAlarmRule()).references().stream().map(alarms::get)
                        .filter(Objects::nonNull).forEach(child -> referenced.add(child.getAlarmName()));
            }
        }
        List<String> blocked = existing.stream().map(Alarm::getAlarmName).filter(referenced::contains).toList();
        if (!blocked.isEmpty()) {
            throw new AwsException("ValidationError", "Cannot delete " + String.join(",", blocked)
                    + " as there are composite alarm(s) depending on " + (blocked.size() == 1 ? "it." : "them."), 400);
        }
        for (Alarm alarm : existing) {
            ObjectNode data = MAPPER.createObjectNode().put("version", "1.0").put("type", "Delete");
            data.set("deletedAlarm", snapshot(alarm));
            recordHistory(alarm, region, "ConfigurationUpdate", "Alarm \"" + alarm.getAlarmName() + "\" deleted", data);
            alarmStore.delete(region + "::" + alarm.getAlarmName());
            contributorHistoryCounts.remove(alarm.getAlarmArn());
        }
        LOG.infov("Deleted alarms: {0} in {1}", alarmNames, region);
    }

    private boolean isCyclic(String name, Map<String, Alarm> alarms) {
        Set<String> visited = new HashSet<>();
        ArrayDeque<String> pending = new ArrayDeque<>();
        pending.add(name);
        while (!pending.isEmpty()) {
            Alarm next = alarms.get(pending.remove());
            if (next instanceof CompositeAlarm composite && visited.add(next.getAlarmName())) {
                for (String reference : CompositeAlarmRule.parse(composite.getAlarmRule()).references()) {
                    Alarm child = alarms.get(reference);
                    if (child != null && child.getAlarmName().equals(name)) {
                        return true;
                    }
                    if (child != null) {
                        pending.add(child.getAlarmName());
                    }
                }
            }
        }
        return false;
    }

    /**
     * SetAlarmState as a client calls it: the state holds until the evaluator's next evaluation period
     * ({@link AlarmEvaluator} skips the alarm for its period after this), as on AWS
     * (the hold is capped, see {@link MetricAlarm#stateHeld}).
     */
    public void forceAlarmState(String alarmName, String stateValue, String stateReason, String stateReasonData, String region) {
        setAlarmState(alarmName, stateValue, stateReason, stateReasonData, region, true);
    }

    public void setAlarmState(String alarmName, String stateValue, String stateReason, String stateReasonData, String region) {
        setAlarmState(alarmName, stateValue, stateReason, stateReasonData, region, false);
    }

    private void setAlarmState(String alarmName, String stateValue, String stateReason, String stateReasonData, String region, boolean forced) {
        List<String> states = List.of("INSUFFICIENT_DATA", "ALARM", "OK");
        if (stateValue == null || !states.contains(stateValue)) {
            throw SmithyValidationErrors.validationError(stateValue == null ? SmithyValidationErrors.notNull("stateValue")
                    : SmithyValidationErrors.notInEnum(stateValue, "stateValue", states));
        }
        if (stateReason == null) {
            throw SmithyValidationErrors.validationError(SmithyValidationErrors.notNull("stateReason"));
        }
        String reasonViolation = stateReason == null ? null
                : SmithyValidationErrors.lengthOutOfRange("stateReason", stateReason, 0, 1023);
        if (reasonViolation != null) {
            throw SmithyValidationErrors.validationError(reasonViolation);
        }
        String dataViolation = stateReasonData == null ? null
                : SmithyValidationErrors.lengthOutOfRange("stateReasonData", stateReasonData, 0, MAX_STATE_REASON_DATA);
        if (dataViolation != null) {
            throw SmithyValidationErrors.validationError(dataViolation);
        }
        if (stateReasonData != null) {
            try {
                // whitespace-only input parses to a MissingNode rather than throwing; empty stays allowed
                if (!stateReasonData.isEmpty() && MAPPER.readTree(stateReasonData).isMissingNode()) {
                    throw CloudWatchMetricsException.invalidFormat();
                }
            } catch (JacksonException e) {
                // AWS refuses non-JSON StateReasonData with an empty message
                throw CloudWatchMetricsException.invalidFormat();
            }
        }
        List<AlarmSnsNotifier.Notification> notifications = List.of();
        boolean forcedChange = false;
        synchronized (this) {
            String key = region + "::" + alarmName;
            Alarm alarm = alarmStore.get(key)
                    .orElseThrow(() -> new AwsException("ResourceNotFound", null, 404));

            long nowSeconds = clock.instant().getEpochSecond();
            if (!forced && alarm instanceof MetricAlarm held && held.stateHeld(nowSeconds)) {
                return; // a SetAlarmState landed after the evaluator read this alarm
            }
            String oldState = alarm.getStateValue();
            if (forced) {
                alarm.setStateForcedTimestamp(nowSeconds);
            }
            changeState(alarm, region, stateValue, stateReason, stateReasonData);
            if (!stateValue.equals(oldState)) {
                forcedChange = forced;
                evaluateComposites(region, Set.of(alarmName));
            }
            LOG.infov("SetAlarmState: {0} -> {1}", alarmName, stateValue);
            if (alarmSnsNotifier != null && alarm instanceof MetricAlarm metricAlarm) {
                notifications = alarmSnsNotifier.prepareTransition(metricAlarm, oldState);
            }
        }
        if (alarmSnsNotifier != null) {
            alarmSnsNotifier.publish(notifications);
        }
        if (forcedChange) {
            ForcedState change = new ForcedState(alarmName, region, stateValue);
            for (Consumer<ForcedState> listener : forcedStateListeners) {
                listener.accept(change);
            }
        }
    }

    void onForcedState(Consumer<ForcedState> listener) {
        forcedStateListeners.add(listener);
    }

    /** A client's SetAlarmState that changed an alarm's state, with the state it changed it to. */
    record ForcedState(String alarmName, String region, String stateValue) {
    }

    /**
     * What one run of a PromQL alarm's query found: the series it returned, each's attributes by its contributor id,
     * in the order it returned them, whether it returned more than were kept, or, instead, why it could not run.
     */
    record PromQlRun(Map<String, SortedMap<String, String>> returned, boolean partial, String error) {

        static PromQlRun failed(String error) {
            return new PromQlRun(Map.of(), false, error);
        }
    }

    /**
     * Applies a run of a PromQL alarm's query made at {@code now}, unless the alarm has changed since the evaluator
     * read it at {@code revision}, last evaluated at {@code previousEvaluatedAt}: PutMetricAlarm stored it again, it
     * was deleted, or another run was applied. The contributors move as
     * {@link PromQlAlarmContributors} moves them, each change recorded as an {@code AlarmContributorStateUpdate} and
     * notified to the SNS actions of its new state, as the guide's alarm actions page says PromQL alarms notify, at
     * contributor level. The alarm is in {@code ALARM} while a contributor is. A run that failed leaves the
     * contributors and the state as they were, with {@code EVALUATION_ERROR} and the failure as the state reason,
     * as {@code MetricAlarm$EvaluationState} describes it; one that returned more series than were kept is
     * {@code PARTIAL_DATA}.
     *
     * @return the contributors in {@code ALARM} after the run, or null when it was not applied
     */
    List<AlarmContributor> applyPromQlRun(String alarmName, String region, String revision,
                                          long previousEvaluatedAt, long now, PromQlRun run) {
        List<AlarmSnsNotifier.Notification> notifications = new ArrayList<>();
        List<AlarmContributor> inAlarm;
        synchronized (this) {
            String key = region + "::" + alarmName;
            if (!(alarmStore.get(key).orElse(null) instanceof MetricAlarm alarm) || alarm.promQlCriteria() == null
                    || !Objects.equals(revision, alarm.getRevision())
                    || alarm.getLastEvaluatedAt() != previousEvaluatedAt
                    || alarm.stateHeld(now / 1000)) {
                return null;
            }
            AlarmPromQlCriteria criteria = alarm.promQlCriteria();
            alarm.setLastEvaluatedAt(now);
            String state = alarm.getStateValue();
            String reason;
            if (run.error() != null) {
                alarm.setEvaluationState("EVALUATION_ERROR");
                // The error may quote the query, which may carry what XML cannot, and a reason is written in XML.
                String error = XmlBuilder.cleaned(run.error());
                reason = error.codePointCount(0, error.length()) <= 1023 ? error
                        : error.substring(0, error.offsetByCodePoints(0, 1023));
            } else {
                PromQlAlarmContributors.Outcome outcome = PromQlAlarmContributors.evaluate(alarm.getContributors(),
                        run.returned(), criteria, now);
                alarm.setContributors(outcome.contributors());
                alarm.setEvaluationState(run.partial() ? "PARTIAL_DATA" : null);
                for (PromQlAlarmContributors.Transition transition : outcome.transitions()) {
                    AlarmContributor contributor = transition.contributor();
                    ObjectNode data = MAPPER.createObjectNode().put("version", "1.0");
                    data.putObject("oldState").put("stateValue", transition.oldState());
                    data.putObject("newState").put("stateValue", transition.newState());
                    recordHistory(alarm, region, "AlarmContributorStateUpdate", "Contributor updated from "
                            + transition.oldState() + " to " + transition.newState(), data,
                            Instant.ofEpochMilli(now), contributor);
                    if (alarmSnsNotifier != null) {
                        notifications.addAll(alarmSnsNotifier.prepareContributorTransition(alarm, contributor,
                                transition.oldState()));
                    }
                }
                state = outcome.inAlarm() > 0 ? "ALARM" : "OK";
                reason = outcome.reason();
            }
            String oldState = alarm.getStateValue();
            if (!state.equals(oldState) || !reason.equals(alarm.getStateReason()) || alarm.getStateReasonData() != null) {
                changeState(alarm, region, state, reason, null);
                if (!state.equals(oldState)) {
                    evaluateComposites(region, Set.of(alarmName));
                }
            } else {
                alarmStore.put(key, alarm);
            }
            inAlarm = alarm.getContributors().stream().filter(AlarmContributor::inAlarm).toList();
        }
        if (alarmSnsNotifier != null) {
            alarmSnsNotifier.publish(notifications);
        }
        return inAlarm;
    }

    /**
     * The contributors of a multi time series alarm that are in {@code ALARM}, all of them in one page, as there are
     * at most {@value PromQlAlarmContributors#MAX_IN_ALARM}, so any token is one this never gave. A missing alarm, an
     * alarm that is not a multi time series alarm and a token are refused as AWS answers them.
     */
    public synchronized List<AlarmContributor> describeAlarmContributors(String alarmName, String nextToken,
                                                                         String region) {
        String violation = alarmNameViolation(alarmName);
        if (violation != null) {
            throw SmithyValidationErrors.validationError(violation);
        }
        Alarm alarm = alarmStore.get(region + "::" + alarmName).orElseThrow(() -> new AwsException(
                "ResourceNotFoundException", "No alarm for name " + alarmName + " was found", 404));
        if (!(alarm instanceof MetricAlarm metricAlarm) || !isMultiTimeSeries(metricAlarm)) {
            throw new AwsException("ValidationError", "Alarm " + alarmName + " is not a multi time series alarm", 400);
        }
        if (nextToken != null) {
            throw new AwsException("InvalidNextToken", "Invalid NextToken : " + nextToken, 400);
        }
        return metricAlarm.getContributors().stream().filter(AlarmContributor::inAlarm).toList();
    }

    /**
     * Whether an alarm evaluates many time series: a PromQL alarm, "Each entry in the vector result represents an
     * alarm contributor" ({@code AlarmPromQLCriteria$Query}), or one on a Metrics Insights query that groups its
     * series, as AWS answers DescribeAlarmContributors for one with no contributors yet.
     */
    private static boolean isMultiTimeSeries(MetricAlarm alarm) {
        return alarm.promQlCriteria() != null || alarm.getMetrics().stream()
                .anyMatch(query -> query.expression() != null && GROUPED_INSIGHTS_QUERY.matcher(query.expression()).find());
    }

    private void changeState(Alarm alarm, String region, String state, String reason, String reasonData) {
        String oldState = alarm.getStateValue();
        ObjectNode data = MAPPER.createObjectNode().put("version", "1.0");
        data.set("oldState", stateNode(oldState, alarm.getStateReason(), alarm.getStateReasonData()));
        data.set("newState", stateNode(state, reason, reasonData));
        Instant now = clock.instant();
        alarm.setStateValue(state);
        alarm.setStateReason(reason);
        alarm.setStateReasonData(reasonData);
        if (alarm.getStateTransitionedTimestamp() == 0) {
            // Stored before transitions were recorded: its last state update is the best known transition.
            alarm.setStateTransitionedTimestamp(alarm.getStateUpdatedTimestamp());
        }
        alarm.setStateUpdatedTimestamp(now.getEpochSecond());
        if (!state.equals(oldState)) {
            alarm.setStateTransitionedTimestamp(now.getEpochSecond());
        }
        alarmStore.put(region + "::" + alarm.getAlarmName(), alarm);
        if (!state.equals(oldState)) {
            recordHistory(alarm, region, "StateUpdate", "Alarm updated from " + oldState + " to " + state, data, now);
        }
    }

    private static ObjectNode stateNode(String value, String reason, String reasonData) {
        ObjectNode node = MAPPER.createObjectNode().put("stateValue", value).put("stateReason", reason);
        if (reasonData != null) {
            JsonNode parsed;
            try {
                parsed = MAPPER.readTree(reasonData);
            } catch (JacksonException ignored) {
                // SetAlarmState now refuses non-JSON data, but data stored before that may be text; keep it as a string.
                parsed = null;
            }
            node.set("stateReasonData", parsed == null || parsed.isMissingNode() ? StringNode.valueOf(reasonData) : parsed);
        }
        return node;
    }

    /** Called only under this service's monitor, which also guards the sequence and the prune deadline. */
    private void recordHistory(Alarm alarm, String region, String type, String summary, ObjectNode data) {
        recordHistory(alarm, region, type, summary, data, clock.instant());
    }

    /** As above, stamped with {@code now}: a state change passes the instant it gave the alarm. */
    private void recordHistory(Alarm alarm, String region, String type, String summary, ObjectNode data, Instant now) {
        recordHistory(alarm, region, type, summary, data, now, null);
    }

    /**
     * As above, about {@code contributor} of the alarm, when it is not null. An alarm keeps its newest
     * {@value #MAX_CONTRIBUTOR_HISTORY} contributor items, its older ones deleted as it goes past them by a tenth.
     */
    private void recordHistory(Alarm alarm, String region, String type, String summary, ObjectNode data, Instant now,
                               AlarmContributor contributor) {
        if (!now.isBefore(nextHistoryPrune)) {
            long cutoffMillis = now.minus(HISTORY_RETENTION).toEpochMilli();
            deleteInEveryAccount(historyStore, item -> item.timestamp() < cutoffMillis);
            nextHistoryPrune = now.plus(Duration.ofHours(1));
        }
        lastHistorySequence = Math.max(epochMicros(now), lastHistorySequence + 1);
        historyStore.put(region + "::" + String.format("%020d", lastHistorySequence),
                new AlarmHistoryItem(lastHistorySequence, alarm.getAlarmName(), alarm.getAlarmType(),
                        now.toEpochMilli(), type, summary, data.toString(),
                        contributor == null ? null : contributor.id(),
                        contributor == null ? null : contributor.attributes()));
        if (contributor != null) {
            capContributorHistory(alarm, region);
        }
    }

    /** How many alarms have their contributor items counted, which deleting an alarm or a reset forgets. */
    synchronized int countedContributorHistories() {
        return contributorHistoryCounts.size();
    }

    /**
     * Deletes an alarm's oldest contributor items beyond the newest {@value #MAX_CONTRIBUTOR_HISTORY} once it has
     * written a tenth more, so the history of an alarm whose contributors keep changing stays bounded within the 30
     * days it is kept. The count starts from the items written since the alarm was last trimmed, deleted or reset,
     * so only a trim reads the store; items an earlier run of Floci wrote are counted, and trimmed, then.
     */
    private void capContributorHistory(Alarm alarm, String region) {
        String arn = alarm.getAlarmArn();
        int count = contributorHistoryCounts.getOrDefault(arn, 0) + 1;
        if (count <= MAX_CONTRIBUTOR_HISTORY + MAX_CONTRIBUTOR_HISTORY / 10) {
            contributorHistoryCounts.put(arn, count);
            return;
        }
        List<AlarmHistoryItem> items = historyStore.scan(k -> k.startsWith(region + "::")).stream()
                .filter(item -> item.alarmContributorId() != null && item.alarmName().equals(alarm.getAlarmName()))
                .sorted(Comparator.comparingLong(AlarmHistoryItem::sequence))
                .toList();
        int excess = Math.max(0, items.size() - MAX_CONTRIBUTOR_HISTORY);
        for (AlarmHistoryItem item : items.subList(0, excess)) {
            historyStore.delete(region + "::" + String.format("%020d", item.sequence()));
        }
        contributorHistoryCounts.put(arn, items.size() - excess);
    }

    private static long epochMicros(Instant instant) {
        return instant.getEpochSecond() * 1_000_000 + instant.getNano() / 1_000;
    }

    public PaginatedResult<AlarmHistoryItem> describeAlarmHistory(String alarmName, List<String> alarmTypes,
            String historyItemType, Instant startDate, Instant endDate, Integer maxRecords, String nextToken,
            String scanBy, String region) {
        return describeAlarmHistory(alarmName, null, alarmTypes, historyItemType, startDate, endDate, maxRecords,
                nextToken, scanBy, region);
    }

    /** As above, of the one contributor {@code alarmContributorId} names, when it is not null. */
    public synchronized PaginatedResult<AlarmHistoryItem> describeAlarmHistory(String alarmName,
            String alarmContributorId, List<String> alarmTypes, String historyItemType, Instant startDate,
            Instant endDate, Integer maxRecords, String nextToken, String scanBy, String region) {
        List<String> violations = Stream.of(
                alarmName == null ? null : SmithyValidationErrors.lengthOutOfRange("alarmName", alarmName, 1, 255),
                alarmContributorId == null ? null
                        : SmithyValidationErrors.lengthOutOfRange("alarmContributorId", alarmContributorId, 1, 16),
                alarmTypes == null || HISTORY_ALARM_TYPES.containsAll(alarmTypes) ? null
                        : SmithyValidationErrors.notAllInEnum(alarmTypes, "alarmTypes", HISTORY_ALARM_TYPES),
                historyItemType == null || HISTORY_ITEM_TYPES.contains(historyItemType) ? null
                        : SmithyValidationErrors.notInEnum(historyItemType, "historyItemType", HISTORY_ITEM_TYPES),
                maxRecords == null ? null : SmithyValidationErrors.outOfRange("maxRecords", maxRecords, 1, 100),
                scanBy == null || SCAN_BY.contains(scanBy) ? null
                        : SmithyValidationErrors.notInEnum(scanBy, "scanBy", SCAN_BY))
                .filter(Objects::nonNull).toList();
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationError(violations);
        }
        if (alarmName == null && (alarmContributorId != null
                || historyItemType != null && historyItemType.startsWith("AlarmContributor"))) {
            throw new AwsException("ValidationError",
                    "Alarm name must be provided to query history for alarm contributors.", 400);
        }
        if (startDate != null && endDate != null && startDate.toEpochMilli() > endDate.toEpochMilli()) {
            throw CloudWatchMetricsException.invalidParameterValue("Start date " + HISTORY_DATE_FORMAT.format(startDate)
                    + " must be before end date " + HISTORY_DATE_FORMAT.format(endDate));
        }
        boolean ascending = "TimestampAscending".equals(scanBy);
        if (nextToken != null && Pagination.tokenStartsWith(nextToken,
                (ascending ? "alarm-history-desc" : "alarm-history-asc") + ":")) {
            return new PaginatedResult<>(List.of(), null);
        }
        List<String> types = alarmTypes == null || alarmTypes.isEmpty() ? List.of("MetricAlarm") : alarmTypes;
        long retained = clock.instant().minus(HISTORY_RETENTION).toEpochMilli();
        long start = startDate == null ? retained : Math.max(retained, startDate.toEpochMilli());
        long end = endDate == null ? Long.MAX_VALUE : endDate.toEpochMilli();
        List<AlarmHistoryItem> matching = historyStore.scan(k -> k.startsWith(region + "::")).stream()
                .filter(item -> alarmName == null || alarmName.equals(item.alarmName()))
                .filter(item -> alarmContributorId == null || alarmContributorId.equals(item.alarmContributorId()))
                .filter(item -> types.contains(item.alarmType()))
                .filter(item -> historyItemType == null || historyItemType.equals(item.historyItemType()))
                .filter(item -> item.timestamp() >= start && item.timestamp() <= end)
                .toList();
        return Pagination.paginate(matching,
                item -> String.format("%020d", ascending ? item.sequence() : Long.MAX_VALUE - item.sequence()),
                maxRecords == null ? 50 : maxRecords, nextToken, ascending ? "alarm-history-asc" : "alarm-history-desc",
                token -> new AwsException("InvalidNextToken", "Invalid NextToken : " + token, 400));
    }

    /**
     * Resolves the alarm an ARN names, or reports that nothing does.
     *
     * <p>CloudWatch's three tag operations each declare {@code ResourceNotFoundException},
     * which is a different shape from the {@code ResourceNotFound} that {@code SetAlarmState}
     * and {@code GetDashboard} declare; the SDK maps the two codes to two exception classes,
     * so the tag path uses the longer one rather than the code used elsewhere in this service.
     *
     * <p>The refusal carries no message, as AWS sends it, so it is the same whichever kind of
     * resource the ARN named. Both tag handlers route every ARN here that is not a dashboard, a metric
     * stream or a Contributor Insights rule.
     */
    private Alarm requireAlarm(String resourceArn, String region) {
        return alarmStore.scan(k -> k.startsWith(region + "::"))
                .stream()
                .filter(a -> a.getAlarmArn() != null && a.getAlarmArn().equals(resourceArn))
                .findFirst()
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", null, 404));
    }

    public synchronized Map<String, String> listTagsForResource(String resourceArn, String region) {
        return new HashMap<>(requireAlarm(resourceArn, region).getTags());
    }

    /**
     * The tags of the alarm whose ARN is {@code resourceArn} in {@code region}, held in {@code accountId}, read in
     * place, as a copy taken under the monitor its tag changes hold; none for an ARN naming no alarm that account
     * holds. IAM reads them for an {@code aws:ResourceTag} condition in the account the ARN names, whichever account
     * the request is made in.
     */
    public synchronized Map<String, String> tagsInAccount(String accountId, String resourceArn, String region) {
        return AccountAwareStorageBackend.readAllInAccount(alarmStore, accountId, k -> k.startsWith(region + "::"))
                .stream()
                .filter(a -> a.getAlarmArn() != null && a.getAlarmArn().equals(resourceArn))
                .findFirst()
                .map(Alarm::getTags)
                .<Map<String, String>>map(HashMap::new)
                .orElse(Map.of());
    }

    /**
     * Whether {@code accountId} holds the alarm {@code resourceArn} names by {@code name} in {@code region}, tagged or
     * not, read in place ({@link StoredResourceArns#holds}).
     */
    Optional<Boolean> holdsInAccount(String accountId, String resourceArn, String name, String region) {
        return StoredResourceArns.held(AccountAwareStorageBackend.readInAccount(alarmStore, accountId,
                region + "::" + name), alarm -> resourceArn.equals(alarm.getAlarmArn()));
    }

    public synchronized void tagResource(String resourceArn, Map<String, String> tags, String region) {
        Alarm alarm = requireAlarm(resourceArn, region);
        Map<String, String> previous = alarm.getTags();
        alarm.setTags(TagCommits.with(previous, tags));
        TagCommits.put(alarmStore, region + "::" + alarm.getAlarmName(), alarm, previous, alarm::setTags);
    }

    public synchronized void untagResource(String resourceArn, List<String> tagKeys, String region) {
        Alarm alarm = requireAlarm(resourceArn, region);
        Map<String, String> previous = alarm.getTags();
        alarm.setTags(TagCommits.without(previous, tagKeys));
        TagCommits.put(alarmStore, region + "::" + alarm.getAlarmName(), alarm, previous, alarm::setTags);
    }

    // ──────────────────────────── Helpers ────────────────────────────

    /** The dimensions of a metric in any order. One that is named twice with the same value counts once, as in AWS. */
    static String buildDimKey(List<Dimension> dimensions) {
        if (dimensions == null || dimensions.isEmpty()) {
            return "";
        }
        return dimensions.stream()
                .distinct()
                .sorted(Comparator.comparing(Dimension::name))
                .map(d -> d.name() + "=" + d.value())
                .collect(Collectors.joining(","));
    }

    private boolean matchesDimensions(List<Dimension> actual, List<Dimension> required) {
        for (Dimension wanted : required) {
            boolean present = false;
            if (actual != null) {
                for (Dimension candidate : actual) {
                    if (candidate.name().equals(wanted.name())
                            && (wanted.value() == null || wanted.value().equals(candidate.value()))) {
                        present = true;
                        break;
                    }
                }
            }
            if (!present) {
                return false;
            }
        }
        return true;
    }
}
