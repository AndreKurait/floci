package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Need;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Work;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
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
 */
public final class CfnHandlerAccess {

    private static final String HIDDEN_PREFIX = "__Floci";
    private static final String TAG_KEYS = "aws:TagKeys";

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
     * @param resolve resolves a value of the template
     * @throws AwsException {@code AccessDenied} when it is not allowed
     */
    public void requireCreate(String resourceType, JsonNode properties, UnaryOperator<JsonNode> resolve,
                              String region) {
        refuse(refusal(resourceType, Work.CREATE, given(properties, resolve), List.of(), region));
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
        ObjectNode model = JacksonConfig.jsonMapper().createObjectNode();
        attributes.forEach((name, value) -> {
            if (!name.startsWith(HIDDEN_PREFIX)) {
                model.put(name, value);
            }
        });
        Map<String, String> identified = physicalId == null ? new HashMap<>() : CfnHandlerRequests.identified(
                CfnHandlerRequests.identifier(resourceType), physicalId, model);
        // Not every physical ID is the type's primary identifier, so an ARN is none for a name and a name none for one.
        identified.entrySet().removeIf(property -> AwsArnUtils.isArn(property.getValue())
                != property.getKey().toLowerCase(Locale.ROOT).endsWith("arn"));
        List<String> arns = Stream.concat(Stream.ofNullable(physicalId),
                        model.properties().stream().map(attribute -> attribute.getValue().asString("")))
                .filter(AwsArnUtils::isArn).distinct().toList();
        return refusal(resourceType, work, property -> identified.containsKey(property)
                ? JsonNodeFactory.instance.stringNode(identified.get(property)) : properties.apply(property), arns,
                region);
    }

    /** {@code arns} are those the stack holds of the resource. */
    private Optional<String> refusal(String resourceType, Work work, Function<String, JsonNode> properties,
                                     List<String> arns, String region) {
        List<Need> needs = CfnHandlerRequests.needs(resourceType, work);
        if (needs.isEmpty() || !enforces()) {
            return Optional.empty();
        }
        Map<String, List<String>> tags = Map.of();
        if (work == Work.CREATE && CfnHandlerRequests.tagPointer(resourceType) != null) {
            String[] steps = CfnHandlerRequests.tagPointer(resourceType).split("/");
            ObjectNode model = JacksonConfig.jsonMapper().createObjectNode();
            JsonNode holder = properties.apply(steps[1]);
            if (holder != null) {
                model.set(steps[1], holder);
            }
            tags = new HashMap<>(IamConditionContextResolver.requestTagKeys(
                    CfnHandlerRequests.tags(resourceType, model)));
            // The handler may add the stack's own tags, so the template's are not every key the request has.
            tags.remove(TAG_KEYS);
        }
        Optional<String> refused = Optional.empty();
        for (Need need : needs) {
            Map<String, String> members = new HashMap<>(need.members());
            members.putAll(need.conditions());
            ObjectNode body = CfnHandlerRequests.body(members, properties);
            Optional<String> reason = access.neededRefusal(need.action(), need.call(), body, arns, tags, region);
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
