package io.floci.aws.services.ssm;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.opentest4j.MultipleFailuresError;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.TerminateInstancesRequest;
import software.amazon.awssdk.services.iam.IamClient;

import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SsmSessionFixtureCleanupTest {
    private static final Set<String> IDENTITY_REMOVALS = Set.of(
            "removeRoleFromInstanceProfile", "deleteInstanceProfile", "detachRolePolicy", "deleteRole");

    @Test
    void identityCreatedBeforeAnyInstanceCanBeRemoved() throws Exception {
        SsmSessionFixture fixture = fixture(mock(Ec2Service.class));

        fixture.close();

        assertEquals(IDENTITY_REMOVALS, Set.copyOf(identityRemovals(fixture.iam)));
        assertFalse(mockingDetails(fixture.ec2).getInvocations().stream()
                .anyMatch(call -> call.getMethod().getName().equals("terminateInstances")));
        verifyNoInteractions(fixture.docker);
    }

    @Test
    void partialLaunchWithoutContainerTerminatesBeforeIdentityRemoval() throws Exception {
        Instance owned = pendingInstance();
        Ec2Service instances = mock(Ec2Service.class);
        when(instances.getInstance("us-east-1", owned.getInstanceId())).thenReturn(Optional.of(owned));
        SsmSessionFixture fixture = fixture(instances);
        fixture.instance = owned.getInstanceId();
        fixture.iam = mock(IamClient.class, call -> {
            if (IDENTITY_REMOVALS.contains(call.getMethod().getName())) {
                assertEquals("terminated", owned.getState().getName(),
                        "The guest must be terminated before its credentials are removed");
            }
            return null;
        });
        when(fixture.ec2.terminateInstances(ArgumentMatchers
                .<Consumer<TerminateInstancesRequest.Builder>>any())).thenAnswer(call -> {
                    TerminateInstancesRequest.Builder request = TerminateInstancesRequest.builder();
                    Consumer<TerminateInstancesRequest.Builder> configure = call.getArgument(0);
                    configure.accept(request);
                    assertEquals(List.of(owned.getInstanceId()), request.build().instanceIds());
                    owned.setState(InstanceState.terminated());
                    return null;
                });

        fixture.close();

        assertTrue(fixture.guestTerminationConfirmed);
        assertEquals(IDENTITY_REMOVALS, Set.copyOf(identityRemovals(fixture.iam)));
        verifyNoInteractions(fixture.docker);
    }

    @Test
    void failedTerminationRetainsIdentityAndReportsTheOriginalFailure() {
        Instance owned = pendingInstance();
        Ec2Service instances = mock(Ec2Service.class);
        when(instances.getInstance("us-east-1", owned.getInstanceId())).thenReturn(Optional.of(owned));
        SsmSessionFixture fixture = fixture(instances);
        fixture.instance = owned.getInstanceId();
        IllegalStateException primary = new IllegalStateException("owned termination failed");
        when(fixture.ec2.terminateInstances(ArgumentMatchers
                .<Consumer<TerminateInstancesRequest.Builder>>any())).thenThrow(primary);

        MultipleFailuresError failure = assertThrows(MultipleFailuresError.class, fixture::close);

        assertTrue(failure.getFailures().contains(primary));
        assertFalse(fixture.guestTerminationConfirmed);
        assertTrue(identityRemovals(fixture.iam).isEmpty());
        verifyNoInteractions(fixture.docker);
    }

    private static SsmSessionFixture fixture(Ec2Service instances) {
        SsmSessionFixture fixture = new SsmSessionFixture(mock(DockerClient.class),
                mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class), instances,
                URI.create("http://127.0.0.1:1"), 0);
        fixture.ec2 = mock(Ec2Client.class);
        fixture.iam = mock(IamClient.class);
        fixture.profileCreated = true;
        fixture.roleCreated = true;
        return fixture;
    }

    private static Instance pendingInstance() {
        Instance owned = new Instance();
        owned.setInstanceId("i-partial-launch");
        owned.setState(InstanceState.pending());
        return owned;
    }

    private static List<String> identityRemovals(IamClient iam) {
        return mockingDetails(iam).getInvocations().stream()
                .map(call -> call.getMethod().getName())
                .filter(IDENTITY_REMOVALS::contains)
                .toList();
    }
}
