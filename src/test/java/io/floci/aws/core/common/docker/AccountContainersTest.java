package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.core.docker.FlociLabels;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AccountContainersTest {

    private static final String ACCOUNT = "111111111111";

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
    private final DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
    private AccountContainers own;

    @BeforeEach
    void setUp() {
        when(config.port()).thenReturn(4566);
        when(lifecycle.getDockerClient()).thenReturn(docker);
        own = new AccountContainers(lifecycle, config, "emr", ACCOUNT);
    }

    // Catches: another account's, another Floci's or another component's container goes with the purged account's.
    @Test
    void onlyTheAccountsContainersOfThatComponentAreRemoved() {
        listed(container("own", labels("emr", ACCOUNT, null)),
                container("own-node", labels("emr", ACCOUNT, "emr-node")),
                container("other-account", labels("emr", "222222222222", null)),
                container("other-service", labels("ecs", ACCOUNT, null)),
                container("other-floci", Map.of(ContainerStorageHelper.SERVICE_LABEL, "emr",
                        ContainerStorageHelper.OWNER_LABEL, "another", ContainerStorageHelper.ACCOUNT_LABEL, ACCOUNT)));

        own.removeContainers(component -> component == null);

        verify(lifecycle).removeIfExistsStrict("own", true);
        for (String kept : List.of("own-node", "other-account", "other-service", "other-floci")) {
            verify(lifecycle, never()).removeIfExistsStrict(eq(kept), anyBoolean());
        }
    }

    // Catches: a container that cannot be removed keeps the others, or is taken for removed.
    @Test
    void aContainerThatStaysFailsTheRemovalAfterTheOthersAreRemoved() {
        listed(container("stuck", labels("emr", ACCOUNT, null)), container("second", labels("emr", ACCOUNT, null)));
        IllegalStateException failure = new IllegalStateException("busy");
        doThrow(failure).when(lifecycle).removeIfExistsStrict("stuck", true);

        assertSame(failure, assertThrows(IllegalStateException.class, () -> own.removeContainers(component -> true)));

        verify(lifecycle).removeIfExistsStrict("second", true);
    }

    // Catches: a Docker daemon that does not answer is taken for one with nothing left to remove.
    @Test
    void aListingThatFailsFailsTheRemoval() {
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec())
                .thenThrow(new IllegalStateException("offline"));

        assertThrows(IllegalStateException.class, () -> own.removeContainers(component -> true));
    }

    // Catches: another account's volume goes with the purged account's, or a volume that stays is taken for removed.
    @Test
    void onlyTheAccountsVolumesAreRemovedAndOneThatStaysFailsTheRemoval() {
        InspectVolumeResponse stuck = volume("stuck", labels("emr", ACCOUNT, "emr-storage"));
        InspectVolumeResponse mine = volume("own", labels("emr", ACCOUNT, "emr-storage"));
        InspectVolumeResponse other = volume("other-account", labels("emr", "222222222222", "emr-storage"));
        when(docker.listVolumesCmd().withFilter(eq("label"), anyList()).exec().getVolumes())
                .thenReturn(List.of(stuck, mine, other));
        doThrow(new IllegalStateException("in use")).when(lifecycle).removeOwnedVolumeStrict("stuck");

        assertThrows(IllegalStateException.class, () -> own.removeVolumes("emr-storage"::equals));

        verify(lifecycle).removeOwnedVolumeStrict("own");
        verify(lifecycle, never()).removeOwnedVolumeStrict("other-account");
        verify(lifecycle, never()).removeVolume(anyString());
    }

    // Catches: a run in memory removes what a Floci on a state directory left running for an account of its files.
    @Test
    void aRunInMemoryKeepsTheContainersOfAStateDirectory() {
        when(config.storage().mode()).thenReturn("memory");
        Map<String, String> ofDirectory = new HashMap<>(labels("emr", ACCOUNT, null));
        ofDirectory.put(ContainerStorageHelper.STATE_LABEL, "0".repeat(32));
        listed(container("seeded", ofDirectory), container("own", labels("emr", ACCOUNT, null)));

        own.removeContainers(component -> true);

        verify(lifecycle).removeIfExistsStrict("own", true);
        verify(lifecycle, never()).removeIfExistsStrict(eq("seeded"), anyBoolean());
    }

    // Catches: a run in memory removes the data of an account that it read from a state directory's files.
    @Test
    void aRunInMemoryKeepsTheVolumesOfAStateDirectory() {
        when(config.storage().mode()).thenReturn("memory");
        Map<String, String> ofDirectory = new HashMap<>(labels("emr", ACCOUNT, "emr-storage"));
        ofDirectory.put(ContainerStorageHelper.STATE_LABEL, "0".repeat(32));
        InspectVolumeResponse seeded = volume("seeded", ofDirectory);
        InspectVolumeResponse mine = volume("own", labels("emr", ACCOUNT, "emr-storage"));
        when(docker.listVolumesCmd().withFilter(eq("label"), anyList()).exec().getVolumes())
                .thenReturn(List.of(seeded, mine));

        own.removeVolumes("emr-storage"::equals);

        verify(lifecycle).removeOwnedVolumeStrict("own");
        verify(lifecycle, never()).removeOwnedVolumeStrict("seeded");
    }

    // Catches: the volumes of an account from a seed file go where an earlier version of Floci created them.
    @Test
    void aRunOnSeedFilesKeepsTheVolumesThatStoodBeforeIt(@TempDir Path directory) {
        Map<String, String> unnamed = new HashMap<>(FlociLabels.defaultLabels("aws", ""));
        unnamed.putAll(labels("emr", ACCOUNT, "emr-storage"));
        Map<String, Map<String, String>> volumes = new HashMap<>(Map.of("before", unnamed));
        DockerClient daemon = StateDirectories.docker(volumes);
        when(lifecycle.getDockerClient()).thenReturn(daemon);
        EmulatorConfig seeded = StateDirectories.startOnSeedFiles(directory, 4566, daemon);
        volumes.put("made", unnamed);

        new AccountContainers(lifecycle, seeded, "emr", ACCOUNT).removeVolumes("emr-storage"::equals);

        verify(lifecycle).removeOwnedVolumeStrict("made");
        verify(lifecycle, never()).removeOwnedVolumeStrict("before");
    }

    // Catches: a resource left with a network alone is missed, or one of another account or component is found.
    @Test
    void aResourceIsFoundByAContainerAVolumeOrANetworkOfItsOwn() {
        listed(container("node", withId("j-1", labels("emr", ACCOUNT, "emr-hdfs"))),
                container("step", withId("s-1", labels("emr", ACCOUNT, null))));
        InspectVolumeResponse home = volume("home", withId("j-2", labels("emr", ACCOUNT, "emr-storage")));
        InspectVolumeResponse other = volume("other", withId("j-9", labels("emr", "222222222222", "emr-storage")));
        when(docker.listVolumesCmd().withFilter(eq("label"), anyList()).exec().getVolumes())
                .thenReturn(List.of(home, other));
        Map<String, String> labels = withId("j-3", labels("emr", ACCOUNT, "emr-hdfs"));
        Network network = mock(Network.class);
        when(network.getId()).thenReturn("n-3");
        when(network.getName()).thenReturn("network");
        when(network.getLabels()).thenReturn(labels);
        when(docker.listNetworksCmd().withFilter(eq("label"), anyList()).exec()).thenReturn(List.of(network));

        assertEquals(Set.of("j-1", "j-2", "j-3"), own.resourceIds(component -> component != null));
    }

    private static Map<String, String> withId(String id, Map<String, String> labels) {
        Map<String, String> identified = new HashMap<>(labels);
        identified.put(ContainerStorageHelper.RESOURCE_ID_LABEL, id);
        return identified;
    }

    private void listed(Container... containers) {
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec())
                .thenReturn(List.of(containers));
    }

    private Map<String, String> labels(String service, String account, String component) {
        Map<String, String> owned = Map.of(ContainerStorageHelper.SERVICE_LABEL, service,
                ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config),
                ContainerStorageHelper.ACCOUNT_LABEL, account);
        return component == null ? owned : Map.of(ContainerStorageHelper.SERVICE_LABEL, service,
                ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config),
                ContainerStorageHelper.ACCOUNT_LABEL, account, ContainerStorageHelper.COMPONENT_LABEL, component);
    }

    private static Container container(String id, Map<String, String> labels) {
        Container container = mock(Container.class);
        when(container.getId()).thenReturn(id);
        when(container.getLabels()).thenReturn(labels);
        return container;
    }

    private static InspectVolumeResponse volume(String name, Map<String, String> labels) {
        InspectVolumeResponse volume = mock(InspectVolumeResponse.class);
        when(volume.getName()).thenReturn(name);
        when(volume.getLabels()).thenReturn(labels);
        return volume;
    }
}
