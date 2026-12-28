package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.services.ec2.InstancePlacementRequest.inGroup;
import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What a launch fixes about its instances beyond the service's launch arguments: the placement group they join, their
 * protections, their CPU options and whether they are configured for hibernation or enclaves. Each is checked before
 * the launch, recorded on the instance after it, and answered by DescribeInstances and its filters.
 */
class Ec2InstanceLaunchSettingsTest {

    private static final String REGION = "us-east-1";
    private static final String TYPE = "t3.micro";
    private static final String IMAGE = "ami-1234567890abcdef0";

    private final Ec2Service service = mockModeService(new MutableClock());

    @Test
    void settingsGivenToALaunchedInstanceAreWhatItAndTheFiltersReport() {
        Instance first = launch();
        Instance second = launch();

        service.applyInstanceLaunchSettings(REGION, first.getInstanceId(),
                new Ec2InstanceLaunchSettings(inGroup("pg-1"), cpu(2, 2), hibernation(true), enclave(false)));

        Instance described = settled(first.getInstanceId());
        assertEquals("pg-1", described.getPlacement().getGroupName());
        assertEquals(2, described.getCpuOptions().getCoreCount());
        assertEquals(2, described.getCpuOptions().getThreadsPerCore());
        assertTrue(described.getHibernationOptions().getConfigured());
        assertEquals(Set.of(first.getInstanceId()), described("placement-group-name", "pg-1"));
        assertEquals(Set.of(first.getInstanceId()), described("hibernation-options.configured", "true"));
        assertEquals(Set.of(second.getInstanceId()), described("hibernation-options.configured", "false"));
        assertEquals(Set.of(first.getInstanceId(), second.getInstanceId()), described("enclave-options.enabled", "false"));
        assertEquals(Set.of(), described("enclave-options.enabled", "true"));
    }

    @Test
    void settingsThatAreNullLeaveTheInstanceAsTheLaunchMadeIt() {
        Instance launched = launch();

        service.applyInstanceLaunchSettings(REGION, launched.getInstanceId(),
                new Ec2InstanceLaunchSettings(null, null, null, null));

        Instance described = settled(launched.getInstanceId());
        assertNull(described.getPlacement().getGroupName());
        assertNull(described.getCpuOptions());
        assertNull(described.getHibernationOptions());
        assertNull(described.getEnclaveOptions());
    }

    @Test
    void theStopProtectionRefusesARequestButNotAShutdownFromWithinTheInstance() {
        LaunchTemplateData options = new LaunchTemplateData();
        options.setDisableApiStop(true);
        String id = launch().getInstanceId();
        service.applyInstanceLaunchSettings(REGION, id, new Ec2InstanceLaunchSettings(null, options));

        AwsException e = assertThrows(AwsException.class, () -> service.stopInstances(REGION, List.of(id)));
        assertEquals("OperationNotPermitted", e.getErrorCode());
        assertThrows(AwsException.class, () -> service.requireTerminationAllowed(REGION, List.of(id)));
        assertEquals("running", settled(id).getState().getName());

        service.applyGuestShutdown(settled(id));
        assertEquals("stopped", settled(id).getState().getName());
    }

    @Test
    void theProtectionsCanBeHeldBackFromTheOtherSettings() {
        LaunchTemplateData options = new LaunchTemplateData();
        options.setDisableApiStop(true);
        options.setDisableApiTermination(true);
        options.setKernelId("aki-0a1b2c3d");
        Ec2InstanceLaunchSettings settings = new Ec2InstanceLaunchSettings(inGroup("pg-1"), options);

        LaunchTemplateData unprotected = settings.withoutProtection().options();

        assertNull(unprotected.getDisableApiStop());
        assertNull(unprotected.getDisableApiTermination());
        assertEquals("aki-0a1b2c3d", unprotected.getKernelId());
        assertEquals("pg-1", settings.withoutProtection().placementGroupName());
        assertTrue(settings.options().getDisableApiStop());
    }

    @Test
    void settingsForAnInstanceTheServiceDoesNotHoldAreRefused() {
        AwsException e = assertThrows(AwsException.class, () -> service.applyInstanceLaunchSettings(REGION,
                "i-0123456789abcdef0", new Ec2InstanceLaunchSettings(inGroup("pg-1"), null, null, null)));

        assertEquals("InvalidInstanceID.NotFound", e.getErrorCode());
    }

    @Test
    void aCoreCountBelowOneAndAThreadsPerCoreOutsideOneAndTwoAreRefused() {
        assertRefused("InvalidParameterValue", new Ec2InstanceLaunchSettings(null, cpu(0, null), null, null));
        assertRefused("InvalidParameterValue", new Ec2InstanceLaunchSettings(null, cpu(null, 3), null, null));
        assertRefused("InvalidParameterValue", new Ec2InstanceLaunchSettings(null, cpu(null, 0), null, null));
        service.validateInstanceLaunchSettings(REGION, TYPE,
                new Ec2InstanceLaunchSettings(null, cpu(1, 1), null, null));
        service.validateInstanceLaunchSettings(REGION, TYPE,
                new Ec2InstanceLaunchSettings(null, cpu(8, 2), null, null));
    }

    @Test
    void hibernationAndEnclavesTogetherAreRefusedButEitherAloneIsNot() {
        assertRefused("InvalidParameterCombination",
                new Ec2InstanceLaunchSettings(null, null, hibernation(true), enclave(true)));
        service.validateInstanceLaunchSettings(REGION, TYPE,
                new Ec2InstanceLaunchSettings(null, null, hibernation(true), enclave(false)));
        service.validateInstanceLaunchSettings(REGION, TYPE,
                new Ec2InstanceLaunchSettings(null, null, hibernation(false), enclave(true)));
    }

    @Test
    void aPlacementGroupTheAccountDoesNotHoldIsRefusedBeforeTheLaunch() {
        Ec2PlacementGroupService groups = mock(Ec2PlacementGroupService.class);
        when(groups.hold(eq(REGION), eq(inGroup("pg-missing")), eq("default")))
                .thenThrow(new AwsException("InvalidPlacementGroup.Unknown",
                        "The Placement Group 'pg-missing' is unknown.", 400));
        service.placementGroupServices = resolvable(groups);

        assertRefused("InvalidPlacementGroup.Unknown",
                new Ec2InstanceLaunchSettings(inGroup("pg-missing"), null, null, null));
        service.validateInstanceLaunchSettings(REGION, TYPE, new Ec2InstanceLaunchSettings(null, null, null, null));
        verify(groups).hold(REGION, inGroup("pg-missing"), "default");
    }

    @Test
    void aServiceWithoutPlacementGroupsAdmitsAnyGroupName() {
        service.validateInstanceLaunchSettings(REGION, TYPE,
                new Ec2InstanceLaunchSettings(inGroup("pg-any"), null, null, null));
    }

    private void assertRefused(String errorCode, Ec2InstanceLaunchSettings settings) {
        AwsException e = assertThrows(AwsException.class,
                () -> service.validateInstanceLaunchSettings(REGION, TYPE, settings));
        assertEquals(errorCode, e.getErrorCode());
    }

    @SuppressWarnings("unchecked")
    private static jakarta.enterprise.inject.Instance<Ec2PlacementGroupService> resolvable(
            Ec2PlacementGroupService groups) {
        jakarta.enterprise.inject.Instance<Ec2PlacementGroupService> instance = mock(
                jakarta.enterprise.inject.Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(groups);
        return instance;
    }

    private static LaunchTemplateData.CpuOptions cpu(Integer cores, Integer threads) {
        LaunchTemplateData.CpuOptions options = new LaunchTemplateData.CpuOptions();
        options.setCoreCount(cores);
        options.setThreadsPerCore(threads);
        return options;
    }

    private static LaunchTemplateData.HibernationOptions hibernation(boolean configured) {
        LaunchTemplateData.HibernationOptions options = new LaunchTemplateData.HibernationOptions();
        options.setConfigured(configured);
        return options;
    }

    private static LaunchTemplateData.EnclaveOptions enclave(boolean enabled) {
        LaunchTemplateData.EnclaveOptions options = new LaunchTemplateData.EnclaveOptions();
        options.setEnabled(enabled);
        return options;
    }

    private Instance launch() {
        String instanceId = service.runInstances(REGION, IMAGE, "t3.micro", 1, 1, null, List.of(), null, null,
                List.of(), null, null).getInstances().getFirst().getInstanceId();
        return settled(instanceId);
    }

    private Instance settled(String instanceId) {
        return service.describeInstances(REGION, List.of(instanceId), Map.of()).getFirst().getInstances().getFirst();
    }

    private Set<String> described(String filterName, String... values) {
        return service.describeInstances(REGION, List.of(), Map.of(filterName, List.of(values))).stream()
                .flatMap(reservation -> reservation.getInstances().stream())
                .map(Instance::getInstanceId).collect(Collectors.toSet());
    }
}
