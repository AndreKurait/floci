package io.floci.aws.services.emrserverless;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.model.Container;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExecStubs;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.StateDirectories;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * EMR Serverless runs' and sessions' kept histories in Docker ({@link EmrServerlessHistories}): a history is its
 * volume, and a Spark History Server reads it in a container of its own, started on demand, reached once it answers,
 * and removed with the histories that are no longer kept.
 */
class EmrServerlessHistoriesTest {

    private static final String RUN = "00f0000000000001";
    private static final String IMAGE = "public.ecr.aws/emr-serverless/spark/emr-7.13.0:latest";

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
    private final DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
    private final ContainerBuilder builder = mock(ContainerBuilder.class);
    private final ContainerBuilder.Builder spec = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
    // The starts it hands off, run when the test says.
    private final List<Runnable> starts = new ArrayList<>();
    private final EmrServerlessHistories histories = new EmrServerlessHistories(builder, lifecycle, config,
            starts::add);

    @Test
    void aKeptHistorysServerStartsFromTheImageWithItsVolumeAndIsReachedOnceItAnswers() {
        String volume = EmrServerlessHistories.volume(config, RUN);
        String server = ContainerStorageHelper.dockerName(config, "emr-serverless-" + RUN + "-history-ui");
        when(builder.newContainer(IMAGE)).thenReturn(spec);
        when(lifecycle.volumeExists(volume)).thenReturn(true);
        when(lifecycle.probeContainer(server)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.getDockerClient()).thenReturn(docker);
        labelled(volume);

        assertEquals(Optional.empty(), histories.server(RUN, "000000000000", "us-east-1", IMAGE, "floci-network"));
        starts.removeFirst().run();

        verify(spec).withName(server);
        verify(spec).withNamedVolume(volume, EmrServerlessHistories.EVENT_LOGS);
        verify(spec).withLoopbackPortBinding(EmrServerlessSparkRunner.SPARK_HISTORY_WEB_PORT, 0);
        verify(spec).withDockerNetwork(Optional.of("floci-network"));
        verify(spec).withEntrypoint(argThat((List<String> entrypoint) ->
                entrypoint.getLast().contains("org.apache.spark.deploy.history.HistoryServer")
                        && entrypoint.getLast().contains("file://" + EmrServerlessHistories.EVENT_LOGS)));
        verify(spec).withLabels(argThat(labels -> RUN.equals(labels.get(ContainerStorageHelper.RESOURCE_ID_LABEL))
                && EmrServerlessHistories.SERVER_COMPONENT.equals(labels.get(ContainerStorageHelper.COMPONENT_LABEL))
                && ContainerStorageHelper.ownerIdentity(config).equals(
                        labels.get(ContainerStorageHelper.OWNER_LABEL))));
        verify(spec, never()).withEnv(List.of(LaunchedContainerAwsEnv.NO_INSTANCE_METADATA));
        verify(lifecycle).createAndStart(any());
        verify(lifecycle, never()).removeVolume(anyString());

        // Running, it is reached once its REST API answers.
        when(lifecycle.probeContainer(server)).thenReturn(ContainerLiveness.RUNNING);
        List<List<String>> asked = ContainerExecStubs.completeEveryExec(docker, server, 0L, "{}", "");
        ContainerLifecycleManager.EndpointInfo endpoint = new ContainerLifecycleManager.EndpointInfo("localhost",
                32818);
        when(lifecycle.resolveEndpoint(server, EmrServerlessSparkRunner.SPARK_HISTORY_WEB_PORT, "floci-network"))
                .thenReturn(endpoint);
        assertEquals(Optional.of(endpoint),
                histories.server(RUN, "000000000000", "us-east-1", IMAGE, "floci-network"));
        assertTrue(asked.getFirst().getLast().endsWith("/api/v1/version"), asked.toString());
    }

    @Test
    void aHistorysServerIsKeptFromInstanceMetadataUnderEnforcement() {
        String volume = EmrServerlessHistories.volume(config, RUN);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(builder.newContainer(IMAGE)).thenReturn(spec);
        when(lifecycle.volumeExists(volume)).thenReturn(true);
        when(lifecycle.probeContainer(ContainerStorageHelper.dockerName(config,
                "emr-serverless-" + RUN + "-history-ui"))).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.getDockerClient()).thenReturn(docker);
        labelled(volume);

        histories.server(RUN, "000000000000", "us-east-1", IMAGE, "floci-network");
        starts.removeFirst().run();

        verify(spec).withEnv(List.of(LaunchedContainerAwsEnv.NO_INSTANCE_METADATA));
        verify(lifecycle).createAndStart(any());
    }

    @Test
    void aHistoryThatHasGoneStartsNoServer() {
        String server = ContainerStorageHelper.dockerName(config, "emr-serverless-" + RUN + "-history-ui");
        when(lifecycle.probeContainer(server)).thenReturn(ContainerLiveness.NOT_RUNNING);

        assertEquals(Optional.empty(), histories.server(RUN, "000000000000", "us-east-1", IMAGE, null));
        starts.removeFirst().run();

        verify(lifecycle, never()).createAndStart(any());
        verify(builder, never()).newContainer(anyString());
    }

    @Test
    void aServerAskedForBeforeATeardownStartsNoneAfterIt() {
        String server = ContainerStorageHelper.dockerName(config, "emr-serverless-" + RUN + "-history-ui");
        when(lifecycle.volumeExists(EmrServerlessHistories.volume(config, RUN))).thenReturn(true);
        when(lifecycle.probeContainer(server)).thenReturn(ContainerLiveness.NOT_RUNNING);

        histories.server(RUN, "000000000000", "us-east-1", IMAGE, null);
        histories.stopServers();
        starts.removeFirst().run();

        verify(lifecycle, never()).createAndStart(any());
    }

    @Test
    void aServerStartedThroughATeardownGoes() {
        String volume = EmrServerlessHistories.volume(config, RUN);
        String server = ContainerStorageHelper.dockerName(config, "emr-serverless-" + RUN + "-history-ui");
        when(builder.newContainer(IMAGE)).thenReturn(spec);
        when(lifecycle.volumeExists(volume)).thenReturn(true);
        when(lifecycle.probeContainer(server)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.getDockerClient()).thenReturn(docker);
        labelled(volume);
        // A shutdown while the container is made, which may miss it.
        doAnswer(created -> {
            histories.stopServers();
            return null;
        }).when(lifecycle).createAndStart(any());

        histories.server(RUN, "000000000000", "us-east-1", IMAGE, null);
        starts.removeFirst().run();

        // As it starts, an earlier one's; by the shutdown; and once it has started, the shutdown's removal having
        // come before the container was there.
        verify(lifecycle, times(3)).removeIfFlociCreatedExistsStrict(eq(server), eq(true), any());
        verify(lifecycle, never()).removeIfExistsStrict(server);
        verify(lifecycle, never()).removeVolume(anyString());
    }

    @Test
    void aServerWhoseHistoryWentAsItStartedGoesWithTheVolumeDockerMadeForIt() {
        String volume = EmrServerlessHistories.volume(config, RUN);
        String server = ContainerStorageHelper.dockerName(config, "emr-serverless-" + RUN + "-history-ui");
        when(builder.newContainer(IMAGE)).thenReturn(spec);
        when(lifecycle.volumeExists(volume)).thenReturn(true);
        when(lifecycle.probeContainer(server)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.getDockerClient()).thenReturn(docker);
        // The runner made it with its labels; Docker made it again, with none, as the container mounted it.
        when(docker.inspectVolumeCmd(volume).exec().getLabels()).thenReturn(Map.of(
                ContainerStorageHelper.COMPONENT_LABEL, EmrServerlessHistories.VOLUME_COMPONENT)).thenReturn(null);

        histories.server(RUN, "000000000000", "us-east-1", IMAGE, null);
        starts.removeFirst().run();

        verify(lifecycle, times(2)).removeIfFlociCreatedExistsStrict(eq(server), eq(true), any());
        verify(lifecycle, never()).removeIfExistsStrict(server);
        verify(lifecycle).removeVolume(volume);
    }

    @Test
    void aVolumeOfThatNameWithNoLabelsIsNotAHistoryAndIsNeitherMountedNorRemoved() {
        String volume = EmrServerlessHistories.volume(config, RUN);
        String server = ContainerStorageHelper.dockerName(config, "emr-serverless-" + RUN + "-history-ui");
        when(builder.newContainer(IMAGE)).thenReturn(spec);
        when(lifecycle.volumeExists(volume)).thenReturn(true);
        when(lifecycle.probeContainer(server)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.getDockerClient()).thenReturn(docker);
        // A user's volume under the name, there before the server was asked for.
        when(docker.inspectVolumeCmd(volume).exec().getLabels()).thenReturn(null);

        histories.server(RUN, "000000000000", "us-east-1", IMAGE, null);
        starts.removeFirst().run();

        verify(lifecycle, never()).createAndStart(any());
        verify(lifecycle, never()).removeVolume(anyString());
        verify(lifecycle, never()).removeOwnedVolume(anyString());
    }

    @Test
    void aServerIsStoppedOnlyWhenThisFlociCreatedTheContainerUnderTheName() {
        String server = ContainerStorageHelper.dockerName(config, "emr-serverless-" + RUN + "-history-ui");

        histories.stop(RUN);

        verify(lifecycle).removeIfFlociCreatedExistsStrict(eq(server), eq(true), any());
        verify(lifecycle, never()).removeIfExistsStrict(anyString());
    }

    @Test
    void theServersThisProcessStartedAreStoppedOnlyWhenThisFlociCreatedThem() {
        String server = ContainerStorageHelper.dockerName(config, "emr-serverless-" + RUN + "-history-ui");
        when(builder.newContainer(IMAGE)).thenReturn(spec);
        when(lifecycle.volumeExists(EmrServerlessHistories.volume(config, RUN))).thenReturn(true);
        when(lifecycle.probeContainer(server)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.getDockerClient()).thenReturn(docker);
        labelled(EmrServerlessHistories.volume(config, RUN));
        histories.server(RUN, "000000000000", "us-east-1", IMAGE, null);
        starts.removeFirst().run();

        histories.stopServers();

        verify(lifecycle, times(2)).removeIfFlociCreatedExistsStrict(eq(server), eq(true), any());
        verify(lifecycle, never()).removeIfExistsStrict(server);
    }

    @Test
    void theHistoriesNotKeptGoWithTheirServers() {
        when(lifecycle.getDockerClient()).thenReturn(docker);
        Container keptServer = container("server-kept", "00fkept000000001");
        Container goneServer = container("server-gone", "00fgone000000001");
        String owner = ContainerStorageHelper.OWNER_LABEL + "=" + ContainerStorageHelper.ownerIdentity(config);
        // Only this Floci's, by its owner label: another sharing the Docker daemon keeps its own.
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(Map.of(
                ContainerStorageHelper.COMPONENT_LABEL, EmrServerlessHistories.SERVER_COMPONENT,
                ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config))).exec())
                .thenReturn(List.of(keptServer, goneServer));
        InspectVolumeResponse keptVolume = volume("volume-kept", "00fkept000000001");
        InspectVolumeResponse goneVolume = volume("volume-gone", "00fgone000000001");
        when(docker.listVolumesCmd().withFilter(eq("label"), eq(List.of(ContainerStorageHelper.COMPONENT_LABEL + "="
                + EmrServerlessHistories.VOLUME_COMPONENT, owner))).exec().getVolumes())
                .thenReturn(List.of(keptVolume, goneVolume));

        histories.removeAllBut("00fkept000000001"::equals);

        verify(lifecycle).removeIfExistsStrict("server-gone");
        verify(lifecycle, never()).removeIfExistsStrict("server-kept");
        verify(lifecycle).removeOwnedVolume("volume-gone");
        verify(lifecycle, never()).removeOwnedVolume("volume-kept");
    }

    // Catches: a start on the same port that removes the kept histories of another state directory.
    @Test
    void theHistoriesAnotherStateDirectoryKeepsStay() {
        when(lifecycle.getDockerClient()).thenReturn(docker);
        InspectVolumeResponse other = volume("volume-other", RUN);
        when(other.getLabels()).thenReturn(Map.of(ContainerStorageHelper.RESOURCE_ID_LABEL, RUN,
                ContainerStorageHelper.STATE_LABEL, "0".repeat(32)));
        when(docker.listVolumesCmd().withFilter(eq("label"), any()).exec().getVolumes()).thenReturn(List.of(other));

        histories.removeAllBut(runId -> false);

        verify(lifecycle, never()).removeOwnedVolume(anyString());
    }

    // Catches: a start with EMR Serverless in memory that removes the kept histories of the runs its records in the same
    // directory name; and one with its records there that leaves for good what none of them names.
    @Test
    void theHistoriesOfRecordsInTheDirectoryStayWhileTheServiceIsInMemory(@TempDir Path directory) {
        when(lifecycle.getDockerClient()).thenReturn(docker);
        DockerClient marks = StateDirectories.docker(new HashMap<>());
        StateDirectories.startMixed(directory, config, "memory", Map.of("emrserverless", "persistent"), marks);
        InspectVolumeResponse onRecord = historyOf("on-record");
        StateDirectories.startMixed(directory, config, "memory", Map.of("ec2", "persistent"), marks);
        InspectVolumeResponse left = historyOf("left");
        when(docker.listVolumesCmd().withFilter(eq("label"), any()).exec().getVolumes())
                .thenReturn(List.of(onRecord, left));

        histories.removeAllBut(runId -> false);

        verify(lifecycle).removeOwnedVolume("left");
        verify(lifecycle, never()).removeOwnedVolume("on-record");

        StateDirectories.startMixed(directory, config, "memory", Map.of("emrserverless", "persistent"), marks);
        histories.removeAllBut(runId -> false);

        verify(lifecycle).removeOwnedVolume("on-record");
    }

    private InspectVolumeResponse historyOf(String name) {
        Map<String, String> labels = EmrServerlessHistories.labels(config, RUN, "111111111111", "us-east-1",
                EmrServerlessHistories.VOLUME_COMPONENT);
        InspectVolumeResponse volume = volume(name, RUN);
        when(volume.getLabels()).thenReturn(labels);
        return volume;
    }

    // Catches: a sweep removes a run's history that an earlier version of Floci kept, whose labels name no state
    // directory, though a seed file names the run.
    @Test
    void theHistoriesThatStoodBeforeARunOnSeedFilesStay(@TempDir Path directory) {
        when(lifecycle.getDockerClient()).thenReturn(docker);
        Map<String, String> unnamed = new HashMap<>(ContainerStorageHelper.defaultLabels(config));
        unnamed.put(ContainerStorageHelper.RESOURCE_ID_LABEL, RUN);
        InspectVolumeResponse before = volume("before", RUN);
        InspectVolumeResponse made = volume("made", RUN);
        when(before.getLabels()).thenReturn(unnamed);
        when(made.getLabels()).thenReturn(unnamed);
        when(docker.listVolumesCmd().withFilter(eq("label"), any()).exec().getVolumes())
                .thenReturn(List.of(before, made));
        StateDirectories.startOnSeedFiles(directory, config, StateDirectories.docker(Map.of("before", unnamed)));

        histories.removeAllBut(runId -> false);

        verify(lifecycle).removeOwnedVolume("made");
        verify(lifecycle, never()).removeOwnedVolume("before");
    }

    // Catches: a closed account's event logs or the server showing them stay, or another account's go.
    @Test
    void purgingAnAccountRemovesItsHistoriesAndTheirServersOnly() {
        when(lifecycle.getDockerClient()).thenReturn(docker);
        Container own = container("server-own", RUN);
        Container other = container("server-other", "00fother00000001");
        Map<String, String> ownLabels = EmrServerlessHistories.labels(config, RUN, "111111111111", "us-east-1",
                EmrServerlessHistories.SERVER_COMPONENT);
        Map<String, String> otherLabels = EmrServerlessHistories.labels(config, "00fother00000001", "222222222222",
                "us-east-1", EmrServerlessHistories.SERVER_COMPONENT);
        when(own.getLabels()).thenReturn(ownLabels);
        when(other.getLabels()).thenReturn(otherLabels);
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec())
                .thenReturn(List.of(own, other));
        InspectVolumeResponse ownVolume = volume("volume-own", RUN);
        InspectVolumeResponse otherVolume = volume("volume-other", "00fother00000001");
        Map<String, String> ownVolumeLabels = EmrServerlessHistories.labels(config, RUN, "111111111111",
                "us-east-1", EmrServerlessHistories.VOLUME_COMPONENT);
        Map<String, String> otherVolumeLabels = EmrServerlessHistories.labels(config, "00fother00000001",
                "222222222222", "us-east-1", EmrServerlessHistories.VOLUME_COMPONENT);
        when(ownVolume.getLabels()).thenReturn(ownVolumeLabels);
        when(otherVolume.getLabels()).thenReturn(otherVolumeLabels);
        when(docker.listVolumesCmd().withFilter(eq("label"), anyList()).exec().getVolumes())
                .thenReturn(List.of(ownVolume, otherVolume));

        histories.purgeAccount("111111111111");

        verify(lifecycle).removeIfExistsStrict("server-own", true);
        verify(lifecycle, never()).removeIfExistsStrict("server-other", true);
        verify(lifecycle).removeOwnedVolumeStrict("volume-own");
        verify(lifecycle, never()).removeOwnedVolumeStrict("volume-other");
    }

    @Test
    void aHistorysVolumeIsLabelledForItsRunAndTheService() {
        Map<String, String> labels = EmrServerlessHistories.labels(config, RUN, "000000000000", "us-east-1",
                EmrServerlessHistories.VOLUME_COMPONENT);

        assertEquals(RUN, labels.get(ContainerStorageHelper.RESOURCE_ID_LABEL));
        assertEquals(EmrServerlessJobRunService.SERVICE, labels.get(ContainerStorageHelper.SERVICE_LABEL));
        assertEquals(EmrServerlessHistories.VOLUME_COMPONENT, labels.get(ContainerStorageHelper.COMPONENT_LABEL));
        assertEquals(ContainerStorageHelper.ownerIdentity(config), labels.get(ContainerStorageHelper.OWNER_LABEL));
    }

    // The volume is the runner's, with its labels.
    private void labelled(String volume) {
        when(docker.inspectVolumeCmd(volume).exec().getLabels()).thenReturn(Map.of(
                ContainerStorageHelper.COMPONENT_LABEL, EmrServerlessHistories.VOLUME_COMPONENT));
    }

    private static Container container(String id, String runId) {
        Container container = mock(Container.class);
        when(container.getId()).thenReturn(id);
        when(container.getLabels()).thenReturn(Map.of(ContainerStorageHelper.RESOURCE_ID_LABEL, runId));
        return container;
    }

    private static InspectVolumeResponse volume(String name, String runId) {
        InspectVolumeResponse volume = mock(InspectVolumeResponse.class);
        when(volume.getName()).thenReturn(name);
        when(volume.getLabels()).thenReturn(Map.of(ContainerStorageHelper.RESOURCE_ID_LABEL, runId));
        return volume;
    }
}
