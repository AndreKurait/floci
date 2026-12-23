package io.floci.aws.services.lambda.launcher;

import io.floci.aws.core.common.docker.ContainerExitWatcher;
import io.floci.aws.services.lambda.launcher.ExtensionShutdownWait.ExtensionExec;
import io.floci.aws.services.lambda.model.ContainerState;
import io.floci.aws.services.lambda.runtime.RuntimeApiServer;

import java.io.Closeable;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Wraps a running Lambda Docker container and its associated Runtime API server.
 */
public class ContainerHandle {

    private final String containerId;
    private final String functionName;
    private final RuntimeApiServer runtimeApiServer;
    private final long createdAt;
    private final boolean hotReload;
    private final String executionRoleAccessKeyId;
    private final String executionRoleSessionAccountId;
    private final LambdaVpcNetworkManager.Attachment vpcNetwork;
    private volatile ContainerState state;
    private volatile long lastUsedMs;
    private Closeable logStream;
    private Function<Boolean, Supplier<String>> logTailReader = initialization -> () -> "";
    private final AtomicBoolean invoked = new AtomicBoolean();
    private ContainerExitWatcher exitWatcher;
    private Map<String, ExtensionExec> extensionExecs = Map.of();
    private Long extensionShutdownStartedNanos;
    private ExtensionShutdownWait extensionShutdownWait;
    private String dnsResolverVolume;
    private boolean runtimeApiReleased;
    private String appConfigAgentRelay;

    public ContainerHandle(String containerId, String functionName,
                           RuntimeApiServer runtimeApiServer, ContainerState state) {
        this(containerId, functionName, runtimeApiServer, state, false);
    }

    public ContainerHandle(String containerId, String functionName,
                           RuntimeApiServer runtimeApiServer, ContainerState state, boolean hotReload) {
        this(containerId, functionName, runtimeApiServer, state, hotReload, null, null);
    }

    public ContainerHandle(String containerId, String functionName,
                           RuntimeApiServer runtimeApiServer, ContainerState state, boolean hotReload,
                           String executionRoleAccessKeyId, String executionRoleSessionAccountId) {
        this(containerId, functionName, runtimeApiServer, state, hotReload, executionRoleAccessKeyId,
                executionRoleSessionAccountId, null);
    }

    ContainerHandle(String containerId, String functionName,
                    RuntimeApiServer runtimeApiServer, ContainerState state, boolean hotReload,
                    String executionRoleAccessKeyId, String executionRoleSessionAccountId,
                    LambdaVpcNetworkManager.Attachment vpcNetwork) {
        this.containerId = containerId;
        this.functionName = functionName;
        this.runtimeApiServer = runtimeApiServer;
        this.state = state;
        this.hotReload = hotReload;
        this.executionRoleAccessKeyId = executionRoleAccessKeyId;
        this.executionRoleSessionAccountId = executionRoleSessionAccountId;
        this.vpcNetwork = vpcNetwork;
        this.createdAt = System.currentTimeMillis();
        this.lastUsedMs = this.createdAt;
    }

    public String getContainerId() { return containerId; }
    /** The container that relays the function to the AWS AppConfig agent, or null when it attaches no such layer. */
    String getAppConfigAgentRelay() { return appConfigAgentRelay; }
    void setAppConfigAgentRelay(String relay) { this.appConfigAgentRelay = relay; }
    public String getFunctionName() { return functionName; }
    public boolean isHotReload() { return hotReload; }
    public String getExecutionRoleAccessKeyId() { return executionRoleAccessKeyId; }
    public String getExecutionRoleSessionAccountId() { return executionRoleSessionAccountId; }
    LambdaVpcNetworkManager.Attachment getVpcNetwork() { return vpcNetwork; }
    public RuntimeApiServer getRuntimeApiServer() { return runtimeApiServer; }
    public long getCreatedAt() { return createdAt; }
    public long getLastUsedMs() { return lastUsedMs; }
    public void touchLastUsed(long nowMs) { this.lastUsedMs = nowMs; }
    public ContainerState getState() { return state; }
    public void setState(ContainerState state) { this.state = state; }

    public Closeable getLogStream() { return logStream; }
    public void setLogStream(Closeable logStream) { this.logStream = logStream; }
    String getDnsResolverVolume() { return dnsResolverVolume; }
    void setDnsResolverVolume(String volume) { this.dnsResolverVolume = volume; }
    boolean isRuntimeApiReleased() { return runtimeApiReleased; }
    void markRuntimeApiReleased() { runtimeApiReleased = true; }

    void setExitWatcher(ContainerExitWatcher exitWatcher) { this.exitWatcher = exitWatcher; }

    void setExtensionExecs(Map<String, ExtensionExec> extensionExecs) {
        this.extensionExecs = Map.copyOf(extensionExecs);
    }

    /** When the first stop of this container began; a cleanup retry keeps the same deadline. */
    synchronized long beginExtensionShutdown(long nowNanos) {
        if (extensionShutdownStartedNanos == null) {
            extensionShutdownStartedNanos = nowNanos;
        }
        return extensionShutdownStartedNanos;
    }

    /**
     * The extension processes a stop of this container waits for. Selected by the first stop,
     * before it sends SHUTDOWN, and kept for cleanup retries like the deadline.
     */
    synchronized ExtensionShutdownWait extensionShutdownWait(Predicate<String> execExited) {
        if (extensionShutdownWait == null) {
            extensionShutdownWait = new ExtensionShutdownWait(
                    runtimeApiServer.extensionShutdownSubscriptions(), extensionExecs, execExited);
        }
        return extensionShutdownWait;
    }

    void cancelExitWatcher() {
        if (exitWatcher != null) {
            exitWatcher.cancel();
        }
    }

    public void setLogTailReader(Function<Boolean, Supplier<String>> reader) { this.logTailReader = reader; }

    /** The first invocation also owns the environment's initialization logs. */
    public Supplier<String> beginInvocation(boolean captureLogs) {
        boolean initialization = !invoked.getAndSet(true);
        return captureLogs ? logTailReader.apply(initialization) : null;
    }

    /** The invocation begun first has moved to another environment, so the next one is the first here. */
    public void withdrawFirstInvocation() {
        invoked.set(false);
    }

    /**
     * True once an extension in this container reported an init or exit error. Real AWS treats
     * both as fatal to the execution environment, so {@code WarmPool} must retire the container
     * instead of pooling or reusing it. Read from the container's {@code RuntimeApiServer}, which
     * is where extensions report the error; a handle with no runtime server (test fixtures) is
     * never faulted.
     */
    public boolean isFaulted() {
        return runtimeApiServer != null && runtimeApiServer.isFaulted();
    }
}
