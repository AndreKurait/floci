package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.identitystore.IdentityStoreService;
import io.floci.aws.services.identitystore.model.User;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Provisions the users, groups and group memberships of an identity store. Each request is held to what a direct one
 * is: the account may change the store, and who runs the stack operation may make the call. {@code Ref} is the ARN of
 * a user, and {@code <ID>|<identity store>} of the others.
 */
@ApplicationScoped
public class IdentityStoreCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String USER = "AWS::IdentityStore::User";
    private static final String GROUP = "AWS::IdentityStore::Group";
    private static final String MEMBERSHIP = "AWS::IdentityStore::GroupMembership";

    /** The attributes of a user and a group that an update changes in place, by the name an operation gives them. */
    private static final Map<String, String> USER_PATHS = paths("Birthdate", "DisplayName", "Locale", "Name",
            "NickName", "PreferredLanguage", "ProfileUrl", "Timezone", "Title", "UserType", "Website");
    private static final Map<String, String> GROUP_PATHS = paths("Description", "DisplayName");

    private final IdentityStoreService identityStore;
    private final SsoAdminService sso;
    private final CfnResourceAccess access;
    private final RegionResolver regions;

    @Inject
    public IdentityStoreCfnProvisioner(IdentityStoreService identityStore, SsoAdminService sso,
                                       CfnResourceAccess access, RegionResolver regions) {
        this.identityStore = identityStore;
        this.sso = sso;
        this.access = access;
        this.regions = regions;
    }

    private static Map<String, String> paths(String... names) {
        Map<String, String> paths = new TreeMap<>();
        for (String name : names) {
            paths.put(name, Character.toLowerCase(name.charAt(0)) + name.substring(1));
        }
        return paths;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(USER, GROUP, MEMBERSHIP);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        String type = r.getResourceType();
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(type, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        switch (r.getResourceType()) {
            case USER -> user(r, values, creates, ctx);
            case GROUP -> group(r, values, creates, ctx);
            case MEMBERSHIP -> membership(r, values, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, Map.of(), digest);
    }

    private void user(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        if (creates) {
            ObjectNode request = asked("CreateUser", take(values, "IdentityStoreId", "UserName", "Name", "DisplayName",
                    "NickName", "ProfileUrl", "Emails", "Addresses", "PhoneNumbers", "UserType", "Title",
                    "PreferredLanguage", "Locale", "Timezone", "Photos", "Website", "Birthdate", "Roles"),
                    ctx.region());
            create(USER, text(values, "UserName"), "ConflictException", () -> r.setPhysicalId(
                    RequestResources.idArn("identitystore", "User", identityStore.createUser(request).userId(),
                            regions.partitionForRegion(ctx.region()), ctx.region(), "")));
        } else {
            update(r, USER_PATHS, values, "UpdateUser", ctx);
        }
        User user = identityStore.describeUser(named(USER, r.getPhysicalId()));
        r.getAttributes().put("Arn", r.getPhysicalId());
        r.getAttributes().put("UserId", user.userId());
        r.getAttributes().put("UserStatus", user.status());
        r.getAttributes().put("CreatedAt", user.createdAt());
        r.getAttributes().put("UpdatedAt", user.updatedAt());
    }

    private void group(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        if (creates) {
            ObjectNode request = asked("CreateGroup", take(values, "IdentityStoreId", "DisplayName", "Description"),
                    ctx.region());
            create(GROUP, text(values, "DisplayName"), "ConflictException", () -> r.setPhysicalId(
                    identityStore.createGroup(request).groupId() + "|" + text(values, "IdentityStoreId")));
        } else {
            update(r, GROUP_PATHS, values, "UpdateGroup", ctx);
        }
        r.getAttributes().put("GroupId", text(named(GROUP, r.getPhysicalId()), "GroupId"));
    }

    private void membership(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        if (creates) {
            ObjectNode request = asked("CreateGroupMembership",
                    take(values, "IdentityStoreId", "GroupId", "MemberId"), ctx.region());
            create(MEMBERSHIP, text(values, "GroupId") + "|" + text(values.path("MemberId"), "UserId"),
                    "ConflictException", () -> r.setPhysicalId(identityStore.createMembership(request).membershipId()
                            + "|" + text(values, "IdentityStoreId")));
        }
        r.getAttributes().put("MembershipId", text(named(MEMBERSHIP, r.getPhysicalId()), "MembershipId"));
    }

    /** Sets the attributes the template has; one it no longer has stays as it is. */
    private void update(StackResource r, Map<String, String> paths, JsonNode values, String operation,
                        ProvisionContext ctx) {
        ObjectNode request = named(r.getResourceType(), r.getPhysicalId());
        ArrayNode operations = request.putArray("Operations");
        paths.forEach((name, path) -> {
            if (values.hasNonNull(name)) {
                operations.addObject().put("AttributePath", path).set("AttributeValue", values.get(name));
            }
        });
        if (!operations.isEmpty()) {
            asked(operation, request, ctx.region());
            change(r, null, Map.of(), ctx, () -> write(r.getResourceType(), request));
        }
    }

    private void write(String resourceType, ObjectNode request) {
        if (USER.equals(resourceType)) {
            identityStore.updateUser(request);
        } else {
            identityStore.updateGroup(request);
        }
    }

    /** {@code request}, once the account may change its identity store and who runs the stack operation may make it. */
    private ObjectNode asked(String operation, ObjectNode request, String region) {
        sso.requireIdentityStoreAccess(text(request, "IdentityStoreId"), regions.getAccountId(), true);
        access.require("identitystore:" + operation, request, region);
        return request;
    }

    /** The members by which a request names what {@code physicalId} is. */
    private ObjectNode named(String resourceType, String physicalId) {
        ObjectNode request = MAPPER.createObjectNode();
        if (USER.equals(resourceType)) {
            String id = AwsArnUtils.afterLastSlash(physicalId);
            return request.put("UserId", id).put("IdentityStoreId", identityStore.findUser(id)
                    .orElseThrow(() -> notFound(resourceType, physicalId)).identityStoreId());
        }
        String[] parts = physicalId.split("\\|", 2);
        if (parts.length != 2) {
            throw notFound(resourceType, physicalId);
        }
        return request.put(GROUP.equals(resourceType) ? "GroupId" : "MembershipId", parts[0])
                .put("IdentityStoreId", parts[1]);
    }

    private static AwsException notFound(String resourceType, String physicalId) {
        return new AwsException("ResourceNotFoundException", resourceType + " not found: " + physicalId, 400);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            ObjectNode request = named(resourceType, physicalId);
            switch (resourceType) {
                case USER -> identityStore.deleteUser(asked("DeleteUser", request, region));
                case GROUP -> identityStore.deleteGroup(asked("DeleteGroup", request, region));
                default -> identityStore.deleteMembership(asked("DeleteGroupMembership", request, region));
            }
        }, "ResourceNotFoundException");
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        ObjectNode request = named(resourceType, physicalId);
        return USER.equals(resourceType) ? identityStore.describeUser(request).attributes()
                : identityStore.describeGroup(request).attributes();
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        ObjectNode request = named(resourceType, physicalId);
        ArrayNode operations = request.putArray("Operations");
        (USER.equals(resourceType) ? USER_PATHS : GROUP_PATHS).forEach((name, path) ->
                operations.addObject().put("AttributePath", path).set("AttributeValue", held.get(name)));
        write(resourceType, request);
    }

    @Override
    Map<String, String> heldTags(String id, String region) {
        return Map.of();
    }

    @Override
    void tag(String id, Map<String, String> tags, String region) {
        throw new UnsupportedOperationException("These types have no tags");
    }

    @Override
    void untag(String id, List<String> keys, String region) {
        throw new UnsupportedOperationException("These types have no tags");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
