package io.floci.aws.services.lambda.launcher;

import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.VolumeRemoval;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;

/** The volumes of a Docker daemon, answered for by a mocked {@link ContainerLifecycleManager}. */
final class FakeVolumes {

    /** Each volume's labels. A volume Floci made carries {@code floci=true}. */
    final Map<String, Map<String, String>> labels = new ConcurrentHashMap<>();
    /** Volumes a container has, which Docker does not remove. */
    final Set<String> inUse = ConcurrentHashMap.newKeySet();
    final List<String> removed = new CopyOnWriteArrayList<>();
    /** Whether the daemon answers. */
    volatile boolean reachable = true;

    static FakeVolumes behind(ContainerLifecycleManager lifecycleManager) {
        FakeVolumes volumes = new FakeVolumes();
        lenient().doAnswer(call -> {
            volumes.create(call.getArgument(0), call.getArgument(1));
            return null;
        }).when(lifecycleManager).ensureOwnedVolume(anyString(), any());
        lenient().when(lifecycleManager.tryVolumeLabels(anyString())).thenAnswer(call ->
                volumes.reachable ? Optional.ofNullable(volumes.labels.get(call.<String>getArgument(0)))
                        : Optional.empty());
        lenient().when(lifecycleManager.tryVolumePresent(anyString())).thenAnswer(call ->
                volumes.reachable ? Optional.of(volumes.labels.containsKey(call.<String>getArgument(0)))
                        : Optional.empty());
        lenient().when(lifecycleManager.removeOwnedVolumeOutcome(anyString()))
                .thenAnswer(call -> volumes.remove(call.getArgument(0)));
        return volumes;
    }

    private void create(String volume, Map<String, String> wanted) {
        Map<String, String> made = new HashMap<>(wanted);
        made.put("floci", "true");
        if (!labels.computeIfAbsent(volume, name -> made).containsKey("floci")) {
            throw new IllegalStateException("Volume " + volume + " is held by a volume Floci did not create");
        }
    }

    private VolumeRemoval remove(String volume) {
        if (!reachable || inUse.contains(volume)) {
            return VolumeRemoval.FAILED;
        }
        Map<String, String> held = labels.get(volume);
        if (held != null && !held.containsKey("floci")) {
            return VolumeRemoval.KEPT_FOREIGN;
        }
        if (labels.remove(volume) != null) {
            removed.add(volume);
        }
        return VolumeRemoval.REMOVED;
    }
}
