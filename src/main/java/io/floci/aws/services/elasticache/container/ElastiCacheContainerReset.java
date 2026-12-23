package io.floci.aws.services.elasticache.container;

import io.floci.aws.core.common.ContainerTeardowns;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;

import java.util.List;
import java.util.Map;

final class ElastiCacheContainerReset {

    private ElastiCacheContainerReset() {
    }

    static void stopAll(Map<String, ElastiCacheContainerHandle> activeContainers,
                        ContainerLifecycleManager lifecycleManager) {
        ContainerTeardowns.stopForReset(List.copyOf(activeContainers.values()), handle -> {
            lifecycleManager.stopAndRemoveStrict(handle.getContainerId(), handle.getLogStream(), 5, true);
            activeContainers.remove(handle.getGroupId(), handle);
        });
    }

    /** Whether {@code containerId} runs under {@code id}, which caches of two accounts can share. */
    static boolean runs(Map<String, ElastiCacheContainerHandle> activeContainers, String id, String containerId) {
        ElastiCacheContainerHandle handle = activeContainers.get(id);
        return handle != null && handle.getContainerId().equals(containerId);
    }

    /** Stops the container under {@code id}. One Docker does not confirm gone stays known, and this throws. */
    static void stop(Map<String, ElastiCacheContainerHandle> activeContainers,
                     ContainerLifecycleManager lifecycleManager, String id) {
        ElastiCacheContainerHandle handle = activeContainers.get(id);
        if (handle != null) {
            lifecycleManager.stopAndRemoveStrict(handle.getContainerId(), handle.getLogStream(), 5, true);
            activeContainers.remove(id, handle);
        }
    }
}
