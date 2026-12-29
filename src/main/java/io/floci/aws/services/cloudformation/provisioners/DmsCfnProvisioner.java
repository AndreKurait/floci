package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.dms.DmsKeyAccess;
import io.floci.aws.services.dms.DmsService;
import io.floci.aws.services.dms.model.DmsResource;
import io.floci.aws.services.dms.model.ReplicationSubnetGroup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * Provisions the endpoints, replication instances, tasks, serverless replication configs, certificates and subnet
 * groups of Database Migration Service. {@code Ref} is a subnet group's identifier and the ARN of every other one.
 */
@ApplicationScoped
public class DmsCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String SUBNET_GROUP = "AWS::DMS::ReplicationSubnetGroup";
    private static final String CERTIFICATE = "AWS::DMS::Certificate";
    private static final String ENDPOINT = "AWS::DMS::Endpoint";
    private static final String INSTANCE = "AWS::DMS::ReplicationInstance";
    private static final String TASK = "AWS::DMS::ReplicationTask";
    private static final String CONFIG = "AWS::DMS::ReplicationConfig";

    private static final int NAME_MAX = 255;
    private static final int INSTANCE_NAME_MAX = 63;
    private static final String GONE = "ResourceNotFoundFault";

    private final DmsService dms;
    private final DmsKeyAccess keyAccess;
    private final CfnOperationCaller operationCaller;

    @Inject
    public DmsCfnProvisioner(DmsService dms, DmsKeyAccess keyAccess, CfnOperationCaller operationCaller) {
        this.dms = dms;
        this.keyAccess = keyAccess;
        this.operationCaller = operationCaller;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(SUBNET_GROUP, CERTIFICATE, ENDPOINT, INSTANCE, TASK, CONFIG);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(r.getResourceType(), props).requiresReplacement();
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
            case SUBNET_GROUP -> subnetGroup(r, values, tags, creates, ctx);
            case CERTIFICATE -> certificate(r, values, creates, ctx);
            case ENDPOINT -> endpoint(r, values, tags, creates, ctx);
            case INSTANCE -> instance(r, values, tags, creates, ctx);
            case TASK -> task(r, values, tags, creates, ctx);
            case CONFIG -> config(r, values, tags, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void subnetGroup(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                             ProvisionContext ctx) {
        ObjectNode request = take(values, "ReplicationSubnetGroupDescription", "SubnetIds");
        if (creates) {
            String name = text(values, "ReplicationSubnetGroupIdentifier");
            String identifier = name != null ? name : generated(r, NAME_MAX, true, ctx);
            request.put("ReplicationSubnetGroupIdentifier", identifier).set("Tags", list(tags));
            create(SUBNET_GROUP, identifier, "ResourceAlreadyExistsFault", () -> r.setPhysicalId(
                    dms.createReplicationSubnetGroup(request, ctx.region()).getReplicationSubnetGroupIdentifier()));
            return;
        }
        request.put("ReplicationSubnetGroupIdentifier", r.getPhysicalId());
        change(r, subnetGroupArn(r.getPhysicalId(), ctx.region()), tags, ctx,
                () -> dms.modifyReplicationSubnetGroup(request, ctx.region()));
    }

    /** Every property of a certificate makes a new one when it changes. */
    private void certificate(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        if (creates) {
            make(r, take(values, "CertificateIdentifier", "CertificatePem", "CertificateWallet"),
                    "CertificateIdentifier", "CertificateArn", NAME_MAX, ctx, dms::importCertificate);
        }
        r.getAttributes().put("CertificateArn", r.getPhysicalId());
    }

    /** A settings structure of an update merges into the endpoint's own, as DMS does without ExactSettings. */
    private void endpoint(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                          ProvisionContext ctx) {
        ObjectNode request = apiSettings(take(values, "EndpointIdentifier", "EndpointType", "EngineName",
                "CertificateArn", "DatabaseName", "ExtraConnectionAttributes", "Password", "Port", "ServerName",
                "SslMode", "Username", "DocDbSettings", "DynamoDbSettings", "ElasticsearchSettings",
                "GcpMySQLSettings", "IbmDb2Settings", "KafkaSettings", "KinesisSettings",
                "MicrosoftSqlServerSettings", "MongoDbSettings", "MySqlSettings", "NeptuneSettings",
                "OracleSettings", "PostgreSqlSettings", "RedisSettings", "RedshiftSettings", "S3Settings",
                "SybaseSettings"));
        if (creates) {
            request.setAll(take(values, "KmsKeyId", "ResourceIdentifier"));
            request.set("Tags", list(tags));
            requireKeys("CreateEndpoint", request, ctx);
            make(r, request, "EndpointIdentifier", "EndpointArn", NAME_MAX, ctx, dms::createEndpoint);
        } else {
            if (!request.has("SslMode")) {
                request.put("SslMode", "none");
            }
            request.put("EndpointArn", r.getPhysicalId());
            change(r, r.getPhysicalId(), tags, ctx, () -> dms.modifyEndpoint(request, ctx.region()));
        }
        r.getAttributes().put("EndpointArn", r.getPhysicalId());
    }

    /** {@code endpoint}, a request with the settings of an endpoint, under the names the API has for them. */
    static ObjectNode apiSettings(ObjectNode endpoint) {
        rename(endpoint, "IbmDb2Settings", "IBMDb2Settings");
        rename(endpoint, "MicrosoftSqlServerSettings", "MicrosoftSQLServerSettings");
        rename(endpoint, "MySqlSettings", "MySQLSettings");
        rename(endpoint, "PostgreSqlSettings", "PostgreSQLSettings");
        if (endpoint.has("KafkaSettings")) {
            ObjectNode kafka = structure(endpoint, "KafkaSettings");
            rename(kafka, "SaslUserName", "SaslUsername");
            endpoint.set("KafkaSettings", kafka);
        }
        return endpoint;
    }

    private void instance(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                          ProvisionContext ctx) {
        ObjectNode request = take(values, "ReplicationInstanceIdentifier", "ReplicationInstanceClass",
                "AllocatedStorage", "AutoMinorVersionUpgrade", "EngineVersion", "MultiAZ", "NetworkType",
                "PreferredMaintenanceWindow", "VpcSecurityGroupIds");
        if (creates) {
            request.setAll(take(values, "AvailabilityZone", "DnsNameServers", "KmsKeyId", "PubliclyAccessible",
                    "ReplicationSubnetGroupIdentifier", "ResourceIdentifier"));
            request.set("Tags", list(tags));
            requireKeys("CreateReplicationInstance", request, ctx);
            make(r, request, "ReplicationInstanceIdentifier", "ReplicationInstanceArn", INSTANCE_NAME_MAX, ctx,
                    dms::createReplicationInstance);
        } else {
            if (!request.has("AutoMinorVersionUpgrade")) {
                request.put("AutoMinorVersionUpgrade", true);
            }
            request.put("ReplicationInstanceArn", r.getPhysicalId());
            change(r, r.getPhysicalId(), tags, ctx, () -> dms.modifyReplicationInstance(request, ctx.region()));
        }
        JsonNode instance = dms.describeByArn(r.getPhysicalId(), ctx.region()).getAttributes();
        r.getAttributes().put("ReplicationInstanceArn", r.getPhysicalId());
        r.getAttributes().put("ReplicationInstancePrivateIpAddresses",
                String.join(",", texts(instance, "ReplicationInstancePrivateIpAddresses")));
        r.getAttributes().put("ReplicationInstancePublicIpAddresses",
                String.join(",", texts(instance, "ReplicationInstancePublicIpAddresses")));
    }

    private void task(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                      ProvisionContext ctx) {
        ObjectNode request = take(values, "ReplicationTaskIdentifier", "ReplicationTaskSettings", "TableMappings",
                "TaskData", "CdcStartPosition", "CdcStopPosition");
        if (creates) {
            request.setAll(take(values, "MigrationType", "ReplicationInstanceArn", "SourceEndpointArn",
                    "TargetEndpointArn", "ResourceIdentifier"));
            request.set("Tags", list(tags));
            make(r, request, "ReplicationTaskIdentifier", "ReplicationTaskArn", NAME_MAX, ctx,
                    dms::createReplicationTask);
        } else {
            changeStopped(r, request, "ReplicationTaskArn", tags, ctx, dms::modifyReplicationTask);
        }
        r.getAttributes().put("ReplicationTaskArn", r.getPhysicalId());
    }

    private void config(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                        ProvisionContext ctx) {
        ObjectNode request = take(values, "ReplicationConfigIdentifier", "ReplicationType", "SourceEndpointArn",
                "TargetEndpointArn", "ComputeConfig", "ReplicationSettings", "SupplementalSettings", "TableMappings");
        // The template has these as structures, the API as the text of one.
        for (String document : List.of("ReplicationSettings", "SupplementalSettings", "TableMappings")) {
            if (request.has(document)) {
                JsonNode value = request.get(document);
                request.put(document, value.isValueNode() ? JsonNodes.asText(value) : value.toString());
            }
        }
        if (creates) {
            request.setAll(take(values, "ResourceIdentifier"));
            request.set("Tags", list(tags));
            requireKeys("CreateReplicationConfig", request, ctx);
            make(r, request, "ReplicationConfigIdentifier", "ReplicationConfigArn", NAME_MAX, ctx,
                    dms::createReplicationConfig);
        } else {
            changeStopped(r, request, "ReplicationConfigArn", tags, ctx, (changed, region) -> {
                keyAccess.requireNew("ModifyReplicationConfig", operationCaller.caller(region), changed,
                        dms.describeByArn(r.getPhysicalId(), region).getAttributes(), region);
                return dms.modifyReplicationConfig(changed, region);
            });
        }
        r.getAttributes().put("ReplicationConfigArn", r.getPhysicalId());
    }

    /** The keys a new resource is encrypted with are asked for of whoever the stack acts as. */
    private void requireKeys(String operation, JsonNode request, ProvisionContext ctx) {
        keyAccess.require(operation, operationCaller.caller(ctx.region()), request, ctx.region());
    }

    private void make(StackResource r, ObjectNode request, String nameMember, String arnMember, int nameMax,
                      ProvisionContext ctx, BiFunction<JsonNode, String, DmsResource> operation) {
        if (!request.has(nameMember)) {
            request.put(nameMember, generated(r, nameMax, false, ctx));
        }
        create(r.getResourceType(), text(request, nameMember), "ResourceAlreadyExistsFault", () -> r.setPhysicalId(
                text(operation.apply(request, ctx.region()).getAttributes(), arnMember)));
    }

    /** An identifier takes no two hyphens in a row, which a stack's name and a shortened one may have. */
    private static String generated(StackResource r, int nameMax, boolean lowercase, ProvisionContext ctx) {
        return ctx.generatePhysicalName(r.getLogicalId(), nameMax, lowercase, name -> name.replaceAll("-{2,}", "-"));
    }

    /** DMS refuses to change what runs, so {@code operation} is only called where {@code request} changes something. */
    private void changeStopped(StackResource r, ObjectNode request, String arnMember, Map<String, String> tags,
                               ProvisionContext ctx, BiFunction<JsonNode, String, DmsResource> operation) {
        String arn = r.getPhysicalId();
        change(r, arn, tags, ctx, () -> {
            if (!has(dms.describeByArn(arn, ctx.region()).getAttributes(), request)) {
                operation.apply(request.put(arnMember, arn), ctx.region());
            }
        });
    }

    /** Whether {@code current} has every value of {@code wanted}. */
    private static boolean has(JsonNode current, JsonNode wanted) {
        return wanted.isObject()
                ? wanted.properties().stream().allMatch(member -> has(current.path(member.getKey()), member.getValue()))
                : wanted.equals(current);
    }

    private static ArrayNode list(Map<String, String> tags) {
        ArrayNode list = MAPPER.createArrayNode();
        tags.forEach((key, value) -> list.addObject().put("Key", key).put("Value", value));
        return list;
    }

    private String subnetGroupArn(String identifier, String region) {
        return dms.storedArn("ReplicationSubnetGroup", identifier, region).orElseThrow(() -> new AwsException(GONE,
                "Replication subnet group " + identifier + " not found.", 400));
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case SUBNET_GROUP -> dms.deleteReplicationSubnetGroup(
                        named("ReplicationSubnetGroupIdentifier", physicalId), region);
                case CERTIFICATE -> dms.deleteCertificate(named("CertificateArn", physicalId), region);
                case ENDPOINT -> dms.deleteEndpoint(named("EndpointArn", physicalId), region);
                case INSTANCE -> dms.deleteReplicationInstance(named("ReplicationInstanceArn", physicalId), region);
                case TASK -> dms.deleteReplicationTask(named("ReplicationTaskArn", physicalId), region);
                default -> dms.deleteReplicationConfig(named("ReplicationConfigArn", physicalId), region);
            }
        }, GONE);
    }

    private static ObjectNode named(String member, String value) {
        return MAPPER.createObjectNode().put(member, value);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        ObjectNode held = MAPPER.createObjectNode();
        if (SUBNET_GROUP.equals(resourceType)) {
            ReplicationSubnetGroup group = dms.findReplicationSubnetGroup(region, physicalId).orElseThrow();
            held.put("ReplicationSubnetGroupIdentifier", physicalId)
                    .put("ReplicationSubnetGroupDescription", group.getReplicationSubnetGroupDescription())
                    .set("SubnetIds", MAPPER.valueToTree(group.getSubnetIds()));
            return held;
        }
        DmsResource resource = dms.describeByArn(physicalId, region);
        held.set("attributes", resource.getAttributes().deepCopy());
        if (resource.getPassword() != null) {
            held.set("passwords", HeldPasswords.hold(Map.of("Password", resource.getPassword())));
        }
        return held;
    }

    @Override
    void release(JsonNode held) {
        HeldPasswords.release(held.path("passwords"));
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (SUBNET_GROUP.equals(resourceType)) {
            dms.modifyReplicationSubnetGroup(held, region);
            return;
        }
        String password = HeldPasswords.of(held.path("passwords"),
                name -> dms.describeByArn(physicalId, region).getPassword(), physicalId).get("Password");
        dms.restore(physicalId, structure(held, "attributes"), password, region);
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return dms.storedTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        ObjectNode request = named("ResourceArn", arn);
        request.set("Tags", list(tags));
        dms.addTagsToResource(request, region);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        ObjectNode request = named("ResourceArn", arn);
        request.set("TagKeys", MAPPER.valueToTree(keys));
        dms.removeTagsFromResource(request, region);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
