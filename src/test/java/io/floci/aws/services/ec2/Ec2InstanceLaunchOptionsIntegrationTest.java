package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.CreateFleetResponse;
import software.amazon.awssdk.services.ec2.model.DescribeInstanceAttributeResponse;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.FleetType;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceAttributeName;
import software.amazon.awssdk.services.ec2.model.LaunchTemplateLicenseConfiguration;
import software.amazon.awssdk.services.ec2.model.LicenseConfiguration;
import software.amazon.awssdk.services.ec2.model.ModifyInstanceAttributeRequest;
import software.amazon.awssdk.services.ec2.model.MonitoringState;
import software.amazon.awssdk.services.ec2.model.RunInstancesRequest;

import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The options RunInstances, a fleet and a launch template give an instance: its termination and stop protection,
 * detailed monitoring, kernel and RAM disk, EBS optimization, license configurations, and its CPU, hibernation, enclave
 * and maintenance options.
 */
@QuarkusTest
class Ec2InstanceLaunchOptionsIntegrationTest {

    private static final String ACCOUNT = "555566668244";
    private static final Region REGION = Region.EU_WEST_1;
    private static final String LICENSES = "arn:aws:license-manager:eu-west-1:" + ACCOUNT + ":license-configuration:";
    private static final String LICENSE = LICENSES + "lic-0123456789abcdef0123456789abcdef";
    private static final String OTHER_LICENSE = LICENSES + "lic-fedcba9876543210fedcba9876543210";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private Ec2Client ec2;

    @BeforeEach
    void client() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, REGION);
        cleanup.register(ec2::close);
    }

    @Test
    void aLaunchKeepsTheOptionsItIsGiven() {
        Instance answered = launch(r -> r.imageId("ami-alpine").kernelId("aki-5e6f7a8b").ramdiskId("ari-5e6f7a8b")
                .monitoring(m -> m.enabled(true)).cpuOptions(c -> c.coreCount(2).threadsPerCore(1))
                .ebsOptimized(true).enclaveOptions(e -> e.enabled(true))
                .maintenanceOptions(m -> m.autoRecovery("disabled")));

        for (Instance instance : List.of(answered, instance(answered.instanceId()))) {
            assertEquals("aki-5e6f7a8b", instance.kernelId());
            assertEquals("ari-5e6f7a8b", instance.ramdiskId());
            assertEquals(MonitoringState.ENABLED, instance.monitoring().state());
            assertEquals(2, instance.cpuOptions().coreCount());
            assertEquals(1, instance.cpuOptions().threadsPerCore());
            assertTrue(instance.ebsOptimized());
            assertTrue(instance.enclaveOptions().enabled());
            assertFalse(instance.hibernationOptions().configured());
            assertEquals("disabled", instance.maintenanceOptions().autoRecoveryAsString());
        }
        String id = answered.instanceId();
        assertEquals("aki-5e6f7a8b", attribute(id, InstanceAttributeName.KERNEL).kernelId().value());
        assertEquals("ari-5e6f7a8b", attribute(id, InstanceAttributeName.RAMDISK).ramdiskId().value());
        assertTrue(attribute(id, InstanceAttributeName.ENCLAVE_OPTIONS).enclaveOptions().enabled());
        assertEquals(List.of(id), found("kernel-id", "aki-5e6f7a8b"));
        assertEquals(List.of(id), found("ramdisk-id", "ari-5e*"));
        assertTrue(found("maintenance-options.auto-recovery", "disabled").contains(id));
        assertFalse(found("maintenance-options.auto-recovery", "default").contains(id));
    }

    @Test
    void aLaunchWithoutOptionsHasTheDefaults() {
        String id = launch(r -> r.imageId("ami-alpine")).instanceId();

        Instance instance = instance(id);
        assertNull(instance.kernelId());
        assertNull(instance.ramdiskId());
        assertEquals(MonitoringState.DISABLED, instance.monitoring().state());
        assertFalse(instance.enclaveOptions().enabled());
        assertEquals("default", instance.maintenanceOptions().autoRecoveryAsString());
        assertNull(attribute(id, InstanceAttributeName.KERNEL).kernelId().value());
        assertFalse(protectedFromTermination(id));
        assertFalse(protectedFromStop(id));
    }

    @Test
    void theOptionsOfTheLaunchTemplateHoldWhereTheRequestGivesNone() {
        String template = "options-" + UUID.randomUUID();
        ec2.createLaunchTemplate(r -> r.launchTemplateName(template).launchTemplateData(d -> d
                .imageId("ami-alpine").kernelId("aki-0a1b2c3d").disableApiTermination(true).disableApiStop(true)
                .monitoring(m -> m.enabled(true)).cpuOptions(c -> c.coreCount(2).threadsPerCore(1))
                .hibernationOptions(h -> h.configured(true))
                .maintenanceOptions(m -> m.autoRecovery("disabled"))));
        cleanup.register(() -> ec2.deleteLaunchTemplate(r -> r.launchTemplateName(template)));

        String plain = launch(r -> r.launchTemplate(t -> t.launchTemplateName(template))).instanceId();
        assertTrue(protectedFromTermination(plain));
        assertTrue(protectedFromStop(plain));
        assertEquals("aki-0a1b2c3d", instance(plain).kernelId());
        assertEquals(MonitoringState.ENABLED, instance(plain).monitoring().state());
        assertEquals(2, instance(plain).cpuOptions().coreCount());
        assertTrue(instance(plain).hibernationOptions().configured());
        assertEquals("disabled", instance(plain).maintenanceOptions().autoRecoveryAsString());

        String own = launch(r -> r.launchTemplate(t -> t.launchTemplateName(template)).disableApiTermination(false)
                .disableApiStop(false).monitoring(m -> m.enabled(false)).cpuOptions(c -> c.coreCount(4))
                .kernelId("aki-4d3c2b1a")).instanceId();
        assertFalse(protectedFromTermination(own));
        assertFalse(protectedFromStop(own));
        assertEquals("aki-4d3c2b1a", instance(own).kernelId());
        assertEquals(MonitoringState.DISABLED, instance(own).monitoring().state());
        assertEquals(4, instance(own).cpuOptions().coreCount());
        assertTrue(instance(own).hibernationOptions().configured());
    }

    @Test
    void aLaunchHasTheLicenseConfigurationsOfTheRequestElseOfItsLaunchTemplate() {
        String template = "licensed-" + UUID.randomUUID();
        ec2.createLaunchTemplate(r -> r.launchTemplateName(template).launchTemplateData(d -> d.imageId("ami-alpine")
                .licenseSpecifications(l -> l.licenseConfigurationArn(LICENSE),
                        l -> l.licenseConfigurationArn(OTHER_LICENSE))));
        cleanup.register(() -> ec2.deleteLaunchTemplate(r -> r.launchTemplateName(template)));
        assertEquals(List.of(LICENSE, OTHER_LICENSE), ec2.describeLaunchTemplateVersions(r -> r
                        .launchTemplateName(template)).launchTemplateVersions().getFirst().launchTemplateData()
                .licenseSpecifications().stream().map(LaunchTemplateLicenseConfiguration::licenseConfigurationArn)
                .toList());

        Instance templated = launch(r -> r.launchTemplate(t -> t.launchTemplateName(template)));
        assertEquals(List.of(LICENSE, OTHER_LICENSE), licenses(templated));
        assertEquals(List.of(LICENSE, OTHER_LICENSE), licenses(instance(templated.instanceId())));
        String own = launch(r -> r.launchTemplate(t -> t.launchTemplateName(template))
                .licenseSpecifications(l -> l.licenseConfigurationArn(OTHER_LICENSE))).instanceId();
        assertEquals(List.of(OTHER_LICENSE), licenses(instance(own)));
        assertEquals(List.of(), licenses(instance(launch(r -> r.imageId("ami-alpine")).instanceId())));
    }

    private static List<String> licenses(Instance instance) {
        return instance.licenses().stream().map(LicenseConfiguration::licenseConfigurationArn).toList();
    }

    /** Floci has no host resource groups, so a launch into one is refused instead of placed elsewhere. */
    @Test
    void aLaunchIntoAHostResourceGroupIsRefused() {
        String group = "arn:aws:resource-groups:eu-west-1:" + ACCOUNT + ":group/hosts";
        String template = "hosted-" + UUID.randomUUID();
        ec2.createLaunchTemplate(r -> r.launchTemplateName(template).launchTemplateData(d -> d.imageId("ami-refused")
                .placement(p -> p.hostResourceGroupArn(group))));
        cleanup.register(() -> ec2.deleteLaunchTemplate(r -> r.launchTemplateName(template)));

        assertRefused("UnsupportedOperation", () -> launch(r -> r.imageId("ami-refused")
                .placement(p -> p.hostResourceGroupArn(group))));
        assertRefused("UnsupportedOperation", () -> launch(r -> r.launchTemplate(t -> t
                .launchTemplateName(template))));
        assertEquals(List.of(), found("image-id", "ami-refused"));
    }

    @Test
    void aFleetsInstancesHaveTheOptionsOfTheirLaunchTemplate() {
        String template = "fleet-options-" + UUID.randomUUID();
        ec2.createLaunchTemplate(r -> r.launchTemplateName(template).launchTemplateData(d -> d
                .imageId("ami-alpine").instanceType("m5.xlarge").kernelId("aki-0a1b2c3d").ebsOptimized(true)
                .disableApiTermination(true).monitoring(m -> m.enabled(true)).cpuOptions(c -> c.coreCount(2))
                .licenseSpecifications(l -> l.licenseConfigurationArn(LICENSE))));
        cleanup.register(() -> ec2.deleteLaunchTemplate(r -> r.launchTemplateName(template)));

        CreateFleetResponse fleet = ec2.createFleet(r -> r.type(FleetType.INSTANT)
                .targetCapacitySpecification(t -> t.totalTargetCapacity(1).defaultTargetCapacityType("on-demand"))
                .launchTemplateConfigs(c -> c.launchTemplateSpecification(s -> s.launchTemplateName(template)
                        .version("1"))));
        cleanup.register(() -> ec2.deleteFleets(r -> r.fleetIds(fleet.fleetId()).terminateInstances(true)));
        String id = fleet.instances().getFirst().instanceIds().getFirst();
        cleanup.register(() -> ec2.modifyInstanceAttribute(r -> r.instanceId(id)
                .disableApiTermination(v -> v.value(false))));

        assertEquals("aki-0a1b2c3d", instance(id).kernelId());
        assertEquals(MonitoringState.ENABLED, instance(id).monitoring().state());
        assertEquals(2, instance(id).cpuOptions().coreCount());
        assertTrue(instance(id).ebsOptimized());
        assertEquals(List.of(LICENSE), licenses(instance(id)));
        assertRefused("OperationNotPermitted", () -> ec2.terminateInstances(r -> r.instanceIds(id)));
    }

    @Test
    void aFleetWhoseTemplateHasOptionsNoInstanceCanHaveIsRefused() {
        String template = "fleet-refused-" + UUID.randomUUID();
        ec2.createLaunchTemplate(r -> r.launchTemplateName(template).launchTemplateData(d -> d
                .imageId("ami-refused").instanceType("m5.xlarge").hibernationOptions(h -> h.configured(true))
                .enclaveOptions(e -> e.enabled(true))));
        cleanup.register(() -> ec2.deleteLaunchTemplate(r -> r.launchTemplateName(template)));

        assertRefused("InvalidParameterCombination", () -> ec2.createFleet(r -> r.type(FleetType.INSTANT)
                .targetCapacitySpecification(t -> t.totalTargetCapacity(1).defaultTargetCapacityType("on-demand"))
                .launchTemplateConfigs(c -> c.launchTemplateSpecification(s -> s.launchTemplateName(template)
                        .version("1")))));
        assertEquals(List.of(), found("image-id", "ami-refused"));
    }

    @Test
    void anInstanceLaunchedWithTerminationProtectionIsNotTerminatedBeforeItIsLifted() {
        String id = launch(r -> r.imageId("ami-alpine").disableApiTermination(true)).instanceId();
        String other = launch(r -> r.imageId("ami-alpine")).instanceId();

        assertRefused("OperationNotPermitted", () -> ec2.terminateInstances(r -> r.instanceIds(other, id)));
        assertEquals("running", state(id));
        assertEquals("running", state(other));
        ec2.stopInstances(r -> r.instanceIds(id));
        assertEquals("stopped", state(id));

        ec2.modifyInstanceAttribute(r -> r.instanceId(id).disableApiTermination(v -> v.value(false)));
        ec2.terminateInstances(r -> r.instanceIds(id));
        assertEquals("terminated", state(id));
    }

    @Test
    void anInstanceLaunchedWithStopProtectionIsNeitherStoppedNorTerminatedBeforeItIsLifted() {
        String id = launch(r -> r.imageId("ami-alpine").disableApiStop(true)).instanceId();
        String other = launch(r -> r.imageId("ami-alpine")).instanceId();

        assertRefused("OperationNotPermitted", () -> ec2.stopInstances(r -> r.instanceIds(other, id)));
        assertRefused("OperationNotPermitted", () -> ec2.terminateInstances(r -> r.instanceIds(id)));
        assertEquals("running", state(id));
        assertEquals("running", state(other));
        assertFalse(protectedFromTermination(id));

        ec2.modifyInstanceAttribute(r -> r.instanceId(id).disableApiStop(v -> v.value(false)));
        assertFalse(protectedFromStop(id));
        ec2.stopInstances(r -> r.instanceIds(id));
        assertEquals("stopped", state(id));

        ec2.modifyInstanceAttribute(r -> r.instanceId(id).disableApiStop(v -> v.value(true)));
        assertTrue(protectedFromStop(id));
        assertRefused("OperationNotPermitted", () -> ec2.terminateInstances(r -> r.instanceIds(id)));
    }

    @Test
    void whatTheNextBootReadsChangesOnAStoppedInstanceOnly() {
        String id = launch(r -> r.imageId("ami-alpine")).instanceId();
        List<Consumer<ModifyInstanceAttributeRequest.Builder>> changes = List.of(
                r -> r.instanceId(id).kernel(v -> v.value("aki-0a1b2c3d")),
                r -> r.instanceId(id).ramdisk(v -> v.value("ari-0a1b2c3d")),
                r -> r.instanceId(id).enclaveOptions(e -> e.enabled(true)));

        changes.forEach(change -> assertRefused("IncorrectInstanceState", () -> ec2.modifyInstanceAttribute(change)));
        ec2.stopInstances(r -> r.instanceIds(id));
        changes.forEach(ec2::modifyInstanceAttribute);

        assertEquals("aki-0a1b2c3d", instance(id).kernelId());
        assertEquals("ari-0a1b2c3d", instance(id).ramdiskId());
        assertTrue(instance(id).enclaveOptions().enabled());
    }

    @Test
    void enhancedNetworkingIsTurnedOnByItsAttributes() {
        String id = launch(r -> r.imageId("ami-alpine")).instanceId();

        ec2.modifyInstanceAttribute(r -> r.instanceId(id).sriovNetSupport(v -> v.value("simple")));
        ec2.modifyInstanceAttribute(r -> r.instanceId(id).enaSupport(v -> v.value(false)));

        assertEquals("simple", instance(id).sriovNetSupport());
        assertEquals("simple", attribute(id, InstanceAttributeName.SRIOV_NET_SUPPORT).sriovNetSupport().value());
        assertFalse(attribute(id, InstanceAttributeName.ENA_SUPPORT).enaSupport().value());
        assertRefused("InvalidParameterValue", () -> ec2.modifyInstanceAttribute(r -> r.instanceId(id)
                .sriovNetSupport(v -> v.value("none"))));
    }

    @Test
    void aChangeOfTwoAttributesOrInTheValueFormIsRefused() {
        String id = launch(r -> r.imageId("ami-alpine").disableApiTermination(true)).instanceId();

        assertRefused("InvalidParameterCombination", () -> ec2.modifyInstanceAttribute(r -> r.instanceId(id)
                .ebsOptimized(v -> v.value(true)).disableApiTermination(v -> v.value(false))));
        assertRefused("UnsupportedOperation", () -> ec2.modifyInstanceAttribute(r -> r.instanceId(id)
                .attribute(InstanceAttributeName.DISABLE_API_TERMINATION).value("false")));

        assertTrue(protectedFromTermination(id));
        assertFalse(attribute(id, InstanceAttributeName.EBS_OPTIMIZED).ebsOptimized().value());
    }

    @Test
    void aLaunchWithOptionsNoInstanceCanHaveIsRefusedBeforeAnythingLaunches() {
        assertRefused("InvalidParameterCombination", () -> launch(r -> r.imageId("ami-refused")
                .hibernationOptions(h -> h.configured(true)).enclaveOptions(e -> e.enabled(true))));
        assertRefused("InvalidParameterValue", () -> launch(r -> r.imageId("ami-refused")
                .cpuOptions(c -> c.coreCount(2).threadsPerCore(3))));
        assertRefused("InvalidParameterValue", () -> launch(r -> r.imageId("ami-refused")
                .maintenanceOptions(m -> m.autoRecovery("never"))));

        assertEquals(List.of(), found("image-id", "ami-refused"));
    }

    private Instance launch(Consumer<RunInstancesRequest.Builder> options) {
        Instance launched = ec2.runInstances(r -> options.accept(r.instanceType("m5.xlarge").minCount(1).maxCount(1)))
                .instances().getFirst();
        String id = launched.instanceId();
        cleanup.register(() -> {
            ec2.modifyInstanceAttribute(r -> r.instanceId(id).disableApiStop(v -> v.value(false)));
            ec2.modifyInstanceAttribute(r -> r.instanceId(id).disableApiTermination(v -> v.value(false)));
            ec2.terminateInstances(r -> r.instanceIds(id));
        });
        return launched;
    }

    private Instance instance(String id) {
        return ec2.describeInstances(r -> r.instanceIds(id)).reservations().getFirst().instances().getFirst();
    }

    private String state(String id) {
        return instance(id).state().nameAsString();
    }

    private List<String> found(String filter, String value) {
        return ec2.describeInstances(r -> r.filters(f -> f.name(filter).values(value))).reservations().stream()
                .flatMap(reservation -> reservation.instances().stream()).map(Instance::instanceId).toList();
    }

    private DescribeInstanceAttributeResponse attribute(String id, InstanceAttributeName name) {
        return ec2.describeInstanceAttribute(r -> r.instanceId(id).attribute(name));
    }

    private boolean protectedFromTermination(String id) {
        return attribute(id, InstanceAttributeName.DISABLE_API_TERMINATION).disableApiTermination().value();
    }

    private boolean protectedFromStop(String id) {
        return attribute(id, InstanceAttributeName.DISABLE_API_STOP).disableApiStop().value();
    }

    private static void assertRefused(String code, Runnable call) {
        Ec2Exception refused = assertThrows(Ec2Exception.class, call::run);
        assertEquals(code, refused.awsErrorDetails().errorCode());
    }
}
