package io.floci.aws.services.ecs.container;

import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.services.ecs.model.ContainerDefinition;

import java.util.Collection;
import java.util.Map;
import java.util.Set;

/**
 * A container definition's {@code ulimits}, applied to the container it launches as ECS does: each
 * entry is a {@code --ulimit name=softLimit:hardLimit}, and {@code -1} is unlimited (for example
 * {@code memlock}, which OpenSearch's {@code bootstrap.memory_lock} needs). Limits the definition
 * does not name keep the Docker daemon's defaults.
 *
 * <p>RegisterTaskDefinition keeps {@code ulimits} among the definition's unparsed members, which is
 * where they are read from. An entry with a name outside the ECS Ulimit reference, or without both
 * integer limits, is skipped.
 */
final class EcsUlimits {

    /** The names the ECS Ulimit reference lists. */
    static final Set<String> NAMES = Set.of("core", "cpu", "data", "fsize", "locks", "memlock", "msgqueue",
            "nice", "nofile", "nproc", "rss", "rtprio", "rttime", "sigpending", "stack");

    private EcsUlimits() {
    }

    static void apply(ContainerBuilder.Builder spec, ContainerDefinition def) {
        Object ulimits = def.getUnparsed() == null ? null : def.getUnparsed().get("ulimits");
        if (!(ulimits instanceof Collection<?> entries)) {
            return;
        }
        for (Object item : entries) {
            if (item instanceof Map<?, ?> entry
                    && entry.get("name") instanceof String name && NAMES.contains(name)
                    && entry.get("softLimit") instanceof Number soft
                    && entry.get("hardLimit") instanceof Number hard) {
                spec.withUlimit(name, soft.longValue(), hard.longValue());
            }
        }
    }
}
