package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudwatch.CloudWatchResourceType;
import io.floci.aws.services.cloudwatch.logs.LogEventsIngested;
import io.floci.aws.services.cloudwatch.logs.model.LogEvent;
import io.floci.aws.services.cloudwatch.metrics.model.InsightContribution;
import io.floci.aws.services.cloudwatch.metrics.model.InsightRule;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * The Contributor Insights rules an account created in a Region, with what they counted of the log events stored since.
 * The rules a service creates are not among them. The errors and most messages are the ones AWS answers, recorded in
 * github.com/aws/aws-emulator-evaluation-suite, wire/cloudwatch.
 */
@ApplicationScoped
public class InsightRuleService implements Resettable {

    private static final String RESOURCE_PREFIX = CloudWatchResourceType.INSIGHT_RULE.prefix();
    private static final int MAX_RULES = 100;
    private static final int MAX_TAGS = 50;
    private static final int MAX_PAGE = 500;
    private static final Duration KEPT = Duration.ofDays(15);

    private final AccountAwareStorageBackend<InsightRule> rules;
    private final RegionResolver regionResolver;
    private final LongSupplier clock;
    private final List<String> storedSchemas;
    private final int maxRules;
    private final SignedMarkers markers = new SignedMarkers();
    private boolean paused;

    /** A rule of a batch that was left as it was, and why. */
    record Failure(String ruleName, String exceptionType, String code, String description) {}

    @Inject
    public InsightRuleService(StorageFactory storageFactory, RegionResolver regionResolver, EmulatorConfig config) {
        this(storageFactory, regionResolver, System::currentTimeMillis,
                config.services().cloudwatchmetrics().storedInsightRuleSchemas().orElse(List.of()),
                config.services().cloudwatchmetrics().maxInsightRules());
    }

    public InsightRuleService(StorageFactory storageFactory, RegionResolver regionResolver) {
        this(storageFactory, regionResolver, System::currentTimeMillis, List.of(), MAX_RULES);
    }

    InsightRuleService(StorageFactory storageFactory, RegionResolver regionResolver, LongSupplier clock,
                       List<String> storedSchemas, int maxRules) {
        this.rules = storageFactory.create("cloudwatchmetrics", "cwinsightrules.json",
                new TypeReference<Map<String, InsightRule>>() {});
        this.regionResolver = regionResolver;
        this.clock = clock;
        this.storedSchemas = storedSchemas.stream().map(String::strip).toList();
        this.maxRules = maxRules;
    }

    /**
     * Creates a rule, or replaces all but the tags of the one with its name. {@code state} null means enabled for a
     * new one, and leaves the state of the one there is.
     */
    synchronized InsightRule put(String name, String state, String definition, boolean applyOnTransformedLogs,
                                 Map<String, String> tags, String region) {
        InsightRule existing = checked(name, state, definition, region);
        String kept = existing == null ? "ENABLED" : existing.state();
        InsightRule next = new InsightRule(name, arn(name, region), definition, state == null ? kept : state,
                existing == null ? requireTags(tags) : existing.tags(), existing == null ? null : existing.ownerToken(),
                historyOf(existing), applyOnTransformedLogs);
        requireRoomAndKeys(existing, next, region);
        return save(next, region);
    }

    /**
     * A stack cannot adopt a rule there is. A replacing update keeps the owner's token, so its cleanup can refuse a
     * rule of the same name that was made after the stack's was deleted outside the stack.
     */
    public synchronized InsightRule putOwned(String name, String definition, String state,
                                             boolean applyOnTransformedLogs, Map<String, String> tags,
                                             Set<String> previouslyOwnedTags, String owner, boolean update,
                                             Consumer<InsightRule> beforeCommit, String region) {
        InsightRule existing = checked(name, state, definition, region);
        if (owner == null || owner.isEmpty()) {
            throw new IllegalArgumentException("CloudFormation owner token is required");
        }
        if (existing != null && (!update || !owner.equals(existing.ownerToken()))) {
            throw new AwsException("AlreadyExistsException", "Insight rule already exists: " + name, 400);
        }
        Map<String, String> reconciled = new LinkedHashMap<>(existing == null ? Map.of() : existing.tags());
        previouslyOwnedTags.forEach(reconciled::remove);
        reconciled.putAll(tags);
        InsightRule next = new InsightRule(name, arn(name, region), definition, state == null ? "ENABLED" : state,
                requireTags(reconciled), owner, historyOf(existing), applyOnTransformedLogs);
        requireRoomAndKeys(existing, next, region);
        beforeCommit.accept(existing);
        return save(next, region);
    }

    /** Checks what a request puts, and answers the rule with that name, or null. */
    private InsightRule checked(String name, String state, String definition, String region) {
        if (name == null) {
            throw CloudWatchMetricsException.missingParameterMessage(InsightRuleNames.MISSING);
        }
        InsightRule existing = rules.get(key(region, name)).orElse(null);
        if (existing == null) {
            InsightRuleNames.refusal(name).ifPresent(refusal -> {
                throw CloudWatchMetricsException.invalidParameterValue(InsightRuleNames.INVALID + ": " + refusal);
            });
        }
        if (state != null && !state.equals("ENABLED") && !state.equals("DISABLED")) {
            throw CloudWatchMetricsException.invalidParameterValue(
                    "INVALID_STATE: RuleState must be one of (ENABLED|DISABLED).");
        }
        InsightRuleEvaluation.check(definition, storedSchemas);
        return existing;
    }

    private void requireRoomAndKeys(InsightRule existing, InsightRule next, String region) {
        if (existing == null && inRegion(region).size() >= maxRules) {
            throw CloudWatchMetricsException.limitExceeded("TOTAL_RULES_EXCEEDED: Put would exceed the total rule "
                    + "limit of " + maxRules + ".");
        }
        if (existing != null && !existing.history().isEmpty()
                && !InsightRuleEvaluation.of(existing).map(InsightRuleEvaluation::keys)
                        .equals(InsightRuleEvaluation.of(next).map(InsightRuleEvaluation::keys))) {
            throw InsightRuleEvaluation.unsupported("Changing contributor key paths after ingestion is not supported.");
        }
    }

    private static List<InsightContribution> historyOf(InsightRule existing) {
        return existing == null ? List.of() : existing.history();
    }

    /** The rule with that name, or empty. */
    public Optional<InsightRule> find(String name, String region) {
        return rules.get(key(region, name));
    }

    public String arn(String name, String region) {
        return regionResolver.buildArn("cloudwatch", region, RESOURCE_PREFIX + name);
    }

    PaginatedResult<InsightRule> describe(Integer maxResults, String nextToken, String region) {
        if (maxResults != null && maxResults < 1) {
            throw CloudWatchMetricsException.invalidParameterValue(
                    "INVALID_MAX_RESULTS: MaxResults must be greater than 0.");
        }
        if (maxResults != null && maxResults > MAX_PAGE) {
            throw CloudWatchMetricsException.invalidParameterValue(
                    "INVALID_MAX_RESULTS: MaxResults must be less than or equal to " + MAX_PAGE + ".");
        }
        return Pagination.paginate(inRegion(region), InsightRule::name, maxResults == null ? MAX_PAGE : maxResults,
                nextToken, markers, regionResolver.getAccountId() + ":" + region,
                token -> CloudWatchMetricsException.invalidNextToken("INVALID_TOKEN: Unsupported token version."));
    }

    /** Enables or disables the rules, all but the ones it answers. {@code names} is null when the request has none. */
    synchronized List<Failure> setEnabled(List<String> names, boolean enabled, String region) {
        if (names == null) {
            throw CloudWatchMetricsException.missingParameterMessage(
                    "MISSING_RULE_STATES: The RuleStates parameter must be present.");
        }
        List<Failure> failures = new ArrayList<>();
        for (String name : names) {
            Optional<String> refusal = InsightRuleNames.refusal(name);
            InsightRule rule = rules.get(key(region, name)).orElse(null);
            if (rule != null) {
                // An earlier version took further names: a rule there is, is changed whatever its name.
                save(rule.withEnabled(enabled), region);
            } else if (refusal.isPresent()) {
                failures.add(invalidName(name, refusal.get()));
            } else {
                failures.add(new Failure(name, "ResourceNotFoundException", "RULE_NAME",
                        "Rule " + name + " does not exist."));
            }
        }
        return failures;
    }

    /** Deletes the rules. A name no rule has is no failure, unlike in {@link #setEnabled}. */
    synchronized List<Failure> delete(List<String> names, String region) {
        if (names == null) {
            throw CloudWatchMetricsException.missingParameterMessage(
                    "MISSING_RULE_NAMES: The RuleNames parameter must be present.");
        }
        if (names.isEmpty()) {
            throw CloudWatchMetricsException.invalidParameterValue(
                    "EMPTY_RULE_NAMES: RuleNames cannot be an empty array.");
        }
        List<Failure> failures = new ArrayList<>();
        for (String name : names) {
            if (rules.get(key(region, name)).isPresent()) {
                remove(name, region);
            } else {
                InsightRuleNames.refusal(name).ifPresent(refusal -> failures.add(invalidName(name, refusal)));
            }
        }
        return failures;
    }

    static boolean isInsightRuleArn(String arn) {
        return AwsArnUtils.resourceIfArnFor(arn, "cloudwatch")
                .filter(resource -> resource.startsWith(RESOURCE_PREFIX)).isPresent();
    }

    Map<String, String> listTagsForResource(String arn, String region) {
        return new LinkedHashMap<>(requireByArn(arn, region).tags());
    }

    synchronized void tagResource(String arn, Map<String, String> added, String region) {
        InsightRule rule = requireByArn(arn, region);
        Map<String, String> tags = new LinkedHashMap<>(rule.tags());
        tags.putAll(added);
        save(rule.withTags(requireTags(tags)), region);
    }

    synchronized void untagResource(String arn, List<String> tagKeys, String region) {
        InsightRule rule = requireByArn(arn, region);
        Map<String, String> tags = new LinkedHashMap<>(rule.tags());
        tagKeys.forEach(tags::remove);
        save(rule.withTags(tags), region);
    }

    /**
     * The tags of the rule {@code arn} names in {@code region}, held in {@code accountId}, whichever account the
     * request is made in; none for an ARN naming no rule that account holds. IAM reads them for an
     * {@code aws:ResourceTag} condition.
     */
    Map<String, String> tagsInAccount(String accountId, String arn, String region) {
        return AccountAwareStorageBackend.readAllInAccount(rules, accountId, key -> key.startsWith(region + "::"))
                .stream().filter(rule -> arn.equals(rule.arn())).findFirst().map(InsightRule::tags).orElse(Map.of());
    }

    /** Whether {@code accountId} holds the rule {@code arn} names by {@code name}: {@link StoredResourceArns#holds}. */
    Optional<Boolean> holdsInAccount(String accountId, String arn, String name, String region) {
        return StoredResourceArns.held(AccountAwareStorageBackend.readInAccount(rules, accountId, key(region, name)),
                rule -> arn.equals(rule.arn()));
    }

    public synchronized void deleteOwned(String arn, String owner, String region) {
        inRegion(region).stream().filter(rule -> rule.arn().equals(arn)).findFirst().ifPresent(rule -> {
            requireOwner(rule, owner);
            remove(rule.name(), region);
        });
    }

    /** Puts {@code previous} back, with what was counted since, or deletes the rule when it is null. */
    public synchronized void restoreOwned(String name, InsightRule previous, String owner, String region) {
        InsightRule current = find(name, region).orElse(null);
        if (current != null) {
            requireOwner(current, owner);
        }
        if (previous != null) {
            requireOwner(previous, owner);
            save(current == null ? previous : previous.withHistory(current.history()), region);
        } else if (current != null) {
            remove(name, region);
        }
    }

    private static void requireOwner(InsightRule rule, String owner) {
        if (owner == null || !owner.equals(rule.ownerToken())) {
            throw new AwsException("ResourceConflictException",
                    "Insight rule is no longer owned by this CloudFormation resource.", 400);
        }
    }

    /** Counts the events in the rules of their account and Region that are enabled and select them. */
    synchronized void ingest(LogEventsIngested batch) {
        if (paused || batch.events().isEmpty()) {
            return;
        }
        String account = batch.accountId() == null || batch.accountId().isBlank()
                ? regionResolver.getAccountId() : batch.accountId();
        long oldest = clock.getAsLong() - KEPT.toMillis();
        Map<String, InsightRule> changed = new LinkedHashMap<>();
        List<Event> events = null;
        for (InsightRule rule : rules.scanForAccount(account, key -> key.startsWith(batch.region() + "::"))) {
            InsightRuleEvaluation evaluation = InsightRuleEvaluation.of(rule).orElse(null);
            if (!rule.enabled() || evaluation == null || !evaluation.covers(batch.logGroupName())) {
                continue;
            }
            if (events == null) {
                events = events(batch, oldest);
            }
            Map<ContributionKey, Long> counts = new LinkedHashMap<>();
            for (Event event : events) {
                List<String> keys = evaluation.contribution(event.body());
                if (!keys.isEmpty()) {
                    counts.merge(new ContributionKey(event.minute(), keys), 1L, Math::addExact);
                }
            }
            if (!counts.isEmpty()) {
                changed.put(key(batch.region(), rule.name()), rule.withHistory(added(rule.history(), counts, oldest)));
            }
        }
        if (!changed.isEmpty()) {
            rules.putAllAtomicallyForAccount(account, changed);
        }
    }

    /** What {@code history} still holds since {@code oldest}, with {@code counts} added to it. */
    private static List<InsightContribution> added(List<InsightContribution> history,
                                                   Map<ContributionKey, Long> counts, long oldest) {
        Map<ContributionKey, Long> sums = new LinkedHashMap<>();
        history.stream().filter(counted -> counted.timestamp() >= oldest).forEach(counted ->
                sums.put(new ContributionKey(counted.timestamp(), counted.keys()), counted.count()));
        counts.forEach((contributor, count) -> sums.merge(contributor, count, Math::addExact));
        return sums.entrySet().stream().map(sum -> new InsightContribution(sum.getKey().timestamp(),
                sum.getKey().keys(), sum.getValue())).toList();
    }

    /** A log event that holds a JSON object, and the start of its minute. */
    private record Event(long minute, JsonNode body) {}

    private record ContributionKey(long timestamp, List<String> keys) {}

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

    @Override
    public synchronized void beforeReset() {
        paused = true;
    }

    @Override
    public synchronized void clear() {
        // The reset empties the store before it calls this.
    }

    @Override
    public synchronized void afterReset() {
        paused = false;
    }

    /** As for an alarm or a metric stream, AWS names no resource in this refusal. */
    private InsightRule requireByArn(String arn, String region) {
        String name = AwsArnUtils.parse(arn).resource().substring(RESOURCE_PREFIX.length());
        return rules.get(key(region, name)).filter(rule -> rule.arn().equals(arn))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", null, 404));
    }

    private List<InsightRule> inRegion(String region) {
        return rules.scan(key -> key.startsWith(region + "::"));
    }

    /** Writes the rule before any reader sees it: what the store refuses leaves the rule as it was. */
    private InsightRule save(InsightRule rule, String region) {
        rules.putAllAtomically(Map.of(key(region, rule.name()), rule));
        return rule;
    }

    private void remove(String name, String region) {
        rules.deleteAllAtomically(Set.of(key(region, name)));
    }

    private static Map<String, String> requireTags(Map<String, String> tags) {
        if (tags.size() > MAX_TAGS) {
            throw CloudWatchMetricsException.invalidParameterValue(
                    "A rule can have at most " + MAX_TAGS + " tags.");
        }
        tags.forEach((key, value) -> {
            if (key.isEmpty() || key.length() > 128 || value == null || value.length() > 256) {
                throw CloudWatchMetricsException.invalidParameterValue(
                        "Tag keys must have 1 to 128 characters and values at most 256.");
            }
        });
        return tags;
    }

    private static Failure invalidName(String name, String refusal) {
        return new Failure(name, "InvalidParameterException", InsightRuleNames.INVALID, refusal);
    }

    private static String key(String region, String name) {
        return region + "::" + name;
    }
}
