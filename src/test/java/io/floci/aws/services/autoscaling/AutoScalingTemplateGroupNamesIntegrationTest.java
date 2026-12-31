package io.floci.aws.services.autoscaling;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.AutoScalingException;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.GroupIdentifier;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceType;

import java.time.Duration;
import java.util.List;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A group whose launch template gives its security groups by name, which EC2 takes in the default VPC alone. */
@QuarkusTest
class AutoScalingTemplateGroupNamesIntegrationTest {
    private static final String ACCOUNT = "555566668175";
    private static final Region REGION = Region.US_WEST_2;
    private static final String GROUP = "template-names";
    private static final String REFUSED = "You must use a valid fully-formed launch template. ";

    @Inject
    AutoScalingReconciler reconciler;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void anInstanceGetsTheGroupsTheTemplateNamesAndASubnetIsRefused() {
        Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, REGION);
        cleanup.register(ec2::close);
        AutoScalingClient groups = AwsTestClients.create(AutoScalingClient.builder(), ACCOUNT, REGION);
        cleanup.register(groups::close);
        String web = ec2.createSecurityGroup(request -> request.groupName(GROUP).description(GROUP)).groupId();
        cleanup.register(() -> DeletedGroups.onceGone(() -> ec2.deleteSecurityGroup(request -> request.groupId(web))));
        String template = ec2.createLaunchTemplate(request -> request.launchTemplateName(GROUP)
                .launchTemplateData(data -> data.imageId("ami-12345678").instanceType(InstanceType.T3_SMALL)
                        .securityGroups(GROUP))).launchTemplate().launchTemplateId();
        cleanup.register(() -> ec2.deleteLaunchTemplate(request -> request.launchTemplateId(template)));
        ec2.createLaunchTemplateVersion(request -> request.launchTemplateId(template).sourceVersion("1")
                .launchTemplateData(data -> data.securityGroups("template-names-missing")));
        String subnet = ec2.describeSubnets(request -> request.filters(filter -> filter.name("default-for-az")
                .values("true"))).subnets().getFirst().subnetId();

        assertRefused("The parameter groupName cannot be used with the parameter subnet", () ->
                create(groups, template, "1", null, subnet));
        assertRefused("The security group 'template-names-missing' does not exist in default VPC", () ->
                create(groups, template, "2", "us-west-2a", null));
        create(groups, template, "1", "us-west-2a", null);
        cleanup.register(() -> groups.deleteAutoScalingGroup(request -> request.autoScalingGroupName(GROUP)
                .forceDelete(true)));
        assertRefused("The parameter groupName cannot be used with the parameter subnet", () -> groups
                .updateAutoScalingGroup(request -> request.autoScalingGroupName(GROUP).vpcZoneIdentifier(subnet)));
        reconciler.reconcileAll();

        Instance launched = await().atMost(Duration.ofSeconds(30)).until(() -> ec2.describeInstances(request -> request
                .filters(filter -> filter.name("tag:aws:autoscaling:groupName").values(GROUP))).reservations().stream()
                .flatMap(each -> each.instances().stream()).toList(), each -> each.size() == 1).getFirst();
        assertEquals(List.of(web), launched.securityGroups().stream().map(GroupIdentifier::groupId).toList());
    }

    private static void create(AutoScalingClient groups, String template, String version, String zone, String subnet) {
        groups.createAutoScalingGroup(request -> request.autoScalingGroupName(GROUP).minSize(1).maxSize(1)
                .availabilityZones(zone == null ? List.of() : List.of(zone)).vpcZoneIdentifier(subnet)
                .launchTemplate(launch -> launch.launchTemplateId(template).version(version)));
    }

    private static void assertRefused(String reason, Runnable call) {
        String message = assertThrows(AutoScalingException.class, call::run).awsErrorDetails().errorMessage();
        assertEquals(REFUSED + reason, message.substring(0, Math.min(message.length(),
                REFUSED.length() + reason.length())));
    }
}
