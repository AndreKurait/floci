package io.floci.aws.services.stepfunctions.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.floci.aws.core.common.EpochSeconds;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class Execution {
    private String executionArn;
    private String stateMachineArn;
    private String stateMachineIncarnationId;
    private String stateMachineVersionArn;
    private String stateMachineAliasArn;
    private ExecutionConfiguration stateMachineConfiguration;
    private StateMachine startedConfiguration;
    private String name;
    // Written after everything else about the outcome, and read without the lock.
    private volatile String status = "RUNNING"; // RUNNING, SUCCEEDED, FAILED, TIMED_OUT, ABORTED
    private String input;
    private String output;
    private double startDate;
    private Double stopDate;
    private String error;
    private String cause;
    private String traceHeader;
    private String mapRunArn;
    private Integer itemCount;
    private List<HistoryEvent> history = new ArrayList<>();
    @JsonIgnore
    private transient Set<ExecutionStatusSubscription> statusSubscriptions;

    public Execution() {
        this.startDate = EpochSeconds.fromMillis(System.currentTimeMillis());
    }

    public String getExecutionArn() { return executionArn; }
    public void setExecutionArn(String executionArn) { this.executionArn = executionArn; }

    public String getStateMachineArn() { return stateMachineArn; }
    public void setStateMachineArn(String stateMachineArn) { this.stateMachineArn = stateMachineArn; }

    public String getStateMachineIncarnationId() { return stateMachineIncarnationId; }
    public void setStateMachineIncarnationId(String incarnationId) {
        this.stateMachineIncarnationId = incarnationId;
    }

    public String getStateMachineVersionArn() { return stateMachineVersionArn; }
    public void setStateMachineVersionArn(String stateMachineVersionArn) {
        this.stateMachineVersionArn = stateMachineVersionArn;
    }

    public String getStateMachineAliasArn() { return stateMachineAliasArn; }
    public void setStateMachineAliasArn(String stateMachineAliasArn) {
        this.stateMachineAliasArn = stateMachineAliasArn;
    }

    public ExecutionConfiguration getStateMachineConfiguration() { return stateMachineConfiguration; }
    public void setStateMachineConfiguration(ExecutionConfiguration configuration) {
        this.stateMachineConfiguration = configuration;
    }

    /** The state machine's definition, role and settings as they were when this execution started. */
    public StateMachine getStartedConfiguration() { return startedConfiguration; }
    public void setStartedConfiguration(StateMachine startedConfiguration) {
        this.startedConfiguration = startedConfiguration;
    }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getStatus() { return status; }
    public synchronized void setStatus(String status) {
        this.status = status;
        if (!"RUNNING".equals(status) && statusSubscriptions != null) {
            Set<ExecutionStatusSubscription> subscriptions = statusSubscriptions;
            statusSubscriptions = null;
            for (ExecutionStatusSubscription subscription : subscriptions) {
                subscription.signal();
            }
        }
    }

    synchronized void registerStatusSubscription(ExecutionStatusSubscription subscription) {
        if (!"RUNNING".equals(status)) {
            subscription.signal();
            return;
        }
        if (statusSubscriptions == null) {
            statusSubscriptions = new HashSet<>();
        }
        statusSubscriptions.add(subscription);
    }

    synchronized void unregisterStatusSubscription(ExecutionStatusSubscription subscription) {
        if (statusSubscriptions != null) {
            statusSubscriptions.remove(subscription);
            if (statusSubscriptions.isEmpty()) {
                statusSubscriptions = null;
            }
        }
    }

    public String getInput() { return input; }
    public void setInput(String input) { this.input = input; }

    public String getOutput() { return output; }
    public void setOutput(String output) { this.output = output; }

    public double getStartDate() { return startDate; }
    public void setStartDate(double startDate) { this.startDate = startDate; }

    public Double getStopDate() { return stopDate; }
    public void setStopDate(Double stopDate) { this.stopDate = stopDate; }

    public String getError() { return error; }
    public void setError(String error) { this.error = error; }

    public String getCause() { return cause; }
    public void setCause(String cause) { this.cause = cause; }

    /** The X-Ray trace header the execution runs under: the one it was started with, else the trace it began. */
    public String getTraceHeader() { return traceHeader; }
    public void setTraceHeader(String traceHeader) { this.traceHeader = traceHeader; }

    /** The Map Run whose Distributed Map started this execution as one of its children, or null for any other. */
    public String getMapRunArn() { return mapRunArn; }
    public void setMapRunArn(String mapRunArn) { this.mapRunArn = mapRunArn; }

    /** The items of the Map Run this child execution processes: one, or the size of its batch. */
    public Integer getItemCount() { return itemCount; }
    public void setItemCount(Integer itemCount) { this.itemCount = itemCount; }

    public List<HistoryEvent> getHistory() { return history; }
    public void setHistory(List<HistoryEvent> history) {
        this.history = history != null ? history : new ArrayList<>();
    }
}
