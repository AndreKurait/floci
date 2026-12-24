package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Need;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Work;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.Needed;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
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
 */
public final class CfnHandlerAccess {

    private static final String HIDDEN_PREFIX = "__Floci";
    private static final String TAG_KEYS = "aws:TagKeys";
    private static final String REQUEST_TAG = "aws:RequestTag/";
    private static final List<String> ANY_TAGS = List.of(REQUEST_TAG + "*", TAG_KEYS);

    private final CfnResourceAccess access;

    public CfnHandlerAccess(CfnResourceAccess access) {
        this.access = access;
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
        if (needs.isEmpty() || !enforces()) {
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
        refuse(anyRefusal(needs, need -> access.neededRefusal(new Needed(need.action(), need.call(), null, null,
                List.of(), known, need.requestTags() ? open : ANY_TAGS), body(need, given), region)));
        if (known.isEmpty() || needs.stream().anyMatch(Need::tagsIncluded)) {
            return;
        }
        Need create = needs.getFirst();
        String call = needs.size() == 1 ? create.call() : null;
        refuse(anyRefusal(CfnHandlerRequests.needs(resourceType, Work.TAG), tagging -> access.neededRefusal(
                new Needed(create.action(), call, tagging.action(), null, List.of(), known, open),
                body(create, given), region)));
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
            refuse(refusal(resourceType, work, physicalId, attributes, given(properties, resolve), region));
        }
    }

    /**
     * Why {@code work} on the resource the stack knows by {@code physicalId} and {@code attributes} is not allowed, or
     * empty when it is.
     */
    public Optional<String> refusal(String resourceType, Work work, String physicalId, Map<String, String> attributes,
                                    String region) {
        return refusal(resourceType, work, physicalId, attributes, property -> null, region);
    }

    private Optional<String> refusal(String resourceType, Work work, String physicalId,
                                     Map<String, String> attributes, Function<String, JsonNode> properties,
                                     String region) {
        List<Need> needs = new ArrayList<>(CfnHandlerRequests.needs(resourceType, work));
        if (work == Work.UNTAG) {
            // A service that puts the tags of a resource as a whole takes one away by putting the others.
            needs.addAll(CfnHandlerRequests.needs(resourceType, Work.TAG));
        }
        if (needs.isEmpty() || !enforces()) {
            return Optional.empty();
        }
        ObjectNode model = JacksonConfig.jsonMapper().createObjectNode();
        attributes.forEach((name, value) -> {
            if (!name.startsWith(HIDDEN_PREFIX)) {
                model.put(name, value);
            }
        });
        Map<String, String> identified = physicalId == null ? Map.of()
                : identified(CfnHandlerRequests.identifier(resourceType), physicalId, model);
        List<String> arns = Stream.concat(Stream.ofNullable(physicalId),
                        model.properties().stream().map(attribute -> attribute.getValue().asString("")))
                .filter(AwsArnUtils::isArn).distinct().toList();
        Function<String, JsonNode> known = property -> identified.containsKey(property)
                ? JsonNodeFactory.instance.stringNode(identified.get(property)) : properties.apply(property);
        needs.removeIf(need -> on(need, known).filter(arn -> !AwsArnUtils.parse(arn).service()
                .equals(need.action().substring(0, need.action().indexOf(':')))).isPresent());
        return anyRefusal(needs, need -> access.neededRefusal(new Needed(need.action(), need.call(), null,
                on(need, known).orElse(null), arns, Map.of(), ANY_TAGS), body(need, known), region));
    }

    /**
     * What {@code physicalId} and {@code model} say of the properties of a primary identifier. Whether a physical ID is
     * the whole identifier is its type's, and the name of a log stream may have the separator in it, so its parts are
     * taken for the properties only where the model gives one of them too or one is the ARN of the property it is for.
     */
    private static Map<String, String> identified(List<String> properties, String physicalId, JsonNode model) {
        Map<String, String> identified = CfnHandlerRequests.identified(properties, physicalId, model);
        // Not every physical ID is the type's primary identifier, so an ARN is none for a name and a name none for one.
        identified.entrySet().removeIf(property -> AwsArnUtils.isArn(property.getValue())
                != property.getKey().toLowerCase(Locale.ROOT).endsWith("arn"));
        boolean told = properties.size() == 1 || identified.entrySet().stream().anyMatch(property ->
                model.has(property.getKey()) || AwsArnUtils.isArn(property.getValue()));
        return told ? identified : Map.of();
    }

    /** The ARN the property {@link Need#on} names gives. */
    private static Optional<String> on(Need need, Function<String, JsonNode> properties) {
        return Optional.ofNullable(need.on()).map(properties).map(value -> value.asString(""))
                .filter(AwsArnUtils::isArn);
    }

    /** The request of {@code need} as far as {@code properties} give it. */
    private static ObjectNode body(Need need, Function<String, JsonNode> properties) {
        Map<String, String> members = new HashMap<>(need.members());
        members.putAll(need.conditions());
        return CfnHandlerRequests.body(members, properties);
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
        return needs.size() == 1 ? refused : refused.map(reason -> reason + " At least one of these is needed: "
                + needs.stream().map(Need::action).collect(Collectors.joining(", ")) + ".");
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
