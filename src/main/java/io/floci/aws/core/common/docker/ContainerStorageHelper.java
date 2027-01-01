package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.model.HostConfig;
import io.floci.aws.config.EmulatorConfig;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.FlociLabels;
import io.floci.core.docker.LabelAliases;
import org.jboss.logging.Logger;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Central helper for child-container volume management across RDS, OpenSearch, MSK, and ECR.
 *
 * <p>Two modes:
 * <ul>
 *   <li>Named-volume (default) — Floci manages per-resource Docker named volumes labelled
 *       {@code floci=true}. Active when {@code FLOCI_STORAGE_HOST_PERSISTENT_PATH} is not set.</li>
 *   <li>Host-path (legacy) — active when {@code FLOCI_STORAGE_HOST_PERSISTENT_PATH} is set;
 *       callers fall through to their existing bind-mount logic.</li>
 * </ul>
 *
 * <p>Shared code: other Floci emulators have their own copy. Replace this one when floci-core has it, see
 * <a href="https://github.com/floci-io/floci-core/issues/48">floci-core#48</a>.
 */
public final class ContainerStorageHelper {

    private static final Logger LOG = Logger.getLogger(ContainerStorageHelper.class);

    static final String CLOUD = "aws";

    /**
     * The base name this emulator owns, without a trailing separator. Each Floci emulator takes
     * its own cloud token so several can share one Docker daemon without colliding on names or
     * on {@code docker volume prune} filters.
     */
    public static final String NAME_PREFIX = FlociLabels.emulatorName(CLOUD);

    /** {@link #NAME_PREFIX} with its separator, the literal prefix of every name produced here. */
    static final String CONTAINER_PREFIX = NAME_PREFIX + "-";

    public static final String SERVICE_LABEL = FlociLabels.SERVICE;
    /** What every label of Floci's own begins with, {@code io.floci.}. */
    private static final String LABEL_NAMESPACE = SERVICE_LABEL.substring(0, SERVICE_LABEL.lastIndexOf('.') + 1);
    public static final String RESOURCE_ID_LABEL = FlociLabels.RESOURCE_ID;
    public static final String ACCOUNT_LABEL = FlociLabels.key("account");
    public static final String REGION_LABEL = FlociLabels.REGION;
    /** The label carrying {@link #ownerIdentity(EmulatorConfig)}. */
    public static final String OWNER_LABEL = FlociLabels.OWNER;
    /** The label beside {@link #OWNER_LABEL} that names the state directory; see {@link FlociOwnership}. */
    public static final String STATE_LABEL = FlociLabels.key("state");
    /** On a volume that says a state directory is no longer used on a port; see {@link StateDirectoryId}. */
    static final String STATE_MOVED_LABEL = FlociLabels.key("state-moved");
    /** Names a Floci-internal part that backs no single emulated resource on its own. */
    public static final String COMPONENT_LABEL = FlociLabels.key("component");
    /** The Floci process run that created an ECS container. */
    public static final String ECS_RUN_LABEL = FlociLabels.key("ecs.run");
    /** The EC2 instance an ECS task's container is placed on. */
    public static final String ECS_INSTANCE_LABEL = FlociLabels.key("ecs.instance");
    /** Marks the proxy holding the ECS container-credentials address on a network. */
    public static final String ECS_CREDENTIALS_PROXY_LABEL = FlociLabels.key("ecs.credentials-proxy");
    /** Marks the helper that owns a protected workload's network namespace and firewall. */
    public static final String SECURITY_GROUP_HELPER_LABEL = FlociLabels.key("security-group.helper");
    /** Marks a workload running inside a security-group helper's network namespace. */
    public static final String SECURITY_GROUP_WORKLOAD_LABEL = FlociLabels.key("security-group.workload");

    /**
     * The labels Floci wrote on containers before it took the {@code io.floci.*} namespace, each
     * mapped from the key that replaced it. The legacy key is still written next to its new key
     * with the same value, because containers outlive the process that labelled them and users
     * may filter on the old key. This table is the only place a legacy container key is spelled.
     */
    public static final LabelAliases CONTAINER_LABEL_ALIASES = new LabelAliases(
            Map.of(OWNER_LABEL, "floci_owner_port",
                    ECS_RUN_LABEL, "floci.ecs-run",
                    ECS_CREDENTIALS_PROXY_LABEL, "floci.ecs-task-role-credentials-proxy",
                    SECURITY_GROUP_HELPER_LABEL, "floci.security-group-helper",
                    SECURITY_GROUP_WORKLOAD_LABEL, "floci.security-group-workload",
                    COMPONENT_LABEL, "floci.component"),
            List.of());

    /**
     * {@link #CONTAINER_LABEL_ALIASES} for the Docker networks backing VPCs. The same new key can
     * have a different legacy key here: a network's owner was {@code floci_vpc_owner_port}.
     */
    public static final LabelAliases NETWORK_LABEL_ALIASES = new LabelAliases(
            Map.of(OWNER_LABEL, "floci_vpc_owner_port",
                    RESOURCE_ID_LABEL, "floci_vpc_id",
                    REGION_LABEL, "floci_vpc_region"),
            List.of(new LabelAliases.Composite(
                    Map.of(SERVICE_LABEL, "ec2", COMPONENT_LABEL, "vpc-network"), "floci_component", "ec2-vpc")));

    /**
     * The prefix this emulator used before it took the shared {@code floci-<cloud>-} convention.
     *
     * <p>Frozen forever. It exists only so resources created by earlier versions, above all
     * data-bearing Docker volumes, keep resolving to the names their data actually lives under.
     * Never change it, and never use it to name a newly created resource.
     */
    static final String LEGACY_PREFIX = "floci-";

    /** The services whose containers keep their data under the persistent path when that is a host directory. */
    static final Set<String> HOST_PATH_SERVICES = Set.of("amazonmq", "amplifygen3", "aps", "docdb", "dsql", "ec2",
            "memorydb", "msk", "neptune", "opensearch", "rds", "timestream-influxdb");

    private ContainerStorageHelper() {}

    /**
     * Canonical container/volume name for a resource. Uses {@code volumeId} when set;
     * falls back to {@code fallbackId} (the resource name) for resources created before
     * this change.
     */
    public static String resourceName(String service, String volumeId, String fallbackId) {
        return resourceName(null, service, volumeId, fallbackId);
    }

    public static String resourceName(EmulatorConfig config, String service, String volumeId, String fallbackId) {
        return dockerName(config, service + "-" + (volumeId != null ? volumeId : fallbackId));
    }

    /** Scopes name-based resources without changing the identity of an existing data volume. */
    public static String resourceName(EmulatorConfig config, String service, String volumeId, String fallbackId,
                                      String accountId, String region) {
        return resourceName(config, service, volumeId,
                sanitizeNamePart(accountId) + "-" + sanitizeNamePart(region) + "-" + fallbackId);
    }

    /**
     * Prefixes {@code baseName} with {@code floci-aws-} and the configured resource namespace,
     * which lands after the cloud token: {@code floci-aws-<namespace>-<base>}.
     *
     * <p>A name that already carries a prefix, current or legacy, is normalised rather than
     * prefixed a second time. That is what lets a container be named after the legacy volume it
     * mounts: pre-migration volumes keep their old name forever, while their containers, which
     * are disposable, always take the current one.
     */
    public static String dockerName(EmulatorConfig config, String baseName) {
        return applyPrefix(CONTAINER_PREFIX, config, baseName);
    }

    /**
     * {@link #resourceName(EmulatorConfig, String, String, String)} as it behaved before the
     * {@code floci-aws-} migration. Only for resolving resources an earlier version created;
     * never for naming a new one.
     */
    public static String legacyResourceName(
            EmulatorConfig config, String service, String volumeId, String fallbackId) {
        return legacyDockerName(config, service + "-" + (volumeId != null ? volumeId : fallbackId));
    }

    /**
     * {@link #dockerName(EmulatorConfig, String)} as it behaved before the {@code floci-aws-}
     * migration. Only for resolving resources an earlier version created; never for naming a
     * new one.
     */
    public static String legacyDockerName(EmulatorConfig config, String baseName) {
        return applyPrefix(LEGACY_PREFIX, config, baseName);
    }

    private static String applyPrefix(String prefix, EmulatorConfig config, String baseName) {
        String base = stripPrefix(baseName);
        String namespace = resourceNamespace(config);
        if (namespace.isBlank() || base.startsWith(namespace + "-")) {
            return prefix + base;
        }
        return prefix + namespace + "-" + base;
    }

    /** Removes whichever prefix {@code baseName} carries, so prefixing is idempotent. */
    private static String stripPrefix(String baseName) {
        if (baseName.startsWith(CONTAINER_PREFIX)) {
            return baseName.substring(CONTAINER_PREFIX.length());
        }
        if (baseName.startsWith(LEGACY_PREFIX)) {
            return baseName.substring(LEGACY_PREFIX.length());
        }
        return baseName;
    }

    /**
     * Like {@link #dockerName} but with a caller-supplied base prefix in place of the default
     * {@code floci}: {@code <prefix>-<rest>}, or {@code <prefix>-<namespace>-<rest>} when a
     * resource namespace is configured.
     */
    public static String prefixedDockerName(EmulatorConfig config, String prefix, String rest) {
        String namespace = resourceNamespace(config);
        if (namespace.isBlank()) {
            return prefix + "-" + rest;
        }
        return prefix + "-" + namespace + "-" + rest;
    }

    /**
     * Label keys reserved for the emulator itself. {@code floci} and {@code floci_emulator}
     * drive container/volume discovery and pruning (e.g.
     * {@code docker volume prune --filter label=floci=true}); {@code floci_namespace} scopes
     * resources when multiple Floci processes share one daemon. Extra labels using these keys
     * are ignored so user configuration can never break cleanup. Every key in
     * {@link #CONTAINER_LABEL_ALIASES} and {@link #NETWORK_LABEL_ALIASES}, new and legacy, is
     * reserved too, so a user label can never fake an owner or identity a cleanup path trusts.
     */
    private static final Set<String> RESERVED_LABEL_KEYS = reservedLabelKeys();

    private static Set<String> reservedLabelKeys() {
        Set<String> keys = new LinkedHashSet<>(FlociLabels.reservedKeys());
        keys.addAll(CONTAINER_LABEL_ALIASES.keys());
        keys.addAll(NETWORK_LABEL_ALIASES.keys());
        keys.add(WorkloadVpcLabel.KEY);
        keys.add(STATE_LABEL);
        keys.add(STATE_MOVED_LABEL);
        return Set.copyOf(keys);
    }

    /**
     * The labels a workload chose for its container, such as an ECS task definition's {@code dockerLabels}, without those
     * in the namespace that is Floci's own: Floci reads some of them back, so no workload sets one.
     */
    public static Map<String, String> workloadLabels(Map<String, String> labels) {
        Map<String, String> chosen = new LinkedHashMap<>(labels);
        chosen.keySet().removeIf(key -> key.startsWith(LABEL_NAMESPACE));
        return chosen;
    }

    /** Whether {@code labels} carries any key Floci reserves for itself, its legacy aliases included. */
    public static boolean hasReservedLabel(Map<String, String> labels) {
        return labels != null && labels.keySet().stream().anyMatch(RESERVED_LABEL_KEYS::contains);
    }

    /**
     * Labels applied to every emulator-created container and volume:
     * {@code floci=true} (umbrella across all Floci emulators),
     * {@code floci_emulator=floci-aws} (per-emulator discriminator), and
     * {@code floci_namespace} when a resource namespace is configured.
     * User-configured {@code floci.docker.extra-labels} entries are included first;
     * reserved keys always win on conflict.
     */
    public static Map<String, String> defaultLabels(EmulatorConfig config) {
        Map<String, String> labels = new LinkedHashMap<>();
        if (config != null && config.docker() != null && config.docker().extraLabels() != null) {
            for (EmulatorConfig.DockerConfig.LabelEntry entry : config.docker().extraLabels()) {
                String key = entry.key() == null ? "" : entry.key().trim();
                if (key.isEmpty() || RESERVED_LABEL_KEYS.contains(key)) {
                    LOG.warnv("Ignoring extra Docker label with {0} key: \"{1}\"",
                            key.isEmpty() ? "blank" : "reserved", key);
                    continue;
                }
                labels.put(key, entry.value() == null ? "" : entry.value());
            }
        }
        labels.putAll(FlociLabels.defaultLabels(CLOUD, resourceNamespace(config)));
        return labels;
    }

    /**
     * Labels tying a container to the specific AWS resource it emulates: {@code io.floci}
     * (cloud provider, for multi-cloud discovery), {@code io.floci.service},
     * {@code io.floci.resource-id}, {@code io.floci.account}, and {@code io.floci.region}.
     * Merged into a spec's own labels (never into {@link #defaultLabels}), so callers pass
     * this to {@link ContainerBuilder.Builder#withLabels}. A blank or null value omits that
     * key entirely, e.g. ECR's shared registry container has no per-resource id.
     */
    public static Map<String, String> resourceIdentityLabels(
            String service, String resourceId, String accountId, String region) {
        Map<String, String> scope = new LinkedHashMap<>();
        scope.put(ACCOUNT_LABEL, accountId);
        scope.put(REGION_LABEL, region);
        return FlociLabels.identityLabels(CLOUD, service, resourceId, scope);
    }

    /**
     * {@link #resourceIdentityLabels} plus {@link FlociOwnership#labels}, for a container whose stale copy is later
     * removed only when its labels show this Floci created it.
     */
    public static Map<String, String> ownedIdentityLabels(EmulatorConfig config,
            String service, String resourceId, String accountId, String region) {
        Map<String, String> labels = new LinkedHashMap<>(resourceIdentityLabels(service, resourceId, accountId, region));
        labels.putAll(FlociOwnership.labels(config, labels));
        return labels;
    }

    /**
     * Fails, before anything is removed or created, when an optional container limit is set but not positive.
     * {@code propertyPrefix} names the keys, as {@code floci.services.<service>}.
     */
    public static void requirePositiveLimits(String propertyPrefix, Optional<Integer> memoryMb,
                                             Optional<Integer> cpuUnits) {
        if (memoryMb.isPresent() && memoryMb.get() <= 0) {
            throw new IllegalArgumentException(propertyPrefix + ".container-memory-mb must be positive");
        }
        if (cpuUnits.isPresent() && cpuUnits.get() <= 0) {
            throw new IllegalArgumentException(propertyPrefix + ".container-cpu-units must be positive");
        }
    }

    /** Applies the optional container limits; an unset one keeps the daemon's default. */
    public static void applyLimits(ContainerBuilder.Builder builder, Optional<Integer> memoryMb,
                                   Optional<Integer> cpuUnits) {
        memoryMb.ifPresent(builder::withMemoryMb);
        cpuUnits.ifPresent(builder::withCpuUnits);
    }

    /** {@link LabelAliases#labelValue} for a container's labels. */
    public static String labelValue(Map<String, String> labels, String key) {
        return CONTAINER_LABEL_ALIASES.labelValue(labels, key);
    }

    /**
     * Gives {@code hostConfig} the memory limit {@code floci.docker.service-memory-mb} sets for the service
     * {@code labels} name, or leaves it unlimited when it sets none.
     */
    public static void applyServiceMemory(EmulatorConfig config, Map<String, String> labels, HostConfig hostConfig) {
        Map<String, Integer> limits = config == null || config.docker() == null || labels == null
                ? null : config.docker().serviceMemoryMb();
        String service = limits == null ? null : labelValue(labels, SERVICE_LABEL);
        if (service == null || !limits.containsKey(service)) {
            return;
        }
        int limitMb = limits.get(service);
        if (limitMb <= 0) {
            throw new IllegalArgumentException("floci.docker.service-memory-mb." + service
                    + " must be a positive number of MiB, not " + limitMb);
        }
        hostConfig.withMemory(limitMb * 1024L * 1024L);
    }

    /**
     * Identity of the Floci deployment that owns a container, stamped as {@link #OWNER_LABEL} so a
     * startup sweep collects only its own leftovers. The API port alone collides when two
     * independently namespaced Flocis share a Docker daemon on the same internal port, so the
     * resource namespace goes in front of it; an unnamespaced Floci keeps the bare port.
     */
    public static String ownerIdentity(EmulatorConfig config) {
        String namespace = config.docker() == null || config.docker().resourceNamespace() == null
                ? "" : config.docker().resourceNamespace().orElse("");
        return namespace.isBlank() ? String.valueOf(config.port()) : namespace + "/" + config.port();
    }

    /** Where a container of {@code service}, one of {@link #HOST_PATH_SERVICES}, keeps the resource's data. */
    public static Path hostResourcePath(EmulatorConfig config, String service, String resourceId) {
        return serviceDirectory(config, config.storage().hostPersistentPath(), service).resolve(resourceId);
    }

    /** The directories of {@link #hostResourcePath}, by service, as this process sees them. */
    public static Stream<Path> serviceDirectories(EmulatorConfig config) {
        return HOST_PATH_SERVICES.stream()
                .map(service -> serviceDirectory(config, config.storage().persistentPath(), service));
    }

    private static Path serviceDirectory(EmulatorConfig config, String base, String service) {
        // A blank namespace adds nothing to the path.
        return Path.of(base, resourceNamespace(config), service);
    }

    /**
     * The configured resource namespace, sanitized for use inside Docker names and paths;
     * empty when no namespace is configured or {@code config} carries no Docker config.
     */
    public static String resourceNamespace(EmulatorConfig config) {
        if (config == null || config.docker() == null || config.docker().resourceNamespace() == null) {
            return "";
        }
        return sanitizeNamePart(config.docker().resourceNamespace().orElse(""));
    }

    private static String sanitizeNamePart(String value) {
        String cleaned = value.trim().replaceAll("[^A-Za-z0-9_.-]+", "-");
        while (cleaned.startsWith("-")) {
            cleaned = cleaned.substring(1);
        }
        while (cleaned.endsWith("-")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        if (cleaned.equals(".") || cleaned.equals("..")) {
            return "";
        }
        return cleaned;
    }

    /**
     * Returns {@code true} when named-volume mode is active.
     * Returns {@code false} only when {@code FLOCI_STORAGE_HOST_PERSISTENT_PATH} is set to
     * an absolute path, indicating the caller should use a host bind-mount instead.
     * Volume names and relative paths are not supported in {@code host-persistent-path} —
     * they are treated as named-volume mode.
     */
    public static boolean isNamedVolumeMode(EmulatorConfig config) {
        String path = config.storage().hostPersistentPath();
        if (path == null || path.isBlank()) {
            return true;
        }
        return !Paths.get(path).isAbsolute() && !path.startsWith("/");
    }

    /**
     * Removes a stale container by name, including one an earlier version left under the legacy
     * prefix.
     *
     * <p>A container surviving from before the {@code floci-aws-} migration still holds its data
     * volume's lock, so a start that only cleared the current name would fail to acquire it. Both
     * names are cleared, and neither being present is fine.
     */
    public static void removeStaleContainer(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String containerName) {
        lifecycleManager.removeIfExists(containerName);
        String legacyName = legacyDockerName(config, containerName);
        if (!legacyName.equals(containerName)) {
            lifecycleManager.removeIfExists(legacyName);
        }
    }

    /**
     * Confirms both stale container names are removed before their owner starts a replacement.
     *
     * <p>A name is removed only from a container Floci created, by its inspected immutable ID.
     * With a resource namespace, the container must carry that namespace. Without one, it must
     * carry Floci's {@link #SERVICE_LABEL}; under the current name it must also carry
     * {@link #OWNER_LABEL} equal to {@link #ownerIdentity(EmulatorConfig)}, and under the legacy
     * name no other owner. Anything else holding either name, such as a user's container, another
     * Floci's or an unlabelled legacy one, fails the start and is kept.
     */
    public static void removeStaleContainerStrict(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String containerName,
            boolean removeAnonymousVolumes) {
        removeStaleNameStrict(config, lifecycleManager, containerName, true, removeAnonymousVolumes);
        String legacyName = legacyDockerName(config, containerName);
        if (!legacyName.equals(containerName)) {
            removeStaleNameStrict(config, lifecycleManager, legacyName, false, removeAnonymousVolumes);
        }
    }

    /**
     * As {@link #removeStaleContainerStrict} for a container that has no data to lose, with its anonymous volumes: one
     * from before owner labels, which names no Floci, goes under the current name too, as it does under the legacy one.
     */
    public static void removeStaleDatalessContainerStrict(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String containerName) {
        Stream.of(containerName, legacyDockerName(config, containerName)).distinct()
                .forEach(name -> removeStaleNameStrict(config, lifecycleManager, name, false, true));
    }

    /**
     * {@link #removeStaleContainerStrict} for one exact name that has no legacy spelling, such as a capacity backup:
     * the current-name rule applies, and nothing is removed for its name alone.
     */
    public static void removeStaleExactNameStrict(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String name,
            boolean removeAnonymousVolumes) {
        removeStaleNameStrict(config, lifecycleManager, name, true, removeAnonymousVolumes);
    }

    /**
     * {@link #removeStaleExactNameStrict} for an engine whose data is in its container alone, before something new
     * starts under the name: a container that {@link FlociOwnership#keptByAnotherState another state directory} keeps
     * fails the start too. Its anonymous volumes go with one that is removed.
     */
    public static void removeStaleDataContainerStrict(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String name) {
        lifecycleManager.removeIfFlociCreatedExistsStrict(name, true,
                createdUnderExactName(config).and(labels -> !FlociOwnership.keptByAnotherState(config, labels)));
    }

    /**
     * {@link #removeStaleExactNameStrict} for an engine that must flush its data on a clean stop: the container
     * Floci created under the name is stopped, waiting {@code stopTimeoutSeconds}, then removed by its ID, with its
     * anonymous volumes when {@code removeAnonymousVolumes}.
     */
    public static void stopAndRemoveStaleExactNameStrict(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String name,
            int stopTimeoutSeconds,
            boolean removeAnonymousVolumes) {
        lifecycleManager.stopAndRemoveIfFlociCreatedExistsStrict(name, stopTimeoutSeconds, removeAnonymousVolumes,
                createdUnderExactName(config));
    }

    /**
     * The ID of the container this Floci created under an exact name, by the rule of
     * {@link #removeStaleExactNameStrict}; empty when nothing holds the name. A name held by anything else fails.
     */
    public static Optional<String> staleExactNameContainerId(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String name) {
        return lifecycleManager.flociCreatedContainerId(name, createdUnderExactName(config));
    }

    /**
     * As {@link #staleExactNameContainerId(EmulatorConfig, ContainerLifecycleManager, String)}, by the rule of
     * {@link #ownExactNameContainerId(EmulatorConfig, ContainerLifecycleManager, String, String)}.
     */
    public static Optional<String> staleExactNameContainerId(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String name,
            String service) {
        return lifecycleManager.flociCreatedContainerId(name, recordedUnderExactName(config, service));
    }

    /**
     * The ID of a container under an exact name that this Floci may adopt: it carries Floci's {@code service}
     * label, no other deployment's owner (one from before owner labels carries none), and this resource
     * namespace when one is set. One from before service labels, such as a Redshift cluster's of Floci 2.2.0 to 2.5.0,
     * carries neither label, but every default label of this Floci. Empty when nothing holds the name; a name held by
     * anything else fails, so an adopter never starts, execs into or removes a container Floci did not create.
     */
    public static Optional<String> adoptableContainerId(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String name,
            String service) {
        return lifecycleManager.flociCreatedContainerId(name, labels -> isAdoptable(config, labels, service));
    }

    /** Whether this Floci may adopt a container with these labels, by the rule of {@link #adoptableContainerId}. */
    public static boolean isAdoptable(EmulatorConfig config, Map<String, String> labels, String service) {
        if (labels != null && labels.get(SERVICE_LABEL) == null && labelValue(labels, OWNER_LABEL) == null) {
            return isOwnOrUnowned(config, labels) && !namesAnotherFloci(config, labels);
        }
        String namespace = resourceNamespace(config);
        return labels != null && service.equals(labels.get(SERVICE_LABEL))
                && (labelValue(labels, OWNER_LABEL) == null
                || FlociOwnership.owns(config, labels))
                && (namespace.isBlank() || namespace.equals(labels.get(FlociLabels.RESOURCE_NAMESPACE)));
    }

    /**
     * Whether {@code labels} say that another Floci made what carries them, by its owner or its resource namespace.
     * An earlier version's name no owner, or are missing altogether, and say no such thing.
     */
    public static boolean namesAnotherFloci(EmulatorConfig config, Map<String, String> labels) {
        if (labels == null) {
            return false;
        }
        String namespace = labels.get(FlociLabels.RESOURCE_NAMESPACE);
        return labelValue(labels, OWNER_LABEL) != null && !FlociOwnership.owns(config, labels)
                || namespace != null && !namespace.equals(resourceNamespace(config));
    }

    /**
     * The ID of the container a stored record names, for its removal, while it is there. The record tells whose a
     * container from before owner labels is, so the rule of {@link #isAdoptable} applies. One that carries another
     * deployment's owner is logged and left alone, as records can be copied to a second Floci. Empty when the record
     * names none.
     */
    public static Optional<String> recordedContainerId(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String recordedId,
            String service) {
        return recordedId == null ? Optional.empty()
                : lifecycleManager.ownContainerId(recordedId, labels -> isAdoptable(config, labels, service));
    }

    /**
     * Stops and removes the container a stored record names, by the rule of {@link #recordedContainerId}, for a stop
     * that goes on whatever Docker answers: while Docker does not say whose the container is, it stays, which is
     * logged. {@code logStream}, the one this process reads the container's log with if any, is closed either way.
     *
     * @return whether the container was there and this Floci's
     */
    public static boolean stopAndRemoveRecorded(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String recordedId,
            String service,
            Closeable logStream) {
        Optional<String> own = Optional.empty();
        try {
            own = recordedContainerId(config, lifecycleManager, recordedId, service);
        } catch (RuntimeException e) {
            LOG.warnv("Left the container {0} in place, as Docker did not say whose it is: {1}", recordedId,
                    e.getMessage());
        }
        if (own.isPresent()) {
            lifecycleManager.stopAndRemove(own.get(), logStream);
        } else if (logStream != null) {
            lifecycleManager.closeLogStreamAfterContainerStop(logStream);
        }
        return own.isPresent();
    }

    /**
     * The IDs of this Floci's containers under {@code name} and its legacy {@code floci-} form, by the rule of
     * {@link #removeStaleContainerStrict}, for their removal. A name another's container holds is passed over instead,
     * by {@link ContainerLifecycleManager#ownContainerId}, so it neither goes nor keeps this Floci's resource.
     */
    public static List<String> ownContainerIds(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String name) {
        return Stream.of(name, legacyDockerName(config, name)).distinct()
                .flatMap(form -> lifecycleManager.ownContainerId(form, createdUnder(config, form.equals(name)))
                        .stream())
                .toList();
    }

    /**
     * Removes {@link #ownContainerIds} for a stop or a rollback that goes on whatever Docker answers: a container that
     * could not be looked up or removed is only logged.
     */
    public static void removeOwnContainers(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String name) {
        try {
            ownContainerIds(config, lifecycleManager, name).forEach(lifecycleManager::removeIfExists);
        } catch (RuntimeException e) {
            LOG.warnv("Could not look for a container left under the name {0}: {1}", name, e.getMessage());
        }
    }

    /**
     * As {@link #ownContainerIds} for one exact name that has no legacy spelling, by the rule of
     * {@link #removeStaleExactNameStrict}. A start that needs the name free uses that method instead: it fails on
     * another's container, which this one leaves under the name.
     */
    public static Optional<String> ownExactNameContainerId(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String name) {
        return lifecycleManager.ownContainerId(name, createdUnderExactName(config));
    }

    /**
     * As {@link #ownExactNameContainerId(EmulatorConfig, ContainerLifecycleManager, String)}, for the container of
     * {@code service} that a record of this Floci names: its record tells whose one from before owner labels is, so
     * what this Floci may adopt ({@link #isAdoptable}) counts too.
     */
    public static Optional<String> ownExactNameContainerId(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String name,
            String service) {
        return lifecycleManager.ownContainerId(name, recordedUnderExactName(config, service));
    }

    private static Predicate<Map<String, String>> recordedUnderExactName(EmulatorConfig config, String service) {
        return createdUnderExactName(config).or(labels -> isAdoptable(config, labels, service));
    }

    private static Predicate<Map<String, String>> createdUnderExactName(EmulatorConfig config) {
        return createdUnder(config, true);
    }

    /**
     * With a namespace, that namespace; without one, Floci's service label and this owner, or under a legacy name no
     * other owner.
     */
    private static Predicate<Map<String, String>> createdUnder(EmulatorConfig config, boolean currentName) {
        String namespace = resourceNamespace(config);
        return namespace.isBlank()
                ? labels -> createdByThisFloci(config, labels, currentName)
                : labels -> namespace.equals(labels.get(FlociLabels.RESOURCE_NAMESPACE));
    }

    private static void removeStaleNameStrict(EmulatorConfig config, ContainerLifecycleManager lifecycleManager,
                                             String name, boolean currentName, boolean removeAnonymousVolumes) {
        String namespace = resourceNamespace(config);
        if (!namespace.isBlank()) {
            lifecycleManager.removeIfOwnedExistsStrict(name, removeAnonymousVolumes, namespace);
            return;
        }
        lifecycleManager.removeIfFlociCreatedExistsStrict(name, removeAnonymousVolumes,
                labels -> createdByThisFloci(config, labels, currentName));
    }

    /**
     * Whether unscoped labels show a container this Floci created: Floci's service label, and this
     * owner under the current name or no other owner under the legacy one. Every owner spelling
     * present must agree.
     */
    private static boolean createdByThisFloci(EmulatorConfig config, Map<String, String> labels, boolean currentName) {
        String service = labels.get(SERVICE_LABEL);
        if (service == null || service.isBlank()) {
            return false;
        }
        if (currentName || labelValue(labels, OWNER_LABEL) != null) {
            return FlociOwnership.owns(config, labels);
        }
        return true;
    }

    /**
     * Whether a volume's labels show this Floci created it: every one of Floci's own default labels (the
     * namespace among them when one is set), and no other deployment's owner. A volume from before owner labels
     * carries none and counts as this Floci's, so its data survives an upgrade.
     */
    public static boolean volumeCreatedByThisFloci(EmulatorConfig config, Map<String, String> labels) {
        return isOwnOrUnowned(config, labels);
    }

    /**
     * Whether labels carry every one of Floci's own default labels (the namespace among them when one is set), and no
     * other deployment's owner: an owner label need not be there.
     */
    public static boolean isOwnOrUnowned(EmulatorConfig config, Map<String, String> labels) {
        if (labels == null) {
            return false;
        }
        for (Map.Entry<String, String> label : FlociLabels.defaultLabels(CLOUD, resourceNamespace(config)).entrySet()) {
            if (!label.getValue().equals(labels.get(label.getKey()))) {
                return false;
            }
        }
        return labelValue(labels, OWNER_LABEL) == null
                || FlociOwnership.owns(config, labels);
    }

    /**
     * LEGACY-15: the exact names an upstream Floci 1.5.14 to 1.6.0 gave data volumes it labelled {@code floci=true}
     * alone (1.7.0 added the rest of {@link FlociLabels#defaultLabels}). One row per engine whose volumes reach the
     * owned-volume check; RDS's is {@code floci-rds-<volumeId>} with its 6-hex id, which is what
     * {@link #legacyResourceName} resolves an RDS record of that version to. Add an engine's row only with its name
     * read from those releases.
     */
    private static final List<Pattern> LEGACY_15_VOLUME_NAMES = List.of(
            Pattern.compile("floci-rds-[0-9a-f]{6}"),
            // #743 (named-volume storage) named an OpenSearch or MSK volume floci-<service>-<volumeId>, or by the
            // resource's own name for a record older than the id; #1642 named an Amazon MQ one floci-amazonmq-<volumeId>
            // from its first version, whose id is always set; the registry has always had the one fixed name.
            Pattern.compile("floci-opensearch-([0-9a-f]{6}|[a-z][a-z0-9-]{2,27})"),
            Pattern.compile("floci-msk-[A-Za-z0-9][A-Za-z0-9_.-]{0,63}"),
            Pattern.compile("floci-amazonmq-[0-9a-f]{6}"),
            Pattern.compile("floci-ecr-registry-data"));

    /**
     * LEGACY-15: whether a volume is a data volume an upstream Floci 1.5.14 to 1.6.0 created. Upstream mounts any
     * volume by name, so refusing one on an upgrade would lose data upstream keeps. Only without a resource namespace,
     * whose isolation an unnamespaced volume would cross; only under an exact name of {@link #LEGACY_15_VOLUME_NAMES};
     * and only with no label but {@code floci=true} and the operator's own extra labels.
     */
    public static boolean legacy15Volume(EmulatorConfig config, String volumeName, Map<String, String> labels) {
        if (labels == null || volumeName == null || !resourceNamespace(config).isEmpty()
                || LEGACY_15_VOLUME_NAMES.stream().noneMatch(name -> name.matcher(volumeName).matches())
                || !"true".equals(labels.get(FlociLabels.MANAGED))) {
            return false;
        }
        Map<String, String> allowed = new LinkedHashMap<>(defaultLabels(config));
        allowed.keySet().removeAll(FlociLabels.defaultLabels(CLOUD, "").keySet());
        allowed.put(FlociLabels.MANAGED, "true");
        for (Map.Entry<String, String> label : labels.entrySet()) {
            if (!label.getValue().equals(allowed.get(label.getKey()))) {
                return false;
            }
        }
        return true;
    }

    /** {@link #applyNamedVolume} for an engine's data volume: mounted only when this Floci created it. */
    public static void applyOwnedNamedVolume(
            ContainerBuilder.Builder builder,
            ContainerLifecycleManager lifecycleManager,
            String volumeName,
            String internalMount) {
        lifecycleManager.ensureOwnedVolume(volumeName, Map.of());
        builder.withNamedVolume(volumeName, internalMount);
    }

    /** Mounts a persisted, exact Docker volume name without applying namespace rules again. */
    public static void applyNamedVolume(
            ContainerBuilder.Builder builder,
            ContainerLifecycleManager lifecycleManager,
            String volumeName,
            String internalMount) {
        lifecycleManager.ensureVolume(volumeName);
        builder.withNamedVolume(volumeName, internalMount);
    }

    /**
     * {@link #applyNamedVolume} for a volume an operator named through their own
     * configuration: created when absent without any Floci label, so nothing that sweeps
     * Floci-labelled volumes, a floci-scoped {@code docker volume prune} above all, and a
     * testcontainers module reaping a run's labelled child resources above all, collects it.
     * The operator named the volume, so its lifecycle is theirs.
     */
    public static void applyOperatorNamedVolume(
            ContainerBuilder.Builder builder,
            ContainerLifecycleManager lifecycleManager,
            String volumeName,
            String internalMount) {
        lifecycleManager.ensureUnmanagedVolume(volumeName);
        builder.withNamedVolume(volumeName, internalMount);
    }

    /**
     * Removes the named volume on resource delete, honouring the configured prune policy.
     *
     * <ul>
     *   <li>In {@code memory} storage mode: always removes (data cannot survive a restart anyway).</li>
     *   <li>In persistent modes: removes only when {@code prune-volumes-on-delete: true}.</li>
     * </ul>
     */
    public static void removeStorage(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String service,
            String volumeId,
            String fallbackId) {
        String volumeName = resourceName(config, service, volumeId, fallbackId);
        removeNamedVolume(config, lifecycleManager, volumeName);
    }

    /** Removes or retains a persisted, exact Docker volume name according to storage policy. */
    public static void removeNamedVolume(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String volumeName) {
        removeNamedVolume(config, lifecycleManager, volumeName, config.storage().mode());
    }

    /**
     * {@link #removeNamedVolume(EmulatorConfig, ContainerLifecycleManager, String)} for a service whose own storage
     * mode, {@code storageMode}, is the one its records are kept under, rather than the global mode.
     */
    public static void removeNamedVolume(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String volumeName,
            String storageMode) {
        boolean isMemory = "memory".equals(storageMode);
        if (isMemory || config.storage().pruneVolumesOnDelete()) {
            lifecycleManager.removeVolume(volumeName);
        } else {
            LOG.infov("Retained Docker volume {0}. Remove manually: docker volume rm {0}", volumeName);
        }
    }

    /**
     * {@link #removeNamedVolume(EmulatorConfig, ContainerLifecycleManager, String, String)} for an engine's data
     * volume: when the policy removes it, it goes only when this Floci created it
     * ({@link ContainerLifecycleManager#removeOwnedVolume}), and anything else under the name is kept. A Floci in
     * memory also keeps the volume of a state directory whose records it loaded at its start.
     */
    public static void removeOwnedNamedVolume(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String volumeName,
            String storageMode) {
        if (!"memory".equals(storageMode) && !config.storage().pruneVolumesOnDelete()) {
            LOG.infov("Retained Docker volume {0}. Remove manually: docker volume rm {0}", volumeName);
            return;
        }
        removeOwnedVolumeNotSeeded(config, lifecycleManager, volumeName);
    }

    /** What {@link #removeOwnedNamedVolume} does with a volume the policy removes, for one that goes whatever it says. */
    public static void removeOwnedVolumeNotSeeded(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String volumeName) {
        try {
            if (seededByState(config, lifecycleManager, volumeName)) {
                return;
            }
        } catch (RuntimeException e) {
            LOG.warnv("Volume {0} was not removed: {1}", volumeName, e.getMessage());
            return;
        }
        lifecycleManager.removeOwnedVolume(volumeName);
    }

    /**
     * Whether a data volume that would go with its resource stays, as {@link FlociOwnership#seededVolume} says. Throws
     * when Docker does not say what labels it has.
     */
    public static boolean seededByState(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String volumeName) {
        if (!"memory".equals(config.storage().mode())
                || !FlociOwnership.seededVolume(config, volumeName, lifecycleManager.volumeLabelsStrict(volumeName))) {
            return false;
        }
        LOG.infov("Kept Docker volume {0}: a Floci started on the state directory that this one read its records from"
                + " can use it again. Remove it yourself if that directory is gone: docker volume rm {0}", volumeName);
        return true;
    }

    /**
     * {@link #removeOwnedNamedVolume(EmulatorConfig, ContainerLifecycleManager, String, String)} under the global
     * storage mode.
     */
    public static void removeOwnedNamedVolume(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String volumeName) {
        removeOwnedNamedVolume(config, lifecycleManager, volumeName, config.storage().mode());
    }

    /**
     * {@link #removeNamedVolumeStrict} for an engine's data volume: when the policy removes it, it goes only when
     * this Floci created it ({@link ContainerLifecycleManager#removeOwnedVolumeStrict}); anything else under the
     * name fails the removal and is kept. A Floci in memory also keeps, without failing, the volume of a state
     * directory whose records it loaded at its start.
     */
    public static void removeOwnedNamedVolumeStrict(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String volumeName) {
        removeOwnedNamedVolumeStrict(config, lifecycleManager, volumeName, config.storage().mode());
    }

    /**
     * {@link #removeOwnedNamedVolumeStrict(EmulatorConfig, ContainerLifecycleManager, String)} for a service whose
     * records are kept under a storage mode of its own.
     */
    public static void removeOwnedNamedVolumeStrict(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String volumeName,
            String storageMode) {
        if (!"memory".equals(storageMode) && !config.storage().pruneVolumesOnDelete()) {
            LOG.infov("Retained Docker volume {0}. Remove manually: docker volume rm {0}", volumeName);
        } else if (!seededByState(config, lifecycleManager, volumeName)) {
            lifecycleManager.removeOwnedVolumeStrict(volumeName);
        }
    }

    /**
     * Logs that the data volume {@code volumeName}, which the policy removes, was not looked for because no Docker
     * daemon answers. For a resource that goes with nothing on record that says whether it ever got a volume.
     */
    public static void warnVolumeNotLookedFor(EmulatorConfig config, String volumeName, String storageMode) {
        if ("memory".equals(storageMode) || config.storage().pruneVolumesOnDelete()) {
            LOG.warnv("No Docker daemon answers, so the volume {0} was not looked for. If it exists, remove it"
                    + " yourself: docker volume rm {0}", volumeName);
        }
    }

    /**
     * Removes an exact named volume according to storage policy and propagates Docker failures.
     */
    public static void removeNamedVolumeStrict(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String volumeName) {
        boolean isMemory = "memory".equals(config.storage().mode());
        if (isMemory || config.storage().pruneVolumesOnDelete()) {
            lifecycleManager.removeVolumeStrict(volumeName);
        } else {
            LOG.infov("Retained Docker volume {0}. Remove manually: docker volume rm {0}",
                    volumeName);
        }
    }

    /**
     * Ensures each host data directory exists for host-path mode, when Floci runs on the Docker
     * host. The paths name directories on the Docker host: inside a container Floci cannot reach
     * them, so it leaves a missing bind source for the daemon to create. Managers call this in their
     * legacy host-path code paths.
     */
    public static void ensureHostDir(ContainerDetector containerDetector, String... hostDataPaths) {
        if (containerDetector.isRunningInContainer()) {
            return;
        }
        for (String hostDataPath : hostDataPaths) {
            ensureHostDir(hostDataPath);
        }
    }

    /**
     * Ensures the host data directory exists for host-path mode (absolute paths only), wherever
     * Floci runs; managers go through {@link #ensureHostDir(ContainerDetector, String...)}.
     */
    public static void ensureHostDir(String hostDataPath) {
        try {
            Files.createDirectories(Path.of(hostDataPath));
        } catch (IOException e) {
            LOG.errorv("Failed to create data directory {0}: {1}", hostDataPath, e.getMessage());
        }
    }
}
