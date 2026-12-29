package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CommitCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.RemoveImageCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Answers.RETURNS_DEEP_STUBS;
import static org.mockito.Answers.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * CreateImage used to record only metadata: the new AMI carried a sourceImageId pointing at the
 * ancestor, so launching it started the *base* image and everything provisioned on the source
 * instance was silently discarded. A Packer build against Floci therefore reported success and
 * produced an empty artifact -- the AMI existed, was "available", and contained nothing.
 *
 * <p>These cover the capture itself. That the captured image is what actually gets launched is
 * covered end to end by a real Packer build; see the commit message.
 */
class Ec2CreateImageCaptureTest {

    private static final String CONTAINER_ID = "container-1";

    private static Ec2ContainerManager managerWith(DockerClient dockerClient) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.Ec2ServiceConfig ec2 = mock(EmulatorConfig.Ec2ServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.ec2()).thenReturn(ec2);
        when(ec2.nativePeerDependencies()).thenReturn("[]");
        return new Ec2ContainerManager(
                mock(ContainerBuilder.class),
                mock(ContainerLifecycleManager.class),
                mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class),
                mock(DockerHostResolver.class),
                dockerClient,
                mock(PortAllocator.class),
                config,
                mock(Ec2MetadataServer.class),
                mock(Ec2PortForwardManager.class),
                mock(RegionResolver.class),
                mock(ContainerNetworkReachability.class),
                mock(VpcNetworkManager.class),
                mock(ContainerReachableEndpoint.class));
    }

    private static Instance instance(String containerId) {
        Instance instance = new Instance();
        instance.setInstanceId("i-capture");
        instance.setDockerContainerId(containerId);
        return instance;
    }

    @Test
    void commitInstanceCommitsTheContainerToTheRequestedRepositoryAndTag() {
        DockerClient dockerClient = mock(DockerClient.class);
        CommitCmd commit = mock(CommitCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
        when(dockerClient.commitCmd(CONTAINER_ID)).thenReturn(commit);
        when(commit.exec()).thenReturn("sha256:abc123");

        Ec2ContainerManager manager = managerWith(dockerClient);

        String tag = manager.commitInstance(instance(CONTAINER_ID), "floci-ami/ami-123:latest");

        assertEquals("floci-ami/ami-123:latest", tag);
        // Repository and tag must be split, not passed as one string -- docker-java would
        // otherwise produce a repository literally named "floci-ami/ami-123:latest".
        verify(commit).withRepository("floci-ami/ami-123");
        verify(commit).withTag("latest");
    }

    /** Docker pauses the container for the commit, which the instance status check would take for a failure. */
    @Test
    void theStatusChecksKnowOfTheCaptureWhileDockerCommits() {
        DockerClient dockerClient = mock(DockerClient.class);
        CommitCmd commit = mock(CommitCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
        when(dockerClient.commitCmd(CONTAINER_ID)).thenReturn(commit);
        Ec2ContainerManager manager = managerWith(dockerClient);
        manager.statusChecks.captured(Set.of(), Set.of(CONTAINER_ID));
        List<Set<String>> known = new ArrayList<>();
        when(commit.exec()).thenAnswer(call -> {
            known.add(manager.statusChecks.captured(Set.of(CONTAINER_ID), Set.of()));
            return "sha256:abc123";
        });

        manager.commitInstance(instance(CONTAINER_ID), "floci-ami/ami-123:latest");

        assertEquals(List.of(Set.of(CONTAINER_ID)), known);
        manager.statusChecks.checkBegins();
        assertEquals(Set.of(), manager.statusChecks.captured(Set.of(CONTAINER_ID), Set.of()));
    }

    /** Whoever ends an instance that hangs asks this last, so an answer that is missing keeps the instance. */
    @Test
    void aContainerIsPausedOnlyWhereDockerSaysSoAndNoCaptureIsTheReason() {
        DockerClient dockerClient = mock(DockerClient.class);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse answer = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(dockerClient.inspectContainerCmd(CONTAINER_ID)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(answer);
        Ec2ContainerManager manager = managerWith(dockerClient);

        when(answer.getState().getPaused()).thenReturn(false);
        assertFalse(manager.isPaused(CONTAINER_ID));
        when(answer.getState().getPaused()).thenReturn(true);
        assertFalse(manager.isPaused(CONTAINER_ID), "it may be captured for the Floci before this one");
        manager.statusChecks.captured(Set.of(), Set.of(CONTAINER_ID));
        assertTrue(manager.isPaused(CONTAINER_ID));

        assertFalse(manager.statusChecks.capturing(CONTAINER_ID, () -> manager.isPaused(CONTAINER_ID)));
        manager.statusChecks.checkBegins();
        assertTrue(manager.isPaused(CONTAINER_ID));
        assertThrows(IllegalStateException.class, () -> manager.statusChecks.capturing(CONTAINER_ID, () -> {
            throw new IllegalStateException("timed out");
        }));
        manager.statusChecks.checkBegins();
        assertFalse(manager.isPaused(CONTAINER_ID));
        manager.statusChecks.captured(Set.of(), Set.of(CONTAINER_ID));
        assertTrue(manager.isPaused(CONTAINER_ID));

        when(inspect.exec()).thenThrow(new IllegalStateException("timed out"));
        assertFalse(manager.isPaused(CONTAINER_ID));
    }

    @Test
    void commitInstanceDefaultsTheTagWhenTheReferenceHasNone() {
        DockerClient dockerClient = mock(DockerClient.class);
        CommitCmd commit = mock(CommitCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
        when(dockerClient.commitCmd(CONTAINER_ID)).thenReturn(commit);
        when(commit.exec()).thenReturn("sha256:abc123");

        managerWith(dockerClient).commitInstance(instance(CONTAINER_ID), "floci-ami/ami-123");

        verify(commit).withRepository("floci-ami/ami-123");
        verify(commit).withTag("latest");
    }

    @Test
    void commitInstanceWithoutAContainerCapturesNothing() {
        DockerClient dockerClient = mock(DockerClient.class);

        assertNull(managerWith(dockerClient).commitInstance(instance(null), "floci-ami/ami-1:latest"));

        verify(dockerClient, never()).commitCmd(ArgumentMatchers.anyString());
    }

    @Test
    void aFailedCaptureThrowsRatherThanReportingNothingToCapture() {
        // Reporting a refused commit the same way as "there was nothing to commit" hands back an
        // AMI that is immediately available and boots the ancestor, so a Packer build succeeds
        // and produces the empty artifact this capture exists to prevent. CreateImage turns this
        // into a failed call.
        DockerClient dockerClient = mock(DockerClient.class);
        CommitCmd commit = mock(CommitCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
        when(dockerClient.commitCmd(CONTAINER_ID)).thenReturn(commit);
        when(commit.exec()).thenThrow(new RuntimeException("daemon is unavailable"));

        Ec2ContainerManager.CaptureFailedException failure = assertThrows(
                Ec2ContainerManager.CaptureFailedException.class,
                () -> managerWith(dockerClient)
                        .commitInstance(instance(CONTAINER_ID), "floci-ami/ami-123:latest"));

        assertTrue(failure.getMessage().contains("daemon is unavailable"));
    }

    @Test
    void removeCommittedImageRemovesTheCapture() {
        DockerClient dockerClient = mock(DockerClient.class);
        RemoveImageCmd remove = mock(RemoveImageCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
        when(dockerClient.removeImageCmd("floci-ami/ami-123:latest")).thenReturn(remove);

        assertTrue(managerWith(dockerClient).removeCommittedImage("floci-ami/ami-123:latest"));

        verify(remove).withForce(true);
        verify(remove).exec();
    }

    @Test
    void removingAnAlreadyAbsentCaptureIsNotAnError() {
        // Deregistering twice, or after a docker prune, must not surface as a failure.
        DockerClient dockerClient = mock(DockerClient.class);
        RemoveImageCmd remove = mock(RemoveImageCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
        when(dockerClient.removeImageCmd("floci-ami/ami-gone:latest")).thenReturn(remove);
        when(remove.exec()).thenThrow(new NotFoundException("no such image"));

        assertTrue(managerWith(dockerClient).removeCommittedImage("floci-ami/ami-gone:latest"));
    }

    @Test
    void aRemovalTheDaemonRefusesIsReportedAsNotRemoved() {
        // The caller clears the AMI's reference to the layer on the strength of this answer, and
        // nothing can rediscover the tag afterwards, so a refusal must not read as a removal.
        DockerClient dockerClient = mock(DockerClient.class);
        RemoveImageCmd remove = mock(RemoveImageCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
        when(dockerClient.removeImageCmd("floci-ami/ami-busy:latest")).thenReturn(remove);
        when(remove.exec()).thenThrow(new RuntimeException("conflict: image is in use"));

        assertFalse(managerWith(dockerClient).removeCommittedImage("floci-ami/ami-busy:latest"));
    }

    @Test
    void removeCommittedImageIgnoresAnAmiThatWasNeverCaptured() {
        DockerClient dockerClient = mock(DockerClient.class);

        assertTrue(managerWith(dockerClient).removeCommittedImage(null));

        verify(dockerClient, never()).removeImageCmd(ArgumentMatchers.anyString());
    }

    @Test
    void committedImageTagIsNamespacedAndUniquePerAmi() {
        assertEquals("floci-ami/ami-123:latest", Ec2Service.committedImageTag("ami-123"));
        assertEquals("floci-ami/ami-456:latest", Ec2Service.committedImageTag("ami-456"));
    }
}
