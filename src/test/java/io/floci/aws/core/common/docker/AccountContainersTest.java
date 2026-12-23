package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.model.Container;
import io.floci.aws.config.EmulatorConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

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
