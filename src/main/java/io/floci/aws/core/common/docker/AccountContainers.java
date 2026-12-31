package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.command.ListVolumesResponse;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.core.docker.LabelAliases;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;

/**
 * The containers and volumes this Floci keeps for one account in one service, found by their labels, which an account
 * purge removes. Each removal tries every one it finds, and throws when Docker cannot list them or one stays.
 */
public final class AccountContainers {

    private static final LabelAliases ALIASES = ContainerStorageHelper.CONTAINER_LABEL_ALIASES;

    private final ContainerLifecycleManager lifecycleManager;
    private final EmulatorConfig config;
    private final Map<String, String> filter;

    /** @param service the service label they carry, such as {@code emr-serverless} */
    public AccountContainers(ContainerLifecycleManager lifecycleManager, EmulatorConfig config, String service,
                             String accountId) {
        this.lifecycleManager = lifecycleManager;
        this.config = config;
        this.filter = FlociOwnership.filter(config, Map.of(ContainerStorageHelper.SERVICE_LABEL, service,
                ContainerStorageHelper.ACCOUNT_LABEL, accountId));
    }

    /**
     * Removes the containers whose component label {@code component} takes, which is null for one without it. A Floci in
     * memory keeps those of a state directory ({@link FlociOwnership#seededByState}).
     */
    public void removeContainers(Predicate<String> component) {
        AccountPurgeable.purgeEach(containers(component).stream()
                        .filter(container -> !FlociOwnership.seededByState(config, container.getLabels())).toList(),
                container -> lifecycleManager.removeIfExistsStrict(container.getId(), true));
    }

    /**
     * Removes the volumes whose component label {@code component} takes, which is null for one without it. A Floci in
     * memory keeps those of a state directory ({@link FlociOwnership#seededVolume}).
     */
    public void removeVolumes(Predicate<String> component) {
        AccountPurgeable.purgeEach(volumes(component).stream()
                        .filter(volume -> !FlociOwnership.seededVolume(config, volume.getName(), volume.getLabels()))
                        .toList(),
                volume -> lifecycleManager.removeOwnedVolumeStrict(volume.getName()));
    }

    /**
     * The ids of the resources that have a container, a volume or a network whose component label {@code component}
     * takes, for a service that removes a resource's together.
     */
    public Set<String> resourceIds(Predicate<String> component) {
        Set<String> ids = new TreeSet<>();
        containers(component).forEach(container -> addResourceId(ids, container.getLabels()));
        volumes(component).forEach(volume -> addResourceId(ids, volume.getLabels()));
        FlociOwnership.listWithAliases(config, filter, this::listNetworks, Network::getId, Network::getLabels).stream()
                .filter(network -> isOwn(network.getName(), network.getLabels(), component))
                .forEach(network -> addResourceId(ids, network.getLabels()));
        return ids;
    }

    private static void addResourceId(Set<String> ids, Map<String, String> labels) {
        String id = ALIASES.labelValue(labels, ContainerStorageHelper.RESOURCE_ID_LABEL);
        if (id != null) {
            ids.add(id);
        }
    }

    private List<Container> containers(Predicate<String> component) {
        List<Container> containers = FlociOwnership.listWithAliases(config, filter,
                labels -> lifecycleManager.getDockerClient().listContainersCmd().withShowAll(true)
                        .withLabelFilter(labels).exec(),
                Container::getId, Container::getLabels);
        return containers.stream()
                .filter(container -> isOwn(container.getId(), container.getLabels(), component)).toList();
    }

    private List<InspectVolumeResponse> volumes(Predicate<String> component) {
        return FlociOwnership.listWithAliases(config, filter, this::listVolumes, InspectVolumeResponse::getName,
                        InspectVolumeResponse::getLabels).stream()
                .filter(volume -> isOwn(volume.getName(), volume.getLabels(), component)).toList();
    }

    private List<InspectVolumeResponse> listVolumes(Map<String, String> labels) {
        ListVolumesResponse response = lifecycleManager.getDockerClient().listVolumesCmd()
                .withFilter("label", filters(labels)).exec();
        // Docker answers no list at all where no volume matches.
        return response == null || response.getVolumes() == null ? List.of() : response.getVolumes();
    }

    private List<Network> listNetworks(Map<String, String> labels) {
        return lifecycleManager.getDockerClient().listNetworksCmd().withFilter("label", filters(labels)).exec();
    }

    private static List<String> filters(Map<String, String> labels) {
        return labels.entrySet().stream().map(label -> label.getKey() + "=" + label.getValue()).toList();
    }

    private boolean isOwn(String name, Map<String, String> labels, Predicate<String> component) {
        return labels != null && ALIASES.consistent(name, labels)
                && FlociOwnership.matches(config, labels, filter)
                && component.test(ALIASES.labelValue(labels, ContainerStorageHelper.COMPONENT_LABEL));
    }
}
