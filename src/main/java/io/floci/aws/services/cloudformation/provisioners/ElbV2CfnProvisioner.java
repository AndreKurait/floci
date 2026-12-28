package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.elbv2.ElbResourceType;
import io.floci.aws.services.elbv2.ElbV2AuthenticateActions;
import io.floci.aws.services.elbv2.ElbV2HealthChecker;
import io.floci.aws.services.elbv2.ElbV2RuleTransforms;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.ElbV2Service.ListenerCertificate;
import io.floci.aws.services.elbv2.RuleRegexValues;
import io.floci.aws.services.elbv2.model.Action;
import io.floci.aws.services.elbv2.model.AvailabilityZone;
import io.floci.aws.services.elbv2.model.ClientCertificateIdentityFilter;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.MutualAuthentication;
import io.floci.aws.services.elbv2.model.Rule;
import io.floci.aws.services.elbv2.model.RuleCondition;
import io.floci.aws.services.elbv2.model.RuleTransform;
import io.floci.aws.services.elbv2.model.SubnetAddresses;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * CloudFormation provisioning for the Elastic Load Balancing v2 types,
 * {@code AWS::ElasticLoadBalancingV2::LoadBalancer}, {@code TargetGroup}, {@code Listener},
 * {@code ListenerRule} and {@code ListenerCertificate}, the first four moved out of the former
 * CloudFormation monolith's switch.
 */
@ApplicationScoped
public class ElbV2CfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(ElbV2CfnProvisioner.class);

    private static final String LOAD_BALANCER = "AWS::ElasticLoadBalancingV2::LoadBalancer";
    private static final String TARGET_GROUP = "AWS::ElasticLoadBalancingV2::TargetGroup";
    private static final String LISTENER = "AWS::ElasticLoadBalancingV2::Listener";
    private static final String LISTENER_RULE = "AWS::ElasticLoadBalancingV2::ListenerRule";
    private static final String LISTENER_CERTIFICATE = "AWS::ElasticLoadBalancingV2::ListenerCertificate";
    private static final String SET_SUBNETS = "elasticloadbalancing:SetSubnets";
    private static final String SET_SECURITY_GROUPS = "elasticloadbalancing:SetSecurityGroups";
    private static final String REGISTER_TARGETS = "elasticloadbalancing:RegisterTargets";
    private static final String DEREGISTER_TARGETS = "elasticloadbalancing:DeregisterTargets";
    private static final String ADD_CERTIFICATES = "elasticloadbalancing:AddListenerCertificates";
    private static final String REMOVE_CERTIFICATES = "elasticloadbalancing:RemoveListenerCertificates";
    private static final String READ_POOL_CLIENT = "cognito-idp:DescribeUserPoolClient";
    /**
     * Each listener certificate physical id's record, a JSON object of physical id to its Region, the
     * certificates it declares and the ones it added to its listener. A delete removes exactly the
     * added ones, and an id a replacement displaced keeps its entry until its own removal, once the
     * update commits or when the replacement is rolled back.
     */
    private static final String LISTENER_CERTIFICATES_ATTR = "__FlociListenerCertificates";
    static final String HEALTH_UPDATE_SNAPSHOT_ATTR = "__FlociTargetGroupHealthUpdateSnapshot";
    /** The values the attributes an update changed had before it, a JSON object of key to value. */
    static final String ATTRIBUTES_UPDATE_SNAPSHOT_ATTR = "__FlociElbV2AttributesUpdateSnapshot";
    /** The tag keys the stack owns on a load balancer or a target group, and what an update changed in its tags. */
    private static final String TAG_KEYS_ATTR = "__FlociElbV2TagKeys";
    private static final String TAGS_UPDATE_SNAPSHOT_ATTR = "__FlociElbV2TagsUpdateSnapshot";
    /** Prefixes one uses attribute per subnet a load balancer is on, numbered from 1. */
    private static final String USED_SUBNET_ATTR_PREFIX = CfnRollback.USES_ATTR_PREFIX + "Subnet.";
    /** As {@link #USED_SUBNET_ATTR_PREFIX}, one per security group. */
    private static final String USED_GROUP_ATTR_PREFIX = CfnRollback.USES_ATTR_PREFIX + "SecurityGroup.";
    /** As {@link #USED_SUBNET_ATTR_PREFIX}, one per Elastic IP, whose resource has its address as the physical id. */
    private static final String USED_ADDRESS_ATTR_PREFIX = CfnRollback.USES_ATTR_PREFIX + "PublicIp.";
    /**
     * The {@code Targets} the template declared at the last successful provision of a target group, a
     * JSON array of {@code {id, port, availabilityZone}}. An update deregisters only the targets this
     * record names and the template no longer does, so a target registered some other way, by
     * RegisterTargets, an Auto Scaling group or an ECS service, stays registered. A target group
     * provisioned before the record was kept has none: Floci registered nothing for it, so its first
     * update deregisters nothing. The record an update overwrote is kept until the update commits, so
     * a rollback puts it back.
     */
    private static final CreateOnlyInputs DECLARED_TARGETS = new CreateOnlyInputs(
            "__FlociTargetGroupTargets", "__FlociTargetGroupTargetsPrior");
    private static final TypeReference<List<TargetDescription>> TARGET_LIST = new TypeReference<>() { };
    private static final TypeReference<List<String>> CERTIFICATE_LIST = new TypeReference<>() { };
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final List<String> UPDATE_SNAPSHOTS = List.of(
            CfnRollback.LOAD_BALANCER_SUBNETS_UPDATE_SNAPSHOT_ATTR,
            CfnRollback.LOAD_BALANCER_ADDRESSES_UPDATE_SNAPSHOT_ATTR,
            CfnRollback.LOAD_BALANCER_SECURITY_GROUPS_UPDATE_SNAPSHOT_ATTR,
            CfnRollback.LOAD_BALANCER_IP_ADDRESS_TYPE_UPDATE_SNAPSHOT_ATTR,
            CfnRollback.LISTENER_ATTRIBUTES_UPDATE_SNAPSHOT_ATTR,
            CfnRollback.LISTENER_SETTINGS_UPDATE_SNAPSHOT_ATTR,
            CfnRollback.LOAD_BALANCER_ATTRIBUTES_UPDATE_SNAPSHOT_ATTR,
            CfnRollback.LOAD_BALANCER_SOURCE_NAT_UPDATE_SNAPSHOT_ATTR,
            CfnRollback.LOAD_BALANCER_SETTINGS_UPDATE_SNAPSHOT_ATTR,
            CfnRollback.TARGET_GROUP_ATTRIBUTES_UPDATE_SNAPSHOT_ATTR,
            CfnRollback.TARGET_GROUP_CONTROL_PORT_UPDATE_SNAPSHOT_ATTR,
            CfnRollback.TARGET_GROUP_TARGETS_UPDATE_SNAPSHOT_ATTR,
            CfnRollback.LISTENER_CERTIFICATES_UPDATE_SNAPSHOT_ATTR,
            HEALTH_UPDATE_SNAPSHOT_ATTR, ATTRIBUTES_UPDATE_SNAPSHOT_ATTR, TAGS_UPDATE_SNAPSHOT_ATTR);

    private final ElbV2Service elbV2Service;
    private final CfnResourceAccess access;
    private final ElbV2CfnLoadBalancerAttributes loadBalancerAttributes;
    private final ElbV2CfnLoadBalancerSourceNat loadBalancerSourceNat;
    private final ElbV2CfnLoadBalancerSettings loadBalancerSettings;
    private final ElbV2CfnTargetGroupAttributes targetGroupAttributes;
    private final ElbV2CfnTargetGroupControlPort targetGroupControlPort;
    private final ElbV2CfnListenerAttributes listenerAttributes;
    private final ElbV2CfnListenerSettings listenerSettings;

    @Inject
    public ElbV2CfnProvisioner(ElbV2Service elbV2Service, CfnResourceAccess access) {
        this.elbV2Service = elbV2Service;
        this.access = access;
        this.loadBalancerAttributes = new ElbV2CfnLoadBalancerAttributes(elbV2Service);
        this.loadBalancerSourceNat = new ElbV2CfnLoadBalancerSourceNat(elbV2Service);
        this.loadBalancerSettings = new ElbV2CfnLoadBalancerSettings(elbV2Service);
        this.targetGroupAttributes = new ElbV2CfnTargetGroupAttributes(elbV2Service);
        this.targetGroupControlPort = new ElbV2CfnTargetGroupControlPort(elbV2Service);
        this.listenerAttributes = new ElbV2CfnListenerAttributes(elbV2Service);
        this.listenerSettings = new ElbV2CfnListenerSettings(elbV2Service);
    }

    @Override
    public Map<String, Set<String>> listAttributes() {
        return Map.of(LOAD_BALANCER, Set.of("SecurityGroups"), TARGET_GROUP, Set.of("LoadBalancerArns"));
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(LOAD_BALANCER, TARGET_GROUP, LISTENER, LISTENER_RULE, LISTENER_CERTIFICATE);
    }

    /** AWS publishes no permissions of the certificate's handlers, and only its record says which ones it added. */
    @Override
    public boolean requiresItsRequests(String resourceType) {
        return LISTENER_CERTIFICATE.equals(resourceType);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        UPDATE_SNAPSHOTS.forEach(r.getAttributes()::remove);
        DECLARED_TARGETS.clearPrior(r); // of an update whose rollback skipped the target group
        switch (r.getResourceType()) {
            case LOAD_BALANCER -> provisionLoadBalancer(r, props, ctx);
            case TARGET_GROUP -> provisionTargetGroup(r, props, ctx, Map.copyOf(r.getAttributes()));
            case LISTENER -> provisionListener(r, props, ctx);
            case LISTENER_RULE -> provisionListenerRule(r, props, ctx);
            case LISTENER_CERTIFICATE -> provisionListenerCertificate(r, props, ctx);
            default -> throw new IllegalStateException("ElbV2CfnProvisioner cannot handle " + r.getResourceType());
        }
    }

    /**
     * Each delete tolerates only the not-found code ElbV2Service defines for that type, so an
     * entity already gone is delete-complete, while the service's refusals (ResourceInUse on a
     * target group a listener still forwards to, OperationNotPermitted on a listener's default
     * rule or a load balancer with deletion protection on) keep failing the stack delete.
     */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        switch (resourceType) {
            case LOAD_BALANCER -> CfnDeletes.safeDelete("load balancer", physicalId,
                    () -> elbV2Service.deleteLoadBalancer(region, physicalId), "LoadBalancerNotFound");
            case TARGET_GROUP -> CfnDeletes.safeDelete("target group", physicalId,
                    () -> elbV2Service.deleteTargetGroup(region, physicalId), "TargetGroupNotFound");
            case LISTENER -> CfnDeletes.safeDelete("listener", physicalId,
                    () -> elbV2Service.deleteListener(region, physicalId), "ListenerNotFound");
            case LISTENER_RULE -> CfnDeletes.safeDelete("listener rule", physicalId,
                    () -> elbV2Service.deleteRule(region, physicalId), "RuleNotFound");
            default -> { }
        }
    }

    /**
     * A listener certificate resource is removed from its record of what it added, which the id
     * alone does not carry; every other type is deleted by its id.
     */
    @Override
    public void delete(StackResource resource, String region) {
        delete(resource, region, List.of());
    }

    /** A certificate stays on its listener while another resource of the stack put it there too. */
    @Override
    public void delete(StackResource resource, String region, Collection<StackResource> peers) {
        deleteOwnedBy(resource, resource.getResourceType(), resource.getPhysicalId(), region, peers);
    }

    private void deleteOwnedBy(StackResource resource, String resourceType, String physicalId, String region,
                               Collection<StackResource> peers) {
        if (LISTENER_CERTIFICATE.equals(resourceType)) {
            removeListenerCertificates(resource, physicalId, region, peers);
        } else {
            delete(resourceType, physicalId, region);
        }
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return completeUpdate(resource, List.of());
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource, Collection<StackResource> peers) {
        if ("UPDATE_COMPLETE".equals(resource.getStatus())) {
            UPDATE_SNAPSHOTS.forEach(resource.getAttributes()::remove);
        }
        clearTargetUpdateRecords(resource);
        return ReplacementCleanup.complete(resource,
                (type, physicalId, region) -> deleteOwnedBy(resource, type, physicalId, region, peers));
    }

    @Override
    public boolean leavesUndoToTheStack(StackResource resource) {
        return LOAD_BALANCER.equals(resource.getResourceType())
                && UPDATE_SNAPSHOTS.stream().anyMatch(resource.getAttributes()::containsKey);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        UPDATE_SNAPSHOTS.forEach(resource.getAttributes()::remove);
        clearTargetUpdateRecords(resource);
        ReplacementCleanup.clear(resource);
    }

    private static void clearTargetUpdateRecords(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.TARGET_GROUP_TARGETS_UPDATE_SNAPSHOT_ATTR);
        resource.getAttributes().remove(HEALTH_UPDATE_SNAPSHOT_ATTR);
        resource.getAttributes().remove(ATTRIBUTES_UPDATE_SNAPSHOT_ATTR);
        resource.getAttributes().remove(TAGS_UPDATE_SNAPSHOT_ATTR);
        resource.getAttributes().remove(CfnRollback.LISTENER_CERTIFICATES_UPDATE_SNAPSHOT_ATTR);
        DECLARED_TARGETS.clearPrior(resource);
    }

    @Override
    public boolean requiresUpdateRecovery(StackResource resource) {
        return "UPDATE_FAILED".equals(resource.getStatus())
                && UPDATE_SNAPSHOTS.stream().anyMatch(resource.getAttributes()::containsKey);
    }

    /**
     * Keeps the snapshot of a target group, listener or listener certificate update whose own undo did not
     * complete. The engine restores the previous resource and reports the rollback failure once; with
     * the snapshot, a ContinueUpdateRollback puts back the registrations or certificates the update
     * started from, instead of finding nothing to undo.
     */
    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        for (String attribute : List.of(CfnRollback.LOAD_BALANCER_ATTRIBUTES_UPDATE_SNAPSHOT_ATTR,
                CfnRollback.LOAD_BALANCER_SOURCE_NAT_UPDATE_SNAPSHOT_ATTR,
                CfnRollback.LOAD_BALANCER_SETTINGS_UPDATE_SNAPSHOT_ATTR,
                CfnRollback.TARGET_GROUP_ATTRIBUTES_UPDATE_SNAPSHOT_ATTR,
                CfnRollback.TARGET_GROUP_CONTROL_PORT_UPDATE_SNAPSHOT_ATTR,
                CfnRollback.LOAD_BALANCER_SUBNETS_UPDATE_SNAPSHOT_ATTR,
                CfnRollback.LOAD_BALANCER_ADDRESSES_UPDATE_SNAPSHOT_ATTR,
                CfnRollback.LOAD_BALANCER_SECURITY_GROUPS_UPDATE_SNAPSHOT_ATTR,
                CfnRollback.LOAD_BALANCER_IP_ADDRESS_TYPE_UPDATE_SNAPSHOT_ATTR)) {
            String snapshot = attempted.getAttributes().get(attribute);
            if (snapshot != null) {
                previous.getAttributes().put(attribute, snapshot);
            }
        }
        CfnRollback.carryFailedUndoSnapshot(previous, attempted,
                CfnRollback.TARGET_GROUP_TARGETS_UPDATE_SNAPSHOT_ATTR,
                CfnRollback.LISTENER_SETTINGS_UPDATE_SNAPSHOT_ATTR,
                CfnRollback.LISTENER_ATTRIBUTES_UPDATE_SNAPSHOT_ATTR,
                CfnRollback.LISTENER_CERTIFICATES_UPDATE_SNAPSHOT_ATTR, HEALTH_UPDATE_SNAPSHOT_ATTR,
                ATTRIBUTES_UPDATE_SNAPSHOT_ATTR, TAGS_UPDATE_SNAPSHOT_ATTR);
    }

    /**
     * A replacement is undone through the cleanup record, and a target group's record of its declared
     * targets goes back with it, even when deleting the replacement fails. Without a cleanup record, a
     * load balancer gets back the IP address type, subnets and security groups it had, and a target group
     * the registrations and health settings the update changed. A listener certificate resource gets
     * back the certificates the update changed on its listener. A listener without a record was
     * modified in place, and gets back its settings, attributes and tags, and such a rule its
     * priority, conditions, actions and tags.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return rollbackUpdate(resource, event -> { }, List.of());
    }

    @Override
    public boolean rollbackUpdate(StackResource resource, Consumer<StackEvent> progress,
                                  Collection<StackResource> peers) {
        boolean replaced;
        try {
            replaced = ReplacementCleanup.rollback(resource,
                    (type, physicalId, region) -> deleteOwnedBy(resource, type, physicalId, region, peers));
        } finally {
            DECLARED_TARGETS.restorePrior(resource);
        }
        if (replaced) {
            return true;
        }
        if (LOAD_BALANCER.equals(resource.getResourceType())) {
            return restorePriorLoadBalancer(resource);
        }
        if (TARGET_GROUP.equals(resource.getResourceType())) {
            restorePriorAttributes(resource);
            restorePriorTargetGroup(resource);
            return true;
        }
        if (LISTENER_CERTIFICATE.equals(resource.getResourceType())) {
            restorePriorCertificates(resource);
            return true;
        }
        if (LISTENER.equals(resource.getResourceType())) {
            restorePriorListener(resource);
            return true;
        }
        if (LISTENER_RULE.equals(resource.getResourceType())) {
            restorePriorRule(resource);
            return true;
        }
        return false;
    }

    /**
     * Puts back what an update changed on a kept load balancer: the attributes, the IP address type, and
     * the subnets and security groups it was moved off. All are tried, and a failure of one propagates once
     * the others have run, as for a target group.
     */
    private boolean restorePriorLoadBalancer(StackResource resource) {
        restoreEach(() -> {
            restorePriorTags(resource);
            loadBalancerSourceNat.restore(resource);
            loadBalancerAttributes.restore(resource);
            restorePriorAttributes(resource);
        }, () -> loadBalancerSettings.restore(resource), () -> restorePriorNetwork(resource));
        return true;
    }

    private void restorePriorTargetGroup(StackResource resource) {
        restoreEach(() -> restorePriorTags(resource), () -> targetGroupAttributes.restore(resource),
                () -> targetGroupControlPort.restore(resource),
                () -> restorePriorRegistrations(resource), () -> restorePriorHealth(resource));
    }

    /** Whether a failed update recorded nothing it changed, but for the settings it takes before it starts. */
    private static boolean leftNoSnapshot(StackResource resource) {
        return UPDATE_SNAPSHOTS.stream().noneMatch(name -> resource.getAttributes().containsKey(name)
                && !CfnRollback.LISTENER_SETTINGS_UPDATE_SNAPSHOT_ATTR.equals(name));
    }

    private void restorePriorListener(StackResource resource) {
        restoreEach(() -> listenerSettings.restoreListener(resource), () -> listenerAttributes.restore(resource),
                () -> restorePriorTags(resource));
    }

    private void restorePriorRule(StackResource resource) {
        restoreEach(() -> listenerSettings.restoreRule(resource), () -> restorePriorTags(resource));
    }

    /** Runs every restore, and throws the first failure once they all have run. */
    static void restoreEach(Runnable... restores) {
        RuntimeException failure = null;
        for (Runnable restore : restores) {
            try {
                restore.run();
            } catch (RuntimeException e) {
                if (failure == null) {
                    failure = e;
                } else if (failure != e) {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    private static void recordPriorHealth(StackResource resource, TargetGroup group) {
        ObjectNode saved = MAPPER.valueToTree(group);
        saved.retain("healthCheckProtocol", "healthCheckPort", "healthCheckEnabled", "healthCheckPath",
                "healthCheckIntervalSeconds", "healthCheckTimeoutSeconds", "healthyThresholdCount",
                "unhealthyThresholdCount", "matcher", "grpcMatcher");
        resource.getAttributes().put(HEALTH_UPDATE_SNAPSHOT_ATTR, saved.toString());
    }

    private void restorePriorHealth(StackResource resource) {
        JsonNode saved = CfnRollback.updateSnapshot(resource, HEALTH_UPDATE_SNAPSHOT_ATTR);
        if (saved == null) {
            return;
        }
        TargetGroup prior = MAPPER.convertValue(saved, TargetGroup.class);
        String arn = resource.getPhysicalId();
        elbV2Service.restoreHealthCheck(AwsArnUtils.parse(arn).region(), arn, prior);
        resource.getAttributes().remove(HEALTH_UPDATE_SNAPSHOT_ATTR);
    }

    /**
     * Deregisters the targets the update registered and registers again the ones it deregistered or
     * registered over, as they were registered before it: the undo of a provision that failed, and the
     * rollback of one that succeeded when a later resource fails the update. A failed call propagates,
     * so the engine reports its reason, a target group gone since the update included, and the
     * snapshot stays until a put back succeeds.
     */
    private void restorePriorRegistrations(StackResource resource) {
        JsonNode saved = CfnRollback.updateSnapshot(resource,
                CfnRollback.TARGET_GROUP_TARGETS_UPDATE_SNAPSHOT_ATTR);
        if (saved == null) {
            return;
        }
        String arn = resource.getPhysicalId();
        String region = AwsArnUtils.parse(arn).region();
        List<TargetDescription> added = MAPPER.convertValue(saved.path("added"), TARGET_LIST);
        List<TargetDescription> removed = MAPPER.convertValue(saved.path("removed"), TARGET_LIST);
        if (!added.isEmpty()) {
            elbV2Service.deregisterTargets(region, arn, added);
        }
        if (!removed.isEmpty()) {
            elbV2Service.registerTargets(region, arn, removed);
        }
        resource.getAttributes().remove(CfnRollback.TARGET_GROUP_TARGETS_UPDATE_SNAPSHOT_ATTR);
    }

    /**
     * A failed move back propagates, so the engine reports its reason rather than an unimplemented
     * rollback, and the snapshot stays until a move back succeeds.
     */
    private void restorePriorNetwork(StackResource resource) {
        restoreEach(() -> restorePriorIpAddressType(resource), () -> restorePriorSubnets(resource),
                () -> restorePriorSecurityGroups(resource));
    }

    private void restorePriorIpAddressType(StackResource resource) {
        String prior = resource.getAttributes().get(CfnRollback.LOAD_BALANCER_IP_ADDRESS_TYPE_UPDATE_SNAPSHOT_ATTR);
        if (prior == null) {
            return;
        }
        String arn = resource.getPhysicalId();
        elbV2Service.restoreIpAddressType(AwsArnUtils.parse(arn).region(), arn, prior);
        resource.getAttributes().remove(CfnRollback.LOAD_BALANCER_IP_ADDRESS_TYPE_UPDATE_SNAPSHOT_ATTR);
    }

    private void restorePriorSubnets(StackResource resource) {
        String prior = resource.getAttributes().get(CfnRollback.LOAD_BALANCER_SUBNETS_UPDATE_SNAPSHOT_ATTR);
        if (prior == null) {
            return;
        }
        String arn = resource.getPhysicalId();
        String region = AwsArnUtils.parse(arn).region();
        List<String> priorSubnets = prior.isEmpty() ? List.of() : List.of(prior.split(","));
        Map<String, SubnetAddresses> priorAddresses = new LinkedHashMap<>();
        JsonNode mappings = CfnRollback.updateSnapshot(resource,
                CfnRollback.LOAD_BALANCER_ADDRESSES_UPDATE_SNAPSHOT_ATTR);
        if (mappings != null) {
            mappings.forEach(mapping -> priorAddresses.put(mapping.path("SubnetId").asString(), new SubnetAddresses(
                    mapping.path("AllocationId").asString(), mapping.path("PrivateIPv4Address").asString(),
                    mapping.path("IPv6Address").asString())));
        }
        elbV2Service.restoreSubnetSnapshot(region, arn, priorSubnets, priorAddresses);
        recordUses(resource, USED_SUBNET_ATTR_PREFIX, priorSubnets);
        recordUses(resource, USED_ADDRESS_ATTR_PREFIX, priorAddresses.isEmpty() ? List.of()
                : elasticIps(elbV2Service.getLoadBalancer(region, arn)));
        resource.getAttributes().remove(CfnRollback.LOAD_BALANCER_SUBNETS_UPDATE_SNAPSHOT_ATTR);
        resource.getAttributes().remove(CfnRollback.LOAD_BALANCER_ADDRESSES_UPDATE_SNAPSHOT_ATTR);
    }

    private void restorePriorSecurityGroups(StackResource resource) {
        String prior = resource.getAttributes().get(CfnRollback.LOAD_BALANCER_SECURITY_GROUPS_UPDATE_SNAPSHOT_ATTR);
        if (prior == null) {
            return;
        }
        String arn = resource.getPhysicalId();
        List<String> priorGroups = prior.isEmpty() ? List.of() : List.of(prior.split(","));
        elbV2Service.restoreSecurityGroups(AwsArnUtils.parse(arn).region(), arn, priorGroups);
        recordSecurityGroups(resource, priorGroups);
        resource.getAttributes().remove(CfnRollback.LOAD_BALANCER_SECURITY_GROUPS_UPDATE_SNAPSHOT_ATTR);
    }

    /**
     * The physical id is the ARN, so the name an unnamed load balancer got at create time is read
     * back from the {@code LoadBalancerName} attribute before a new one is generated; the switch
     * generated afresh on every pass and left the previous balancer behind. The balancer the resource
     * already has under the name is kept, which is what makes an unchanged update a no-op; anybody else's is
     * left alone and the name refused, or the stack would delete it with its own. A changed create-only property
     * creates the replacement and hands the displaced balancer to the replacement cleanup. Under a name the
     * template keeps, only another type leaves the name free, and Elastic Load Balancing refuses the rest.
     */
    private void provisionLoadBalancer(StackResource r, JsonNode props, ProvisionContext ctx) {
        Map<String, String> declaredAttributes = ElbV2CfnLoadBalancerAttributes.declared(props, ctx);
        String declaredSourceNat = ctx.resolveOptional(props, "EnablePrefixForIpv6SourceNat");
        boolean replaces = ctx.isUpdate() && ctx.changes(LOAD_BALANCER, props).requiresReplacement();
        String name = nameOrPrior(ctx.resolveOptional(props, "Name"),
                replaces ? null : r.getAttributes().get("LoadBalancerName"), ctx, r.getLogicalId());
        String scheme = ctx.resolveOptional(props, "Scheme");
        String type = ctx.resolveOptional(props, "Type");
        String ipAddressType = ctx.resolveOptional(props, "IpAddressType");
        TemplateNetwork network = templateNetwork(props, ctx);
        List<String> securityGroups = ctx.resolveStringList(props, "SecurityGroups");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");

        LoadBalancer prior = ctx.isUpdate() ? elbV2Service.getLoadBalancer(ctx.region(), ctx.priorPhysicalId()) : null;
        if (prior == null || replaces || !name.equals(prior.getLoadBalancerName())) {
            ctx.requireCreate(r, props, prior != null);
        }
        LoadBalancer lb;
        boolean created;
        try {
            lb = elbV2Service.createLoadBalancer(ctx.region(), name, scheme, type, ipAddressType,
                    network.subnets(), securityGroups, tags, network.addresses());
            created = !ctx.reusesPriorEntity(lb.getLoadBalancerArn());
        } catch (AwsException e) {
            if (replaces || !"DuplicateLoadBalancerName".equals(e.getErrorCode())) {
                throw e;
            }
            lb = elbV2Service.describeLoadBalancers(ctx.region(), null, List.of(name), null, null).stream()
                    .filter(found -> ctx.reusesPriorEntity(found.getLoadBalancerArn())).findFirst()
                    .orElseThrow(() -> e);
            moveToTemplateNetwork(r, lb, ctx.leaves(LOAD_BALANCER, props, "IpAddressType") ? null : ipAddressType,
                    ctx.leaves(LOAD_BALANCER, props, "SubnetMappings", "Subnets") ? null : network,
                    ctx.leaves(LOAD_BALANCER, props, "SecurityGroups") ? List.of() : securityGroups, ctx);
            created = false;
        }

        r.setPhysicalId(lb.getLoadBalancerArn());
        r.getAttributes().put("LoadBalancerArn", lb.getLoadBalancerArn());
        r.getAttributes().put("DNSName", lb.getDnsName());
        r.getAttributes().put("CanonicalHostedZoneID", lb.getCanonicalHostedZoneId());
        r.getAttributes().put("LoadBalancerName", lb.getLoadBalancerName());
        r.getAttributes().put("LoadBalancerFullName", loadBalancerFullName(lb.getLoadBalancerArn()));
        recordUses(r, USED_SUBNET_ATTR_PREFIX, subnetIds(lb));
        recordUses(r, USED_ADDRESS_ATTR_PREFIX, elasticIps(lb));
        recordSecurityGroups(r, securityGroupIds(lb));
        if (created || !ctx.leaves(LOAD_BALANCER, props, "EnablePrefixForIpv6SourceNat")) {
            loadBalancerSourceNat.apply(r, declaredSourceNat, ctx, created, () -> restorePriorNetwork(r));
        }
        loadBalancerSettings.apply(r, props, ctx, created,
                () -> restoreEach(() -> loadBalancerSourceNat.restore(r), () -> restorePriorNetwork(r)));
        // The attributes come last: with deletion protection on, a failed create could not be undone.
        if (created || !ctx.leaves(LOAD_BALANCER, props, "LoadBalancerAttributes")) {
            loadBalancerAttributes.apply(r, declaredAttributes, ctx, created,
                    () -> restoreEach(() -> loadBalancerSettings.restore(r), () -> loadBalancerSourceNat.restore(r),
                            () -> restorePriorNetwork(r)));
        }
        reconcileTags(r, tags, ctx);
    }

    /**
     * Gives a load balancer or a target group that the stack keeps the template's tags where the update changes them.
     * Its create took them already. A tag added outside the stack stays.
     */
    private void reconcileTags(StackResource r, Map<String, String> tags, ProvisionContext ctx) {
        List<String> arn = List.of(r.getPhysicalId());
        if (ctx.leavesTags(r)) {
            return;
        }
        if (ctx.reusesPriorEntity(r.getPhysicalId())) {
            Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
            Map<String, String> current = elbV2Service.describeTags(arn).get(r.getPhysicalId());
            if (Ec2Tags.changesOwned(owned, tags, current)) {
                ObjectNode snapshot = MAPPER.createObjectNode();
                Ec2Tags.snapshotOwned(snapshot, owned, tags, current, r.getAttributes().get(TAG_KEYS_ATTR));
                r.getAttributes().put(TAGS_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
                CfnRollback.reconcileTags(MovedTags.dropped(owned, tags), ctx.givenTags(r, tags),
                        keys -> elbV2Service.removeTags(arn, keys), added -> elbV2Service.addTags(arn, added));
            }
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
    }

    private void restorePriorTags(StackResource resource) {
        JsonNode saved = CfnRollback.updateSnapshot(resource, TAGS_UPDATE_SNAPSHOT_ATTR);
        if (saved == null) {
            return;
        }
        List<String> arn = List.of(resource.getPhysicalId());
        List<String> touched = new ArrayList<>();
        saved.path("touched").forEach(key -> touched.add(key.asString()));
        CfnRollback.reconcileTags(touched, CfnRollback.snapshotTags(saved), keys -> elbV2Service.removeTags(arn, keys),
                added -> elbV2Service.addTags(arn, added));
        Ec2Tags.restoreRecord(resource, TAG_KEYS_ATTR, saved);
        resource.getAttributes().remove(TAGS_UPDATE_SNAPSHOT_ATTR);
    }

    private static List<String> subnetIds(LoadBalancer lb) {
        return lb.getAvailabilityZones().stream().map(AvailabilityZone::getSubnetId).toList();
    }

    private static List<String> elasticIps(LoadBalancer lb) {
        return lb.getAvailabilityZones().stream().map(AvailabilityZone::getIpAddress).filter(Objects::nonNull).toList();
    }

    private static List<String> securityGroupIds(LoadBalancer lb) {
        return lb.getSecurityGroups() == null ? List.of() : List.copyOf(lb.getSecurityGroups());
    }

    /** The groups the balancer has, for {@code Fn::GetAtt} and as uses. */
    private static void recordSecurityGroups(StackResource r, List<String> ids) {
        r.getAttributes().put("SecurityGroups", String.join(",", ids));
        recordUses(r, USED_GROUP_ATTR_PREFIX, ids);
    }

    /**
     * Records the subnets, Elastic IPs or security groups the balancer has as uses attributes. EC2 refuses to
     * delete one a load balancer still uses, and once the template no longer names the balancer, as when
     * an update removes it together with a subnet it is on, these are what orders it before them.
     */
    private static void recordUses(StackResource r, String prefix, List<String> ids) {
        r.getAttributes().keySet().removeIf(key -> key.startsWith(prefix));
        for (int i = 0; i < ids.size(); i++) {
            r.getAttributes().put(prefix + (i + 1), ids.get(i));
        }
    }

    /** The template's subnets, and the addresses it gives a Network Load Balancer in them, by subnet. */
    private record TemplateNetwork(List<String> subnets, Map<String, SubnetAddresses> addresses) {
    }

    /**
     * The subnets are {@code Subnets}, or else the {@code SubnetId} of each {@code SubnetMappings} entry. Both
     * non-empty fails the resource with the error CreateLoadBalancer gives, through
     * {@link ElbV2Service#requestedSubnets}, as the resource allows one or the other; an empty side, such
     * as one an Fn::If drops, does not count. {@code SubnetId} is required in a mapping, so one without it
     * fails the resource before anything is created or moved, with the error the resource schema gives.
     * A blank one counts as a mapping and, with no {@code Subnets}, is passed on as given for ELBv2 to
     * refuse; dropping it would create or move the balancer without it.
     */
    private static TemplateNetwork templateNetwork(JsonNode props, ProvisionContext ctx) {
        List<String> subnets = ctx.resolveStringList(props, "Subnets");
        Map<String, SubnetAddresses> addresses = new LinkedHashMap<>();
        if (props == null || !props.has("SubnetMappings")) {
            return new TemplateNetwork(subnets, addresses);
        }
        List<String> mapped = new ArrayList<>();
        // A mapping, or its SubnetId, that an Fn::If drops with AWS::NoValue is left out, as on AWS.
        JsonNode mappings = ctx.engine().resolveNodeOmittingNoValue(props.get("SubnetMappings"));
        if (mappings != null && mappings.isArray()) {
            for (int i = 0; i < mappings.size(); i++) {
                JsonNode mapping = mappings.get(i);
                String subnetId = ctx.resolveOptional(mapping, "SubnetId");
                if (subnetId == null) {
                    throw new AwsException("InvalidRequest", "Model validation failed (#/SubnetMappings/" + i
                            + ": required key [SubnetId] not found)", 400);
                }
                mapped.add(subnetId);
                SubnetAddresses given = new SubnetAddresses(ctx.resolveOptional(mapping, "AllocationId"),
                        ctx.resolveOptional(mapping, "PrivateIPv4Address"),
                        ctx.resolveOptional(mapping, "IPv6Address"));
                if (!given.isEmpty()) {
                    addresses.put(subnetId, given);
                }
            }
        }
        return new TemplateNetwork(ElbV2Service.requestedSubnets(subnets, mapped), addresses);
    }

    /**
     * {@code Subnets}, {@code SubnetMappings}, {@code SecurityGroups} and {@code IpAddressType} are not
     * create-only, so an update that keeps the balancer moves it onto the template's in place, as SetSubnets,
     * SetSecurityGroups and SetIpAddressType do, once the caller may make the requests. That also releases the
     * subnets and groups it leaves, which EC2 refuses to delete while a load balancer still uses them, so the
     * update cleanup can delete one the template dropped or replaced. The prior values are kept for a rollback,
     * from before each request, as one can fail after it moved the balancer. A template that names none leaves
     * the balancer where it is, and one that no longer gives a subnet an address leaves it the one it has.
     *
     * @param ipAddressType null, as {@code network}, where the update leaves it; {@code securityGroups} is empty then
     */
    private void moveToTemplateNetwork(StackResource r, LoadBalancer lb, String ipAddressType, TemplateNetwork network,
                                       List<String> securityGroups, ProvisionContext ctx) {
        List<String> subnets = network == null ? List.of() : network.subnets();
        Map<String, SubnetAddresses> addresses = network == null ? Map.of() : network.addresses();
        String arn = lb.getLoadBalancerArn();
        List<String> onSubnets = subnetIds(lb);
        List<String> inGroups = securityGroupIds(lb);
        String hadType = lb.getIpAddressType();
        boolean retypes = ipAddressType != null && !ipAddressType.equals(hadType);
        Map<String, SubnetAddresses> hasAddresses = ElbV2Service.subnetAddresses(lb);
        boolean moves = changes(onSubnets, subnets)
                || !hasAddresses.entrySet().containsAll(addresses.entrySet());
        boolean regroups = changes(inGroups, securityGroups);
        if (moves) {
            ctx.requireUpdateCall(r, SET_SUBNETS, networkRequest(arn, "Subnets", subnets));
        }
        if (regroups) {
            ctx.requireUpdateCall(r, SET_SECURITY_GROUPS, networkRequest(arn, "SecurityGroups", securityGroups));
        }
        r.setPhysicalId(arn);
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restorePriorNetwork(r), () -> {
            // The engine has checked this one: the caller needs SetSubnets or SetIpAddressType for it.
            if (retypes) {
                r.getAttributes().put(CfnRollback.LOAD_BALANCER_IP_ADDRESS_TYPE_UPDATE_SNAPSHOT_ATTR, hadType);
            }
            // With the subnets, when they change too: neither the old ones nor the new ones need suit both types.
            if (retypes && !moves) {
                elbV2Service.setIpAddressType(ctx.region(), arn, ipAddressType);
            }
            if (moves) {
                ctx.undoneBy(r, SET_SUBNETS, networkRequest(arn, "Subnets", onSubnets));
                r.getAttributes().put(CfnRollback.LOAD_BALANCER_SUBNETS_UPDATE_SNAPSHOT_ATTR,
                        String.join(",", onSubnets));
                if (!hasAddresses.isEmpty()) {
                    r.getAttributes().put(CfnRollback.LOAD_BALANCER_ADDRESSES_UPDATE_SNAPSHOT_ATTR,
                            subnetMappings(hasAddresses).toString());
                }
                elbV2Service.setSubnets(ctx.region(), arn, subnets, addresses,
                        retypes ? ipAddressType : null);
            }
            if (regroups) {
                ctx.undoneBy(r, SET_SECURITY_GROUPS, networkRequest(arn, "SecurityGroups", inGroups));
                r.getAttributes().put(CfnRollback.LOAD_BALANCER_SECURITY_GROUPS_UPDATE_SNAPSHOT_ATTR,
                        String.join(",", inGroups));
                elbV2Service.setSecurityGroups(ctx.region(), arn, securityGroups);
            }
        });
    }

    private static boolean changes(List<String> current, List<String> declared) {
        return !declared.isEmpty() && !Set.copyOf(declared).equals(Set.copyOf(current));
    }

    private static ArrayNode subnetMappings(Map<String, SubnetAddresses> addresses) {
        ArrayNode mappings = MAPPER.createArrayNode();
        addresses.forEach((subnetId, given) -> mappings.addObject().put("SubnetId", subnetId)
                .put("AllocationId", given.allocationId()).put("PrivateIPv4Address", given.privateIpv4Address())
                .put("IPv6Address", given.ipv6Address()));
        return mappings;
    }

    private static ObjectNode networkRequest(String loadBalancerArn, String member, List<String> ids) {
        return MAPPER.createObjectNode().put("LoadBalancerArn", loadBalancerArn)
                .set(member, MAPPER.valueToTree(ids));
    }

    /**
     * {@code Targets} is not create-only, so an update that keeps the group brings its registrations
     * to the template's targets in place (see {@link #reconcileTargets}). When that fails, what it did
     * is undone before the failure propagates ({@link CfnRollback#guarded}): a target group this
     * provision created, on a create or a replacement, is deleted again, and a kept one gets back the
     * registrations and health settings it had.
     *
     * <p>Another port, protocol, VPC or target type makes another group. Elastic Load Balancing refuses that
     * one under the name of the group it replaces, and any under the name of a group that is not the resource's.
     */
    private void provisionTargetGroup(StackResource r, JsonNode props, ProvisionContext ctx,
                                      Map<String, String> attributesBefore) {
        Map<String, String> declaredAttributes = ElbV2CfnTargetGroupAttributes.declared(props, ctx);
        boolean replaces = ctx.isUpdate() && ctx.changes(TARGET_GROUP, props).requiresReplacement();
        String name = nameOrPrior(ctx.resolveOptional(props, "Name"),
                replaces ? null : r.getAttributes().get("TargetGroupName"), ctx, r.getLogicalId());
        String protocol = ctx.resolveOptional(props, "Protocol");
        String protocolVersion = ctx.resolveOptional(props, "ProtocolVersion");
        Integer port = ctx.resolveOptionalInt(props, "Port");
        Integer declaredControlPort = ctx.resolveOptionalInt(props, "TargetControlPort");
        String vpcId = ctx.resolveOptional(props, "VpcId");
        String targetType = ctx.resolveOptional(props, "TargetType");
        ElbV2CfnHealthCheck declaredHealth = ElbV2CfnHealthCheck.declared(props, ctx);
        String ipAddressType = ctx.resolveOptional(props, "IpAddressType");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        List<TargetDescription> targets = declaredTargets(props, ctx);
        // Taken before RegisterTargets fills in the group's port on these targets, so the record
        // keeps them as declared.
        String declaredRecord = MAPPER.valueToTree(targets).toString();

        TargetGroup prior = ctx.isUpdate() ? elbV2Service.getTargetGroup(ctx.region(), ctx.priorPhysicalId()) : null;
        if (prior == null || replaces || !name.equals(prior.getTargetGroupName())) {
            ctx.requireCreate(r, props, prior != null);
        } else if (!ctx.leaves(TARGET_GROUP, props, "Targets")) {
            List<TargetDescription> dropped = droppedTargets(r, prior, targets);
            if (!dropped.isEmpty()) {
                ctx.requireMove(r, DEREGISTER_TARGETS, REGISTER_TARGETS, targetsRequest(prior, dropped));
            }
            List<TargetDescription> given = unregistered(prior, targets);
            if (!given.isEmpty()) {
                ctx.requireMove(r, REGISTER_TARGETS, DEREGISTER_TARGETS, targetsRequest(prior, given));
            }
        }
        TargetGroup tg;
        boolean created;
        try {
            tg = elbV2Service.createTargetGroup(ctx.region(), name, protocol, protocolVersion, port, vpcId, targetType,
                    declaredHealth.protocol(), declaredHealth.port(), declaredHealth.enabled(), declaredHealth.path(),
                    declaredHealth.interval(), declaredHealth.timeout(), declaredHealth.healthyThreshold(),
                    declaredHealth.unhealthyThreshold(), declaredHealth.httpCode(), declaredHealth.grpcCode(),
                    ipAddressType, tags);
            created = true;
        } catch (AwsException e) {
            if (replaces || !"DuplicateTargetGroupName".equals(e.getErrorCode())) {
                throw e;
            }
            tg = elbV2Service.describeTargetGroups(ctx.region(), null, null, List.of(name)).stream()
                    .filter(found -> ctx.reusesPriorEntity(found.getTargetGroupArn())).findFirst()
                    .orElseThrow(() -> e);
            created = false;
        }

        r.setPhysicalId(tg.getTargetGroupArn());
        r.getAttributes().put("TargetGroupArn", tg.getTargetGroupArn());
        r.getAttributes().put("TargetGroupName", tg.getTargetGroupName());
        r.getAttributes().put("TargetGroupFullName", targetGroupFullName(tg.getTargetGroupArn()));
        // A list-valued attribute, joined the way Route53's NameServers is. Empty until a listener
        // forwards to the group, as on AWS.
        r.getAttributes().put("LoadBalancerArns", String.join(",", tg.getLoadBalancerArns()));
        TargetGroup group = tg;
        boolean createdGroup = created;
        // Each of these has actions of its own, so one the update leaves is not written.
        Predicate<String> left = property -> !createdGroup && ctx.leaves(TARGET_GROUP, props, property);
        CfnRollback.guarded(r, ctx, created,
                () -> elbV2Service.deleteTargetGroup(ctx.region(), group.getTargetGroupArn()),
                () -> {
                    restorePriorAttributes(r);
                    restorePriorTargetGroup(r);
                },
                () -> {
                    ElbV2CfnHealthCheck health = declaredHealth.withDefaultsForDropped(group, ctx);
                    if (ctx.reusesPriorEntity(group.getTargetGroupArn()) && !health.isEmpty()
                            && !ctx.leaves(TARGET_GROUP, props, ElbV2CfnHealthCheck.PROPERTIES)) {
                        recordPriorHealth(r, group);
                        elbV2Service.modifyTargetGroup(ctx.region(), group.getTargetGroupArn(), health.protocol(),
                                health.port(), health.enabled(), health.path(), health.interval(), health.timeout(),
                                health.healthyThreshold(), health.unhealthyThreshold(), health.httpCode(),
                                health.grpcCode());
                    }
                    if (!left.test("TargetGroupAttributes")) {
                        targetGroupAttributes.apply(r, declaredAttributes, ctx, createdGroup);
                    }
                    if (!left.test("TargetControlPort")) {
                        targetGroupControlPort.apply(r, declaredControlPort, ctx, createdGroup);
                    }
                    if (!left.test("Targets")) {
                        reconcileTargets(r, group, targets, ctx);
                    }
                    reconcileTags(r, tags, ctx);
                });
        if (!left.test("Targets") || DECLARED_TARGETS.read(r.getAttributes()) == null) {
            DECLARED_TARGETS.record(r, ctx, attributesBefore, declaredRecord);
        }
    }

    /**
     * Applies a template's attributes to an entity this stack created or already owns, as AWS does:
     * an attribute the template does not list keeps the value it has. An entity that only shares the
     * name of another stack's is left alone. What the call changed is kept as a snapshot, so a failed
     * update can restore it.
     */
    private void applyDeclaredAttributes(StackResource r, JsonNode props, String property, ProvisionContext ctx,
                                         boolean created, String arn, Supplier<Map<String, String>> describe,
                                         Consumer<Map<String, String>> modify) {
        if (!created && !ctx.reusesPriorEntity(arn)) {
            return;
        }
        Map<String, String> declared = declaredAttributes(props, property, ctx);
        if (declared.isEmpty()) {
            return;
        }
        Map<String, String> current = describe.get();
        ObjectNode snapshot = MAPPER.createObjectNode();
        for (String key : declared.keySet()) {
            if (current.containsKey(key)) {
                snapshot.put(key, current.get(key));
            }
        }
        r.getAttributes().put(ATTRIBUTES_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
        modify.accept(declared);
    }

    /**
     * Puts back the attribute values an update changed on a load balancer or target group. A failed
     * call propagates, so the engine reports its reason, and the snapshot stays until a put back
     * succeeds.
     */
    private void restorePriorAttributes(StackResource resource) {
        JsonNode saved = CfnRollback.updateSnapshot(resource, ATTRIBUTES_UPDATE_SNAPSHOT_ATTR);
        if (saved == null) {
            return;
        }
        Map<String, String> prior = new LinkedHashMap<>();
        saved.properties().forEach(entry -> prior.put(entry.getKey(), entry.getValue().asString()));
        String arn = resource.getPhysicalId();
        String region = AwsArnUtils.parse(arn).region();
        if (!prior.isEmpty()) {
            if (LOAD_BALANCER.equals(resource.getResourceType())) {
                elbV2Service.restoreLoadBalancerAttributes(region, arn, prior);
            } else {
                elbV2Service.restoreTargetGroupAttributes(region, arn, prior);
            }
        }
        resource.getAttributes().remove(ATTRIBUTES_UPDATE_SNAPSHOT_ATTR);
    }

    /**
     * A template's {@code LoadBalancerAttributes} or {@code TargetGroupAttributes}: key and value
     * pairs that ModifyLoadBalancerAttributes and ModifyTargetGroupAttributes take. A member that
     * an Fn::If drops with AWS::NoValue, or one without a key or without a value, is left out.
     */
    private static Map<String, String> declaredAttributes(JsonNode props, String property, ProvisionContext ctx) {
        Map<String, String> attributes = new LinkedHashMap<>();
        if (props == null || !props.has(property)) {
            return attributes;
        }
        JsonNode declared = ctx.engine().resolveNodeOmittingNoValue(props.get(property));
        if (declared == null || !declared.isArray()) {
            return attributes;
        }
        for (JsonNode attribute : declared) {
            String key = ctx.resolveOptional(attribute, "Key");
            String value = ctx.resolveOptional(attribute, "Value");
            if (key != null && value != null) {
                attributes.put(key, value);
            }
        }
        return attributes;
    }

    /**
     * The template's {@code Targets}, read through the resource schema's model (list, {@code Id} text,
     * integer {@code Port}) before anything is created or registered, so a malformed declaration fails the
     * resource with the schema's model-validation error. An Fn::If that drops a target, or a member of one,
     * with AWS::NoValue leaves it out. {@code Id} is required in a target.
     */
    private static List<TargetDescription> declaredTargets(JsonNode props, ProvisionContext ctx) {
        List<TargetDescription> targets = new ArrayList<>();
        if (props == null || !props.has("Targets")) {
            return targets;
        }
        CfnPropertyTypes.Reader types = new CfnPropertyTypes.Reader(ctx.engine());
        JsonNode declared = types.read("Targets", props.get("Targets"),
                CfnPropertyTypes.propertyShape(TARGET_GROUP, "Targets"));
        types.finish();
        if (declared == null) {
            return targets;
        }
        for (int i = 0; i < declared.size(); i++) {
            JsonNode item = declared.get(i);
            if (!item.hasNonNull("Id")) {
                throw new AwsException("InvalidRequest",
                        "Model validation failed (#/Targets/" + i + ": required key [Id] not found)", 400);
            }
            TargetDescription target = new TargetDescription();
            target.setId(JsonNodes.asText(item.path("Id")));
            target.setPort(item.hasNonNull("Port") ? item.path("Port").intValue() : null);
            target.setAvailabilityZone(JsonNodes.asText(item.path("AvailabilityZone"), null));
            targets.add(target);
        }
        return targets;
    }

    /**
     * Brings the group's registrations to {@code targets}: registers each target that is not
     * registered as declared, then deregisters the registered targets the last template declared and
     * this one does not (see {@link #DECLARED_TARGETS}). A target is its Id and the port it receives
     * traffic on, the group's when it names none, which is how RegisterTargets and DeregisterTargets
     * tell registrations apart. RegisterTargets checks every target before registering any, so a
     * refused target leaves the group as it was, and the deregistration, of targets that passed those
     * checks when they were registered, comes last. An update that keeps the group saves what it
     * changed once RegisterTargets has taken the targets, before the deregistration, and
     * {@link #restorePriorRegistrations} puts it back from that. A refused target is not in it: the
     * save comes after RegisterTargets has accepted every target, so the way back never names a
     * target that was never registered.
     */
    private void reconcileTargets(StackResource r, TargetGroup tg, List<TargetDescription> targets,
                                  ProvisionContext ctx) {
        String arn = tg.getTargetGroupArn();
        boolean kept = ctx.reusesPriorEntity(arn);
        List<TargetDescription> registered = List.copyOf(tg.getTargets());
        List<TargetDescription> register = unregistered(tg, targets);
        List<TargetDescription> deregister = kept ? droppedTargets(r, tg, targets) : List.of();
        if (register.isEmpty() && deregister.isEmpty()) {
            return;
        }
        if (!register.isEmpty()) {
            elbV2Service.registerTargets(ctx.region(), arn, register);
        }
        if (kept) {
            List<TargetDescription> removed = new ArrayList<>(deregister);
            registered.stream().filter(existing -> containsTarget(register, existing, tg)).forEach(removed::add);
            ObjectNode saved = MAPPER.createObjectNode();
            saved.set("added", MAPPER.valueToTree(register.stream()
                    .filter(target -> !containsTarget(registered, target, tg)).toList()));
            saved.set("removed", MAPPER.valueToTree(removed));
            r.getAttributes().put(CfnRollback.TARGET_GROUP_TARGETS_UPDATE_SNAPSHOT_ATTR, saved.toString());
        }
        if (!deregister.isEmpty()) {
            elbV2Service.deregisterTargets(ctx.region(), arn, deregister);
        }
    }

    /** The {@code targets} that the group does not have, or has in another zone. */
    private static List<TargetDescription> unregistered(TargetGroup tg, List<TargetDescription> targets) {
        return targets.stream().filter(target -> tg.getTargets().stream().noneMatch(existing ->
                ElbV2HealthChecker.sameTarget(existing, target, tg)
                        && Objects.equals(existing.getAvailabilityZone(), target.getAvailabilityZone()))).toList();
    }

    /** The registered targets that the stack gave the group and {@code targets} does not have. */
    private static List<TargetDescription> droppedTargets(StackResource r, TargetGroup tg,
                                                          List<TargetDescription> targets) {
        List<TargetDescription> recorded = recordedTargets(r);
        return tg.getTargets().stream()
                .filter(existing -> containsTarget(recorded, existing, tg) && !containsTarget(targets, existing, tg))
                .toList();
    }

    private static ObjectNode targetsRequest(TargetGroup tg, List<TargetDescription> targets) {
        ObjectNode request = MAPPER.createObjectNode().put("TargetGroupArn", tg.getTargetGroupArn());
        ArrayNode named = request.putArray("Targets");
        targets.forEach(target -> named.addObject().put("Id", target.getId()).put("Port", target.getPort()));
        return request;
    }

    private static List<TargetDescription> recordedTargets(StackResource r) {
        String recorded = DECLARED_TARGETS.read(r.getAttributes());
        if (recorded == null) {
            return List.of();
        }
        try {
            return MAPPER.readValue(recorded, TARGET_LIST);
        } catch (JacksonException e) {
            LOG.warnv("Ignoring unreadable Targets record on {0} ({1}): {2}", r.getLogicalId(), e.getMessage(),
                    recorded);
            return List.of();
        }
    }

    private static boolean containsTarget(List<TargetDescription> targets, TargetDescription target, TargetGroup tg) {
        return targets.stream().anyMatch(candidate -> ElbV2HealthChecker.sameTarget(candidate, target, tg));
    }

    /**
     * LoadBalancerArn is create-only: an update that keeps it modifies the listener the stack
     * already owns, one that moves the listener to another balancer creates a replacement and the
     * displaced listener is deleted once the stack update commits.
     */
    private void provisionListener(StackResource r, JsonNode props, ProvisionContext ctx) {
        String lbArn = ctx.resolveOptional(props, "LoadBalancerArn");
        Listener prior = ctx.isUpdate() ? priorListener(ctx) : null;
        String effectiveLbArn = lbArn != null ? lbArn : prior != null ? prior.getLoadBalancerArn() : null;
        LoadBalancer lb = effectiveLbArn == null ? null
                : elbV2Service.describeLoadBalancers(ctx.region(), List.of(effectiveLbArn),
                null, null, null).getFirst();
        boolean gateway = lb != null && "gateway".equals(lb.getType());
        String protocol = gateway ? ctx.resolveOptional(props, "Protocol")
                : ctx.resolveOrDefault(props, "Protocol", "HTTP");
        Integer port = gateway ? ctx.resolveOptionalInt(props, "Port")
                : Integer.valueOf(parseInt(ctx.resolveOptional(props, "Port"), "Port", 80));
        String sslPolicy = ctx.resolveOptional(props, "SslPolicy");
        List<String> certificates = parseCertificates(props, ctx);
        boolean modifies = prior != null && (lbArn == null || lbArn.equals(prior.getLoadBalancerArn()));
        List<Action> defaultActions = parseActions(props != null ? props.get("DefaultActions") : null, ctx,
                !modifies);
        // An empty or absent AlpnPolicy leaves the policy the listener has, which a new listener has none of.
        List<String> declaredAlpnPolicy = ctx.resolveStringList(props, "AlpnPolicy");
        List<String> alpnPolicy = declaredAlpnPolicy.isEmpty() ? null : declaredAlpnPolicy;
        Map<String, String> tags = ctx.resolveTags(props, "Tags");

        Map<String, String> attributes = ElbV2CfnListenerAttributes.declared(props, ctx.engine());
        Set<String> droppedAttributes = ElbV2CfnListenerAttributes.dropped(props, ctx);

        if (!modifies) {
            ctx.requireCreate(r, props, prior != null);
            requireSignIn("elasticloadbalancing:CreateListener", "DefaultActions", props, ctx);
            Listener listener = elbV2Service.createListener(ctx.region(), lbArn, protocol, port, sslPolicy,
                    certificates, defaultActions, alpnPolicy, mutualAuthentication(props, ctx), tags);
            nameListener(r, listener.getListenerArn());
            listenerAttributes.apply(r, attributes, droppedAttributes, ctx, true);
            reconcileTags(r, tags, ctx);
            return;
        }
        requireChangedSignIn("elasticloadbalancing:ModifyListener", "DefaultActions", r, props, ctx);
        ElbV2AuthenticateActions.keepExistingClientSecrets(defaultActions, prior.getDefaultActions());
        nameListener(r, prior.getListenerArn());
        listenerSettings.record(r, prior);
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restorePriorListener(r), () -> {
            if (!ctx.leavesAllBut(LISTENER, props, "ListenerAttributes", "Tags")) {
                elbV2Service.modifyListener(ctx.region(), prior.getListenerArn(), protocol, port, sslPolicy,
                        certificates, defaultActions, alpnPolicy, mutualAuthentication(props, ctx));
            }
            if (!ctx.leaves(LISTENER, props, "ListenerAttributes")) {
                listenerAttributes.apply(r, attributes, droppedAttributes, ctx, false);
            }
            reconcileTags(r, tags, ctx);
        }, () -> listenerSettings.isListenerAsBefore(r) && leftNoSnapshot(r));
    }

    /**
     * The listener's settings for client certificates, null where the template has none: "After mutual authentication is
     * turned on, you must explicitly set the Mode to off to turn it off; removing the property from your template will
     * not turn it off" (MutualAuthentication).
     */
    private static MutualAuthentication mutualAuthentication(JsonNode props, ProvisionContext ctx) {
        JsonNode declared = props == null ? null : ctx.engine().resolveNode(props.get("MutualAuthentication"));
        if (declared == null || !declared.isObject()) {
            return null;
        }
        List<ClientCertificateIdentityFilter> filters = new ArrayList<>();
        for (JsonNode filter : declared.path("ClientCertificateIdentityFilters")) {
            filters.add(new ClientCertificateIdentityFilter(JsonNodes.asText(filter.path("Field"), null),
                    JsonNodes.asText(filter.path("Action"), null), JsonNodes.asText(filter.path("MatchType"), null),
                    JsonNodes.asText(filter.path("Value"), null)));
        }
        JsonNode ignoreExpiry = declared.path("IgnoreClientCertificateExpiry");
        return new MutualAuthentication(JsonNodes.asText(declared.path("Mode"), null),
                JsonNodes.asText(declared.path("TrustStoreArn"), null),
                ignoreExpiry.isMissingNode() || ignoreExpiry.isNull() ? null
                        : Boolean.valueOf(JsonNodes.asText(ignoreExpiry)),
                JsonNodes.asText(declared.path("AdvertiseTrustStoreCaNames"), null), filters);
    }

    private static void nameListener(StackResource r, String arn) {
        r.setPhysicalId(arn);
        r.getAttributes().put("ListenerArn", arn);
    }

    /**
     * ListenerArn is create-only: an update that keeps it modifies the rule the stack already owns,
     * one that moves the rule to another listener creates a replacement and the displaced rule is
     * deleted once the stack update commits.
     */
    private void provisionListenerRule(StackResource r, JsonNode props, ProvisionContext ctx) {
        String listenerArn = ctx.resolveOptional(props, "ListenerArn");
        int priority = parseInt(ctx.resolveOptional(props, "Priority"), "Priority", 1);
        List<RuleCondition> conditions = parseRuleConditions(props != null ? props.get("Conditions") : null, ctx);
        Rule prior = ctx.isUpdate() ? priorRule(ctx) : null;
        boolean modifies = prior != null && (listenerArn == null || listenerArn.equals(prior.getListenerArn()));
        List<Action> actions = parseActions(props != null ? props.get("Actions") : null, ctx, !modifies);
        List<RuleTransform> transforms = parseTransforms(props != null ? props.get("Transforms") : null, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");

        if (!modifies) {
            ctx.requireCreate(r, props, prior != null);
            requireSignIn("elasticloadbalancing:CreateRule", "Actions", props, ctx);
            nameRule(r, elbV2Service.createRule(ctx.region(), listenerArn, conditions, priority, actions,
                    transforms == null ? List.of() : transforms, tags));
            reconcileTags(r, tags, ctx);
            return;
        }
        requireChangedSignIn("elasticloadbalancing:ModifyRule", "Actions", r, props, ctx);
        ElbV2AuthenticateActions.keepExistingClientSecrets(actions, prior.getActions());
        nameRule(r, prior);
        listenerSettings.record(r, prior);
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restorePriorRule(r), () -> {
            if (!String.valueOf(priority).equals(prior.getPriority())
                    && !ctx.leaves(LISTENER_RULE, props, "Priority")) {
                elbV2Service.setRulePriorities(ctx.region(), Map.of(prior.getRuleArn(), priority));
            }
            if (!ctx.leavesAllBut(LISTENER_RULE, props, "Priority", "Tags")) {
                elbV2Service.modifyRule(ctx.region(), prior.getRuleArn(), conditions, actions, transforms);
            }
            reconcileTags(r, tags, ctx);
        }, () -> listenerSettings.isRuleAsBefore(r) && leftNoSnapshot(r));
    }

    private static void nameRule(StackResource r, Rule rule) {
        r.setPhysicalId(rule.getRuleArn());
        r.getAttributes().put("RuleArn", rule.getRuleArn());
        r.getAttributes().put("IsDefault", String.valueOf(rule.isDefault()));
    }

    /** As {@link #requireSignIn}, for an update that changes the actions; the rollback that undoes it is not asked. */
    private void requireChangedSignIn(String operation, String property, StackResource r, JsonNode props,
                                      ProvisionContext ctx) {
        if (!ctx.restoresPrevious() && !ctx.leaves(r.getResourceType(), props, property)) {
            requireSignIn(operation, property, props, ctx);
        }
    }

    /**
     * Requires what {@code operation} needs for the user pools its actions sign users in with, as the same request made
     * directly does. The check of the handler ({@link CfnHandlerWork}) asks for the operation's own action.
     */
    private void requireSignIn(String operation, String property, JsonNode props, ProvisionContext ctx) {
        if (props != null && props.has(property)) {
            ObjectNode request = MAPPER.createObjectNode();
            request.set(property, ctx.engine().resolveNode(props.get(property)));
            access.requireAction(READ_POOL_CLIENT, operation, request, ctx.region());
        }
    }

    /**
     * Adds the template's certificates to the listener's certificate list, which is how a listener
     * gets certificates beyond its default one. The physical id is {@code <ListenerArn>|<suffix>},
     * CloudFormation publishing no format for it. Certificates updates in place, see
     * {@link #changeListenerCertificates}. ListenerArn is create-only: moving the resource to another
     * listener adds the certificates there under a new physical id, and the ones it added to the
     * displaced listener are removed once the stack update commits.
     *
     * <p>The record kept per physical id holds the stack's Region, the certificates the template
     * declares, and the ones the resource added: a certificate the listener's list already held when
     * it was declared was not added by the resource, so neither its removal from the template nor the
     * resource's delete takes it off the listener. One that another resource of the stack added counts as
     * added by both, and the last of them takes it off: a resource that gets another logical ID is such a
     * pair during the update.
     */
    private void provisionListenerCertificate(StackResource r, JsonNode props, ProvisionContext ctx) {
        String listenerArn = ctx.resolveOptional(props, "ListenerArn");
        if (listenerArn == null || listenerArn.isBlank()) {
            throw new AwsException("ValidationError", LISTENER_CERTIFICATE + " requires ListenerArn", 400);
        }
        List<String> certificates = List.copyOf(new LinkedHashSet<>(parseCertificates(props, ctx)));
        if (certificates.isEmpty()) {
            throw new AwsException("ValidationError", LISTENER_CERTIFICATE + " requires Certificates", 400);
        }
        String region = ctx.region();
        ObjectNode records = certificateRecords(r.getAttributes());
        String prior = ctx.isUpdate() ? ctx.priorPhysicalId() : null;
        JsonNode priorRecord = prior == null ? null : records.get(prior);
        boolean kept = priorRecord != null && listenerArn.equals(certificateListener(prior));
        List<String> held = heldCertificates(region, listenerArn);
        List<Map<String, String>> peers = CfnWrittenPolicy.peersOf(ctx, r);
        List<String> peersAdded = held.stream()
                .filter(arn -> CfnWrittenPolicy.isClaimed(peers, certificateKey(listenerArn, arn))).toList();
        List<String> added;
        if (kept) {
            r.setPhysicalId(prior);
            List<String> previous = certificateList(priorRecord.path("declared"));
            List<String> previouslyAdded = certificateList(priorRecord.path("added"));
            List<String> add = certificates.stream().filter(arn -> !previous.contains(arn)).toList();
            List<String> remove = droppedAndAdded(previous, certificates, previouslyAdded);
            List<String> newlyAdded = add.stream().filter(arn -> !held.contains(arn)).toList();
            List<String> nextAdded = new ArrayList<>(previouslyAdded);
            nextAdded.removeAll(remove);
            nextAdded.addAll(add.stream().filter(arn -> !held.contains(arn) || peersAdded.contains(arn)).toList());
            List<String> takeOff = remove.stream().filter(arn -> !peersAdded.contains(arn)).toList();
            requireCertificates(ADD_CERTIFICATES, listenerArn, add, region);
            requireCertificates(REMOVE_CERTIFICATES, listenerArn, takeOff, region);
            CfnRollback.guarded(r, ctx, false, () -> { }, () -> restorePriorCertificates(r),
                    () -> changeListenerCertificates(r, region, listenerArn, add, takeOff, newlyAdded, priorRecord));
            added = nextAdded;
        } else {
            requireCertificates(ADD_CERTIFICATES, listenerArn, certificates, region);
            elbV2Service.addListenerCertificates(region, listenerArn, certificates);
            r.setPhysicalId(listenerArn + "|" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
            added = certificates.stream().filter(arn -> !held.contains(arn) || peersAdded.contains(arn)).toList();
        }
        records.set(r.getPhysicalId(), certificateRecord(region, certificates, added));
        writeCertificateRecords(r, records);
        claimCertificates(r, listenerArn, added);
        r.getAttributes().put("Id", r.getPhysicalId());
    }

    /** Requires what {@code operation} with {@code certificates} on the listener needs; without any none is made. */
    private void requireCertificates(String operation, String listenerArn, List<String> certificates, String region) {
        if (certificates.isEmpty()) {
            return;
        }
        ObjectNode request = MAPPER.createObjectNode().put("ListenerArn", listenerArn);
        ArrayNode listed = request.putArray("Certificates");
        certificates.forEach(arn -> listed.addObject().put("CertificateArn", arn));
        access.require(operation, request, region);
    }

    private static void claimCertificates(StackResource r, String listenerArn, List<String> added) {
        CfnWrittenPolicy.claim(r.getAttributes(),
                added.stream().map(arn -> certificateKey(listenerArn, arn)).toList(), null);
    }

    private static String certificateKey(String listenerArn, String certificateArn) {
        return listenerArn + "|" + certificateArn;
    }

    /** The certificates {@code previous} declared, {@code declared} no longer does, and the resource added. */
    private static List<String> droppedAndAdded(List<String> previous, List<String> declared, List<String> added) {
        return previous.stream().filter(arn -> !declared.contains(arn) && added.contains(arn)).toList();
    }

    /** The listener's certificate list, the default certificate aside. */
    private List<String> heldCertificates(String region, String listenerArn) {
        return elbV2Service.describeListenerCertificates(region, listenerArn).stream()
                .filter(certificate -> !certificate.isDefault())
                .map(ListenerCertificate::certificateArn)
                .toList();
    }

    /**
     * Adds the certificates the template declares and the resource did not, then removes the ones the
     * resource added that the template no longer declares. AddListenerCertificates checks every
     * certificate before adding any, so a refused one leaves the listener as it was. Once it has taken
     * them, what the update changed is saved before the removal, with the record it started from, and
     * {@link #restorePriorCertificates} puts it back from that.
     */
    private void changeListenerCertificates(StackResource r, String region, String listenerArn, List<String> add,
                                            List<String> remove, List<String> newlyAdded, JsonNode priorRecord) {
        if (add.isEmpty() && remove.isEmpty()) {
            return;
        }
        if (!add.isEmpty()) {
            elbV2Service.addListenerCertificates(region, listenerArn, add);
        }
        ObjectNode saved = MAPPER.createObjectNode();
        saved.set("added", MAPPER.valueToTree(newlyAdded));
        saved.set("removed", MAPPER.valueToTree(remove));
        saved.set("prior", priorRecord.deepCopy());
        r.getAttributes().put(CfnRollback.LISTENER_CERTIFICATES_UPDATE_SNAPSHOT_ATTR, saved.toString());
        if (!remove.isEmpty()) {
            elbV2Service.removeListenerCertificates(region, listenerArn, remove);
        }
    }

    /**
     * Removes the certificates the update added and adds back the ones it removed, in the Region the
     * resource was provisioned in, and the resource's record is the one it had before again. A failed
     * call propagates, so the engine reports its reason, and the snapshot stays until a put back
     * succeeds.
     */
    private void restorePriorCertificates(StackResource resource) {
        JsonNode saved = CfnRollback.updateSnapshot(resource, CfnRollback.LISTENER_CERTIFICATES_UPDATE_SNAPSHOT_ATTR);
        String listenerArn = certificateListener(resource.getPhysicalId());
        if (saved == null || listenerArn == null) {
            return;
        }
        JsonNode prior = saved.path("prior");
        String region = recordRegion(prior, listenerArn, null);
        List<String> added = certificateList(saved.path("added"));
        List<String> removed = certificateList(saved.path("removed"));
        requireCertificates(REMOVE_CERTIFICATES, listenerArn, added, region);
        requireCertificates(ADD_CERTIFICATES, listenerArn, removed, region);
        if (!added.isEmpty()) {
            elbV2Service.removeListenerCertificates(region, listenerArn, added);
        }
        if (!removed.isEmpty()) {
            elbV2Service.addListenerCertificates(region, listenerArn, removed);
        }
        ObjectNode records = certificateRecords(resource.getAttributes());
        records.set(resource.getPhysicalId(), prior.deepCopy());
        writeCertificateRecords(resource, records);
        claimCertificates(resource, listenerArn, certificateList(prior.path("added")));
        resource.getAttributes().remove(CfnRollback.LISTENER_CERTIFICATES_UPDATE_SNAPSHOT_ATTR);
    }

    /**
     * Removes from its listener the certificates {@code physicalId} added, in the Region it was
     * provisioned in, and drops its record. One that a peer added too stays. A listener already gone took
     * them with it; an id with no record names nothing this stack added.
     */
    private void removeListenerCertificates(StackResource resource, String physicalId, String region,
                                            Collection<StackResource> peers) {
        String listenerArn = physicalId == null ? null : certificateListener(physicalId);
        if (listenerArn == null) {
            return;
        }
        ObjectNode records = certificateRecords(resource.getAttributes());
        JsonNode record = records.get(physicalId);
        List<Map<String, String>> peerAttributes = CfnWrittenPolicy.attributesOf(peers);
        List<String> added = record == null ? List.of() : certificateList(record.path("added")).stream()
                .filter(arn -> !CfnWrittenPolicy.isClaimed(peerAttributes, certificateKey(listenerArn, arn))).toList();
        if (!added.isEmpty()) {
            String recordedRegion = recordRegion(record, listenerArn, region);
            CfnDeletes.safeDelete("listener certificates", physicalId, () -> {
                // Fails for a listener that is gone, for which there is no request to ask for.
                elbV2Service.describeListenerCertificates(recordedRegion, listenerArn);
                requireCertificates(REMOVE_CERTIFICATES, listenerArn, added, recordedRegion);
                elbV2Service.removeListenerCertificates(recordedRegion, listenerArn, added);
            }, "ListenerNotFound");
        }
        records.remove(physicalId);
        writeCertificateRecords(resource, records);
    }

    /** The listener a listener certificate physical id names, or null when the id is no such id. */
    private static String certificateListener(String physicalId) {
        int bar = physicalId.indexOf('|');
        if (bar <= 0) {
            return null;
        }
        String listenerArn = physicalId.substring(0, bar);
        return AwsArnUtils.isArn(listenerArn) ? listenerArn : null;
    }

    /** The Region a record was provisioned in, else {@code fallback}, else the listener ARN's. */
    private static String recordRegion(JsonNode record, String listenerArn, String fallback) {
        String recorded = record == null ? null : JsonNodes.asText(record.path("region"), null);
        if (recorded != null) {
            return recorded;
        }
        return fallback != null ? fallback : AwsArnUtils.parse(listenerArn).region();
    }

    private static ObjectNode certificateRecord(String region, List<String> declared, List<String> added) {
        ObjectNode record = MAPPER.createObjectNode();
        record.put("region", region);
        record.set("declared", MAPPER.valueToTree(declared));
        record.set("added", MAPPER.valueToTree(added));
        return record;
    }

    private static List<String> certificateList(JsonNode node) {
        return node.isArray() ? MAPPER.convertValue(node, CERTIFICATE_LIST) : List.of();
    }

    private static ObjectNode certificateRecords(Map<String, String> attributes) {
        String recorded = attributes.get(LISTENER_CERTIFICATES_ATTR);
        if (recorded == null) {
            return MAPPER.createObjectNode();
        }
        try {
            JsonNode parsed = MAPPER.readTree(recorded);
            return parsed.isObject() ? (ObjectNode) parsed : MAPPER.createObjectNode();
        } catch (JacksonException e) {
            LOG.warnv("Ignoring unreadable listener certificates record ({0}): {1}", e.getMessage(), recorded);
            return MAPPER.createObjectNode();
        }
    }

    private static void writeCertificateRecords(StackResource r, ObjectNode records) {
        if (records.isEmpty()) {
            r.getAttributes().remove(LISTENER_CERTIFICATES_ATTR);
        } else {
            r.getAttributes().put(LISTENER_CERTIFICATES_ATTR, records.toString());
        }
    }

    /** The listener the stack points at, or null when it was removed out of band (then create). */
    private Listener priorListener(ProvisionContext ctx) {
        try {
            return elbV2Service.describeListeners(ctx.region(), null, List.of(ctx.priorPhysicalId()))
                    .stream().findFirst().orElse(null);
        } catch (AwsException e) {
            if (!"ListenerNotFound".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("Listener {0} no longer exists, creating it again", ctx.priorPhysicalId());
            return null;
        }
    }

    private Rule priorRule(ProvisionContext ctx) {
        try {
            return elbV2Service.describeRules(ctx.region(), null, List.of(ctx.priorPhysicalId()))
                    .stream().findFirst().orElse(null);
        } catch (AwsException e) {
            if (!"RuleNotFound".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("Rule {0} no longer exists, creating it again", ctx.priorPhysicalId());
            return null;
        }
    }

    private static String nameOrPrior(String declared, String prior, ProvisionContext ctx, String logicalId) {
        if (declared != null && !declared.isBlank()) {
            return declared;
        }
        if (prior != null && !prior.isBlank()) {
            return prior;
        }
        return generateElbName(ctx.stackName(), logicalId);
    }

    /** ELBv2 names: at most 32 characters of {@code [A-Za-z0-9-]}, no leading or trailing hyphen. */
    private static String generateElbName(String stackName, String logicalId) {
        String base = (stackName + "-" + logicalId).replaceAll("[^A-Za-z0-9-]", "");
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        int maxBase = 32 - 1 - suffix.length();
        if (base.length() > maxBase) {
            base = base.substring(0, maxBase);
        }
        base = base.replaceAll("-+$", "");
        if (base.isEmpty()) {
            base = "elb";
        }
        return base + "-" + suffix;
    }

    /** The ARN resource is {@code loadbalancer/<type>/<name>/<id>}; the full name drops the prefix. */
    private static String loadBalancerFullName(String lbArn) {
        String resource = AwsArnUtils.parse(lbArn).resource();
        String prefix = ElbResourceType.LOAD_BALANCER.prefix();
        return resource.startsWith(prefix) ? resource.substring(prefix.length()) : resource;
    }

    /** The target group full name keeps its prefix: {@code targetgroup/<name>/<id>}. */
    private static String targetGroupFullName(String tgArn) {
        return AwsArnUtils.parse(tgArn).resource();
    }

    private static List<String> parseCertificates(JsonNode props, ProvisionContext ctx) {
        List<String> result = new ArrayList<>();
        if (props == null || !props.has("Certificates") || props.get("Certificates").isNull()) {
            return result;
        }
        JsonNode resolved = ctx.engine().resolveNode(props.get("Certificates"));
        if (resolved.isArray()) {
            for (JsonNode c : resolved) {
                if (c.hasNonNull("CertificateArn")) {
                    result.add(JsonNodes.asText(c.path("CertificateArn")));
                }
            }
        }
        return result;
    }

    /** @param creating as {@link ElbV2AuthenticateActions#setOidc} takes it */
    private static List<Action> parseActions(JsonNode node, ProvisionContext ctx, boolean creating) {
        List<Action> result = new ArrayList<>();
        if (node == null || node.isNull()) {
            return result;
        }
        JsonNode resolved = ctx.engine().resolveNode(node);
        if (!resolved.isArray()) {
            return result;
        }
        for (JsonNode item : resolved) {
            Action action = new Action();
            action.setType(textOrNull(item, "Type"));
            if (item.hasNonNull("Order")) {
                action.setOrder(JsonNodes.asInt(item.path("Order"), 0));
            }
            if (item.hasNonNull("TargetGroupArn")) {
                action.setTargetGroupArn(JsonNodes.asText(item.path("TargetGroupArn")));
            }
            JsonNode forward = item.path("ForwardConfig");
            if (forward.isObject()) {
                JsonNode tgs = forward.path("TargetGroups");
                if (tgs.isArray()) {
                    List<Action.TargetGroupTuple> tuples = new ArrayList<>();
                    for (JsonNode t : tgs) {
                        Action.TargetGroupTuple tuple = new Action.TargetGroupTuple();
                        if (t.hasNonNull("TargetGroupArn")) {
                            tuple.setTargetGroupArn(JsonNodes.asText(t.path("TargetGroupArn")));
                        }
                        if (t.hasNonNull("Weight")) {
                            tuple.setWeight(JsonNodes.asInt(t.path("Weight"), 0));
                        }
                        tuples.add(tuple);
                    }
                    action.setTargetGroups(tuples);
                }
                JsonNode stickiness = forward.path("TargetGroupStickinessConfig");
                if (stickiness.isObject()) {
                    if (stickiness.hasNonNull("Enabled")) {
                        action.setStickinessEnabled(JsonNodes.asBoolean(stickiness.path("Enabled"), false));
                    }
                    if (stickiness.hasNonNull("DurationSeconds")) {
                        action.setStickinessDurationSeconds(JsonNodes.asInt(stickiness.path("DurationSeconds"), 0));
                    }
                }
            }
            JsonNode redirect = item.path("RedirectConfig");
            if (redirect.isObject()) {
                action.setRedirectProtocol(textOrNull(redirect, "Protocol"));
                action.setRedirectPort(textOrNull(redirect, "Port"));
                action.setRedirectHost(textOrNull(redirect, "Host"));
                action.setRedirectPath(textOrNull(redirect, "Path"));
                action.setRedirectQuery(textOrNull(redirect, "Query"));
                action.setRedirectStatusCode(textOrNull(redirect, "StatusCode"));
            }
            JsonNode fixed = item.path("FixedResponseConfig");
            if (fixed.isObject()) {
                action.setFixedResponseStatusCode(textOrNull(fixed, "StatusCode"));
                action.setFixedResponseContentType(textOrNull(fixed, "ContentType"));
                action.setFixedResponseMessageBody(textOrNull(fixed, "MessageBody"));
            }
            if (ElbV2AuthenticateActions.OIDC.equals(action.getType())) {
                JsonNode oidc = item.path("AuthenticateOidcConfig");
                ElbV2AuthenticateActions.setOidc(action, name -> textOrNull(oidc, name), authExtraParams(oidc),
                        creating);
            } else if (ElbV2AuthenticateActions.COGNITO.equals(action.getType())) {
                JsonNode cognito = item.path("AuthenticateCognitoConfig");
                ElbV2AuthenticateActions.setCognito(action, name -> textOrNull(cognito, name),
                        authExtraParams(cognito));
            }
            result.add(action);
        }
        return result;
    }

    private static Map<String, String> authExtraParams(JsonNode config) {
        Map<String, String> params = new LinkedHashMap<>();
        config.path("AuthenticationRequestExtraParams").properties()
                .forEach(param -> params.put(param.getKey(), JsonNodes.asText(param.getValue())));
        return params;
    }

    private static List<RuleCondition> parseRuleConditions(JsonNode node, ProvisionContext ctx) {
        List<RuleCondition> result = new ArrayList<>();
        if (node == null || node.isNull()) {
            return result;
        }
        JsonNode resolved = ctx.engine().resolveNode(node);
        if (!resolved.isArray()) {
            return result;
        }
        for (JsonNode item : resolved) {
            RuleCondition condition = new RuleCondition();
            condition.setField(textOrNull(item, "Field"));
            if (item.path("Values").isArray()) {
                condition.setValues(toStringList(item.path("Values")));
            }
            JsonNode pathCfg = item.path("PathPatternConfig");
            if (pathCfg.path("Values").isArray()) {
                condition.setPathPatternValues(toStringList(pathCfg.path("Values")));
            }
            if (pathCfg.path("RegexValues").isArray()) {
                condition.setPathPatternRegexValues(toStringList(pathCfg.path("RegexValues")));
            }
            JsonNode hostCfg = item.path("HostHeaderConfig");
            if (hostCfg.path("Values").isArray()) {
                condition.setHostHeaderValues(toStringList(hostCfg.path("Values")));
            }
            if (hostCfg.path("RegexValues").isArray()) {
                condition.setHostHeaderRegexValues(toStringList(hostCfg.path("RegexValues")));
            }
            JsonNode httpHeaderCfg = item.path("HttpHeaderConfig");
            if (httpHeaderCfg.isObject()) {
                condition.setHttpHeaderName(textOrNull(httpHeaderCfg, "HttpHeaderName"));
                if (httpHeaderCfg.path("Values").isArray()) {
                    condition.setHttpHeaderValues(toStringList(httpHeaderCfg.path("Values")));
                }
                if (httpHeaderCfg.path("RegexValues").isArray()) {
                    condition.setHttpHeaderRegexValues(toStringList(httpHeaderCfg.path("RegexValues")));
                }
            }
            if (item.path("RegexValues").isArray()) {
                RuleRegexValues.useShortForm(condition, toStringList(item.path("RegexValues")));
            }
            JsonNode methodCfg = item.path("HttpRequestMethodConfig");
            if (methodCfg.path("Values").isArray()) {
                condition.setHttpMethodValues(toStringList(methodCfg.path("Values")));
            }
            JsonNode sourceIpCfg = item.path("SourceIpConfig");
            if (sourceIpCfg.path("Values").isArray()) {
                condition.setSourceIpValues(toStringList(sourceIpCfg.path("Values")));
            }
            JsonNode queryCfg = item.path("QueryStringConfig");
            if (queryCfg.path("Values").isArray()) {
                List<RuleCondition.QueryStringPair> pairs = new ArrayList<>();
                for (JsonNode q : queryCfg.path("Values")) {
                    RuleCondition.QueryStringPair pair = new RuleCondition.QueryStringPair();
                    pair.setKey(textOrNull(q, "Key"));
                    pair.setValue(textOrNull(q, "Value"));
                    pairs.add(pair);
                }
                condition.setQueryStringValues(pairs);
            }
            result.add(condition);
        }
        RuleRegexValues.validateConditions(result);
        return result;
    }

    /**
     * The transforms the template declares, or null when it declares none, with which an update leaves the rule's:
     * AWS's page of the property does not say that removing it from a template removes them. An empty list does.
     */
    private static List<RuleTransform> parseTransforms(JsonNode node, ProvisionContext ctx) {
        JsonNode resolved = node == null ? null : ctx.engine().resolveNode(node);
        if (resolved == null || !resolved.isArray()) {
            return null;
        }
        List<RuleTransform> result = new ArrayList<>();
        for (JsonNode item : resolved) {
            result.add(ElbV2RuleTransforms.of(textOrNull(item, "Type"),
                    parseRewrites(item.get("HostHeaderRewriteConfig")),
                    parseRewrites(item.get("UrlRewriteConfig"))));
        }
        return result;
    }

    private static List<RuleTransform.Rewrite> parseRewrites(JsonNode config) {
        if (config == null || config.isNull()) {
            return null;
        }
        List<RuleTransform.Rewrite> rewrites = new ArrayList<>();
        for (JsonNode rewrite : config.path("Rewrites")) {
            rewrites.add(new RuleTransform.Rewrite(textOrNull(rewrite, "Regex"), textOrNull(rewrite, "Replace")));
        }
        return rewrites;
    }

    /** An absent value takes the default; anything present has to be an integer. */
    private static int parseInt(String value, String property, int fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw notAnInteger(property);
        }
    }

    private static AwsException notAnInteger(String property) {
        return new AwsException("ValidationError", "Value of property " + property + " must be an integer.", 400);
    }

    private static String textOrNull(JsonNode node, String field) {
        return node != null && node.hasNonNull(field) ? JsonNodes.asText(node.path(field)) : null;
    }

    private static List<String> toStringList(JsonNode node) {
        List<String> result = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(v -> result.add(JsonNodes.asText(v)));
        }
        return result;
    }
}
