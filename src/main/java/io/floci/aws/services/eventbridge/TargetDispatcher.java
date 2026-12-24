package io.floci.aws.services.eventbridge;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.eventbridge.model.Rule;
import io.floci.aws.services.eventbridge.model.Target;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import io.floci.core.lifecycle.Resettable;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Delivers a matched event to one rule target, applying the target's {@code RetryPolicy} and
 * {@code DeadLetterConfig}. The first attempt runs on the caller's thread; retryable failures are
 * retried with exponential backoff (1s doubling, capped at 300s) against the target's current
 * definition until {@code MaximumRetryAttempts} or {@code MaximumEventAgeInSeconds} (AWS defaults
 * 185 and 86400) is exhausted. Exhausted or non-retryable events go to the standard SQS queue in
 * the rule's region named by {@code DeadLetterConfig}, with the AWS dead-letter message attributes.
 */
@ApplicationScoped
public class TargetDispatcher implements Resettable, AccountPurgeable {

    private static final Logger LOG = Logger.getLogger(TargetDispatcher.class);

    private static final int DEFAULT_MAXIMUM_RETRY_ATTEMPTS = 185;
    private static final int DEFAULT_MAXIMUM_EVENT_AGE_SECONDS = 86400;
    private static final long MAXIMUM_BACKOFF_SECONDS = 300;
    private static final String EXHAUSTED_BY_ATTEMPTS = "MaximumRetryAttempts";
    private static final String EXHAUSTED_BY_AGE = "MaximumEventAgeInSeconds";
    private static final String THROTTLING = "THROTTLING";
    private static final Set<String> RETRYABLE_ERROR_CODES = Set.of(THROTTLING, "ERROR_FROM_TARGET", "INTERNAL_ERROR",
            EventBridgeInvoker.UNKNOWN_ERROR);

    private final EventBridgeInvoker invoker;
    private final EventBridgeTargetAccess targetAccess;
    private final SqsService sqsService;
    private final String baseUrl;
    private final Clock clock;
    private final ScheduledExecutorService executor;
    private final EventBridgeMetricsActivity metrics;
    private final PriorityBlockingQueue<Delivery> pending =
            new PriorityBlockingQueue<>(11, Comparator.comparing(Delivery::nextAttemptAt));
    private final AtomicLong generation = new AtomicLong();

    /**
     * {@code targetAccess} decides whether a target's dead-letter queue may take the events it did not. {@code metrics}
     * is what the AWS/Events metrics are counted from.
     */
    @Inject
    public TargetDispatcher(EventBridgeInvoker invoker, EventBridgeTargetAccess targetAccess, SqsService sqsService,
                            EmulatorConfig config, Clock clock, EventBridgeMetricsActivity metrics) {
        this(invoker, targetAccess, sqsService, config.baseUrl(), clock,
                Executors.newSingleThreadScheduledExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "eventbridge-target-retry");
                    thread.setDaemon(true);
                    return thread;
                }), metrics);
    }

    TargetDispatcher(EventBridgeInvoker invoker, EventBridgeTargetAccess targetAccess, SqsService sqsService,
                     String baseUrl, Clock clock, ScheduledExecutorService executor) {
        this(invoker, targetAccess, sqsService, baseUrl, clock, executor, new EventBridgeMetricsActivity());
    }

    TargetDispatcher(EventBridgeInvoker invoker, EventBridgeTargetAccess targetAccess, SqsService sqsService,
                     String baseUrl, Clock clock, ScheduledExecutorService executor,
                     EventBridgeMetricsActivity metrics) {
        this.invoker = invoker;
        this.targetAccess = Objects.requireNonNull(targetAccess);
        this.sqsService = sqsService;
        this.baseUrl = baseUrl;
        this.clock = clock;
        this.executor = executor;
        this.metrics = metrics;
        if (executor != null) {
            executor.scheduleWithFixedDelay(this::tick, 1, 1, TimeUnit.SECONDS);
        }
    }

    @PreDestroy
    void shutdown() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    @Override
    public void clear() {
        generation.incrementAndGet();
        pending.clear();
        metrics.reset();
    }

    /**
     * Drops the retries of the account's rules and what their metrics counted. An attempt under way may still queue a
     * retry, which finds its rule gone.
     */
    @Override
    public void purgeAccount(String accountId) {
        pending.removeIf(delivery -> accountId.equals(AwsArnUtils.accountOrDefault(delivery.ruleArn(), null)));
        metrics.purgeAccount(accountId);
    }

    /** Counts a rule that an event matched, as triggered, in the AWS/Events metrics. */
    public void ruleMatched(Rule rule) {
        metrics.ruleMatched(rule);
    }

    /** Counts a rule whose schedule fired, as triggered, in the AWS/Events metrics. */
    public void scheduleFired(Rule rule) {
        metrics.scheduleFired(rule);
    }

    /** Counts an event that matched at least one rule of the rule's bus, once, in the AWS/Events metrics. */
    public void eventMatched(Rule rule) {
        metrics.eventMatched(rule);
    }

    public void dispatch(String ruleArn, Target target, String eventJson, String region,
                         Supplier<List<Target>> currentTargets) {
        dispatch(ruleArn, false, target, eventJson, region, currentTargets);
    }

    /**
     * Dispatches to a target of a rule an AWS service manages, its {@code ManagedBy}: the service sets the rule's
     * targets, and the account cannot (botocore's ManagedRuleException: "You cannot modify these managed rules by
     * using ... PutTargets"), so no role the account sets on a target is asked of it.
     */
    public void dispatchManaged(String ruleArn, Target target, String eventJson, String region,
                                Supplier<List<Target>> currentTargets) {
        dispatch(ruleArn, true, target, eventJson, region, currentTargets);
    }

    private void dispatch(String ruleArn, boolean managed, Target target, String eventJson, String region,
                          Supplier<List<Target>> currentTargets) {
        metrics.invoked(ruleArn);
        Instant now = clock.instant();
        Delivery delivery = new Delivery(ruleArn, managed, target.getId(), eventJson, region, currentTargets,
                generation.get(), now, 0, null, null, now);
        try {
            if (AwsArnUtils.isArn(ruleArn)) {
                RequestScopes.runAs(AwsArnUtils.parse(ruleArn).accountId(), () -> attempt(delivery, target, now));
            } else {
                attempt(delivery, target, now);
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "EventBridge rule {0} could not dispatch to target {1}: {2}",
                    ruleArn, target.getId(), e.getMessage());
            try {
                handleFailure(delivery, target, now, e);
            } catch (RuntimeException failure) {
                LOG.warnv(failure, "EventBridge could not record delivery failure for rule {0}", ruleArn);
            }
        }
    }

    public void dropPendingRetries(String ruleArn, List<String> targetIds) {
        pending.removeIf(delivery -> delivery.ruleArn().equals(ruleArn) && targetIds.contains(delivery.targetId()));
    }

    void tick() {
        while (true) {
            Delivery delivery = pending.peek();
            Instant now = clock.instant();
            if (delivery == null || now.isBefore(delivery.nextAttemptAt()) || !pending.remove(delivery)) {
                return;
            }
            try {
                if (AwsArnUtils.isArn(delivery.ruleArn())) {
                    RequestScopes.runAs(AwsArnUtils.parse(delivery.ruleArn()).accountId(), () -> retry(delivery, now));
                } else {
                    retry(delivery, now);
                }
            } catch (RuntimeException e) {
                LOG.warnv(e, "EventBridge retry for rule {0} target {1} failed: {2}",
                        delivery.ruleArn(), delivery.targetId(), e.getMessage());
                try {
                    handleRetryScopeFailure(delivery, now, e);
                } catch (RuntimeException failure) {
                    LOG.warnv(failure, "EventBridge could not record delivery failure for rule {0}", delivery.ruleArn());
                }
            }
        }
    }

    private void handleRetryScopeFailure(Delivery delivery, Instant now, RuntimeException e) {
        Target target = retryTarget(delivery, now);
        if (target == null) {
            return;
        }
        handleFailure(delivery.nextRetry(), target, now, e);
    }

    private void retry(Delivery delivery, Instant now) {
        Target target = retryTarget(delivery, now);
        if (target == null) {
            return;
        }
        if (delivery.retryAttempts() >= maximumRetryAttempts(target)) {
            deadLetter(delivery, target, EXHAUSTED_BY_ATTEMPTS);
            return;
        }
        attempt(delivery.nextRetry(), target, now);
    }

    private Target retryTarget(Delivery delivery, Instant now) {
        if (delivery.generation() != generation.get()) {
            return null;
        }
        Target target = delivery.currentTargets().get().stream()
                .filter(candidate -> delivery.targetId().equals(candidate.getId()))
                .findFirst()
                .orElse(null);
        if (target == null) {
            LOG.debugv("Dropped pending retry for rule {0} target {1}: target or rule removed",
                    delivery.ruleArn(), delivery.targetId());
            return null;
        }
        if (!now.isBefore(expiresAt(delivery, target))) {
            deadLetter(delivery, target, EXHAUSTED_BY_AGE);
            return null;
        }
        return target;
    }

    private void attempt(Delivery delivery, Target currentTarget, Instant now) {
        Target target = new Target(currentTarget);
        metrics.attempted(delivery.ruleArn());
        if (delivery.retryAttempts() > 0) {
            metrics.retried(delivery.ruleArn());
        }
        try {
            if (delivery.managed()) {
                invoker.invokeManagedTarget(target, delivery.eventJson(), delivery.region(), delivery.ruleArn(),
                        delivery.firstAttemptAt());
            } else {
                invoker.invokeTarget(target, delivery.eventJson(), delivery.region(), delivery.ruleArn(),
                        delivery.firstAttemptAt());
            }
        } catch (Exception e) {
            handleFailure(delivery, target, now, e);
        }
    }

    private void handleFailure(Delivery delivery, Target target, Instant now, Exception e) {
        if (delivery.generation() != generation.get()) {
            return;
        }
        String errorCode = classify(e);
        if (THROTTLING.equals(errorCode)) {
            metrics.throttled(delivery.ruleArn());
        }
        String message = e.getMessage() != null && !e.getMessage().isBlank()
                ? e.getMessage()
                : e.getClass().getSimpleName();
        LOG.warnv(e instanceof AwsException ? null : e, "EventBridge rule {0} target {1} delivery failed with {2}: {3}",
                delivery.ruleArn(), target.getId(), errorCode,
                e instanceof EventBridgeInvoker.EndpointAnswerException answer ? answer.withoutAnswer() : message);
        long backoffSeconds = Math.min(MAXIMUM_BACKOFF_SECONDS, 1L << Math.min(delivery.retryAttempts(), 9));
        Duration retryAfter = e instanceof EventBridgeInvoker.EndpointAnswerException answer
                ? answer.retryAfter(now) : Duration.ZERO;
        Instant backoff = now.plusSeconds(Math.max(backoffSeconds, retryAfter.toSeconds()));
        Instant expiresAt = expiresAt(delivery, target);
        String undelivered = e instanceof EventBridgeInvoker.InvalidInputException invalid
                ? invalid.input() : delivery.eventJson();
        Delivery failed = delivery.failed(undelivered, errorCode, message,
                backoff.isBefore(expiresAt) ? backoff : expiresAt);
        if (!RETRYABLE_ERROR_CODES.contains(errorCode) || retryAfter.isNegative()) {
            deadLetter(failed, target, null);
        } else if (failed.retryAttempts() >= maximumRetryAttempts(target)) {
            deadLetter(failed, target, EXHAUSTED_BY_ATTEMPTS);
        } else {
            pending.add(failed);
        }
    }

    // A heuristic mapping onto the AWS dead-letter ERROR_CODE values; AWS does not document it.
    private static String classify(Exception e) {
        if (!(e instanceof AwsException aws)) {
            return "INTERNAL_ERROR";
        }
        String code = aws.getErrorCode() != null ? aws.getErrorCode() : "";
        if (aws.isThrottling()) {
            return THROTTLING;
        }
        if (code.equals(EventBridgeInvoker.UNKNOWN_ERROR) || code.equals(EventBridgeInvoker.INVALID_JSON)) {
            return code;
        }
        if (aws.getHttpStatus() >= 500) {
            return "ERROR_FROM_TARGET";
        }
        if (code.equals(IamAuthorizedActions.ruleTargets().roleNotAssumed())) {
            return code;
        }
        if (aws.getHttpStatus() == 403 || code.startsWith("AccessDenied")) {
            return "NO_PERMISSIONS";
        }
        if (code.contains("NotFound") || code.contains("NonExistent") || code.contains("DoesNotExist")) {
            return "NO_RESOURCE";
        }
        return "INVALID_PARAMETER";
    }

    private void deadLetter(Delivery delivery, Target target, String condition) {
        metrics.failed(delivery.ruleArn());
        LOG.warnv("EventBridge rule {0} did not deliver an event to target {1}: error {2}, condition {3}, retries {4}",
                delivery.ruleArn(), target.getId(), delivery.errorCode(), condition, delivery.retryAttempts());
        String queueArn = target.getDeadLetterConfig() != null ? target.getDeadLetterConfig().arn() : null;
        if (queueArn == null) {
            return;
        }
        if (!isStandardSqsQueueArn(queueArn) || !AwsArnUtils.parse(queueArn).region().equals(delivery.region())) {
            LOG.warnv("Skipping dead-letter delivery for rule {0}: {1} is not a standard SQS queue in {2}",
                    delivery.ruleArn(), queueArn, delivery.region());
            return;
        }
        Map<String, MessageAttributeValue> attributes = new LinkedHashMap<>();
        attributes.put("RULE_ARN", stringAttribute(delivery.ruleArn()));
        attributes.put("TARGET_ARN", stringAttribute(target.getArn()));
        attributes.put("ERROR_CODE", stringAttribute(delivery.errorCode()));
        attributes.put("ERROR_MESSAGE", stringAttribute(delivery.errorMessage()));
        if (condition != null) {
            attributes.put("EXHAUSTED_RETRY_CONDITION", stringAttribute(condition));
            attributes.put("RETRY_ATTEMPTS", stringAttribute(String.valueOf(delivery.retryAttempts())));
        }
        try {
            String ruleArn = delivery.ruleArn();
            targetAccess.requireDeadLetterAllowed(ruleArn,
                    AwsArnUtils.isArn(ruleArn) ? AwsArnUtils.parse(ruleArn).accountId() : null, queueArn,
                    delivery.region());
            sqsService.sendMessage(AwsArnUtils.arnToQueueUrl(queueArn, baseUrl), delivery.eventJson(), null, null, null,
                    attributes, delivery.region());
            metrics.deadLettered(ruleArn);
            metrics.sentToDlq(ruleArn);
        } catch (RuntimeException e) {
            metrics.failedToBeSentToDlq(delivery.ruleArn());
            LOG.warnv(e instanceof AwsException ? null : e, "EventBridge rule {0} target {1} dead-letter delivery to {2} failed: {3}",
                    delivery.ruleArn(), target.getId(), queueArn, e.getMessage());
        }
    }

    /**
     * Sends an event an event bus could not process to the bus's dead-letter queue {@code queueArn}, a standard SQS
     * queue in the bus's Region ("Using dead-letter queues to capture encrypted event errors in EventBridge": "If a
     * non-retriable encryption or decryption error occurs while EventBridge is processing the event on the event bus,
     * the event is sent to the DLQ for the event bus, if one is specified"). Under IAM enforcement the queue's policy
     * must allow {@code events.amazonaws.com} {@code sqs:SendMessage} with the bus's ARN as {@code aws:SourceArn}, as
     * the guide's "Event bus dead-letter queue permissions example" has it. A null {@code queueArn} drops the event.
     */
    void deadLetterBusEvent(String busArn, String busAccount, String queueArn, String eventJson, String region,
                            String errorCode, String errorMessage) {
        LOG.warnv("Event bus {0} did not process an event: error {1}: {2}", busArn, errorCode, errorMessage);
        if (queueArn == null) {
            return;
        }
        if (!isStandardSqsQueueArn(queueArn) || !AwsArnUtils.parse(queueArn).region().equals(region)) {
            LOG.warnv("Skipping dead-letter delivery for event bus {0}: {1} is not a standard SQS queue in {2}",
                    busArn, queueArn, region);
            return;
        }
        Map<String, MessageAttributeValue> attributes = new LinkedHashMap<>();
        attributes.put("ERROR_CODE", stringAttribute(errorCode));
        attributes.put("ERROR_MESSAGE", stringAttribute(errorMessage));
        try {
            targetAccess.requireDeadLetterAllowed(busArn, busAccount, queueArn, region);
            sqsService.sendMessage(AwsArnUtils.arnToQueueUrl(queueArn, baseUrl), eventJson, null, null, null,
                    attributes, region);
        } catch (RuntimeException e) {
            LOG.warnv(e instanceof AwsException ? null : e,
                    "Event bus {0} dead-letter delivery to {1} failed: {2}", busArn, queueArn, e.getMessage());
        }
    }

    private static Instant expiresAt(Delivery delivery, Target target) {
        Target.RetryPolicy retryPolicy = target.getRetryPolicy();
        int maximumAge = retryPolicy != null && retryPolicy.maximumEventAgeInSeconds() != null
                ? retryPolicy.maximumEventAgeInSeconds()
                : DEFAULT_MAXIMUM_EVENT_AGE_SECONDS;
        return delivery.firstAttemptAt().plusSeconds(maximumAge);
    }

    private static int maximumRetryAttempts(Target target) {
        Target.RetryPolicy retryPolicy = target.getRetryPolicy();
        return retryPolicy != null && retryPolicy.maximumRetryAttempts() != null
                ? retryPolicy.maximumRetryAttempts()
                : DEFAULT_MAXIMUM_RETRY_ATTEMPTS;
    }

    private static boolean isStandardSqsQueueArn(String arn) {
        try {
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            return "sqs".equals(parsed.service())
                    && !parsed.resource().isBlank()
                    && !parsed.resource().endsWith(".fifo");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static MessageAttributeValue stringAttribute(String value) {
        return new MessageAttributeValue(value, "String");
    }

    private record Delivery(String ruleArn, boolean managed, String targetId, String eventJson, String region,
                            Supplier<List<Target>> currentTargets, long generation, Instant firstAttemptAt,
                            int retryAttempts, String errorCode, String errorMessage, Instant nextAttemptAt) {

        Delivery failed(String undelivered, String code, String message, Instant retryAt) {
            return new Delivery(ruleArn, managed, targetId, undelivered, region, currentTargets, generation,
                    firstAttemptAt, retryAttempts, code, message, retryAt);
        }

        Delivery nextRetry() {
            return new Delivery(ruleArn, managed, targetId, eventJson, region, currentTargets, generation,
                    firstAttemptAt, retryAttempts + 1, errorCode, errorMessage, nextAttemptAt);
        }
    }
}
