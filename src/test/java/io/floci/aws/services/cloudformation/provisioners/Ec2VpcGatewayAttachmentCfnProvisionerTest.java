package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.Ec2VpnGatewayService;
import io.floci.aws.services.ec2.model.VpnGateway;
import io.floci.aws.testing.InlineMocks;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * What the internet-gateway happy path does not reach: a missing VpcId, the VPN form, an update that
 * would orphan the previous pair, and a physical id whose gateway id looks like an internet gateway
 * but was never declared as one.
 */
class Ec2VpcGatewayAttachmentCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String OLD_PAIR = "igw|vpc-old|igw-old";

    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final Ec2VpnGatewayService vpnGateways = mock(Ec2VpnGatewayService.class);
    private final Ec2VpcGatewayAttachmentCfnProvisioner provisioner =
            new Ec2VpcGatewayAttachmentCfnProvisioner(ec2, vpnGateways);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @Test
    void internetGatewayAttachmentRecordsAKindTaggedPhysicalId() {
        StackResource r = resource();

        provisioner.provision(r, props("vpc-1", "igw-1", null), ctx());

        verify(ec2).attachInternetGateway(REGION, "igw-1", "vpc-1");
        assertEquals("igw|vpc-1|igw-1", r.getPhysicalId());
    }

    @Test
    void missingVpcIdIsRejectedInsteadOfAttachingNull() {
        AwsException e = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), props(null, "igw-1", null), ctx()));

        assertEquals("ValidationError", e.getErrorCode());
        verifyNoInteractions(ec2);
    }

    @Test
    void exactlyOneGatewayIsRequired() {
        assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), props("vpc-1", null, null), ctx()));
        assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), props("vpc-1", "igw-1", "vgw-1"), ctx()));
        verifyNoInteractions(ec2);
    }

    @Test
    void aVpnGatewayIsAttachedMovedAndDetached() {
        StackResource r = resource();

        provisioner.provision(r, props("vpc-1", null, "vgw-1"), ctx());

        verify(vpnGateways).attach(REGION, "vgw-1", "vpc-1");
        assertEquals("vgw|vpc-1|vgw-1", r.getPhysicalId());
        provisioner.provision(r, props("vpc-1", "igw-1", null), ctx());

        verify(vpnGateways).detach(REGION, "vgw-1", "vpc-1");
        verify(ec2).attachInternetGateway(REGION, "igw-1", "vpc-1");
        provisioner.delete("AWS::EC2::VPCGatewayAttachment", "vgw|vpc-2|vgw-2", REGION);

        verify(vpnGateways).detach(REGION, "vgw-2", "vpc-2");
    }

    @Test
    void aVpnGatewayThatIsAttachedToTheVpcAlreadyIsNotTheStacks() {
        // Catches: AttachVpnGateway answering a repeated attach as done, and the stack's delete then detaching
        // a gateway that something else attached.
        when(vpnGateways.describe(REGION, List.of("vgw-1"))).thenReturn(List.of(
                new VpnGateway("vgw-1", VpnGateway.AVAILABLE, 64512, null, "vpc-1")));
        StackResource r = resource();

        AwsException e = assertThrows(AwsException.class,
                () -> provisioner.provision(r, props("vpc-1", null, "vgw-1"), ctx()));

        assertEquals("AlreadyExists", e.getErrorCode());
        assertNull(r.getPhysicalId());
        verify(vpnGateways, never()).attach(any(), any(), any());
    }

    @Test
    void anInternetGatewayIdDeclaredAsAVpnGatewayNeverReachesDetach() {
        // The template is malformed, but the danger is the delete path treating
        // the value as an internet gateway and detaching one this stack never attached.
        AwsException unknown = new AwsException("InvalidVpnGatewayID.NotFound", "no such gateway", 400);
        when(vpnGateways.describe(REGION, List.of("igw-existing"))).thenThrow(unknown);
        doThrow(unknown).when(vpnGateways).detach(REGION, "igw-existing", "vpc-1");
        assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), props("vpc-1", null, "igw-existing"), ctx()));

        provisioner.delete("AWS::EC2::VPCGatewayAttachment", "vgw|vpc-1|igw-existing", REGION);
        provisioner.delete("AWS::EC2::VPCGatewayAttachment", "vpc-1|igw-existing", REGION);

        verifyNoInteractions(ec2);
    }

    @Test
    void updateDetachesTheOldPairBeforeAttachingTheNew() {
        StackResource r = resource();
        r.setPhysicalId("igw|vpc-old|igw-old");

        provisioner.provision(r, props("vpc-new", "igw-new", null), ctx());

        // Order matters: attach rejects a VPC that still has its old gateway.
        InOrder order = inOrder(ec2);
        order.verify(ec2).detachInternetGateway(REGION, "igw-old", "vpc-old");
        order.verify(ec2).attachInternetGateway(REGION, "igw-new", "vpc-new");
        assertEquals("igw|vpc-new|igw-new", r.getPhysicalId());
    }

    @Test
    void anUpdateThatMayNotDetachTheOldPairIsRefusedBeforeTouchingAnything() {
        // Catches: the old pair detached, and its replacement attached, for a caller without the right to detach it.
        CfnHandlerWork work = InlineMocks.inlineMock(CfnHandlerWork.class);
        doThrow(new AwsException("AccessDenied", "not allowed", 403)).when(work).requireDelete(any(), any());
        StackResource r = resource();
        r.setPhysicalId(OLD_PAIR);

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(r, props("vpc-new", "igw-new", null), asking(work, OLD_PAIR)));

        assertEquals("AccessDenied", refused.getErrorCode());
        verifyNoInteractions(ec2);
        assertEquals(OLD_PAIR, r.getPhysicalId());
    }

    @Test
    void anUpdateThatMayDetachTheOldPairAsksOnceThenMovesIt() {
        CfnHandlerWork work = InlineMocks.inlineMock(CfnHandlerWork.class);
        StackResource r = resource();
        r.setPhysicalId(OLD_PAIR);

        provisioner.provision(r, props("vpc-new", "igw-new", null), asking(work, OLD_PAIR));

        verify(work).requireDelete(any(), any());
        verify(ec2).detachInternetGateway(REGION, "igw-old", "vpc-old");
        assertEquals("igw|vpc-new|igw-new", r.getPhysicalId());
    }

    @Test
    void aFirstAttachAsksNothingAboutADetach() {
        CfnHandlerWork work = InlineMocks.inlineMock(CfnHandlerWork.class);
        StackResource r = resource();

        provisioner.provision(r, props("vpc-1", "igw-1", null), asking(work, null));

        verify(work, never()).requireDelete(any(), any());
        verify(ec2).attachInternetGateway(REGION, "igw-1", "vpc-1");
    }

    @Test
    void failedAttachRestoresTheOldPairAndRethrows() {
        StackResource r = resource();
        r.setPhysicalId("igw|vpc-old|igw-old");
        doThrow(new AwsException("InvalidParameterValue", "boom", 400))
                .when(ec2).attachInternetGateway(REGION, "igw-new", "vpc-new");

        assertThrows(AwsException.class,
                () -> provisioner.provision(r, props("vpc-new", "igw-new", null), ctx()));

        verify(ec2).attachInternetGateway(REGION, "igw-old", "vpc-old");
        assertEquals("igw|vpc-old|igw-old", r.getPhysicalId());
    }

    @Test
    void aCommittedMoveDetachesNothingWhenItsCleanupRuns() {
        // Catches: the cleanup after a move detaching the old pair a second time, which could take it from
        // a resource that attached it since.
        StackResource r = resource();
        r.setPhysicalId(OLD_PAIR);
        provisioner.provision(r, props("vpc-new", "igw-new", null),
                asking(InlineMocks.inlineMock(CfnHandlerWork.class), OLD_PAIR));
        clearInvocations(ec2);

        UpdateCleanupResult result = provisioner.completeUpdate(r);

        assertTrue(result.complete());
        verifyNoInteractions(ec2);
    }

    @Test
    void aPairTheFailedRollbackCouldNotDetachIsDetachedWhenTheUpdateIsCleanedUp() {
        // Catches: a replacement the rollback could not detach staying attached for good, because the cleanup
        // after the next update deleted nothing and dropped it from the list.
        StackResource r = movedToNewPair();
        failTheRollbackOfNewPair();
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));
        reset(ec2);

        UpdateCleanupResult result = provisioner.completeUpdate(r);

        verify(ec2).detachInternetGateway(REGION, "igw-new", "vpc-new");
        assertTrue(result.complete());
        assertEquals(OLD_PAIR, r.getPhysicalId());
    }

    @Test
    void aReplacementTheRollbackDetachedButCouldNotReplaceIsLeftAloneByTheCleanup() {
        // Catches: a replacement the rollback had already detached being noted as still attached, so the cleanup
        // after the next update detached it from whoever attached it since.
        StackResource r = movedToNewPair();
        failToAttachTheOldPair();
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));
        verify(ec2).detachInternetGateway(REGION, "igw-new", "vpc-new");
        assertNull(ReplacementCleanup.undeletedByRollback(r));
        reset(ec2);

        UpdateCleanupResult result = provisioner.completeUpdate(r);

        assertTrue(result.complete());
        verifyNoInteractions(ec2);
    }

    @Test
    void aRollbackThatCannotDetachTheReplacementDoesNotAttachThePriorPair() {
        // Catches: the prior pair attached before the replacement is detached, so a retry attaches it a second
        // time, and a replacement whose detach failed being treated as detached.
        StackResource r = movedToNewPair();
        failTheRollbackOfNewPair();
        clearInvocations(ec2);

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        verify(ec2, never()).attachInternetGateway(REGION, "igw-old", "vpc-old");
        assertNull(ReplacementCleanup.undeletedByRollback(r), "without the prior pair the rollback is not done");
        reset(ec2);
        UpdateCleanupResult result = provisioner.completeUpdate(r);
        verify(ec2).detachInternetGateway(REGION, "igw-new", "vpc-new");
        assertTrue(result.complete());
    }

    @Test
    void aRollbackRetryWhoseDetachGoesThroughButWhoseAttachFailsLeavesTheReplacementAlone() {
        // Catches: the note staying at "detach owed" through a retry that did detach, so the cleanup detached
        // a pair someone attached after that, and a retry detaching it a second time.
        StackResource r = movedToNewPair();
        failTheRollbackOfNewPair();
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));
        reset(ec2);
        failToAttachTheOldPair();
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));
        verify(ec2).detachInternetGateway(REGION, "igw-new", "vpc-new");
        reset(ec2);
        failToAttachTheOldPair();
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));
        verify(ec2, never()).detachInternetGateway(REGION, "igw-new", "vpc-new");

        UpdateCleanupResult result = provisioner.completeUpdate(r);

        assertTrue(result.complete());
        verify(ec2, never()).detachInternetGateway(REGION, "igw-new", "vpc-new");
    }

    @Test
    void aPairAttachedAgainByALaterMoveIsDetachedWhenThatMoveRollsBack() {
        // Catches: the note of an earlier rollback ("detached") outliving the move that attached the pair
        // again, so the next rollback left the pair attached and dropped it from the list.
        StackResource r = movedToNewPair();
        failToAttachTheOldPair();
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));
        assertEquals(OLD_PAIR, r.getPhysicalId());
        reset(ec2);
        provisioner.provision(r, props("vpc-new", "igw-new", null),
                asking(InlineMocks.inlineMock(CfnHandlerWork.class), OLD_PAIR));
        reset(ec2);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(ec2).detachInternetGateway(REGION, "igw-new", "vpc-new");
        verify(ec2).attachInternetGateway(REGION, "igw-old", "vpc-old");
        assertEquals(OLD_PAIR, r.getPhysicalId());
    }

    @Test
    void aLeftoverPairThatIsAlreadyDetachedIsDoneWithoutFailing() {
        StackResource r = movedToNewPair();
        failTheRollbackOfNewPair();
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));
        reset(ec2);
        doThrow(new AwsException("Gateway.NotAttached", "not attached", 400))
                .when(ec2).detachInternetGateway(REGION, "igw-new", "vpc-new");

        UpdateCleanupResult result = provisioner.completeUpdate(r);

        assertTrue(result.complete());
    }

    @Test
    void aLeftoverPairThatCannotBeDetachedStaysOwedForTheNextAttempt() {
        // Catches: a failed detach reported as done, so nothing tries again.
        StackResource r = movedToNewPair();
        failTheRollbackOfNewPair();
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));
        reset(ec2);
        doThrow(new AwsException("InternalFailure", "boom", 500))
                .when(ec2).detachInternetGateway(REGION, "igw-new", "vpc-new");

        UpdateCleanupResult result = provisioner.completeUpdate(r);

        assertFalse(result.complete());
        assertEquals(1, result.attempts());
        assertEquals("igw|vpc-new|igw-new", result.previousPhysicalId());
    }

    @Test
    void aRollbackRetryThatSucceedsLeavesNothingForTheCleanupToDetach() {
        StackResource r = movedToNewPair();
        failTheRollbackOfNewPair();
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));
        reset(ec2);

        assertTrue(provisioner.rollbackUpdate(r));
        verify(ec2).detachInternetGateway(REGION, "igw-new", "vpc-new");
        verify(ec2).attachInternetGateway(REGION, "igw-old", "vpc-old");
        clearInvocations(ec2);
        UpdateCleanupResult result = provisioner.completeUpdate(r);

        assertTrue(result.complete());
        verifyNoInteractions(ec2);
    }

    @Test
    void unchangedUpdateDoesNotReattach() {
        StackResource r = resource();
        r.setPhysicalId("igw|vpc-1|igw-1");

        provisioner.provision(r, props("vpc-1", "igw-1", null), ctx());

        assertEquals("igw|vpc-1|igw-1", r.getPhysicalId());
        verifyNoInteractions(ec2);
    }

    @Test
    void deleteDetachesTheRecordedPair() {
        provisioner.delete("AWS::EC2::VPCGatewayAttachment", "igw|vpc-1|igw-1", REGION);

        verify(ec2).detachInternetGateway(REGION, "igw-1", "vpc-1");
        verifyNoMoreInteractions(ec2);
    }

    /** A resource whose update moved it from the old pair to {@code igw|vpc-new|igw-new}. */
    private StackResource movedToNewPair() {
        StackResource r = resource();
        r.setPhysicalId(OLD_PAIR);
        provisioner.provision(r, props("vpc-new", "igw-new", null),
                asking(InlineMocks.inlineMock(CfnHandlerWork.class), OLD_PAIR));
        return r;
    }

    /** The new pair cannot be detached, so the old one cannot be attached again: the rollback fails. */
    private void failTheRollbackOfNewPair() {
        doThrow(new AwsException("InternalFailure", "boom", 500))
                .when(ec2).detachInternetGateway(REGION, "igw-new", "vpc-new");
        doThrow(new AwsException("InvalidParameterValue", "Network vpc-old already has an internet gateway", 400))
                .when(ec2).attachInternetGateway(REGION, "igw-old", "vpc-old");
    }

    /** The new pair detaches, but the old one cannot be attached again. */
    private void failToAttachTheOldPair() {
        doThrow(new AwsException("InvalidParameterValue", "Network vpc-old already has an internet gateway", 400))
                .when(ec2).attachInternetGateway(REGION, "igw-old", "vpc-old");
    }

    private ProvisionContext ctx() {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : JsonNodes.asText(node);
        });
        return new ProvisionContext(engine, REGION, "000000000000", "my-stack");
    }

    /** A context whose rights are decided by {@code work}, for an update from {@code prior} (a create when null). */
    private ProvisionContext asking(CfnHandlerWork work, String prior) {
        CloudFormationTemplateEngine engine = CloudFormationTemplateEngine.standalone("000000000000", REGION,
                "my-stack", mapper, null);
        return new ProvisionContext(engine, REGION, "000000000000", "my-stack", prior, event -> { },
                props("vpc-new", "igw-new", null), null, null, engine, null, null, null, work);
    }

    private StackResource resource() {
        StackResource r = new StackResource();
        r.setLogicalId("Attachment");
        r.setResourceType("AWS::EC2::VPCGatewayAttachment");
        r.setAttributes(new HashMap<>());
        return r;
    }

    private ObjectNode props(String vpcId, String igwId, String vgwId) {
        ObjectNode props = mapper.createObjectNode();
        if (vpcId != null) { props.put("VpcId", vpcId); }
        if (igwId != null) { props.put("InternetGatewayId", igwId); }
        if (vgwId != null) { props.put("VpnGatewayId", vgwId); }
        return props;
    }
}
