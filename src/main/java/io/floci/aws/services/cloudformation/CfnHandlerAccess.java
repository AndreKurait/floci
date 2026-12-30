package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.TaggingApiActions;
import io.floci.aws.core.common.TaggingApiActions.RequestKeys;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Grant;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Need;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Work;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.Needed;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Whether the stack operation being run may have a resource handler do its work: its role, or without one its caller,
 * needs the action the handler cannot do without, or at least one of those it needs one of
 * ({@link CfnHandlerRequests#needs}). It is asked for the resource as far as the template and the stack's record name
 * it. A schema lists every permission a handler may need and not the requests it makes, so what nothing here tells, the
 * rest of an ARN or the value of a condition key, never refuses: a stack AWS lets through is let through. A provisioner
 * that knows its own request asks for that one beside it ({@link CfnResourceAccess#require},
 * {@link #requireCreateRequest}).
 *
 * <p>A create with tags needs an action that tags too, as its handler has to apply every property. The tags of the
 * stack that Floci gives the resource are among its properties here ({@link CfnStackTags}). Whether the request has
 * another tag of the stack, or one of CloudFormation's own, is not known: "The propagation of stack-level tags to
 * resources, including tags with the aws: prefix, varies by resource type"
 * (<a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-resource-tags.html">
 * CloudFormation resource tagging</a>). So such a tag asks for nothing and may be in the request or not, and one that
 * neither the template nor the stack has is not in it. The request that gives tags in an update has those that are new
 * or have another value, and the one that takes some away names those ({@link CfnRequestTags}).
 *
 * <p>An update needs an action that writes each property it changes, and one that it does not change needs none. A
 * property that says who may use the resource, as a key's policy does, takes an action of its own beside what the rest
 * needs ({@link CfnHandlerRequests#granting}), another one to give it than to take it away. Where the update's own
 * request gives it, as that of an ECR creation template does its policy, a change of it needs that request's action as
 * well ({@link CfnHandlerRequests#writtenBeside}). A create needs the action of a property that its own request does not
 * take ({@link CfnHandlerRequests#creating}), but not for a value the resource may have without it: AWS does not say
 * whether the handler makes a request for a switch or a plain value.
 */
public final class CfnHandlerAccess {

    /**
     * What the template said of the properties that the request to delete the resource names it by, a JSON object: the
     * user pool of a client, which no template gives any more then.
     */
    public static final String IDENTIFIER_ATTR = "__FlociHandlerIdentifier";

    private static final String HIDDEN_PREFIX = "__Floci";
    /** What a request names a resource by that may be any one. */
    private static final String OPEN = "*";
    /** Stands for the property with the name of a resource whose template gives it none. */
    private static final String GENERATED = "generated name";
    private static final String TAG_KEYS = CfnResourceAccess.TAG_KEYS;
    private static final String REQUEST_TAG = CfnRequestTags.REQUEST_TAG;
    /** What the template says of the resource where the template is not at hand, as on a rollback. */
    private static final Function<String, JsonNode> UNTOLD = property -> null;
    private static final List<String> ANY_TAGS = CfnRequestTags.ANY;
    /** The properties of an API with its OpenAPI definition. */
    private static final List<String> API_DOCUMENT = List.of("Body", "BodyS3Location");
    /** The properties of an Auto Scaling group that name a launch template. */
    private static final List<String> LAUNCH_TEMPLATES = List.of("LaunchTemplate", "MixedInstancesPolicy");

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
        requireCreate(resourceType, properties, resolve, stackTagKeys, region, null);
    }

    /**
     * As {@link #requireCreate(String, JsonNode, UnaryOperator, Set, String)}, of a resource that gets {@code name}
     * where its template gives it none: AWS checks the request under the name it is made with. A type whose requests
     * are on no ARN with its name needs nothing more than without one.
     *
     * @param name the name the stack generated, or null while there is none, which leaves it open
     * @throws AwsException {@code AccessDenied} when it is not allowed
     */
    public void requireCreate(String resourceType, JsonNode properties, UnaryOperator<JsonNode> resolve,
                              Set<String> stackTagKeys, String region, String name) {
        List<Need> needs = CfnHandlerRequests.needs(resourceType, Work.CREATE);
        if (needs.isEmpty() || !enforces() || asksItself.test(resourceType)) {
            return;
        }
        Function<String, JsonNode> given = template(resourceType, properties, resolve);
        needs = making(needs, given);
        if (name == null) {
            requireMaking(resourceType, needs, given, stackTagKeys, region);
            return;
        }
        Set<String> unnamed = new HashSet<>();
        List<Need> naming = naming(resourceType, needs, given, unnamed);
        if (!unnamed.isEmpty()) {
            JsonNode generated = JsonNodeFactory.instance.stringNode(name);
            requireMaking(resourceType, naming, property -> unnamed.contains(property) ? generated
                    : given.apply(property), stackTagKeys, region);
        }
    }

    /** Requires what one of {@code needs}, those of a create, needs with what {@code given} gives each property. */
    private void requireMaking(String resourceType, List<Need> needs, Function<String, JsonNode> given,
                               Set<String> stackTagKeys, String region) {
        Optional<Map<String, String>> tags = CfnHandlerRequests.tags(resourceType, given);
        Map<String, List<String>> known = IamConditionContextResolver.requestTagKeys(tags.orElse(Map.of()));
        List<String> open = tags.isEmpty() ? ANY_TAGS : openTags(stackTagKeys);
        refuse(resourceType, null, anyRefusal(needs, need -> refusal(new Needed(need.action(), need.call(), null, null, List.of(),
                tagged(known, need.requestTags()), mayHave(need, open, given)), bodiesOfNew(need, given, region),
                region)));
        Need create = needs.getFirst();
        String call = needs.size() == 1 ? create.call() : null;
        refuse(resourceType, call, besideRefusal(call, bodies(create, given), region));
        for (String property : CfnHandlerRequests.granting(resourceType)) {
            JsonNode value = given.apply(CfnPropertyValues.property(property));
            JsonNode whole = value == null ? CfnHandlerRequests.missing(resourceType, property) : value;
            Collection<JsonNode> values = property.contains("/") ? CfnPropertyValues.part(property, whole).values()
                    : Collections.singleton(whole);
            List<Need> granting = CfnHandlerRequests.needs(resourceType, property, Grant.CREATE);
            if (values.stream().anyMatch(each -> gives(each)
                    && granting.stream().noneMatch(need -> isDefault(each, need.unless())))) {
                refuse(resourceType, null, anyRefusal(granting, need -> refusal(create, need, call, given, region)));
            }
        }
        CfnHandlerRequests.creating(resourceType).forEach((property, own) -> {
            JsonNode value = given.apply(property);
            if (value != null && CfnPropertyValues.sets(value)) {
                refuse(resourceType, null, anyRefusal(own, need -> refusal(create, need, call, given, region)));
            }
        });
        // Tags that cannot be read, as two of one key, are tags too.
        if (tags.isPresent() && known.isEmpty() || needs.stream().anyMatch(Need::tagsIncluded)) {
            return;
        }
        refuse(resourceType, create.action(), anyRefusal(CfnHandlerRequests.needs(resourceType, Work.TAG), tagging -> refusal(
                new Needed(create.action(), tagging.apart() ? null : call, tagging.action(), null, List.of(),
                        tagged(known, TaggingApiActions.requestKeys(tagging.action()).filter(RequestKeys::tagKeys)
                                .isPresent()), open), bodies(create, given), region)));
    }

    /**
     * {@code needs} with {@link #GENERATED} giving each member that has the name of the resource and that
     * {@code given} has no value for. It is added to {@code unnamed}, and so are the properties that would give those.
     */
    private static List<Need> naming(String resourceType, List<Need> needs, Function<String, JsonNode> given,
                                     Set<String> unnamed) {
        List<String> identifier = CfnHandlerRequests.identifier(resourceType);
        List<Need> naming = new ArrayList<>();
        for (Need need : needs) {
            Map<String, String> members = need.members();
            Set<String> identifying = members.entrySet().stream().filter(member ->
                    identifier.contains(member.getValue())).map(Map.Entry::getKey).collect(Collectors.toSet());
            // The name is that of a member no property gives only where no other member is left for it.
            boolean elsewhere = identifying.stream().anyMatch(member -> isBlank(given.apply(members.get(member))));
            List<String> names = RequestResources.ownNames(need.call(), members::containsKey, identifying::contains)
                    .stream().filter(member -> members.containsKey(member)
                            ? isBlank(given.apply(members.get(member))) : !elsewhere).toList();
            if (!names.isEmpty()) {
                unnamed.add(GENERATED);
                names.stream().map(members::get).filter(Objects::nonNull).forEach(unnamed::add);
            }
            naming.add(names.isEmpty() ? need : need.naming(names, GENERATED));
        }
        return naming;
    }

    /**
     * The condition keys {@code known} of the tags the resource gets, with their own keys as {@code aws:TagKeys} where
     * the action takes that. The request may have others, as CloudFormation's own tags, so those are not every one.
     */
    private static Map<String, List<String>> tagged(Map<String, List<String>> known, boolean takesTagKeys) {
        Map<String, List<String>> tagged = new HashMap<>(known);
        if (!takesTagKeys) {
            tagged.remove(TAG_KEYS);
        } else if (tagged.containsKey(TAG_KEYS)) {
            tagged.put(IamPolicyEvaluator.OPEN_VALUES, List.of(TAG_KEYS));
        }
        return tagged;
    }

    /**
     * Why an action that every request for {@code call} needs on any resource beside its own is not allowed
     * ({@link IamAuthorizedActions.Companion#always}), as it is of the request made directly: making a backup vault
     * needs {@code backup-storage:MountCapsule}.
     */
    private Optional<String> besideRefusal(String call, List<ObjectNode> bodies, String region) {
        return call == null ? Optional.empty() : IamAuthorizedActions.companions(call).stream()
                .filter(companion -> companion.always() && companion.anyResource() && companion.actingOn().isEmpty())
                .flatMap(companion -> bodies.stream().flatMap(body ->
                        access.actionRefusal(companion.action(), call, body, region).stream()))
                .findFirst();
    }

    /**
     * Requires what the Query {@code request} for {@code operation}, which creates a resource of a stack, needs when it
     * is made directly in {@code region}. The provisioner gives the whole of it but for the tags of the stack, which
     * may be in it too.
     *
     * @param stackTagKeys the keys of the stack's own tags, or null when they are not known
     * @throws AwsException {@code AccessDenied} when it is not allowed
     */
    public void requireCreateRequest(String operation, SentRequest request, Set<String> stackTagKeys,
                                     String region) {
        access.requireForm(operation, request, openTags(stackTagKeys), region);
    }

    /** The condition keys of the tags a create may have beside those the template gives the resource. */
    private static List<String> openTags(Set<String> stackTagKeys) {
        return stackTagKeys == null ? ANY_TAGS : Stream.concat(Stream.of(TAG_KEYS, REQUEST_TAG + "aws:*"),
                stackTagKeys.stream().map(key -> REQUEST_TAG + key)).toList();
    }

    /** Whether {@code value} is what the resource is made with anyway, {@code false} also as a structure that is off. */
    private static boolean isDefault(JsonNode value, String unless) {
        return (value.isValueNode() ? value.asString("") : value.toString()).equals(unless)
                || "false".equals(unless) && CfnPropertyValues.isOff(value);
    }

    /** A request for {@code operation}, which AWS authorizes as {@code action}, known by its body alone. */
    public static Needed request(String action, String operation) {
        return request(action, operation, Map.of());
    }

    /** The same for one that has the condition keys {@code known} beside those its body gives it. */
    public static Needed request(String action, String operation, Map<String, List<String>> known) {
        return new Needed(action, operation, null, null, List.of(), known, ANY_TAGS);
    }

    /**
     * Requires what one of {@code requests} with the JSON {@code body} needs, where AWS does not say which of them the
     * handler makes.
     *
     * @throws AwsException {@code AccessDenied} when none is allowed
     */
    public void requireOneOf(List<Needed> requests, JsonNode body, String region) {
        if (!enforces()) {
            return;
        }
        Optional<String> refused = Optional.empty();
        for (Needed request : requests) {
            Optional<String> reason = access.neededRefusal(request, body, region);
            if (reason.isEmpty()) {
                return;
            }
            refused = refused.or(() -> reason);
        }
        refuse(null, null, refused);
    }

    /** The keys the request of {@code need} may have beside those it is known to, {@code tags} among them. */
    private static List<String> mayHave(Need need, List<String> tags, Function<String, JsonNode> given) {
        List<String> open = new ArrayList<>(need.requestTags() ? tags : ANY_TAGS);
        if (CfnHandlerRequests.makesBucket(need.call())) {
            // The Region a bucket's create names is known from the stack's, and so is that it names none.
            open.add(IamPolicyEvaluator.NOT_OPEN + CfnHandlerRequests.BUCKET_REGION);
        }
        if ("apigateway:CreateRestApi".equals(need.call()) && API_DOCUMENT.stream().map(given)
                .anyMatch(CfnHandlerAccess::gives)) {
            // The API is imported then, and its OpenAPI definition may say what the properties do not.
            open.add("apigateway:Request/DisableExecuteApiEndpoint");
        }
        if ("autoscaling:CreateAutoScalingGroup".equals(need.call())
                && LAUNCH_TEMPLATES.stream().map(given).noneMatch(CfnHandlerAccess::gives)) {
            // A group of a launch configuration names no template: "attempt to use a launch configuration instead, the
            // action fails", under a policy on the template's version.
            open.add(IamPolicyEvaluator.NOT_OPEN + "autoscaling:LaunchTemplateVersionSpecified");
        }
        if ("transfer:CreateServer".equals(need.call()) && !gives(given.apply("Domain"))) {
            // AWS's handler sends a default for the protocols, the endpoint type and the security policy of a template
            // without them, which the provisioner asks for, and none for the domain.
            open.add(IamPolicyEvaluator.NOT_OPEN + "transfer:RequestServerDomain");
        }
        open.addAll(CfnHandlerRequests.leftOut(need.call(), need.conditions(), given));
        return open;
    }

    /**
     * Why {@code need}, a further request for a resource that {@code create} makes, is not allowed: on that resource, or
     * on what {@code given} says that it names beside it, as the volume to attach to an instance, or instead.
     *
     * @param call the operation {@code create} calls, or null where it may be one of several
     */
    private Optional<String> refusal(Need create, Need need, String call, Function<String, JsonNode> given,
                                     String region) {
        Needed own = new Needed(need.action(), need.call(), null, null, List.of(), Map.of(), ANY_TAGS, null,
                need.apart());
        List<ObjectNode> named = need.apart() ? bodies(need, given)
                : List.of(JacksonConfig.jsonMapper().createObjectNode());
        for (Map.Entry<String, String> member : need.added().entrySet()) {
            ArrayNode entries = CfnPropertyValues.entries(given.apply(CfnHandlerRequests.whole(member.getValue())));
            named = CfnHandlerRequests.naming(named, member.getKey(), entries == null ? List.of()
                    : CfnHandlerRequests.named(member.getValue(), entries.valueStream()));
        }
        if (need.apart()) {
            // Of another resource than the new one, as the version of a function, which its own members name.
            return refusal(own, named, region);
        }
        List<ObjectNode> naming = named.stream().filter(body -> !body.isEmpty()).toList();
        return refusal(further(create, need, call, CfnRequestTags.Keys.UNKNOWN), bodies(create, need, given), region)
                .or(() -> refusal(own, naming, region));
    }

    /** Of the requests that make a resource, those for what {@code given} makes it from, as a snapshot is. */
    private static List<Need> making(List<Need> needs, Function<String, JsonNode> given) {
        Predicate<String> set = property -> isSource(property, given.apply(property));
        Map<Boolean, List<Need>> from = needs.stream().filter(need -> need.without().stream().noneMatch(set)
                        && (need.with().isEmpty() || need.with().stream().anyMatch(set)))
                .collect(Collectors.partitioningBy(need -> !need.with().isEmpty()));
        return from.get(true).isEmpty() ? from.get(false) : from.get(true);
    }

    /** A blank name and a switch that is off are no source, but a snapshot may have the name false. */
    private static boolean isSource(String property, JsonNode value) {
        if (!gives(value)) {
            return false;
        }
        String text = value.asString("a structure");
        return !text.isBlank() && !("UseLatestRestorableTime".equals(property) && "false".equalsIgnoreCase(text));
    }

    /** Whether {@code value} names nothing, as a stack generates the name for one that is blank too. */
    private static boolean isBlank(JsonNode value) {
        return value == null || value.asString("").isBlank();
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
        requireChange(resourceType, works, CfnRequestTags.UNKNOWN, properties, resolve, physicalId, attributes, region);
    }

    /** @param tags those that the works among {@code works} give or take whose requests are about tags */
    public void requireChange(String resourceType, List<Work> works, CfnRequestTags tags, JsonNode properties,
                              UnaryOperator<JsonNode> resolve, String physicalId, Map<String, String> attributes,
                              String region) {
        for (Work work : works) {
            // One action that does both takes tags away by a request of which no table says what it has.
            boolean tagging = (work == Work.TAG || work == Work.UNTAG)
                    && !CfnHandlerRequests.needs(resourceType, work).isEmpty();
            refuse(resourceType, null, refusal(resourceType, needs(resourceType, work), physicalId, attributes,
                    template(resourceType, properties, resolve),
                    tagging ? CfnUpdatedValues.of(tags, work) : CfnUpdatedValues.NONE, region));
        }
    }

    /**
     * Requires what changing each of {@code written}, properties of the resource, needs, by what is done to it: one of
     * the actions that do, as far as AWS says which ({@link CfnHandlerRequests#writing}).
     *
     * @param updated what it gives the condition keys of its requests
     * @throws AwsException {@code AccessDenied} when one of them is not allowed
     */
    public void requireWritten(String resourceType, Map<String, List<Grant>> written, JsonNode properties,
                               UnaryOperator<JsonNode> resolve, String physicalId, Map<String, String> attributes,
                               CfnUpdatedValues updated, String region) {
        written.entrySet().stream().flatMap(property -> property.getValue().stream()
                        .map(grant -> Written.of(property.getKey(),
                                CfnHandlerRequests.writing(resourceType, property.getKey(), grant)))).distinct()
                .forEach(each -> refuse(resourceType, null, refusal(resourceType, new ArrayList<>(each.needs()), physicalId, attributes,
                        template(resourceType, properties, resolve), updated.of(each.property()), region)));
    }

    /**
     * What writes a property, asked for once for all it writes.
     *
     * @param property the one written, where a request takes one attribute, or null
     */
    private record Written(String property, List<Need> needs) {

        static Written of(String property, List<Need> needs) {
            return new Written(needs.stream().anyMatch(need -> need.oneOf() != null) ? property : null, needs);
        }
    }

    /**
     * Requires what each of {@code grants}, by the property of the resource that says who may use it, needs beside the
     * rest of the update. Taking a property away needs what gives one or what takes one away, as one who may give the
     * resource another has all it takes, but for one that {@link CfnHandlerRequests#removes} tells. That needs what
     * takes it away, as an entry of a list does, since giving another leaves it; a property with no action of its own
     * needs none.
     *
     * @param updated what the update gives the condition keys of its requests
     * @throws AwsException {@code AccessDenied} when one of them is not allowed
     */
    public void requireGrants(String resourceType, Map<String, List<Grant>> grants, JsonNode properties,
                              UnaryOperator<JsonNode> resolve, String physicalId, Map<String, String> attributes,
                              CfnUpdatedValues updated, String region) {
        grants.forEach((property, each) -> each.forEach(grant -> {
            List<Need> needs = new ArrayList<>(CfnHandlerRequests.needs(resourceType, property, grant));
            if (grant == Grant.TAKE
                    || grant == Grant.REMOVE && !CfnHandlerRequests.removes(resourceType, property)) {
                needs.addAll(CfnHandlerRequests.needs(resourceType, property, Grant.GIVE));
            }
            CfnUpdatedValues changed = updated.of(property);
            refuse(resourceType, null, refusal(resourceType, needs, physicalId, attributes,
                    template(resourceType, properties, resolve),
                    needs.removeIf(changed::givesFirst) ? changed.ofFirst() : changed, region));
        }));
    }

    /**
     * Why {@code work} on the resource the stack knows by {@code physicalId} and {@code attributes} is not allowed, or
     * empty when it is.
     */
    public Optional<String> refusal(String resourceType, Work work, String physicalId, Map<String, String> attributes,
                                    String region) {
        List<Need> needs = needs(resourceType, work);
        if (work == Work.DELETE) {
            JsonNode kept = kept(resourceType, attributes);
            Predicate<Need> told = need -> need.members().values().stream().allMatch(kept::has);
            // An attachment has one kind of gateway, so what detaches the other kind does nothing to it.
            if (needs.stream().anyMatch(need -> !need.members().isEmpty() && told.test(need))) {
                needs.removeIf(told.negate());
            }
        }
        return refusal(resourceType, needs, physicalId, attributes, UNTOLD, CfnUpdatedValues.NONE, region);
    }

    private static Function<String, JsonNode> template(String resourceType, JsonNode properties,
                                                       UnaryOperator<JsonNode> resolve) {
        return properties == null ? UNTOLD
                : CfnPropertyValues.given(CfnHandlerRequests.settable(resourceType, properties), resolve);
    }

    private static JsonNode kept(String resourceType, Map<String, String> attributes) {
        String kept = attributes.get(IDENTIFIER_ATTR);
        return kept == null ? MissingNode.getInstance()
                : CfnHandlerRequests.settable(resourceType, JacksonConfig.jsonMapper().readTree(kept));
    }

    private static List<Need> needs(String resourceType, Work work) {
        List<Need> needs = new ArrayList<>(CfnHandlerRequests.needs(resourceType, work));
        if (work == Work.UNTAG && needs.isEmpty()) {
            // One action gives the tags and takes them away, as Route 53's ChangeTagsForResource does.
            needs.addAll(CfnHandlerRequests.needs(resourceType, Work.TAG));
        }
        return needs;
    }

    private Optional<String> refusal(String resourceType, List<Need> needs, String physicalId,
                                     Map<String, String> attributes, Function<String, JsonNode> template,
                                     CfnUpdatedValues updated, String region) {
        if (needs.isEmpty() || !enforces() || asksItself.test(resourceType)) {
            return Optional.empty();
        }
        JsonNode kept = kept(resourceType, attributes);
        ObjectNode model = JacksonConfig.jsonMapper().createObjectNode();
        attributes.forEach((name, value) -> {
            if (!name.startsWith(HIDDEN_PREFIX)) {
                model.put(name, value);
            }
        });
        List<String> identifier = CfnHandlerRequests.identifier(resourceType);
        Map<String, String> identified = physicalId == null ? Map.of()
                : identified(identifier, physicalId, model, property -> Optional.ofNullable(template.apply(property))
                        .orElseGet(() -> kept.get(property)));
        // A physical ID of several parts may have the ARN of what the resource is part of as one of them.
        Stream<String> parts = physicalId == null ? Stream.empty() : identifier.size() == 1 ? Stream.of(physicalId)
                : Arrays.stream(physicalId.split("\\|"));
        List<String> arns = Stream.concat(parts, model.properties().stream()
                        .map(attribute -> attribute.getValue().asString("")))
                .filter(AwsArnUtils::isArn).distinct().toList();
        Function<String, JsonNode> known = property -> identified.containsKey(property)
                ? JsonNodeFactory.instance.stringNode(identified.get(property))
                : Stream.of(template, model::get, kept::get).map(told -> told.apply(property)).filter(Objects::nonNull)
                        .findFirst().orElse(null);
        needs.removeIf(need -> on(need, known).filter(arn -> !AwsArnUtils.isArnFor(arn, service(need.action())))
                .isPresent());
        return anyRefusal(needs, need -> refusal(resourceType, need, known, template, arns, updated, region));
    }

    private Optional<String> refusal(String resourceType, Need need, Function<String, JsonNode> known,
                                     Function<String, JsonNode> template, List<String> arns, CfnUpdatedValues updated,
                                     String region) {
        String on = on(need, known).orElse(null);
        List<Need> deletes = CfnHandlerRequests.needs(resourceType, Work.DELETE);
        if (on == null && deletes.size() == 1 && takesArnOfNamed(need, resourceType, deletes.getFirst(), known)
                && arns.stream().noneMatch(arn -> AwsArnUtils.isArnFor(arn, service(need.action())))) {
            // The request deleting the resource takes the name it is known by.
            Need delete = deletes.getFirst();
            return refusal(further(delete, need, delete.call(), updated.tags(need)), bodiesOfHeld(delete, known)
                    .stream().flatMap(body -> updated.requests(body, resourceType, need)), region);
        }
        List<ObjectNode> bodies = bodiesOfHeld(need, known);
        return refusal(new Needed(need.action(), need.call(), null, on, need.apart() ? List.of() : arns,
                updated.tags(need).known(), leftOpen(need, updated, template)), bodies.stream()
                .flatMap(body -> updated.requests(body, resourceType, need)), region)
                .or(() -> heldRefusal(need, bodies, region));
    }

    /**
     * Why another action the request of {@code need} calls for by what the resource it names holds is not allowed
     * ({@link IamAuthorizedActions.Companion#held}), as it is of the request made directly: deleting a domain name that
     * has mutual TLS set up needs {@code apigateway:RemoveCertificateFromDomain}.
     */
    private Optional<String> heldRefusal(Need need, List<ObjectNode> bodies, String region) {
        return need.call() == null ? Optional.empty() : IamAuthorizedActions.companions(need.call()).stream()
                .filter(companion -> companion.held() != null && !companion.action().equals(need.action()))
                // What a list leaves out only the request itself says, which its provisioner asks for.
                .filter(companion -> !companion.replacesHeld())
                .flatMap(companion -> bodies.stream().flatMap(body ->
                        access.actionRefusal(companion.action(), need.call(), body, region).stream()))
                .findFirst();
    }

    /**
     * The keys the request of an update or a deletion may have beside those it is known to. No AWS page says whether
     * the handler of an Auto Scaling group deletes it by force.
     */
    private static List<String> leftOpen(Need need, CfnUpdatedValues updated, Function<String, JsonNode> template) {
        List<String> open = new ArrayList<>(updated.tags(need).open());
        open.addAll(updated.unchangedDefaults(need));
        if (template != UNTOLD) {
            open.addAll(CfnHandlerRequests.leftOut(need.call(), need.changed(), template));
        }
        if ("autoscaling:DeleteAutoScalingGroup".equals(need.call())) {
            open.add("autoscaling:ForceDelete");
        }
        return open;
    }

    private Optional<String> refusal(Needed needed, Stream<CfnUpdatedValues.Request> requests, String region) {
        return requests.flatMap(request -> access.neededRefusal(needed.without(request.absent()), request.body(),
                region).stream()).findFirst();
    }

    /**
     * Whether the request of {@code need} names the resource by its ARN, and only the name in that is known, as the
     * type's identifier or as what {@code delete} names the resource by.
     */
    private static boolean takesArnOfNamed(Need need, String resourceType, Need delete,
                                           Function<String, JsonNode> known) {
        Set<String> names = new HashSet<>(CfnHandlerRequests.identifier(resourceType));
        names.addAll(delete.members().values());
        return !need.apart() && need.members().entrySet().stream().anyMatch(member -> {
            JsonNode value = known.apply(member.getValue());
            return member.getKey().toLowerCase(Locale.ROOT).endsWith("arn") && names.contains(member.getValue())
                    && value != null && !AwsArnUtils.isArn(value.asString(""));
        });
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
     * What {@code properties} say of what the request to delete a resource of the type names it by, for {@link #keep}:
     * empty where the physical ID tells that.
     */
    public static ObjectNode told(String resourceType, JsonNode properties, UnaryOperator<JsonNode> resolve) {
        Set<String> named = CfnHandlerRequests.needs(resourceType, Work.DELETE).stream()
                .flatMap(need -> need.members().values().stream()).collect(Collectors.toCollection(TreeSet::new));
        List<String> identifier = CfnHandlerRequests.identifier(resourceType);
        named.addAll(identifier);
        if (identifier.size() == 1) {
            named.removeAll(identifier);
        }
        ObjectNode told = JacksonConfig.jsonMapper().createObjectNode();
        for (String property : named) {
            JsonNode value = template(resourceType, properties, resolve).apply(property);
            if (value != null && value.isString()) {
                told.set(property, value);
            }
        }
        return told;
    }

    /**
     * Keeps with {@code resource} what its template {@code told}, as {@link #IDENTIFIER_ATTR}. A resource with an ARN
     * of the service that deletes it is named by that, and what its template named may be only what it is part of, as
     * the function of a version is: then no more than its identifier is kept.
     */
    public static void keep(StackResource resource, ObjectNode told) {
        Map<String, String> attributes = resource.getAttributes();
        List<String> services = CfnHandlerRequests.needs(resource.getResourceType(), Work.DELETE).stream()
                .map(need -> service(need.action())).toList();
        Stream<String> names = Stream.concat(Stream.ofNullable(resource.getPhysicalId()), attributes.entrySet().stream()
                .filter(attribute -> !attribute.getKey().startsWith(HIDDEN_PREFIX)).map(Map.Entry::getValue));
        if (names.anyMatch(name -> services.stream().anyMatch(service -> AwsArnUtils.isArnFor(name, service)))) {
            told.retain(CfnHandlerRequests.identifier(resource.getResourceType()));
        }
        if (told.isEmpty()) {
            attributes.remove(IDENTIFIER_ATTR);
        } else {
            attributes.put(IDENTIFIER_ATTR, told.toString());
        }
    }

    /** Has {@code resource} named as {@code previous} was, what it is again after a rollback. */
    public static void keepAs(StackResource resource, StackResource previous) {
        String kept = previous.getAttributes().get(IDENTIFIER_ATTR);
        if (kept == null) {
            resource.getAttributes().remove(IDENTIFIER_ATTR);
        } else {
            resource.getAttributes().put(IDENTIFIER_ATTR, kept);
        }
    }

    /**
     * Whether what {@link #keep} kept leaves open that two resources of a type and physical ID are one entity. An ARN
     * can name what a name does, so one beside a name tells nothing.
     */
    public static boolean mayNameOneEntity(StackResource one, StackResource other) {
        JsonNode second = kept(other.getResourceType(), other.getAttributes());
        return kept(one.getResourceType(), one.getAttributes()).properties().stream().allMatch(property -> {
            String value = property.getValue().asString("");
            String others = second.path(property.getKey()).asString(value);
            return value.equals(others) || AwsArnUtils.isArn(value) != AwsArnUtils.isArn(others);
        });
    }

    private static String service(String action) {
        return action.substring(0, action.indexOf(':'));
    }

    /** The ARN the property {@link Need#on} names gives. */
    private static Optional<String> on(Need need, Function<String, JsonNode> properties) {
        return Optional.ofNullable(need.on()).map(properties).map(value -> value.asString(""))
                .filter(AwsArnUtils::isArn);
    }

    /** What {@code need}, a request of its own, needs on the resource that {@code call}, that of {@code named}, names. */
    private static Needed further(Need named, Need need, String call, CfnRequestTags.Keys tags) {
        return new Needed(named.action(), need.apart() ? null : call, need.action(), null, List.of(), tags.known(),
                tags.open(), need.call(), false);
    }

    private Optional<String> refusal(Needed needed, List<ObjectNode> bodies, String region) {
        return bodies.stream().flatMap(body -> access.neededRefusal(needed, body, region).stream()).findFirst();
    }

    /**
     * The requests of {@code need}, which makes a resource. Its name is open where the template leaves it to
     * CloudFormation: AWS checks the request on what it makes too, not only on what it names beside that.
     */
    private static List<ObjectNode> bodiesOfNew(Need need, Function<String, JsonNode> properties, String region) {
        List<ObjectNode> bodies = bodies(need, properties);
        for (ObjectNode body : bodies) {
            CfnHandlerRequests.addBucketRegion(body, need.call(), region);
            RequestResources.unnamed(need.call(), body).forEach(member ->
                    CfnHandlerRequests.add(body, member, JsonNodeFactory.instance.stringNode(OPEN)));
        }
        return bodies;
    }

    /**
     * The requests of {@code need} as far as {@code properties} give them: one, or one for each value of a property
     * that lists what a request names one of, as the queues of a policy.
     */
    private static List<ObjectNode> bodies(Need need, Function<String, JsonNode> properties) {
        Optional<String> listed = need.members().values().stream().filter(property -> lists(properties.apply(property)))
                .findFirst();
        List<ObjectNode> bodies = new ArrayList<>();
        if (listed.isEmpty()) {
            bodies.add(CfnHandlerRequests.body(need.members(), need.conditions(), properties, properties));
        } else {
            for (JsonNode value : properties.apply(listed.get())) {
                bodies.add(CfnHandlerRequests.body(need.members(), need.conditions(),
                        property -> property.equals(listed.get()) ? value : properties.apply(property), properties));
            }
        }
        bodies.forEach(body -> need.fixed().forEach(body::put));
        return bodies;
    }

    /**
     * The requests of {@code create}, each with what else the condition keys of {@code need}, asked with it, read: one
     * for each entry of a list where {@code need} takes them one by one, as the subscriptions of a topic.
     */
    private static List<ObjectNode> bodies(Need create, Need need, Function<String, JsonNode> properties) {
        List<ObjectNode> bodies = new ArrayList<>();
        for (Function<String, JsonNode> each : CfnHandlerRequests.oneByOne(need.conditions(), properties)) {
            for (ObjectNode body : bodies(create, properties)) {
                CfnHandlerRequests.addConditions(body, need.conditions(), each);
                bodies.add(body);
            }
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

    /** @param operation the call that is refused, or null for the one the refusal names the action of */
    private static void refuse(String resourceType, String operation, Optional<String> refusal) {
        refusal.ifPresent(reason -> {
            throw new CfnRequestRefusedException(resourceType, operation, reason);
        });
    }
}
