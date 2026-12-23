package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.lambda.model.FunctionEventInvokeConfig;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.sns.SnsKeyAuthorizer;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsKeyAuthorizer;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import io.quarkus.runtime.Startup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Delivers the result of an asynchronous Lambda invocation to the {@code OnSuccess} or
 * {@code OnFailure} destination of the function's event invoke configuration, or its configured
 * dead-letter queue when no failure destination is set.
 *
 * <p>Every destination carries the same asynchronous invocation record AWS sends, the envelope
 * around the event and the response that real CDK applications write EventBridge rules against
 * ({@code detail.responsePayload.<field>}). An EventBridge destination puts that record on the
 * bus as the event {@code detail}; SQS, SNS and Lambda destinations receive it as the message or
 * the event payload.
 *
 * <p>This lives outside {@link LambdaExecutorService} and reaches its collaborators through
 * {@link Instance} because the dependency graph runs the other way: {@code SnsService} invokes
 * its Lambda subscribers and {@code EventBridgeInvoker} its Lambda targets, so injecting those
 * services into the executor eagerly would close a CDI cycle. The lookup happens per delivery,
 * which is also when a destination is first known to exist.
 *
 * <p>Retries and event age are applied before delivery to {@code OnFailure}, so its record's
 * {@code approximateInvokeCount} reflects the attempts executed.
 *
 * <p>Every send is made as the function's execution role, which Lambda sends as: the role has to be allowed
 * {@code sqs:SendMessage}, {@code sns:Publish}, {@code events:PutEvents} or {@code lambda:InvokeFunction} on the
 * destination or dead-letter target, and so does the target's own policy when it is in another account. An SQS or
 * SNS target that is encrypted with a KMS key also asks the role the key actions of a send, and its key has to be
 * enabled. The Lambda Developer Guide says the execution role has to hold the permissions of the destination, lists
 * those actions, and says a record Lambda cannot deliver, among other causes for lack of permissions, is dropped
 * with a failure metric. The target's own policy in another account follows IAM's rule for a request across
 * accounts, not a Lambda page. A record the role may not send is dropped with a warning, as one a destination
 * rejects is, and never changes the answer of the function.
 *
 * <p>Created at startup. Its first use is on one of {@link LambdaExecutorService}'s retry
 * threads, and a bean created there for the first time resolves its own injections, such as
 * {@link EmulatorConfig}, off the thread that started the application, which fails once Quarkus
 * has restarted the application in the same JVM.
 */
@ApplicationScoped
@Startup
public class AsyncInvokeDestinationRouter {

    private static final Logger LOG = Logger.getLogger(AsyncInvokeDestinationRouter.class);

    /**
     * Milliseconds, always three digits. {@code Instant.toString()} emits micro or nanosecond
     * precision on JDK 9+, and emits NO fractional part at all when the nanos happen to be zero,
     * so a consumer parsing the record with a fixed {@code .SSS} pattern breaks roughly once in a
     * billion records. AWS always emits milliseconds. Same formatter shape as
     * {@code ElasticBeanstalkQueryHandler}.
     */
    private static final DateTimeFormatter RECORD_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private static final String RECORD_VERSION = "1.0";
    private static final String EVENT_SOURCE = "lambda";
    private static final String SUCCESS_DETAIL_TYPE = "Lambda Function Invocation Result - Success";
    private static final String FAILURE_DETAIL_TYPE = "Lambda Function Invocation Result - Failure";
    private static final String SUCCESS_CONDITION = "Success";
    // AWS documents RetriesExhausted in its example, but does not establish a distinct condition
    // for maximum-age expiration, so Floci keeps the documented condition for both failures.
    private static final String FAILURE_CONDITION = "RetriesExhausted";
    private static final String DEFAULT_VERSION = "$LATEST";
    /** Default fallback invoke count when not explicitly provided by the caller. */
    private static final int APPROXIMATE_INVOKE_COUNT = 1;

    private final Instance<LambdaService> lambdaService;
    private final Instance<EventBridgeService> eventBridgeService;
    private final Instance<SqsService> sqsService;
    private final Instance<SnsService> snsService;
    private final Instance<SqsKeyAuthorizer> sqsKeyAuthorizer;
    private final Instance<SnsKeyAuthorizer> snsKeyAuthorizer;
    private final Instance<ServiceRoleCallAuthorizer> roles;
    private final ObjectMapper objectMapper;
    private final String baseUrl;

    @Inject
    public AsyncInvokeDestinationRouter(Instance<LambdaService> lambdaService,
                                        Instance<EventBridgeService> eventBridgeService,
                                        Instance<SqsService> sqsService,
                                        Instance<SnsService> snsService,
                                        Instance<SqsKeyAuthorizer> sqsKeyAuthorizer,
                                        Instance<SnsKeyAuthorizer> snsKeyAuthorizer,
                                        Instance<ServiceRoleCallAuthorizer> roles,
                                        ObjectMapper objectMapper,
                                        EmulatorConfig config) {
        this.lambdaService = lambdaService;
        this.eventBridgeService = eventBridgeService;
        this.sqsService = sqsService;
        this.snsService = snsService;
        this.sqsKeyAuthorizer = Objects.requireNonNull(sqsKeyAuthorizer);
        this.snsKeyAuthorizer = Objects.requireNonNull(snsKeyAuthorizer);
        this.roles = Objects.requireNonNull(roles);
        this.objectMapper = objectMapper;
        this.baseUrl = config.baseUrl();
    }

    /**
     * Delivers the result of one asynchronous invocation to the destination configured for its
     * outcome, and does nothing at all when the function has no event invoke configuration or
     * that configuration names no destination for this side.
     *
     * <p>Never throws. The caller answered the invoke with 202 long before the function
     * finished, so a destination that rejects the record has nowhere left to be reported and is
     * logged instead.
     *
     * @param chainDepth how many destination deliveries led to this invocation. The delivery runs
     *                   one hop further along, so a chain that leads back into Lambda, through a
     *                   function ARN or through SNS or EventBridge, is stopped at the bound in
     *                   {@link LambdaInvocationChain} instead of running forever
     */
    public void route(LambdaFunction fn, byte[] requestPayload, InvokeResult result, int chainDepth) {
        route(fn, requestPayload, result, APPROXIMATE_INVOKE_COUNT, chainDepth, null);
    }

    public void route(LambdaFunction fn, byte[] requestPayload, InvokeResult result, int chainDepth,
                      String invokedQualifier) {
        route(fn, requestPayload, result, APPROXIMATE_INVOKE_COUNT, chainDepth, invokedQualifier);
    }

    public void route(LambdaFunction fn, byte[] requestPayload, InvokeResult result,
                      int approximateInvokeCount, int chainDepth) {
        route(fn, requestPayload, result, approximateInvokeCount, chainDepth, null);
    }

    public void route(LambdaFunction fn, byte[] requestPayload, InvokeResult result,
                      int approximateInvokeCount, int chainDepth, String invokedQualifier) {
        // A runtime that never started, timed out, or crashed is reported as a function error by
        // the executor, so this one test covers a handler error and a failed runtime alike.
        boolean failed = result.getFunctionError() != null;
        FunctionEventInvokeConfig.Destination destination;
        try {
            destination = destinationFor(fn, failed, invokedQualifier);
        } catch (Exception e) {
            LOG.warnv("Could not read the event invoke configuration of {0}: {1}",
                    fn.getFunctionArn(), e.getMessage());
            return;
        }
        if (destination == null || destination.getDestination() == null
                || destination.getDestination().isBlank()) {
            if (failed && fn.getDeadLetterTargetArn() != null && !fn.getDeadLetterTargetArn().isBlank()) {
                deliverToDeadLetterQueue(fn, requestPayload, result);
            }
            return;
        }

        String arn = destination.getDestination();
        try {
            deliver(arn, fn, buildRecord(fn, requestPayload, result, failed, approximateInvokeCount),
                    failed, chainDepth);
        } catch (Exception e) {
            LOG.warnv("Failed to deliver the Lambda {0} destination record for {1} to {2}: {3}",
                    side(failed), fn.getFunctionArn(), arn, e.getMessage());
        }
    }

    private void deliverToDeadLetterQueue(LambdaFunction fn, byte[] requestPayload, InvokeResult result) {
        String arn = fn.getDeadLetterTargetArn();
        if (!AwsArnUtils.isArn(arn)) {
            LOG.warnv("Invalid DeadLetterConfig TargetArn: {0}", arn);
            return;
        }

        String destinationAccount = AwsArnUtils.accountOrDefault(arn, fn.getAccountId());
        String region = AwsArnUtils.regionOrDefault(arn,
                AwsArnUtils.regionOrDefault(fn.getFunctionArn(), null));
        String body = requestPayload != null ? new String(requestPayload, StandardCharsets.UTF_8) : "";
        String requestId = result.getRequestId() != null ? result.getRequestId() : "";
        String errorCode = String.valueOf(result.getStatusCode());
        String errorMessage = extractErrorMessage(result);

        Map<String, MessageAttributeValue> attributes = new LinkedHashMap<>();
        attributes.put("RequestID", new MessageAttributeValue(requestId, "String"));
        attributes.put("ErrorCode", new MessageAttributeValue(errorCode, "Number"));
        attributes.put("ErrorMessage", new MessageAttributeValue(errorMessage, "String"));

        try {
            boolean delivered = switch (AwsArnUtils.parse(arn).service()) {
                case "sqs" -> sendAsRole(fn, "sqs:SendMessage", arn, region, "DeadLetterConfig", () ->
                        RequestScopes.runAs(destinationAccount, () ->
                                sqsService.get().sendMessage(AwsArnUtils.arnToQueueUrl(arn, baseUrl),
                                        body, null, null, null, attributes, region)));
                case "sns" -> sendAsRole(fn, "sns:Publish", arn, region, "DeadLetterConfig", () ->
                        RequestScopes.runAs(destinationAccount, () ->
                                snsService.get().publish(arn, null, null, body, "Lambda", attributes, region)));
                default -> {
                    LOG.warnv("Unsupported DeadLetterConfig service, dropping the record: {0}", arn);
                    yield false;
                }
            };
            if (delivered) {
                LOG.debugv("Lambda DeadLetterConfig delivered to {0}", arn);
            }
        } catch (Exception e) {
            LOG.warnv("Failed to deliver the Lambda DeadLetterConfig for {0} to {1}: {2}",
                    fn.getFunctionArn(), arn, e.getMessage());
        }
    }

    private String extractErrorMessage(InvokeResult result) {
        String message = null;
        if (result.getPayload() != null && result.getPayload().length > 0) {
            try {
                JsonNode node = objectMapper.readTree(result.getPayload());
                if (node.hasNonNull("errorMessage")) {
                    message = JsonNodes.asText(node.get("errorMessage"));
                }
            } catch (Exception ignored) {
                // Non-JSON payloads fall back to the function error below.
            }
        }
        if (message == null) {
            message = result.getFunctionError() != null ? result.getFunctionError() : "Unknown error";
        }
        byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 1024) {
            message = new String(bytes, 0, 1024, StandardCharsets.UTF_8);
        }
        return message;
    }

    private FunctionEventInvokeConfig.Destination destinationFor(LambdaFunction fn, boolean failed,
                                                                  String invokedQualifier) {
        FunctionEventInvokeConfig config = (invokedQualifier == null
                ? lambdaService.get().findEventInvokeConfig(fn)
                : lambdaService.get().findEventInvokeConfig(fn, invokedQualifier)).orElse(null);
        if (config == null || config.getDestinationConfig() == null) {
            return null;
        }
        return failed
                ? config.getDestinationConfig().getOnFailure()
                : config.getDestinationConfig().getOnSuccess();
    }

    /**
     * The record timestamp, always with exactly three fractional digits.
     *
     * <p>Package-private so a test can pin it at a ZERO-NANOSECOND instant. That input is the
     * only one that separates this from {@code truncatedTo(MILLIS).toString()}, which looks
     * equivalent and drops the fraction entirely on an exact second. A test that only formats
     * {@code now()} passes against both roughly 999 times in 1000.
     */
    static String formatRecordTimestamp(Instant instant) {
        return RECORD_TIMESTAMP.format(instant);
    }

    /**
     * The asynchronous invocation record, the shape AWS delivers to every destination kind. The
     * function ARN carries the executed version, as it does in a real record.
     */
    private ObjectNode buildRecord(LambdaFunction fn, byte[] requestPayload,
                                   InvokeResult result, boolean failed, int approximateInvokeCount) {
        String version = executedVersion(fn);
        ObjectNode record = objectMapper.createObjectNode();
        record.put("version", RECORD_VERSION);
        record.put("timestamp", formatRecordTimestamp(Instant.now()));

        ObjectNode requestContext = record.putObject("requestContext");
        requestContext.put("requestId", result.getRequestId());
        requestContext.put("functionArn", qualifiedFunctionArn(fn, version));
        requestContext.put("condition", failed ? FAILURE_CONDITION : SUCCESS_CONDITION);
        requestContext.put("approximateInvokeCount", approximateInvokeCount);

        record.set("requestPayload", payloadNode(requestPayload));

        ObjectNode responseContext = record.putObject("responseContext");
        responseContext.put("statusCode", result.getStatusCode());
        responseContext.put("executedVersion", version);
        // Present only on a failure record, carrying the same Handled/Unhandled value the
        // synchronous invoke reports in its X-Amz-Function-Error header.
        if (result.getFunctionError() != null) {
            responseContext.put("functionError", result.getFunctionError());
        }

        record.set("responsePayload", payloadNode(result.getPayload()));
        return record;
    }

    private void deliver(String arn, LambdaFunction fn, ObjectNode record, boolean failed, int chainDepth) {
        String region = AwsArnUtils.regionOrDefault(arn,
                AwsArnUtils.regionOrDefault(fn.getFunctionArn(), null));
        String accountId = AwsArnUtils.accountOrDefault(arn, fn.getAccountId());
        String body = record.toString();

        // The invocation ran on a pool thread that carries no request context, so the account the
        // destination lives in has to be re-established before any account-aware store is read.
        // The whole delivery runs one hop further along the chain, which is what bounds a
        // destination that comes back into Lambda through SNS or EventBridge rather than naming a
        // function outright: those deliver to their Lambda targets on this very thread.
        boolean delivered = LambdaInvocationChain.callAtDepth(chainDepth + 1, () ->
                switch (AwsArnUtils.isArn(arn) ? AwsArnUtils.parse(arn).service() : "") {
                    case "events" -> {
                        asRole(fn, "events:PutEvents", arn, region, () -> RequestScopes.runAs(accountId, () ->
                                putOnEventBus(arn, body, region, failed, fn.getFunctionArn())));
                        yield true;
                    }
                    case "sqs" -> sendAsRole(fn, "sqs:SendMessage", arn, region, side(failed) + " destination", () ->
                            RequestScopes.runAs(accountId, () ->
                                    sqsService.get().sendMessage(AwsArnUtils.arnToQueueUrl(arn, baseUrl), body, null,
                                            region)));
                    case "sns" -> sendAsRole(fn, "sns:Publish", arn, region, side(failed) + " destination", () ->
                            RequestScopes.runAs(accountId, () ->
                                    snsService.get().publish(arn, null, body, "Lambda", region)));
                    case "lambda" -> {
                        asRole(fn, "lambda:InvokeFunction", arn, region, () -> RequestScopes.runAs(accountId, () ->
                                lambdaService.get().invokeArnFromDestination(
                                        arn, body.getBytes(StandardCharsets.UTF_8), chainDepth + 1)));
                        yield true;
                    }
                    default -> {
                        LOG.warnv("Unsupported Lambda {0} destination, dropping the record: {1}",
                                side(failed), arn);
                        yield false;
                    }
                });
        if (delivered) {
            LOG.debugv("Lambda {0} destination delivered to {1}", side(failed), arn);
        }
    }

    /**
     * Runs {@code send} as the function's execution role, which Lambda sends as, once the role's policies and the
     * policy of the target {@code arn} names, which decides for a target in another account, allow it {@code action}
     * on it. A role that may not is refused with {@code AccessDenied}, which the caller logs and drops the record
     * on. Runs it as it is when IAM is not enforced.
     */
    private void asRole(LambdaFunction fn, String action, String arn, String region, Runnable send) {
        roles.get().runWithServiceRole("lambda", fn.getRole(), action, arn, fn.getAccountId(), region, send);
    }

    /**
     * {@link #asRole} for a queue or topic, which a send to it also asks of its KMS key; returns whether the record
     * was sent, which it is not when the key refuses the role.
     */
    private boolean sendAsRole(LambdaFunction fn, String action, String arn, String region, String what,
                               Runnable send) {
        AtomicBoolean sent = new AtomicBoolean();
        asRole(fn, action, arn, region, () -> {
            if (mayUseKey(fn, arn, what)) {
                send.run();
                sent.set(true);
            }
        });
        return sent.get();
    }

    /**
     * Whether the function's execution role may use the KMS key of the queue or topic {@code arn} names, which a
     * send to it asks of the key; a queue or topic with no key asks nothing. A refusal is logged, as the record
     * has nowhere to be reported.
     */
    private boolean mayUseKey(LambdaFunction fn, String arn, String what) {
        Optional<String> refusal = switch (AwsArnUtils.parse(arn).service()) {
            case "sqs" -> sqsKeyAuthorizer.get().roleProducerRefusal(fn.getRole(), arn);
            case "sns" -> snsKeyAuthorizer.get().roleProducerRefusal(fn.getRole(), arn);
            default -> Optional.empty();
        };
        refusal.ifPresent(reason -> LOG.warnv("The role of function {0} may not use the key of {1}, dropping the "
                + "record of its {2}: {3}", fn.getFunctionArn(), arn, what, reason));
        return refusal.isEmpty();
    }

    /**
     * Puts the record on the bus as the event {@code detail}. The source and detail type are the
     * fixed ones AWS uses, which is what a rule on a Lambda destination matches against.
     *
     * <p>{@code Resources} carries the invoked function and the destination, as AWS fills it.
     * Without it a rule whose pattern matches on {@code resources} never fires, and by a worse
     * route than a plain mismatch: {@code EventBridgeService.matchesPattern} casts
     * {@code event.get("Resources")} to an ArrayNode unconditionally, so an ABSENT member throws
     * NPE, which is swallowed by the surrounding catch, logged as {@code Failed to parse event
     * pattern} and reported as no-match. The record is then dropped at the bus rather than at the
     * destination, and the log blames the caller's pattern. Rules matching on {@code detail} are
     * unaffected, which is why this stayed invisible.
     */
    private void putOnEventBus(String busArn, String detail, String region, boolean failed,
                               String functionArn) {
        Map<String, Object> entry = new LinkedHashMap<>();
        // PutEvents takes a full event-bus ARN as EventBusName and validates it.
        entry.put("EventBusName", busArn);
        entry.put("Source", EVENT_SOURCE);
        entry.put("DetailType", failed ? FAILURE_DETAIL_TYPE : SUCCESS_DETAIL_TYPE);
        entry.put("Detail", detail);
        ArrayNode resources = objectMapper.createArrayNode();
        if (functionArn != null && !functionArn.isBlank()) {
            resources.add(functionArn);
        }
        resources.add(busArn);
        entry.put("Resources", resources);
        // A null account routes the bus lookup through the request context just established,
        // the only path that carries the un-prefixed legacy-key fallback.
        EventBridgeService.PutEventsResult result =
                eventBridgeService.get().putEvents(List.of(entry), region, null);
        if (result.failedCount() > 0) {
            LOG.warnv("EventBridge rejected the Lambda {0} destination record for {1}: {2}",
                    side(failed), busArn, result.entries());
        }
    }

    /**
     * The payload as JSON when it parses as JSON, and as a JSON string otherwise. AWS records the
     * event and the response verbatim and both are JSON for every runtime, so the string arm only
     * catches a runtime that wrote something else, which is still worth reporting.
     */
    private JsonNode payloadNode(byte[] payload) {
        if (payload == null || payload.length == 0) {
            return objectMapper.nullNode();
        }
        try {
            return objectMapper.readTree(payload);
        } catch (Exception e) {
            return objectMapper.getNodeFactory().textNode(new String(payload, StandardCharsets.UTF_8));
        }
    }

    private static String qualifiedFunctionArn(LambdaFunction fn, String version) {
        String arn = fn.getFunctionArn();
        return arn.endsWith(":" + version) ? arn : arn + ":" + version;
    }

    private static String executedVersion(LambdaFunction fn) {
        String version = fn.getVersion();
        return version == null || version.isBlank() ? DEFAULT_VERSION : version;
    }

    private static String side(boolean failed) {
        return failed ? "OnFailure" : "OnSuccess";
    }
}
