package io.floci.aws.services.eks.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The taints an UpdateNodegroupConfig sets on a node group, and those it removes. A taint is a map of {@code key},
 * {@code value} and {@code effect}, and as on a Kubernetes node its key and effect tell it apart from the others.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record UpdateTaintsPayload(List<Object> addOrUpdateTaints, List<Object> removeTaints) {

    /** What turns {@code current} into {@code wanted}, or null when nothing does as they are the same. */
    public static UpdateTaintsPayload between(List<Object> current, List<Object> wanted) {
        List<Object> held = current != null ? current : List.of();
        List<Object> set = wanted.stream().filter(taint -> held.stream()
                .noneMatch(other -> same(taint, other) && value(taint).equals(value(other)))).toList();
        List<Object> removed = held.stream()
                .filter(taint -> wanted.stream().noneMatch(other -> same(taint, other))).toList();
        return set.isEmpty() && removed.isEmpty() ? null : new UpdateTaintsPayload(set, removed);
    }

    /** {@code current} without the removed taints and with the added ones, one of the same key and effect replaced. */
    public List<Object> applyTo(List<Object> current) {
        List<Object> next = new ArrayList<>(current != null ? current : List.of());
        if (removeTaints != null) {
            next.removeIf(taint -> removeTaints.stream().anyMatch(removed -> same(taint, removed)));
        }
        if (addOrUpdateTaints != null) {
            next.removeIf(taint -> addOrUpdateTaints.stream().anyMatch(added -> same(taint, added)));
            next.addAll(addOrUpdateTaints);
        }
        return next;
    }

    private static boolean same(Object one, Object other) {
        return Objects.equals(member(one, "key"), member(other, "key"))
                && Objects.equals(member(one, "effect"), member(other, "effect"));
    }

    /** A taint's value, for which leaving it out and naming an empty one are the same. */
    private static String value(Object taint) {
        return Objects.toString(member(taint, "value"), "");
    }

    private static Object member(Object taint, String name) {
        return taint instanceof Map<?, ?> members ? members.get(name) : null;
    }
}
