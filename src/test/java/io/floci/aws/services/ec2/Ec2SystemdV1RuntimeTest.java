package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerConfig;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExecStubs;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class Ec2SystemdV1RuntimeTest {
    private final DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
    private final Ec2SystemdV1Runtime runtime;

    Ec2SystemdV1RuntimeTest() {
        when(config.port()).thenReturn(4566);
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("owner"));
        runtime = new Ec2SystemdV1Runtime(docker, mock(ContainerBuilder.class), lifecycle, config);
    }

    @Test
    void catalogSelectsNativeInitOnlyForExplicitSystemdModes() {
        assertTrue(new ResolvedAmiImage("guest", "systemd-v1", true, null).systemd());
        assertTrue(new ResolvedAmiImage("guest", "systemd-v1", true, null).systemdV1());
        assertFalse(new ResolvedAmiImage("guest", "systemd", true, null).systemdV1());
        assertFalse(new ResolvedAmiImage("guest", "image", true, null).systemd());
        assertFalse(ResolvedAmiImage.minimal("guest").systemdV1());
    }

    @Test
    void hardwareIdentityIsStableAndRecognizableWithoutHostDmi() {
        String uuid = Ec2SystemdV1Runtime.hardwareUuid("123456789012", "eu-west-1", "i-owned");
        assertEquals(uuid, UUID.fromString(uuid).toString());
        assertTrue(uuid.startsWith("ec2"));
        assertEquals(uuid, Ec2SystemdV1Runtime.hardwareUuid("123456789012", "eu-west-1", "i-owned"));
        assertNotEquals(uuid, Ec2SystemdV1Runtime.hardwareUuid("123456789012", "eu-west-1", "i-other"));
        assertNotEquals(uuid, Ec2SystemdV1Runtime.hardwareUuid("210987654321", "eu-west-1", "i-owned"));
        assertNotEquals(uuid, Ec2SystemdV1Runtime.hardwareUuid("123456789012", "us-gov-east-1", "i-owned"));
    }

    @Test
    void validatesOwnedScopeWithoutChangingDockerState() {
        assertEquals("floci-" + "a".repeat(32),
                runtime.requireHelper(helper(labels()), "i-owned", "eu-west-1", "123456789012"));
        verifyNoInteractions(docker, lifecycle);
    }

    @ParameterizedTest
    @ValueSource(strings = {"unconfined", "floci-native"})
    void helperUsesTheNativeMountProfileWithoutPrivilegedMode(String profile) {
        when(config.services().ec2().nativeInitApparmorProfile())
                .thenReturn("unconfined".equals(profile) ? Optional.empty() : Optional.of(profile));
        when(config.services().ec2().metadataHelperImage()).thenReturn("test/native-helper:1");
        when(config.docker().logMaxSize()).thenReturn("10m");
        when(config.docker().logMaxFile()).thenReturn("3");
        String name = ContainerStorageHelper.resourceName(config, Ec2SystemdV1Runtime.SERVICE, null, "i-owned");
        when(docker.inspectContainerCmd(name).exec()).thenThrow(new NotFoundException("not created"));
        when(lifecycle.create(any(ContainerSpec.class))).thenAnswer(invocation -> {
            ContainerSpec spec = invocation.getArgument(0);
            assertEquals(profile, spec.linuxOptions().apparmorProfile());
            assertFalse(spec.privileged());
            assertEquals(List.of("SYS_ADMIN", "SYS_TIME", "SYS_PTRACE"), spec.linuxOptions().capAdd());
            InspectContainerResponse response = helper(spec.labels());
            when(response.getState()).thenReturn(mock(InspectContainerResponse.ContainerState.class));
            when(response.getState().getRunning()).thenReturn(true);
            when(docker.inspectContainerCmd("owned-helper").exec()).thenReturn(response);
            return "owned-helper";
        });
        ContainerExecStubs.completeEveryExec(docker, "owned-helper", 0, "", "");
        ContainerBuilder builder = new ContainerBuilder(config, mock(DockerHostResolver.class), null);

        new Ec2SystemdV1Runtime(docker, builder, lifecycle, config)
                .prepare(instance(), "123456789012", "eu-west-1");

        verify(lifecycle).startCreated(eq("owned-helper"), any(ContainerSpec.class));
    }

    @Test
    void ordinaryGuestWithoutRuntimeLabelsDoesNotAcquireAnInitHelper() {
        InspectContainerResponse ordinary = mock(InspectContainerResponse.class);
        Instance instance = instance();
        assertFalse(runtime.rememberGuest(instance, ordinary));
        runtime.remove(instance);
        verifyNoInteractions(docker, lifecycle);
    }

    @Test
    void anUnseenInstanceDoesNotRequireInitHelperLookupDuringTermination() {
        runtime.remove(instance());
        verifyNoInteractions(docker, lifecycle);
    }

    @Test
    void aRestoredGuestMustRetainItsRuntimeIdentityBeforeRelease() {
        Instance instance = instance();
        Map<String, String> labels = labels();
        labels.put(ContainerStorageHelper.SERVICE_LABEL, "ec2");
        labels.put(Ec2SystemdV1Runtime.RUNTIME_LABEL, ResolvedAmiImage.SYSTEMD_V1_RUNTIME);
        assertTrue(runtime.rememberGuest(instance, helper(labels)));
        labels.remove(Ec2SystemdV1Runtime.RUNTIME_LABEL);
        assertThrows(IllegalStateException.class, () -> runtime.rememberGuest(instance, helper(labels)));
        verifyNoInteractions(docker, lifecycle);
    }

    @ParameterizedTest
    @ValueSource(strings = {"io.floci.owner", "io.floci.service", "io.floci.account",
            "io.floci.resource-id", "io.floci.region"})
    void refusesChangedHelperIdentity(String key) {
        Map<String, String> labels = labels();
        labels.put(key, "foreign");
        assertThrows(IllegalStateException.class,
                () -> runtime.requireHelper(helper(labels), "i-owned", "eu-west-1", "123456789012"));
        verifyNoInteractions(docker, lifecycle);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"210987654321"})
    void aRestoredGuestMustBelongToItsInstancesAccount(String account) {
        Map<String, String> labels = labels();
        labels.put(ContainerStorageHelper.SERVICE_LABEL, "ec2");
        labels.put(Ec2SystemdV1Runtime.RUNTIME_LABEL, ResolvedAmiImage.SYSTEMD_V1_RUNTIME);
        if (account == null) {
            labels.remove(ContainerStorageHelper.ACCOUNT_LABEL);
        } else {
            labels.put(ContainerStorageHelper.ACCOUNT_LABEL, account);
        }
        assertThrows(IllegalStateException.class, () -> runtime.rememberGuest(instance(), helper(labels)));
        verifyNoInteractions(docker, lifecycle);
    }

    @ParameterizedTest
    @NullAndEmptySource
    void aGuestCannotBeRestoredWithoutItsDeclaredAccount(String account) {
        Instance instance = instance();
        instance.setOwnerId(account);
        Map<String, String> labels = labels();
        labels.put(ContainerStorageHelper.SERVICE_LABEL, "ec2");
        labels.put(Ec2SystemdV1Runtime.RUNTIME_LABEL, ResolvedAmiImage.SYSTEMD_V1_RUNTIME);
        assertThrows(IllegalStateException.class, () -> runtime.rememberGuest(instance, helper(labels)));
        verifyNoInteractions(docker, lifecycle);
    }

    @ParameterizedTest
    @NullAndEmptySource
    void anInitHelperCannotBeAdoptedWithoutItsDeclaredAccount(String account) {
        assertThrows(IllegalStateException.class,
                () -> runtime.requireHelper(helper(labels()), "i-owned", "eu-west-1", account));
        verifyNoInteractions(docker, lifecycle);
    }

    @ParameterizedTest
    @NullAndEmptySource
    void anInitHelperMustCarryItsAccountIdentity(String account) {
        Map<String, String> labels = labels();
        if (account == null) {
            labels.remove(ContainerStorageHelper.ACCOUNT_LABEL);
        } else {
            labels.put(ContainerStorageHelper.ACCOUNT_LABEL, account);
        }
        assertThrows(IllegalStateException.class,
                () -> runtime.requireHelper(helper(labels), "i-owned", "eu-west-1", "123456789012"));
        verifyNoInteractions(docker, lifecycle);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "/", "../system.slice", "floci-" + "a", "floci-/../system.slice",
            "floci-AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"})
    void refusesScopePathsThatCouldEscapeTheOwnedDirectory(String scope) {
        Map<String, String> labels = labels();
        labels.put(Ec2SystemdV1Runtime.SCOPE_LABEL, scope);
        assertThrows(IllegalStateException.class,
                () -> runtime.requireHelper(helper(labels), "i-owned", "eu-west-1", "123456789012"));
        verifyNoInteractions(docker, lifecycle);
    }

    @Test
    void ignoresOtherServicesEvenIfDockerReturnsThemToTheFilteredList() {
        Container other = mock(Container.class);
        when(other.getLabels()).thenReturn(Map.of(ContainerStorageHelper.SERVICE_LABEL, "ec2",
                ContainerStorageHelper.OWNER_LABEL, "owner/4566"));
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec())
                .thenReturn(List.of(other));
        runtime.reconcileOrphans((region, instance) -> fail("Not an init helper"));
        verify(docker, never()).inspectContainerCmd(anyString());
        verifyNoInteractions(lifecycle);
    }

    @Test
    void invalidHelperDoesNotPreventLaterHelpersFromBeingRecovered() {
        Map<String, String> invalidLabels = labels();
        invalidLabels.remove(ContainerStorageHelper.RESOURCE_ID_LABEL);
        Container invalid = mock(Container.class);
        when(invalid.getId()).thenReturn("invalid-helper");
        when(invalid.getLabels()).thenReturn(invalidLabels);
        Container valid = mock(Container.class);
        when(valid.getId()).thenReturn("owned-helper");
        when(valid.getLabels()).thenReturn(labels());
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec())
                .thenReturn(List.of(invalid, valid));
        InspectContainerResponse response = helper(labels());
        when(docker.inspectContainerCmd("owned-helper").exec()).thenReturn(response);
        List<String> recovered = new ArrayList<>();

        assertDoesNotThrow(() -> runtime.reconcileOrphans((region, instance) -> recovered.add(instance)));

        assertEquals(List.of("i-owned"), recovered);
        verify(docker, never()).inspectContainerCmd("invalid-helper");
        verifyNoInteractions(lifecycle);
    }

    @Test
    void failedRemovalDoesNotBlockLaterHelpersAndRetainsRetryOwnership() {
        Map<String, String> otherLabels = labels();
        otherLabels.put(ContainerStorageHelper.RESOURCE_ID_LABEL, "i-other");
        Container first = mock(Container.class);
        when(first.getId()).thenReturn("owned-helper");
        when(first.getLabels()).thenReturn(labels());
        Container second = mock(Container.class);
        when(second.getId()).thenReturn("other-helper");
        when(second.getLabels()).thenReturn(otherLabels);
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec())
                .thenReturn(List.of(first, second));
        InspectContainerResponse firstHelper = helper(labels());
        InspectContainerResponse secondHelper = helper(otherLabels);
        when(secondHelper.getId()).thenReturn("other-helper");
        when(firstHelper.getState()).thenReturn(mock(InspectContainerResponse.ContainerState.class));
        when(secondHelper.getState()).thenReturn(mock(InspectContainerResponse.ContainerState.class));
        when(docker.inspectContainerCmd("owned-helper").exec()).thenReturn(firstHelper);
        when(docker.inspectContainerCmd("other-helper").exec()).thenReturn(secondHelper);
        ContainerExecStubs.completeEveryExec(docker, "owned-helper", 0, "", "");
        ContainerExecStubs.completeEveryExec(docker, "other-helper", 0, "", "");
        doThrow(new IllegalStateException("owned removal failed")).doNothing()
                .when(lifecycle).removeIfExistsStrict("owned-helper");

        assertDoesNotThrow(() -> runtime.reconcileOrphans((region, instance) -> false));

        verify(lifecycle).removeIfExistsStrict("other-helper");
        assertDoesNotThrow(() -> runtime.remove(instance()));
        verify(lifecycle, times(2)).removeIfExistsStrict("owned-helper");
    }

    // Catches: the init helper of an instance that another state directory keeps, removed; or that of an instance this
    // Floci has a record of, forgotten because its state directory had another ID when the helper was created.
    @Test
    void theHelperOfAnotherStateDirectoryStaysAndIsThisFlocisOnlyWithTheInstance() {
        Map<String, String> labels = labels();
        labels.put(ContainerStorageHelper.STATE_LABEL, "0".repeat(32));
        Container listed = mock(Container.class);
        when(listed.getId()).thenReturn("owned-helper");
        when(listed.getLabels()).thenReturn(labels);
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec())
                .thenReturn(List.of(listed));
        InspectContainerResponse helper = helper(labels);
        when(docker.inspectContainerCmd("owned-helper").exec()).thenReturn(helper);
        ContainerExecStubs.completeEveryExec(docker, "owned-helper", 0, "", "");

        runtime.reconcileOrphans((region, instance) -> false);
        runtime.remove(instance());
        verify(lifecycle, never()).removeIfExistsStrict(anyString());

        when(helper.getState()).thenReturn(mock(InspectContainerResponse.ContainerState.class));
        runtime.reconcileOrphans((region, instance) -> true);
        runtime.remove(instance());
        verify(lifecycle).removeIfExistsStrict("owned-helper");
    }

    @Test
    void capturedRemovalRetainsOwnerAndInstanceIdentity() {
        registerHelper("owned-helper");
        Instance instance = instance();
        Runnable cleanup = runtime.captureRemoval(instance);
        instance.setOwnerId("210987654321");
        instance.setRegion("us-west-2");
        instance.setInstanceId("i-other");

        cleanup.run();
        cleanup.run();

        verify(lifecycle, times(1)).removeIfExistsStrict("owned-helper");
        assertFalse(runtime.hasGuest(instance()));
    }

    @Test
    void capturedRemovalRetriesOnlyItsHelperAndPreservesReplacement() {
        registerHelper("owned-helper");
        Runnable cleanup = runtime.captureRemoval(instance());
        registerHelper("replacement-helper");
        doThrow(new IllegalStateException("removal refused")).doNothing()
                .when(lifecycle).removeIfExistsStrict("owned-helper");

        assertThrows(IllegalStateException.class, cleanup::run);
        assertTrue(runtime.hasGuest(instance()));
        cleanup.run();
        cleanup.run();
        verify(lifecycle, times(2)).removeIfExistsStrict("owned-helper");
        verify(lifecycle, never()).removeIfExistsStrict("replacement-helper");
        assertTrue(runtime.hasGuest(instance()));

        runtime.remove(instance());
        verify(lifecycle).removeIfExistsStrict("replacement-helper");
    }

    @Test
    void capturedRemovalAcceptsLostDeleteResponseOnlyAfterRetirement() {
        registerHelper("owned-helper");
        Runnable cleanup = runtime.captureRemoval(instance());
        doThrow(new IllegalStateException("delete response lost"))
                .when(lifecycle).removeIfExistsStrict("owned-helper");
        assertThrows(IllegalStateException.class, cleanup::run);
        when(docker.inspectContainerCmd("owned-helper").exec()).thenThrow(new NotFoundException("gone"));
        registerHelper("replacement-helper");

        cleanup.run();
        cleanup.run();

        verify(lifecycle, times(1)).removeIfExistsStrict("owned-helper");
        verify(lifecycle, never()).removeIfExistsStrict("replacement-helper");
        assertTrue(runtime.hasGuest(instance()));
    }

    @Test
    void capturedRemovalRefusesMissingHelperWithoutRetirementProof() {
        registerHelper("owned-helper");
        Runnable cleanup = runtime.captureRemoval(instance());
        when(docker.inspectContainerCmd("owned-helper").exec()).thenThrow(new NotFoundException("gone"));

        assertThrows(IllegalStateException.class, cleanup::run);
        assertThrows(IllegalStateException.class, cleanup::run);

        assertTrue(runtime.hasGuest(instance()));
        verifyNoInteractions(lifecycle);
    }

    @Test
    void emptyCapturedRemovalCannotAcquireALaterHelper() {
        Runnable cleanup = runtime.captureRemoval(instance());
        registerHelper("replacement-helper");

        cleanup.run();

        assertTrue(runtime.hasGuest(instance()));
        verifyNoInteractions(lifecycle);
    }

    private void registerHelper(String id) {
        Container listed = mock(Container.class);
        when(listed.getId()).thenReturn(id);
        when(listed.getLabels()).thenReturn(labels());
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec())
                .thenReturn(List.of(listed));
        InspectContainerResponse response = helper(labels());
        when(response.getId()).thenReturn(id);
        when(response.getState()).thenReturn(mock(InspectContainerResponse.ContainerState.class));
        when(response.getState().getRunning()).thenReturn(true);
        when(docker.inspectContainerCmd(id).exec()).thenReturn(response);
        ContainerExecStubs.completeEveryExec(docker, id, 0, "", "");
        runtime.reconcileOrphans((region, instance) -> true);
    }

    private Map<String, String> labels() {
        return new HashMap<>(Map.of(
                ContainerStorageHelper.OWNER_LABEL, "owner/4566",
                ContainerStorageHelper.SERVICE_LABEL, Ec2SystemdV1Runtime.SERVICE,
                ContainerStorageHelper.ACCOUNT_LABEL, "123456789012",
                ContainerStorageHelper.RESOURCE_ID_LABEL, "i-owned",
                ContainerStorageHelper.REGION_LABEL, "eu-west-1",
                Ec2SystemdV1Runtime.SCOPE_LABEL, "floci-" + "a".repeat(32)));
    }

    private Instance instance() {
        Instance instance = new Instance();
        instance.setInstanceId("i-owned");
        instance.setOwnerId("123456789012");
        instance.setRegion("eu-west-1");
        return instance;
    }

    private InspectContainerResponse helper(Map<String, String> labels) {
        InspectContainerResponse response = mock(InspectContainerResponse.class);
        ContainerConfig containerConfig = mock(ContainerConfig.class);
        when(response.getId()).thenReturn("owned-helper");
        when(response.getConfig()).thenReturn(containerConfig);
        when(containerConfig.getLabels()).thenReturn(labels);
        return response;
    }
}
