package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Grant;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Need;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Work;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.Needed;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

/**
 * Whether the stack operation being run may have a resource handler do its work: its role, or without one its caller,
 * needs the action the handler cannot do without, or at least one of those it needs one of
 * ({@link CfnHandlerRequests#needs}). It is asked for the resource as far as the template and the stack's record name
 * it. A schema lists every permission a handler may need and not the requests it makes, so what nothing here tells, the
 * rest of an ARN or the value of a condition key, never refuses: a stack AWS lets through is let through. A provisioner
 * that knows its own request asks for that one beside it ({@link CfnResourceAccess#require}).
 *
 * <p>A create with tags needs an action that tags too, as its handler has to apply every property. The stack's own tags
 * do not ask for it: "The propagation of stack-level tags to resources, including tags with the aws: prefix, varies by
 * resource type"
 * (<a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-resource-tags.html">
 * CloudFormation resource tagging</a>). So a tag of the stack alone may be in the request or not, and one neither the
 * template nor the stack has is not in it.
 *
 * <p>An update needs an action that writes each property it changes, and one that it does not change needs none. A
 * property that says who may use the resource, as a key's policy does, takes an action of its own beside what the rest
 * needs ({@link CfnHandlerRequests#granting}), another one to give it than to take it away. A create needs the action
 * of a property that its own request does not take ({@link CfnHandlerRequests#creating}), but not for a value the
 * resource may have without it: AWS does not say whether the handler makes a request for a switch or a plain value.
 */
public final class CfnHandlerAccess {

    /**
     * What the template said of the primary identifier of the resource where its attributes do not, a JSON object: the
     * user pool of a client, which the request that deletes the client names and no template gives any more.
     */
    public static final String IDENTIFIER_ATTR = "__FlociHandlerIdentifier";

    private static final String HIDDEN_PREFIX = "__Floci";
    /** What a request names a resource by that may be any one. */
    private static final String OPEN = "*";
    private static final String TAG_KEYS = "aws:TagKeys";
    private static final String REQUEST_TAG = "aws:RequestTag/";
    private static final List<String> ANY_TAGS = List.of(REQUEST_TAG + "*", TAG_KEYS);

    private final CfnResourceAccess access;
    private final Predicate<String> asksItself;

    public CfnHandlerAccess(CfnResourceAccess access) {
        this(access, resourceType -> false);
    }

    /** @param asksItself the types whose provisioner requires each of its own requests, for which nothing is here */
    public CfnHandlerAccess(CfnResourceAccess access, Predicate<String> asksItself) {
        this.access = access;
        this.asksItself = asksItself;
    }

    /** Whether anything is checked at all. */
    public boolean enforces() {
        return access.enforces();
    }

    /** Whether anything is checked for {@code resourceType}. */
    public boolean asks(String resourceType) {
        return enforces() && CfnHandlerRequests.hasNeeds(resourceType);
    }

    /**
     * Requires what creating a resource of {@code resourceType} with {@code properties} needs.
     *
     * @param resolve      resolves a value of the template
     * @param stackTagKeys the keys of the stack's own tags, or null when they are not known
     * @throws AwsException {@code AccessDenied} when it is not allowed
     */
    public void requireCreate(String resourceType, JsonNode properties, UnaryOperator<JsonNode> resolve,
                              Set<String> stackTagKeys, String region) {
        List<Need> needs = CfnHandlerRequests.needs(resourceType, Work.CREATE);
        if (needs.isEmpty() || !enforces() || asksItself.test(resourceType)) {
            return;
        }
        Function<String, JsonNode> given = given(properties, resolve);
        Optional<Map<String, String>> tags = CfnHandlerRequests.tags(resourceType, given);
        Map<String, List<String>> known = new HashMap<>(IamConditionContextResolver.requestTagKeys(
                tags.orElse(Map.of())));
        // The stack's tags may be in the request too, so the template's are not every key it has.
        known.remove(TAG_KEYS);
        List<String> open = tags.isEmpty() || stackTagKeys == null ? ANY_TAGS
                : Stream.concat(Stream.of(TAG_KEYS, REQUEST_TAG + "aws:*"),
                        stackTagKeys.stream().map(key -> REQUEST_TAG + key)).toList();
        refuse(anyRefusal(needs, need -> refusal(new Needed(need.action(), need.call(), null, null, List.of(), known,
                need.requestTags() ? open : ANY_TAGS), bodies(need, given), region)));
        Need create = needs.getFirst();
        String call = needs.size() == 1 ? create.call() : null;
        for (String property : CfnHandlerRequests.granting(resourceType)) {
            JsonNode whole = given.apply(CfnPropertyValues.property(property));
            Collection<JsonNode> values = property.contains("/") ? CfnPropertyValues.part(property, whole).values()
                    : Collections.singleton(whole);
            List<Need> granting = CfnHandlerRequests.needs(resourceType, property, Grant.CREATE);
            if (values.stream().anyMatch(value -> gives(value)
                    && granting.stream().noneMatch(need -> value.asString("").equals(need.unless())))) {
                refuse(anyRefusal(granting, need -> refusal(new Needed(create.action(), need.apart() ? null : call,
                        need.action(), null, List.of(), Map.of(), ANY_TAGS), bodies(create, given), region)));
            }
        }
        CfnHandlerRequests.creating(resourceType).forEach((property, own) -> {
            JsonNode value = given.apply(property);
            if (value != null && CfnPropertyValues.sets(value)) {
                refuse(anyRefusal(own, need -> refusal(new Needed(create.action(), need.apart() ? null : call,
                        need.action(), null, List.of(), Map.of(), ANY_TAGS), bodies(create, given), region)));
            }
        });
        if (known.isEmpty() || needs.stream().anyMatch(Need::tagsIncluded)) {
            return;
        }
        refuse(anyRefusal(CfnHandlerRequests.needs(resourceType, Work.TAG), tagging -> refusal(
                new Needed(create.action(), tagging.apart() ? null : call, tagging.action(), null, List.of(), known,
                        open), bodies(create, given), region)));
    }

    /** Whether a property has a value: {@code AWS::NoValue} resolves to nothing, and an empty list is none. */
    private static boolean gives(JsonNode value) {
        return value != null && !value.isNull() && !value.isMissingNode()
                && !(value.isString() && value.stringValue().isEmpty()) && !(value.isArray() && value.isEmpty());
    }

    /**
     * Requires what each of {@code works} needs on the resource the stack knows by {@code physicalId} and
     * {@code attributes}.
     *
     * @throws AwsException {@code AccessDenied} when one of them is not allowed
     */
    public void requireChange(String resourceType, List<Work> works, JsonNode properties,
                              UnaryOperator<JsonNode> resolve, String physicalId, Map<String, String> attributes,
                              String region) {
        for (Work work : works) {
            refuse(refusal(resourceType, needs(resourceType, work), physicalId, attributes,
                    given(properties, resolve), region));
        }
    }

    /**
     * Requires what changing each of {@code written}, properties of the resource, needs, by what is done to it: one of
     * the actions that do, as far as AWS says which ({@link CfnHandlerRequests#writing}).
     *
     * @throws AwsException {@code AccessDenied} when one of them is not allowed
     */
    public void requireWritten(String resourceType, Map<String, List<Grant>> written, JsonNode properties,
                               UnaryOperator<JsonNode> resolve, String physicalId, Map<String, String> attributes,
                               String region) {
        written.entrySet().stream().flatMap(property -> property.getValue().stream()
                        .map(grant -> CfnHandlerRequests.writing(resourceType, property.getKey(), grant))).distinct()
                .forEach(needs -> refuse(refusal(resourceType, new ArrayList<>(needs), physicalId, attributes,
                        given(properties, resolve), region)));
    }

    /**
     * Requires what each of {@code grants}, by the property of the resource that says who may use it, needs beside the
     * rest of the update. Taking a property away needs what gives one or what takes one away, as one who may give the
     * resource another has all it takes, and an entry of a list what takes one away, as giving another leaves it; a
     * property with no action of its own needs none.
     *
     * @throws AwsException {@code AccessDenied} when one of them is not allowed
     */
    public void requireGrants(String resourceType, Map<String, List<Grant>> grants, JsonNode properties,
                              UnaryOperator<JsonNode> resolve, String physicalId, Map<String, String> attributes,
                              String region) {
        grants.forEach((property, each) -> each.forEach(grant -> {
            List<Need> needs = new ArrayList<>(CfnHandlerRequests.needs(resourceType, property, grant));
            if (grant == Grant.TAKE) {
                needs.addAll(CfnHandlerRequests.needs(resourceType, property, Grant.GIVE));
            }
            refuse(refusal(resourceType, needs, physicalId, attributes, given(properties, resolve), region));
        }));
    }

    /**
     * Why {@code work} on the resource the stack knows by {@code physicalId} and {@code attributes} is not allowed, or
     * empty when it is.
     */
    public Optional<String> refusal(String resourceType, Work work, String physicalId, Map<String, String> attributes,
                                    String region) {
        return refusal(resourceType, needs(resourceType, work), physicalId, attributes, property -> null, region);
    }

    private static List<Need> needs(String resourceType, Work work) {
        List<Need> needs = new ArrayList<>(CfnHandlerRequests.needs(resourceType, work));
        if (work == Work.UNTAG) {
            // A service that puts the tags of a resource as a whole takes one away by putting the others.
            needs.addAll(CfnHandlerRequests.needs(resourceType, Work.TAG));
        }
        return needs;
    }

    private Optional<String> refusal(String resourceType, List<Need> needs, String physicalId,
                                     Map<String, String> attributes, Function<String, JsonNode> template,
                                     String region) {
        if (needs.isEmpty() || !enforces() || asksItself.test(resourceType)) {
            return Optional.empty();
        }
        String kept = attributes.get(IDENTIFIER_ATTR);
        JsonNode identifiers = kept == null ? MissingNode.getInstance() : JacksonConfig.jsonMapper().readTree(kept);
        Function<String, JsonNode> properties = property -> Optional.ofNullable(template.apply(property))
                .orElseGet(() -> identifiers.get(property));
        ObjectNode model = JacksonConfig.jsonMapper().createObjectNode();
        attributes.forEach((name, value) -> {
            if (!name.startsWith(HIDDEN_PREFIX)) {
                model.put(name, value);
            }
        });
        List<String> identifier = CfnHandlerRequests.identifier(resourceType);
        Map<String, String> identified = physicalId == null ? Map.of()
                : identified(identifier, physicalId, model, properties);
        // A physical ID of several parts may have the ARN of what the resource is part of as one of them.
        Stream<String> parts = physicalId == null ? Stream.empty() : identifier.size() == 1 ? Stream.of(physicalId)
                : Arrays.stream(physicalId.split("\\|"));
        List<String> arns = Stream.concat(parts, model.properties().stream()
                        .map(attribute -> attribute.getValue().asString("")))
                .filter(AwsArnUtils::isArn).distinct().toList();
        Function<String, JsonNode> known = property -> identified.containsKey(property)
                ? JsonNodeFactory.instance.stringNode(identified.get(property))
                : Optional.ofNullable(properties.apply(property)).orElseGet(() -> model.get(property));
        needs.removeIf(need -> on(need, known).filter(arn -> !AwsArnUtils.parse(arn).service()
                .equals(need.action().substring(0, need.action().indexOf(':')))).isPresent());
        return anyRefusal(needs, need -> refusal(new Needed(need.action(), need.call(), null,
                on(need, known).orElse(null), need.apart() ? List.of() : arns, Map.of(), ANY_TAGS),
                bodiesOfHeld(need, known), region));
    }

    /**
     * The requests of {@code need} on a resource the stack has. What names what the resource is part of is open where
     * nothing here tells it: a request without it is on the service's default, as an ECS service on the default
     * cluster, and the stack may have put the resource elsewhere.
     */
    private static List<ObjectNode> bodiesOfHeld(Need need, Function<String, JsonNode> properties) {
        List<ObjectNode> bodies = bodies(need, properties);
        for (String member : RequestResources.defaulted(need.call())) {
            bodies.stream().filter(body -> !body.has(member)).forEach(body -> body.put(member, OPEN));
        }
        return bodies;
    }

    /**
     * What {@code physicalId}, the attributes and the template say of the properties of a primary identifier. Whether a
     * physical ID is the whole identifier is its type's, and the name of a log stream may have the separator in it, so
     * its parts are taken for the properties only where one of them is known too or one is the ARN of the property it
     * is for.
     */
    private static Map<String, String> identified(List<String> properties, String physicalId, ObjectNode attributes,
                                                  Function<String, JsonNode> template) {
        ObjectNode model = JacksonConfig.jsonMapper().createObjectNode();
        for (String property : properties) {
            JsonNode value = attributes.has(property) ? attributes.get(property) : template.apply(property);
            if (value != null) {
                model.set(property, value);
            }
        }
        Map<String, String> identified = CfnHandlerRequests.identified(properties, physicalId, model);
        // Not every physical ID is the type's primary identifier, so an ARN is none for a name and a name none for one.
        identified.entrySet().removeIf(property -> AwsArnUtils.isArn(property.getValue())
                != property.getKey().toLowerCase(Locale.ROOT).endsWith("arn"));
        boolean told = properties.size() == 1 || identified.entrySet().stream().anyMatch(property ->
                model.has(property.getKey()) || AwsArnUtils.isArn(property.getValue()));
        return told ? identified : Map.of();
    }

    /**
     * What {@code properties} say of the primary identifier of a resource of the type, to be kept with one that is made
     * as {@link #IDENTIFIER_ATTR}, or null where that is one property, which the physical ID tells.
     */
    public static String identifier(String resourceType, JsonNode properties, UnaryOperator<JsonNode> resolve) {
        List<String> identifier = CfnHandlerRequests.identifier(resourceType);
        if (identifier.size() < 2) {
            return null;
        }
        ObjectNode found = JacksonConfig.jsonMapper().createObjectNode();
        for (String property : identifier) {
            JsonNode value = given(properties, resolve).apply(property);
            if (value != null && value.isString()) {
                found.set(property, value);
            }
        }
        return found.isEmpty() ? null : found.toString();
    }

    /** The ARN the property {@link Need#on} names gives. */
    private static Optional<String> on(Need need, Function<String, JsonNode> properties) {
        return Optional.ofNullable(need.on()).map(properties).map(value -> value.asString(""))
                .filter(AwsArnUtils::isArn);
    }

    private Optional<String> refusal(Needed needed, List<ObjectNode> bodies, String region) {
        return bodies.stream().flatMap(body -> access.neededRefusal(needed, body, region).stream()).findFirst();
    }

    /**
     * The requests of {@code need} as far as {@code properties} give them: one, or one for each value of a property
     * that lists what a request names one of, as the queues of a policy.
     */
    private static List<ObjectNode> bodies(Need need, Function<String, JsonNode> properties) {
        Map<String, String> members = new HashMap<>(need.members());
        members.putAll(need.conditions());
        Optional<String> listed = need.members().values().stream().filter(property -> lists(properties.apply(property)))
                .findFirst();
        if (listed.isEmpty()) {
            return List.of(CfnHandlerRequests.body(members, properties));
        }
        List<ObjectNode> bodies = new ArrayList<>();
        for (JsonNode value : properties.apply(listed.get())) {
            bodies.add(CfnHandlerRequests.body(members, property -> property.equals(listed.get()) ? value
                    : properties.apply(property)));
        }
        return bodies;
    }

    private static boolean lists(JsonNode value) {
        return value != null && value.isArray() && !value.isEmpty() && value.valueStream().allMatch(JsonNode::isString);
    }

    /** Why none of {@code needs} is allowed, or empty when {@code asked} gives no reason for one or there is none. */
    private static Optional<String> anyRefusal(Collection<Need> needs, Function<Need, Optional<String>> asked) {
        Optional<String> refused = Optional.empty();
        for (Need need : needs) {
            Optional<String> reason = asked.apply(need);
            if (reason.isEmpty()) {
                return reason;
            }
            refused = refused.or(() -> reason);
        }
        List<String> actions = needs.stream().map(Need::action).distinct().toList();
        return actions.size() == 1 ? refused : refused.map(reason -> reason + " At least one of these is needed: "
                + String.join(", ", actions) + ".");
    }

    private static Function<String, JsonNode> given(JsonNode properties, UnaryOperator<JsonNode> resolve) {
        return property -> properties == null || !properties.hasNonNull(property) ? null
                : resolve.apply(properties.get(property));
    }

    private static void refuse(Optional<String> refusal) {
        refusal.ifPresent(reason -> {
            throw CfnResourceAccess.denied(reason);
        });
    }
}
