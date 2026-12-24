package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import com.github.dockerjava.api.command.StopContainerCmd;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.FlociLabels;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Answers.RETURNS_DEEP_STUBS;
import static org.mockito.Answers.RETURNS_SELF;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ContainerOwnedStaleRemovalTest {

    private static final String NAMESPACE = "recovery-stale-test";
    private static final String CURRENT = "floci-aws-recovery-stale-test-eks-cluster";
    private static final String LEGACY = "floci-recovery-stale-test-eks-cluster";
    private static final String CURRENT_ID = "a".repeat(64);
    private static final String LEGACY_ID = "b".repeat(64);

    private final DockerClient docker = mock(DockerClient.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final InspectContainerCmd currentProbe = mock(InspectContainerCmd.class);
    private final InspectContainerCmd legacyProbe = mock(InspectContainerCmd.class);
    private final RemoveContainerCmd remove = mock(RemoveContainerCmd.class, RETURNS_SELF);
    private final ContainerLifecycleManager manager = new ContainerLifecycleManager(docker, docker,
            mock(ImageCacheService.class), mock(ContainerDetector.class), config);

    @BeforeEach
    void configureOwnedNamespaceAndAbsentNames() {
        when(config.docker().resourceNamespace()).thenReturn(Optional.of(NAMESPACE));
        when(docker.inspectContainerCmd(CURRENT)).thenReturn(currentProbe);
        when(docker.inspectContainerCmd(LEGACY)).thenReturn(legacyProbe);
        when(currentProbe.exec()).thenThrow(new NotFoundException("absent"));
        when(legacyProbe.exec()).thenThrow(new NotFoundException("absent"));
        when(docker.removeContainerCmd(anyString())).thenReturn(remove);
    }

    @Test
    void missingCurrentAndLegacyNamesNeedNoMutation() {
        doThrow(new NotFoundException("absent")).when(remove).exec();

        ContainerStorageHelper.removeStaleContainerStrict(config, manager, CURRENT, true);

        verify(docker).inspectContainerCmd(CURRENT);
        verify(docker).inspectContainerCmd(LEGACY);
        verify(docker, never()).removeContainerCmd(anyString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ownedCurrentAndLegacyNamesAreRemovedByImmutableIds(boolean anonymousVolumes) {
        doReturn(container(CURRENT_ID, NAMESPACE)).when(currentProbe).exec();
        doReturn(container(LEGACY_ID, NAMESPACE)).when(legacyProbe).exec();

        ContainerStorageHelper.removeStaleContainerStrict(config, manager, CURRENT, anonymousVolumes);

        verify(docker).removeContainerCmd(CURRENT_ID);
        verify(docker).removeContainerCmd(LEGACY_ID);
        verify(docker, never()).removeContainerCmd(CURRENT);
        verify(docker, never()).removeContainerCmd(LEGACY);
        if (anonymousVolumes) {
            verify(remove, times(2)).withRemoveVolumes(true);
        } else {
            verify(remove, never()).withRemoveVolumes(true);
        }
    }

    @Test
    void anotherNamespacesContainerCannotBeRemoved() {
        doReturn(container(CURRENT_ID, "another-worker")).when(currentProbe).exec();

        assertThrows(IllegalStateException.class,
                () -> ContainerStorageHelper.removeStaleContainerStrict(config, manager, CURRENT, true));

        verify(docker, never()).removeContainerCmd(anyString());
    }

    @Test
    void missingNamespaceMetadataCannotAuthorizeRemoval() {
        InspectContainerResponse response = container(CURRENT_ID, NAMESPACE);
        when(response.getConfig().getLabels()).thenReturn(Map.of());
        doReturn(response).when(currentProbe).exec();

        assertThrows(IllegalStateException.class,
                () -> ContainerStorageHelper.removeStaleContainerStrict(config, manager, CURRENT, true));

        verify(docker, never()).removeContainerCmd(anyString());
    }

    @Test
    void missingImmutableIdCannotAuthorizeRemoval() {
        doReturn(container("", NAMESPACE)).when(currentProbe).exec();

        assertThrows(IllegalStateException.class,
                () -> ContainerStorageHelper.removeStaleContainerStrict(config, manager, CURRENT, true));

        verify(docker, never()).removeContainerCmd(anyString());
    }

    @Test
    void failedInspectionDoesNotBecomeAbsence() {
        DockerException failure = new DockerException("inspection unavailable", 500);
        doThrow(failure).when(currentProbe).exec();

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> ContainerStorageHelper.removeStaleContainerStrict(config, manager, CURRENT, true));

        assertSame(failure, error.getCause());
        verify(docker, never()).removeContainerCmd(anyString());
    }

    @Test
    void failedRemovalOfTheVerifiedIdStillPropagates() {
        doReturn(container(CURRENT_ID, NAMESPACE)).when(currentProbe).exec();
        DockerException failure = new DockerException("removal unavailable", 500);
        doThrow(failure).when(remove).exec();

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> ContainerStorageHelper.removeStaleContainerStrict(config, manager, CURRENT, true));

        assertSame(failure, error.getCause());
        verify(docker).removeContainerCmd(CURRENT_ID);
        verify(docker, never()).removeContainerCmd(CURRENT);
    }

    @Test
    void concurrentDisappearanceDoesNotRetargetTheFixedName() {
        doReturn(container(CURRENT_ID, NAMESPACE)).when(currentProbe).exec();
        doThrow(new NotFoundException("the inspected ID was removed")).when(remove).exec();

        ContainerStorageHelper.removeStaleContainerStrict(config, manager, CURRENT, true);

        verify(docker).removeContainerCmd(CURRENT_ID);
        verify(docker, never()).removeContainerCmd(CURRENT);
    }

    /**
     * Without a namespace the fixed name alone proves nothing: it is inspected, and only a container
     * Floci created is removed, by its immutable ID. Anything else holding the name fails the start
     * and is kept.
     */
    @Nested
    class WithoutANamespace {

        private static final String OWNER = "4566";
        private static final String UNSCOPED_CURRENT = "floci-aws-eks-cluster";
        private static final String UNSCOPED_LEGACY = "floci-eks-cluster";
        private static final String REFUSAL = "name held by a container Floci did not create";

        private final InspectContainerCmd unscopedCurrentProbe = mock(InspectContainerCmd.class);
        private final InspectContainerCmd unscopedLegacyProbe = mock(InspectContainerCmd.class);

        @BeforeEach
        void configureNoNamespaceAndAbsentNames() {
            when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
            when(config.port()).thenReturn(Integer.parseInt(OWNER));
            when(docker.inspectContainerCmd(UNSCOPED_CURRENT)).thenReturn(unscopedCurrentProbe);
            when(docker.inspectContainerCmd(UNSCOPED_LEGACY)).thenReturn(unscopedLegacyProbe);
            when(unscopedCurrentProbe.exec()).thenThrow(new NotFoundException("absent"));
            when(unscopedLegacyProbe.exec()).thenThrow(new NotFoundException("absent"));
        }

        @Test
        void missingNamesAreInspectedAndNeedNoMutation() {
            ContainerStorageHelper.removeStaleContainerStrict(config, manager, UNSCOPED_CURRENT, true);

            verify(docker).inspectContainerCmd(UNSCOPED_CURRENT);
            verify(docker).inspectContainerCmd(UNSCOPED_LEGACY);
            verify(docker, never()).removeContainerCmd(anyString());
        }

        @Test
        void thisFlocisCurrentAndLabelledLegacyContainersAreRemovedByImmutableIds() {
            doReturn(labelled(CURRENT_ID, Map.of(FlociLabels.SERVICE, "eks", FlociLabels.OWNER, OWNER)))
                    .when(unscopedCurrentProbe).exec();
            doReturn(labelled(LEGACY_ID, Map.of(FlociLabels.SERVICE, "eks"))).when(unscopedLegacyProbe).exec();

            ContainerStorageHelper.removeStaleContainerStrict(config, manager, UNSCOPED_CURRENT, true);

            verify(docker).removeContainerCmd(CURRENT_ID);
            verify(docker).removeContainerCmd(LEGACY_ID);
            verify(docker, never()).removeContainerCmd(UNSCOPED_CURRENT);
            verify(docker, never()).removeContainerCmd(UNSCOPED_LEGACY);
        }

        @Test
        void aUsersSameNameContainerIsRefusedAndKept() {
            doReturn(labelled(CURRENT_ID, Map.of("com.example.team", "payments"))).when(unscopedCurrentProbe).exec();

            assertRefusedAndKept(UNSCOPED_CURRENT);
        }

        @Test
        void anotherFlocisContainerIsRefusedAndKept() {
            doReturn(labelled(CURRENT_ID, Map.of(FlociLabels.SERVICE, "eks", FlociLabels.OWNER, "4567")))
                    .when(unscopedCurrentProbe).exec();

            assertRefusedAndKept(UNSCOPED_CURRENT);
        }

        @Test
        void aCurrentNameWithoutAnOwnerIsRefusedAndKept() {
            doReturn(labelled(CURRENT_ID, Map.of(FlociLabels.SERVICE, "eks"))).when(unscopedCurrentProbe).exec();

            assertRefusedAndKept(UNSCOPED_CURRENT);
        }

        /** A node from before owner labels is named as such, with its remedy. */
        @Test
        void aFlociContainerFromBeforeOwnerLabelsIsNamedWithItsRemedy() {
            doReturn(labelled(CURRENT_ID, Map.of(FlociLabels.SERVICE, "eks"))).when(unscopedCurrentProbe).exec();

            IllegalStateException error = assertThrows(IllegalStateException.class,
                    () -> ContainerStorageHelper.removeStaleContainerStrict(config, manager, UNSCOPED_CURRENT, true));

            assertTrue(error.getMessage().contains(REFUSAL), error.getMessage());
            assertTrue(error.getMessage().contains("predates owner labels"), error.getMessage());
            assertTrue(error.getMessage().contains("docker rm " + UNSCOPED_CURRENT), error.getMessage());
            assertTrue(error.getMessage().contains("floci.docker.resource-namespace"), error.getMessage());
            verify(docker, never()).removeContainerCmd(anyString());
        }

        @Test
        void anotherFlocisContainerIsNamedAsItsWithTheWayToShareTheDaemon() {
            doReturn(labelled(CURRENT_ID, Map.of(FlociLabels.SERVICE, "eks", FlociLabels.OWNER, "4567")))
                    .when(unscopedCurrentProbe).exec();

            IllegalStateException error = assertThrows(IllegalStateException.class,
                    () -> ContainerStorageHelper.removeStaleExactNameStrict(config, manager, UNSCOPED_CURRENT, true));

            assertEquals("Stale container " + UNSCOPED_CURRENT + ": " + REFUSAL + "; it carries the owner label 4567."
                    + " Set floci.docker.resource-namespace so this Floci uses its own names", error.getMessage());
        }

        @Test
        void aUsersContainerIsNotDescribedAsAnOldFlociOne() {
            doReturn(labelled(CURRENT_ID, Map.of("com.example.team", "payments"))).when(unscopedCurrentProbe).exec();

            IllegalStateException error = assertThrows(IllegalStateException.class,
                    () -> ContainerStorageHelper.removeStaleContainerStrict(config, manager, UNSCOPED_CURRENT, true));

            assertTrue(error.getMessage().contains(REFUSAL), error.getMessage());
            assertFalse(error.getMessage().contains("predates"), error.getMessage());
        }

        @Test
        void aCurrentNameWithoutTheServiceLabelIsRefusedAndKept() {
            doReturn(labelled(CURRENT_ID, Map.of(FlociLabels.OWNER, OWNER))).when(unscopedCurrentProbe).exec();

            assertRefusedAndKept(UNSCOPED_CURRENT);
        }

        @Test
        void disagreeingOwnerSpellingsAreRefusedAndKept() {
            doReturn(labelled(CURRENT_ID, Map.of(FlociLabels.SERVICE, "eks", FlociLabels.OWNER, OWNER,
                    "floci_owner_port", "4567"))).when(unscopedCurrentProbe).exec();

            assertRefusedAndKept(UNSCOPED_CURRENT);
        }

        @Test
        void anUnlabelledLegacyContainerBlocksTheStartAndIsKept() {
            doReturn(labelled(LEGACY_ID, Map.of())).when(unscopedLegacyProbe).exec();

            assertRefusedAndKept(UNSCOPED_LEGACY);
        }

        @Test
        void aLegacyContainerOfAnotherFlociIsRefusedAndKept() {
            doReturn(labelled(LEGACY_ID, Map.of(FlociLabels.SERVICE, "eks", "floci_owner_port", "4567")))
                    .when(unscopedLegacyProbe).exec();

            assertRefusedAndKept(UNSCOPED_LEGACY);
        }

        @Test
        void failedInspectionDoesNotBecomeAbsence() {
            DockerException failure = new DockerException("inspection unavailable", 500);
            doThrow(failure).when(unscopedCurrentProbe).exec();

            IllegalStateException error = assertThrows(IllegalStateException.class,
                    () -> ContainerStorageHelper.removeStaleContainerStrict(config, manager, UNSCOPED_CURRENT, true));

            assertSame(failure, error.getCause());
            verify(docker, never()).removeContainerCmd(anyString());
        }

        /** What a delete or a reset removes by name: an unlabelled or another Floci's container is passed over. */
        @Test
        void aRemovalPassesOverAnothersContainerButNotOneDockerSaysNothingOf() {
            // From before owner labels, so it may be another Floci's.
            doReturn(labelled(CURRENT_ID, Map.of(FlociLabels.SERVICE, "eks"))).when(unscopedCurrentProbe).exec();
            doReturn(labelled(LEGACY_ID, Map.of(FlociLabels.SERVICE, "eks", FlociLabels.OWNER, "4567")))
                    .when(unscopedLegacyProbe).exec();
            assertEquals(List.of(), ownContainerIds());

            doReturn(labelled(CURRENT_ID, Map.of(FlociLabels.SERVICE, "eks", FlociLabels.OWNER, OWNER)))
                    .when(unscopedCurrentProbe).exec();
            doReturn(labelled(LEGACY_ID, Map.of(FlociLabels.SERVICE, "eks"))).when(unscopedLegacyProbe).exec();
            assertEquals(List.of(CURRENT_ID, LEGACY_ID), ownContainerIds());

            doReturn(mock(InspectContainerResponse.class)).when(unscopedLegacyProbe).exec();
            assertThrows(IllegalStateException.class, this::ownContainerIds);
            doThrow(new DockerException("inspection unavailable", 500)).when(unscopedLegacyProbe).exec();
            assertThrows(IllegalStateException.class, this::ownContainerIds);
        }

        @Test
        void aStopOrARollbackGoesOnWhenDockerDoesNotSayWhoseAContainerIs() {
            doThrow(new DockerException("inspection unavailable", 500)).when(unscopedCurrentProbe).exec();

            ContainerStorageHelper.removeOwnContainers(config, manager, UNSCOPED_CURRENT);
            verify(docker, never()).removeContainerCmd(anyString());

            doReturn(labelled(CURRENT_ID, Map.of(FlociLabels.SERVICE, "eks", FlociLabels.OWNER, OWNER)))
                    .when(unscopedCurrentProbe).exec();
            ContainerStorageHelper.removeOwnContainers(config, manager, UNSCOPED_CURRENT);
            verify(docker).removeContainerCmd(CURRENT_ID);
        }

        /** A record says whose a container from before owner labels is. One with another owner stays that one's. */
        @Test
        void aRecordedContainerIsThisFlocisUnlessItsLabelsSayOtherwise() {
            InspectContainerCmd probe = mock(InspectContainerCmd.class);
            when(docker.inspectContainerCmd(CURRENT_ID)).thenReturn(probe);
            assertEquals(Optional.empty(), recorded(null));

            for (Map<String, String> own : List.of(Map.of(FlociLabels.SERVICE, "eks"),
                    Map.of(FlociLabels.SERVICE, "eks", FlociLabels.OWNER, OWNER))) {
                doReturn(labelled(CURRENT_ID, own)).when(probe).exec();
                assertEquals(Optional.of(CURRENT_ID), recorded(CURRENT_ID));
            }
            for (Map<String, String> another : List.of(Map.of(FlociLabels.SERVICE, "eks", FlociLabels.OWNER, "4567"),
                    Map.of(FlociLabels.SERVICE, "msk"), Map.<String, String>of())) {
                doReturn(labelled(CURRENT_ID, another)).when(probe).exec();
                assertEquals(Optional.empty(), recorded(CURRENT_ID));
            }
            doThrow(new NotFoundException("gone")).when(probe).exec();
            assertEquals(Optional.empty(), recorded(CURRENT_ID));
            doThrow(new DockerException("inspection unavailable", 500)).when(probe).exec();
            assertThrows(IllegalStateException.class, () -> recorded(CURRENT_ID));
        }

        private Optional<String> recorded(String containerId) {
            return ContainerStorageHelper.recordedContainerId(config, manager, containerId, "eks");
        }

        private List<String> ownContainerIds() {
            return ContainerStorageHelper.ownContainerIds(config, manager, UNSCOPED_CURRENT);
        }

        @Test
        void anExactNameIsRemovedByIdOnlyWhenThisFlociCreatedItAndHasNoLegacySpelling() {
            doReturn(labelled(CURRENT_ID, Map.of(FlociLabels.SERVICE, "eks", FlociLabels.OWNER, OWNER)))
                    .when(unscopedCurrentProbe).exec();

            ContainerStorageHelper.removeStaleExactNameStrict(config, manager, UNSCOPED_CURRENT, true);

            verify(docker).removeContainerCmd(CURRENT_ID);
            verify(docker, never()).removeContainerCmd(UNSCOPED_CURRENT);
            verify(docker, never()).inspectContainerCmd(UNSCOPED_LEGACY);
        }

        @Test
        void anExactNameHeldByAnotherFlocisContainerIsRefusedAndKept() {
            doReturn(labelled(CURRENT_ID, Map.of(FlociLabels.SERVICE, "eks", FlociLabels.OWNER, "4567")))
                    .when(unscopedCurrentProbe).exec();

            IllegalStateException error = assertThrows(IllegalStateException.class,
                    () -> ContainerStorageHelper.removeStaleExactNameStrict(config, manager, UNSCOPED_CURRENT, true));

            assertTrue(error.getMessage().contains(REFUSAL), error.getMessage());
            verify(docker, never()).removeContainerCmd(anyString());
        }

        @Test
        void aStaleEngineThisFlociCreatedIsStoppedCleanlyThenRemovedById() {
            StopContainerCmd stop = mock(StopContainerCmd.class, RETURNS_SELF);
            when(docker.stopContainerCmd(anyString())).thenReturn(stop);
            doReturn(labelled(CURRENT_ID, Map.of(FlociLabels.SERVICE, "neptune", FlociLabels.OWNER, OWNER)))
                    .when(unscopedCurrentProbe).exec();

            ContainerStorageHelper.stopAndRemoveStaleExactNameStrict(config, manager, UNSCOPED_CURRENT, 30, true);

            verify(docker).stopContainerCmd(CURRENT_ID);
            verify(stop).withTimeout(30);
            verify(docker).removeContainerCmd(CURRENT_ID);
            verify(remove).withRemoveVolumes(true);
            verify(docker, never()).stopContainerCmd(UNSCOPED_CURRENT);
            verify(docker, never()).removeContainerCmd(UNSCOPED_CURRENT);
        }

        @Test
        void aStaleEngineWhoseRemovalFailsFailsTheCallerAndIsNotTakenForGone() {
            StopContainerCmd stop = mock(StopContainerCmd.class, RETURNS_SELF);
            when(docker.stopContainerCmd(anyString())).thenReturn(stop);
            doReturn(labelled(CURRENT_ID, Map.of(FlociLabels.SERVICE, "neptune", FlociLabels.OWNER, OWNER)))
                    .when(unscopedCurrentProbe).exec();
            when(remove.exec()).thenThrow(new IllegalStateException("daemon refused the removal"));

            assertThrows(IllegalStateException.class,
                    () -> ContainerStorageHelper.stopAndRemoveStaleExactNameStrict(config, manager, UNSCOPED_CURRENT, 30,
                            true));

            verify(docker).removeContainerCmd(CURRENT_ID);
        }

        @Test
        void aStaleEngineFlociDidNotCreateIsNeitherStoppedNorRemoved() {
            doReturn(labelled(CURRENT_ID, Map.of("com.example.team", "payments"))).when(unscopedCurrentProbe).exec();

            IllegalStateException error = assertThrows(IllegalStateException.class,
                    () -> ContainerStorageHelper.stopAndRemoveStaleExactNameStrict(config, manager, UNSCOPED_CURRENT, 30, true));

            assertTrue(error.getMessage().contains(REFUSAL), error.getMessage());
            verify(docker, never()).stopContainerCmd(anyString());
            verify(docker, never()).removeContainerCmd(anyString());
        }

        @Test
        void anAbsentEngineNameNeedsNoStop() {
            ContainerStorageHelper.stopAndRemoveStaleExactNameStrict(config, manager, UNSCOPED_CURRENT, 30, true);

            verify(docker, never()).stopContainerCmd(anyString());
            verify(docker, never()).removeContainerCmd(anyString());
        }

        private void assertRefusedAndKept(String heldName) {
            IllegalStateException error = assertThrows(IllegalStateException.class,
                    () -> ContainerStorageHelper.removeStaleContainerStrict(config, manager, UNSCOPED_CURRENT, true));

            assertTrue(error.getMessage().contains(heldName), error.getMessage());
            assertTrue(error.getMessage().contains(REFUSAL), error.getMessage());
            verify(docker, never()).removeContainerCmd(anyString());
        }
    }

    private static InspectContainerResponse container(String id, String namespace) {
        return labelled(id, Map.of(FlociLabels.RESOURCE_NAMESPACE, namespace));
    }

    private static InspectContainerResponse labelled(String id, Map<String, String> labels) {
        InspectContainerResponse response = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(response.getId()).thenReturn(id);
        when(response.getConfig().getLabels()).thenReturn(labels);
        return response;
    }
}
