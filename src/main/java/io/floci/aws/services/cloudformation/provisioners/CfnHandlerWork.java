package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.SystemTags;
import io.floci.aws.services.cloudformation.CfnHandlerAccess;
import io.floci.aws.services.cloudformation.CfnHandlerRequests;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Grant;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Work;
import io.floci.aws.services.cloudformation.CfnPropertySpellings;
import io.floci.aws.services.cloudformation.CfnPropertyValues;
import io.floci.aws.services.cloudformation.CfnRequestTags;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CfnUpdatedValues;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges.PropertyChange;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.Needed;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * What one provision of a resource needs of its handler ({@link CfnHandlerAccess}), asked for before the provisioner
 * runs, and what the provisioner itself asks for once it knows its requests: the handler may need any one of several
 * actions for an update, a request needs its own. The resource remembers what undoing an update needs, which is what an
 * update the other way round would and nothing else: enabling a key again is another action than disabling it.
 */
public final class CfnHandlerWork {

    private static final Logger LOG = Logger.getLogger(CfnHandlerWork.class);

    /** The tags of an RDS resource by their keys, as RdsCfnProvisioner records them. */
    private static final String RDS_TAGS_ATTR = "__FlociDbTags";

    /** The {@link Work} undoing the update in flight needs beside what it writes, comma separated, or {@link #NONE}. */
    static final String WORK_ATTR = "__FlociHandlerWork";
    /**
     * The properties that writes that take no other action than those that write them, each with the {@link Grant} it is,
     * comma separated: {@code Enabled=GIVE}.
     */
    static final String WRITTEN_ATTR = "__FlociHandlerWritten";
    /** The same of the properties saying who may use the resource that it gives or takes away. */
    static final String GRANTS_ATTR = "__FlociHandlerGrants";
    /** What the rollback puts back of the values condition keys read, a JSON object, until the update is done. */
    static final String VALUES_ATTR = "__FlociHandlerValues";
    /** The tags that the rollback gives and takes ({@link CfnRequestTags#recorded}), until the update is done. */
    static final String TAGS_ATTR = "__FlociHandlerTags";
    /** The requests the provisioner asked for in it, a JSON list. */
    static final String CALLS_ATTR = "__FlociHandlerCalls";
    /** The digest of the definition the resource was last imported from, with how it was. */
    private static final String DEFINITION_ATTR = "__FlociHandlerDefinition";
    /** Has the properties of a resource that the rollback makes again, in the place of a request. */
    private static final String MADE_AGAIN = "create";
    /** Of one of them, an action that is no request of its own ({@link #requireAllowedMove}). */
    private static final String ALLOWED = "allowed";
    /** The attributes that the update added, comma separated, among them those it is undone from, until it is done. */
    static final String RECORDS_ATTR = "__FlociHandlerRecords";
    /** The resource as the update found it, a JSON object, where that left what undoes an earlier one. */
    static final String EARLIER_ATTR = "__FlociHandlerEarlier";
    private static final List<String> NEEDED_ATTRS = List.of(WORK_ATTR, WRITTEN_ATTR, GRANTS_ATTR, VALUES_ATTR,
            TAGS_ATTR, CALLS_ATTR, MovedTags.SNAPSHOT_ATTR, ChangedMembers.CHANGED_ATTR, RECORDS_ATTR, EARLIER_ATTR);
    /** The update left the resource as it was. */
    static final String NONE = "NONE";
    /** The create failed after it made the resource, which a stack kept with {@code DisableRollback} still holds. */
    private static final String UNFINISHED_ATTR = "__FlociHandlerUnfinished";
    /** The update failed and could not be undone, so the resource may still have what that update changed. */
    private static final String UNDO_OWED_ATTR = "__FlociHandlerUndoOwed";
    private static final String REPLAY = "replay";
    /** What the resource owed when its last update began, which that one writes, and owes again once it is undone. */
    private static final String OWED_BEFORE_ATTR = "__FlociHandlerUndoOwedBefore";

    private final CfnResourceAccess access;
    private final CfnHandlerAccess handlers;
    private final CfnResourceProvisioner owner;
    private final boolean restores;
    private boolean asksCreate;
    private Create asked;
    private String generatedName;
    private boolean writesAll;
    private String physicalId;
    private Map<String, String> before = Map.of();
    private boolean onlyTakesTags;
    private boolean changeStands;
    private Map<String, String> earlier = Map.of();
    private ObjectNode told = JacksonConfig.jsonMapper().createObjectNode();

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

    /** @param attributes of the resource before this provision, with what undoing the update before it takes */
    void follows(String physicalId, Map<String, String> attributes) {
        this.physicalId = physicalId;
        before = new HashMap<>(attributes);
        earlier = needed(attributes);
    }

    /**
     * What this update already recorded of {@code resource} as {@code key}, to add to. Null where the record there is
     * the one of an earlier update, which a rollback skipped: this one's own rollback undoes no more than this update.
     */
    String recorded(StackResource resource, String key) {
        String record = resource.getAttributes().get(key);
        return record == before.get(key) ? null : record;
    }

    /** @param told what the template names the resource by ({@link CfnHandlerAccess#told}) */
    void names(ObjectNode told) {
        this.told = told;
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
        if (unfinished || recovers || stub || ctx.writes(type, properties)) {
            CfnPropertySpellings.requireDeclared(type, properties, ctx.engine()::resolveNode);
        }
        if (!ctx.isUpdate() || unfinished || stub || changes.requiresReplacement()) {
            requireCreate(resource, properties, ctx);
            if (ctx.isUpdate() && !stub && changes.requiresReplacement() && CfnReplacementPolicy.deletesInline(type)) {
                requireDelete(resource, ctx);
                undoneByRemaking(resource, ctx);
            }
            if (ctx.isUpdate() && !stub && !changes.requiresReplacement()) {
                resource.getAttributes().put(WORK_ATTR, Work.CREATE.name());
            }
            return true;
        }
        Set<String> given = givenTagKeys(resource);
        Side prior = new Side(PropertyChange::prior, ctx.priorEngine(), given);
        Side current = new Side(PropertyChange::current, ctx.engine(), Set.of());
        Set<String> required = owner.requiredParts(type);
        Done done = done(type, changes, required, prior, current, recovers);
        if (done.works().isEmpty() && done.grants().isEmpty() && done.writes().isEmpty() && !done.requiredByOwner()) {
            // A value that cannot be read counts as unchanged, and fails the resource as provisioning it would.
            ctx.engine().resolveNodeOmittingNoValue(properties);
            resource.getAttributes().put(WORK_ATTR, NONE);
            return false;
        }
        CfnUpdatedValues updated = new CfnUpdatedValues(given(changes, false, prior), given(changes, recovers, current),
                given(changes, true, current), recovers);
        handlers.requireGrants(type, done.grants(), properties, ctx.engine()::resolveNode, ctx.priorPhysicalId(),
                resource.getAttributes(), updated, ctx.region());
        handlers.requireWritten(type, done.writes(), properties, ctx.engine()::resolveNode, ctx.priorPhysicalId(),
                resource.getAttributes(), updated, ctx.region());
        handlers.requireChange(type, done.works(), requestTags(type, changes, prior, current,
                ctx.engine().stackTagKeys()), properties, ctx.engine()::resolveNode, ctx.priorPhysicalId(),
                resource.getAttributes(), ctx.region());
        // The rollback writes what the previous deployment gave, and not what a parameter holds by now.
        Side former = new Side(PropertyChange::prior, ctx.deployedEngine(), given);
        Done undone = done(type, changes, required, current, former, recovers);
        CfnUpdatedValues replaced = new CfnUpdatedValues(given(changes, false, former),
                given(changes, recovers, current), given(changes, true, former), recovers);
        remember(resource, GRANTS_ATTR, recorded(undone.grants()));
        remember(resource, WRITTEN_ATTR, recorded(undone.writes()));
        remember(resource, VALUES_ATTR, Optional.ofNullable(replaced.undo(type)).stream().toList());
        remember(resource, TAGS_ATTR, requestTags(type, changes, current, former, null).recorded().stream().toList());
        remember(resource, WORK_ATTR, undone.works().stream().map(Work::name).toList());
        return true;
    }

    /**
     * What the properties are on one side of an update: those the resource had, or those it is given.
     *
     * @param tagKeys the tags the resource has from the stack beside those of the template, after a skipped rollback
     */
    private record Side(Function<PropertyChange, JsonNode> property, CloudFormationTemplateEngine engine,
                        Set<String> tagKeys) {

        JsonNode of(PropertyChange change) {
            return value(property.apply(change), engine);
        }

        /** @param missing what a template without the property says, or null for nothing */
        JsonNode of(PropertyChange change, JsonNode missing) {
            JsonNode value = of(change);
            return value == null ? missing : value;
        }
    }

    /**
     * What an update does.
     *
     * @param grants          what it does to each property saying who may use the resource
     * @param writes          what it does to each other one
     * @param works           what it does beside those
     * @param requiredByOwner whether it writes a part too that the provisioner asks for itself
     */
    private record Done(Map<String, List<Grant>> grants, Map<String, List<Grant>> writes, List<Work> works,
                        boolean requiredByOwner) {
    }

    /**
     * @param required the parts that the provisioner asks for itself ({@link CfnResourceProvisioner#requiredParts})
     * @param again    whether those are written again that did not change
     */
    private static Done done(String resourceType, PropertyChanges changes, Set<String> required, Side from, Side to,
                             boolean again) {
        Set<String> written = again ? new LinkedHashSet<>(changes.byName().keySet()) : changes.written();
        List<Work> works = tagWorks(resourceType, changes, written, from, to, again);
        Map<String, List<Grant>> grants = updateGrants(resourceType, changes, from, to, again);
        written.removeIf(name -> grants.containsKey(name)
                && !CfnHandlerRequests.writtenBeside(resourceType, name));
        Map<String, List<Grant>> writes = writes(resourceType, changes, written, required, grants, from, to, again);
        boolean requiredByOwner = writes.keySet().removeAll(required) | grants.keySet().removeAll(required);
        if (again && writes.isEmpty()) {
            works.add(Work.UPDATE);
        }
        return new Done(grants, writes, works, requiredByOwner);
    }

    /** What {@code side} of the changes gives a property that is written, or the part of one. */
    private static Function<String, JsonNode> given(PropertyChanges changes, boolean again, Side side) {
        return name -> {
            String property = CfnPropertyValues.property(name);
            if (!again && !changes.written().contains(property)) {
                return null;
            }
            PropertyChange change = changes.byName().get(property);
            JsonNode value = change == null ? null : side.of(change);
            return value == null || name.equals(property) ? value : CfnPropertyValues.part(name, value).get("");
        };
    }

    /**
     * What is done to each of {@code written} that says nothing of who may use the resource. A part of a property with
     * actions of its own ({@link CfnHandlerRequests#parts}) is written by those, or is added to {@code grants}; where
     * nothing else of the property changed, nothing else is needed for it.
     *
     * @param required the parts that the provisioner asks for itself, which are parts too
     * @param again    whether those are written again that did not change
     */
    private static Map<String, List<Grant>> writes(String resourceType, PropertyChanges changes, Set<String> written,
                                                   Set<String> required, Map<String, List<Grant>> grants, Side from,
                                                   Side to, boolean again) {
        Map<String, List<Grant>> writes = new LinkedHashMap<>();
        for (String property : written) {
            PropertyChange change = changes.byName().get(property);
            JsonNode missing = CfnHandlerRequests.missing(resourceType, property);
            JsonNode prior = changes.written().contains(property) ? from.of(change, missing) : null;
            JsonNode current = to.of(change, missing);
            Set<String> parts = new LinkedHashSet<>(CfnHandlerRequests.parts(resourceType, property));
            required.stream().filter(part -> CfnPropertyValues.property(part).equals(property)).forEach(parts::add);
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
                done.addAll(grant ? List.of(value == null ? CfnPropertyValues.gone(prior) : Grant.GIVE)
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

    private static List<String> recorded(Map<String, List<Grant>> done) {
        return done.entrySet().stream().flatMap(property -> property.getValue().stream()
                .map(grant -> property.getKey() + "=" + grant)).toList();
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

    /**
     * What the change of the tags is, which are taken out of {@code written} where they have actions of their own:
     * giving some, taking some away, or both. One that is neither, as of whether an Auto Scaling group gives a tag to
     * its instances, gives the tag again.
     *
     * @param again whether it gives those again that did not change
     */
    private static List<Work> tagWorks(String resourceType, PropertyChanges changes, Set<String> written, Side from,
                                       Side to, boolean again) {
        List<Work> works = new ArrayList<>();
        String tags = CfnHandlerRequests.tagPointer(resourceType);
        String holder = tags == null ? null : tags.split("/")[1];
        if (holder != null && !CfnHandlerRequests.needs(resourceType, Work.TAG).isEmpty()) {
            written.remove(holder);
            if (changes.written().contains(holder)) {
                Map<String, String> before = tags(resourceType, changes.byName().get(holder), from);
                Map<String, String> after = tags(resourceType, changes.byName().get(holder), to);
                boolean takes = !after.keySet().containsAll(before.keySet());
                if (!takes || again && !after.isEmpty() || !before.entrySet().containsAll(after.entrySet())
                        || changesEntry(changes.byName().get(holder), from, to)) {
                    works.add(Work.TAG);
                }
                if (takes) {
                    works.add(Work.UNTAG);
                }
            }
        }
        return works;
    }

    /** The tags the change gives and takes, unknown where it changes none. */
    private static CfnRequestTags requestTags(String resourceType, PropertyChanges changes, Side from, Side to,
                                              Set<String> stackTagKeys) {
        String tags = CfnHandlerRequests.tagPointer(resourceType);
        PropertyChange change = tags == null ? null : changes.byName().get(tags.split("/")[1]);
        if (change == null || !changes.written().contains(change.name())) {
            return CfnRequestTags.UNKNOWN;
        }
        return CfnRequestTags.between(tags(resourceType, change, from), tags(resourceType, change, to), stackTagKeys);
    }

    /**
     * The properties saying who may use the resource that the update gives or takes away.
     *
     * @param again whether it gives those again that did not change
     */
    private static Map<String, List<Grant>> updateGrants(String resourceType, PropertyChanges changes, Side from,
                                                         Side to, boolean again) {
        Set<String> written = again ? changes.byName().keySet() : changes.written();
        Map<String, List<Grant>> grants = new LinkedHashMap<>();
        for (String property : CfnHandlerRequests.granting(resourceType)) {
            if (written.contains(property)) {
                List<Grant> given = grants(changes.byName().get(property), from, to, again).stream()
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
    private static List<Grant> grants(PropertyChange change, Side from, Side to, boolean again) {
        JsonNode prior = from.of(change);
        JsonNode current = to.of(change);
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
        return List.of(current == null ? CfnPropertyValues.gone(prior) : Grant.GIVE);
    }

    private static JsonNode value(JsonNode property, CloudFormationTemplateEngine engine) {
        JsonNode value = property == null ? null : engine.resolveNodeOmittingNoValue(property);
        return value == null || value.isMissingNode() || value.isNull() ? null : value;
    }

    private static List<JsonNode> entries(JsonNode list) {
        return list == null ? List.of() : list.valueStream().map(entry -> entry instanceof ObjectNode rule
                ? rule.deepCopy().without("Description") : entry).toList();
    }

    /** Whether a tag that says more than its key and its value, as whether instances get it, is not as it was. */
    private static boolean changesEntry(PropertyChange change, Side from, Side to) {
        List<JsonNode> before = entries(from.of(change));
        return entries(to.of(change)).stream().filter(tag -> tag.has("Key"))
                .anyMatch(tag -> tag.size() > 2 && !before.contains(tag));
    }

    private static Map<String, String> tags(String resourceType, PropertyChange change, Side side) {
        JsonNode value = side.property().apply(change);
        Map<String, String> tags = new HashMap<>();
        side.tagKeys().forEach(key -> tags.put(key, null));
        if (value != null) {
            tags.putAll(CfnHandlerRequests.tags(resourceType, JacksonConfig.jsonMapper()
                    .createObjectNode().set(change.name(), side.engine().resolveNode(value))));
        }
        return tags;
    }

    /** The keys of the tags that the stack is known to have given the resource, without CloudFormation's own. */
    private static Set<String> givenTagKeys(StackResource resource) {
        Set<String> keys = new HashSet<>();
        resource.getAttributes().forEach((name, recorded) -> {
            if (recordsTags(name) && recorded != null) {
                if (RDS_TAGS_ATTR.equals(name)) {
                    keys.addAll(JacksonConfig.jsonMapper().readTree(recorded).propertyNames());
                } else if (recorded.startsWith("[")) {
                    JacksonConfig.jsonMapper().readTree(recorded).forEach(tag ->
                            keys.add(JsonNodes.asText(tag.isObject() ? tag.path("Key") : tag)));
                } else {
                    keys.addAll(List.of(recorded.split(",")));
                }
            }
        });
        keys.removeIf(key -> key.isEmpty() || key.startsWith("aws:"));
        return keys;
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

    /** As {@link #requireCall}, for a request made in {@code region} that the rollback does not make again. */
    void requireCallIn(String region, String operation, JsonNode body) {
        if (!restores && access.enforces()) {
            access.require(operation, body, region);
        }
    }

    /**
     * Requires {@code action}, and has the rollback of the update ask for {@code undo}: actions that a service asks its
     * caller for beside a request, on every resource, and that are no requests the tables read.
     */
    void requireAllowedMove(StackResource resource, String action, String undo, ProvisionContext ctx) {
        if (restores || !access.enforces()) {
            return;
        }
        access.requireAllowed(action, "*", Map.of(), ctx.region());
        if (ctx.isUpdate()) {
            ArrayNode calls = calls(resource);
            calls.addObject().put(ALLOWED, undo);
            resource.getAttributes().put(CALLS_ATTR, calls.toString());
        }
    }

    /** Has the rollback of the update ask for the request {@code operation} with {@code body}. */
    void undoneBy(StackResource resource, String operation, JsonNode body, ProvisionContext ctx) {
        undoneByIn(null, resource, operation, body, ctx);
    }

    /** Has the rollback of the update ask for a delete, and nothing else, as the update made the resource. */
    void undoneByDelete(StackResource resource) {
        if (!restores) {
            forget(resource);
            resource.getAttributes().put(WORK_ATTR, Work.DELETE.name());
        }
    }

    /**
     * Has the rollback of the update ask for what taking back a replacement takes whose former resource is deleted by
     * then: the delete of what the update made, and the create of what it replaced, before it does either.
     */
    private static void undoneByRemaking(StackResource resource, ProvisionContext ctx) {
        resource.getAttributes().put(WORK_ATTR, Work.DELETE.name());
        undoneByMakingAgain(resource, ctx);
    }

    private static void undoneByMakingAgain(StackResource resource, ProvisionContext ctx) {
        ObjectNode former = ctx.priorValues();
        if (former != null) {
            ArrayNode calls = calls(resource);
            calls.addObject().set(MADE_AGAIN, SystemTags.without(former));
            resource.getAttributes().put(CALLS_ATTR, calls.toString());
        }
    }

    /** Has the rollback ask for no delete of the replacement, which the update could not make. */
    static void replacementNotMade(StackResource resource) {
        resource.getAttributes().remove(WORK_ATTR);
    }

    /** Has the rollback ask for nothing, as the former resource could not be deleted and so nothing was changed. */
    static void formerNotDeleted(StackResource resource) {
        replacementNotMade(resource);
        resource.getAttributes().remove(CALLS_ATTR);
    }

    /** The same for a request made in {@code region}, or in the stack's when it is null. */
    void undoneByIn(String region, StackResource resource, String operation, JsonNode body, ProvisionContext ctx) {
        if (!restores && access.enforces() && ctx.isUpdate() && !SystemTags.only(operation, body)) {
            ArrayNode calls = calls(resource);
            ObjectNode call = calls.addObject().put("operation", operation);
            call.set("body", SystemTags.without(body));
            if (region != null) {
                call.put("region", region);
            }
            resource.getAttributes().put(CALLS_ATTR, calls.toString());
        }
    }

    /** The same for one that is asked for as {@link CfnHandlerAccess#requireOneOf} asks for it. */
    void undoneBy(StackResource resource, Needed request, JsonNode body, ProvisionContext ctx) {
        if (!restores && access.enforces() && ctx.isUpdate()) {
            ArrayNode calls = calls(resource);
            ObjectNode call = calls.addObject().put("action", request.action()).put("operation", request.operation());
            call.set("body", SystemTags.without(body));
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
            requireCreateAs(resource, properties, ctx);
        }
    }

    /** The same however often it was asked for, for {@code properties} other than the template's. */
    void requireCreateAs(StackResource resource, JsonNode properties, ProvisionContext ctx) {
        if (handlers.asks(resource.getResourceType())) {
            asked = new Create(resource.getResourceType(), SystemTags.without(applied(resource, properties, ctx)));
            requireCreate(asked, null, ctx);
            if (generatedName != null) {
                requireCreate(asked, generatedName, ctx);
            }
        }
    }

    /**
     * Requires what creating the resource under {@code name} needs, which the provisioner generated for it: before the
     * service is called, whether the create itself was asked for by now or is asked for next.
     */
    void requireNamed(String name, ProvisionContext ctx) {
        generatedName = name;
        if (asked != null) {
            requireCreate(asked, name, ctx);
        }
    }

    private void requireCreate(Create create, String name, ProvisionContext ctx) {
        handlers.requireCreate(create.type(), create.properties(), ctx.engine()::resolveNode,
                ctx.engine().stackTagKeys(), ctx.region(), name);
    }

    /** What creating the resource was asked for with. */
    private record Create(String type, JsonNode properties) {
    }

    /**
     * Requires what the Query {@code request} for {@code operation} needs, which the provisioner creates the resource
     * with: beside {@link #requireCreate}, which knows of it what the template says.
     */
    void requireCreateRequest(String operation, SentRequest request, ProvisionContext ctx) {
        handlers.requireCreateRequest(operation, request, ctx.engine().stackTagKeys(), ctx.region());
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
        JsonNode asked = SystemTags.without(properties);
        Function<String, JsonNode> given = name -> value(asked.path(name), ctx.engine());
        CfnUpdatedValues updated = new CfnUpdatedValues(held::get, given, false);
        Map<String, List<Grant>> writes = new LinkedHashMap<>();
        held.properties().forEach(property -> writes.put(property.getKey(),
                CfnPropertyValues.change(property.getValue(), given.apply(property.getKey()))));
        handlers.requireWritten(type, writes, asked, ctx.engine()::resolveNode, ctx.priorPhysicalId(),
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
            handlers.requireOneOf(requests, SystemTags.without(body), ctx.region());
        }
        resource.getAttributes().put(DEFINITION_ATTR, digest);
        return another;
    }

    /**
     * Requires what taking tags away needs that were given outside the stack, for a type whose update does: the
     * templates say nothing of them, so {@link #require} has not asked. The rollback gives them back.
     */
    void requireUntag(StackResource resource, ProvisionContext ctx) {
        requireTags(resource, Work.UNTAG, Work.TAG, ctx);
    }

    /**
     * Requires what giving tags needs, for a type whose update puts those of the template back that were changed outside
     * the stack: {@link #require} has not asked where the template only drops one. The rollback changes them again.
     */
    void requireTag(StackResource resource, ProvisionContext ctx) {
        requireTags(resource, Work.TAG, Work.UNTAG, ctx);
    }

    private void requireTags(StackResource resource, Work work, Work undo, ProvisionContext ctx) {
        if (asks(resource.getResourceType())) {
            handlers.requireChange(resource.getResourceType(), List.of(work), null, UnaryOperator.identity(),
                    ctx.priorPhysicalId(), resource.getAttributes(), ctx.region());
            Set<String> undone = new LinkedHashSet<>(List.of(undo.name()));
            String works = resource.getAttributes().get(WORK_ATTR);
            if (works != null) {
                undone.addAll(List.of(works.split(",")));
            }
            remember(resource, WORK_ATTR, undone);
        }
    }

    /** Notes what the change of the tags is, before the provisioner records those it gives {@code resource}. */
    void noteTags(StackResource resource, ProvisionContext ctx) {
        PropertyChanges changes = ctx.changes();
        onlyTakesTags = changes != null && ctx.isUpdate() && tagWorks(resource.getResourceType(), changes,
                new HashSet<>(changes.written()),
                new Side(PropertyChange::prior, ctx.priorEngine(), givenTagKeys(resource)),
                new Side(PropertyChange::current, ctx.engine(), Set.of()), false).equals(List.of(Work.UNTAG));
    }

    /** Whether the change of the tags only takes some away, so that {@link #require} asked no right to give one. */
    boolean onlyTakesTags() {
        return onlyTakesTags;
    }

    /** {@code properties} without those that have no effect on the resource: they don't say what it is made from. */
    private JsonNode applied(StackResource resource, JsonNode properties, ProvisionContext ctx) {
        List<String> ignored = owner.ignoredProperties(resource.getResourceType(), properties, ctx.engine());
        return ignored.isEmpty() ? properties : ((ObjectNode) properties.deepCopy()).remove(ignored);
    }

    /** Requires what changing the resource that the create in flight made takes. */
    void requireUpdate(StackResource resource, JsonNode properties, ProvisionContext ctx) {
        if (asks(resource.getResourceType())) {
            handlers.requireChange(resource.getResourceType(), List.of(Work.UPDATE), SystemTags.without(properties),
                    ctx.engine()::resolveNode, resource.getPhysicalId(), resource.getAttributes(), ctx.region());
        }
    }

    /**
     * Requires what changing the resource takes whose type has no action for that: it is made again under its name,
     * and deleted before that where it {@code deletes} it. The rollback of the update asks for the same.
     */
    void requireRemake(StackResource resource, JsonNode properties, boolean deletes, ProvisionContext ctx) {
        requireCreate(resource, properties, ctx);
        if (deletes) {
            requireDelete(resource, ctx);
        }
        if (!restores && deletes) {
            undoneByRemaking(resource, ctx);
        } else if (!restores) {
            undoneByMakingAgain(resource, ctx);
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
     * What is known of {@code physicalId}, which the provision in flight made: not what {@code resource} still says of
     * the one before it.
     */
    Map<String, String> known(StackResource resource, String physicalId, ProvisionContext ctx) {
        StackResource made = new StackResource();
        made.setResourceType(resource.getResourceType());
        made.setPhysicalId(physicalId);
        made.setAttributes(new HashMap<>(resource.getAttributes()));
        if (!physicalId.equals(ctx.priorPhysicalId())) {
            made.getAttributes().entrySet().removeAll(before.entrySet());
        }
        CfnHandlerAccess.keep(made, told.deepCopy());
        return made.getAttributes();
    }

    /** Why deleting {@code physicalId}, of which this is {@code known}, is not allowed, or empty when it is. */
    Optional<String> removalRefusal(StackResource resource, String physicalId, Map<String, String> known,
                                    String region) {
        return handlers.refusal(resource.getResourceType(), Work.DELETE, physicalId, known, region);
    }

    /**
     * Requires what the update in flight needed of the resource.
     *
     * @return whether there is anything to undo: not where the update left the resource as it was
     * @throws io.floci.aws.core.common.AwsException {@code AccessDenied} when it is not allowed
     */
    boolean requireUndo(StackResource resource, String region) {
        if (NONE.equals(resource.getAttributes().get(WORK_ATTR))) {
            return false;
        }
        if (handlers.enforces()) {
            requireNeeded(resource, region);
        }
        return true;
    }

    private void requireNeeded(StackResource resource, String region) {
        String earlier = resource.getAttributes().get(EARLIER_ATTR);
        if (earlier != null) {
            requireNeeded(asFound(resource, earlier), region);
        }
        String works = resource.getAttributes().get(WORK_ATTR);
        if (works != null && !NONE.equals(works)) {
            handlers.requireChange(resource.getResourceType(), Arrays.stream(works.split(",")).map(Work::valueOf)
                    .toList(), CfnRequestTags.undoing(resource.getAttributes().get(TAGS_ATTR)), null,
                    UnaryOperator.identity(), resource.getPhysicalId(), resource.getAttributes(), region);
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
            if (call.has(MADE_AGAIN)) {
                handlers.requireCreate(resource.getResourceType(), call.path(MADE_AGAIN), UnaryOperator.identity(),
                        null, region);
                continue;
            }
            if (call.has(ALLOWED)) {
                access.requireAllowed(JsonNodes.asText(call.path(ALLOWED)), "*", Map.of(), region);
                continue;
            }
            String operation = JsonNodes.asText(call.path("operation"));
            if (call.has("action")) {
                Needed request = CfnHandlerAccess.request(JsonNodes.asText(call.path("action")), operation,
                        JacksonConfig.jsonMapper().convertValue(call.path("known"), new TypeReference<>() { }));
                handlers.requireOneOf(List.of(request), call.path("body"), region);
            } else {
                access.require(operation, call.path("body"), JsonNodes.asText(call.path("region"), region));
            }
        }
    }

    /**
     * Notes what an update added to the resource, among it what the update is undone from, and what is left of that of
     * an earlier one.
     *
     * @param physicalId of the resource before the update
     * @param before     its attributes then
     */
    static void keepRecords(StackResource resource, String physicalId, Map<String, String> before) {
        Set<String> added = new TreeSet<>(resource.getAttributes().keySet());
        added.removeAll(before.keySet());
        added.removeIf(key -> NEEDED_ATTRS.contains(key) || recordsTags(key)
                || !key.startsWith("Floci") && ReplacementCleanup.restoredOnRevert(key));
        keepEarlier(resource, physicalId, before);
        keepRecords(resource, added, before);
    }

    /** Whether the attribute holds the tags that the stack gave the resource, or their keys. */
    static boolean recordsTags(String attribute) {
        return attribute.endsWith("TagKeys") || SesCfnProvisioner.MANAGED_TAGS_ATTR.equals(attribute)
                || RDS_TAGS_ATTR.equals(attribute);
    }

    private static void keepRecords(StackResource resource, Set<String> added, Map<String, String> before) {
        added.addAll(recordsOf(before));
        added.retainAll(resource.getAttributes().keySet());
        remember(resource, RECORDS_ATTR, added);
    }

    /**
     * A rollback may have skipped the resource, and what undoes the update of then is still on it. Where the next one
     * leaves that there, its own rollback undoes both, so that takes what each of them needs.
     */
    private static void keepEarlier(StackResource resource, String physicalId, Map<String, String> before) {
        if (recordsOf(before).stream().noneMatch(key -> before.containsKey(key)
                && before.get(key).equals(resource.getAttributes().get(key)))) {
            return;
        }
        ObjectNode earlier = JacksonConfig.jsonMapper().createObjectNode().put("physicalId", physicalId);
        ObjectNode attributes = earlier.putObject("attributes");
        before.forEach((key, value) -> {
            if (NEEDED_ATTRS.contains(key) || CfnHandlerAccess.IDENTIFIER_ATTR.equals(key)
                    || !key.startsWith("__Floci")) {
                attributes.put(key, value);
            }
        });
        resource.getAttributes().put(EARLIER_ATTR, earlier.toString());
    }

    private static List<String> recordsOf(Map<String, String> attributes) {
        String records = attributes.get(RECORDS_ATTR);
        return records == null ? List.of() : List.of(records.split(","));
    }

    private static StackResource asFound(StackResource resource, String earlier) {
        JsonNode found = JacksonConfig.jsonMapper().readTree(earlier);
        StackResource before = new StackResource();
        before.setLogicalId(resource.getLogicalId());
        before.setResourceType(resource.getResourceType());
        before.setPhysicalId(JsonNodes.asText(found.path("physicalId")));
        before.setAttributes(JacksonConfig.jsonMapper().convertValue(found.path("attributes"),
                new TypeReference<HashMap<String, String>>() { }));
        return before;
    }

    /**
     * Whether a provisioner may put back what the update in flight changed before it failed, which takes what the
     * rollback of the stack does ({@link #requireUndo}). Where it may not, nothing is put back and the resource is
     * left to that rollback, which asks again and reports the refusal. A check that fails counts as a refusal.
     */
    boolean mayUndo(StackResource resource, String region) {
        if (restores) {
            return true;
        }
        try {
            keepEarlier(resource, physicalId, before);
            requireUndo(resource, region);
            return true;
        } catch (RuntimeException refused) {
            LOG.warnv("The failed update of {0} is not undone: {1}", resource.getLogicalId(), refused.getMessage());
            oweUndo(resource);
            return false;
        }
    }

    /** @see ProvisionContext#noteChange */
    void noteChange(boolean stands) {
        changeStands = stands;
    }

    /** Whether the update has changed the resource where it is, and has not undone that itself. */
    boolean changeStands() {
        return changeStands;
    }

    /** Has the resource keep that its last update is not undone, so the next one writes every property. */
    static void oweUndo(StackResource resource) {
        resource.getAttributes().put(UNDO_OWED_ATTR, "true");
    }

    /**
     * Requires what undoing the update before this one takes, and runs {@code undo}, which does so. Where it is refused
     * or fails, the resource is left to the undo of that update, and not to that of this one, which wrote nothing.
     */
    void finishUndo(StackResource resource, String region, Runnable undo) {
        Map<String, String> current = needed(resource.getAttributes());
        replaceNeeded(resource, earlier);
        if (!restores && handlers.enforces()) {
            requireNeeded(resource, region);
        }
        ChangedMembers.leaveTheRest(resource, owner);
        undo.run();
        replaceNeeded(resource, current);
    }

    /** As {@link #oweUndo}, where only writing the previous properties undoes the update, and nothing refused it yet. */
    static void oweReplay(StackResource resource) {
        resource.getAttributes().putIfAbsent(UNDO_OWED_ATTR, REPLAY);
    }

    static boolean owesReplay(StackResource resource) {
        return REPLAY.equals(resource.getAttributes().get(UNDO_OWED_ATTR));
    }

    /** Whether the last update failed and is not undone, as where that was refused ({@link #mayUndo}). */
    static boolean owesUndo(StackResource resource) {
        return resource.getAttributes().containsKey(UNDO_OWED_ATTR);
    }

    /** An update begins, which writes every property. The rollback that writes the previous ones is not undone. */
    static void beginOwedUndo(StackResource resource, boolean restores) {
        Map<String, String> attributes = resource.getAttributes();
        String owed = attributes.remove(UNDO_OWED_ATTR);
        attributes.remove(OWED_BEFORE_ATTR);
        if (owed != null && !restores) {
            attributes.put(OWED_BEFORE_ATTR, owed);
        }
    }

    /** The last update is undone, so the resource owes nothing of it. */
    static void endOwedUndo(StackResource resource) {
        resource.getAttributes().keySet().removeAll(List.of(UNDO_OWED_ATTR, RECORDS_ATTR, EARLIER_ATTR));
        oweAsBefore(resource);
    }

    /** The resource is what the last update found, which may be half of the one before that. */
    static void oweAsBefore(StackResource resource) {
        String owed = resource.getAttributes().remove(OWED_BEFORE_ATTR);
        if (owed != null) {
            resource.getAttributes().put(UNDO_OWED_ATTR, owed);
        }
    }

    /**
     * What the rollback does to each property that {@link #recorded} has. One that an older version recorded has its
     * name alone, as one that may be taken away. A former value that a condition key reads is given.
     */
    private static Map<String, List<Grant>> undone(StackResource resource, String recorded, CfnUpdatedValues undone) {
        Map<String, List<Grant>> grants = new LinkedHashMap<>();
        for (String each : recorded.split(",")) {
            String[] property = each.split("=");
            Grant grant = property.length == 1 ? Grant.TAKE : Grant.valueOf(property[1]);
            grants.computeIfAbsent(property[0], name -> new ArrayList<>()).add(grant == Grant.TAKE
                    && undone.gives(resource.getResourceType(), property[0]) ? Grant.GIVE : grant);
        }
        return grants;
    }

    /** The update is done, so nothing of it is undone any more. */
    static void done(StackResource resource) {
        resource.getAttributes().keySet().removeAll(
                List.of(VALUES_ATTR, TAGS_ATTR, MovedTags.SNAPSHOT_ATTR, ChangedMembers.CHANGED_ATTR, OWED_BEFORE_ATTR,
                        RECORDS_ATTR, EARLIER_ATTR));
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

    /**
     * Whether the provisioner recorded nothing with {@code resource} since that had the attributes {@code found}. What
     * it asked for is no such record. One made anew can say the same as before, but is another string.
     */
    static boolean recordedNothing(StackResource resource, Map<String, String> found) {
        return found.keySet().stream()
                .allMatch(key -> NEEDED_ATTRS.contains(key) || resource.getAttributes().containsKey(key))
                && addedNothing(resource, found);
    }

    /** As {@link #recordedNothing}, also where the provisioner dropped something of {@code found}. */
    static boolean addedNothing(StackResource resource, Map<String, String> found) {
        return resource.getAttributes().entrySet().stream().allMatch(record -> NEEDED_ATTRS.contains(record.getKey())
                || record.getValue() == found.get(record.getKey()));
    }

    /** The provision failed; one that made the resource is finished by the next update, whatever that changes. */
    static void failed(StackResource resource, String existingPhysicalId) {
        if (!ProvisionContext.isUpdate(existingPhysicalId) && ProvisionContext.isUpdate(resource.getPhysicalId())) {
            resource.getAttributes().put(UNFINISHED_ATTR, "true");
        }
    }

    /**
     * What a failed update needed goes with the resource put back in its place, for an undo that is tried again. Where
     * that still has what undoes an earlier update, it keeps what this needs beside it.
     *
     * @param records has the provisioner of the resource carry what the update is undone from
     */
    static void carry(StackResource previous, StackResource attempted, Runnable records) {
        if (CfnRollback.WROTE_NOTHING.equals(
                attempted.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR))) {
            records.run();
            return;
        }
        Map<String, String> before = new HashMap<>(previous.getAttributes());
        replaceNeeded(previous, needed(attempted.getAttributes()));
        if (attempted.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR)) {
            // The undo that is still to come is that of this update, and what was owed before it stays owed after it.
            beginOwedUndo(previous, false);
        }
        records.run();
        keepEarlier(previous, previous.getPhysicalId(), before);
        keepRecords(previous, new TreeSet<>(recordsOf(previous.getAttributes())), before);
    }

    private static Map<String, String> needed(Map<String, String> attributes) {
        Map<String, String> needed = new HashMap<>(attributes);
        needed.keySet().retainAll(NEEDED_ATTRS);
        return needed;
    }

    private static void replaceNeeded(StackResource resource, Map<String, String> needed) {
        forget(resource);
        resource.getAttributes().putAll(needed);
    }
}
