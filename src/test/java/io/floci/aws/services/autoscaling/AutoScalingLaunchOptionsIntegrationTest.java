package io.floci.aws.services.autoscaling;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.CreateAutoScalingGroupRequest;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.MonitoringState;
import software.amazon.awssdk.services.ec2.model.Tenancy;

import java.time.Duration;
import java.util.UUID;
import java.util.function.Consumer;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The options a group's instances get from its launch configuration or launch template. */
@QuarkusTest
class AutoScalingLaunchOptionsIntegrationTest {
    private static final String ACCOUNT = "555566668245";
    private static final Region REGION = Region.EU_WEST_1;

    @Inject
    AutoScalingReconciler reconciler;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = "launch-options-" + UUID.randomUUID();
    private Ec2Client ec2;
    private AutoScalingClient groups;

    @BeforeEach
    void clients() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, REGION);
        cleanup.register(ec2::close);
        groups = AwsTestClients.create(AutoScalingClient.builder(), ACCOUNT, REGION);
        cleanup.register(groups::close);
    }

    @Test
    void anInstanceHasTheOptionsOfTheLaunchConfiguration() {
        groups.createLaunchConfiguration(request -> request.launchConfigurationName(name).imageId("ami-12345678")
                .instanceType("m5.large").kernelId("aki-0a1b2c3d").ramdiskId("ari-0a1b2c3d").ebsOptimized(true)
                .placementTenancy("dedicated").instanceMonitoring(monitoring -> monitoring.enabled(false)));
        cleanup.register(() -> DeletedGroups.onceGone(() ->
                groups.deleteLaunchConfiguration(request -> request.launchConfigurationName(name))));

        Instance launched = launch(group -> group.launchConfigurationName(name));

        assertEquals("aki-0a1b2c3d", launched.kernelId());
        assertEquals("ari-0a1b2c3d", launched.ramdiskId());
        assertTrue(launched.ebsOptimized());
        assertEquals(Tenancy.DEDICATED, launched.placement().tenancy());
        assertEquals(MonitoringState.DISABLED, launched.monitoring().state());
    }

    @Test
    void anInstanceHasDetailedMonitoringUnlessTheLaunchConfigurationSaysOtherwise() {
        groups.createLaunchConfiguration(request -> request.launchConfigurationName(name).imageId("ami-12345678")
                .instanceType("m5.large"));
        cleanup.register(() -> DeletedGroups.onceGone(() ->
                groups.deleteLaunchConfiguration(request -> request.launchConfigurationName(name))));

        Instance launched = launch(group -> group.launchConfigurationName(name));

        assertEquals(MonitoringState.ENABLED, launched.monitoring().state());
        assertFalse(launched.ebsOptimized());
        assertEquals(Tenancy.DEFAULT, launched.placement().tenancy());
    }

    @Test
    void anInstanceHasTheOptionsOfTheLaunchTemplateAndItsProtectionDoesNotHoldTheGroupBack() {
        ec2.createLaunchTemplate(request -> request.launchTemplateName(name).launchTemplateData(data -> data
                .imageId("ami-12345678").instanceType("m5.large").kernelId("aki-0a1b2c3d").ebsOptimized(true)
                .disableApiTermination(true).disableApiStop(true).monitoring(monitoring -> monitoring.enabled(true))
                .maintenanceOptions(maintenance -> maintenance.autoRecovery("disabled"))));
        cleanup.register(() -> ec2.deleteLaunchTemplate(request -> request.launchTemplateName(name)));

        Instance launched = launch(group -> group.launchTemplate(template -> template.launchTemplateName(name)
                .version("1")));

        String id = launched.instanceId();
        assertEquals("aki-0a1b2c3d", launched.kernelId());
        assertTrue(launched.ebsOptimized());
        assertEquals(MonitoringState.ENABLED, launched.monitoring().state());
        assertEquals("disabled", launched.maintenanceOptions().autoRecoveryAsString());
        Ec2Exception refused = assertThrows(Ec2Exception.class,
                () -> ec2.terminateInstances(request -> request.instanceIds(id)));
        assertEquals("OperationNotPermitted", refused.awsErrorDetails().errorCode());

        groups.deleteAutoScalingGroup(request -> request.autoScalingGroupName(name).forceDelete(true));
        await().atMost(Duration.ofSeconds(30)).until(() -> ec2.describeInstances(request -> request.instanceIds(id))
                .reservations().getFirst().instances().getFirst().state().nameAsString(), "terminated"::equals);
    }

    /** The instance of a new group of one, launched from what {@code source} gives. */
    private Instance launch(Consumer<CreateAutoScalingGroupRequest.Builder> source) {
        String subnet = ec2.describeSubnets().subnets().getFirst().subnetId();
        groups.createAutoScalingGroup(request -> source.accept(request.autoScalingGroupName(name).minSize(1).maxSize(1)
                .vpcZoneIdentifier(subnet)));
        cleanup.register(() -> {
            if (!groups.describeAutoScalingGroups(request -> request.autoScalingGroupNames(name)).autoScalingGroups()
                    .isEmpty()) {
                groups.deleteAutoScalingGroup(request -> request.autoScalingGroupName(name).forceDelete(true));
            }
        });
        reconciler.reconcileAll();
        String id = await().atMost(Duration.ofSeconds(30)).until(() -> groups.describeAutoScalingGroups(request ->
                request.autoScalingGroupNames(name)).autoScalingGroups().getFirst().instances(),
                instances -> instances.size() == 1).getFirst().instanceId();
        return ec2.describeInstances(request -> request.instanceIds(id)).reservations().getFirst().instances()
                .getFirst();
    }
}
