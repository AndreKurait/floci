package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.eventbridge.model.Rule;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What the rules did since the last AWS/Events metrics tick: the rules that an event or a schedule triggered, the
 * events that matched a rule, the target invocations, their attempts and the retries among them, the attempts that
 * were throttled, the invocations that failed for good and the events that went to a dead-letter queue or could not.
 * Each is kept for the rule, and the triggered rules and matched events also for the event bus. All but the events
 * that went to a dead-letter queue or could not are also kept for all the rules of the account's Region,
 * the dimension sets the EventBridge user guide lists. A rule on the default event bus is told by its name alone and
 * a rule on a custom event bus by its bus and name.
 */
@ApplicationScoped
public class EventBridgeMetricsActivity {

    /** A rule, or all the rules and buses of an account's Region when {@code ruleArn} is null. */
    record Subject(String accountId, String region, String ruleArn) {
    }

    /** The {@code EventBusName} and {@code RuleName} of a series; null where it has none. */
    record Dimensions(String busName, String ruleName) {
        static final Dimensions NONE = new Dimensions(null, null);
    }

    /** What one series saw within one tick. */
    record Snapshot(long triggeredRules, long matchedEvents, long invocations, long failedInvocations,
                    long invocationAttempts, long deadLetterInvocations, long retryInvocationAttempts,
                    long throttledRules, long invocationsSentToDlq, long invocationsFailedToBeSentToDlq) {

        Snapshot(long triggeredRules, long matchedEvents, long invocations, long failedInvocations) {
            this(triggeredRules, matchedEvents, invocations, failedInvocations, 0, 0);
        }

        Snapshot(long triggeredRules, long matchedEvents, long invocations, long failedInvocations,
                 long invocationAttempts, long deadLetterInvocations) {
            this(triggeredRules, matchedEvents, invocations, failedInvocations, invocationAttempts,
                    deadLetterInvocations, 0, 0, 0, 0);
        }
    }

    /** One subject's series of a tick, with the tags of the rule the subject's metrics measure. */
    record Drained(Subject subject, Map<String, String> tags, Map<Dimensions, Snapshot> series) {
    }

    /** A rule ARN taken apart; the bus is {@code default} when the ARN names none. */
    private record RuleRef(String accountId, String region, String ruleArn, String busName, String ruleName) {

        static RuleRef of(String ruleArn) {
            if (ruleArn == null || !AwsArnUtils.isArn(ruleArn)) {
                return null;
            }
            AwsArnUtils.Arn arn = AwsArnUtils.parse(ruleArn);
            String prefix = EventBridgeResourceType.RULE.prefix();
            if (!arn.resource().startsWith(prefix)) {
                return null;
            }
            String afterRule = arn.resource().substring(prefix.length());
            int slash = afterRule.lastIndexOf('/');
            return slash < 0
                    ? new RuleRef(arn.accountId(), arn.region(), ruleArn, "default", afterRule)
                    : new RuleRef(arn.accountId(), arn.region(), ruleArn, afterRule.substring(0, slash),
                            afterRule.substring(slash + 1));
        }

        Subject ruleSubject() {
            return new Subject(accountId, region, ruleArn);
        }

        Subject regionSubject() {
            return new Subject(accountId, region, null);
        }

        Dimensions ruleDimensions() {
            return new Dimensions(busName, ruleName);
        }

        Dimensions busDimensions() {
            return new Dimensions(busName, null);
        }
    }

    private static final class Counters {
        long triggeredRules;
        long matchedEvents;
        long invocations;
        long failedInvocations;
        long invocationAttempts;
        long deadLetterInvocations;
        long retryInvocationAttempts;
        long throttledRules;
        long invocationsSentToDlq;
        long invocationsFailedToBeSentToDlq;

        Snapshot snapshot() {
            return new Snapshot(triggeredRules, matchedEvents, invocations, failedInvocations, invocationAttempts,
                    deadLetterInvocations, retryInvocationAttempts, throttledRules, invocationsSentToDlq,
                    invocationsFailedToBeSentToDlq);
        }
    }

    private static final class Entry {
        Map<String, String> tags = Map.of();
        final Map<Dimensions, Counters> series = new HashMap<>();
    }

    private final Map<Subject, Entry> subjects = new LinkedHashMap<>();

    /** An event matched the rule, which is now triggered. */
    void ruleMatched(Rule rule) {
        RuleRef ref = RuleRef.of(rule.getArn());
        if (ref == null) {
            return;
        }
        synchronized (this) {
            Counters own = counters(ref.ruleSubject(), ref.ruleDimensions(), rule.getTags());
            own.triggeredRules++;
            own.matchedEvents++;
            counters(ref.regionSubject(), Dimensions.NONE, null).triggeredRules++;
            counters(ref.regionSubject(), ref.busDimensions(), null).triggeredRules++;
        }
    }

    /** The rule's schedule fired, which triggers it without an event. */
    void scheduleFired(Rule rule) {
        RuleRef ref = RuleRef.of(rule.getArn());
        if (ref == null) {
            return;
        }
        synchronized (this) {
            counters(ref.ruleSubject(), ref.ruleDimensions(), rule.getTags()).triggeredRules++;
            counters(ref.regionSubject(), Dimensions.NONE, null).triggeredRules++;
            counters(ref.regionSubject(), ref.busDimensions(), null).triggeredRules++;
        }
    }

    /** An event matched at least one rule of the rule's bus. Called once for the event, not once per rule. */
    void eventMatched(Rule rule) {
        RuleRef ref = RuleRef.of(rule.getArn());
        if (ref == null) {
            return;
        }
        synchronized (this) {
            counters(ref.regionSubject(), ref.busDimensions(), null).matchedEvents++;
        }
    }

    /** A target of the rule was invoked for an event. A retry of the invocation is not another one. */
    void invoked(String ruleArn) {
        RuleRef ref = RuleRef.of(ruleArn);
        if (ref == null) {
            return;
        }
        synchronized (this) {
            counters(ref.ruleSubject(), ref.ruleDimensions(), null).invocations++;
            counters(ref.regionSubject(), Dimensions.NONE, null).invocations++;
        }
    }

    /** An invocation of a target of the rule failed for good, without a retry left or to try. */
    void failed(String ruleArn) {
        RuleRef ref = RuleRef.of(ruleArn);
        if (ref == null) {
            return;
        }
        synchronized (this) {
            counters(ref.ruleSubject(), ref.ruleDimensions(), null).failedInvocations++;
            counters(ref.regionSubject(), Dimensions.NONE, null).failedInvocations++;
        }
    }

    /** An attempt to invoke a target of the rule started: the first one for an event, and each retry of it. */
    void attempted(String ruleArn) {
        RuleRef ref = RuleRef.of(ruleArn);
        if (ref == null) {
            return;
        }
        synchronized (this) {
            counters(ref.ruleSubject(), ref.ruleDimensions(), null).invocationAttempts++;
            counters(ref.regionSubject(), Dimensions.NONE, null).invocationAttempts++;
        }
    }

    /** An event a target of the rule did not take went to the target's dead-letter queue. */
    void deadLettered(String ruleArn) {
        RuleRef ref = RuleRef.of(ruleArn);
        if (ref == null) {
            return;
        }
        synchronized (this) {
            counters(ref.ruleSubject(), ref.ruleDimensions(), null).deadLetterInvocations++;
            counters(ref.regionSubject(), Dimensions.NONE, null).deadLetterInvocations++;
        }
    }

    /** An attempt to invoke a target of the rule was a retry of an earlier one that failed. */
    void retried(String ruleArn) {
        RuleRef ref = RuleRef.of(ruleArn);
        if (ref == null) {
            return;
        }
        synchronized (this) {
            counters(ref.ruleSubject(), ref.ruleDimensions(), null).retryInvocationAttempts++;
            counters(ref.regionSubject(), Dimensions.NONE, null).retryInvocationAttempts++;
        }
    }

    /** An attempt to invoke a target of the rule was throttled, and is retried later unless it ran out of retries. */
    void throttled(String ruleArn) {
        RuleRef ref = RuleRef.of(ruleArn);
        if (ref == null) {
            return;
        }
        synchronized (this) {
            counters(ref.ruleSubject(), ref.ruleDimensions(), null).throttledRules++;
            counters(ref.regionSubject(), Dimensions.NONE, null).throttledRules++;
        }
    }

    /** An event a target of the rule did not take was moved to the target's dead-letter queue. */
    void sentToDlq(String ruleArn) {
        RuleRef ref = RuleRef.of(ruleArn);
        if (ref == null) {
            return;
        }
        synchronized (this) {
            counters(ref.ruleSubject(), ref.ruleDimensions(), null).invocationsSentToDlq++;
        }
    }

    /** An event a target of the rule did not take could not be moved to the target's dead-letter queue. */
    void failedToBeSentToDlq(String ruleArn) {
        RuleRef ref = RuleRef.of(ruleArn);
        if (ref == null) {
            return;
        }
        synchronized (this) {
            counters(ref.ruleSubject(), ref.ruleDimensions(), null).invocationsFailedToBeSentToDlq++;
        }
    }

    /** Forgets every count, as when the service's state is cleared. */
    synchronized void reset() {
        subjects.clear();
    }

    /** Forgets every count of the account's rules and buses. */
    synchronized void purgeAccount(String accountId) {
        subjects.keySet().removeIf(subject -> accountId.equals(subject.accountId()));
    }

    /** Hands over what happened since the previous call and starts the next tick empty. */
    synchronized List<Drained> drain() {
        List<Drained> drained = new ArrayList<>();
        for (Map.Entry<Subject, Entry> subject : subjects.entrySet()) {
            Map<Dimensions, Snapshot> taken = new LinkedHashMap<>();
            for (Map.Entry<Dimensions, Counters> series : subject.getValue().series.entrySet()) {
                taken.put(series.getKey(), series.getValue().snapshot());
            }
            drained.add(new Drained(subject.getKey(), subject.getValue().tags, taken));
        }
        subjects.clear();
        return drained;
    }

    private Counters counters(Subject subject, Dimensions dimensions, Map<String, String> tags) {
        Entry entry = subjects.computeIfAbsent(subject, ignored -> new Entry());
        if (tags != null) {
            entry.tags = new HashMap<>(tags);
        }
        return entry.series.computeIfAbsent(dimensions, ignored -> new Counters());
    }
}
