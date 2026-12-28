package io.floci.aws.services.cloudwatch.insights;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudwatch.CloudWatchResourceType;
import io.floci.aws.services.cloudwatch.insights.model.InsightContribution;
import io.floci.aws.services.cloudwatch.insights.model.InsightRule;
import io.floci.aws.services.cloudwatch.logs.LogEventsIngested;
import io.floci.aws.services.cloudwatch.logs.model.LogEvent;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsException;
import io.floci.aws.services.cloudwatch.metrics.InsightRuleMetrics;
import io.floci.aws.services.cloudwatch.metrics.InsightRuleNames;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

import static io.floci.aws.services.cloudwatch.insights.InsightRuleEvaluation.invalid;
import static io.floci.aws.services.cloudwatch.insights.InsightRuleEvaluation.unsupported;

/**
 * The Contributor Insights rules of an account's Region, except the ones a service such as DynamoDB creates. The
 * answers to a request that does not fit are AWS's, recorded in the conformance suite at
 * github.com/aws/aws-emulator-evaluation-suite, wire/cloudwatch.
 */
@ApplicationScoped
public class CloudWatchInsightRulesService implements InsightRuleMetrics, Resettable {
    private static final int DEFAULT_MAX_RULES = 100;
    private static final int MAX_TAGS = 50;
    private static final String REPORT_ACTION = "cloudwatch:GetInsightRuleReport";
    private static final int MAX_PAGE = 500;

    private final StorageBackend<String, InsightRule> rules;
    private final RegionResolver regions;
    private final LongSupplier clock;
    private final List<String> storedSchemas;
    private final int maxRules;
    private final SignedMarkers markers = new SignedMarkers();
    @Inject
    IamEnforcementFilter enforcement;
    private boolean paused;

    @Inject
    public CloudWatchInsightRulesService(StorageFactory storageFactory, RegionResolver regions, EmulatorConfig config) {
        this(storageFactory.create("cloudwatchmetrics", "cwinsightrules.json",
                new TypeReference<Map<String, InsightRule>>() {}), regions, System::currentTimeMillis,
                config.services().cloudwatchmetrics().storedInsightRuleSchemas().orElse(List.of()),
                config.services().cloudwatchmetrics().maxInsightRules());
    }

    public CloudWatchInsightRulesService(StorageBackend<String, InsightRule> rules, RegionResolver regions) {
        this(rules, regions, System::currentTimeMillis);
    }

    public CloudWatchInsightRulesService(StorageBackend<String, InsightRule> rules, RegionResolver regions,
                                        LongSupplier clock) {
        this(rules, regions, clock, List.of(), DEFAULT_MAX_RULES);
    }

    CloudWatchInsightRulesService(StorageBackend<String, InsightRule> rules, RegionResolver regions,
                                  LongSupplier clock, List<String> storedSchemas, int maxRules) {
        this.rules = rules;
        this.regions = regions;
        this.clock = clock;
        this.storedSchemas = storedSchemas.stream().map(String::strip).toList();
        this.maxRules = maxRules;
    }

    public synchronized InsightRule put(String name, String definition, String state, Boolean transformed,
                                        Map<String, String> tags, String region) {
        InsightRule previous = validated(name, definition, state, region);
        Map<String, String> selectedTags = previous == null ? validateTags(tags) : previous.tags();
        String selectedState = state;
        if (selectedState == null) {
            selectedState = previous == null ? "ENABLED" : previous.state();
        }
        InsightRule next = new InsightRule(name, arn(name, region), definition, selectedState,
                selectedTags, previous == null ? null : previous.ownerToken(),
                previous == null ? List.of() : previous.history(), Boolean.TRUE.equals(transformed));
        validateHistoryKeys(previous, next);
        requireRoom(previous, region);
        commit(next, region);
        return next;
    }

    /**
     * A stack cannot adopt an existing native rule. A replacing update keeps the logical owner's
     * token so cleanup can refuse a same-named native rule recreated after an out-of-band delete.
     */
    public synchronized InsightRule putOwned(String name, String definition, String state, Boolean transformed,
            Map<String, String> tags, Set<String> previouslyOwnedTags, String owner, boolean update,
            Consumer<InsightRule> beforeCommit, String region) {
        InsightRule previous = validated(name, definition, state, region);
        if (owner == null || owner.isEmpty()) {
            throw new IllegalArgumentException("CloudFormation owner token is required");
        }
        if (previous != null && (!update || !owner.equals(previous.ownerToken()))) {
            throw new AwsException("AlreadyExistsException", "Insight rule already exists: " + name, 400);
        }
        Map<String, String> reconciled = new LinkedHashMap<>(previous == null ? Map.of() : previous.tags());
        previouslyOwnedTags.forEach(reconciled::remove);
        reconciled.putAll(tags);
        InsightRule next = new InsightRule(name, arn(name, region), definition, state == null ? "ENABLED" : state,
                validateTags(reconciled), owner, previous == null ? List.of() : previous.history(),
                Boolean.TRUE.equals(transformed));
        validateHistoryKeys(previous, next);
        requireRoom(previous, region);
        beforeCommit.accept(previous);
        commit(next, region);
        return next;
    }

    public synchronized PaginatedResult<InsightRule> describe(Integer maximum, String token, String region) {
        int limit = maximum == null ? MAX_PAGE : maximum;
        if (limit < 1) {
            throw invalid("INVALID_MAX_RESULTS: MaxResults must be greater than 0.");
        }
        if (limit > MAX_PAGE) {
            throw invalid("INVALID_MAX_RESULTS: MaxResults must be less than or equal to " + MAX_PAGE + ".");
        }
        return Pagination.paginate(inRegion(region), InsightRule::name, limit, token, markers,
                regions.getAccountId() + ":" + region,
                ignored -> CloudWatchMetricsException.invalidNextToken("INVALID_TOKEN: Unsupported token version."));
    }

    /** Enables or disables the rules, all but the ones it answers. {@code names} is null when the request has none. */
    public synchronized List<Failure> setEnabled(List<String> names, boolean enabled, String region) {
        if (names == null) {
            throw CloudWatchMetricsException.missingParameterMessage(
                    "MISSING_RULE_STATES: The RuleStates parameter must be present.");
        }
        List<Failure> failures = new ArrayList<>();
        for (String name : names) {
            rules.get(key(region, name)).ifPresentOrElse(
                    rule -> commit(rule.withState(enabled ? "ENABLED" : "DISABLED"), region),
                    () -> failures.add(invalidName(name).orElseGet(() -> new Failure(name, "ResourceNotFoundException",
                            "RULE_NAME", "Rule " + name + " does not exist."))));
        }
        return List.copyOf(failures);
    }

    /** Deletes the rules. A name no rule has is no failure, unlike in {@link #setEnabled}. */
    public synchronized List<Failure> delete(List<String> names, String region) {
        if (names == null) {
            throw CloudWatchMetricsException.missingParameterMessage(
                    "MISSING_RULE_NAMES: The RuleNames parameter must be present.");
        }
        if (names.isEmpty()) {
            throw invalid("EMPTY_RULE_NAMES: RuleNames cannot be an empty array.");
        }
        List<Failure> failures = new ArrayList<>();
        for (String name : names) {
            if (rules.get(key(region, name)).isPresent()) {
                rules.deleteAllAtomically(Set.of(key(region, name)));
            } else {
                invalidName(name).ifPresent(failures::add);
            }
        }
        return List.copyOf(failures);
    }

    /** An earlier version took further names: a rule there is, is changed whatever its name. */
    private static Optional<Failure> invalidName(String name) {
        return InsightRuleNames.refusal(name)
                .map(refusal -> new Failure(name, "InvalidParameterException", InsightRuleNames.INVALID, refusal));
    }

    /** A rule of a batch that was left as it was, and why. */
    public record Failure(String resource, String exceptionType, String code, String description) {}

    public synchronized InsightRuleReport report(String name, Instant start, Instant end, Integer period,
                                                 Integer maximum, String order, List<String> metrics, String region) {
        InsightRule rule = find(name, region).orElseThrow(() -> invalid("RULE_NAME: " + name));
        if (InsightRuleEvaluation.of(rule).isEmpty()) {
            throw unsupported("The rule " + name + " is stored but not evaluated: Floci evaluates Count rules of "
                    + "JSON log events.");
        }
        return InsightRuleReport.create(rule, start, end, period, maximum, order, metrics,
                Instant.ofEpochMilli(clock.getAsLong()));
    }

    /**
     * "To use this metric math function, you must be signed in to an account that has both the
     * cloudwatch:GetMetricData and cloudwatch:GetInsightRuleReport permissions."
     * (https://docs.aws.amazon.com/AmazonCloudWatch/latest/monitoring/ContributorInsights-GraphReportData.html)
     */
    @Override
    public void requireReportAccess(String ruleName, String region) {
        enforcement.operationRefusal(REPORT_ACTION, arn(ruleName, region)).ifPresent(refusal -> {
            throw CloudWatchMetricsException.accessDenied(refusal);
        });
    }

    @Override
    public Map<Instant, Double> insightRuleMetric(String ruleName, String metric, Instant start, Instant end,
                                                  int periodSeconds, String region) {
        return find(ruleName, region).filter(rule -> InsightRuleEvaluation.of(rule).isPresent())
                .map(rule -> InsightRuleReport.metric(rule, metric, start, end, periodSeconds)).orElse(Map.of());
    }

    public synchronized void ingest(LogEventsIngested batch) {
        if (paused || batch.events().isEmpty()) {
            return;
        }
        String account = batch.accountId() == null || batch.accountId().isBlank()
                ? regions.getAccountId() : batch.accountId();
        AccountAwareStorageBackend<InsightRule> scoped = accountStore();
        if (scoped == null && !account.equals(regions.getAccountId())) {
            return;
        }
        List<InsightRule> candidates = scoped == null
                ? rules.scan(key -> key.startsWith(batch.region() + "::"))
                : scoped.scanForAccount(account, key -> key.startsWith(batch.region() + "::"));
        Map<String, InsightRule> changes = new LinkedHashMap<>();
        long oldest = clock.getAsLong() - 15 * 86400000L;
        List<Event> events = null;
        for (InsightRule rule : candidates) {
            InsightRuleEvaluation evaluation = InsightRuleEvaluation.of(rule).orElse(null);
            if (!"ENABLED".equals(rule.state()) || evaluation == null || !evaluation.covers(batch.logGroupName())) {
                continue;
            }
            if (events == null) {
                events = events(batch, oldest);
            }
            Map<ContributionKey, Long> counts = new LinkedHashMap<>();
            for (InsightContribution previous : rule.history()) {
                if (previous.timestamp() >= oldest) {
                    counts.put(new ContributionKey(previous.timestamp(), previous.keys()), previous.count());
                }
            }
            boolean changed = false;
            for (Event event : events) {
                List<String> keys = evaluation.contribution(event.body());
                if (!keys.isEmpty()) {
                    counts.merge(new ContributionKey(event.minute(), keys), 1L, Math::addExact);
                    changed = true;
                }
            }
            if (changed) {
                List<InsightContribution> history = counts.entrySet().stream()
                        .map(entry -> new InsightContribution(entry.getKey().timestamp(),
                                entry.getKey().keys(), entry.getValue())).toList();
                changes.put(key(batch.region(), rule.name()), rule.withHistory(history));
            }
        }
        if (!changes.isEmpty()) {
            if (scoped == null) {
                rules.putAllAtomically(changes);
            } else {
                scoped.putAllAtomicallyForAccount(account, changes);
            }
        }
    }

    /** A log event that holds a JSON object, and the start of its minute. */
    private record Event(long minute, JsonNode body) {}

    private static List<Event> events(LogEventsIngested batch, long oldest) {
        List<Event> events = new ArrayList<>();
        for (LogEvent event : batch.events()) {
            if (event.getTimestamp() >= oldest) {
                long minute = Math.floorDiv(event.getTimestamp(), 60000) * 60000;
                InsightRuleEvaluation.event(event.getMessage()).ifPresent(body -> events.add(new Event(minute, body)));
            }
        }
        return events;
    }

    private record ContributionKey(long timestamp, List<String> keys) {}

    @SuppressWarnings("unchecked")
    private AccountAwareStorageBackend<InsightRule> accountStore() {
        return rules instanceof AccountAwareStorageBackend<?> scoped
                ? (AccountAwareStorageBackend<InsightRule>) scoped : null;
    }

    public synchronized Map<String, String> listTags(String resourceArn, String region) {
        return requireArn(resourceArn, region).tags();
    }

    public synchronized void tag(String resourceArn, Map<String, String> tags, String region) {
        InsightRule rule = requireArn(resourceArn, region);
        Map<String, String> next = new LinkedHashMap<>(rule.tags());
        next.putAll(validateTags(tags));
        commit(rule.withTags(validateTags(next)), region);
    }

    public synchronized void untag(String resourceArn, List<String> keys, String region) {
        InsightRule rule = requireArn(resourceArn, region);
        Map<String, String> next = new LinkedHashMap<>(rule.tags());
        keys.forEach(next::remove);
        commit(rule.withTags(next), region);
    }

    public synchronized void deleteOwned(String resourceArn, String owner, String region) {
        InsightRule current = findArn(resourceArn, region);
        if (current == null) {
            return;
        }
        requireOwner(current, owner);
        rules.deleteAllAtomically(Set.of(key(region, current.name())));
    }

    public synchronized void restoreOwned(String name, InsightRule previous, String owner, String region) {
        InsightRule current = rules.get(key(region, name)).orElse(null);
        if (current != null) {
            requireOwner(current, owner);
        }
        if (previous == null) {
            if (current != null) {
                rules.deleteAllAtomically(Set.of(key(region, name)));
            }
        } else {
            requireOwner(previous, owner);
            commit(current == null ? previous : previous.withHistory(current.history()), region);
        }
    }

    private static void requireOwner(InsightRule rule, String owner) {
        if (owner == null || !owner.equals(rule.ownerToken())) {
            throw new AwsException("ResourceConflictException",
                    "Insight rule is no longer owned by this CloudFormation resource.", 400);
        }
    }

    private static void validateHistoryKeys(InsightRule previous, InsightRule next) {
        if (previous != null && !previous.history().isEmpty()
                && !InsightRuleEvaluation.of(previous).map(InsightRuleEvaluation::keys)
                        .equals(InsightRuleEvaluation.of(next).map(InsightRuleEvaluation::keys))) {
            throw unsupported("Changing contributor key paths after ingestion is not supported.");
        }
    }

    public static boolean isInsightRuleArn(String value) {
        if (!AwsArnUtils.isArn(value)) {
            return false;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(value);
        return "cloudwatch".equals(arn.service()) && arn.resource().startsWith(CloudWatchResourceType.INSIGHT_RULE.prefix());
    }

    public String arn(String name, String region) {
        return regions.buildArn("cloudwatch", region, CloudWatchResourceType.INSIGHT_RULE.prefix() + name);
    }

    public Optional<InsightRule> find(String name, String region) {
        return rules.get(key(region, name));
    }

    /**
     * The tags of the rule whose ARN is {@code resourceArn} in {@code region}, held in {@code accountId}, read in place
     * as a copy; none for an ARN naming no rule that account holds. IAM reads them for an {@code aws:ResourceTag}
     * condition in the account the ARN names, whichever account the request is made in.
     */
    public Map<String, String> tagsInAccount(String accountId, String resourceArn, String region) {
        return AccountAwareStorageBackend.readAllInAccount(rules, accountId, key -> key.startsWith(region + "::"))
                .stream()
                .filter(rule -> resourceArn.equals(rule.arn()))
                .findFirst()
                .map(InsightRule::tags)
                .orElse(Map.of());
    }

    /**
     * Whether {@code accountId} holds the rule {@code resourceArn} names by {@code name} in {@code region}, tagged or
     * not, read in place ({@link StoredResourceArns#holds}).
     */
    public Optional<Boolean> holdsInAccount(String accountId, String resourceArn, String name, String region) {
        return StoredResourceArns.held(AccountAwareStorageBackend.readInAccount(rules, accountId, key(region, name)),
                rule -> resourceArn.equals(rule.arn()));
    }

    private List<InsightRule> inRegion(String region) {
        return rules.scan(key -> key.startsWith(region + "::"));
    }

    private InsightRule requireArn(String resourceArn, String region) {
        InsightRule rule = findArn(resourceArn, region);
        if (rule == null) {
            // As for an alarm or a metric stream, AWS names no resource in this refusal.
            throw new AwsException("ResourceNotFoundException", null, 404);
        }
        return rule;
    }

    private InsightRule findArn(String resourceArn, String region) {
        return inRegion(region).stream()
                .filter(rule -> Objects.equals(rule.arn(), resourceArn)).findFirst().orElse(null);
    }

    private void commit(InsightRule rule, String region) {
        rules.putAllAtomically(Map.of(key(region, rule.name()), rule));
    }

    private static String key(String region, String name) {
        return region + "::" + name;
    }

    /** Checks what a request puts, and answers the rule with that name, or null. */
    private InsightRule validated(String name, String definition, String state, String region) {
        if (name == null) {
            throw CloudWatchMetricsException.missingParameterMessage(InsightRuleNames.MISSING);
        }
        InsightRule previous = rules.get(key(region, name)).orElse(null);
        if (previous == null) {
            InsightRuleNames.refusal(name).ifPresent(refusal -> {
                throw invalid(InsightRuleNames.INVALID + ": " + refusal);
            });
        }
        if (state != null && !"ENABLED".equals(state) && !"DISABLED".equals(state)) {
            throw invalid("INVALID_STATE: RuleState must be one of (ENABLED|DISABLED).");
        }
        InsightRuleEvaluation.check(definition, storedSchemas);
        return previous;
    }

    private void requireRoom(InsightRule previous, String region) {
        if (previous == null && inRegion(region).size() >= maxRules) {
            throw CloudWatchMetricsException.limitExceeded("TOTAL_RULES_EXCEEDED: Put would exceed the total rule "
                    + "limit of " + maxRules + ".");
        }
    }

    private static Map<String, String> validateTags(Map<String, String> tags) {
        if (tags == null) {
            return Map.of();
        }
        if (tags.size() > MAX_TAGS) {
            throw invalid("A rule can have at most " + MAX_TAGS + " tags.");
        }
        tags.forEach((key, value) -> {
            if (key == null || key.isEmpty() || key.length() > 128 || value == null || value.length() > 256) {
                throw invalid("Tag keys must have 1 to 128 characters and values at most 256.");
            }
        });
        return Map.copyOf(tags);
    }

    @Override
    public synchronized void beforeReset() {
        paused = true;
    }

    @Override
    public synchronized void clear() {
        // StorageFactory clears the single metadata-and-history store before invoking this hook.
    }

    @Override
    public synchronized void afterReset() {
        paused = false;
    }
}
