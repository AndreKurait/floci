package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.dsql.DsqlService;
import io.floci.aws.services.dsql.DsqlService.ClusterSettings;
import io.floci.aws.services.dsql.model.DsqlCluster;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * CloudFormation provisioning for {@code AWS::DSQL::Cluster}. {@code Ref} is the cluster's
 * identifier, the schema's primary identifier, and every read-only property but
 * {@code EncryptionDetails}, an object, is an attribute. Properties are read against the resource
 * schema, so a value of the wrong type fails the resource as on AWS. As CloudFormation's handler
 * does, create waits for the cluster to be ACTIVE, or PENDING_SETUP for a multi-Region one, and an
 * update leaves a property the template no longer sets as it was, but for the tags and the policy,
 * which go (measured, eu-west-1, 2026-10-20), and the recovery period, which falls back to 0 as the
 * property's documentation says.
 */
@ApplicationScoped
public class DsqlCfnProvisioner extends UntaggedCfnLifecycle {

    private static final String TYPE = "AWS::DSQL::Cluster";
    private static final String CREATE_CLUSTER = "dsql:CreateCluster";
    private static final String UPDATE_CLUSTER = "dsql:UpdateCluster";
    private static final Duration READY_TIMEOUT = Duration.ofMinutes(5);
    private static final Duration READY_POLL = Duration.ofMillis(200);
    /** Measured: {@code 2026-10-16T15:49:38.488Z}, milliseconds always written. */
    private static final DateTimeFormatter CREATION_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);
    private static final Set<String> SETTLED = Set.of("ACTIVE", "PENDING_SETUP");

    private final DsqlService dsqlService;
    private final CfnOperationCaller operationCaller;
    private final LongSupplier nanoTime;
    private final Sleeper sleeper;

    @Inject
    public DsqlCfnProvisioner(DsqlService dsqlService, CfnOperationCaller operationCaller) {
        this(dsqlService, operationCaller, System::nanoTime, Thread::sleep);
    }

    /** For tests that put the wait for a new cluster on a timeline they control. */
    DsqlCfnProvisioner(DsqlService dsqlService, CfnOperationCaller operationCaller, LongSupplier nanoTime,
                       Sleeper sleeper) {
        this.dsqlService = dsqlService;
        this.operationCaller = operationCaller;
        this.nanoTime = nanoTime;
        this.sleeper = sleeper;
    }

    @FunctionalInterface
    interface Sleeper {
        void sleep(Duration delay) throws InterruptedException;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        begin(resource, ctx);
        String region = ctx.region();
        CfnPropertyTypes.Reader types = new CfnPropertyTypes.Reader(ctx.engine());
        JsonNode protection = types.readProperty(TYPE, props, "DeletionProtectionEnabled");
        JsonNode kmsKey = types.readProperty(TYPE, props, "KmsEncryptionKey");
        JsonNode multiRegion = types.readProperty(TYPE, props, "MultiRegionProperties");
        JsonNode tagList = types.readProperty(TYPE, props, "Tags");
        JsonNode policyDocument = types.readProperty(TYPE, props, "PolicyDocument");
        JsonNode metricGroupList = types.readProperty(TYPE, props, "MetricGroups");
        JsonNode recoveryPeriod = types.readProperty(TYPE, props, "RecoveryPeriodInDays");
        types.finish();
        Boolean deletionProtection = protection == null ? null : protection.booleanValue(false);
        String kms = kmsKey == null ? null : JsonNodes.asText(kmsKey);
        String witnessRegion = multiRegion != null && multiRegion.hasNonNull("WitnessRegion")
                ? JsonNodes.asText(multiRegion.get("WitnessRegion")) : null;
        List<String> linkedClusters = multiRegion != null && multiRegion.path("Clusters").isArray()
                ? strings(multiRegion.get("Clusters")) : null;
        Map<String, String> tags = tags(tagList);
        String policy = policyDocument == null ? null : JsonNodes.asText(policyDocument);
        List<String> metricGroups = metricGroups(metricGroupList);
        Integer recoveryPeriodInDays = recoveryPeriod == null ? null : recoveryPeriod.intValue();

        DsqlCluster cluster;
        if (ctx.priorPhysicalId() != null) {
            String identifier = ctx.priorPhysicalId();
            // UpdateCluster keeps what it is not given, and what the update does not change is not given to it.
            Predicate<String> left = property -> ctx.leaves(TYPE, props, property);
            boolean keepsRegions = left.test("MultiRegionProperties");
            // A recovery period the template no longer declares is 0 (documented); the metric groups stay as they are.
            Integer recovery = recoveryPeriodInDays == null ? Integer.valueOf(0) : recoveryPeriodInDays;
            boolean keepsRecovery = left.test("RecoveryPeriodInDays");
            if (!keepsRegions || !keepsRecovery) {
                DsqlCluster former = dsqlService.getCluster(region, identifier);
                ctx.requireUpdateCall(resource, UPDATE_CLUSTER, request(identifier, !keepsRegions, witnessRegion,
                        linkedClusters, keepsRecovery ? null : recovery));
                // A cluster holds itself among its clusters; a request names its peers.
                List<String> peers = former.getLinkedClusterArns() == null ? List.of() : former.getLinkedClusterArns()
                        .stream().filter(arn -> !arn.equals(former.getArn())).toList();
                ctx.undoneBy(resource, UPDATE_CLUSTER, request(identifier, !keepsRegions, former.getWitnessRegion(),
                        peers, keepsRecovery ? null : former.getRecoveryPeriodInDays()));
            }
            change(resource, ctx, () -> {
                if (!ctx.leavesAllBut(TYPE, props, "Tags", "PolicyDocument")) {
                    dsqlService.updateCluster(region, identifier,
                            left.test("DeletionProtectionEnabled") ? null : deletionProtection,
                            left.test("KmsEncryptionKey") ? null : kms, keepsRegions ? null : witnessRegion,
                            keepsRegions ? null : linkedClusters,
                            new ClusterSettings(left.test("MetricGroups") ? null : metricGroups,
                                    keepsRecovery ? null : recovery), operationCaller.caller(region));
                }
                if (!left.test("PolicyDocument")) {
                    dsqlService.replaceClusterPolicy(region, identifier, policy);
                }
            }, () -> MovedTags.move(resource, tags, ctx, dsqlService.getCluster(region, identifier).getArn(),
                    this::tagCalls));
            cluster = dsqlService.getCluster(region, identifier);
        } else {
            ObjectNode request =
                    request(null, multiRegion != null, witnessRegion, linkedClusters, recoveryPeriodInDays);
            tags.forEach(request.putObject("tags")::put);
            ctx.requireCall(resource, CREATE_CLUSTER, request);
            cluster = dsqlService.createCluster(region, deletionProtection, kms, tags, null, witnessRegion,
                    linkedClusters, policy, false, new ClusterSettings(metricGroups, recoveryPeriodInDays),
                    operationCaller.caller(region));
            cluster = awaitSettled(region, cluster.getIdentifier());
        }

        resource.setPhysicalId(cluster.getIdentifier());
        resource.getAttributes().put("Identifier", cluster.getIdentifier());
        resource.getAttributes().put("ResourceArn", cluster.getArn());
        resource.getAttributes().put("CreationTime", CREATION_TIME.format(cluster.getCreationTime()));
        resource.getAttributes().put("Status", cluster.getStatus());
        resource.getAttributes().put("Endpoint", cluster.getEndpoint());
        resource.getAttributes().put("VpcEndpoint", dsqlService.clusterVpcEndpoint(region, cluster.getIdentifier()));
        resource.getAttributes().put("VpcEndpointServiceName",
                dsqlService.vpcEndpointServiceName(region, cluster.getIdentifier()));
        // Measured: PolicyVersion exists only with a policy.
        if (cluster.getPolicy() != null) {
            resource.getAttributes().put("PolicyVersion", cluster.getPolicyVersion());
        } else {
            resource.getAttributes().remove("PolicyVersion");
        }
    }

    /** What of the request that creates or updates the cluster needs an action beside the request's own. */
    private static ObjectNode request(String identifier, boolean givesRegions, String witnessRegion,
                                      List<String> clusters, Integer recoveryPeriodInDays) {
        ObjectNode request = MAPPER.createObjectNode();
        if (identifier != null) {
            request.put("identifier", identifier);
        }
        if (givesRegions) {
            ObjectNode regions = request.putObject("multiRegionProperties");
            if (witnessRegion != null) {
                regions.put("witnessRegion", witnessRegion);
            }
            if (clusters != null) {
                clusters.forEach(regions.putArray("clusters")::add);
            }
        }
        if (recoveryPeriodInDays != null) {
            request.put("recoveryPeriodInDays", recoveryPeriodInDays);
        }
        return request;
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("DSQL cluster", physicalId,
                () -> dsqlService.deleteCluster(region, physicalId), "ResourceNotFoundException");
    }

    /** Only what an update changes: a cluster also keeps the secret of its database. */
    @Override
    Object held(String resourceType, String physicalId, String region) {
        DsqlCluster cluster = dsqlService.getCluster(region, physicalId);
        ObjectNode held = take(MAPPER.valueToTree(cluster), "identifier",
                "deletionProtectionEnabled", "kmsEncryptionKey", "witnessRegion", "linkedClusterArns", "metricGroups",
                "recoveryPeriodInDays", "tags", "policyVersion");
        String policy = dsqlService.policyOf(cluster);
        return policy == null ? held : held.put("policy", policy);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        dsqlService.restoreCluster(region, MAPPER.convertValue(held, DsqlCluster.class));
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        boolean undone = undoUpdate(resource);
        return MovedTags.restore(resource, this::tagCalls) || undone;
    }

    private DsqlCluster awaitSettled(String region, String identifier) {
        long started = nanoTime.getAsLong();
        while (true) {
            DsqlCluster cluster = dsqlService.getCluster(region, identifier);
            if (SETTLED.contains(cluster.getStatus())) {
                return cluster;
            }
            if ("FAILED".equals(cluster.getStatus()) || nanoTime.getAsLong() - started >= READY_TIMEOUT.toNanos()) {
                throw new AwsException("InternalFailure", "Cluster " + identifier + " did not become ACTIVE"
                        + " (status " + cluster.getStatus() + ")", 500);
            }
            try {
                sleeper.sleep(READY_POLL);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AwsException("InternalFailure", "Interrupted while cluster " + identifier
                        + " was being created", 500);
            }
        }
    }

    private MovedTags.Calls tagCalls(String arn, String region) {
        return new MovedTags.Calls(() -> dsqlService.listTags(region, arn),
                keys -> dsqlService.untagResource(region, arn, keys),
                tags -> dsqlService.tagResource(region, arn, tags));
    }

    private static Map<String, String> tags(JsonNode tagList) {
        Map<String, String> tags = new LinkedHashMap<>();
        if (tagList != null && tagList.isArray()) {
            for (JsonNode tag : tagList) {
                tags.put(JsonNodes.asText(tag.path("Key")), JsonNodes.asText(tag.path("Value"), ""));
            }
        }
        return tags;
    }

    /** The groups of a MetricGroups list, empty for an empty list and null when the template has none. */
    private static List<String> metricGroups(JsonNode metricGroupList) {
        if (metricGroupList == null || !metricGroupList.isArray()) {
            return null;
        }
        List<String> groups = new ArrayList<>();
        metricGroupList.forEach(item -> groups.add(JsonNodes.asText(item.path("MetricGroup"))));
        return groups;
    }

    private static List<String> strings(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(item -> values.add(JsonNodes.asText(item)));
        return values;
    }
}
