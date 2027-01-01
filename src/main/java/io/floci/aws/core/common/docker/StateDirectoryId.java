package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.command.ListVolumesResponse;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.core.docker.FlociLabels;
import io.floci.core.storage.StorageFactory;
import io.floci.core.storage.StorageSettings;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The ID of this Floci's state directory, which {@link FlociOwnership} puts on what Floci creates in Docker, so that a
 * Floci started on the same directory with another API port finds it again.
 *
 * <p>The ID is a random one, kept in the directory with where its file is: path, device, inode and birth time. A copied
 * or restored directory has its file elsewhere, so it gets an ID of its own and never takes what the original created.
 * So does a directory whose device was renumbered: what its records name is still found by the port, as without an ID,
 * and what they do not name stays until it is removed by hand, see {@link FlociOwnership#keptByAnotherState}. A Floci
 * that keeps its state in memory, or cannot write the file, has none.
 *
 * <p>A service can keep its records in memory beside others that keep theirs in the directory, or the other way round
 * ({@code floci.storage.services.<service>.mode}). Only what a service creates that keeps them in the directory gets
 * the ID. So where a service in memory meets the ID, a record that it does not have can name what carries it: one of a
 * run in which it kept them in the directory.
 *
 * <p>What a Floci created before its port changed still names the old port, on which another Floci may run by now. For
 * each port the directory was used on before, an empty volume says so, and the other Floci leaves what carries this ID
 * alone. A Floci that cannot make these volumes does without its ID.
 *
 * <p>The file also keeps what stands for the port in the names of Docker networks ({@link FlociOwnership#namePort}).
 *
 * <p>A Floci in memory that reads seed files remembers which volumes stood before it made one.
 */
@ApplicationScoped
public class StateDirectoryId {

    static final String FILE = "docker-state-id";

    private static final Logger LOG = Logger.getLogger(StateDirectoryId.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final Set<String> PERSISTENT_MODES =
            Set.of(StorageSettings.PERSISTENT, StorageSettings.HYBRID, StorageSettings.WAL);
    private static final Pattern ID = Pattern.compile("[0-9a-f]{32}");
    private static final Kept BROKEN = new Kept(null, null, null, null);
    /** By {@code floci.storage.persistent-path}; one entry, but for tests that run side by side. */
    private static final Map<String, Run> RUNS = new ConcurrentHashMap<>();

    private final EmulatorConfig config;
    private final StorageFactory storageFactory;
    private final DockerClient dockerClient;

    @Inject
    public StateDirectoryId(EmulatorConfig config, StorageFactory storageFactory, DockerClient dockerClient) {
        this.config = config;
        this.storageFactory = storageFactory;
        this.dockerClient = dockerClient;
    }

    /** Before any bean looks for containers an earlier run left. */
    void onStart(@Observes @Priority(Interceptor.Priority.PLATFORM_BEFORE + 1) StartupEvent ignored) {
        load();
    }

    void load() {
        Predicate<String> stood = standing();
        boolean others = PERSISTENT_MODES.contains(config.storage().mode());
        Map<String, Boolean> own = new HashMap<>();
        ownModes(config).forEach((service, mode) ->
                mode.ifPresent(name -> own.put(service, PERSISTENT_MODES.contains(name))));
        Predicate<String> recorded = service -> own.getOrDefault(service, others);
        RUNS.put(config.storage().persistentPath(), new Run(null, null, dockerClient, stood, recorded));
        if (!others && !own.containsValue(true)) {
            return;
        }
        Path file = storageFactory.file(FILE);
        // Takes the lock on the directory: a second Floci started on it fails here, before it knows the ID.
        storageFactory.register(file, StorageFactory::createInMemory, backend -> { });
        Kept kept;
        try {
            kept = readOrCreate(file);
        } catch (IOException | JacksonException e) {
            LOG.warnv("Could not keep the ID of the state directory in {0}: {1}. After a change of the API port, Floci"
                    + " will not find the containers and volumes it creates now.", file, e.getMessage());
            return;
        }
        try {
            markPortsLeft(kept);
        } catch (RuntimeException e) {
            // A Docker that is not there comes as one of no more specific type.
            LOG.warnv("Could not note in Docker that the state directory was used on another API port before: {0}."
                    + " Floci does not look for the containers and volumes it created then.", e.getMessage());
            // The names stay, so that the next start with the ID finds what this run creates under them.
            RUNS.put(config.storage().persistentPath(),
                    new Run(null, kept.namePort(), dockerClient, stood, recorded));
            return;
        }
        RUNS.put(config.storage().persistentPath(),
                new Run(kept.id(), kept.namePort(), dockerClient, stood, recorded));
    }

    /**
     * The modes, by storage key, of the services that can have one of their own and whose containers or volumes, which
     * have data, another run can take for leftovers.
     */
    static Map<String, Optional<String>> ownModes(EmulatorConfig config) {
        EmulatorConfig.ServiceStorageOverrides services = config.storage().services();
        return Map.of("aps", services.aps().mode(), "ec2", services.ec2().mode(),
                "emrserverless", services.emrserverless().mode(), "redshift", services.redshift().mode());
    }

    /** Whether this run keeps the records of the service that {@code labels} name in the state directory. */
    static boolean keepsRecords(EmulatorConfig config, Map<String, String> labels) {
        Run run = run(config);
        return run == null ? !StorageSettings.MEMORY.equals(config.storage().mode())
                : run.recorded().test(storageKey(labels));
    }

    /** The storage key of the service that {@code labels} name; empty where they name none. */
    private static String storageKey(Map<String, String> labels) {
        String service = labels.getOrDefault(ContainerStorageHelper.SERVICE_LABEL, "");
        // EC2's helpers and NAT gateways, such as ec2-init and vpc-nat.
        if (service.startsWith("ec2-") || service.startsWith("vpc-")) {
            return "ec2";
        }
        return switch (service) {
            case "emr-serverless" -> "emrserverless";
            // A workgroup's container names Redshift as its service, but its records are Redshift Serverless's.
            case "redshift" -> labels.getOrDefault(ContainerStorageHelper.RESOURCE_ID_LABEL, "")
                    .startsWith("serverless_") ? "redshiftserverless" : service;
            default -> service;
        };
    }

    /**
     * Takes the name of a volume that a record from a seed file can be on: one of Floci's that stands now, before any
     * bean makes one, or any where Docker does not answer. None without {@code storage.memory.load-on-start}.
     */
    private Predicate<String> standing() {
        if (!StorageSettings.MEMORY.equals(config.storage().mode()) || !config.storage().memory().loadOnStart()) {
            return name -> false;
        }
        try {
            return volumes(dockerClient, FlociLabels.MANAGED).stream().map(InspectVolumeResponse::getName)
                    .collect(Collectors.toUnmodifiableSet())::contains;
        } catch (RuntimeException e) {
            // A Docker that is not there comes as one of no more specific type.
            LOG.debugv("Could not ask Docker which volumes are there, so this run removes none: {0}", e.getMessage());
            return name -> true;
        }
    }

    /** Whether a record that this run read from a seed file can be on the volume {@code name} ({@link #standing}). */
    static boolean stoodAtStart(EmulatorConfig config, String name) {
        Run run = run(config);
        return run != null && run.stood().test(name);
    }

    /** Leaves a volume for each port the directory was used on before, and none for the port it is used on now. */
    private void markPortsLeft(Kept kept) {
        String owner = ContainerStorageHelper.ownerIdentity(config);
        String namespace = owner.substring(0, owner.lastIndexOf('/') + 1);
        // Under another resource namespace, this Floci uses none of what it created.
        List<String> owners = kept.owners().stream()
                .filter(used -> used.substring(0, used.lastIndexOf('/') + 1).equals(namespace)).toList();
        if (owners.size() < 2) {
            return;
        }
        String state = FlociOwnership.stateValue(config, kept.id());
        Set<String> marked = new HashSet<>();
        for (InspectVolumeResponse volume : volumes(dockerClient, ContainerStorageHelper.STATE_MOVED_LABEL)) {
            marked.add(volume.getLabels().get(ContainerStorageHelper.STATE_MOVED_LABEL));
        }
        for (String used : owners) {
            String moved = moved(state, used);
            String name = ContainerStorageHelper.dockerName(config,
                    "state-moved-" + kept.id() + "-" + used.substring(namespace.length()));
            if (used.equals(owner)) {
                if (marked.contains(moved)) {
                    dockerClient.removeVolumeCmd(name).exec();
                }
            } else if (!marked.contains(moved)) {
                Map<String, String> labels = new LinkedHashMap<>(ContainerStorageHelper.defaultLabels(config));
                labels.put(ContainerStorageHelper.STATE_MOVED_LABEL, moved);
                dockerClient.createVolumeCmd().withName(name).withLabels(labels).exec();
            }
        }
    }

    /**
     * Whether the state directory {@code state} names, another than this Floci's, was used as {@code owner} and is used
     * on another port now. Asks Docker each time, since that Floci can have moved while this one runs.
     */
    static boolean hasMoved(EmulatorConfig config, String state, String owner) {
        Run run = run(config);
        return run != null && !volumes(run.docker(),
                ContainerStorageHelper.STATE_MOVED_LABEL + "=" + moved(state, owner)).isEmpty();
    }

    /** Whether a volume says that a state directory was used as {@code owner} and is used on another port now. */
    private static boolean leftByAnother(DockerClient docker, String owner) {
        return volumes(docker, ContainerStorageHelper.STATE_MOVED_LABEL).stream()
                .map(volume -> volume.getLabels().get(ContainerStorageHelper.STATE_MOVED_LABEL))
                .anyMatch(moved -> moved.substring(moved.indexOf('@') + 1).equals(owner));
    }

    /** Whether this run leaves alone for the first time what the state directory {@code state} names created. */
    static boolean firstLeftAlone(EmulatorConfig config, String state) {
        Run run = run(config);
        return run != null && run.leftAlone().add(state);
    }

    /** What {@link FlociOwnership#namePort} answers: the port itself without a file or with EC2's records in memory. */
    static String namePort(EmulatorConfig config) {
        Run run = run(config);
        return run == null || run.namePort() == null || !run.recorded().test("ec2") ? String.valueOf(config.port())
                : run.namePort();
    }

    private static String moved(String state, String owner) {
        return state + "@" + owner;
    }

    private static List<InspectVolumeResponse> volumes(DockerClient docker, String label) {
        ListVolumesResponse response = docker.listVolumesCmd().withFilter("label", List.of(label)).exec();
        // Docker answers no list at all where no volume matches.
        return response == null || response.getVolumes() == null ? List.of() : response.getVolumes();
    }

    /** The ID of the state directory of the Floci {@code config} configures, empty without one. */
    static Optional<String> of(EmulatorConfig config) {
        Run run = run(config);
        return run == null ? Optional.empty() : Optional.ofNullable(run.id());
    }

    private static Run run(EmulatorConfig config) {
        return RUNS.isEmpty() || config == null || config.storage() == null || config.storage().persistentPath() == null
                ? null : RUNS.get(config.storage().persistentPath());
    }

    private Kept readOrCreate(Path file) throws IOException {
        String owner = ContainerStorageHelper.ownerIdentity(config);
        Optional<Kept> kept = read(file);
        if (kept.isPresent() && kept.get().id() != null && ID.matcher(kept.get().id()).matches()
                && kept.get().owners() != null && kept.get().namePort() != null
                && Place.of(file, file).equals(kept.get().place())) {
            if (kept.get().owners().contains(owner)) {
                return kept.get();
            }
            List<String> owners = new ArrayList<>(kept.get().owners());
            owners.add(owner);
            return write(file, kept.get().id(), owners, kept.get().namePort());
        }
        if (kept.isPresent()) {
            LOG.infov("{0} is not where it was written, as in a copied or restored state directory, so this Floci gets"
                    + " an ID of its own. It knows what earlier runs created by the API port alone.", file);
        }
        String id = UUID.randomUUID().toString().replace("-", "");
        return write(file, id, List.of(owner), newNamePort(id, owner));
    }

    /** The port, with the ID where another Floci moved off that port and still has the names with the port alone. */
    private String newNamePort(String id, String owner) {
        try {
            return leftByAnother(dockerClient, owner) ? config.port() + "-" + id.substring(0, 8)
                    : String.valueOf(config.port());
        } catch (RuntimeException e) {
            // A Docker that is not there comes as one of no more specific type.
            LOG.debugv("Could not ask Docker whether another Floci left port {0}: {1}", config.port(), e.getMessage());
            return String.valueOf(config.port());
        }
    }

    private static Optional<Kept> read(Path file) throws IOException {
        try {
            return Optional.of(Objects.requireNonNullElse(MAPPER.readValue(Files.readAllBytes(file), Kept.class),
                    BROKEN));
        } catch (NoSuchFileException missing) {
            return Optional.empty();
        } catch (JacksonException broken) {
            return Optional.of(BROKEN);
        }
    }

    /** Writes the file under another name first, whose device, inode and birth time a rename keeps. */
    private static Kept write(Path file, String id, List<String> owners, String namePort) throws IOException {
        Path written = file.resolveSibling(FILE + ".tmp");
        Files.deleteIfExists(written);
        Files.createFile(written);
        BasicFileAttributes created = Files.readAttributes(written, BasicFileAttributes.class);
        Kept kept = new Kept(id, Place.of(file, written), owners, namePort);
        Files.write(written, MAPPER.writeValueAsBytes(kept));
        // Where a file system keeps no birth time, Java reports the time of the last change instead.
        Files.setLastModifiedTime(written, created.creationTime());
        Files.move(written, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        return kept;
    }

    /**
     * What this process found at its start: ID and port are null without a file, the ID alone when Docker failed.
     * {@code stood} is what {@link #standing} answered; {@code recorded} takes the storage key of a service that keeps
     * its records in the directory; {@code leftAlone} are the state directories whose containers and volumes it has
     * left alone since.
     */
    private record Run(String id, String namePort, DockerClient docker, Predicate<String> stood,
                       Predicate<String> recorded, Set<String> leftAlone) {

        Run(String id, String namePort, DockerClient docker, Predicate<String> stood, Predicate<String> recorded) {
            this(id, namePort, docker, stood, recorded, ConcurrentHashMap.newKeySet());
        }
    }

    /** What the file holds; {@code owners} are the {@link ContainerStorageHelper#ownerIdentity} of each run so far. */
    @RegisterForReflection
    record Kept(String id, Place place, List<String> owners, String namePort) {
    }

    /** Where a file is, told apart from every copy of it. */
    @RegisterForReflection
    record Place(String path, String file, String created) {

        /** Of {@code written}, which is or becomes {@code file}. */
        static Place of(Path file, Path written) throws IOException {
            BasicFileAttributes attributes = Files.readAttributes(written, BasicFileAttributes.class);
            return new Place(file.toAbsolutePath().getParent().toRealPath().resolve(FILE).toString(),
                    String.valueOf(attributes.fileKey()), attributes.creationTime().toString());
        }
    }
}
