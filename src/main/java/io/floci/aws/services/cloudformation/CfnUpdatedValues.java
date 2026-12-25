package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Grant;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Need;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.function.Function;
import java.util.stream.Stream;

/**
 * The values an update gives the members of its requests that condition keys read ({@link Need#changed}). Only what it
 * changes is among them: whether a handler also sends what stays as it is, no source says.
 */
public final class CfnUpdatedValues {

    static final CfnUpdatedValues NONE = new CfnUpdatedValues(property -> null, property -> null, false);

    private static final String BEFORE = "before";
    private static final String AFTER = "after";

    private final Function<String, JsonNode> before;
    private final Function<String, JsonNode> after;
    private final boolean again;

    /**
     * @param before the value the resource has of a property, or of the part of one, that the update writes
     * @param after  the one the update gives it
     * @param again  whether those are written again that did not change
     */
    public CfnUpdatedValues(Function<String, JsonNode> before, Function<String, JsonNode> after, boolean again) {
        this.before = before;
        this.after = after;
        this.again = again;
    }

    /** What the rollback of an update gives, of which {@link #undo} kept {@code kept}, or null for nothing. */
    public static CfnUpdatedValues undoing(String kept) {
        if (kept == null) {
            return NONE;
        }
        JsonNode values = JacksonConfig.jsonMapper().readTree(kept);
        return new CfnUpdatedValues(property -> values.path(property).get(BEFORE),
                property -> values.path(property).get(AFTER), false);
    }

    /**
     * What {@link #undoing} needs of a resource of {@code resourceType} to put its values back, or null for nothing. A
     * secret is not kept, so putting one back is asked for without its value.
     */
    public String undo(String resourceType) {
        ObjectNode kept = JacksonConfig.jsonMapper().createObjectNode();
        CfnHandlerRequests.changing(resourceType).stream().flatMap(need -> need.changed().values().stream())
                .map(CfnHandlerRequests::whole).distinct()
                .filter(property -> !CfnHandlerRequests.secret(resourceType, property)).forEach(property -> {
                    JsonNode prior = before.apply(property);
                    JsonNode current = again ? null : after.apply(property);
                    if (isValue(prior) && !prior.equals(current)) {
                        ObjectNode undone = kept.putObject(property).set(AFTER, prior);
                        if (isValue(current)) {
                            undone.set(BEFORE, current);
                        }
                    }
                });
        return kept.isEmpty() ? null : kept.toString();
    }

    /** Whether a request gives {@code property}, or the part of one, a value that a condition key reads. */
    public boolean gives(String resourceType, String property) {
        String whole = CfnPropertyValues.property(property);
        return CfnHandlerRequests.changing(resourceType).stream()
                .filter(need -> CfnHandlerRequests.entries(resourceType, whole, need.action()) != Grant.DROP)
                .anyMatch(need -> need.changed().entrySet().stream()
                        .anyMatch(read -> CfnPropertyValues.property(read.getValue()).equals(whole)
                                && given(resourceType, need, read.getKey(),
                                        CfnHandlerRequests.whole(read.getValue())) != null));
    }

    /**
     * The request {@code body} of {@code need} with each member it is known to have: one for each entry that is new or
     * changed of a list whose entries are in requests of their own, as the inventories of a bucket.
     */
    Stream<ObjectNode> requests(ObjectNode body, String resourceType, Need need) {
        need.changed().forEach((member, property) -> CfnHandlerRequests.add(body, member, property,
                whole -> given(resourceType, need, member, whole)));
        String list = CfnHandlerRequests.listOfRequests(need.changed());
        JsonNode entries = list == null ? null : beside(CfnPropertyValues.entries(after.apply(list)),
                again ? null : CfnPropertyValues.entries(before.apply(list)));
        return entries == null ? Stream.of(body) : CfnHandlerRequests.oneByOne(need.changed(),
                property -> property.equals(list) ? entries : null).stream().map(entry -> {
                    ObjectNode request = body.deepCopy();
                    CfnHandlerRequests.addConditions(request, need.changed(), entry);
                    return request;
                });
    }

    /**
     * What the request of {@code need} gives {@code member}: the new value of a changed property, of a list whose
     * entries are given and taken away by requests of their own those it is about, and null where that is none.
     */
    private JsonNode given(String resourceType, Need need, String member, String property) {
        JsonNode prior = again ? null : read(before, member, property);
        JsonNode current = read(after, member, property);
        if (same(prior, current)) {
            return null;
        }
        Grant entries = CfnHandlerRequests.entries(resourceType, CfnPropertyValues.property(property), need.action());
        return entries == null ? current : entries == Grant.DROP ? beside(prior, current) : beside(current, prior);
    }

    private static JsonNode read(Function<String, JsonNode> values, String member, String property) {
        JsonNode value = values.apply(property);
        return !isValue(value) ? null : CfnHandlerRequests.lists(member) ? CfnPropertyValues.entries(value) : value;
    }

    private static boolean isValue(JsonNode value) {
        return value != null && !value.isNull() && !value.isMissingNode();
    }

    /** Whether both say the same: a list in another order does, and a number or a switch given as text. */
    private static boolean same(JsonNode prior, JsonNode current) {
        if (prior == null || current == null) {
            return prior == current;
        }
        if (prior.isArray() && current.isArray()) {
            return beside(prior, current) == null && beside(current, prior) == null;
        }
        return prior.isValueNode() && current.isValueNode() ? prior.asString("").equals(current.asString(""))
                : prior.equals(current);
    }

    /** What {@code value} has that {@code other} has not, the entries of a list, or null for nothing. */
    private static JsonNode beside(JsonNode value, JsonNode other) {
        if (value == null || !value.isArray() || other == null || !other.isArray()) {
            return value;
        }
        JsonNode rest = JacksonConfig.jsonMapper().createArrayNode().addAll(value.valueStream()
                .filter(entry -> other.valueStream().noneMatch(entry::equals)).toList());
        return rest.isEmpty() ? null : rest;
    }
}
