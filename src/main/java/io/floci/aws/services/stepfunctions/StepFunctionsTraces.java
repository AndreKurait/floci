package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import io.floci.aws.services.xray.XraySegmentRecorder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The X-Ray traces of the executions of state machines whose {@code tracingConfiguration.enabled} is true. An
 * execution begins its trace when it starts, continuing the one its {@code traceHeader} names, else the one the
 * calling thread is in, else a new one. The functions its Lambda tasks invoke continue that trace, from whichever
 * thread the task runs on, and the state machine's own segment is written when the execution closes, once,
 * whichever path closes it.
 */
@ApplicationScoped
public class StepFunctionsTraces {

    private static final Set<String> CLOSED_STATUSES = Set.of("SUCCEEDED", "FAILED", "ABORTED", "TIMED_OUT");

    private final XraySegmentRecorder recorder;
    private final Map<String, XraySegmentRecorder.Trace> running = new ConcurrentHashMap<>();

    /** Traces nothing: the recorder is not there. */
    StepFunctionsTraces() {
        this(null);
    }

    @Inject
    public StepFunctionsTraces(XraySegmentRecorder recorder) {
        this.recorder = recorder;
    }

    /**
     * An execution is starting. The header it was given, if any, is the one DescribeExecution returns; when the
     * state machine is traced and the header does not say the request is unsampled, it is the trace the execution
     * began instead.
     */
    void begin(Execution exec, StateMachine stateMachine, String receivedHeader) {
        exec.setTraceHeader(receivedHeader);
        if (recorder == null || !tracingEnabled(stateMachine)) {
            return;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(exec.getExecutionArn());
        String parent = receivedHeader != null ? receivedHeader : recorder.currentHeader();
        Optional<XraySegmentRecorder.Trace> trace = recorder.begin(arn.accountId(), arn.region(), parent);
        trace.ifPresent(began -> {
            running.put(exec.getExecutionArn(), began);
            exec.setTraceHeader(began.header());
        });
    }

    /** The header the functions an execution invokes continue, or null when the execution is not traced. */
    String header(String executionArn) {
        XraySegmentRecorder.Trace trace = executionArn != null ? running.get(executionArn) : null;
        return trace != null ? trace.header() : null;
    }

    /** An execution closed: the segment of its state machine is written. A second report adds nothing. */
    void end(Execution exec) {
        String status = exec.getStatus();
        if (recorder == null || status == null || !CLOSED_STATUSES.contains(status)) {
            return;
        }
        XraySegmentRecorder.Trace trace = running.remove(exec.getExecutionArn());
        if (trace == null) {
            return;
        }
        AwsArnUtils.Arn stateMachine = AwsArnUtils.parse(exec.getStateMachineArn());
        recorder.recordStateMachine(trace, stateMachine.resourceAfterType(), exec.getStateMachineArn(),
                "FAILED".equals(status) || "TIMED_OUT".equals(status), "ABORTED".equals(status));
    }

    void reset() {
        running.clear();
    }

    /** Forgets the traces of the account's executions that have not ended. */
    void purgeAccount(String accountId) {
        running.keySet().removeIf(executionArn -> accountId.equals(AwsArnUtils.accountOrDefault(executionArn, null)));
    }

    private static boolean tracingEnabled(StateMachine stateMachine) {
        JsonNode tracing = stateMachine.getTracingConfiguration();
        return tracing != null && tracing.path("enabled").asBoolean(false);
    }
}
