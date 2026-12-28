package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.ReservedTagKeys;
import io.floci.aws.core.common.ReservedTags;
import io.floci.aws.core.common.SystemTags;
import io.floci.aws.services.cloudformation.CfnHandlerPermissions.TagForm;
import io.floci.aws.services.cloudformation.CfnHandlerPermissions.Tags;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnDynamicReferences;
import io.floci.aws.services.cloudformation.provisioners.CfnPropertyTypes;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Gives the tags of a stack to its resources: "adding, updating, or removing stack-level tags will initiate a stack
 * update. All resources that support stack-level tag propagation will be updated accordingly"
 * (<a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/cfn-console-create-stack.html">Configure
 * stack options</a>).
 *
 * <p>They are put beside the template's own tags, in the property its schema names for them, before anything reads the
 * properties. So whatever acts on the tags of a template acts on these too: the provisioner, what tells which
 * properties an update changes, and the check that the stack's role or its caller may tag the resource. A tag of the
 * template takes the place of the stack's with its key. No page of AWS says which of the two a resource gets. It is
 * what the tag helper does that AWS's CloudFormation CLI generates for a resource type, and the handlers of RDS.
 *
 * <p>A resource keeps which tags of its stack it was given ({@link #GIVEN_ATTR}), as the stack may have other ones by
 * the time an update or a rollback writes it again. One made before stacks gave their tags has none, and gets them
 * with the next update that changes it or the tags of the stack.
 */
public final class CfnStackTags {

    /** The tags of its stack that a resource was given when it was last written, a JSON object. */
    static final String GIVEN_ATTR = "__FlociStackTags";
    /** Those that an update tried to give it which failed on it, so it may have them instead. */
    private static final String TRIED_ATTR = "__FlociTriedStackTags";

    /**
     * The types that can have tags and are not given the stack's, each with the reason. A nested stack has the tags of
     * its parent for its own, which CloudFormationService gives it.
     */
    static final Map<String, String> LEFT_OUT = Map.of(
            "AWS::CloudFormation::Stack", "it is given them as the tags of its own request",
            "AWS::AppConfig::Deployment", "Floci creates none with tags",
            "AWS::SSM::Association", "Floci creates none with tags",
            "AWS::SSM::Document", "Floci creates none with tags");

    /** The types whose provisioner gives them CloudFormation's own tags, and gives one back that a resource lost. */
    private static final Set<String> GIVEN_BY_PROVISIONER = Set.of("AWS::AutoScaling::AutoScalingGroup",
            "AWS::SSM::Parameter");

    /** The keys of {@code ProvisionContext.stackOwnTags}. */
    static final Set<String> OWN_KEYS = Set.of("aws:cloudformation:stack-name", "aws:cloudformation:stack-id",
            "aws:cloudformation:logical-id");

    private static final Logger LOG = Logger.getLogger(CfnStackTags.class);
    /** "A maximum number of 50 tags can be specified", says the page of CreateStack, and that of a nested stack. */
    private static final int MOST = 50;

    private CfnStackTags() {
    }

    /**
     * Refuses {@code tags} for a stack, also a nested one, with the answers AWS gives CreateStack: a key only
     * AWS may give, in any letter case, and more tags than a stack can have.
     */
    static void require(Map<String, String> tags) {
        requireKeys(tags.keySet());
        if (tags.size() > MOST) {
            throw new AwsException("ValidationError", "Tags must have length less than or equal to " + MOST, 400);
        }
    }

    /**
     * Which of the tags CloudFormation makes itself, {@code own}, a resource of {@code type} is given with its others.
     * "The propagation of stack-level tags to resources, including tags with the aws: prefix, varies by resource type"
     * (<a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-resource-tags.html">CloudFormation
     * resource tagging</a>), and the schema AWS publishes for a type says whether it gets these.
     */
    public static Map<String, String> own(String type, Map<String, String> own) {
        return hasOwn(type) && !GIVEN_BY_PROVISIONER.contains(type) ? own : Map.of();
    }

    /** The keys of those an undo may write to a resource of {@code type}, or take from it. */
    public static Set<String> ownKeys(String type) {
        return hasOwn(type) ? OWN_KEYS : Set.of();
    }

    /**
     * The {@code properties} of a resource of {@code type} without the tags CloudFormation is giving it itself. An
     * entry with the tags for the resource stays where it has no others, with an empty list, as a schema may require
     * that.
     */
    public static JsonNode withoutOwn(String type, JsonNode properties) {
        String holder = holder(type);
        JsonNode tags = holder == null || properties == null || !properties.isObject() ? null : properties.get(holder);
        if (tags == null) {
            return properties;
        }
        String member = member(type);
        JsonNode others = member != null && tags.isArray() ? withoutOwn((ArrayNode) tags, member)
                : SystemTags.without(JsonNodeFactory.instance.objectNode().set(holder, tags)).get(holder);
        if (tags.equals(others)) {
            return properties;
        }
        ObjectNode without = copy(properties);
        if (others == null) {
            without.remove(holder);
        } else {
            without.set(holder, others);
        }
        return without;
    }

    private static JsonNode withoutOwn(ArrayNode specifications, String member) {
        ArrayNode others = JsonNodeFactory.instance.arrayNode();
        specifications.forEach(specification -> {
            JsonNode tags = specification.get(member);
            others.add(tags == null ? specification : copy(specification).set(member, SystemTags.without(tags)));
        });
        return others;
    }

    static boolean hasOwn(String type) {
        return property(type).filter(Tags::system).isPresent();
    }

    /**
     * Refuses a resource of {@code type} a tag of the template whose key only AWS may give, which would pass for
     * CloudFormation's own. It is CloudFormation that answers, before the service is asked: AWS has one text for an SSM
     * parameter and an AppConfig application, and AppConfig's own answer to such a key is another.
     */
    public static void requireTemplateTags(String type, JsonNode properties, CloudFormationTemplateEngine engine) {
        requireKeys(templateKeys(type, properties, engine));
    }

    /**
     * The keys of the tags that {@code properties} give a resource of {@code type}. The values are not read, so one
     * that no longer resolves does not matter, and a key that does not is left out.
     */
    public static Set<String> templateKeys(String type, JsonNode properties, CloudFormationTemplateEngine engine) {
        return CfnHandlerPermissions.tags(type).filter(tags -> tags.form() != TagForm.OTHER)
                .map(tags -> templateKeys(tags, properties, engine)).orElse(Set.of());
    }

    private static void requireKeys(Set<String> keys) {
        if (keys.stream().anyMatch(ReservedTagKeys::isReserved)) {
            throw new AwsException("ValidationError",
                    "aws: prefixed tag key names are not allowed for external use.", 400);
        }
    }

    /** The keys of the tags the template gives a resource. */
    private static Set<String> templateKeys(Tags property, JsonNode properties, CloudFormationTemplateEngine engine) {
        String[] steps = property.property().split("/");
        JsonNode value = properties == null ? null : shape(properties.get(steps[2]), engine);
        Set<String> keys = new HashSet<>();
        if (value == null) {
            return keys;
        }
        for (JsonNode tags : steps.length == 3 ? List.of(value) : value.valueStream()
                .map(specification -> member(specification, steps[steps.length - 1], engine)).toList()) {
            if (tags != null && tags.isObject()) {
                keys.addAll(tags.propertyNames());
            } else if (tags != null) {
                tags.forEach(tag -> keys.add(text(member(tag, "Key", engine), engine)));
            }
        }
        keys.remove(null);
        return keys;
    }

    /** Whether a resource of {@code type} is given the tags of its stack. */
    static boolean reaches(String type) {
        return property(type).isPresent();
    }

    /**
     * Whether an update of the stack's tags to {@code stackTags} has {@code resource} updated. It has not where the
     * template gives the resource a tag of its own for every key that differs.
     *
     * @param properties those the update has for the resource
     */
    static boolean changes(StackResource resource, Map<String, String> stackTags, JsonNode properties,
                           CloudFormationTemplateEngine engine) {
        String type = resource.getResourceType();
        if (property(type).filter(Tags::update).isEmpty()) {
            return false;
        }
        Map<String, String> before = given(resource);
        Map<String, String> now = passedOn(stackTags);
        Map<String, String> one = new TreeMap<>();
        Map<String, String> other = new TreeMap<>();
        Stream.concat(before.keySet().stream(), now.keySet().stream())
                .filter(key -> !Objects.equals(before.get(key), now.get(key))).forEach(key -> {
                    one.put(key, "1");
                    other.put(key, "2");
                });
        try {
            JsonNode declared = properties == null || !properties.isObject() ? null : properties;
            return !one.isEmpty() && !merged(type, declared, one, engine).equals(merged(type, declared, other, engine));
        } catch (RuntimeException e) {
            LOG.debugv("The tags of {0} cannot be resolved: {1}", resource.getLogicalId(), e.getMessage());
            return true;
        }
    }

    /**
     * Which of {@code stackTags} a resource of {@code type} is given.
     *
     * @param updated the resource that is updated and stays the same one, or null for a new one. Where only a new one
     *                can be given tags, it keeps those it has.
     */
    static Map<String, String> of(String type, Map<String, String> stackTags, StackResource updated) {
        return property(type).map(property -> updated != null && !property.update() ? given(updated)
                : passedOn(stackTags)).orElse(Map.of());
    }

    /** Which tags of its stack {@code resource} was given when it was last written. */
    static Map<String, String> given(StackResource resource) {
        return kept(resource, GIVEN_ATTR);
    }

    /** The tags of its stack that the last update gave the resource, or tried to give it. */
    static Map<String, String> attempted(StackResource resource) {
        return kept(resource, resource.getAttributes().containsKey(TRIED_ATTR) ? TRIED_ATTR : GIVEN_ATTR);
    }

    /**
     * The tags of its stack that {@code resource} may have: those it was given, and what an update that failed added
     * beside them where the rollback was made to skip the resource, so nothing took it away. One that can only be given
     * tags when it is made has no others.
     */
    static Map<String, String> held(String type, StackResource resource) {
        Map<String, String> held = property(type).filter(Tags::update).isPresent() ? attempted(resource)
                : new TreeMap<>();
        held.putAll(given(resource));
        return held;
    }

    private static Map<String, String> kept(StackResource resource, String attribute) {
        String kept = resource == null ? null : resource.getAttributes().get(attribute);
        Map<String, String> tags = new TreeMap<>();
        if (kept != null) {
            JacksonConfig.jsonMapper().readTree(kept).properties()
                    .forEach(tag -> tags.put(tag.getKey(), JsonNodes.asText(tag.getValue())));
        }
        return tags;
    }

    /** Keeps with {@code resource} which tags of its stack it was given. */
    static void remember(StackResource resource, Map<String, String> given) {
        keep(resource, given.isEmpty() ? null : given, null);
    }

    /** Has {@code resource} keep what {@code previous} does, as it is again what that was. */
    static void restore(StackResource resource, StackResource previous) {
        Map<String, String> given = given(previous);
        keep(resource, given.isEmpty() ? null : given,
                previous.getAttributes().containsKey(TRIED_ATTR) ? attempted(previous) : null);
    }

    /**
     * Keeps with {@code resource} the tags of its stack that it was to get when its update failed. What an earlier one
     * added beside those it was given may still be there, so that stays, too.
     */
    static void tried(StackResource resource, Map<String, String> tags) {
        Map<String, String> given = given(resource);
        Map<String, String> tried = attempted(resource);
        tried.keySet().removeAll(given.keySet());
        tried.putAll(tags);
        keep(resource, given.isEmpty() ? null : given, tried.equals(given) ? null : tried);
    }

    private static void keep(StackResource resource, Map<String, String> given, Map<String, String> tried) {
        Map<String, String> attributes = new HashMap<>(resource.getAttributes());
        attributes.remove(GIVEN_ATTR);
        attributes.remove(TRIED_ATTR);
        if (given != null) {
            attributes.put(GIVEN_ATTR, JacksonConfig.jsonMapper().writeValueAsString(new TreeMap<>(given)));
        }
        if (tried != null) {
            attributes.put(TRIED_ATTR, JacksonConfig.jsonMapper().writeValueAsString(new TreeMap<>(tried)));
        }
        if (!attributes.equals(resource.getAttributes())) {
            resource.setAttributes(attributes);
        }
    }

    /**
     * {@code changes} with the property of the tags read as changed where the tags of the stack {@code before} are not
     * those {@code now} and the resource's own do not hide that, as what it is compared by is the template alone.
     */
    static PropertyChanges withMoved(PropertyChanges changes, String type, Map<String, String> before,
                                     Map<String, String> now) {
        String holder = holder(type);
        return holder == null || before.equals(now) ? changes
                : changes.withMoved(change -> holder.equals(change.name())
                        && !Objects.equals(change.prior(), change.current()));
    }

    /**
     * {@code properties} with the tags {@code given} beside those they have, which are left as the template writes
     * them. The node itself is not changed.
     *
     * @param properties the properties of a resource of {@code type}, or null for none
     * @param engine     tells what the template's tags are, or null where nothing can
     */
    public static JsonNode merged(String type, JsonNode properties, Map<String, String> given,
                                  CloudFormationTemplateEngine engine) {
        Tags property = given.isEmpty() ? null : property(type).orElse(null);
        if (property == null || properties != null && !properties.isObject()) {
            return properties;
        }
        ObjectNode merged = copy(properties);
        String[] steps = property.property().split("/");
        String holder = steps[2];
        JsonNode value = shape(merged.get(holder), engine);
        merged.set(holder, steps.length == 3 ? tagged(value, given, property.form(), engine)
                : specified(value, given, type, steps[steps.length - 1], property.form(), engine));
        return merged;
    }

    /**
     * The entry for the resource itself in {@code specifications}, a list with tags for several, with the tags. One
     * that the template gives none stays as it is where the schema requires them, so it is refused for that.
     */
    private static JsonNode specified(JsonNode specifications, Map<String, String> given, String type, String member,
                                      TagForm form, CloudFormationTemplateEngine engine) {
        if (cannotHold(specifications)) {
            return specifications;
        }
        String own = CfnHandlerRequests.specified(type);
        ArrayNode merged = JsonNodeFactory.instance.arrayNode();
        boolean found = false;
        for (JsonNode specification : specifications == null ? merged.arrayNode() : specifications) {
            if (!found && specification.isObject()
                    && own.equals(text(specification.path("ResourceType"), engine))) {
                found = true;
                JsonNode tags = shape(specification.get(member), engine);
                merged.add(tags == null && CfnPropertyTypes.requires(type, holder(type), member) ? specification
                        : copy(specification).set(member, tagged(tags, given, form, engine)));
            } else {
                merged.add(specification);
            }
        }
        if (!found) {
            merged.addObject().put("ResourceType", own).set(member, tagged(null, given, form, engine));
        }
        return merged;
    }

    /** The tags {@code given} and then those of the template, in the form the template or else the schema has them. */
    private static JsonNode tagged(JsonNode template, Map<String, String> given, TagForm form,
                                   CloudFormationTemplateEngine engine) {
        if (cannotHold(template)) {
            return template;
        }
        Map<String, String> added = new LinkedHashMap<>(given);
        if (template == null ? form == TagForm.MAP : template.isObject()) {
            ObjectNode tags = JsonNodeFactory.instance.objectNode();
            if (template != null) {
                template.propertyNames().forEach(added::remove);
            }
            added.forEach(tags::put);
            return template == null ? tags : tags.setAll((ObjectNode) template);
        }
        ArrayNode tags = JsonNodeFactory.instance.arrayNode();
        if (template != null) {
            template.forEach(tag -> added.remove(text(member(tag, "Key", engine), engine)));
        }
        added.forEach((key, value) -> {
            ObjectNode tag = tags.addObject().put("Key", key).put("Value", value);
            if (form == TagForm.LAUNCH_LIST) {
                // They "are automatically applied to EC2 instances regardless of the PropagateAtLaunch setting", says
                // the page aws-properties-resource-tags.html of CloudFormation's template reference.
                tag.put("PropagateAtLaunch", true);
            }
        });
        return template == null ? tags : tags.addAll(template.valueStream().toList());
    }

    /** Whether a template gives something else than tags, which stays as it is, so its resource fails for it. */
    private static boolean cannotHold(JsonNode tags) {
        return tags != null && (!tags.isContainer() || tags.isObject() && tags.size() == 1
                && tags.propertyNames().stream().allMatch(CfnStackTags::calls));
    }

    private static boolean calls(String member) {
        return "Ref".equals(member) || member.startsWith("Fn::");
    }

    /** The property that holds the tags of a resource of {@code type}, or null when it is given none of its stack. */
    private static String holder(String type) {
        return property(type).map(property -> property.property().split("/")[2]).orElse(null);
    }

    /** The member with the tags in each entry of {@link #holder}, or null where that property is the tags. */
    private static String member(String type) {
        String[] steps = property(type).map(property -> property.property().split("/")).orElseThrow();
        return steps.length == 3 ? null : steps[steps.length - 1];
    }

    /** How a resource of {@code type} is given the tags of its stack, or empty when it is given none. */
    private static Optional<Tags> property(String type) {
        return LEFT_OUT.containsKey(type) ? Optional.empty()
                : CfnHandlerPermissions.tags(type).filter(tags -> tags.form() != TagForm.OTHER);
    }

    /**
     * {@code stackTags} without those that would not be the text they are among a template's: a dynamic reference is
     * replaced by the secret it names, and a tag called as an intrinsic function is calls it. Neither is a tag AWS
     * documents a stack to take ("any alphanumeric characters or spaces",
     * https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/cfn-console-create-stack.html). Nor is one passed on
     * whose key only AWS may give, which would pass for CloudFormation's own, or that asks Floci for an ID, which no two
     * resources can have.
     */
    private static Map<String, String> passedOn(Map<String, String> stackTags) {
        Map<String, String> passedOn = new TreeMap<>();
        stackTags.forEach((key, value) -> {
            if (ReservedTagKeys.isReserved(key) || key.startsWith(ReservedTags.RESERVED_PREFIX)
                    || ReservedTags.DEPRECATED_API_GATEWAY_CUSTOM_ID_KEY.equals(key)
                    || calls(key)
                    || CfnDynamicReferences.holdsDynamicReference(key)
                    || CfnDynamicReferences.holdsDynamicReference(value)) {
                LOG.debugv("The tag {0} of a stack is not given to its resources", key);
            } else {
                passedOn.put(key, value);
            }
        });
        return passedOn;
    }

    private static ObjectNode copy(JsonNode properties) {
        ObjectNode copy = JsonNodeFactory.instance.objectNode();
        return properties == null ? copy : copy.setAll((ObjectNode) properties);
    }

    /** What {@code node} is once the template's conditions chose, or null for none, as with {@code AWS::NoValue}. */
    private static JsonNode shape(JsonNode node, CloudFormationTemplateEngine engine) {
        JsonNode shape = engine == null || node == null ? node : engine.resolvePropertyShape(node);
        return shape == null || shape.isNull() || shape.isMissingNode() ? null : shape;
    }

    private static JsonNode member(JsonNode node, String name, CloudFormationTemplateEngine engine) {
        JsonNode shape = shape(node, engine);
        return shape == null ? null : shape(shape.get(name), engine);
    }

    /** The text {@code node} resolves to, or null where it does not, which the provisioner reports. */
    private static String text(JsonNode node, CloudFormationTemplateEngine engine) {
        if (node == null) {
            return null;
        }
        try {
            return JsonNodes.asText(engine == null ? node : engine.resolveNode(node), null);
        } catch (RuntimeException e) {
            LOG.debugv("The key of a tag cannot be resolved: {0}", e.getMessage());
            return null;
        }
    }
}
