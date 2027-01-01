package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.command.ListVolumesResponse;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.core.docker.LabelAliases;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Which containers, volumes and networks are this Floci's. Their owner label names its resource namespace and API port
 * ({@link ContainerStorageHelper#ownerIdentity}), or their state label names its state directory
 * ({@link StateDirectoryId}), which stays the same when the port changes between runs. What another Floci created on
 * this one's port before it moved to another is not this Floci's. Without a state directory the owner label alone
 * decides.
 */
public final class FlociOwnership {

    private static final Logger LOG = Logger.getLogger(FlociOwnership.class);
    private static final LabelAliases ALIASES = ContainerStorageHelper.CONTAINER_LABEL_ALIASES;

    private FlociOwnership() {
    }

    /** {@link #labels(EmulatorConfig, Map)} for what names no service, or one without a storage mode of its own. */
    public static Map<String, String> labels(EmulatorConfig config) {
        return labels(config, Map.of());
    }

    /**
     * The labels that make what carries them, beside {@code labels}, this Floci's. They name the state directory only
     * when the service in {@code labels} keeps its records there: no later run has a record of what another one makes.
     */
    public static Map<String, String> labels(EmulatorConfig config, Map<String, String> labels) {
        Map<String, String> own = new LinkedHashMap<>();
        own.put(ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config));
        state(config).filter(state -> StateDirectoryId.keepsRecords(config, labels))
                .ifPresent(state -> own.put(ContainerStorageHelper.STATE_LABEL, state));
        return own;
    }

    /** The state label's value: the resource namespace, if any, and the ID of the state directory. */
    static Optional<String> state(EmulatorConfig config) {
        return StateDirectoryId.of(config).map(id -> stateValue(config, id));
    }

    static String stateValue(EmulatorConfig config, String id) {
        String namespace = ContainerStorageHelper.resourceNamespace(config);
        return namespace.isEmpty() ? id : namespace + "/" + id;
    }

    /**
     * What stands for the API port in the names of this Floci's Docker networks and routers, so that two Flocis on one
     * Docker have names of their own: the port the state directory was first used on, since the names must stay when
     * the port changes.
     */
    public static String namePort(EmulatorConfig config) {
        return StateDirectoryId.namePort(config);
    }

    /** Whether {@code labels} say this Floci made what carries them. */
    public static boolean owns(EmulatorConfig config, Map<String, String> labels) {
        return owns(config, ALIASES, labels);
    }

    /** As {@link #owns(EmulatorConfig, Map)}, with the legacy spellings of {@code aliases}. */
    public static boolean owns(EmulatorConfig config, LabelAliases aliases, Map<String, String> labels) {
        String owner = ContainerStorageHelper.ownerIdentity(config);
        return sameState(config, labels)
                || aliases.matches(labels, ContainerStorageHelper.OWNER_LABEL, owner) && !movedAway(config, labels);
    }

    /** Whether {@code labels}, which name this Floci's port, are another Floci's that is on another port by now. */
    private static boolean movedAway(EmulatorConfig config, Map<String, String> labels) {
        String state = labels == null ? null : labels.get(ContainerStorageHelper.STATE_LABEL);
        return state != null && !sameState(config, labels)
                && StateDirectoryId.hasMoved(config, state, ContainerStorageHelper.ownerIdentity(config));
    }

    /** Whether this Floci has a state directory of its own, which no other Floci uses while it runs. */
    public static boolean hasState(EmulatorConfig config) {
        return state(config).isPresent();
    }

    /** Whether {@code labels} name this Floci's state directory. */
    public static boolean sameState(EmulatorConfig config, Map<String, String> labels) {
        return labels != null && state(config)
                .filter(state -> state.equals(labels.get(ContainerStorageHelper.STATE_LABEL))).isPresent();
    }

    /**
     * Whether what carries {@code labels}, which a record of this Floci names, has the data of a state directory
     * although this Floci keeps the record in memory: the record came from that directory's files at the start
     * ({@code storage.memory.load-on-start}). It goes for this run alone, so what it names stays: a Floci started on
     * the directory again has the record, and uses it. What this run creates for a record in memory names no state
     * directory.
     */
    public static boolean seededByState(EmulatorConfig config, Map<String, String> labels) {
        return labels != null && labels.get(ContainerStorageHelper.STATE_LABEL) != null
                && !StateDirectoryId.keepsRecords(config, labels);
    }

    /**
     * As {@link #seededByState} for the volume {@code name}. One that an earlier version of Floci created names no
     * state directory either, so any volume of this Floci's that stood before a run that reads seed files made one
     * counts as theirs.
     */
    public static boolean seededVolume(EmulatorConfig config, String name, Map<String, String> labels) {
        return seededByState(config, labels) || StateDirectoryId.stoodAtStart(config, name)
                && (ContainerStorageHelper.volumeCreatedByThisFloci(config, labels)
                        || ContainerStorageHelper.legacy15Volume(config, name, labels))
                && !StateDirectoryId.keepsRecords(config, labels);
    }

    /**
     * Whether what carries {@code labels}, which no record of this Floci names, was created on another state directory:
     * a Floci started on that one again has the record. So what removes leftovers because no record names them leaves
     * it alone, though {@link #owns} goes by the port: a container can be an instance with its root disk, a volume the
     * data of a cluster. The same goes for what names this Floci's own directory while the records of its service are
     * in memory. The log says so once for each state directory.
     */
    public static boolean keptByAnotherState(EmulatorConfig config, Map<String, String> labels) {
        if (!ofAnotherState(config, labels)) {
            return false;
        }
        String state = labels.get(ContainerStorageHelper.STATE_LABEL);
        if (StateDirectoryId.firstLeftAlone(config, state)) {
            boolean own = sameState(config, labels);
            LOG.warnv("Floci leaves alone the containers, volumes, networks and images of the state directory whose {0}"
                    + " file has the ID {1}: {4}. To see them, give docker ps -a, docker volume ls, docker network ls"
                    + " and docker images the option --filter label={2}={3}. Remove them yourself if {5}.",
                    StateDirectoryId.FILE, state.substring(state.lastIndexOf('/') + 1),
                    ContainerStorageHelper.STATE_LABEL, state,
                    own ? "it is this Floci's own, but this run has the records of their service in memory, and one"
                            + " that has them in the directory uses them again"
                            : "they are of this API port, but no record of this Floci names them, and a Floci started"
                            + " on that directory uses them again",
                    own ? "you need none of them" : "that directory is gone");
        }
        return true;
    }

    /**
     * Whether {@code labels} name another state directory than this Floci's, or this one before it was moved, copied or
     * restored: this Floci's records can still name what carries them. This one counts as another for a service that
     * keeps its records in memory, which creates nothing that names it.
     */
    public static boolean ofAnotherState(EmulatorConfig config, Map<String, String> labels) {
        return labels != null && labels.get(ContainerStorageHelper.STATE_LABEL) != null
                && !(sameState(config, labels) && StateDirectoryId.keepsRecords(config, labels));
    }

    /**
     * Goes on from why Floci refuses a name that a state directory keeps, with the {@code commands} that free it. What
     * names no directory is a {@link #seededVolume}.
     */
    public static String usedAgain(Map<String, String> labels, String commands) {
        String state = labels.get(ContainerStorageHelper.STATE_LABEL);
        return ". A Floci started on the state directory " + (state == null ? "this one read its records from can use"
                : "with the ID " + state.substring(state.lastIndexOf('/') + 1) + " uses")
                + " it again, so remove it (" + commands + ") only if that directory is gone. Set"
                + " floci.docker.resource-namespace so this Floci uses its own names";
    }

    /**
     * {@code labels} and those of this Floci, as {@link #list} and {@link #matches} take them: what names its state
     * directory is its own, whichever service it is of.
     */
    public static Map<String, String> filter(EmulatorConfig config, Map<String, String> labels) {
        Map<String, String> filter = new LinkedHashMap<>(labels);
        filter.putAll(labels(config));
        state(config).ifPresent(state -> filter.put(ContainerStorageHelper.STATE_LABEL, state));
        return filter;
    }

    /**
     * What {@code list} finds for {@code filter} that is this Floci's, once each. A filter with the owner and the state
     * label is listed once with the one and once with the other, since what carries either is this Floci's.
     */
    public static <T> List<T> list(EmulatorConfig config, Map<String, String> filter,
                                   Function<Map<String, String>, List<T>> list, Function<T, String> id,
                                   Function<T, Map<String, String>> labels) {
        List<T> found = new ArrayList<>();
        for (Map<String, String> either : eitherLabel(filter)) {
            // What the listing before this one found.
            Set<String> known = found.stream().map(id).collect(Collectors.toSet());
            for (T item : list.apply(either)) {
                if (!known.contains(id.apply(item)) && !movedAway(config, labels.apply(item))) {
                    found.add(item);
                }
            }
        }
        return found;
    }

    /** As {@link #list}, with the legacy spelling of each label too. */
    public static <T> List<T> listWithAliases(EmulatorConfig config, Map<String, String> filter,
                                              Function<Map<String, String>, List<T>> list, Function<T, String> id,
                                              Function<T, Map<String, String>> labels) {
        return list(config, filter, either -> ALIASES.listByLabels(either, list, id), id, labels);
    }

    /** This Floci's containers that carry {@code labels}, running or not. */
    public static List<Container> listContainers(EmulatorConfig config, DockerClient docker,
                                                 Map<String, String> labels) {
        return list(config, filter(config, labels),
                filter -> docker.listContainersCmd().withShowAll(true).withLabelFilter(filter).exec(), Container::getId,
                Container::getLabels);
    }

    /** This Floci's networks that carry {@code labels}. */
    public static List<Network> listNetworks(EmulatorConfig config, DockerClient docker, Map<String, String> labels) {
        return list(config, filter(config, labels),
                filter -> docker.listNetworksCmd().withFilter("label", labelFilters(filter)).exec(), Network::getId,
                Network::getLabels);
    }

    /** This Floci's volumes that carry {@code labels}. */
    public static List<InspectVolumeResponse> listVolumes(EmulatorConfig config, DockerClient docker,
                                                          Map<String, String> labels) {
        return list(config, filter(config, labels), filter -> {
            ListVolumesResponse response = docker.listVolumesCmd().withFilter("label", labelFilters(filter)).exec();
            // Docker answers no list at all where no volume matches.
            return response == null || response.getVolumes() == null ? List.of() : response.getVolumes();
        }, InspectVolumeResponse::getName, InspectVolumeResponse::getLabels);
    }

    private static List<String> labelFilters(Map<String, String> labels) {
        return labels.entrySet().stream().map(label -> label.getKey() + "=" + label.getValue()).toList();
    }

    /**
     * Whether {@code labels} are this Floci's and what {@code filter} asks for, in either spelling: of owner and state,
     * one is enough.
     */
    public static boolean matches(EmulatorConfig config, Map<String, String> labels, Map<String, String> filter) {
        return eitherLabel(filter).stream().anyMatch(either -> either.entrySet().stream()
                .allMatch(label -> ALIASES.matches(labels, label.getKey(), label.getValue())))
                && !movedAway(config, labels);
    }

    private static List<Map<String, String>> eitherLabel(Map<String, String> filter) {
        if (!filter.containsKey(ContainerStorageHelper.STATE_LABEL)) {
            return List.of(filter);
        }
        Map<String, String> byOwner = new LinkedHashMap<>(filter);
        byOwner.remove(ContainerStorageHelper.STATE_LABEL);
        Map<String, String> byState = new LinkedHashMap<>(filter);
        byState.remove(ContainerStorageHelper.OWNER_LABEL);
        return List.of(byOwner, byState);
    }
}
