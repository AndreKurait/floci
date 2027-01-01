package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.command.StopContainerCmd;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.model.Container;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.net.VpcRoutingManager.StoppedHelper;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.LogRecord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SecurityGroupFirewallRemoteWriterTest extends SecurityGroupFirewallPeerFixture {
    private DockerClient client;

    @Override DockerClient docker() {
        client = super.docker();
        return client;
    }

    @Test
    void lateRemoteCompletionCannotRaceQuarantineOrPermitReuseAfterFailedStop() throws Exception {
        SecurityGroupFirewallManager manager = ready();
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicReference<ResultCallback.Adapter<?>> remoteCallback = timedOut(running);
        StopContainerCmd stop = mock(StopContainerCmd.class, RETURNS_SELF);
        when(stop.exec()).thenThrow(new IllegalStateException("stop unavailable"));
        when(client.stopContainerCmd(helper(0))).thenReturn(stop);
        IllegalStateException failure = assertThrows(IllegalStateException.class, manager::reconcileAll);
        assertTrue(failure.getMessage().contains("Could not retire security-group namespace"));
        assertEquals(1, installs.size(), "no quarantine nft may race the unresolved writer");
        assertFalse(stoppedHelpers.contains(helper(0)));
        running.set(false);
        remoteCallback.get().onComplete();
        assertThrows(IllegalStateException.class, manager::reconcileAll);
        assertEquals(1, installs.size(), "a late completion must not clear the refusal fence");
        assertTrue(client.inspectContainerCmd(helper(0)).exec().getState().getRunning());
    }

    @Test
    void terminalSuccessfulExecResolvesLostCompletionWithoutStoppingHelper() throws Exception {
        SecurityGroupFirewallManager manager = ready();
        timedOut(new AtomicBoolean(false));
        manager.reconcileAll();
        assertEquals(1, installs.size());
        assertTrue(stoppedHelpers.isEmpty());
        assertFinal(1);
    }

    // Catches: a policy that is sent although no command can carry it, which Linux would refuse without saying why.
    @Test
    void aPolicyLargerThanACommandIsRefusedBeforeItIsSent() {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroupNftCompiler.Endpoint small = endpoint(0);
        IpPermission permission = new IpPermission();
        permission.setIpProtocol("tcp");
        permission.setFromPort(8080);
        permission.setToPort(8080);
        // Without an order, which would make them small once they are packed.
        permission.setIpRanges(new Random(1).ints(0, 1 << 24).distinct().limit(300_000)
                .mapToObj(i -> new IpRange("10." + (i >> 16) + "." + (i >> 8 & 255) + "." + (i & 255) + "/32")).toList());
        SecurityGroup group = new SecurityGroup();
        group.setGroupId("sg-a");
        group.setIpPermissions(List.of(permission));
        SecurityGroupNftCompiler.Endpoint large = new SecurityGroupNftCompiler.Endpoint(small.accountId(),
                small.region(), small.vpcId(), small.eniId(), small.logicalAddress(), small.transportAddress(),
                small.groupIds(), List.of(group));

        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> manager.register(large, helper(0), Map.of()));

        assertTrue(refused.getMessage().startsWith("The security-group policy is too large to install"),
                refused.getMessage());
        assertTrue(installs.stream().noneMatch(install -> install[1].contains("8080")));
    }

    @Test
    void runningExecRetiresHelperWithoutIssuingAnotherPolicy() throws Exception {
        SecurityGroupFirewallManager manager = ready();
        timedOut(new AtomicBoolean(true));
        List<StoppedHelper> told = new ArrayList<>();
        manager.onHelperStop(told::add);
        List<LogRecord> records = LogCapture.captureFromThisThread(SecurityGroupFirewallManager.class,
                () -> assertThrows(IllegalStateException.class, manager::reconcileAll));
        assertTrue(stoppedHelpers.contains(helper(0)));
        assertEquals(1, installs.size());
        assertEquals(List.of(helper(0) + " of " + endpoint(0).eniId()),
                told.stream().map(stop -> stop.helper() + " of " + stop.interfaceId()).toList());
        assertTrue(LogCapture.warnings(records).stream().noneMatch(line -> line.startsWith("Stopped network helper")),
                "its owner makes another one and says so");
    }

    /** Catches: a helper that leaves is made again, as its owner is told of a stop that it has asked for. */
    @Test
    void nobodyIsToldOfAHelperThatIsStoppedWhenItsInterfaceLeaves() throws Exception {
        SecurityGroupFirewallManager manager = ready();
        timedOut(new AtomicBoolean(true));
        List<StoppedHelper> told = new ArrayList<>();
        manager.onHelperStop(told::add);
        manager.unregister(endpoint(0).eniId());
        assertEquals(List.of(), told);
    }

    @Test
    void execStartTransportFailureAlsoFencesRemoteWriter() throws Exception {
        SecurityGroupFirewallManager manager = ready();
        timedOut(new AtomicBoolean(true));
        ExecStartCmd start = mock(ExecStartCmd.class);
        when(start.exec(any())).thenThrow(new IllegalStateException("lost exec-start response"));
        when(client.execStartCmd("exec-" + helper(0))).thenReturn(start);
        // No other command starts in it either, so it alone is stopped and retired, and the pass can end.
        List<LogRecord> records = LogCapture.captureFromThisThread(SecurityGroupFirewallManager.class,
                manager::reconcileAll);
        assertTrue(stoppedHelpers.contains(helper(0)));
        assertEquals(1, installs.size());
        List<String> warnings = LogCapture.warnings(records);
        assertEquals(1, warnings.size(), warnings::toString);
        assertTrue(warnings.getFirst().startsWith("Stopped network helper " + helper(0) + " of network interface "
                + endpoint(0).eniId() + ", which did not take its rules: "), warnings.getFirst());
        assertTrue(warnings.getFirst().endsWith(". What shares its network has none until it is stopped and started"
                + " again, or another one takes its place"), warnings.getFirst());
    }

    @Test
    void aHelperInWhichNoCommandStartsIsNotRegistered() throws Exception {
        SecurityGroupFirewallManager manager = manager();
        SecurityGroupNftCompiler.Endpoint endpoint = endpoint(0);
        timedOut(new AtomicBoolean(true));
        ExecStartCmd start = mock(ExecStartCmd.class);
        when(start.exec(any())).thenThrow(new IllegalStateException("lost exec-start response"));
        when(client.execStartCmd("exec-" + helper(0))).thenReturn(start);
        assertThrows(IllegalStateException.class, () -> manager.register(endpoint, helper(0), Map.of()));
        assertTrue(stoppedHelpers.contains(helper(0)));
        assertTrue(manager.vpcForClient("172.18.0.2").isEmpty());
    }

    @Test
    void failedExecInspectionCannotBeTreatedAsCompleted() throws Exception {
        SecurityGroupFirewallManager manager = ready();
        timedOut(new AtomicBoolean(false));
        when(client.inspectExecCmd("exec-" + helper(0)).exec()).thenThrow(new IllegalStateException("inspect unavailable"));
        assertThrows(IllegalStateException.class, manager::reconcileAll);
        assertTrue(stoppedHelpers.contains(helper(0)));
        assertEquals(1, installs.size());
    }

    @Test
    void alreadyStoppedExactHelperDoesNotNeedAnotherStop() throws Exception {
        SecurityGroupFirewallManager manager = ready();
        timedOut(new AtomicBoolean(true));
        InspectExecResponse result = client.inspectExecCmd("exec-" + helper(0)).exec();
        when(result.isRunning()).thenAnswer(invocation -> {
            stoppedHelpers.add(helper(0));
            return true;
        });
        ExecCreateCmd ordinary = client.execCreateCmd(helper(0));
        when(client.execCreateCmd(helper(0))).thenAnswer(invocation -> {
            if (stoppedHelpers.contains(helper(0))) {
                throw new ConflictException("container " + helper(0) + " is not running");
            }
            return ordinary;
        });
        manager.reconcileAll();
        verify(client, never()).stopContainerCmd(helper(0));
        assertEquals(1, installs.size());
    }

    @Test
    void successfulStopResponseWithoutStoppedStateStillFails() throws Exception {
        SecurityGroupFirewallManager manager = ready();
        timedOut(new AtomicBoolean(true));
        StopContainerCmd stop = mock(StopContainerCmd.class, RETURNS_SELF);
        when(client.stopContainerCmd(helper(0))).thenReturn(stop);
        IllegalStateException failure = assertThrows(IllegalStateException.class, manager::reconcileAll);
        assertTrue(failure.getMessage().contains("Could not retire security-group namespace"));
        assertFalse(stoppedHelpers.contains(helper(0)));
        assertEquals(1, installs.size());
    }

    @Test
    void workloadStopFailureCannotSkipExactHelperRetirement() throws Exception {
        SecurityGroupFirewallManager manager = ready();
        timedOut(new AtomicBoolean(true));
        Container workload = mock(Container.class);
        when(workload.getId()).thenReturn("workload");
        when(client.listContainersCmd().exec()).thenReturn(List.of(workload));
        InspectContainerResponse inspected = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(inspected.getId()).thenReturn("workload");
        when(inspected.getHostConfig().getNetworkMode()).thenReturn("container:" + helper(0));
        when(inspected.getState().getRunning()).thenReturn(true);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenReturn(inspected);
        when(client.inspectContainerCmd("workload")).thenReturn(inspect);
        StopContainerCmd stop = mock(StopContainerCmd.class, RETURNS_SELF);
        when(stop.exec()).thenThrow(new IllegalStateException("workload stop unavailable"));
        when(client.stopContainerCmd("workload")).thenReturn(stop);
        IllegalStateException failure = assertThrows(IllegalStateException.class, manager::reconcileAll);
        assertTrue(failure.getMessage().contains("Could not retire security-group namespace"));
        assertTrue(stoppedHelpers.contains(helper(0)));
        assertEquals(1, installs.size());
    }

    @Test
    void failedUnregisterQuarantineRetainsObserverCleanupRequest() throws Exception {
        SecurityGroupFirewallManager manager = ready();
        timedOut(new AtomicBoolean(true));
        StopContainerCmd stop = mock(StopContainerCmd.class, RETURNS_SELF);
        when(stop.exec()).thenThrow(new IllegalStateException("stop unavailable"));
        when(client.stopContainerCmd(helper(0))).thenReturn(stop);
        assertThrows(IllegalStateException.class, () -> manager.unregister("eni-0"));
        verify(lifecycle, never()).removeIfExistsStrict(helper(0));
        manager.retireDnsOrigins();
        verify(lifecycle).removeIfExistsStrict(helper(0));
        assertEquals(1, installs.size());
    }

    private SecurityGroupFirewallManager ready() {
        SecurityGroupFirewallManager manager = manager();
        manager.register(endpoint(0), helper(0), Map.of());
        installs.clear();
        return manager;
    }

    private AtomicReference<ResultCallback.Adapter<?>> timedOut(AtomicBoolean running) throws Exception {
        AtomicReference<ResultCallback.Adapter<?>> callback = new AtomicReference<>();
        ExecStartCmd start = mock(ExecStartCmd.class);
        ResultCallback.Adapter<?> awaiter = mock(ResultCallback.Adapter.class);
        when(awaiter.awaitCompletion(anyLong(), any(TimeUnit.class))).thenReturn(false);
        when(start.exec(any())).thenAnswer(invocation -> {
            callback.set(invocation.getArgument(0));
            return awaiter;
        });
        when(client.execStartCmd("exec-" + helper(0))).thenReturn(start);
        InspectExecResponse result = mock(InspectExecResponse.class);
        when(result.getId()).thenReturn("exec-" + helper(0));
        when(result.getContainerID()).thenReturn(helper(0));
        when(result.isRunning()).thenAnswer(invocation -> running.get());
        when(result.getExitCodeLong()).thenReturn(0L);
        when(client.inspectExecCmd("exec-" + helper(0)).exec()).thenReturn(result);
        return callback;
    }
}
