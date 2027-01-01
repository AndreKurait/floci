package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::IAM::UserToGroupAddition}, which makes users members of a group. {@code Ref} is a generated
 * name. Both properties update in place: the new members are added before the ones the template dropped are removed,
 * and a failed update undoes both. A delete removes the users the template named from the group.
 */
@ApplicationScoped
public class IamUserToGroupAdditionCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::IAM::UserToGroupAddition";
    private static final String SNAPSHOT_ATTR = "__FlociIamUserToGroupAdditionUpdateSnapshot";
    // Attributes of this kind also have the stack delete the membership before the group and the users.
    private static final String GROUP_ATTR = CfnRollback.USES_ATTR_PREFIX + "GroupName";
    private static final String USER_ATTR_PREFIX = CfnRollback.USES_ATTR_PREFIX + "UserName.";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final CfnIam iam;

    @Inject
    public IamUserToGroupAdditionCfnProvisioner(CfnIam iam) {
        this.iam = iam;
    }

    private record Membership(String groupName, String userName) { }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public boolean requiresItsRequests(String resourceType) {
        return true;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(SNAPSHOT_ATTR);
        String groupName = ctx.resolveOptional(props, "GroupName");
        if (groupName == null || groupName.isBlank() || !props.has("Users")) {
            throw new AwsException("ValidationError", TYPE + " requires GroupName and Users.", 400);
        }
        iam.getGroup(groupName);
        Set<Membership> desired = new LinkedHashSet<>();
        ctx.resolveStringList(props, "Users").forEach(user -> desired.add(new Membership(groupName, user)));
        Set<Membership> recorded = recorded(r);
        List<Membership> added = desired.stream().filter(membership -> !holds(membership)).toList();
        List<Membership> removed = recorded.stream()
                .filter(membership -> !desired.contains(membership) && holds(membership)).toList();

        ObjectNode snapshot = MAPPER.createObjectNode();
        write(snapshot.putArray("recorded"), recorded);
        write(snapshot.putArray("added"), added);
        write(snapshot.putArray("removed"), removed);
        if (ctx.isUpdate()) {
            r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        } else {
            r.setPhysicalId(ctx.generatePhysicalName(r.getLogicalId(), 128, false));
            // What the stack's rollback removes when the undo below fails.
            record(r, added);
        }
        Runnable undo = () -> restore(r, snapshot);
        CfnRollback.guarded(r, ctx, !ctx.isUpdate(), undo, undo, () -> {
            added.forEach(membership -> {
                if (ctx.takesFormerValues()) {
                    iam.restoreUserInGroup(membership.groupName(), membership.userName());
                } else {
                    iam.addUserToGroup(membership.groupName(), membership.userName(), removed.stream()
                            .filter(left -> left.userName().equals(membership.userName()))
                            .map(Membership::groupName).toList());
                }
            });
            removed.forEach(this::remove);
        });
        record(r, desired);
    }

    private boolean holds(Membership membership) {
        try {
            return iam.getUser(membership.userName()).getGroupNames().contains(membership.groupName());
        } catch (AwsException e) {
            if ("NoSuchEntity".equals(e.getErrorCode())) {
                // Adding the user then answers that there is none.
                return false;
            }
            throw e;
        }
    }

    private void remove(Membership membership) {
        if (holds(membership)) {
            CfnDeletes.safeDelete("member " + membership.userName() + " of IAM group", membership.groupName(),
                    () -> iam.removeUserFromGroup(membership.groupName(), membership.userName()), "NoSuchEntity");
        }
    }

    private void restore(StackResource r, JsonNode snapshot) {
        read(snapshot, "removed").forEach(
                membership -> iam.restoreUserInGroup(membership.groupName(), membership.userName()));
        read(snapshot, "added").forEach(this::remove);
        record(r, read(snapshot, "recorded"));
    }

    private static Set<Membership> recorded(StackResource r) {
        Set<Membership> memberships = new LinkedHashSet<>();
        String groupName = r.getAttributes().get(GROUP_ATTR);
        for (Map.Entry<String, String> attribute : r.getAttributes().entrySet()) {
            if (groupName != null && attribute.getKey().startsWith(USER_ATTR_PREFIX)) {
                memberships.add(new Membership(groupName, attribute.getValue()));
            }
        }
        return memberships;
    }

    private static void record(StackResource r, Iterable<Membership> memberships) {
        r.getAttributes().keySet().removeIf(key -> key.equals(GROUP_ATTR) || key.startsWith(USER_ATTR_PREFIX));
        for (Membership membership : memberships) {
            r.getAttributes().put(GROUP_ATTR, membership.groupName());
            r.getAttributes().put(USER_ATTR_PREFIX + membership.userName(), membership.userName());
        }
        CfnWrittenPolicy.claim(r.getAttributes(), recorded(r).stream()
                .map(IamUserToGroupAdditionCfnProvisioner::claimKey).toList(), null);
    }

    private static String claimKey(Membership membership) {
        return "iam:Member:" + membership.groupName() + ":" + membership.userName();
    }

    private static void write(ArrayNode list, Iterable<Membership> memberships) {
        for (Membership membership : memberships) {
            list.addObject().put("group", membership.groupName()).put("user", membership.userName());
        }
    }

    private static Set<Membership> read(JsonNode snapshot, String field) {
        Set<Membership> memberships = new LinkedHashSet<>();
        for (JsonNode entry : snapshot.path(field)) {
            memberships.add(new Membership(JsonNodes.asText(entry.path("group")),
                    JsonNodes.asText(entry.path("user"))));
        }
        return memberships;
    }

    @Override
    public void delete(StackResource resource, String region) {
        recorded(resource).forEach(this::remove);
    }

    /**
     * What a rollback could not delete is one more addition than the template has. It leaves the members that another
     * addition has declared since, which found them in the group.
     */
    @Override
    public void delete(StackResource resource, String region, Collection<StackResource> peers) {
        List<Map<String, String>> claims = resource.getAttributes().containsKey(CfnRollback.UNDELETED_CREATE_ATTR)
                ? CfnWrittenPolicy.attributesOf(peers) : List.of();
        recorded(resource).stream().filter(membership -> !CfnWrittenPolicy.isClaimed(claims, claimKey(membership)))
                .forEach(this::remove);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot != null) {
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
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return CfnResourceProvisioner.super.completeUpdate(resource);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        CfnResourceProvisioner.super.clearUpdate(resource);
    }
}
