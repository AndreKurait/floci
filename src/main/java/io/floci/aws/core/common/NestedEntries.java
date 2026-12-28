package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A request read once for each of the entries its structures hold, in a list or as a structure beside one, such as each
 * container of an AWS Batch job definition: the request with that entry alone, and with none of the others. So a key of
 * one value holds that entry's own, and an entry that gives none is not hidden behind one that does.
 */
final class NestedEntries {

    private static final String EVERY = "*";

    /** The members to step through towards the entries, by their names, and whether this one is an entry itself. */
    private static final class Step {
        private final Map<String, Step> within = new LinkedHashMap<>();
        private boolean entry;
    }

    private NestedEntries() {
    }

    /**
     * {@code body} with each innermost of {@code entries} alone, those of a list in the request's order; empty where it
     * holds none of them. An entry that holds others is not one of its own: each of those is read with what the entries
     * around it hold. A value that is no list or structure where one belongs, which its service refuses, stays in every
     * reading.
     *
     * @param entries the entries' paths from the top level, {@code *} standing for each entry of a list
     */
    static List<JsonNode> each(JsonNode body, List<String> entries) {
        if (body == null || entries.isEmpty()) {
            return List.of();
        }
        Step top = new Step();
        for (String path : entries) {
            Step step = top;
            for (String name : path.split("\\.")) {
                step = step.within.computeIfAbsent(name, ignored -> new Step());
            }
            step.entry = true;
        }
        return alone(body, top);
    }

    private static List<JsonNode> alone(JsonNode node, Step step) {
        Step every = step.within.get(EVERY);
        List<JsonNode> further = every == null ? ofStructure(node, step) : ofList(node, every);
        return further.isEmpty() && step.entry && node.isObject() ? List.of(node) : further;
    }

    private static List<JsonNode> ofList(JsonNode node, Step every) {
        if (!node.isArray()) {
            return List.of();
        }
        List<JsonNode> each = new ArrayList<>();
        for (JsonNode element : node) {
            List<JsonNode> further = alone(element, every);
            for (JsonNode one : further.isEmpty() ? List.of(element) : further) {
                each.add(JsonNodeFactory.instance.arrayNode().add(one));
            }
        }
        return each;
    }

    private static List<JsonNode> ofStructure(JsonNode node, Step step) {
        if (!node.isObject()) {
            return List.of();
        }
        Map<String, List<JsonNode>> held = new LinkedHashMap<>();
        step.within.forEach((name, within) -> {
            List<JsonNode> entries = alone(node.path(name), within);
            if (!entries.isEmpty()) {
                held.put(name, entries);
            }
        });
        ObjectNode around = JsonNodeFactory.instance.objectNode();
        node.properties().stream().filter(member -> !held.containsKey(member.getKey()))
                .forEach(member -> around.set(member.getKey(), member.getValue()));
        List<JsonNode> each = new ArrayList<>();
        held.forEach((name, entries) -> entries.forEach(entry -> {
            ObjectNode one = JsonNodeFactory.instance.objectNode();
            one.setAll(around);
            one.set(name, entry);
            each.add(one);
        }));
        return each;
    }
}
