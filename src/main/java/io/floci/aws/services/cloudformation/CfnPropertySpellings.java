package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Refuses a property whose name differs from one of the resource type's own in letter case alone, before anything is
 * decided on what the template gives the type. CloudFormation takes no property that a type's schema doesn't name
 * ("extraneous key [name] is not permitted"). Some provisioners read one in either case, so with such a name the
 * resource would get another value than the one that was looked at.
 */
public final class CfnPropertySpellings {

    /** What the schema of a resource type may call a property. Any other key is one of a map the template fills. */
    private static final Pattern PROPERTY = Pattern.compile("[A-Za-z0-9]{1,64}");
    private static final String EACH_VALUE = "{}";

    private CfnPropertySpellings() {
    }

    /**
     * Refuses such a name in {@code properties} of a {@code resourceType} where the requests of its handler are decided
     * by the property: beside its properties, and in each structure on the way to a part of one. The keys of a map,
     * as tags and options may be, and what a policy or another document has in it are the template's own, and so is
     * each name of a type whose handler is not asked anything, as a custom resource.
     *
     * @param resolve resolves a value of the template
     * @throws AwsException {@code AccessDenied} when there is one
     */
    public static void requireDeclared(String resourceType, JsonNode properties, UnaryOperator<JsonNode> resolve) {
        if (properties == null) {
            return;
        }
        Collection<String> read = CfnHandlerRequests.properties(resourceType);
        if (read.isEmpty()) {
            return;
        }
        requireDeclared(read.stream().map(CfnPropertyValues::property).toList(), properties);
        ObjectNode structures = JacksonConfig.jsonMapper().createObjectNode();
        read.stream().filter(name -> name.contains("/")).map(CfnPropertyValues::property).distinct()
                .filter(properties::hasNonNull)
                .forEach(name -> structures.set(name, resolve.apply(properties.get(name))));
        requireParts(read, structures);
        CfnHandlerRequests.tagEntries(resourceType, name -> properties.hasNonNull(name)
                        ? resolve.apply(properties.get(name)) : null)
                .forEach(tag -> requireDeclared(List.of("Key", "Value"), tag));
    }

    /**
     * Refuses a member of {@code structure} whose name differs from one of {@code names} in case alone, and two members
     * that do from each other.
     *
     * @throws AwsException {@code AccessDenied} when there is one
     */
    public static void requireDeclared(Collection<String> names, JsonNode structure) {
        for (String name : structure.propertyNames()) {
            if (!names.contains(name) && names.stream().anyMatch(name::equalsIgnoreCase)) {
                throw undeclared(name);
            }
        }
        requireOneSpelling(structure);
    }

    /** Refuses two members of {@code structure} whose names differ in case alone. */
    public static void requireOneSpelling(JsonNode structure) {
        Set<String> names = new HashSet<>();
        for (String name : structure.propertyNames()) {
            if (!names.add(name.toLowerCase(Locale.ROOT))) {
                throw unclear("The template gives " + name + " in two spellings");
            }
        }
    }

    /** The refusal of {@code name}, which the type gives no property. */
    public static AwsException undeclared(String name) {
        return unclear("The type has no property " + name);
    }

    private static AwsException unclear(String reason) {
        return new AwsException("AccessDenied", reason + ", so what it gives the resource is not known.", 403);
    }

    /** @param paths what may be read of {@code structure}, each by its name or by the names on the way to it */
    private static void requireParts(Collection<String> paths, JsonNode structure) {
        Map<String, List<String>> parts = new LinkedHashMap<>();
        for (String path : paths) {
            String[] steps = path.split("/", 2);
            List<String> below = parts.computeIfAbsent(steps[0], step -> new ArrayList<>());
            if (steps.length == 2) {
                below.add(steps[1]);
            }
        }
        List<String> names = parts.keySet().stream().map(CfnPropertyValues::property)
                .filter(name -> PROPERTY.matcher(name).matches()).toList();
        if (names.isEmpty()) {
            return;
        }
        requireDeclared(names, structure);
        parts.forEach((step, below) -> {
            if (!below.isEmpty()) {
                structures(structure.path(CfnPropertyValues.property(step)), step.endsWith(EACH_VALUE))
                        .forEach(each -> requireParts(below, each));
            }
        });
    }

    /** The structures {@code value} is or lists, or has under the keys of a map. */
    private static Stream<JsonNode> structures(JsonNode value, boolean map) {
        if (value.isArray()) {
            return value.valueStream().flatMap(each -> structures(each, map));
        }
        return !value.isObject() ? Stream.empty()
                : map ? value.valueStream().filter(JsonNode::isObject) : Stream.of(value);
    }
}
