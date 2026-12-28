package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.memorydb.MemoryDbParameterGroupService;
import io.floci.aws.services.memorydb.MemoryDbParameterGroupService.ParameterValue;
import io.floci.aws.services.memorydb.MemoryDbParameterGroupTarget;
import io.floci.aws.services.memorydb.MemoryDbService;
import io.floci.aws.services.memorydb.model.Acl;
import io.floci.aws.services.memorydb.model.AuthMode;
import io.floci.aws.services.memorydb.model.Cluster;
import io.floci.aws.services.memorydb.model.MemoryDbParameterGroup;
import io.floci.aws.services.memorydb.model.SubnetGroup;
import io.floci.aws.services.memorydb.model.User;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions the clusters, users, ACLs, subnet groups and parameter groups of Amazon MemoryDB. {@code Ref} is the name
 * of each. An update leaves a setting that the template drops as it is, as MemoryDB's own update operations do.
 */
@ApplicationScoped
public class MemoryDbCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String CLUSTER = "AWS::MemoryDB::Cluster";
    private static final String USER = "AWS::MemoryDB::User";
    private static final String ACL = "AWS::MemoryDB::ACL";
    private static final String SUBNETS = "AWS::MemoryDB::SubnetGroup";
    private static final String PARAMETERS = "AWS::MemoryDB::ParameterGroup";
    /** The most parameters that one UpdateParameterGroup or ResetParameterGroup takes. */
    private static final int PARAMETERS_MAX = 20;

    private final MemoryDbService memoryDb;
    private final MemoryDbParameterGroupService parameterGroups;

    @Inject
    public MemoryDbCfnProvisioner(MemoryDbService memoryDb, MemoryDbParameterGroupService parameterGroups) {
        this.memoryDb = memoryDb;
        this.parameterGroups = parameterGroups;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(CLUSTER, USER, ACL, SUBNETS, PARAMETERS);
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
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        switch (r.getResourceType()) {
            case CLUSTER -> cluster(r, values, tags, creates, ctx);
            case USER -> user(r, values, tags, creates, ctx);
            case ACL -> acl(r, values, tags, creates, ctx);
            case SUBNETS -> subnetGroup(r, values, tags, creates, ctx);
            case PARAMETERS -> parameterGroup(r, values, tags, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void cluster(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                         ProvisionContext ctx) {
        String region = ctx.region();
        Cluster settings = new Cluster();
        settings.setDescription(text(values, "Description"));
        settings.setNodeType(text(values, "NodeType"));
        settings.setEngine(text(values, "Engine"));
        settings.setEngineVersion(text(values, "EngineVersion"));
        settings.setAclName(text(values, "ACLName"));
        settings.setNumberOfShards(values.path("NumShards").asInt(0));
        settings.setNumberOfReplicasPerShard(number(values, "NumReplicasPerShard"));
        settings.setAutoMinorVersionUpgrade(flag(values, "AutoMinorVersionUpgrade"));
        settings.setParameterGroupName(text(values, "ParameterGroupName"));
        settings.setSecurityGroupIds(texts(values, "SecurityGroupIds"));
        settings.setMaintenanceWindow(text(values, "MaintenanceWindow"));
        settings.setSnapshotWindow(text(values, "SnapshotWindow"));
        settings.setSnapshotRetentionLimit(number(values, "SnapshotRetentionLimit"));
        settings.setSnsTopicArn(text(values, "SnsTopicArn"));
        settings.setSnsTopicStatus(text(values, "SnsTopicStatus"));
        if (creates) {
            String name = text(values, "ClusterName");
            settings.setName(name);
            settings.setSubnetGroupName(text(values, "SubnetGroupName"));
            // A cluster encrypts in transit unless the template turns it off, as CreateCluster does.
            settings.setTlsEnabled(!Boolean.FALSE.equals(flag(values, "TLSEnabled")));
            settings.setTags(new LinkedHashMap<>(tags));
            create(CLUSTER, name, "ClusterAlreadyExistsFault",
                    () -> r.setPhysicalId(memoryDb.createCluster(settings, region).getName()));
        } else {
            change(r, arn(CLUSTER, r.getPhysicalId(), region), tags, ctx,
                    () -> memoryDb.updateCluster(r.getPhysicalId(), settings, region));
        }
        Cluster cluster = memoryDb.getCluster(r.getPhysicalId(), region);
        r.getAttributes().put("ARN", cluster.getArn());
        r.getAttributes().put("Status", cluster.getStatus().wireValue());
        r.getAttributes().put("ClusterEndpoint.Address", cluster.getClusterEndpoint().address());
        r.getAttributes().put("ClusterEndpoint.Port", String.valueOf(cluster.getClusterEndpoint().port()));
    }

    private void user(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                      ProvisionContext ctx) {
        String region = ctx.region();
        JsonNode authentication = values.path("AuthenticationMode");
        AuthMode mode = AuthMode.fromWire(text(authentication, "Type"));
        List<String> passwords = texts(authentication, "Passwords");
        String access = text(values, "AccessString");
        if (creates) {
            User user = new User();
            user.setName(text(values, "UserName"));
            user.setAuthMode(mode);
            user.setPasswords(passwords);
            user.setAccessString(access);
            user.setTags(new LinkedHashMap<>(tags));
            create(USER, user.getName(), "UserAlreadyExistsFault",
                    () -> r.setPhysicalId(memoryDb.createUser(user, region).getName()));
        } else {
            change(r, arn(USER, r.getPhysicalId(), region), tags, ctx,
                    () -> memoryDb.updateUser(r.getPhysicalId(), mode, passwords, access, region));
        }
        User user = findUser(r.getPhysicalId(), region);
        r.getAttributes().put("Arn", user.getArn());
        r.getAttributes().put("Status", user.getStatus());
    }

    private void acl(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                     ProvisionContext ctx) {
        String region = ctx.region();
        List<String> users = texts(values, "UserNames");
        if (creates) {
            Acl acl = new Acl();
            acl.setName(text(values, "ACLName"));
            acl.setUserNames(users == null ? List.of() : users);
            acl.setTags(new LinkedHashMap<>(tags));
            create(ACL, acl.getName(), "ACLAlreadyExistsFault",
                    () -> r.setPhysicalId(memoryDb.createAcl(acl, region).getName()));
        } else {
            if (users != null) {
                List<String> now = findAcl(r.getPhysicalId(), region).getUserNames();
                List<String> add = added(users, now);
                List<String> remove = added(now, users);
                // An update that changes no member makes no UpdateACL call, which AWS refuses, so it needs no right
                // to make one. Otherwise the call is checked as the request itself, which names each user gained or lost.
                if (!add.isEmpty() || !remove.isEmpty()) {
                    ObjectNode request = MAPPER.createObjectNode().put("ACLName", r.getPhysicalId());
                    add.forEach(request.putArray("UserNamesToAdd")::add);
                    remove.forEach(request.putArray("UserNamesToRemove")::add);
                    ctx.requireCall(r, "memorydb:UpdateACL", request);
                }
            }
            change(r, arn(ACL, r.getPhysicalId(), region), tags, ctx, () -> {
                if (users != null) {
                    setMembers(r.getPhysicalId(), users, region);
                }
            });
        }
        Acl acl = findAcl(r.getPhysicalId(), region);
        r.getAttributes().put("Arn", acl.getArn());
        r.getAttributes().put("Status", acl.getStatus());
    }

    private void setMembers(String acl, List<String> users, String region) {
        List<String> now = findAcl(acl, region).getUserNames();
        List<String> add = added(users, now);
        List<String> remove = added(now, users);
        // An update that leaves the members as they are names nothing to add or remove, which UpdateACL refuses.
        if (!add.isEmpty() || !remove.isEmpty()) {
            memoryDb.updateAcl(acl, add, remove, region);
        }
    }

    private static List<String> added(List<String> users, List<String> before) {
        return users.stream().filter(user -> !before.contains(user)).toList();
    }

    private void subnetGroup(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                             ProvisionContext ctx) {
        String region = ctx.region();
        String description = text(values, "Description");
        List<String> subnets = texts(values, "SubnetIds");
        if (creates) {
            String name = text(values, "SubnetGroupName");
            create(SUBNETS, name, "SubnetGroupAlreadyExistsFault", () -> r.setPhysicalId(memoryDb.createSubnetGroup(
                    name, description, subnets, new LinkedHashMap<>(tags), region).getName()));
        } else {
            change(r, arn(SUBNETS, r.getPhysicalId(), region), tags, ctx,
                    () -> memoryDb.updateSubnetGroup(r.getPhysicalId(), description, subnets, region));
        }
        r.getAttributes().put("ARN", arn(SUBNETS, r.getPhysicalId(), region));
    }

    private void parameterGroup(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                                ProvisionContext ctx) {
        String region = ctx.region();
        Map<String, String> parameters = new LinkedHashMap<>();
        values.path("Parameters").properties().forEach(parameter ->
                parameters.put(parameter.getKey(), JsonNodes.asText(parameter.getValue())));
        if (creates) {
            String name = text(values, "ParameterGroupName");
            create(PARAMETERS, name, "ParameterGroupAlreadyExistsFault", () -> r.setPhysicalId(parameterGroups.create(
                    name, text(values, "Family"), text(values, "Description"), tags, region).name()));
            setParameters(r.getPhysicalId(), parameters, region);
        } else {
            change(r, arn(PARAMETERS, r.getPhysicalId(), region), tags, ctx,
                    () -> setParameters(r.getPhysicalId(), parameters, region));
        }
        r.getAttributes().put("ARN", arn(PARAMETERS, r.getPhysicalId(), region));
    }

    private void setParameters(String group, Map<String, String> parameters, String region) {
        List<ParameterValue> values = parameters.entrySet().stream()
                .map(parameter -> new ParameterValue(parameter.getKey(), parameter.getValue())).toList();
        for (int from = 0; from < values.size(); from += PARAMETERS_MAX) {
            parameterGroups.update(group, values.subList(from, Math.min(from + PARAMETERS_MAX, values.size())),
                    region);
        }
    }

    private User findUser(String name, String region) {
        return memoryDb.describeUsers(name, region).iterator().next();
    }

    private Acl findAcl(String name, String region) {
        return memoryDb.describeAcls(name, region).iterator().next();
    }

    private SubnetGroup findSubnetGroup(String name, String region) {
        return memoryDb.describeSubnetGroups(name, region).iterator().next();
    }

    private MemoryDbParameterGroup findParameterGroup(String name, String region) {
        return parameterGroups.describe(name, null, null, region).values().getFirst();
    }

    private String arn(String resourceType, String name, String region) {
        return switch (resourceType) {
            case CLUSTER -> memoryDb.getCluster(name, region).getArn();
            case USER -> findUser(name, region).getArn();
            case ACL -> findAcl(name, region).getArn();
            case SUBNETS -> findSubnetGroup(name, region).getArn();
            default -> findParameterGroup(name, region).arn();
        };
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return MemoryDbParameterGroupTarget.isGroupArn(arn)
                ? parameterGroups.listTags(arn, region) : memoryDb.listTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        if (MemoryDbParameterGroupTarget.isGroupArn(arn)) {
            parameterGroups.tag(arn, tags, region);
        } else {
            memoryDb.tagResource(arn, tags);
        }
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        if (MemoryDbParameterGroupTarget.isGroupArn(arn)) {
            parameterGroups.untag(arn, keys, region);
        } else {
            memoryDb.untagResource(arn, keys);
        }
    }


    /** A user's passwords are held in memory for the update alone, as the snapshot is saved with the stack. */
    @Override
    Object held(String resourceType, String physicalId, String region) {
        ObjectNode held = MAPPER.createObjectNode();
        switch (resourceType) {
            case CLUSTER -> held.set("cluster", MAPPER.valueToTree(memoryDb.getCluster(physicalId, region)));
            case USER -> {
                User user = findUser(physicalId, region);
                Map<String, String> passwords = new LinkedHashMap<>();
                user.getPasswords().forEach(password ->
                        passwords.put("password " + (passwords.size() + 1), password));
                held.put("mode", user.getAuthMode().wireValue()).put("access", user.getAccessString())
                        .set("passwords", HeldPasswords.hold(passwords));
            }
            case ACL -> held.set("users", MAPPER.valueToTree(findAcl(physicalId, region).getUserNames()));
            case SUBNETS -> {
                SubnetGroup group = findSubnetGroup(physicalId, region);
                held.put("description", group.getDescription())
                        .set("subnets", MAPPER.valueToTree(group.getSubnetAvailabilityZones().keySet()));
            }
            default -> held.set("parameters",
                    MAPPER.valueToTree(findParameterGroup(physicalId, region).overrides()));
        }
        return held;
    }

    @Override
    void release(JsonNode held) {
        HeldPasswords.release(held.path("passwords"));
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        switch (resourceType) {
            case CLUSTER -> memoryDb.restoreSettings(physicalId,
                    MAPPER.convertValue(held.path("cluster"), Cluster.class), region);
            case USER -> {
                List<String> now = findUser(physicalId, region).getPasswords();
                Map<String, String> passwords = HeldPasswords.of(held.path("passwords"), name -> {
                    int index = Integer.parseInt(name.substring("password ".length())) - 1;
                    return index < now.size() ? now.get(index) : null;
                }, physicalId);
                memoryDb.updateUser(physicalId, AuthMode.fromWire(text(held, "mode")),
                        new ArrayList<>(passwords.values()), text(held, "access"), region);
            }
            case ACL -> memoryDb.restoreAclMembers(physicalId, texts(held, "users") == null
                    ? List.of() : texts(held, "users"), region);
            case SUBNETS -> {
                String description = text(held, "description");
                memoryDb.updateSubnetGroup(physicalId, description == null ? "" : description,
                        texts(held, "subnets"), region);
            }
            default -> restoreParameters(physicalId, held.path("parameters"), region);
        }
    }

    private void restoreParameters(String group, JsonNode held, String region) {
        Map<String, String> before = new LinkedHashMap<>();
        held.properties().forEach(parameter ->
                before.put(parameter.getKey(), JsonNodes.asText(parameter.getValue())));
        List<String> added = findParameterGroup(group, region).overrides().keySet().stream()
                .filter(parameter -> !before.containsKey(parameter)).toList();
        if (!added.isEmpty()) {
            parameterGroups.reset(group, false, added, region);
        }
        setParameters(group, before, region);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case CLUSTER -> memoryDb.deleteCluster(physicalId, region);
                case USER -> memoryDb.deleteUser(physicalId, region);
                case ACL -> memoryDb.deleteAcl(physicalId, region);
                case SUBNETS -> memoryDb.deleteSubnetGroup(physicalId, region);
                default -> parameterGroups.delete(physicalId, region);
            }
        }, "ClusterNotFoundFault", "UserNotFoundFault", "ACLNotFoundFault", "SubnetGroupNotFoundFault",
                "ParameterGroupNotFoundFault");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
