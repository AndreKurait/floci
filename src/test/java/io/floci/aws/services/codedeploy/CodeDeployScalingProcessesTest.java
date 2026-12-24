package io.floci.aws.services.codedeploy;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.autoscaling.AutoScalingService;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.codedeploy.model.DeploymentGroup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The processes that a deployment suspends in the Auto Scaling groups of its deployment group. */
class CodeDeployScalingProcessesTest {

    private static final String REGION = "us-east-1";
    private static final List<String> PROCESSES = List.of("Terminate", "AZRebalance");

    private final AutoScalingService scaling = mock(AutoScalingService.class);
    private final CodeDeployLaunchHooks hooks = new CodeDeployLaunchHooks(scaling, CodeDeployTestRoles.allowAll(),
            new RegionResolver(REGION, "000000000000"));

    @Test
    void eachGroupIsSuspendedBeforeTheDeploymentAndResumedAfterIt() {
        scalingGroupsExist();

        Runnable resumption = hooks.suspendProcesses(REGION, group(PROCESSES, "first", "second"));

        verify(scaling).suspendProcesses(REGION, "first", PROCESSES);
        verify(scaling).suspendProcesses(REGION, "second", PROCESSES);
        verify(scaling, never()).resumeProcesses(any(), any(), any());
        resumption.run();
        verify(scaling).resumeProcesses(REGION, "first", PROCESSES);
        verify(scaling).resumeProcesses(REGION, "second", PROCESSES);
    }

    @Test
    void aGroupThatCannotBeSuspendedResumesTheOneBeforeIt() {
        scalingGroupsExist();
        RuntimeException refused = new IllegalStateException("refused");
        doNothing().doThrow(refused).when(scaling).suspendProcesses(any(), any(), any());

        assertSame(refused, assertThrows(IllegalStateException.class,
                () -> hooks.suspendProcesses(REGION, group(PROCESSES, "first", "second"))));

        ArgumentCaptor<String> suspended = ArgumentCaptor.forClass(String.class);
        verify(scaling, times(2)).suspendProcesses(eq(REGION), suspended.capture(), eq(PROCESSES));
        verify(scaling).resumeProcesses(REGION, suspended.getAllValues().getFirst(), PROCESSES);
        verify(scaling, never()).resumeProcesses(REGION, suspended.getAllValues().getLast(), PROCESSES);
    }

    // Catches: an empty list, with which Auto Scaling suspends every process.
    @Test
    void aGroupThatNamesNoProcessSuspendsNone() {
        hooks.suspendProcesses(REGION, group(List.of(), "first")).run();
        DeploymentGroup without = group(List.of(), "first");
        without.setEc2DeploymentOptions(null);
        hooks.suspendProcesses(REGION, without).run();

        verifyNoInteractions(scaling);
    }

    @Test
    void theFourProcessesAreTakenAndAnEmptyListAlsoWithoutAnAutoScalingGroup() {
        CodeDeployLaunchHooks.requireSuspendable(
                group(List.of("Terminate", "AZRebalance", "InstanceRefresh", "ScheduledActions"), "first"));
        CodeDeployLaunchHooks.requireSuspendable(group(List.of()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Launch", "terminate"})
    void anotherProcessIsRefused(String process) {
        assertRefused(group(List.of("Terminate", process), "first"));
    }

    @Test
    void processesAreRefusedForAGroupWhoseDeploymentsUpdateNoAutoScalingGroupInPlace() {
        assertRefused(group(PROCESSES));
        DeploymentGroup blueGreen = group(PROCESSES, "first");
        blueGreen.setDeploymentStyle(Map.of("deploymentType", "BLUE_GREEN"));
        assertRefused(blueGreen);
    }

    private static void assertRefused(DeploymentGroup group) {
        assertEquals("InvalidAutoScalingGroupProcessToSuspendException", assertThrows(AwsException.class,
                () -> CodeDeployLaunchHooks.requireSuspendable(group)).getErrorCode());
    }

    private void scalingGroupsExist() {
        when(scaling.describeAutoScalingGroups(eq(REGION), any())).thenAnswer(call -> {
            AutoScalingGroup group = new AutoScalingGroup();
            group.setAutoScalingGroupName(call.<List<String>>getArgument(1).getFirst());
            return List.of(group);
        });
    }

    private static DeploymentGroup group(List<String> processes, String... scalingGroups) {
        DeploymentGroup group = new DeploymentGroup();
        group.setApplicationName("app");
        group.setDeploymentGroupName("group");
        group.setAutoScalingGroups(Stream.of(scalingGroups).map(name -> Map.<String, Object>of("name", name)).toList());
        group.setEc2DeploymentOptions(Map.of("autoScalingGroupProcessesToSuspend", processes));
        return group;
    }
}
