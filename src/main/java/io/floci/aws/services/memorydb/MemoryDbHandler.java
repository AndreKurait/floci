package io.floci.aws.services.memorydb;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsJson11Controller;
import io.floci.aws.core.common.JsonBooleanCoercion;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RequestShapeCheck;
import io.floci.aws.services.memorydb.MemoryDbGroupService.ParameterValue;
import io.floci.aws.services.memorydb.model.Acl;
import io.floci.aws.services.memorydb.model.AuthMode;
import io.floci.aws.services.memorydb.model.Cluster;
import io.floci.aws.services.memorydb.model.ParameterGroup;
import io.floci.aws.services.memorydb.model.SubnetGroup;
import io.floci.aws.services.memorydb.model.User;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.AbstractMap.SimpleImmutableEntry;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * MemoryDB JSON 1.1 handler. Dispatched from {@link AwsJson11Controller} under the
 * {@code AmazonMemoryDB.} target prefix.
 */
@ApplicationScoped
public class MemoryDbHandler {

    private static final Logger LOG = Logger.getLogger(MemoryDbHandler.class);
    private static final String INVALID_PARAMETER = "InvalidParameterValueException";
    private static final int DEFAULT_PAGE_SIZE = 100;
    private static final int MIN_GROUP_PAGE_SIZE = 20;
    private static final Set<String> PARAMETER_GROUP_TEXT = Set.of("ParameterGroupName", "Family", "Description",
            "NextToken", "ResourceArn", "ParameterName", "ParameterValue", "Key", "Value");
    private static final Set<String> PARAMETER_GROUP_TEXTS = Set.of("ParameterNames", "TagKeys");
    private static final Set<String> PARAMETER_GROUP_STRUCTURES = Set.of("Tags", "ParameterNameValues");
    /**
     * MemoryDB's request bodies, from the vendored {@code aws/memorydb-request-shapes.json}, generated from
     * botocore's MemoryDB model by {@code tools/aws/regen_memorydb_shapes.py}. MemoryDB's own wording for a boolean
     * has not been measured, so a body is answered with {@link RequestShapeCheck#UNMEASURED_WORDING}: only a boolean
     * member's scalar is checked, and a structure, list or map of the wrong kind is refused too.
     */
    private static final RequestShapeCheck.Operations SHAPES = new RequestShapeCheck.Operations(
            "aws/memorydb-request-shapes.json", "MemoryDB request shapes", RequestShapeCheck.UNMEASURED_WORDING);

    private final MemoryDbService service;
    private final MemoryDbGroupService groups;
    private final ObjectMapper objectMapper;

    @Inject
    public MemoryDbHandler(MemoryDbService service, MemoryDbGroupService groups, ObjectMapper objectMapper) {
        this.service = service;
        this.groups = groups;
        this.objectMapper = objectMapper;
    }

    public Response handle(String action, JsonNode request, String region) {
        LOG.debugv("MemoryDB action: {0}", action);
        try {
            Supplier<Response> served = switch (action) {
                case "CreateCluster" -> () -> handleCreateCluster(request, region);
                case "DescribeClusters" -> () -> handleDescribeClusters(request, region);
                case "UpdateCluster" -> () -> handleUpdateCluster(request, region);
                case "DeleteCluster" -> () -> handleDeleteCluster(request, region);
                case "CreateUser" -> () -> handleCreateUser(request, region);
                case "DescribeUsers" -> () -> handleDescribeUsers(request, region);
                case "UpdateUser" -> () -> handleUpdateUser(request, region);
                case "DeleteUser" -> () -> handleDeleteUser(request, region);
                case "CreateACL" -> () -> handleCreateAcl(request, region);
                case "DescribeACLs" -> () -> handleDescribeAcls(request, region);
                case "UpdateACL" -> () -> handleUpdateAcl(request, region);
                case "DeleteACL" -> () -> handleDeleteAcl(request, region);
                case "CreateParameterGroup" -> () -> handleCreateParameterGroup(request, region);
                case "DescribeParameterGroups" -> () -> handleDescribeParameterGroups(request, region);
                case "UpdateParameterGroup" -> () -> handleUpdateParameterGroup(request, region);
                case "ResetParameterGroup" -> () -> handleResetParameterGroup(request, region);
                case "DeleteParameterGroup" -> () -> parameterGroupResponse(
                        service.deleteParameterGroup(text(request, "ParameterGroupName"), region));
                case "DescribeParameters" -> () -> handleDescribeParameters(request, region);
                case "CreateSubnetGroup" -> () -> handleCreateSubnetGroup(request, region);
                case "DescribeSubnetGroups" -> () -> handleDescribeSubnetGroups(request, region);
                case "UpdateSubnetGroup" -> () -> handleUpdateSubnetGroup(request, region);
                case "DeleteSubnetGroup" -> () -> handleDeleteSubnetGroup(request, region);
                case "ListTags" -> () -> handleListTags(request);
                case "TagResource" -> () -> handleTagResource(request);
                case "UntagResource" -> () -> handleUntagResource(request);
                default -> null;
            };
            if (served == null) {
                return Response.status(400)
                        .entity(new AwsErrorResponse("UnknownOperationException",
                                "Operation " + action + " is not supported."))
                        .build();
            }
            // A number for a boolean, which IAM gives no condition key, is refused before anything reads it.
            SHAPES.checkKnown(action, request);
            if (MemoryDbParameterGroupTarget.claims("memorydb:" + action, request)) {
                requireParameterGroupTypes(request);
            }
            return served.get();
        } catch (AwsException e) {
            return Response.status(e.getHttpStatus())
                    .entity(new AwsErrorResponse(e.jsonType(), e.getMessage()))
                    .build();
        } catch (Exception e) {
            LOG.errorv("MemoryDB error processing action {0}: {1}", action, e.getMessage());
            return Response.status(500)
                    .entity(new AwsErrorResponse("InternalFailure", e.getMessage()))
                    .build();
        }
    }

    /**
     * Refuses a parameter group request with another JSON type where MemoryDB has text, a list or a structure: IAM
     * reads the group's name and the tags of JSON strings alone, so it would decide on another request than the one
     * served.
     */
    private static void requireParameterGroupTypes(JsonNode structure) {
        for (Map.Entry<String, JsonNode> member : structure.properties()) {
            String name = member.getKey();
            JsonNode value = member.getValue();
            if (value.isNull()) {
                continue;
            }
            if (PARAMETER_GROUP_TEXT.contains(name)) {
                requireType(value.isString(), name, "a string");
            } else if (PARAMETER_GROUP_TEXTS.contains(name)) {
                requireType(value.isArray() && value.valueStream().allMatch(JsonNode::isString), name,
                        "a list of strings");
            } else if (PARAMETER_GROUP_STRUCTURES.contains(name)) {
                requireType(value.isArray() && value.valueStream().allMatch(JsonNode::isObject), name,
                        "a list of structures");
                value.forEach(MemoryDbHandler::requireParameterGroupTypes);
            }
        }
    }

    private static void requireType(boolean matches, String member, String type) {
        if (!matches) {
            throw new AwsException(INVALID_PARAMETER, member + " must be " + type + ".", 400);
        }
    }

    private Response handleCreateCluster(JsonNode request, String region) {
        Cluster spec = clusterSettings(request);
        spec.setName(text(request, "ClusterName"));
        spec.setNumberOfShards(JsonNodes.asInt(request.path("NumShards"), 0));
        spec.setNumberOfReplicasPerShard(number(request, "NumReplicasPerShard"));
        spec.setAutoMinorVersionUpgrade(request.hasNonNull("AutoMinorVersionUpgrade")
                ? JsonBooleanCoercion.checked(request.path("AutoMinorVersionUpgrade")) : null);
        spec.setSubnetGroupName(text(request, "SubnetGroupName"));
        // MemoryDB encrypts in transit unless the request turns it off: "Encryption in-transit [...] This is enabled
        // by default" (developer guide), as memorydb:TLSEnabled "defaults to true value if parameter is not present".
        spec.setTlsEnabled(!request.hasNonNull("TLSEnabled")
                || JsonBooleanCoercion.checked(request.path("TLSEnabled")));
        spec.setTags(parseTags(request.path("Tags")));
        MemoryDbService.refuseSnapshotSource(text(request, "SnapshotName"),
                parseStringList(request.path("SnapshotArns")));
        Cluster created = service.createCluster(spec, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("Cluster", clusterNode(created));
        return Response.ok(response).build();
    }

    /** The settings that CreateCluster and UpdateCluster take under the same names. */
    private Cluster clusterSettings(JsonNode request) {
        Cluster settings = new Cluster();
        settings.setDescription(text(request, "Description"));
        settings.setNodeType(text(request, "NodeType"));
        settings.setEngine(text(request, "Engine"));
        settings.setEngineVersion(text(request, "EngineVersion"));
        settings.setAclName(text(request, "ACLName"));
        settings.setParameterGroupName(text(request, "ParameterGroupName"));
        settings.setSecurityGroupIds(request.hasNonNull("SecurityGroupIds")
                ? parseStringList(request.path("SecurityGroupIds")) : null);
        settings.setMaintenanceWindow(text(request, "MaintenanceWindow"));
        settings.setSnapshotWindow(text(request, "SnapshotWindow"));
        settings.setSnapshotRetentionLimit(number(request, "SnapshotRetentionLimit"));
        settings.setSnsTopicArn(text(request, "SnsTopicArn"));
        settings.setSnsTopicStatus(text(request, "SnsTopicStatus"));
        return settings;
    }

    private static Integer number(JsonNode request, String field) {
        return request.hasNonNull(field) ? JsonNodes.asInt(request.get(field), 0) : null;
    }

    private record Paging(int limit, String nextToken) { }

    private static Paging paging(JsonNode request) {
        Integer maxResults = Pagination.parseMaxResults(request, "MaxResults", INVALID_PARAMETER);
        if (maxResults != null && maxResults < 1) {
            throw new AwsException(INVALID_PARAMETER, "MaxResults must be at least 1.", 400);
        }
        return new Paging(maxResults == null ? DEFAULT_PAGE_SIZE : Math.min(maxResults, DEFAULT_PAGE_SIZE),
                Pagination.parseNextToken(request, "NextToken", INVALID_PARAMETER));
    }

    private static <T> PaginatedResult<T> page(String operation, String region, String name, Paging paging,
                                               Collection<T> all, Function<T, String> nameOf) {
        return Pagination.paginate(new ArrayList<>(all), nameOf, paging.limit(), paging.nextToken(),
                "memorydb:" + operation + ":" + region + ":" + (name == null ? "" : name),
                token -> new AwsException(INVALID_PARAMETER, "Invalid NextToken.", 400));
    }

    private static void putNextToken(ObjectNode response, PaginatedResult<?> page) {
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
    }

    private Response handleDescribeClusters(JsonNode request, String region) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode arr = response.putArray("Clusters");
        Paging paging = paging(request);
        String name = text(request, "ClusterName");
        PaginatedResult<Cluster> page = page("DescribeClusters", region, name, paging,
                service.describeClusters(name, region), Cluster::getName);
        for (Cluster cluster : page.items()) {
            arr.add(clusterNode(cluster));
        }
        putNextToken(response, page);
        return Response.ok(response).build();
    }

    private Response handleUpdateCluster(JsonNode request, String region) {
        Cluster changes = clusterSettings(request);
        changes.setNumberOfShards(JsonNodes.asInt(request.path("ShardConfiguration").path("ShardCount"), 0));
        changes.setNumberOfReplicasPerShard(number(request.path("ReplicaConfiguration"), "ReplicaCount"));
        Cluster updated = service.updateCluster(text(request, "ClusterName"), changes, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("Cluster", clusterNode(updated));
        return Response.ok(response).build();
    }

    private Response handleDeleteCluster(JsonNode request, String region) {
        String name = text(request, "ClusterName");
        if (text(request, "FinalSnapshotName") != null) {
            service.getCluster(name, region);
            throw new AwsException("InvalidParameterValueException", "Floci takes no snapshots of MemoryDB clusters, so"
                    + " cluster " + name + " was not deleted. Delete it without FinalSnapshotName.", 400);
        }
        Cluster deleted = service.deleteCluster(name, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("Cluster", clusterNode(deleted));
        return Response.ok(response).build();
    }

    private Response handleCreateUser(JsonNode request, String region) {
        User spec = new User();
        spec.setName(text(request, "UserName"));
        spec.setAccessString(text(request, "AccessString"));
        JsonNode authNode = request.path("AuthenticationMode");
        spec.setAuthMode(parseAuthMode(authNode));
        spec.setPasswords(parsePasswords(authNode.path("Passwords")));
        spec.setTags(parseTags(request.path("Tags")));
        User created = service.createUser(spec, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("User", userNode(created));
        return Response.ok(response).build();
    }

    private Response handleDescribeUsers(JsonNode request, String region) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode arr = response.putArray("Users");
        Paging paging = paging(request);
        String name = text(request, "UserName");
        PaginatedResult<User> page = page("DescribeUsers", region, name, paging,
                service.describeUsers(name, region), User::getName);
        for (User user : page.items()) {
            arr.add(userNode(user));
        }
        putNextToken(response, page);
        return Response.ok(response).build();
    }

    private Response handleUpdateUser(JsonNode request, String region) {
        JsonNode authNode = request.path("AuthenticationMode");
        AuthMode authMode = parseAuthMode(authNode);
        if (authMode == null && authNode.hasNonNull("Passwords")) {
            authMode = AuthMode.PASSWORD;
        }
        User updated = service.updateUser(text(request, "UserName"), authMode,
                parsePasswords(authNode.path("Passwords")), text(request, "AccessString"), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("User", userNode(updated));
        return Response.ok(response).build();
    }

    private Response handleDeleteUser(JsonNode request, String region) {
        String name = text(request, "UserName");
        // AWS's own example of the answer still names the ACLs the user was in.
        List<String> aclNames = service.aclNamesForUser(name, region);
        User deleted = service.deleteUser(name, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("User", userNode(deleted, aclNames));
        return Response.ok(response).build();
    }

    private Response handleCreateAcl(JsonNode request, String region) {
        Acl spec = new Acl();
        spec.setName(text(request, "ACLName"));
        spec.setUserNames(parseStringList(request.path("UserNames")));
        spec.setTags(parseTags(request.path("Tags")));
        Acl created = service.createAcl(spec, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ACL", aclNode(created));
        return Response.ok(response).build();
    }

    private Response handleDescribeAcls(JsonNode request, String region) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode arr = response.putArray("ACLs");
        Paging paging = paging(request);
        String name = text(request, "ACLName");
        PaginatedResult<Acl> page = page("DescribeACLs", region, name, paging,
                service.describeAcls(name, region), Acl::getName);
        for (Acl acl : page.items()) {
            arr.add(aclNode(acl));
        }
        putNextToken(response, page);
        return Response.ok(response).build();
    }

    private Response handleUpdateAcl(JsonNode request, String region) {
        Acl updated = service.updateAcl(text(request, "ACLName"), parseStringList(request.path("UserNamesToAdd")),
                parseStringList(request.path("UserNamesToRemove")), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ACL", aclNode(updated));
        return Response.ok(response).build();
    }

    private Response handleDeleteAcl(JsonNode request, String region) {
        Acl deleted = service.deleteAcl(text(request, "ACLName"), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ACL", aclNode(deleted));
        return Response.ok(response).build();
    }

    private Response handleCreateParameterGroup(JsonNode request, String region) {
        return parameterGroupResponse(service.createParameterGroup(text(request, "ParameterGroupName"),
                text(request, "Family"), text(request, "Description"), parseTags(request.path("Tags")), region));
    }

    private Response handleDescribeParameterGroups(JsonNode request, String region) {
        Paging paging = groupPaging(request, "max results");
        String name = text(request, "ParameterGroupName");
        PaginatedResult<ParameterGroup> page = page("DescribeParameterGroups", region, name, paging,
                groups.describeParameterGroups(name, region), ParameterGroup::name);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode described = response.putArray("ParameterGroups");
        page.items().forEach(group -> described.add(parameterGroupNode(group)));
        putNextToken(response, page);
        return Response.ok(response).build();
    }

    private Response handleUpdateParameterGroup(JsonNode request, String region) {
        List<Map.Entry<String, String>> values = new ArrayList<>();
        for (JsonNode value : request.path("ParameterNameValues")) {
            String name = text(value, "ParameterName");
            if (name == null) {
                throw new AwsException(INVALID_PARAMETER, "ParameterName is required.", 400);
            }
            values.add(new SimpleImmutableEntry<>(name, text(value, "ParameterValue")));
        }
        return parameterGroupResponse(groups.updateParameterGroup(text(request, "ParameterGroupName"), values, region));
    }

    private Response handleResetParameterGroup(JsonNode request, String region) {
        boolean all = request.hasNonNull("AllParameters")
                && JsonBooleanCoercion.checked(request.path("AllParameters"));
        return parameterGroupResponse(groups.resetParameterGroup(text(request, "ParameterGroupName"), all,
                parseStringList(request.path("ParameterNames")), region));
    }

    private Response handleDescribeParameters(JsonNode request, String region) {
        Paging paging = groupPaging(request, "max results");
        String name = text(request, "ParameterGroupName");
        PaginatedResult<ParameterValue> page = page("DescribeParameters", region, name, paging,
                groups.describeParameters(name, region), value -> value.parameter().name());
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode described = response.putArray("Parameters");
        page.items().forEach(value -> described.add(parameterNode(value)));
        putNextToken(response, page);
        return Response.ok(response).build();
    }

    private Response handleCreateSubnetGroup(JsonNode request, String region) {
        SubnetGroup created = service.createSubnetGroup(text(request, "SubnetGroupName"), text(request, "Description"),
                parseStringList(request.path("SubnetIds")), parseTags(request.path("Tags")), region);
        return subnetGroupResponse(subnetGroupNode(created, region));
    }

    private Response handleDescribeSubnetGroups(JsonNode request, String region) {
        Paging paging = groupPaging(request, "max records");
        String name = text(request, "SubnetGroupName");
        PaginatedResult<SubnetGroup> page = page("DescribeSubnetGroups", region, name, paging,
                groups.describeSubnetGroups(name, region), SubnetGroup::name);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode described = response.putArray("SubnetGroups");
        page.items().forEach(group -> described.add(subnetGroupNode(group, region)));
        putNextToken(response, page);
        return Response.ok(response).build();
    }

    private Response handleUpdateSubnetGroup(JsonNode request, String region) {
        SubnetGroup updated = groups.updateSubnetGroup(text(request, "SubnetGroupName"), text(request, "Description"),
                parseStringList(request.path("SubnetIds")), region);
        return subnetGroupResponse(subnetGroupNode(updated, region));
    }

    /** AWS leaves the network types out of a deleted group. */
    private Response handleDeleteSubnetGroup(JsonNode request, String region) {
        ObjectNode deleted = subnetGroupNode(
                service.deleteSubnetGroup(text(request, "SubnetGroupName"), region), region);
        deleted.remove("SupportedNetworkTypes");
        deleted.path("Subnets").forEach(subnet -> ((ObjectNode) subnet).remove("SupportedNetworkTypes"));
        return subnetGroupResponse(deleted);
    }

    /** The page of a list of groups or parameters, whose size AWS keeps between 20 and 100. */
    private static Paging groupPaging(JsonNode request, String named) {
        Integer maxResults = Pagination.parseMaxResults(request, "MaxResults", INVALID_PARAMETER);
        if (maxResults != null && (maxResults < MIN_GROUP_PAGE_SIZE || maxResults > DEFAULT_PAGE_SIZE)) {
            throw new AwsException(INVALID_PARAMETER, "Invalid value for " + named + ". Must be between "
                    + MIN_GROUP_PAGE_SIZE + " and " + DEFAULT_PAGE_SIZE, 400);
        }
        return new Paging(maxResults == null ? DEFAULT_PAGE_SIZE : maxResults,
                Pagination.parseNextToken(request, "NextToken", INVALID_PARAMETER));
    }

    private Response handleListTags(JsonNode request) {
        Map<String, String> tags = service.listTags(text(request, "ResourceArn"));
        return Response.ok(tagListResponse(tags)).build();
    }

    private Response handleTagResource(JsonNode request) {
        Map<String, String> tags = service.tagResource(text(request, "ResourceArn"),
                parseTags(request.path("Tags")));
        return Response.ok(tagListResponse(tags)).build();
    }

    private Response handleUntagResource(JsonNode request) {
        List<String> keys = new ArrayList<>();
        request.path("TagKeys").forEach(k -> keys.add(JsonNodes.asText(k)));
        Map<String, String> tags = service.untagResource(text(request, "ResourceArn"), keys);
        return Response.ok(tagListResponse(tags)).build();
    }

    // ──────────────────────────── Builders ────────────────────────────

    private ObjectNode clusterNode(Cluster cluster) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("Name", cluster.getName());
        if (cluster.getDescription() != null) {
            node.put("Description", cluster.getDescription());
        }
        node.put("Status", cluster.getStatus().wireValue());
        node.put("NodeType", cluster.getNodeType());
        node.put("NumberOfShards", cluster.getNumberOfShards());
        node.put("Engine", cluster.getEngine());
        node.put("EngineVersion", cluster.getEngineVersion());
        node.put("ACLName", cluster.getAclName());
        if (cluster.getSubnetGroupName() != null) {
            node.put("SubnetGroupName", cluster.getSubnetGroupName());
        }
        node.put("TLSEnabled", cluster.isTlsEnabled());
        if (cluster.getParameterGroupName() != null) {
            node.put("ParameterGroupName", cluster.getParameterGroupName());
            node.put("ParameterGroupStatus", "in-sync");
        }
        putText(node, "MaintenanceWindow", cluster.getMaintenanceWindow());
        putText(node, "SnapshotWindow", cluster.getSnapshotWindow());
        putText(node, "SnsTopicArn", cluster.getSnsTopicArn());
        putText(node, "SnsTopicStatus", cluster.getSnsTopicStatus());
        if (cluster.getSnapshotRetentionLimit() != null) {
            node.put("SnapshotRetentionLimit", cluster.getSnapshotRetentionLimit());
        }
        if (cluster.getAutoMinorVersionUpgrade() != null) {
            node.put("AutoMinorVersionUpgrade", cluster.getAutoMinorVersionUpgrade());
        }
        if (cluster.getSecurityGroupIds() != null) {
            ArrayNode groups = node.putArray("SecurityGroups");
            cluster.getSecurityGroupIds().forEach(id ->
                    groups.addObject().put("SecurityGroupId", id).put("Status", "active"));
        }
        node.put("ARN", cluster.getArn());
        if (cluster.getClusterEndpoint() != null) {
            ObjectNode endpoint = node.putObject("ClusterEndpoint");
            endpoint.put("Address", cluster.getClusterEndpoint().address());
            endpoint.put("Port", cluster.getClusterEndpoint().port());
        }
        return node;
    }

    private static void putText(ObjectNode node, String name, String value) {
        if (value != null) {
            node.put(name, value);
        }
    }

    private Response parameterGroupResponse(ParameterGroup group) {
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ParameterGroup", parameterGroupNode(group));
        return Response.ok(response).build();
    }

    private ObjectNode parameterGroupNode(ParameterGroup group) {
        return objectMapper.createObjectNode()
                .put("Name", group.name())
                .put("Family", group.family())
                .put("Description", group.description())
                .put("ARN", group.arn());
    }

    private ObjectNode parameterNode(ParameterValue value) {
        ObjectNode node = objectMapper.createObjectNode().put("Name", value.parameter().name());
        if (value.value() != null) {
            node.put("Value", value.value());
        }
        node.put("Description", value.parameter().description());
        node.put("Source", value.set() ? "user" : "system");
        node.put("DataType", value.parameter().dataType());
        if (value.parameter().allowedValues() != null) {
            node.put("AllowedValues", value.parameter().allowedValues());
        }
        return node.put("MinimumEngineVersion", value.minimumEngineVersion());
    }

    private Response subnetGroupResponse(ObjectNode group) {
        ObjectNode response = objectMapper.createObjectNode();
        response.set("SubnetGroup", group);
        return Response.ok(response).build();
    }

    private ObjectNode subnetGroupNode(SubnetGroup group, String region) {
        ObjectNode node = objectMapper.createObjectNode().put("Name", group.name());
        if (group.description() != null) {
            node.put("Description", group.description());
        }
        node.put("VpcId", group.vpcId());
        ArrayNode subnets = node.putArray("Subnets");
        List<Set<String>> supported = new ArrayList<>();
        for (SubnetGroup.Member member : group.subnets()) {
            ObjectNode subnet = subnets.addObject().put("Identifier", member.identifier());
            subnet.putObject("AvailabilityZone").put("Name", member.availabilityZone());
            ArrayNode types = subnet.putArray("SupportedNetworkTypes");
            supported.add(groups.networkTypes(member, region));
            supported.getLast().forEach(types::add);
        }
        node.put("ARN", group.arn());
        ArrayNode types = node.putArray("SupportedNetworkTypes");
        new TreeSet<>(MemoryDbGroupService.sharedNetworkTypes(supported)).forEach(types::add);
        return node;
    }

    private ObjectNode userNode(User user) {
        return userNode(user, service.aclNamesForUser(user.getName(), user.getRegion()));
    }

    private ObjectNode userNode(User user, List<String> aclNamesOfUser) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("Name", user.getName());
        node.put("Status", user.getStatus());
        if (user.getAccessString() != null) {
            node.put("AccessString", user.getAccessString());
        }
        if (user.getMinimumEngineVersion() != null) {
            node.put("MinimumEngineVersion", user.getMinimumEngineVersion());
        }
        ObjectNode authentication = node.putObject("Authentication");
        authentication.put("Type", user.getAuthMode().wireValue());
        if (user.getAuthMode() == AuthMode.PASSWORD) {
            authentication.put("PasswordCount", user.getPasswords() != null ? user.getPasswords().size() : 0);
        }
        ArrayNode aclNames = node.putArray("ACLNames");
        aclNamesOfUser.forEach(aclNames::add);
        if (user.getArn() != null) {
            node.put("ARN", user.getArn());
        }
        return node;
    }

    private ObjectNode aclNode(Acl acl) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("Name", acl.getName());
        node.put("Status", acl.getStatus());
        ArrayNode userNames = node.putArray("UserNames");
        acl.getUserNames().forEach(userNames::add);
        if (acl.getMinimumEngineVersion() != null) {
            node.put("MinimumEngineVersion", acl.getMinimumEngineVersion());
        }
        ArrayNode clustersArr = node.putArray("Clusters");
        service.clustersUsingAcl(acl.getName(), acl.getRegion()).forEach(clustersArr::add);
        if (acl.getArn() != null) {
            node.put("ARN", acl.getArn());
        }
        return node;
    }

    private ObjectNode tagListResponse(Map<String, String> tags) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode arr = response.putArray("TagList");
        tags.forEach((k, v) -> {
            ObjectNode tag = objectMapper.createObjectNode();
            tag.put("Key", k);
            tag.put("Value", v);
            arr.add(tag);
        });
        return response;
    }

    // ──────────────────────────── Parsing ────────────────────────────

    private AuthMode parseAuthMode(JsonNode authNode) {
        String type = JsonNodes.asText(authNode.path("Type"), null);
        if (type == null || type.isBlank()) {
            return null;
        }
        try {
            return AuthMode.fromWire(type);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterValueException", e.getMessage(), 400);
        }
    }

    private List<String> parsePasswords(JsonNode passwordsNode) {
        return parseStringList(passwordsNode);
    }

    private List<String> parseStringList(JsonNode node) {
        List<String> values = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(n -> {
                String value = JsonNodes.asText(n, null);
                if (value != null) {
                    values.add(value);
                }
            });
        }
        return values;
    }

    private Map<String, String> parseTags(JsonNode tagsNode) {
        Map<String, String> tags = new LinkedHashMap<>();
        if (tagsNode != null && tagsNode.isArray()) {
            for (JsonNode tag : tagsNode) {
                String key = JsonNodes.asText(tag.path("Key"), null);
                if (key != null) {
                    tags.put(key, JsonNodes.asText(tag.path("Value"), null));
                }
            }
        }
        return tags;
    }

    private String text(JsonNode request, String field) {
        JsonNode node = request.path(field);
        return node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node, null);
    }
}
