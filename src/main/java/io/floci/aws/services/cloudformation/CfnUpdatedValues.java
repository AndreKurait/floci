package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Grant;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Need;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Work;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The values an update gives the members of its requests that condition keys read ({@link Need#changed}) or that name
 * what it adds or takes away ({@link Need#added}, {@link Need#taken}). Only what it changes is among them: whether a
 * handler also sends what stays as it is, no source says.
 */
public final class CfnUpdatedValues {

    static final CfnUpdatedValues NONE = new CfnUpdatedValues(property -> null, property -> null,
            property -> null, false);

    private static final String BEFORE = "before";
    private static final String AFTER = "after";

    private final Function<String, JsonNode> before;
    private final Function<String, JsonNode> after;
    /** The value of a property, or of the part of one, that the update leaves as it is. */
    private final Function<String, JsonNode> held;
    private final boolean again;
    /** The property whose change is asked for, or null where that is not told. */
    private final String asked;
    private final Function<Need, CfnRequestTags.Keys> tags;

    /**
     * @param before the value the resource has of a property, or of the part of one, that the update writes
     * @param after  the one the update gives it
     * @param held   the one the resource has of a property that the update does not write
     * @param again  whether those are written again that did not change
     */
    public CfnUpdatedValues(Function<String, JsonNode> before, Function<String, JsonNode> after,
                            Function<String, JsonNode> held, boolean again) {
        this(before, after, held, again, null, need -> CfnRequestTags.Keys.UNKNOWN);
    }

    /** The same where nothing is known of what the update does not write. */
    public CfnUpdatedValues(Function<String, JsonNode> before, Function<String, JsonNode> after, boolean again) {
        this(before, after, property -> null, again);
    }

    private CfnUpdatedValues(Function<String, JsonNode> before, Function<String, JsonNode> after,
                             Function<String, JsonNode> held, boolean again, String asked,
                             Function<Need, CfnRequestTags.Keys> tags) {
        this.before = before;
        this.after = after;
        this.held = held;
        this.again = again;
        this.asked = asked;
        this.tags = tags;
    }

    /** What an update gives the requests that do {@code work}, giving tags or taking some, which are {@code tags}. */
    static CfnUpdatedValues of(CfnRequestTags tags, Work work) {
        return new CfnUpdatedValues(NONE.before, NONE.after, NONE.held, false, null, need -> tags.of(need, work));
    }

    /** The condition keys of the tags in the request of {@code need}. */
    CfnRequestTags.Keys tags(Need need) {
        return tags.apply(need);
    }

    /** The same for the requests that change {@code property}: one that takes one attribute has no other's. */
    CfnUpdatedValues of(String property) {
        return new CfnUpdatedValues(before, after, held, again, property, tags);
    }

    /** The same for a request that makes what the resource did not have, which is given all its values. */
    CfnUpdatedValues ofFirst() {
        return new CfnUpdatedValues(name -> null, after, held, again, asked, tags);
    }

    /** What the rollback of an update gives, of which {@link #undo} kept {@code kept}, or null for nothing. */
    public static CfnUpdatedValues undoing(String kept) {
        if (kept == null) {
            return NONE;
        }
        JsonNode values = JacksonConfig.jsonMapper().readTree(kept);
        return new CfnUpdatedValues(property -> values.path(property).get(BEFORE),
                property -> values.path(property).get(AFTER), property -> values.path(property).get(AFTER), false);
    }

    /**
     * What {@link #undoing} needs of a resource of {@code resourceType} to put its values back, or null for nothing. A
     * secret is not kept, so putting one back is asked for without its value. A property that had none is kept where
     * the request that takes it away again gives a condition key the value it has without one. What the update takes
     * away whole is made again, with all the values it had. What it leaves as it is is kept where the request has it
     * all the same.
     */
    public String undo(String resourceType) {
        ObjectNode kept = JacksonConfig.jsonMapper().createObjectNode();
        CfnUpdatedValues reversed = new CfnUpdatedValues(after, before, again);
        Set<String> gone = CfnHandlerRequests.changing(resourceType).stream().filter(reversed::givesFirst)
                .flatMap(need -> need.with().stream()).filter(property -> isOn(before.apply(property)))
                .collect(Collectors.toSet());
        gone.forEach(property -> kept.putObject(property).set(AFTER, before.apply(property)));
        Set<String> anew = gone.stream().map(CfnPropertyValues::property).collect(Collectors.toSet());
        CfnHandlerRequests.changing(resourceType).stream().flatMap(Need::changing)
                .map(CfnHandlerRequests::whole).distinct()
                .filter(property -> !CfnHandlerRequests.secret(resourceType, property)).forEach(property -> {
                    JsonNode prior = before.apply(property);
                    JsonNode current = again || anew.contains(CfnPropertyValues.property(property)) ? null
                            : after.apply(property);
                    if (!isValue(prior) && isValue(current) && isDefaulted(resourceType, property)) {
                        kept.putObject(property).set(BEFORE, current);
                    } else if (isValue(prior) && !prior.equals(current)) {
                        ObjectNode undone = kept.putObject(property).set(AFTER, prior);
                        if (isValue(current)) {
                            undone.set(BEFORE, current);
                        }
                    }
                });
        CfnHandlerRequests.changing(resourceType).stream()
                .flatMap(need -> need.kept().stream().map(need.changed()::get)).map(CfnHandlerRequests::whole)
                .filter(property -> !kept.has(property) && !CfnHandlerRequests.secret(resourceType, property))
                .filter(property -> isValue(held.apply(property))).distinct()
                .forEach(property -> kept.putObject(property).set(BEFORE, held.apply(property))
                        .set(AFTER, held.apply(property)));
        return kept.isEmpty() ? null : kept.toString();
    }

    private static boolean isDefaulted(String resourceType, String property) {
        return CfnHandlerRequests.changing(resourceType).stream().anyMatch(need -> !IamConditionContextResolver
                .defaultedKeys(need.call(), need.changed().entrySet().stream()
                        .filter(read -> CfnHandlerRequests.whole(read.getValue()).equals(property))
                        .map(Map.Entry::getKey).toList()).isEmpty());
    }

    /**
     * The condition keys that have a value of their own on the request of {@code need} without their member, where the
     * update leaves the property that gives it as it is: the request may have it. One taken away has that value.
     */
    List<String> unchangedDefaults(Need need) {
        return IamConditionContextResolver.defaultedKeys(need.call(), need.changed().entrySet().stream()
                .filter(read -> !need.kept().contains(read.getKey())
                        || !isValue(held.apply(CfnHandlerRequests.whole(read.getValue()))))
                .filter(read -> same(read(before, read.getKey(), CfnHandlerRequests.whole(read.getValue())),
                        read(after, read.getKey(), CfnHandlerRequests.whole(read.getValue()))))
                .map(Map.Entry::getKey).toList());
    }

    /**
     * Whether the update gives the resource the first of what the request of {@code need} changes, so that another
     * request makes it, as the webhook of a project that has none.
     */
    boolean givesFirst(Need need) {
        return !again && need.with().stream().map(before).noneMatch(CfnUpdatedValues::isOn)
                && need.with().stream().map(after).anyMatch(CfnUpdatedValues::isOn);
    }

    private static boolean isOn(JsonNode value) {
        return isValue(value) && !CfnPropertyValues.isOff(value);
    }

    /**
     * Whether a request gives {@code property}, or the part of one, a value that a condition key reads or it names, or
     * makes what the resource did not have.
     */
    public boolean gives(String resourceType, String property) {
        String whole = CfnPropertyValues.property(property);
        return CfnHandlerRequests.changing(resourceType).stream()
                .anyMatch(need -> need.added().values().stream().anyMatch(named -> CfnPropertyValues.property(named)
                        .equals(whole) && !added(named).isEmpty())
                        || givesFirst(need) && need.with().stream().map(CfnPropertyValues::property).anyMatch(whole::equals)
                        || CfnHandlerRequests.entries(resourceType, whole, need.action()) != Grant.DROP
                        && need.changed().entrySet().stream()
                                .anyMatch(read -> CfnPropertyValues.property(read.getValue()).equals(whole)
                                        && given(resourceType, need, read.getKey(),
                                                CfnHandlerRequests.whole(read.getValue())) != null));
    }

    /**
     * A request of an update.
     *
     * @param absent the condition keys it is known not to have
     */
    record Request(ObjectNode body, List<String> absent) {
    }

    /**
     * The request {@code body} of {@code need} with each member it is known to have: one for each entry that is new or
     * changed of a list whose entries are in requests of their own, as the inventories of a bucket, and one for each
     * attribute that the property asked for gives where a request takes one.
     */
    Stream<Request> requests(ObjectNode body, String resourceType, Need need) {
        if (need.oneOf() == null || asked == null) {
            return entries(body, resourceType, need).flatMap(request -> naming(request, need))
                    .map(request -> new Request(request, List.of()));
        }
        List<String> own = need.changed().entrySet().stream()
                .filter(read -> CfnPropertyValues.property(read.getValue()).equals(asked)).map(Map.Entry::getKey)
                .toList();
        List<Request> requests = new ArrayList<>();
        for (String member : own) {
            JsonNode value = given(resourceType, need, member, need.changed().get(member));
            if (value != null) {
                ObjectNode request = body.deepCopy();
                CfnHandlerRequests.add(request, member, value);
                requests.add(new Request(request, absent(need, List.of(member))));
            }
        }
        // What one that takes a value away sends instead is not known.
        return requests.isEmpty() ? Stream.of(new Request(body, absent(need, own))) : requests.stream();
    }

    /** The condition keys of the attributes other than {@code members}, each named as the member that gives it. */
    private static List<String> absent(Need need, List<String> members) {
        return need.changed().keySet().stream().filter(member -> !members.contains(member))
                .map(member -> need.oneOf() + member.split("\\.", 2)[0]).toList();
    }

    private Stream<ObjectNode> entries(ObjectNode body, String resourceType, Need need) {
        need.changed().forEach((member, property) -> CfnHandlerRequests.add(body, member, property, whole -> {
            JsonNode value = given(resourceType, need, member, whole);
            return value == null && need.kept().contains(member) ? read(held, member, whole) : value;
        }));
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

    /** The requests of {@code need}, all as {@code body}, which each name one thing that it adds or takes away. */
    private Stream<ObjectNode> naming(ObjectNode body, Need need) {
        List<ObjectNode> named = List.of(body);
        for (Map.Entry<String, String> member : need.added().entrySet()) {
            named = CfnHandlerRequests.naming(named, member.getKey(), added(member.getValue()));
        }
        for (Map.Entry<String, String> member : need.taken().entrySet()) {
            named = CfnHandlerRequests.naming(named, member.getKey(), taken(member.getValue()));
        }
        return named.stream();
    }

    /** What is named by the entries of {@code property} that are new or have another value, or by a structure. */
    private List<JsonNode> added(String property) {
        String whole = CfnHandlerRequests.whole(property);
        List<JsonNode> prior = again || whole.equals(property) && property.contains("/") ? List.of()
                : entries(before.apply(whole));
        return CfnHandlerRequests.named(property, entries(after.apply(whole)).stream()
                .filter(entry -> !prior.contains(entry)));
    }

    /** What the entries of {@code property}, or a structure, named and name no more. */
    private List<JsonNode> taken(String property) {
        String whole = CfnHandlerRequests.whole(property);
        List<JsonNode> kept = CfnHandlerRequests.named(property, entries(after.apply(whole)).stream());
        return CfnHandlerRequests.named(property, entries(before.apply(whole)).stream()).stream()
                .filter(name -> !kept.contains(name)).toList();
    }

    private static List<JsonNode> entries(JsonNode value) {
        ArrayNode entries = CfnPropertyValues.entries(value);
        return entries == null ? List.of() : entries.valueStream().toList();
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
