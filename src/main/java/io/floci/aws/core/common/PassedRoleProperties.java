package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * The roles a CloudFormation resource's handler passes with the calls it makes, read among the resource's properties
 * where the passed role table ({@link PassedRoleMembers}) reads them in the request of each call.
 *
 * <p>A resource schema lists the actions a handler needs and not what it sends with each, so a request's members are
 * found among the properties by their names. A type writes them with a first letter in upper case, whatever the request
 * does: {@code Role} of an {@code AWS::Glue::Crawler} is CreateCrawler's, {@code TaskDefinition} of an
 * {@code AWS::ECS::Service} CreateService's {@code taskDefinition}. Some provisioners take a property in any case, so a
 * name is read without regard to it, and each property where several stand in one structure. A role no member was found
 * by its name for is then read where a type nests or wraps the request
 * differently:
 * <ul>
 * <li>each structure the properties hold is read as a request too ({@code Integration} of an
 * {@code AWS::ApiGateway::Method}, PutIntegration's), but for a member's plain text, which has to be an ARN there: a
 * map whose keys are the template's own, as {@code Tags} is, holds text under any name;</li>
 * <li>a request that puts its members in a structure or a list of its own is read without it (UpdateJob's
 * {@code JobUpdate.Role}, and ModifyOptionGroup's {@code OptionsToInclude}, the {@code OptionConfigurations} of an
 * {@code AWS::RDS::OptionGroup});</li>
 * <li>an instance profile that a request names in a structure is the property's text ({@code IamInstanceProfile} of an
 * {@code AWS::EC2::Instance});</li>
 * <li>a role a request names one of is each name in the list property of the plural ({@code Roles} of an
 * {@code AWS::IAM::InstanceProfile}, AddRoleToInstanceProfile's {@code RoleName}).</li>
 * </ul>
 */
final class PassedRoleProperties {

    /**
     * The {@code roles} read, each once for each service it goes to, and the properties without the ARNs they were read
     * from ({@code unread}): one role can stand in several places, each passing it to another service.
     */
    record Read(List<PassedRoles.PassedRole> roles, JsonNode unread) {
    }

    /**
     * The ways provisioners read a property that a template can spell in several cases: each takes some spellings of a
     * name, and of several it takes the last one given.
     */
    private enum Reading {
        /** By the name the type's schema has. */
        SCHEMA,
        /** By the name the schema has with its first letter in either case. */
        FIRST_LETTER,
        /** By the name in any case. */
        ANY;

        private boolean reads(String name, String spelled) {
            return switch (this) {
                case SCHEMA -> spelled.equals(property(name));
                case FIRST_LETTER -> spelled.substring(1).equals(name.substring(1));
                case ANY -> true;
            };
        }
    }

    private static final String NAME = "Name";

    private final PassedRoles.Lookups lookups;
    private final Set<PassedRoles.PassedRole> roles = new LinkedHashSet<>();
    private final Set<JsonNode> places = Collections.newSetFromMap(new IdentityHashMap<>());

    private PassedRoleProperties(PassedRoles.Lookups lookups) {
        this.lookups = lookups;
    }

    /** The roles the calls authorized as {@code actions} pass for a resource of {@code properties}. */
    static Read of(Collection<String> actions, JsonNode properties, PassedRoles.Lookups lookups) {
        if (properties == null || !properties.isObject()) {
            return new Read(List.of(), properties);
        }
        Map<String, List<PassedRoleMembers.Member>> calls = new LinkedHashMap<>();
        actions.forEach(action -> PassedRoles.operationsAuthorizedAs(action)
                .forEach(operation -> calls.put(operation, PassedRoleMembers.of(operation))));
        PassedRoleProperties reading = new PassedRoleProperties(lookups);
        JsonNode given = reading.unread(properties);
        calls.forEach((operation, members) -> members.forEach(member -> reading.byName(operation, member, given)));
        JsonNode left = reading.unread(given);
        List<JsonNode> structures = structures(left);
        calls.forEach((operation, members) -> members.stream().filter(member -> member.openApi() == null
                && member.pipeline() == null && member.fallback() == null).forEach(member ->
                reading.elsewhere(operation, member, left, structures)));
        return new Read(List.copyOf(reading.roles), reading.unread(left));
    }

    /** Reads {@code member} among the {@code properties}. */
    private void byName(String operation, PassedRoleMembers.Member member, JsonNode properties) {
        for (JsonNode request : requests(member, properties)) {
            Set<List<PassedRoleMembers.Step>> paths = spellings(request, member.steps(), 0);
            // A member that names no role can pass one by default.
            paths.add(member.steps().stream().map(step -> spelled(step, property(step.name()))).toList());
            for (List<PassedRoleMembers.Step> path : paths) {
                if (member.openApi() != null) {
                    readDefinition(operation, member.at(path), request);
                } else {
                    read(operation, member.at(path), member.instanceProfile() ? withProfile(path, request) : request);
                }
            }
        }
    }

    /** Reads the OpenAPI definition {@code member} holds, given as text or as a structure. */
    private void readDefinition(String operation, PassedRoleMembers.Member member, JsonNode request) {
        String name = member.steps().get(0).name();
        JsonNode definition = request.path(name);
        if (!definition.isMissingNode()) {
            String text = definition.isString() ? definition.stringValue() : definition.toString();
            roles.addAll(PassedRoles.ofMembers(operation, List.of(member),
                    JsonNodeFactory.instance.objectNode().put(name, text), member.payload() ? text : null, lookups));
        }
    }

    /** {@code request} with an instance profile given as text in the structure {@code path} names it in. */
    private static JsonNode withProfile(List<PassedRoleMembers.Step> path, JsonNode request) {
        JsonNode profile = request.path(path.get(0).name());
        return path.size() == 2 && profile.isString() ? JsonNodeFactory.instance.objectNode()
                .set(path.get(0).name(), JsonNodeFactory.instance.objectNode().set(path.get(1).name(), profile))
                : request;
    }

    /** Reads {@code member} where the type nests, wraps or lists what the request names otherwise. */
    private void elsewhere(String operation, PassedRoleMembers.Member member, JsonNode properties,
                           List<JsonNode> structures) {
        List<PassedRoleMembers.Step> steps = member.steps();
        boolean wrapped = steps.size() > 1 && !member.instanceProfile() && wraps(steps.get(0))
                && steps.get(1).name() != null;
        for (JsonNode structure : structures) {
            if (structure != properties) {
                readIn(operation, member, structure, false);
            }
            if (wrapped) {
                readIn(operation, member.at(steps.subList(1, steps.size())), structure, structure == properties);
            }
        }
        if (member.byName() && member.path().endsWith(NAME)) {
            String plural = member.path().substring(0, member.path().length() - NAME.length()) + "s";
            for (String list : spellings(properties, plural)) {
                for (JsonNode name : properties.path(list)) {
                    read(operation, member, JsonNodeFactory.instance.objectNode().set(member.path(), name));
                }
            }
        }
    }

    /**
     * Reads {@code member} in a {@code structure}. Text that ends its path has to be an ARN but for the resource's own
     * properties ({@code top}), where a name can be meant.
     */
    private void readIn(String operation, PassedRoleMembers.Member member, JsonNode structure, boolean top) {
        for (JsonNode request : requests(member, structure)) {
            for (List<PassedRoleMembers.Step> path : spellings(request, member.steps(), 0)) {
                JsonNode value = request.path(path.get(0).name());
                if (top || !value.isString() || AwsArnUtils.looksLikeArn(value.stringValue())) {
                    read(operation, member.at(path), request);
                }
            }
        }
    }

    private static boolean wraps(PassedRoleMembers.Step step) {
        return step.into() == PassedRoleMembers.Into.NONE || step.into() == PassedRoleMembers.Into.LIST;
    }

    /** Adds the roles {@code member} names in {@code request}, and the places of those it names by their ARNs. */
    private void read(String operation, PassedRoleMembers.Member member, JsonNode request) {
        List<PassedRoles.PassedRole> found = PassedRoles.ofMembers(operation, List.of(member), request, null, lookups);
        roles.addAll(found);
        Set<String> arns = found.stream().map(PassedRoles.PassedRole::roleArn).collect(Collectors.toSet());
        PassedRoles.collect(request, member.steps(), 0, (Consumer<JsonNode>) reached -> addPlaces(reached, arns));
    }

    private void addPlaces(JsonNode node, Set<String> arns) {
        if (!node.isString()) {
            node.forEach(value -> addPlaces(value, arns));
        } else if (arns.contains(node.stringValue().strip())) {
            places.add(node);
        }
    }

    /** {@code node} without the places read, each text left in it a node of its own that stands for its place. */
    private JsonNode unread(JsonNode node) {
        if (node.isObject()) {
            ObjectNode left = JsonNodeFactory.instance.objectNode();
            node.properties().forEach(property -> {
                if (!places.contains(property.getValue())) {
                    left.set(property.getKey(), unread(property.getValue()));
                }
            });
            return left;
        }
        if (node.isArray()) {
            ArrayNode left = JsonNodeFactory.instance.arrayNode();
            node.forEach(value -> left.add(places.contains(value) ? JsonNodeFactory.instance.nullNode()
                    : unread(value)));
            return left;
        }
        return node.isString() ? JsonNodeFactory.instance.stringNode(node.stringValue()) : node;
    }

    /** {@code node}, where it is a structure, and every structure below it. */
    private static List<JsonNode> structures(JsonNode node) {
        List<JsonNode> found = new ArrayList<>();
        if (node.isObject()) {
            found.add(node);
        }
        node.forEach(value -> found.addAll(structures(value)));
        return found;
    }

    /**
     * The {@code structure} with the members {@code member} is read beside under the names the request has for them.
     * Where properties differ from one's name in case alone, it is given once for each {@link Reading} of them.
     */
    private static Set<JsonNode> requests(PassedRoleMembers.Member member, JsonNode structure) {
        List<String> beside = new ArrayList<>(member.unless());
        beside.addAll(member.when().keySet());
        beside.addAll(member.documentYamlWhen().keySet());
        if (member.heldBy() != null) {
            beside.add(member.heldBy());
        }
        if (member.launchTemplate() != null) {
            PassedRoleMembers.LaunchTemplate template = member.launchTemplate();
            beside.addAll(List.of(template.id(), template.name(), template.version()));
            if (template.appliedTo() != null) {
                beside.add(template.appliedTo());
            }
        }
        if (member.runbook() != null) {
            beside.addAll(List.of(member.runbook().version(), member.runbook().parameters()));
        }
        if (member.fallback() != null) {
            beside.addAll(member.fallback().unlessHolds().keySet());
        }
        if (beside.isEmpty()) {
            return Set.of(structure);
        }
        Set<JsonNode> requests = new LinkedHashSet<>();
        for (Reading reading : Reading.values()) {
            requests.add(renamed(structure, beside, reading));
        }
        return requests;
    }

    /**
     * {@code node} with each of {@code names} for the property {@code reading} takes of those that differ from it in
     * case alone, and without it where it takes none.
     */
    private static JsonNode renamed(JsonNode node, List<String> names, Reading reading) {
        if (node.isObject()) {
            ObjectNode renamed = JsonNodeFactory.instance.objectNode();
            node.properties().forEach(property -> renamed.set(property.getKey(),
                    renamed(property.getValue(), names, reading)));
            Map<String, JsonNode> chosen = new LinkedHashMap<>();
            for (String name : names) {
                List<String> spelled = spellings(node, name);
                if (!spelled.isEmpty()) {
                    List<String> read = spelled.stream().filter(other -> reading.reads(name, other)).toList();
                    chosen.put(name, read.isEmpty() ? null : renamed.get(read.getLast()));
                }
            }
            chosen.forEach((name, value) -> {
                if (value == null) {
                    renamed.remove(name);
                } else {
                    renamed.set(name, value);
                }
            });
            return renamed;
        }
        if (node.isArray()) {
            ArrayNode renamed = JsonNodeFactory.instance.arrayNode();
            node.forEach(value -> renamed.add(renamed(value, names, reading)));
            return renamed;
        }
        return node;
    }

    /** The path {@code steps} give from {@code index} on, in each spelling {@code node} has its names in. */
    private static Set<List<PassedRoleMembers.Step>> spellings(JsonNode node, List<PassedRoleMembers.Step> steps,
                                                               int index) {
        Set<List<PassedRoleMembers.Step>> paths = new LinkedHashSet<>();
        if (index == steps.size()) {
            paths.add(List.of());
            return paths;
        }
        PassedRoleMembers.Step step = steps.get(index);
        for (String name : step.name() == null ? Collections.singletonList((String) null)
                : spellings(node, step.name())) {
            PassedRoleMembers.Step first = spelled(step, name);
            PassedRoles.collect(node, List.of(first), 0, (Consumer<JsonNode>) reached -> {
                for (List<PassedRoleMembers.Step> rest : spellings(reached, steps, index + 1)) {
                    List<PassedRoleMembers.Step> path = new ArrayList<>(List.of(first));
                    path.addAll(rest);
                    paths.add(path);
                }
            });
        }
        return paths;
    }

    private static PassedRoleMembers.Step spelled(PassedRoleMembers.Step step, String name) {
        return new PassedRoleMembers.Step(name, step.into(), step.key());
    }

    /** The properties of {@code node} named {@code name} in any case. */
    private static List<String> spellings(JsonNode node, String name) {
        return node.propertyNames().stream().filter(name::equalsIgnoreCase).toList();
    }

    /** {@code name} with its first letter in upper case, as a type writes it; null for none. */
    private static String property(String name) {
        return name == null ? null : Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }
}
