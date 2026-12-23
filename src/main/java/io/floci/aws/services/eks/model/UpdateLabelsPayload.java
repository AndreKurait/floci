package io.floci.aws.services.eks.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/** The labels an UpdateNodegroupConfig sets on a node group, and the keys of those it removes. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record UpdateLabelsPayload(Map<String, String> addOrUpdateLabels, List<String> removeLabels) {

    /** What turns {@code current} into {@code wanted}, or null when nothing does as they are the same. */
    public static UpdateLabelsPayload between(Map<String, String> current, Map<String, String> wanted) {
        Map<String, String> held = current != null ? current : Map.of();
        Map<String, String> set = new TreeMap<>(wanted);
        set.entrySet().removeIf(label -> held.containsKey(label.getKey())
                && Objects.equals(held.get(label.getKey()), label.getValue()));
        List<String> removed = held.keySet().stream().filter(key -> !wanted.containsKey(key)).sorted().toList();
        return set.isEmpty() && removed.isEmpty() ? null : new UpdateLabelsPayload(set, removed);
    }

    /** {@code current} without the removed labels and with the added ones. */
    public Map<String, String> applyTo(Map<String, String> current) {
        Map<String, String> next = new HashMap<>(current != null ? current : Map.of());
        if (removeLabels != null) {
            removeLabels.forEach(next::remove);
        }
        if (addOrUpdateLabels != null) {
            next.putAll(addOrUpdateLabels);
        }
        return next;
    }
}
