package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2PrivateLinkService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.VpcEndpointServiceConfiguration;
import io.floci.aws.services.ec2.model.VpcEndpointServicePermission;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * CloudFormation provisioning for {@code AWS::EC2::VPCEndpointService} and
 * {@code AWS::EC2::VPCEndpointServicePermissions}. Every property of both is updated in place, except
 * the permissions' {@code ServiceId}, which replaces; {@code AllowedPrincipals} is the whole set.
 */
@ApplicationScoped
public class Ec2VpcEndpointServiceCfnProvisioner implements CfnResourceProvisioner {

    private static final String SERVICE = "AWS::EC2::VPCEndpointService";
    private static final String PERMISSIONS = "AWS::EC2::VPCEndpointServicePermissions";
    private static final String NOT_FOUND = "InvalidVpcEndpointServiceId.NotFound";
    private static final String MODIFY = "ec2:ModifyVpcEndpointServiceConfiguration";
    private static final String MODIFY_PERMISSIONS = "ec2:ModifyVpcEndpointServicePermissions";
    /**
     * Who had been allowed on the service an update moves the permissions to, until that is done: another resource of
     * the stack may have said so. A create keeps it in {@link CfnRollback#CREATE_UNDO_SNAPSHOT_ATTR}.
     */
    private static final String TAKEOVER_ATTR = "__FlociEndpointPermissionsTakeover";
    private static final String DECLARED_TAG_KEYS_ATTR = "__FlociDeclaredTagKeys";

    private final Ec2PrivateLinkService privateLink;
    private final Ec2Service ec2Service;

    @Inject
    public Ec2VpcEndpointServiceCfnProvisioner(Ec2PrivateLinkService privateLink, Ec2Service ec2Service) {
        this.privateLink = privateLink;
        this.ec2Service = ec2Service;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(SERVICE, PERMISSIONS);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case "AWS::EC2::VPCEndpointService" -> provisionService(r, props, ctx);
            case "AWS::EC2::VPCEndpointServicePermissions" -> provisionPermissions(r, props, ctx);
            default -> throw new IllegalStateException("Ec2VpcEndpointServiceCfnProvisioner cannot handle "
                    + r.getResourceType());
        }
    }

    private void provisionService(StackResource r, JsonNode props, ProvisionContext ctx) {
        String region = ctx.region();
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        String acceptance = ctx.resolveOptional(props, "AcceptanceRequired");
        Ec2PrivateLinkService.ServiceSpec spec = new Ec2PrivateLinkService.ServiceSpec(
                acceptance == null || acceptance.isBlank() ? null : Boolean.parseBoolean(acceptance),
                ctx.resolveStringList(props, "NetworkLoadBalancerArns"),
                ctx.resolveStringList(props, "GatewayLoadBalancerArns"),
                blankToNull(ctx.resolveOptional(props, "PrivateDnsName")),
                ctx.resolveStringList(props, "SupportedIpAddressTypes"),
                ctx.resolveStringList(props, "SupportedRegions"),
                Ec2Tags.validatedTags(tags), null);
        String payerResponsibility = blankToNull(ctx.resolveOptional(props, "PayerResponsibility"));
        VpcEndpointServiceConfiguration service;
        if (ctx.isUpdate()) {
            requireUpdate(r, spec, payerResponsibility, ctx.changes(SERVICE, props), ctx);
            if (!ctx.leavesAllBut(SERVICE, props, "PayerResponsibility", "Tags")) {
                privateLink.update(region, ctx.priorPhysicalId(), changed(spec, props,
                        privateLink.describeOne(region, ctx.priorPhysicalId()), ctx));
            }
            if (!ctx.leavesTags(r)) {
                Ec2Tags.reconcileOwned(ec2Service, region, ctx.priorPhysicalId(),
                        MovedTags.dropped(Ec2Tags.ownedKeys(r, DECLARED_TAG_KEYS_ATTR, ctx), tags),
                        ctx.givenTags(r, tags));
            }
            service = privateLink.describeOne(region, ctx.priorPhysicalId());
        } else {
            service = privateLink.create(region, spec);
        }
        String serviceId = service.getServiceId();
        r.setPhysicalId(serviceId);
        if (payerResponsibility != null && !ctx.leaves(SERVICE, props, "PayerResponsibility")) {
            boolean made = !ctx.isUpdate();
            CfnRollback.guarded(r, ctx, made, () -> privateLink.delete(region, List.of(serviceId)), () -> { },
                    () -> {
                        if (made) {
                            requirePayer(r, serviceId, payerResponsibility, ctx);
                        }
                        privateLink.modifyPayerResponsibility(region, serviceId, payerResponsibility);
                    });
        }
        Ec2Tags.recordKeys(r, DECLARED_TAG_KEYS_ATTR, tags);
        r.getAttributes().put("ServiceId", service.getServiceId());
        for (String member : List.of("Name", "State", "Type", "Value")) {
            r.getAttributes().remove("PrivateDnsNameConfiguration." + member);
        }
        if (service.getPrivateDnsName() != null) {
            r.getAttributes().put("PrivateDnsNameConfiguration.Name", service.getPrivateDnsVerificationName());
            r.getAttributes().put("PrivateDnsNameConfiguration.State",
                    Ec2PrivateLinkService.privateDnsVerificationState(service));
            r.getAttributes().put("PrivateDnsNameConfiguration.Type", "TXT");
            r.getAttributes().put("PrivateDnsNameConfiguration.Value", service.getPrivateDnsVerificationValue());
        }
    }

    /** What {@code spec} says of the properties the update changes; the others keep what the service holds. */
    private static Ec2PrivateLinkService.ServiceSpec changed(Ec2PrivateLinkService.ServiceSpec spec, JsonNode props,
                                                             VpcEndpointServiceConfiguration held,
                                                             ProvisionContext ctx) {
        return new Ec2PrivateLinkService.ServiceSpec(
                ctx.leaves(SERVICE, props, "AcceptanceRequired")
                        ? Boolean.valueOf(held.isAcceptanceRequired()) : spec.acceptanceRequired(),
                ctx.leaves(SERVICE, props, "NetworkLoadBalancerArns")
                        ? held.networkLoadBalancerArns() : spec.networkLoadBalancerArns(),
                ctx.leaves(SERVICE, props, "GatewayLoadBalancerArns")
                        ? held.gatewayLoadBalancerArns() : spec.gatewayLoadBalancerArns(),
                ctx.leaves(SERVICE, props, "PrivateDnsName") ? held.getPrivateDnsName() : spec.privateDnsName(),
                ctx.leaves(SERVICE, props, "SupportedIpAddressTypes")
                        ? held.supportedIpAddressTypes() : spec.supportedIpAddressTypes(),
                ctx.leaves(SERVICE, props, "SupportedRegions") ? held.supportedRegions() : spec.supportedRegions(),
                spec.tags(), spec.clientToken());
    }

    /** Requires each request the changed properties take: who pays has its own. */
    private static void requireUpdate(StackResource r, Ec2PrivateLinkService.ServiceSpec spec,
                                      String payerResponsibility, PropertyChanges changes, ProvisionContext ctx) {
        Set<String> written = new HashSet<>(changes.written());
        written.remove("Tags");
        if (written.remove("PayerResponsibility") && payerResponsibility != null) {
            requirePayer(r, ctx.priorPhysicalId(), payerResponsibility, ctx);
        }
        if (!written.isEmpty()) {
            ctx.requireUpdateCall(r, MODIFY, modify(ctx.priorPhysicalId(), written, spec.acceptanceRequired(),
                    spec.privateDnsName()));
            ctx.undoneBy(r, MODIFY, modify(ctx.priorPhysicalId(), written,
                    Boolean.parseBoolean(prior("AcceptanceRequired", ctx)), prior("PrivateDnsName", ctx)));
        }
    }

    /** The value the former template gives, or null for none, as while a rollback puts that one back. */
    private static String prior(String property, ProvisionContext ctx) {
        JsonNode value = ctx.priorProperties() == null ? null : ctx.priorProperties().get(property);
        return value == null || value.isNull() ? null : blankToNull(ctx.priorEngine().resolve(value));
    }

    /** The request giving the service those of its properties that are {@code written}. */
    private static ObjectNode modify(String serviceId, Set<String> written, Boolean acceptanceRequired,
                                     String privateDnsName) {
        ObjectNode request = JsonNodeFactory.instance.objectNode().put("ServiceId", serviceId);
        if (written.contains("AcceptanceRequired")) {
            // An update to a template without the property turns it off.
            request.put("AcceptanceRequired", Boolean.TRUE.equals(acceptanceRequired));
        }
        if (written.contains("PrivateDnsName")) {
            if (privateDnsName == null) {
                request.put("RemovePrivateDnsName", true);
            } else {
                request.put("PrivateDnsName", privateDnsName);
            }
        }
        return request;
    }

    private static void requirePayer(StackResource r, String serviceId, String payerResponsibility,
                                     ProvisionContext ctx) {
        ctx.requireCall(r, "ec2:ModifyVpcEndpointServicePayerResponsibility", JsonNodeFactory.instance.objectNode()
                .put("ServiceId", serviceId).put("PayerResponsibility", payerResponsibility));
    }

    private static List<String> principals(List<VpcEndpointServicePermission> permissions) {
        return permissions.stream().map(VpcEndpointServicePermission::getPrincipal).toList();
    }

    private void provisionPermissions(StackResource r, JsonNode props, ProvisionContext ctx) {
        String serviceId = blankToNull(ctx.resolveOptional(props, "ServiceId"));
        if (serviceId == null) {
            throw new AwsException("ValidationError", "Property ServiceId cannot be empty.", 400);
        }
        r.getAttributes().remove(TAKEOVER_ATTR);
        boolean another = !ctx.isUpdate() || !serviceId.equals(ctx.priorPhysicalId());
        VpcEndpointServiceConfiguration held = privateLink.describeOne(ctx.region(), serviceId);
        List<String> principals = ctx.resolveStringList(props, "AllowedPrincipals");
        List<String> attachmentPrincipals = ctx.resolveStringList(props, "TransitGatewayAttachmentAllowedPrincipals");
        if (!another) {
            // A list the update leaves stays as it is: it may have been changed outside the stack since.
            principals = ctx.leaves(PERMISSIONS, props, "AllowedPrincipals")
                    ? principals(held.getAllowedPrincipals()) : principals;
            attachmentPrincipals = ctx.leaves(PERMISSIONS, props, "TransitGatewayAttachmentAllowedPrincipals")
                    ? principals(held.getTransitGatewayAttachmentPrincipals()) : attachmentPrincipals;
        }
        ObjectNode before = permissions(held);
        // The dispatcher records those of another service: replacement-policy.tsv has them as engine.
        privateLink.replaceAllPermissions(ctx.region(), serviceId, principals, attachmentPrincipals);
        r.setPhysicalId(serviceId);
        CfnWrittenPolicy.claim(r.getAttributes(), List.of(key(serviceId)),
                permissions(principals, attachmentPrincipals).toString());
        if (another && !before.equals(permissions(List.of(), List.of()))) {
            r.getAttributes().put(ctx.isUpdate() ? TAKEOVER_ATTR : CfnRollback.CREATE_UNDO_SNAPSHOT_ATTR,
                    before.put("ServiceId", serviceId).toString());
            ctx.undoneBy(r, MODIFY_PERMISSIONS, JsonNodeFactory.instance.objectNode().put("ServiceId", serviceId));
        }
    }

    /** What a claim of the permissions of a service names: not the service, which any resource may name. */
    private static String key(String serviceId) {
        return "ec2:VpcEndpointServicePermissions:" + serviceId;
    }

    private static ObjectNode permissions(VpcEndpointServiceConfiguration service) {
        return permissions(principals(service.getAllowedPrincipals()),
                principals(service.getTransitGatewayAttachmentPrincipals()));
    }

    /** The same for the same principals, in whatever order they are named. */
    private static ObjectNode permissions(List<String> principals, List<String> attachmentPrincipals) {
        ObjectNode permissions = JsonNodeFactory.instance.objectNode();
        principals.stream().distinct().sorted().forEach(permissions.putArray("AllowedPrincipals")::add);
        attachmentPrincipals.stream().distinct().sorted()
                .forEach(permissions.putArray("TransitGatewayAttachmentAllowedPrincipals")::add);
        return permissions;
    }

    /** The permissions that the rolled back create of the resource wrote over are those of the service again. */
    @Override
    public boolean undoTakeover(StackResource resource, String region) {
        if (!resource.getAttributes().containsKey(CfnRollback.CREATE_UNDO_SNAPSHOT_ATTR)) {
            return false;
        }
        giveBackOrDelete(resource, CfnRollback.CREATE_UNDO_SNAPSHOT_ATTR, resource.getResourceType(),
                resource.getPhysicalId(), region);
        return true;
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        try {
            return ReplacementCleanup.rollback(resource, (type, physicalId, region) ->
                    giveBackOrDelete(resource, TAKEOVER_ATTR, type, physicalId, region));
        } catch (RuntimeException failure) {
            if (resource.getAttributes().containsKey(TAKEOVER_ATTR)) {
                // What the service had before the update is not back.
                ReplacementCleanup.failRollback(resource);
            }
            throw failure;
        }
    }

    /** Gives the service the permissions that {@code record} has of it, and otherwise deletes what the stack made. */
    private void giveBackOrDelete(StackResource resource, String record, String resourceType, String physicalId,
                                  String region) {
        JsonNode before = CfnRollback.updateSnapshot(resource, record);
        if (before == null || !physicalId.equals(CfnRollback.snapshotText(before, "ServiceId"))) {
            delete(resourceType, physicalId, region);
            return;
        }
        CfnDeletes.safeDelete("VPC endpoint service permissions", physicalId,
                () -> privateLink.replaceAllPermissions(region, physicalId, texts(before.path("AllowedPrincipals")),
                        texts(before.path("TransitGatewayAttachmentAllowedPrincipals"))), NOT_FOUND);
        resource.getAttributes().remove(record);
    }

    private static List<String> texts(JsonNode list) {
        return list.valueStream().map(JsonNodes::asText).toList();
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return completeUpdate(resource, List.of());
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource, Collection<StackResource> peers) {
        resource.getAttributes().remove(TAKEOVER_ATTR);
        return ReplacementCleanup.complete(resource, (type, physicalId, region) ->
                delete(type, physicalId, region, CfnWrittenPolicy.attributesOf(peers)));
    }

    @Override
    public UpdateCleanupResult completeDeleteCleanup(StackResource resource, Collection<StackResource> peers) {
        return completeUpdate(resource, peers);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(TAKEOVER_ATTR);
        ReplacementCleanup.clear(resource);
    }

    @Override
    public void delete(StackResource resource, String region, Collection<StackResource> peers) {
        delete(resource.getResourceType(), resource.getPhysicalId(), region, CfnWrittenPolicy.attributesOf(peers));
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        delete(resourceType, physicalId, region, List.of());
    }

    /** @param peers the attributes of the other resources of the stack: permissions that one of them wrote stay */
    private void delete(String resourceType, String physicalId, String region, List<Map<String, String>> peers) {
        if (SERVICE.equals(resourceType)) {
            CfnDeletes.safeDelete("VPC endpoint service", physicalId, () -> {
                List<Ec2PrivateLinkService.Unsuccessful> failed = privateLink.delete(region, List.of(physicalId));
                if (!failed.isEmpty()) {
                    throw new AwsException(failed.getFirst().code(), failed.getFirst().message(), 400);
                }
            }, NOT_FOUND);
        } else if (PERMISSIONS.equals(resourceType)) {
            CfnWrittenPolicy.clearUnlessClaimed("VPC endpoint service permissions", physicalId, key(physicalId), peers,
                    () -> permissions(privateLink.describeOne(region, physicalId)).toString(),
                    () -> privateLink.replaceAllPermissions(region, physicalId, List.of(), List.of()), NOT_FOUND);
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
