package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Grant;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * What a value given to a property that has an action of its own ({@link CfnHandlerRequests#writing}) asks of its
 * handler, as far as the value tells. Which requests a handler makes for a change is not published, so where the value
 * leaves open whether something is given or taken away, either will do.
 */
public final class CfnPropertyValues {

    private static final Set<String> OFF = Set.of("false", "disabled", "suspended", "inactive", "off", "none");
    private static final Set<String> ON = Set.of("true", "enabled", "active", "on");
    private static final String FIRST_ENTRY = "[0]";
    private static final Pattern EITHER = Pattern.compile("\\|");
    /** What the members are or end with that an entry of a list is known by, what is its own before what it is of. */
    private static final List<Set<String>> NAMING = List.of(Set.of("name", "id", "key"), Set.of("arn", "region"));

    private CfnPropertyValues() {
    }

    /** The property that {@code name} is or is a part of ({@link CfnHandlerRequests#parts}). */
    public static String property(String name) {
        return name.split("[/\\[{]", 2)[0];
    }

    /**
     * What {@code properties} give a property, or the part of one ({@code Export/DataQuery/QueryStatement}), or of the
     * first entry of a list ({@code VPCs[0]/VPCId}), or the first of several that has a value
     * ({@code DatabaseInput/Name|DatabaseName}).
     */
    public static Function<String, JsonNode> given(JsonNode properties, UnaryOperator<JsonNode> resolve) {
        return names -> either(names).map(name -> value(name, properties, resolve))
                .filter(Objects::nonNull).findFirst().orElse(null);
    }

    /** The properties of which {@code names} takes the first that has a value. */
    static Stream<String> either(String names) {
        return EITHER.splitAsStream(names);
    }

    private static JsonNode value(String name, JsonNode properties, UnaryOperator<JsonNode> resolve) {
        String property = property(name);
        if (properties == null || !properties.hasNonNull(property)) {
            return null;
        }
        JsonNode value = resolve.apply(properties.get(property));
        if (name.startsWith(FIRST_ENTRY, property.length())) {
            ArrayNode entries = entries(value);
            JsonNode first = entries == null ? null : entries.get(0);
            return first == null ? null : part(property + name.substring(property.length() + FIRST_ENTRY.length()),
                    first).get("");
        }
        return name.equals(property) ? value : part(name, value).get("");
    }

    /**
     * What {@code value} of a property has at the part {@code name}, by the entries of lists it is in: null where the
     * structure or the entry that may have the part does not.
     */
    public static Map<String, JsonNode> part(String name, JsonNode value) {
        String member = name.substring(name.lastIndexOf('/') + 1);
        Map<String, JsonNode> found = new LinkedHashMap<>();
        holders(name, value).forEach((entry, holder) -> {
            JsonNode part = holder.get(member);
            found.put(entry, part == null || part.isNull() ? null : part);
        });
        return found;
    }

    /**
     * The entries {@code value}, resolved, gives a property that lists values, as the template engine reads one for the
     * resource: those of a list inside it are its own, as an {@code Fn::Split} among its entries gives one, and text is
     * each of its comma-separated values. A blank entry is none. Null where the property has no value.
     */
    static ArrayNode entries(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return null;
        }
        ArrayNode entries = JacksonConfig.jsonMapper().createArrayNode();
        addEntries(value.isString() ? Stream.of(value.stringValue().split(",")).<JsonNode>map(StringNode::valueOf)
                : value.isArray() ? value.valueStream() : Stream.of(value), entries);
        return entries;
    }

    private static void addEntries(Stream<JsonNode> values, ArrayNode entries) {
        values.forEach(value -> {
            if (value.isArray()) {
                addEntries(value.valueStream(), entries);
            } else if (!value.isNull() && !(value.isString() && value.stringValue().isBlank())) {
                entries.add(value);
            }
        });
    }

    /** What {@code value} of a property has beside each of {@code parts}. */
    public static JsonNode without(Collection<String> parts, JsonNode value) {
        JsonNode rest = value == null ? null : value.deepCopy();
        for (String name : parts) {
            holders(name, rest).values().forEach(holder -> holder.remove(name.substring(name.lastIndexOf('/') + 1)));
        }
        return rest;
    }

    /** The structures that may have the part, by the entries of lists they are in. */
    private static Map<String, ObjectNode> holders(String name, JsonNode value) {
        String[] steps = name.split("/");
        Map<String, JsonNode> found = new LinkedHashMap<>();
        if (value != null) {
            found.put("", value);
        }
        for (int at = 0; at < steps.length - 1; at++) {
            String step = property(steps[at]);
            String key = steps[at].substring(step.length()).replaceAll("[\\[\\]]", "");
            Map<String, JsonNode> next = new LinkedHashMap<>();
            for (Map.Entry<String, JsonNode> each : found.entrySet()) {
                JsonNode held = at == 0 ? each.getValue() : each.getValue().path(step);
                if (key.isEmpty()) {
                    next.put(each.getKey(), held);
                } else {
                    for (JsonNode entry : held) {
                        String known = each.getKey() + "/" + entry.path(key).asString("");
                        // Which of two entries with one key a service takes is its own: the second is another one.
                        next.put(next.containsKey(known) ? known + "/" + next.size() : known, entry);
                    }
                }
            }
            found = next;
        }
        Map<String, ObjectNode> holders = new LinkedHashMap<>();
        found.forEach((entry, holder) -> {
            if (holder instanceof ObjectNode structure) {
                holders.put(entry, structure);
            }
        });
        return holders;
    }

    /**
     * Whether a create with {@code value} has something to set: a list, or a structure that is more than switches, as
     * text too. A resource may have a switch or a plain value as it is made.
     */
    static boolean sets(JsonNode value) {
        JsonNode read = read(value);
        return read.isArray() && !read.isEmpty() || read.isObject() && !off(read)
                && read.valueStream().anyMatch(each -> !isSwitch(each));
    }

    /**
     * What changing a property from {@code prior} to {@code current} does, either null where it has no value.
     *
     * @return {@link Grant#DROP} where it takes something away, {@link Grant#REMOVE} where the property is gone, and
     *         {@link Grant#TAKE} where it may take something away, or give something instead
     */
    public static List<Grant> change(JsonNode prior, JsonNode current) {
        if (prior != null && (says(prior, ON) && current != null && says(current, OFF)
                || prior.isArray() && !prior.isEmpty() && current == null)) {
            return List.of(Grant.DROP);
        }
        if (current == null) {
            return List.of(gone(prior));
        }
        if (off(current)) {
            return List.of(Grant.TAKE);
        }
        if (prior == null) {
            return List.of(Grant.GIVE);
        }
        if (prior.isArray() && current.isArray()) {
            return entries(prior.valueStream().toList(), current.valueStream().toList());
        }
        boolean lessOnly = prior.isObject() && current.isObject() && current.properties().stream()
                .allMatch(member -> member.getValue().equals(prior.get(member.getKey())));
        return List.of(lessOnly ? Grant.TAKE : Grant.GIVE);
    }

    /**
     * What leaving out a property that was {@code prior} does. A switch that was off or an empty value gave the resource
     * nothing, so it is not removed; a structure with a member that is off, as parameters have, did.
     */
    public static Grant gone(JsonNode prior) {
        boolean gave = prior != null && !says(prior, OFF) && !(prior.isContainer() && prior.isEmpty());
        return gave ? Grant.REMOVE : Grant.TAKE;
    }

    /**
     * An entry that is in both lists under another value is given again, and not dropped. Where nothing tells whether
     * it is the same one, only what gives it is known to be needed.
     */
    private static List<Grant> entries(List<JsonNode> before, List<JsonNode> after) {
        List<JsonNode> lost = before.stream().filter(entry -> !after.contains(entry)).toList();
        List<JsonNode> added = after.stream().filter(entry -> !before.contains(entry)).toList();
        if (lost.isEmpty()) {
            return List.of(Grant.GIVE);
        }
        if (added.isEmpty()) {
            return List.of(Grant.DROP);
        }
        boolean dropped = lost.stream().anyMatch(entry -> added.stream().noneMatch(other -> mayBe(entry, other)));
        return dropped ? List.of(Grant.GIVE, Grant.DROP) : List.of(Grant.GIVE);
    }

    /** Whether two entries may be one with another value, by the member that names them or, without one, any name. */
    private static boolean mayBe(JsonNode entry, JsonNode other) {
        if (!entry.isObject()) {
            return false;
        }
        Map<String, JsonNode> names = names(entry);
        return names.isEmpty() || names.entrySet().stream()
                .anyMatch(name -> name.getValue().equals(other.get(name.getKey())));
    }

    private static Map<String, JsonNode> names(JsonNode entry) {
        for (Set<String> naming : NAMING) {
            Map<String, JsonNode> own = named(entry, naming::contains);
            if (!own.isEmpty()) {
                return own;
            }
        }
        return named(entry, name -> NAMING.stream().flatMap(Set::stream).anyMatch(name::endsWith));
    }

    private static Map<String, JsonNode> named(JsonNode entry, Predicate<String> naming) {
        return entry.properties().stream().filter(member -> member.getValue().isString()
                        && naming.test(member.getKey().toLowerCase(Locale.ROOT)))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    /** Whether {@code value}, which may be a structure given as text, switches the property off. */
    static boolean isOff(JsonNode value) {
        return off(read(value));
    }

    /** Whether the value switches the property off, one with members by one of them where none is on. */
    private static boolean off(JsonNode value) {
        return value.isObject() ? value.valueStream().anyMatch(each -> says(each, OFF))
                && value.valueStream().noneMatch(each -> says(each, ON)) : says(value, OFF);
    }

    private static boolean isSwitch(JsonNode value) {
        return says(value, OFF) || says(value, ON);
    }

    private static boolean says(JsonNode value, Set<String> words) {
        return value.isValueNode() && words.contains(value.asString("").toLowerCase(Locale.ROOT));
    }

    /** A structure given as text, as a policy may be, is what it says. */
    private static JsonNode read(JsonNode value) {
        String text = value.isString() ? value.stringValue().strip() : "";
        if (!text.startsWith("{") && !text.startsWith("[")) {
            return value;
        }
        try {
            return JacksonConfig.jsonMapper().readTree(text);
        } catch (JacksonException e) {
            return value;
        }
    }
}
