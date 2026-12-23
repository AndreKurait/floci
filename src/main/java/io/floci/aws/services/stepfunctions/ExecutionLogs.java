package io.floci.aws.services.stepfunctions;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.LogDeliveryBuffer;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.core.common.docker.ContainerLogSink;
import io.floci.aws.lifecycle.ShutdownHook;
import io.floci.aws.lifecycle.ShutdownOrder;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsResourceType;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.services.stepfunctions.model.HistoryEvent;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import io.floci.core.lifecycle.Resettable;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Delivers the history events of executions to the CloudWatch Logs log group the logging configuration of their state
 * machine names, as an execution records them. An execution only hands an event over: the lines are written every
 * second on a thread of their own, so a delivery can neither fail an execution nor hold it up. Delivery is best-effort,
 * as the developer guide's "Logging execution history" page says AWS's is: events for a log group that is gone are
 * dropped, and so are those beyond {@value #MAX_PENDING_EVENTS} waiting for one state machine's next delivery.
 */
@ApplicationScoped
public class ExecutionLogs implements Resettable, ShutdownHook, AccountPurgeable {

    static final int MAX_PENDING_EVENTS = 100_000;
    /**
     * The most bytes of an event's {@code input} or {@code output} a line carries. The guide: "If escaped input or
     * escaped output sent to CloudWatch Logs exceeds 248KB, it will be truncated as a result of CloudWatch Logs
     * quotas." Its current text gives no number, and none for what is left: Floci keeps the first 248 KiB.
     */
    static final int MAX_DATA_BYTES = 248 * 1024;

    private static final Logger LOG = Logger.getLogger(ExecutionLogs.class);
    private static final long INTERVAL_SECONDS = 1;
    // PutLogEvents: "The maximum batch size is 1,048,576 bytes. This size is calculated as the sum of all event
    // messages in UTF-8, plus 26 bytes for each log event", and "The maximum number of log events in a batch is 10,000."
    private static final int MAX_BATCH_BYTES = 1_048_576;
    private static final int EVENT_OVERHEAD_BYTES = 26;
    private static final int MAX_BATCH_EVENTS = 10_000;
    private static final BiConsumer<String, HistoryEvent> NOT_LOGGED = (executionArn, event) -> { };

    // The "Log levels for Step Functions execution events" table of the same page. Level ALL logs every event, those
    // the table does not list (Activity*, EvaluationFailed, MapRunStarted, MapRunSucceeded) among them.
    static final Set<String> FATAL_EVENTS = Set.of("ExecutionAborted", "ExecutionFailed", "ExecutionTimedOut");
    static final Set<String> ERROR_EVENTS = Set.of("ExecutionAborted", "ExecutionFailed", "ExecutionTimedOut",
            "FailStateEntered", "LambdaFunctionFailed", "LambdaFunctionScheduleFailed", "LambdaFunctionStartFailed",
            "LambdaFunctionTimedOut", "MapIterationAborted", "MapIterationFailed", "MapRunAborted", "MapRunFailed",
            "MapStateAborted", "MapStateFailed", "ParallelStateAborted", "ParallelStateFailed", "TaskFailed",
            "TaskStartFailed", "TaskStateAborted", "TaskSubmitFailed", "TaskTimedOut", "WaitStateAborted");

    // What a line leaves out without includeExecutionData. GetExecutionHistory keeps parameters; a log line does not.
    private static final List<String> DATA_FIELDS =
            List.of("input", "inputDetails", "output", "outputDetails", "parameters");
    // The same data of a child execution, in the description of it that is the cause its .sync task failed with.
    private static final List<String> CHILD_DATA_FIELDS = List.of("Input", "InputDetails", "Output", "OutputDetails");

    // What the execution role needs to set the delivery up. The guide's policy lists logs:CreateLogStream and
    // logs:PutLogEvents too, but AWS's suite creates a logged state machine with a role that has only these.
    static final List<String> DELIVERY_ACTIONS = List.of("logs:CreateLogDelivery", "logs:GetLogDelivery",
            "logs:UpdateLogDelivery", "logs:DeleteLogDelivery", "logs:ListLogDeliveries", "logs:PutResourcePolicy",
            "logs:DescribeResourcePolicies", "logs:DescribeLogGroups");

    private static final DateTimeFormatter STREAM_HOUR =
            DateTimeFormatter.ofPattern("yyyy-MM-dd-HH").withZone(ZoneOffset.UTC);

    /**
     * Where a state machine's events go, its execution role, and the customer managed key that encrypts its
     * executions, or null.
     */
    record Log(String stateMachineArn, String stateMachineName, String accountId, String region, String logGroup,
               boolean includeExecutionData, String roleArn, EncryptionKey key) {
    }

    private record Entry(String executionArn, HistoryEvent event) {
    }

    private final ContainerLogSink sink;
    private final ServiceCallAuthorizer authorizer;
    private final ServiceRoleCallAuthorizer roles;
    private final StepFunctionsKeyAuthorizer keyAuthorizer;
    private final ObjectMapper objectMapper;
    private final LogDeliveryBuffer<Log, Entry> buffer;

    @Inject
    public ExecutionLogs(ContainerLogSink sink, ServiceCallAuthorizer authorizer, ServiceRoleCallAuthorizer roles,
                         StepFunctionsKeyAuthorizer keyAuthorizer, ObjectMapper objectMapper, EmulatorConfig config) {
        this(sink, authorizer, roles, keyAuthorizer, objectMapper, config.services().stepfunctions().enabled(),
                MAX_PENDING_EVENTS);
    }

    ExecutionLogs(ContainerLogSink sink, ServiceCallAuthorizer authorizer, ServiceRoleCallAuthorizer roles,
                  StepFunctionsKeyAuthorizer keyAuthorizer, ObjectMapper objectMapper, boolean enabled,
                  int maxPendingEvents) {
        this.sink = sink;
        this.authorizer = authorizer;
        this.roles = roles;
        this.keyAuthorizer = keyAuthorizer;
        this.objectMapper = objectMapper;
        this.buffer = new LogDeliveryBuffer<>("stepfunctions-execution-logs", enabled, INTERVAL_SECONDS,
                Clock.systemUTC(), maxPendingEvents, log -> "log events of state machine " + log.stateMachineArn(),
                (log, entries, now) -> RequestScopes.runAs(log.accountId(), log.region(),
                        () -> write(log, entries)));
    }

    /**
     * The name of the log stream for an event of {@code stateMachineName} at {@code time}. No AWS page describes it.
     * The two real names published, {@code states/<state machine>/2024-04-24-11-50/00000000} holding an event of 11:54
     * and {@code states/<state machine>/2022-11-10-15-50/7851b2d9} one of 15:52, give the shape; that a stream covers
     * ten minutes and that its last part is always eight zeros are Floci's reading.
     */
    static String logStream(String stateMachineName, Instant time) {
        return "states/" + stateMachineName + "/" + STREAM_HOUR.format(time)
                + "-" + time.atZone(ZoneOffset.UTC).getMinute() / 10 + "0/00000000";
    }

    void onStart(@Observes StartupEvent ignored) {
        buffer.start();
    }

    /**
     * Refuses, with IAM enforcement on, a state machine that logs as {@code configuration} gives with a role that
     * cannot set the delivery up. The guide: "When you call CreateStateMachine or UpdateStateMachine API endpoints,
     * make sure the IAM role specified in the roleArn parameter provides the necessary permissions". Both messages are
     * the ones AWS's evaluation suite records.
     *
     * @throws AwsException {@code AccessDeniedException} when Step Functions may not assume the role for this state
     *         machine, or the role lacks one of {@link #DELIVERY_ACTIONS}
     */
    void authorizeRole(String stateMachineArn, String roleArn, JsonNode configuration) {
        if (!roles.enforcementEnabled() || "OFF".equals(level(configuration))) {
            return;
        }
        AwsArnUtils.Arn stateMachine = AwsArnUtils.parse(stateMachineArn);
        if (!roles.withServiceRoleSession("states", roleArn, stateMachineArn, stateMachine.accountId(),
                session -> true, false)) {
            throw new AwsException("AccessDeniedException", "Neither the global service principal "
                    + ServicePrincipals.of("states")
                    + ", nor the regional one is authorized to assume the provided role.", 400);
        }
        for (String action : DELIVERY_ACTIONS) {
            if (roles.authorizeUnscoped("states", roleArn, action, stateMachineArn, stateMachine.accountId(),
                    stateMachine.region()) != Decision.ALLOW) {
                LOG.debugv("Role {0} of state machine {1} may not {2}", roleArn, stateMachineArn, action);
                throw new AwsException("AccessDeniedException",
                        "The state machine IAM Role is not authorized to access the Log Destination", 400);
            }
        }
    }

    private static String level(JsonNode configuration) {
        return configuration == null ? "OFF" : JsonNodes.asText(configuration.path("level"), "OFF");
    }

    /**
     * What takes each event {@code execution} records, under the logging configuration its state machine had when it
     * started.
     */
    Consumer<HistoryEvent> of(Execution execution) {
        BiConsumer<String, HistoryEvent> log =
                of(execution.getStartedConfiguration(), execution.getStateMachineArn());
        String executionArn = execution.getExecutionArn();
        return event -> log.accept(executionArn, event);
    }

    /**
     * What takes the ARN of an execution and an event it records, for the executions that run as {@code stateMachine},
     * whose unqualified ARN is {@code stateMachineArn}.
     */
    BiConsumer<String, HistoryEvent> of(StateMachine stateMachine, String stateMachineArn) {
        JsonNode configuration = stateMachine == null ? null : stateMachine.getLoggingConfiguration();
        String level = level(configuration);
        if ("OFF".equals(level)) {
            return NOT_LOGGED;
        }
        Optional<Log> log = log(stateMachine, stateMachineArn, configuration);
        if (log.isEmpty()) {
            return NOT_LOGGED;
        }
        return (executionArn, event) -> {
            if (logs(level, event.getType())) {
                buffer.record(log.get(), new Entry(executionArn, event));
            }
        };
    }

    private static boolean logs(String level, String type) {
        return switch (level) {
            case "ALL" -> true;
            case "ERROR" -> ERROR_EVENTS.contains(type);
            case "FATAL" -> FATAL_EVENTS.contains(type);
            default -> false;
        };
    }

    /** Empty for a destination that names no log group, or one of an account other than the state machine's. */
    private static Optional<Log> log(StateMachine stateMachine, String stateMachineArn, JsonNode configuration) {
        String destination = JsonNodes.asText(configuration.path("destinations").path(0)
                .path("cloudWatchLogsLogGroup").path("logGroupArn"), null);
        String prefix = CloudWatchLogsResourceType.LOG_GROUP.prefix();
        if (!AwsArnUtils.isArnFor(destination, "logs")
                || !AwsArnUtils.parse(destination).resource().startsWith(prefix)) {
            LOG.debugv("State machine {0} logs to no log group: {1}", stateMachineArn, destination);
            return Optional.empty();
        }
        AwsArnUtils.Arn logGroup = AwsArnUtils.parse(destination);
        String accountId = AwsArnUtils.parse(stateMachineArn).accountId();
        if (!accountId.equals(logGroup.accountId())) {
            LOG.debugv("State machine {0} does not log to another account''s log group: {1}",
                    stateMachineArn, destination);
            return Optional.empty();
        }
        String name = logGroup.resource().substring(prefix.length());
        return Optional.of(new Log(stateMachineArn, stateMachine.getName(), accountId,
                logGroup.region(), name.endsWith(":*") ? name.substring(0, name.length() - ":*".length()) : name,
                JsonNodes.asBoolean(configuration.path("includeExecutionData"), false),
                stateMachine.getRoleArn(),
                EncryptionKey.of(stateMachine.getEncryptionConfiguration(), stateMachineArn).orElse(null)));
    }

    /** Delivers every event kept so far, unless a reset is under way. */
    void deliver() {
        buffer.deliver();
    }

    @Override
    public String shutdownHookName() {
        return "Step Functions execution logs";
    }

    // Before storage is flushed, so the last events are persisted with everything else.
    @Override
    public int shutdownOrder() {
        return ShutdownOrder.STREAM_CONSUMERS + 50;
    }

    @Override
    public void onShutdown() {
        buffer.deliverAndStop();
    }

    @Override
    public void beforeReset() {
        buffer.pause();
    }

    // Events recorded before a reset would otherwise reach a log group of the same name created after it.
    @Override
    public void clear() {
        buffer.clear();
    }

    /** Drops the account's events that wait for a delivery. */
    @Override
    public void purgeAccount(String accountId) {
        buffer.discard(log -> accountId.equals(log.accountId()));
    }

    @Override
    public void afterReset() {
        buffer.resume();
    }

    private void write(Log log, List<Entry> entries) {
        if (log.key() != null) {
            Optional<String> refusal = encryptionRefusal(log);
            if (refusal.isPresent()) {
                LOG.debugv("Dropped {0} log events of state machine {1}: {2}", entries.size(), log.stateMachineArn(),
                        refusal.get());
                return;
            }
        }
        String stream = null;
        List<ContainerLogSink.Event> batch = new ArrayList<>();
        int batchBytes = 0;
        for (Entry entry : entries) {
            long time = Math.round(entry.event().getTimestamp() * 1000);
            String line = line(entry, time, log.includeExecutionData());
            int bytes = line.getBytes(StandardCharsets.UTF_8).length + EVENT_OVERHEAD_BYTES;
            String entryStream = logStream(log.stateMachineName(), Instant.ofEpochMilli(time));
            if (!batch.isEmpty() && (!entryStream.equals(stream) || batchBytes + bytes > MAX_BATCH_BYTES
                    || batch.size() == MAX_BATCH_EVENTS)) {
                put(log, stream, batch);
                batch = new ArrayList<>();
                batchBytes = 0;
            }
            stream = entryStream;
            batch.add(new ContainerLogSink.Event(time, line));
            batchBytes += bytes;
        }
        put(log, stream, batch);
    }

    /**
     * Why the events of a state machine encrypted with a customer managed key cannot be encrypted by its execution
     * role and decrypted by CloudWatch Logs, or nothing. The guide asks for both permissions and names no operation
     * that is refused without them, so they are checked where the key is used: "Logging a workflow will not work
     * without above grant", as AWS's blog post on these keys says of the second.
     */
    private Optional<String> encryptionRefusal(Log log) {
        Optional<String> refusal = keyAuthorizer.logEncryptionRefusal(log.roleArn(), log.key());
        if (refusal.isPresent()) {
            return refusal;
        }
        // "you must allow delivery.logs.amazonaws.com to do kms:Decrypt action from your AWS KMS key policy"
        return authorizer.authorize("delivery.logs", "kms:Decrypt", log.key().keyId(), log.stateMachineArn(),
                log.accountId()) == Decision.ALLOW ? Optional.empty()
                : Optional.of("its key does not let CloudWatch Logs decrypt them");
    }

    private void put(Log log, String stream, List<ContainerLogSink.Event> events) {
        sink.ensureStream(log.accountId(), log.logGroup(), stream, log.region());
        try {
            sink.putEvents(log.accountId(), log.logGroup(), stream, events, log.region());
        } catch (AwsException e) {
            LOG.debugv("Dropped {0} log events of state machine {1} for log group {2}: {3}",
                    events.size(), log.stateMachineArn(), log.logGroup(), e.getMessage());
        }
    }

    /**
     * The log line of an event. No AWS page describes it; this is the one published in the README of
     * aws-samples/masking-sensitive-express-step-functions, whose {@code type}, {@code event_timestamp} and
     * {@code execution_arn} the CloudWatch Logs Insights queries of the developer guide read too: the event as
     * GetExecutionHistory gives it, with each member of its own as a string.
     */
    private String line(Entry entry, long time, boolean includeExecutionData) {
        HistoryEvent event = entry.event();
        ObjectNode details = event.getDetails() == null ? objectMapper.createObjectNode()
                : objectMapper.valueToTree(event.getDetails());
        if (includeExecutionData) {
            truncate(details, "input");
            truncate(details, "output");
        } else {
            details.remove(DATA_FIELDS);
            if (details.has("cause")) {
                details.put("cause", withoutChildData(JsonNodes.asText(details.path("cause"), null)));
            }
        }
        ObjectNode line = objectMapper.createObjectNode();
        line.put("id", Long.toString(event.getId()));
        line.put("type", event.getType());
        line.set("details", details);
        line.put("previous_event_id", Long.toString(event.getPreviousEventId() == null ? 0 : event.getPreviousEventId()));
        line.put("event_timestamp", Long.toString(time));
        line.put("execution_arn", entry.executionArn());
        // Floci does not redrive executions.
        line.put("redrive_count", "0");
        return objectMapper.writeValueAsString(line);
    }

    /** Cuts {@code field} to {@link #MAX_DATA_BYTES} as the line writes it, escaped and in UTF-8, and says so. */
    private static void truncate(ObjectNode details, String field) {
        String data = JsonNodes.asText(details.path(field), null);
        if (data == null) {
            return;
        }
        int bytes = 0;
        for (int end = 0; end < data.length(); ) {
            int character = data.codePointAt(end);
            bytes += escapedBytes(character);
            if (bytes > MAX_DATA_BYTES) {
                details.put(field, data.substring(0, end));
                details.putObject(field + "Details").put("truncated", true);
                return;
            }
            end += Character.charCount(character);
        }
    }

    private static int escapedBytes(int character) {
        if (character < 0x20) {
            return "\b\t\n\f\r".indexOf(character) >= 0 ? 2 : 6;
        }
        if (character < 0x80) {
            return character == '"' || character == '\\' ? 2 : 1;
        }
        if (character < 0x800) {
            return 2;
        }
        return character < 0x10000 ? 3 : 4;
    }

    /**
     * {@code cause} without a child execution's data: the cause a {@code .sync} task fails with describes the child
     * that failed, its input included, and that child's own cause may describe another.
     */
    private String withoutChildData(String cause) {
        if (cause == null || !cause.startsWith("{")) {
            return cause;
        }
        try {
            if (objectMapper.readTree(cause) instanceof ObjectNode child && child.has("ExecutionArn")
                    && child.has("StateMachineArn")) {
                child.remove(CHILD_DATA_FIELDS);
                if (child.has("Cause")) {
                    child.put("Cause", withoutChildData(JsonNodes.asText(child.path("Cause"), null)));
                }
                return objectMapper.writeValueAsString(child);
            }
        } catch (JacksonException e) {
            LOG.debugv("The cause of a failure starts like a JSON object and is not one: {0}", e.getMessage());
        }
        return cause;
    }
}
