package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.iam.IamRequestShapes;
import io.floci.aws.services.iam.model.IamGroup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Provisions {@code AWS::IAM::Group}. {@code Path}, {@code ManagedPolicyArns} and {@code Policies} update in place,
 * a new {@code GroupName} replaces the group. An update changes the policies the stack declared before or declares now,
 * so one added outside the stack stays, and a failed update puts back what the group had of them.
 */
@ApplicationScoped
public class IamGroupCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::IAM::Group";
    private static final String NOT_FOUND = "NoSuchEntity";
    private static final String SNAPSHOT_ATTR = "__FlociIamGroupUpdateSnapshot";
    // Restored with the public attributes when a replacement is rolled back.
    private static final String MANAGED_ARNS_ATTR = CfnRollback.USES_ATTR_PREFIX + "GroupManagedPolicyArns";
    private static final String INLINE_NAMES_ATTR = CfnRollback.USES_ATTR_PREFIX + "GroupInlinePolicyNames";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final CfnIam iam;

    @Inject
    public IamGroupCfnProvisioner(CfnIam iam) {
        this.iam = iam;
    }

    /**
     * What a stack decides of a group: its path, null to leave it, the managed policies attached to it and its inline
     * policies.
     */
    private record Settings(String path, Set<String> managedArns, Map<String, String> inlinePolicies) { }

    /** A put of an inline policy: a new document is checked, an earlier one goes back as it was. */
    @FunctionalInterface
    private interface InlinePolicyWriter {
        void write(String groupName, String policyName, String document);
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return properties.identifying(id -> iam.getGroup(id.getFirst()) != null);
    }

    @Override
    public boolean requiresItsRequests(String resourceType) {
        return true;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        boolean stub = ctx.isUpdate() && CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        NamedChange change = ctx.changes(TYPE, props, ctx.resolveOptional(props, "GroupName"), r.getLogicalId(),
                128, false, UnaryOperator.identity(), stub);
        String groupName = change.name();
        Settings desired = settings(groupName, props, ctx);

        IamGroup current = ctx.isUpdate() && !change.replaces() && !stub ? find(groupName).orElse(null) : null;
        if (current == null) {
            // One a skipped rollback left describes a group that is replaced or gone.
            r.getAttributes().remove(SNAPSHOT_ATTR);
            create(r, groupName, desired, ctx);
            recordPolicies(r, desired.managedArns(), desired.inlinePolicies().keySet());
        } else {
            update(r, current, desired, props, ctx);
        }
        r.getAttributes().put("Arn", iam.getGroup(groupName).getArn());
    }

    private void create(StackResource r, String groupName, Settings desired, ProvisionContext ctx) {
        iam.createGroup(groupName, desired.path());
        r.setPhysicalId(groupName);
        CfnRollback.guarded(r, ctx, true, () -> delete(TYPE, groupName, ctx.region()), () -> { },
                () -> settle(groupName, desired, Set.of(), Set.of(), iam::putGroupPolicy));
        if (ctx.isUpdate() && groupName.equals(ctx.priorPhysicalId())) {
            // The one the update started from was gone, so a rollback deletes this one.
            CfnRollback.recordCreatedByUpdate(r, ctx, SNAPSHOT_ATTR);
        }
    }

    private void update(StackResource r, IamGroup current, Settings template, JsonNode props, ProvisionContext ctx) {
        Set<String> ownedArns = CfnTrackedSets.read(r, MANAGED_ARNS_ATTR);
        Set<String> ownedNames = CfnTrackedSets.read(r, INLINE_NAMES_ATTR);
        // What the update leaves as the template had it stays as the group has it, also where it was changed outside
        // the stack.
        boolean leavesPath = ctx.leaves(TYPE, props, "Path");
        boolean leavesManaged = ctx.leaves(TYPE, props, "ManagedPolicyArns");
        boolean leavesInline = ctx.leaves(TYPE, props, "Policies");
        Settings desired = new Settings(leavesPath ? null : template.path(),
                leavesManaged ? Set.of() : template.managedArns(), leavesInline ? Map.of() : template.inlinePolicies());
        Set<String> touchedArns = leavesManaged ? Set.of() : union(ownedArns, desired.managedArns());
        Set<String> touchedNames = leavesInline ? Set.of() : union(ownedNames, desired.inlinePolicies().keySet());

        ObjectNode snapshot = MAPPER.createObjectNode().put("path", leavesPath ? null : current.getPath());
        addAll(snapshot, "ownedArns", ownedArns);
        addAll(snapshot, "ownedNames", ownedNames);
        addAll(snapshot, "touchedArns", touchedArns);
        addAll(snapshot, "touchedNames", touchedNames);
        addAll(snapshot, "managedArns",
                current.getAttachedPolicyArns().stream().filter(touchedArns::contains).toList());
        ObjectNode inline = snapshot.putObject("inlinePolicies");
        current.getInlinePolicies().forEach((name, document) -> {
            if (touchedNames.contains(name)) {
                inline.put(name, document);
            }
        });
        Map<String, String> found = new HashMap<>(r.getAttributes());
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        // Where the update fails and is not undone, what it gave may be there still, for the next one to take off.
        Set<String> given = new LinkedHashSet<>(desired.managedArns());
        given.removeAll(current.getAttachedPolicyArns());
        recordPolicies(r, union(ownedArns, given), ownedNames);
        InlinePolicyWriter recorded = (group, policy, document) -> {
            iam.putGroupPolicy(group, policy, document);
            CfnTrackedSets.write(r, INLINE_NAMES_ATTR,
                    union(CfnTrackedSets.read(r, INLINE_NAMES_ATTR), Set.of(policy)));
        };
        JsonNode before = MAPPER.valueToTree(current);
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> {
                    restore(r, snapshot);
                    r.getAttributes().remove(SNAPSHOT_ATTR);
                },
                () -> settle(current.getGroupName(), desired, touchedArns, touchedNames, recorded),
                () -> CfnRollback.leftAsFound(r, found, SNAPSHOT_ATTR,
                        () -> before.equals(MAPPER.valueToTree(iam.getGroup(current.getGroupName())))));
        recordPolicies(r, CfnTrackedSets.after(leavesManaged, ownedArns, template.managedArns()),
                CfnTrackedSets.after(leavesInline, ownedNames, template.inlinePolicies().keySet()));
    }

    /** Records the policies that the stack gave the group. */
    private static void recordPolicies(StackResource r, Collection<String> managedArns, Collection<String> inlineNames) {
        CfnTrackedSets.write(r, MANAGED_ARNS_ATTR, managedArns);
        CfnTrackedSets.write(r, INLINE_NAMES_ATTR, inlineNames);
    }

    private void restore(StackResource r, JsonNode snapshot) {
        Map<String, String> inline = new LinkedHashMap<>();
        snapshot.path("inlinePolicies").properties()
                .forEach(policy -> inline.put(policy.getKey(), JsonNodes.asText(policy.getValue())));
        Settings earlier = new Settings(CfnRollback.snapshotText(snapshot, "path"), texts(snapshot, "managedArns"),
                inline);
        settle(r.getPhysicalId(), earlier, texts(snapshot, "touchedArns"), texts(snapshot, "touchedNames"),
                iam::restoreGroupPolicy);
        r.getAttributes().put("Arn", iam.getGroup(r.getPhysicalId()).getArn());
        recordPolicies(r, texts(snapshot, "ownedArns"), texts(snapshot, "ownedNames"));
    }

    /** Gives the group these settings; of its other policies, the ones named in {@code arns} and {@code names} go. */
    private void settle(String groupName, Settings desired, Set<String> arns, Set<String> names,
                        InlinePolicyWriter inlinePolicies) {
        IamGroup group = iam.getGroup(groupName);
        List<String> attached = List.copyOf(group.getAttachedPolicyArns());
        Map<String, String> inline = Map.copyOf(group.getInlinePolicies());
        if (desired.path() != null && !desired.path().equals(group.getPath())) {
            iam.updateGroup(groupName, desired.path());
        }
        desired.managedArns().stream().filter(arn -> !attached.contains(arn))
                .forEach(arn -> iam.attachGroupPolicy(groupName, arn));
        names.stream().filter(name -> inline.containsKey(name) && !desired.inlinePolicies().containsKey(name))
                .forEach(name -> iam.deleteGroupPolicy(groupName, name));
        // The ones that shrink first, as IAM limits the size of all of a group's inline policies together.
        desired.inlinePolicies().entrySet().stream()
                .filter(policy -> !policy.getValue().equals(inline.get(policy.getKey())))
                .sorted(Comparator.comparingInt(policy -> policy.getValue().length()
                        - inline.getOrDefault(policy.getKey(), "").length()))
                .forEach(policy -> inlinePolicies.write(groupName, policy.getKey(), policy.getValue()));
        arns.stream().filter(arn -> attached.contains(arn) && !desired.managedArns().contains(arn))
                .forEach(arn -> iam.detachGroupPolicy(groupName, arn));
    }

    private Settings settings(String groupName, JsonNode props, ProvisionContext ctx) {
        String path = ctx.resolveOptional(props, "Path");
        MultivaluedMap<String, String> request = new MultivaluedHashMap<>();
        request.putSingle("GroupName", groupName);
        request.putSingle("Path", path == null ? "/" : path);
        IamRequestShapes.check("CreateGroup", request);

        Set<String> managedArns = new LinkedHashSet<>();
        ctx.resolveStringList(props, "ManagedPolicyArns").forEach(arn -> managedArns.add(iam.canonicalPolicyArn(arn)));
        Map<String, String> inlinePolicies = new LinkedHashMap<>();
        if (props != null && props.has("Policies")) {
            for (JsonNode policy : ctx.engine().resolvePropertyShape(props.get("Policies"))) {
                String name = ctx.resolveOptional(policy, "PolicyName");
                String document = policy.has("PolicyDocument")
                        ? ctx.engine().resolveJsonAttributeStrict(policy.get("PolicyDocument")) : null;
                if (name == null || name.isBlank() || document == null) {
                    throw invalid("An inline policy on group " + groupName
                            + " needs a PolicyName and a PolicyDocument.");
                }
                if (inlinePolicies.put(name, document) != null) {
                    throw invalid("Group " + groupName + " has more than one inline policy named " + name + ".");
                }
            }
        }
        return new Settings(request.getFirst("Path"), managedArns, inlinePolicies);
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationError", message, 400);
    }

    private Optional<IamGroup> find(String groupName) {
        try {
            return Optional.of(iam.getGroup(groupName));
        } catch (AwsException e) {
            if (NOT_FOUND.equals(e.getErrorCode())) {
                return Optional.empty();
            }
            throw e;
        }
    }

    private static Set<String> union(Set<String> first, Set<String> second) {
        Set<String> all = new LinkedHashSet<>(first);
        all.addAll(second);
        return all;
    }

    private static void addAll(ObjectNode snapshot, String field, Collection<String> values) {
        values.forEach(snapshot.putArray(field)::add);
    }

    private static Set<String> texts(JsonNode snapshot, String field) {
        Set<String> values = new LinkedHashSet<>();
        snapshot.path(field).forEach(value -> values.add(JsonNodes.asText(value)));
        return values;
    }

    /** Takes every policy off the group. One that still has users keeps them and is refused, as IAM refuses it. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        IamGroup group = find(physicalId).orElse(null);
        if (group == null) {
            return;
        }
        // Asked before a policy goes: users the stack did not add would stay in the group without its Deny.
        if (!group.getUserNames().isEmpty()) {
            throw new AwsException("DeleteConflict", "Cannot delete entity, must remove users from group first.", 409);
        }
        for (String policyArn : new ArrayList<>(group.getAttachedPolicyArns())) {
            CfnDeletes.safeDelete("attached policy " + policyArn + " on group", physicalId,
                    () -> iam.detachGroupPolicy(physicalId, policyArn), NOT_FOUND);
        }
        for (String policyName : new ArrayList<>(group.getInlinePolicies().keySet())) {
            CfnDeletes.safeDelete("inline policy " + policyName + " on group", physicalId,
                    () -> iam.deleteGroupPolicy(physicalId, policyName), NOT_FOUND);
        }
        CfnDeletes.safeDelete("IAM group", physicalId, () -> iam.deleteGroup(physicalId), NOT_FOUND);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return true;
        }
        if (!CfnRollback.undoCreatedByUpdate(resource, snapshot, SNAPSHOT_ATTR, null,
                (name, region) -> delete(TYPE, name, region))) {
            restore(resource, snapshot);
            resource.getAttributes().remove(SNAPSHOT_ATTR);
        }
        return true;
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT_ATTR);
    }

    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return resource.getAttributes().containsKey(SNAPSHOT_ATTR);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }
}
