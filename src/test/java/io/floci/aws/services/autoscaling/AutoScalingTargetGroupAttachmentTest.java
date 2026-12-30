package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.elb.ElbClassicService;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.TargetDescription;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.GROUP;
import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.IN_SERVICE;
import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.REGION;
import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.STANDBY;
import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.ordinaryGroup;
import static io.floci.aws.services.autoscaling.TargetMatchers.exactlyTargets;
import static io.floci.aws.services.autoscaling.TargetMatchers.onlyTarget;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

/**
 * Attaching a target group to a group registers the group's in-service instances with it, and detaching one
 * deregisters the group's instances from it, as AWS does, for an ordinary group as for an EKS group
 * ({@link AutoScalingEksManagedGroupTest}): as target groups and as {@code elbv2} traffic sources.
 */
class AutoScalingTargetGroupAttachmentTest {

    private final ElbV2Service targets = mock(ElbV2Service.class);
    private final ElbClassicService classic = mock(ElbClassicService.class);
    private final AutoScalingService service = AutoScalingGroupFixtures.service(targets, classic);
    private final AutoScalingGroup group = ordinaryGroup(service);

    AutoScalingTargetGroupAttachmentTest() {
        group.setTargetGroupARNs(new ArrayList<>(List.of("tg-attached")));
    }

    @Test
    void attachingATargetGroupRegistersTheGroupsInServiceInstancesWithIt() {
        service.attachLoadBalancerTargetGroups(REGION, GROUP, List.of("tg-attached", "tg-new"));

        // Only the target group the attach added, and only the instance in service: one in standby is not.
        verify(targets).registerTargets(eq(REGION), eq("tg-new"), onlyTarget(IN_SERVICE));
        verifyNoMoreInteractions(targets);
        assertEquals(List.of("tg-attached", "tg-new"), group.getTargetGroupARNs());
    }

    /**
     * Each target group gets targets of its own: ELBv2 fills a target's missing port in with its group's port, so
     * targets shared between two groups would join the second with the first group's port.
     */
    @Test
    void eachTargetGroupAttachedAtOnceRegistersTargetsOfItsOwn() {
        List<Integer> portsGiven = new ArrayList<>();
        doAnswer(call -> {
            List<TargetDescription> given = call.getArgument(2);
            given.forEach(target -> portsGiven.add(target.getPort()));
            given.forEach(target -> target.setPort("tg-http".equals(call.getArgument(1)) ? 80 : 8080));
            return null;
        }).when(targets).registerTargets(eq(REGION), anyString(), anyList());

        service.attachLoadBalancerTargetGroups(REGION, GROUP, List.of("tg-http", "tg-admin"));

        Integer noPort = null;
        assertEquals(Arrays.asList(noPort, noPort), portsGiven);
    }

    /** A group deleted with its instances takes them out of its target groups before it terminates them. */
    @Test
    void aForceDeleteDeregistersTheInstancesBeforeTerminatingThem() {
        service.deleteAutoScalingGroup(REGION, GROUP, true);

        InOrder order = inOrder(targets, service.ec2Service);
        order.verify(targets).deregisterTargets(eq(REGION), eq("tg-attached"), exactlyTargets(IN_SERVICE, STANDBY));
        order.verify(service.ec2Service).terminateInstances(REGION, List.of(IN_SERVICE, STANDBY));
    }

    /** EC2 no longer has one member, which stays out; so the others are ended one by one until one is refused. */
    @Test
    void rejectedTerminationRestoresTheTrafficOfTheMembersThatStay() {
        group.setLoadBalancerNames(List.of("classic"));
        group.getInstances().clear();
        List<String> ids = List.of("i-ended", "i-gone", "i-refused", "i-next");
        ids.forEach(id -> group.getInstances().add(AutoScalingGroupFixtures.member(id, "InService")));
        group.getInstances().add(AutoScalingGroupFixtures.member(STANDBY, "Standby"));
        List<String> all = List.of("i-ended", "i-gone", "i-refused", "i-next", STANDBY);
        AwsException missing = new AwsException("InvalidInstanceID.NotFound", "Already removed", 400);
        doThrow(missing).when(service.ec2Service).terminateInstances(REGION, all);
        doThrow(missing).when(service.ec2Service).terminateInstances(REGION, List.of("i-gone"));
        AwsException failure = new AwsException("InternalError", "Termination failed", 500);
        doThrow(failure).when(service.ec2Service).terminateInstances(REGION, List.of("i-refused"));

        assertSame(failure, assertThrows(AwsException.class, () -> service.deleteAutoScalingGroup(REGION, GROUP, true)));

        verify(targets).deregisterTargets(eq(REGION), eq("tg-attached"), exactlyTargets(all.toArray(String[]::new)));
        verify(classic).deregisterInstances(REGION, "classic", all);
        verify(service.ec2Service).terminateInstances(REGION, List.of("i-ended"));
        verify(targets).registerTargets(eq(REGION), eq("tg-attached"), exactlyTargets("i-refused", "i-next"));
        verify(classic).registerInstances(REGION, "classic", List.of("i-refused", "i-next"));
        verifyNoMoreInteractions(targets, classic);
    }

    @Test
    void aTargetGroupThatRefusesTheMembersOfADeletedGroupGetsThemBack() {
        AwsException refusal = new AwsException("Throttling", "Rate exceeded", 400);
        doThrow(refusal).when(targets).deregisterTargets(eq(REGION), eq("tg-attached"), anyList());

        assertSame(refusal, assertThrows(AwsException.class, () -> service.deleteAutoScalingGroup(REGION, GROUP, true)));

        verify(targets).registerTargets(eq(REGION), eq("tg-attached"), onlyTarget(IN_SERVICE));
        verifyNoInteractions(service.ec2Service);
    }

    @Test
    void detachingATargetGroupDeregistersTheGroupsInstancesFromIt() {
        group.getTargetGroupARNs().add("tg-kept");

        service.detachLoadBalancerTargetGroups(REGION, GROUP, List.of("tg-attached"));

        // In one call: the group's instances are its own, so none stays in the target group for another group.
        verify(targets).deregisterTargets(eq(REGION), eq("tg-attached"), exactlyTargets(IN_SERVICE, STANDBY));
        verifyNoMoreInteractions(targets);
        assertEquals(List.of("tg-kept"), group.getTargetGroupARNs());
    }

    @Test
    void anElbV2TrafficSourceRegistersAndDeregistersTheInstancesAsATargetGroupDoes() {
        service.attachTrafficSources(REGION, GROUP, List.of(
                new AutoScalingService.TrafficSourceIdentifier("tg-source", "elbv2")));
        verify(targets).registerTargets(eq(REGION), eq("tg-source"), onlyTarget(IN_SERVICE));

        service.detachTrafficSources(REGION, GROUP, List.of(
                new AutoScalingService.TrafficSourceIdentifier("tg-source", "elbv2")));

        verify(targets).deregisterTargets(eq(REGION), eq("tg-source"), exactlyTargets(IN_SERVICE, STANDBY));
        verifyNoMoreInteractions(targets);
        assertEquals(Map.of(), group.getTrafficSourceTypeByIdentifier());
    }

    @Test
    void aDetachElbV2RefusesLeavesTheTargetGroupAttachedSoTheDetachCanBeSentAgain() {
        AwsException refusal = new AwsException("Throttling", "Rate exceeded", 400);
        doThrow(refusal).doNothing().when(targets).deregisterTargets(eq(REGION), eq("tg-attached"), anyList());

        assertSame(refusal, assertThrows(AwsException.class,
                () -> service.detachLoadBalancerTargetGroups(REGION, GROUP, List.of("tg-attached"))));
        assertEquals(List.of("tg-attached"), group.getTargetGroupARNs());

        service.detachLoadBalancerTargetGroups(REGION, GROUP, List.of("tg-attached"));

        verify(targets, times(2)).deregisterTargets(eq(REGION), eq("tg-attached"),
                exactlyTargets(IN_SERVICE, STANDBY));
        assertEquals(List.of(), group.getTargetGroupARNs());
    }

    @Test
    void aTargetGroupDeletedBeforeItsDetachIsDetached() {
        doThrow(new AwsException("TargetGroupNotFound", "One or more target groups not found", 400))
                .when(targets).deregisterTargets(eq(REGION), eq("tg-attached"), anyList());

        service.detachLoadBalancerTargetGroups(REGION, GROUP, List.of("tg-attached"));

        assertEquals(List.of(), group.getTargetGroupARNs());
    }
}
