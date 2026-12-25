package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.cloudformation.CfnHandlerAccess;
import io.floci.aws.services.cloudformation.CfnHandlerRequests;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Grant;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Work;
import io.floci.aws.services.cloudformation.CfnPropertyValues;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CfnUpdatedValues;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges.PropertyChange;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.Needed;
import jakarta.ws.rs.core.MultivaluedMap;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/**
 * What one provision of a resource needs of its handler ({@link CfnHandlerAccess}), asked for before the provisioner
 * runs, and what the provisioner itself asks for once it knows its requests: the handler may need any one of several
 * actions for an update, a request needs its own. The resource remembers what an update needed, as undoing it needs
 * the same and nothing else: a rollback by who made the update is never refused what the update was allowed, but for a
 * former value that a condition key refuses, and one by somebody else is.
 */
public final class CfnHandlerWork {

    /** The {@link Work} the update in flight needed beside what it wrote, comma separated, or {@link #NONE}. */
    static final String WORK_ATTR = "__FlociHandlerWork";
    /** The properties it wrote that take no other action than those that write them, comma separated. */
    static final String WRITTEN_ATTR = "__FlociHandlerWritten";
    /** The properties saying who may use the resource that it gave or took away, comma separated. */
    static final String GRANTS_ATTR = "__FlociHandlerGrants";
    /** What the rollback puts back of the values condition keys read, a JSON object, until the update is done. */
    static final String VALUES_ATTR = "__FlociHandlerValues";
    /** The requests the provisioner asked for in it, a JSON list. */
    static final String CALLS_ATTR = "__FlociHandlerCalls";
    /** The digest of the definition the resource was last imported from, with how it was. */
    private static final String DEFINITION_ATTR = "__FlociHandlerDefinition";
    private static final List<String> NEEDED_ATTRS = List.of(WORK_ATTR, WRITTEN_ATTR, GRANTS_ATTR, VALUES_ATTR,
            CALLS_ATTR);
    /** The update left the resource as it was. */
    static final String NONE = "NONE";
    /** The create failed after it made the resource, which a stack kept with {@code DisableRollback} still holds. */
    private static final String UNFINISHED_ATTR = "__FlociHandlerUnfinished";

    private final CfnResourceAccess access;
    private final CfnHandlerAccess handlers;
    private final CfnResourceProvisioner owner;
    private final boolean restores;
    private boolean asksCreate;
    private boolean writesAll;

    /** @param restores whether the resource is put back by a rollback, which {@link #requireUndo} asked for */
    CfnHandlerWork(CfnResourceAccess access, CfnHandlerAccess handlers, CfnResourceProvisioner owner,
                   boolean restores) {
        this.access = access;
        this.handlers = handlers;
        this.owner = owner;
        this.restores = restores;
    }

    /** The provision gives the resource every property, as the one before it left it half done. */
    void writeAll() {
        writesAll = true;
    }

    boolean writesAll() {
        return writesAll;
    }

    /** Whether {@link #require} decides anything for {@code resourceType}. */
    boolean asks(String resourceType) {
        return !restores && handlers.asks(resourceType);
    }

    /**
     * Requires what this provision needs: a create, a replacement and a create that did not finish among them, what
     * creating the resource takes, and an update what each of the properties it changes takes, so that the right to
     * change one, as a policy or the tags, is none to change another.
     *
     * @param unfinished whether the create of the resource did not finish ({@link #begin})
     * @param recovers   whether the resource is provisioned again whatever changed, as an undo of it failed
     * @return whether there is anything to do. CloudFormation makes no call for a resource none of whose properties
     *         changed, so provisioning it again would undo what was changed outside the stack with nobody asked.
     * @throws io.floci.aws.core.common.AwsException {@code AccessDenied} when it is not allowed
     */
    boolean require(StackResource resource, JsonNode properties, ProvisionContext ctx, boolean unfinished,
                    boolean recovers) {
        String type = resource.getResourceType();
        PropertyChanges changes = ctx.changes(type, properties);
        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), resource.getAttributes());
        if (!ctx.isUpdate() || unfinished || stub || changes.requiresReplacement()) {
            requireCreate(resource, properties, ctx);
            if (ctx.isUpdate() && !stub && changes.requiresReplacement() && CfnReplacementPolicy.deletesInline(type)) {
                requireDelete(resource, ctx);
            }
            if (ctx.isUpdate() && !stub && !changes.requiresReplacement()) {
                resource.getAttributes().put(WORK_ATTR, Work.CREATE.name());
            }
            return true;
        }
        Set<String> written = recovers ? new LinkedHashSet<>(changes.byName().keySet()) : changes.written();
        List<Work> works = tagWorks(type, changes, written, ctx);
        Map<String, List<Grant>> grants = updateGrants(type, changes, recovers, ctx);
        written.removeAll(grants.keySet());
        Map<String, List<Grant>> writes = writes(type, changes, written, grants, recovers, ctx);
        if (recovers && writes.isEmpty()) {
            works.add(Work.UPDATE);
        }
        if (works.isEmpty() && grants.isEmpty() && writes.isEmpty()) {
            // A value that cannot be read counts as unchanged, and fails the resource as provisioning it would.
            ctx.engine().resolveNodeOmittingNoValue(properties);
            resource.getAttributes().put(WORK_ATTR, NONE);
            return false;
        }
        CfnUpdatedValues updated = updated(changes, recovers, ctx);
        handlers.requireGrants(type, grants, properties, ctx.engine()::resolveNode, ctx.priorPhysicalId(),
                resource.getAttributes(), updated, ctx.region());
        handlers.requireWritten(type, writes, properties, ctx.engine()::resolveNode, ctx.priorPhysicalId(),
                resource.getAttributes(), updated, ctx.region());
        handlers.requireChange(type, works, properties, ctx.engine()::resolveNode, ctx.priorPhysicalId(),
                resource.getAttributes(), ctx.region());
        remember(resource, GRANTS_ATTR, grants.keySet());
        remember(resource, WRITTEN_ATTR, writes.keySet());
        remember(resource, VALUES_ATTR, Optional.ofNullable(updated.undo(type)).stream().toList());
        // Undoing a change of tags takes away what it added or puts back what it took.
        remember(resource, WORK_ATTR, works.stream().map(work -> work == Work.TAG ? Work.UNTAG : work)
                .map(Work::name).toList());
        return true;
    }

    /** @param again whether those are written again that did not change */
    private static CfnUpdatedValues updated(PropertyChanges changes, boolean again, ProvisionContext ctx) {
        return new CfnUpdatedValues(given(changes, false, PropertyChange::prior, ctx.priorEngine()),
                given(changes, again, PropertyChange::current, ctx.engine()), again);
    }

    /** What {@code side} of the changes gives a property that is written, or the part of one. */
    private static Function<String, JsonNode> given(PropertyChanges changes, boolean again,
                                                    Function<PropertyChange, JsonNode> side,
                                                    CloudFormationTemplateEngine engine) {
        return name -> {
            String property = CfnPropertyValues.property(name);
            if (!again && !changes.written().contains(property)) {
                return null;
            }
            PropertyChange change = changes.byName().get(property);
            JsonNode value = change == null ? null : value(side.apply(change), engine);
            return value == null || name.equals(property) ? value : CfnPropertyValues.part(name, value).get("");
        };
    }

    /**
     * What is done to each of {@code written} that says nothing of who may use the resource. A part of a property with
     * actions of its own ({@link CfnHandlerRequests#parts}) is written by those, or is added to {@code grants}; where
     * nothing else of the property changed, nothing else is needed for it.
     *
     * @param again whether those are written again that did not change
     */
    private static Map<String, List<Grant>> writes(String resourceType, PropertyChanges changes, Set<String> written,
                                                   Map<String, List<Grant>> grants, boolean again,
                                                   ProvisionContext ctx) {
        Map<String, List<Grant>> writes = new LinkedHashMap<>();
        for (String property : written) {
            PropertyChange change = changes.byName().get(property);
            JsonNode missing = CfnHandlerRequests.missing(resourceType, property);
            JsonNode prior = changes.written().contains(property)
                    ? value(change.prior(), ctx.priorEngine(), missing) : null;
            JsonNode current = value(change.current(), ctx.engine(), missing);
            Set<String> parts = CfnHandlerRequests.parts(resourceType, property);
            boolean changed = false;
            for (String part : parts) {
                boolean grant = CfnHandlerRequests.grants(resourceType, part);
                List<Grant> done = partly(CfnPropertyValues.part(part, prior), CfnPropertyValues.part(part, current),
                        grant, again);
                if (!done.isEmpty()) {
                    changed = true;
                    (grant ? grants : writes).put(part, done);
                }
            }
            if (!changed || again || prior == null || current == null || !CfnPropertyValues.without(parts, prior)
                    .equals(CfnPropertyValues.without(parts, current))) {
                writes.put(property, CfnPropertyValues.change(prior, current));
            }
        }
        return writes;
    }

    /** What is done to a part of a property, by the entries it is in: what an entry had that is gone went with it. */
    private static List<Grant> partly(Map<String, JsonNode> before, Map<String, JsonNode> after, boolean grant,
                                      boolean again) {
        Set<Grant> done = new LinkedHashSet<>();
        after.forEach((entry, value) -> {
            JsonNode prior = before.get(entry);
            if (value == null ? prior != null : again || !value.equals(prior)) {
                done.addAll(grant ? List.of(value == null ? Grant.TAKE : Grant.GIVE)
                        : CfnPropertyValues.change(prior, value));
            }
        });
        return List.copyOf(done);
    }

    private static void remember(StackResource resource, String attribute, Collection<String> needed) {
        if (!needed.isEmpty()) {
            resource.getAttributes().put(attribute, String.join(",", needed));
        }
    }

    /**
     * Whether a provision has anything to do where the provisioner requires its requests itself
     * ({@link CfnResourceProvisioner#requiresItsRequests}), as {@link #require} answers: an update that changes nothing
     * of the resource makes no request, so it needs nothing either.
     */
    boolean changes(StackResource resource, JsonNode properties, ProvisionContext ctx, boolean unfinished,
                    boolean recovers) {
        String type = resource.getResourceType();
        if (restores || unfinished || recovers || ctx.writes(type, properties)
                || CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), resource.getAttributes())) {
            return true;
        }
        ctx.engine().resolveNodeOmittingNoValue(properties);
        resource.getAttributes().put(WORK_ATTR, NONE);
        return false;
    }

    /** What the change of the tags is, which are taken out of {@code written} where they have actions of their own. */
    private static List<Work> tagWorks(String resourceType, PropertyChanges changes, Set<String> written,
                                       ProvisionContext ctx) {
        List<Work> works = new ArrayList<>();
        String tags = CfnHandlerRequests.tagPointer(resourceType);
        String holder = tags == null ? null : tags.split("/")[1];
        if (holder != null && !CfnHandlerRequests.needs(resourceType, Work.TAG).isEmpty()) {
            written.remove(holder);
            if (changes.written().contains(holder)) {
                works.add(givesTags(resourceType, changes.byName().get(holder), ctx) ? Work.TAG : Work.UNTAG);
            }
        }
        return works;
    }

    /**
     * The properties saying who may use the resource that the update gives or takes away.
     *
     * @param again whether it gives those again that did not change
     */
    private static Map<String, List<Grant>> updateGrants(String resourceType, PropertyChanges changes, boolean again,
                                                         ProvisionContext ctx) {
        Set<String> written = again ? changes.byName().keySet() : changes.written();
        Map<String, List<Grant>> grants = new LinkedHashMap<>();
        for (String property : CfnHandlerRequests.granting(resourceType)) {
            if (written.contains(property)) {
                List<Grant> given = grants(changes.byName().get(property), again, ctx).stream()
                        .filter(grant -> !CfnHandlerRequests.needs(resourceType, property, grant).isEmpty()).toList();
                if (!given.isEmpty()) {
                    grants.put(property, given);
                }
            }
        }
        return grants;
    }

    /**
     * What the change does to who may use the resource. A list, as the rules of a security group are one, gives the
     * entries that were not there before and drops those that are not there now; their descriptions say nothing of it.
     */
    private static List<Grant> grants(PropertyChange change, boolean again, ProvisionContext ctx) {
        JsonNode prior = value(change.prior(), ctx.priorEngine());
        JsonNode current = value(change.current(), ctx.engine());
        if ((prior == null || prior.isArray()) && (current == null || current.isArray())) {
            List<JsonNode> before = entries(prior);
            List<JsonNode> after = entries(current);
            List<Grant> grants = new ArrayList<>();
            if (again ? !after.isEmpty() : !before.containsAll(after)) {
                grants.add(Grant.GIVE);
            }
            if (!after.containsAll(before)) {
                grants.add(Grant.DROP);
            }
            return grants;
        }
        return List.of(current == null ? Grant.TAKE : Grant.GIVE);
    }

    private static JsonNode value(JsonNode property, CloudFormationTemplateEngine engine) {
        JsonNode value = property == null ? null : engine.resolveNodeOmittingNoValue(property);
        return value == null || value.isMissingNode() || value.isNull() ? null : value;
    }

    private static JsonNode value(JsonNode property, CloudFormationTemplateEngine engine, JsonNode missing) {
        JsonNode value = value(property, engine);
        return value == null ? missing : value;
    }

    private static List<JsonNode> entries(JsonNode list) {
        return list == null ? List.of() : list.valueStream().map(entry -> entry instanceof ObjectNode rule
                ? rule.deepCopy().without("Description") : entry).toList();
    }

    /** Whether the change gives the resource a tag it did not have, or another value of one. */
    private static boolean givesTags(String resourceType, PropertyChange change, ProvisionContext ctx) {
        Map<String, String> before = tags(resourceType, change, change.prior(), ctx.priorEngine());
        return tags(resourceType, change, change.current(), ctx.engine()).entrySet().stream()
                .anyMatch(tag -> !tag.getValue().equals(before.get(tag.getKey())));
    }

    private static Map<String, String> tags(String resourceType, PropertyChange change, JsonNode value,
                                            CloudFormationTemplateEngine engine) {
        return value == null ? Map.of() : CfnHandlerRequests.tags(resourceType, JacksonConfig.jsonMapper()
                .createObjectNode().set(change.name(), engine.resolveNode(value)));
    }

    /**
     * Requires what the request {@code operation} with {@code body} needs ({@link CfnResourceAccess#require}), before
     * the provisioner writes anything.
     */
    void requireCall(StackResource resource, String operation, JsonNode body, ProvisionContext ctx) {
        requireCall(resource, operation, body, ctx, true);
    }

    /** @param undone whether the rollback of the update asks for the request again, as it makes it too */
    void requireCall(StackResource resource, String operation, JsonNode body, ProvisionContext ctx, boolean undone) {
        if (restores || !access.enforces()) {
            return;
        }
        access.require(operation, body, ctx.region());
        if (undone) {
            undoneBy(resource, operation, body, ctx);
        }
    }

    /** As {@link #requireCall}, for a request made in {@code region} that the rollback is not asked for. */
    void requireCallIn(String region, String operation, JsonNode body) {
        if (!restores && access.enforces()) {
            access.require(operation, body, region);
        }
    }

    /** Has the rollback of the update ask for the request {@code operation} with {@code body}. */
    void undoneBy(StackResource resource, String operation, JsonNode body, ProvisionContext ctx) {
        if (!restores && access.enforces() && ctx.isUpdate()) {
            ArrayNode calls = calls(resource);
            calls.addObject().put("operation", operation).set("body", body);
            resource.getAttributes().put(CALLS_ATTR, calls.toString());
        }
    }

    /** The same for one that is asked for as {@link CfnHandlerAccess#requireOneOf} asks for it. */
    void undoneBy(StackResource resource, Needed request, JsonNode body, ProvisionContext ctx) {
        if (!restores && access.enforces() && ctx.isUpdate()) {
            ArrayNode calls = calls(resource);
            ObjectNode call = calls.addObject().put("action", request.action()).put("operation", request.operation());
            call.set("body", body);
            call.set("known", JacksonConfig.jsonMapper().valueToTree(request.known()));
            resource.getAttributes().put(CALLS_ATTR, calls.toString());
        }
    }

    /**
     * Requires what creating the resource takes, once for a provision: for an update or a rollback that finds it gone
     * too. A rollback fails then either way, as what it would make is not the resource it puts back.
     */
    void requireCreate(StackResource resource, JsonNode properties, ProvisionContext ctx) {
        if (!asksCreate && handlers.asks(resource.getResourceType())) {
            asksCreate = true;
            handlers.requireCreate(resource.getResourceType(), applied(resource, properties, ctx),
                    ctx.engine()::resolveNode, ctx.engine().stackTagKeys(), ctx.region());
        }
    }

    /**
     * Requires what the Query request {@code operation} with the parameters {@code request} needs, which the
     * provisioner creates the resource with: beside {@link #requireCreate}, which knows of it what the template says.
     */
    void requireCreateRequest(String operation, MultivaluedMap<String, String> request, ProvisionContext ctx) {
        handlers.requireCreateRequest(operation, SentRequest.form(request).form(), ctx.engine().stackTagKeys(),
                ctx.region());
    }

    /**
     * Requires what an update needs that writes the resource whole, for what it was given outside the stack: the
     * template says nothing of that, so {@link #require} takes it as left as it is. The rollback puts it back.
     *
     * @param held what the resource has of the properties that a condition key reads, where the update gives another
     */
    void requireOverwrite(StackResource resource, JsonNode properties, ObjectNode held, ProvisionContext ctx) {
        String type = resource.getResourceType();
        if (held.isEmpty() || !asks(type)) {
            return;
        }
        Function<String, JsonNode> given = name -> value(properties.path(name), ctx.engine());
        CfnUpdatedValues updated = new CfnUpdatedValues(held::get, given, false);
        Map<String, List<Grant>> writes = new LinkedHashMap<>();
        held.properties().forEach(property -> writes.put(property.getKey(),
                CfnPropertyValues.change(property.getValue(), given.apply(property.getKey()))));
        handlers.requireWritten(type, writes, properties, ctx.engine()::resolveNode, ctx.priorPhysicalId(),
                resource.getAttributes(), updated, ctx.region());
        String undone = updated.undo(type);
        if (undone != null) {
            String recorded = resource.getAttributes().getOrDefault(VALUES_ATTR, "{}");
            resource.getAttributes().put(VALUES_ATTR, ((ObjectNode) JacksonConfig.jsonMapper().readTree(recorded))
                    .setAll((ObjectNode) JacksonConfig.jsonMapper().readTree(undone)).toString());
        }
    }

    /**
     * Requires what importing a definition needs by what it makes, as one of {@code requests}. An update that changes
     * something else imports the one the resource has again, which needs nothing.
     *
     * @param definition the body of the requests, or null where the template has no definition
     * @param held       the members naming the resource it is imported into, empty for a new one
     * @return whether the resource then has another definition than the last one it was given, or none
     */
    boolean requireImport(StackResource resource, List<Needed> requests, ObjectNode definition,
                          Map<String, String> held, ProvisionContext ctx) {
        if (definition == null) {
            resource.getAttributes().remove(DEFINITION_ATTR);
            return true;
        }
        String digest = Digests.sha256Hex(definition.toString());
        boolean another = !digest.equals(resource.getAttributes().get(DEFINITION_ATTR));
        if (held.isEmpty() || !restores && another) {
            ObjectNode body = definition.deepCopy();
            held.forEach(body::put);
            handlers.requireOneOf(requests, body, ctx.region());
        }
        resource.getAttributes().put(DEFINITION_ATTR, digest);
        return another;
    }

    /** {@code properties} without those that have no effect on the resource: they don't say what it is made from. */
    private JsonNode applied(StackResource resource, JsonNode properties, ProvisionContext ctx) {
        List<String> ignored = owner.ignoredProperties(resource.getResourceType(), properties, ctx.engine());
        return ignored.isEmpty() ? properties : ((ObjectNode) properties.deepCopy()).remove(ignored);
    }

    /** Requires what changing the resource that the create in flight made takes. */
    void requireUpdate(StackResource resource, JsonNode properties, ProvisionContext ctx) {
        if (asks(resource.getResourceType())) {
            handlers.requireChange(resource.getResourceType(), List.of(Work.UPDATE), properties,
                    ctx.engine()::resolveNode, resource.getPhysicalId(), resource.getAttributes(), ctx.region());
        }
    }

    /** Requires what deleting the replaced resource takes, while the update runs and not in the cleanup after it. */
    void requireDelete(StackResource resource, ProvisionContext ctx) {
        if (asks(resource.getResourceType())) {
            handlers.requireChange(resource.getResourceType(), List.of(Work.DELETE), null, UnaryOperator.identity(),
                    ctx.priorPhysicalId(), resource.getAttributes(), ctx.region());
        }
    }

    /**
     * Requires what the update in flight needed of the resource.
     *
     * @return whether there is anything to undo: not where the update left the resource as it was
     * @throws io.floci.aws.core.common.AwsException {@code AccessDenied} when it is not allowed
     */
    boolean requireUndo(StackResource resource, String region) {
        String works = resource.getAttributes().get(WORK_ATTR);
        if (NONE.equals(works)) {
            return false;
        }
        if (!handlers.enforces()) {
            return true;
        }
        if (works != null) {
            handlers.requireChange(resource.getResourceType(), Arrays.stream(works.split(",")).map(Work::valueOf)
                    .toList(), null, UnaryOperator.identity(), resource.getPhysicalId(), resource.getAttributes(),
                    region);
        }
        CfnUpdatedValues undone = CfnUpdatedValues.undoing(resource.getAttributes().get(VALUES_ATTR));
        String written = resource.getAttributes().get(WRITTEN_ATTR);
        if (written != null) {
            handlers.requireWritten(resource.getResourceType(), undone(resource, written, undone), null,
                    UnaryOperator.identity(), resource.getPhysicalId(), resource.getAttributes(), undone, region);
        }
        String grants = resource.getAttributes().get(GRANTS_ATTR);
        if (grants != null) {
            handlers.requireGrants(resource.getResourceType(), undone(resource, grants, undone), null,
                    UnaryOperator.identity(), resource.getPhysicalId(), resource.getAttributes(), undone, region);
        }
        for (JsonNode call : calls(resource)) {
            String operation = JsonNodes.asText(call.path("operation"));
            if (call.has("action")) {
                Needed request = CfnHandlerAccess.request(JsonNodes.asText(call.path("action")), operation,
                        JacksonConfig.jsonMapper().convertValue(call.path("known"), new TypeReference<>() { }));
                handlers.requireOneOf(List.of(request), call.path("body"), region);
            } else {
                access.require(operation, call.path("body"), region);
            }
        }
        return true;
    }

    /**
     * Undoing one given takes it away or gives the former one, so what allowed the update allows either, but for a
     * former value that a condition key reads: that is given.
     */
    private static Map<String, List<Grant>> undone(StackResource resource, String properties, CfnUpdatedValues undone) {
        return Arrays.stream(properties.split(",")).collect(Collectors.toMap(UnaryOperator.identity(), property ->
                List.of(undone.gives(resource.getResourceType(), property) ? Grant.GIVE : Grant.TAKE)));
    }

    /** The update is done, so nothing of it is undone any more. */
    static void done(StackResource resource) {
        resource.getAttributes().remove(VALUES_ATTR);
    }

    private static ArrayNode calls(StackResource resource) {
        String recorded = resource.getAttributes().get(CALLS_ATTR);
        return recorded == null ? JacksonConfig.jsonMapper().createArrayNode()
                : (ArrayNode) JacksonConfig.jsonMapper().readTree(recorded);
    }

    /**
     * Drops what an earlier provision left.
     *
     * @return whether that one was a create that did not finish
     */
    static boolean begin(StackResource resource) {
        forget(resource);
        return resource.getAttributes().remove(UNFINISHED_ATTR) != null;
    }

    private static void forget(StackResource resource) {
        NEEDED_ATTRS.forEach(resource.getAttributes()::remove);
    }

    /** The provision failed; one that made the resource is finished by the next update, whatever that changes. */
    static void failed(StackResource resource, String existingPhysicalId) {
        if (!ProvisionContext.isUpdate(existingPhysicalId) && ProvisionContext.isUpdate(resource.getPhysicalId())) {
            resource.getAttributes().put(UNFINISHED_ATTR, "true");
        }
    }

    /** What the failed update needed goes with the resource put back in its place, for an undo that is tried again. */
    static void carry(StackResource previous, StackResource attempted) {
        forget(previous);
        for (String attribute : NEEDED_ATTRS) {
            String needed = attempted.getAttributes().get(attribute);
            if (needed != null) {
                previous.getAttributes().put(attribute, needed);
            }
        }
    }
}
