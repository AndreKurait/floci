package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * CloudFormation provisioning for {@code AWS::EC2::VPCGatewayAttachment} (issue #1970).
 *
 * <p>The physical id is {@code igw|<vpcId>|<gatewayId>}. The leading kind tag records how the
 * attachment was declared rather than inferring it from the gateway id's prefix, so a template
 * that puts an {@code igw-*} value in {@code VpnGatewayId} can never make {@link #delete} tear
 * down an internet-gateway attachment this stack never created.
 */
@ApplicationScoped
public class Ec2VpcGatewayAttachmentCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(Ec2VpcGatewayAttachmentCfnProvisioner.class);

    /** Kind tag for the internet-gateway form — the only form with a backing model. */
    private static final String IGW_KIND = "igw";

    /** Says whether a replacement a failed rollback left owed still has its detach owed. */
    private static final String DETACH_OWED_NOTE = "detachOwed";
    private static final String DETACH_OWED = "true";
    private static final String DETACH_DONE = "false";

    private final Ec2Service ec2Service;

    @Inject
    public Ec2VpcGatewayAttachmentCfnProvisioner(Ec2Service ec2Service) {
        this.ec2Service = ec2Service;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::EC2::VPCGatewayAttachment");
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        String vpcId = ctx.resolveOptional(props, "VpcId");
        if (vpcId == null || vpcId.isBlank()) {
            // Without this the attachment lands with a null VpcId, which both shows up in
            // DescribeInternetGateways and makes every later detach on that gateway throw.
            throw new AwsException("ValidationError",
                    "Property VpcId is required for AWS::EC2::VPCGatewayAttachment", 400);
        }

        String igwId = ctx.resolveOptional(props, "InternetGatewayId");
        String vgwId = ctx.resolveOptional(props, "VpnGatewayId");
        boolean hasIgw = igwId != null && !igwId.isBlank();
        boolean hasVgw = vgwId != null && !vgwId.isBlank();
        if (hasIgw == hasVgw) {
            throw new AwsException("ValidationError",
                    "AWS::EC2::VPCGatewayAttachment requires exactly one of "
                    + "InternetGatewayId or VpnGatewayId", 400);
        }
        if (hasVgw) {
            // There is no VPN gateway model to attach to and nothing DescribeVpnGateways
            // could report afterwards, so recording a physical id would report
            // CREATE_COMPLETE for an attachment that does not exist. Fail instead.
            throw new AwsException("ValidationError",
                    "AWS::EC2::VPCGatewayAttachment with VpnGatewayId is not supported: "
                    + "this emulator has no VPN gateway model", 400);
        }

        String physicalId = IGW_KIND + "|" + vpcId + "|" + igwId;
        String prior = r.getPhysicalId();
        if (physicalId.equals(prior)) {
            // Unchanged on update — re-attaching would duplicate the attachment.
            ReplacementCleanup.record(r, ctx, attributesBefore);
            return;
        }

        // Detach first: attach rejects a VPC that already has a gateway, and a gateway that is
        // still attached elsewhere. If the new attach fails, put the old pair back.
        if (isPair(prior)) {
            ctx.requireDelete(r);
        }
        detachAttachment(prior, ctx.region());
        try {
            ec2Service.attachInternetGateway(ctx.region(), igwId, vpcId);
        } catch (RuntimeException e) {
            reattachAttachment(prior, ctx.region());
            throw e;
        }
        r.setPhysicalId(physicalId);
        ReplacementCleanup.record(r, ctx, attributesBefore);
        // This pair may be on the list from an earlier rollback that detached it: it is attached again now.
        ReplacementCleanup.note(r, physicalId, DETACH_OWED_NOTE, DETACH_OWED);
    }

    /**
     * Puts the pair the update detached back: the shared rollback names it on the resource again, and
     * the callback detaches the replacement, then attaches the prior pair. The replacement is detached
     * first, because attaching the prior pair while the replacement still holds its gateway or VPC fails,
     * and a retry would then find the prior pair already attached.
     *
     * <p>A rollback that fails leaves the replacement owed with a note that says whether its detach is
     * still owed: it is when that detach failed, and not when it went through and attaching the prior pair
     * failed, so a pair someone attached since is not taken from them. A retry whose note says the detach
     * went through does not detach again.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        AtomicReference<String> attempted = new AtomicReference<>();
        AtomicBoolean detachFailed = new AtomicBoolean();
        try {
            ReplacementCleanup.rollback(resource, (resourceType, replacement, region) -> {
                attempted.set(replacement);
                if (!DETACH_DONE.equals(ReplacementCleanup.noted(resource, replacement, DETACH_OWED_NOTE))) {
                    try {
                        detachOwedPair(replacement, region);
                    } catch (RuntimeException failure) {
                        detachFailed.set(true);
                        throw failure;
                    }
                }
                attachPair(resource.getPhysicalId(), region);
            });
        } catch (RuntimeException failure) {
            if (attempted.get() != null) {
                ReplacementCleanup.note(resource, attempted.get(), DETACH_OWED_NOTE,
                        detachFailed.get() ? DETACH_OWED : DETACH_DONE);
            }
            throw failure;
        }
        return true;
    }

    /**
     * Provision already detached the displaced pair before it attached the new one, so the commit
     * deletes nothing for it: detaching it again could take the pair from a resource that attached it
     * since. A pair a failed rollback could not detach is noted as owed, and is detached here.
     */
    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return ReplacementCleanup.complete(resource, (resourceType, physicalId, region) -> {
            if (!DETACH_OWED.equals(ReplacementCleanup.noted(resource, physicalId, DETACH_OWED_NOTE))) {
                LOG.debugv("VPC gateway attachment {0} was detached when its replacement was attached", physicalId);
                return;
            }
            detachOwedPair(physicalId, region);
        });
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        detachAttachment(physicalId, region);
    }

    /** Best-effort restore of the pair encoded in a physical id after a failed update. */
    private void reattachAttachment(String physicalId, String region) {
        try {
            attachPair(physicalId, region);
        } catch (Exception e) {
            LOG.warnv(e, "Could not restore VPC gateway attachment {0} after a failed update", physicalId);
        }
    }

    /** Attaches the pair encoded in a physical id, ignoring ids this provisioner did not write. */
    private void attachPair(String physicalId, String region) {
        String[] parts = physicalId == null ? new String[0] : physicalId.split("\\|", 3);
        if (parts.length != 3 || !IGW_KIND.equals(parts[0])) {
            return;
        }
        ec2Service.attachInternetGateway(region, parts[2], parts[1]);
    }

    /** Whether the physical id names a pair this provisioner attached. */
    private static boolean isPair(String physicalId) {
        if (physicalId == null || physicalId.isBlank()) {
            return false;
        }
        String[] parts = physicalId.split("\\|", 3);
        return parts.length == 3 && IGW_KIND.equals(parts[0]);
    }

    /**
     * Detaches a pair a failed rollback may have left attached. Only an answer that the pair is not attached,
     * or that its gateway or VPC is gone, counts as done: any other failure leaves the pair owed for the retry.
     */
    private void detachOwedPair(String physicalId, String region) {
        if (!isPair(physicalId)) {
            return;
        }
        String[] parts = physicalId.split("\\|", 3);
        CfnDeletes.safeDelete("VPC gateway attachment", physicalId,
                () -> ec2Service.detachInternetGateway(region, parts[2], parts[1]),
                "Gateway.NotAttached", "InvalidInternetGatewayID.NotFound", "InvalidVpcID.NotFound");
    }

    /** Detaches the pair encoded in a physical id, ignoring ids this provisioner did not write. */
    private void detachAttachment(String physicalId, String region) {
        if (!isPair(physicalId)) {
            return;
        }
        String[] parts = physicalId.split("\\|", 3);
        try {
            ec2Service.detachInternetGateway(region, parts[2], parts[1]);
        } catch (Exception e) {
            LOG.debugv("Could not detach VPC gateway attachment {0}: {1}", physicalId, e.getMessage());
        }
    }
}
