package io.floci.aws.services.ecs.container;

import java.io.Closeable;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Holds the runtime Docker container IDs for a running ECS task.
 * Maps container names to Docker IDs and Docker IDs to their log stream handles.
 */
public class EcsTaskHandle {

    /**
     * The grace period a container gets when its definition does not ask for one.
     *
     * <p>30 seconds, as on ECS (the agent's {@code ECS_CONTAINER_STOP_TIMEOUT} default, and
     * Fargate's). StopTask answers {@code STOPPING} at once and tears the task down afterwards, so
     * the grace no longer holds the caller. A {@code stopTimeout} the task definition asks for is
     * honoured as given.
     */
    public static final int DEFAULT_STOP_TIMEOUT_SECONDS = 30;

    private final String taskArn;
    private final Map<String, String> containerIds;   // containerName → dockerId
    private final Map<String, Closeable> logStreamsByContainerId;
    private final String firelensVolumeName;
    private final String networkInterfaceId;
    private final String region;
    private final Set<String> taskVolumeNames;
    /** Per-container {@code stopTimeout}, so teardown waits as long as the task definition asked. */
    private final Map<String, Integer> stopTimeouts;
    /** The longest grace period any container gets from now on, whatever its {@code stopTimeout}. */
    private volatile int longestStopTimeout = Integer.MAX_VALUE;
    /** Docker ids of the containers Docker is stopping at the moment. */
    private final Set<String> stopping = ConcurrentHashMap.newKeySet();
    /** By container name, the containers that depend on it and have to end before it is stopped. */
    private Map<String, Set<String>> dependents = Map.of();
    /**
     * When each container finished, read during teardown. Docker forgets a container once it is
     * removed, so the time has to be kept here for the caller that stamps the task's containers.
     */
    private final Map<String, Instant> finishedAt = new LinkedHashMap<>();
    /** Exit codes read before Docker removes a container, retained across teardown retries. */
    private final Map<String, Integer> exitCodes = new LinkedHashMap<>();
    /** What starting a container again takes, for the containers with an enabled restart policy. */
    private final Map<String, Restart> restarts = new LinkedHashMap<>();
    /** Container names confirmed removed, including those whose exit code was unavailable. */
    private final Set<String> removedContainers = new HashSet<>();
    /**
     * Whether Docker kept the helper holding the task's network namespace when it was removed, so its
     * removal still has to be retried while it holds the task's host ports and link-local address.
     */
    private boolean namespaceHelperPending;
    /** Whether the task is a bridge one whose Service Connect proxy has a helper of its own to remove. */
    private boolean serviceConnectHelper;

    public EcsTaskHandle(String taskArn, Map<String, String> containerIds,
                         Map<String, Closeable> logStreamsByContainerId) {
        this(taskArn, containerIds, logStreamsByContainerId, null, null, null);
    }

    public EcsTaskHandle(String taskArn, Map<String, String> containerIds,
                         Map<String, Closeable> logStreamsByContainerId,
                         String firelensVolumeName, String networkInterfaceId, String region) {
        this(taskArn, containerIds, logStreamsByContainerId, firelensVolumeName,
                networkInterfaceId, region, Map.of());
    }

    public EcsTaskHandle(String taskArn, Map<String, String> containerIds,
                         Map<String, Closeable> logStreamsByContainerId,
                         String firelensVolumeName, String networkInterfaceId, String region,
                         Map<String, Integer> stopTimeouts) {
        this(taskArn, containerIds, logStreamsByContainerId, firelensVolumeName,
                networkInterfaceId, region, stopTimeouts, Set.of());
    }

    public EcsTaskHandle(String taskArn, Map<String, String> containerIds,
                         Map<String, Closeable> logStreamsByContainerId,
                         String firelensVolumeName, String networkInterfaceId, String region,
                         Map<String, Integer> stopTimeouts, Set<String> taskVolumeNames) {
        this.taskArn = taskArn;
        this.containerIds = new LinkedHashMap<>(containerIds);
        this.logStreamsByContainerId = new LinkedHashMap<>(logStreamsByContainerId);
        this.firelensVolumeName = firelensVolumeName;
        this.networkInterfaceId = networkInterfaceId;
        this.region = region;
        this.taskVolumeNames = new LinkedHashSet<>(taskVolumeNames);
        if (firelensVolumeName != null) {
            this.taskVolumeNames.add(firelensVolumeName);
        }
        this.stopTimeouts = new LinkedHashMap<>(stopTimeouts);
    }

    /**
     * What a container needs each time it starts, besides Docker's start.
     *
     * @param portsHolder       the Docker container that publishes its ports: itself, or the task's namespace helper
     * @param registerAddresses registers the addresses Docker gave it
     * @param followLog         follows its log from the given time on, null for all of it; gives null when nothing does
     */
    record Restart(String portsHolder, Runnable registerAddresses, Function<Instant, Closeable> followLog) {}

    void recordRestart(String containerName, Restart restart) {
        restarts.put(containerName, restart);
    }

    /** Null for a container without an enabled restart policy, and for one of a handle rebuilt from the task. */
    Restart restartOf(String containerName) {
        return restarts.get(containerName);
    }

    void recordLogStream(String containerId, Closeable logStream) {
        logStreamsByContainerId.put(containerId, logStream);
    }

    public String getTaskArn() { return taskArn; }
    public Map<String, String> getContainerIds() { return containerIds; }
    public Map<String, Closeable> getLogStreamsByContainerId() { return logStreamsByContainerId; }
    public String getFirelensVolumeName() { return firelensVolumeName; }
    public String getNetworkInterfaceId() { return networkInterfaceId; }
    public String getRegion() { return region; }
    public Set<String> getTaskVolumeNames() { return Set.copyOf(taskVolumeNames); }

    public void recordTaskVolumeRemoved(String volumeName) {
        taskVolumeNames.remove(volumeName);
    }

    public boolean hasTaskVolumes() {
        return !taskVolumeNames.isEmpty();
    }

    /**
     * The container's {@code stopTimeout} in seconds, or {@link #DEFAULT_STOP_TIMEOUT_SECONDS}, but no more than
     * {@link #limitStopTimeouts} allows.
     */
    public int stopTimeoutFor(String containerName) {
        return Math.min(stopTimeouts.getOrDefault(containerName, DEFAULT_STOP_TIMEOUT_SECONDS), longestStopTimeout);
    }

    /** Shortens every longer grace period to {@code seconds}, for the stops that have not begun yet. */
    public void limitStopTimeouts(int seconds) {
        longestStopTimeout = seconds;
    }

    void recordStopping(String dockerId, boolean isStopping) {
        if (isStopping) {
            stopping.add(dockerId);
        } else {
            stopping.remove(dockerId);
        }
    }

    /** Docker ids of the containers whose grace period is running. */
    public Set<String> getStopping() {
        return Set.copyOf(stopping);
    }

    public void recordDependents(Map<String, Set<String>> dependentsByContainer) {
        dependents = Map.copyOf(dependentsByContainer);
    }

    /** The containers of this task that have to end before {@code containerName} is stopped. */
    List<String> dependentsOf(String containerName) {
        return dependents.getOrDefault(containerName, Set.of()).stream().filter(containerIds::containsKey).toList();
    }

    /** Notes when a container finished. A null is ignored, so a failed read leaves no entry. */
    public void recordFinishedAt(String containerName, Instant instant) {
        if (instant != null) {
            finishedAt.put(containerName, instant);
        }
    }

    /** When each container finished, for the containers teardown could read a time for. */
    public Map<String, Instant> getFinishedAt() {
        return finishedAt;
    }

    public Integer getRecordedExitCode(String containerName) {
        return exitCodes.get(containerName);
    }

    public void recordExitCode(String containerName, Integer exitCode) {
        if (exitCode != null) {
            exitCodes.putIfAbsent(containerName, exitCode);
        }
    }

    public void recordContainerRemoved(String containerName) {
        removedContainers.add(containerName);
    }

    public boolean isContainerRemoved(String containerName) {
        return removedContainers.contains(containerName);
    }

    public boolean allContainersRemoved() {
        return removedContainers.containsAll(containerIds.keySet());
    }

    /** Removes and returns the log stream that no longer needs task-level ownership. */
    public Closeable removeLogStream(String containerId) {
        return logStreamsByContainerId.remove(containerId);
    }

    public boolean hasOpenLogStreams() {
        return !logStreamsByContainerId.isEmpty();
    }

    public boolean isNamespaceHelperPending() {
        return namespaceHelperPending;
    }

    public void recordNamespaceHelperPending(boolean pending) {
        namespaceHelperPending = pending;
    }

    public boolean hasServiceConnectHelper() {
        return serviceConnectHelper;
    }

    public void recordServiceConnectHelper(boolean helper) {
        serviceConnectHelper = helper;
    }
}
