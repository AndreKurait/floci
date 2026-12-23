package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.command.ListVolumesResponse;
import com.github.dockerjava.api.model.Container;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.core.docker.LabelAliases;

import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * The containers and volumes this Floci keeps for one account in one service, found by their labels, which an account
 * purge removes. Each removal tries every one it finds, and throws when Docker cannot list them or one stays.
 */
public final class AccountContainers {

    private static final LabelAliases ALIASES = ContainerStorageHelper.CONTAINER_LABEL_ALIASES;

    private final ContainerLifecycleManager lifecycleManager;
    private final Map<String, String> filter;

    /** @param service the service label they carry, such as {@code emr-serverless} */
    public AccountContainers(ContainerLifecycleManager lifecycleManager, EmulatorConfig config, String service,
                             String accountId) {
        this.lifecycleManager = lifecycleManager;
        this.filter = Map.of(ContainerStorageHelper.SERVICE_LABEL, service,
                ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config),
                ContainerStorageHelper.ACCOUNT_LABEL, accountId);
    }

    /** Removes the containers whose component label {@code component} takes, which is null for one without it. */
    public void removeContainers(Predicate<String> component) {
        List<Container> containers = ALIASES.listByLabels(filter,
                labels -> lifecycleManager.getDockerClient().listContainersCmd().withShowAll(true)
                        .withLabelFilter(labels).exec(),
                Container::getId);
        AccountPurgeable.purgeEach(containers.stream()
                        .filter(container -> isOwn(container.getId(), container.getLabels(), component)).toList(),
                container -> lifecycleManager.removeIfExistsStrict(container.getId(), true));
    }

    /** Removes the volumes whose component label {@code component} takes, which is null for one without it. */
    public void removeVolumes(Predicate<String> component) {
        List<InspectVolumeResponse> volumes = ALIASES.listByLabels(filter, this::listVolumes,
                InspectVolumeResponse::getName);
        AccountPurgeable.purgeEach(volumes.stream()
                        .filter(volume -> isOwn(volume.getName(), volume.getLabels(), component)).toList(),
                volume -> lifecycleManager.removeOwnedVolumeStrict(volume.getName()));
    }

    private List<InspectVolumeResponse> listVolumes(Map<String, String> labels) {
        ListVolumesResponse response = lifecycleManager.getDockerClient().listVolumesCmd()
                .withFilter("label", labels.entrySet().stream()
                        .map(label -> label.getKey() + "=" + label.getValue()).toList()).exec();
        // Docker answers no list at all where no volume matches.
        return response == null || response.getVolumes() == null ? List.of() : response.getVolumes();
    }

    private boolean isOwn(String name, Map<String, String> labels, Predicate<String> component) {
        return labels != null && ALIASES.consistent(name, labels)
                && filter.entrySet().stream().allMatch(label -> ALIASES.matches(labels, label.getKey(),
                        label.getValue()))
                && component.test(ALIASES.labelValue(labels, ContainerStorageHelper.COMPONENT_LABEL));
    }
}
