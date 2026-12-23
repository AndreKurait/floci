package io.floci.aws.services.autoscaling;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.Activity;
import software.amazon.awssdk.services.autoscaling.model.Instance;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.ec2.model.Volume;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.GrantOperation;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * "Your KMS keys must have a key policy that allows Amazon EC2 Auto Scaling to launch instances with Amazon EBS volumes
 * encrypted with a customer managed key": a group's launches use the keys of their volumes as its service-linked role.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class AutoScalingEbsKeyIamIntegrationTest {

    private static final Region REGION = Region.EU_WEST_2;
    private static final String DEFAULT_ROLE = "arn:aws:iam::000000000000:role/aws-service-role/autoscaling.amazonaws.com"
            + "/AWSServiceRoleForAutoScaling";
    private static final String REFUSED = "Client.InternalError: Client error on launch. Launching EC2 instance failed.";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    AutoScalingReconciler reconciler;

    private AutoScalingClient autoScaling;
    private Ec2Client ec2;
    private IamClient iam;
    private KmsClient kms;
    private String key;
    private String template;

    @BeforeEach
    void createATemplateMappingAnEncryptedVolume() {
        autoScaling = AwsTestClients.create(AutoScalingClient.builder(), "test", REGION, endpoint);
        ec2 = AwsTestClients.create(Ec2Client.builder(), "test", REGION, endpoint);
        iam = AwsTestClients.create(IamClient.builder(), "test", REGION, endpoint);
        kms = AwsTestClients.create(KmsClient.builder(), "test", REGION, endpoint);
        key = kms.createKey().keyMetadata().arn();
        template = ec2.createLaunchTemplate(r -> r.launchTemplateName("ebs-key-" + UUID.randomUUID())
                .launchTemplateData(d -> d.imageId("ami-12345678").instanceType(InstanceType.T3_MICRO)
                        .blockDeviceMappings(b -> b.deviceName("/dev/sdf").ebs(e -> e.volumeSize(1).encrypted(true)
                                .kmsKeyId(key))))).launchTemplate().launchTemplateId();
        cleanup.register(() -> ec2.deleteLaunchTemplate(r -> r.launchTemplateId(template)));
    }

    @AfterEach
    void leaveNoGroupBehind() {
        autoScaling.describeAutoScalingGroups().autoScalingGroups().stream()
                .filter(group -> group.launchTemplate() != null
                        && template.equals(group.launchTemplate().launchTemplateId()))
                .forEach(group -> autoScaling.deleteAutoScalingGroup(r -> r
                        .autoScalingGroupName(group.autoScalingGroupName()).forceDelete(true)));
    }

    @Test
    void aGroupLaunchesOnceItsServiceLinkedRoleMayUseTheKey() {
        String group = group(null);
        assertRefused(group);

        grantTo(DEFAULT_ROLE);
        reconciler.reconcileAll();
        assertLaunched(group);
    }

    @Test
    void aGroupWithItsOwnRoleNeedsTheKeyAsThatRole() {
        String own = iam.createServiceLinkedRole(r -> r.awsServiceName("autoscaling.amazonaws.com")
                .customSuffix("keys" + UUID.randomUUID().toString().substring(0, 8))).role().arn();
        cleanup.register(() -> iam.deleteServiceLinkedRole(r -> r.roleName(own.substring(own.lastIndexOf('/') + 1))));
        String group = group(own);
        // The default role's use of the key, made before it is granted, is not this group's.
        assertRefused(group(DEFAULT_ROLE));
        grantTo(DEFAULT_ROLE);
        reconciler.reconcileAll();
        assertRefused(group);

        grantTo(own);
        reconciler.reconcileAll();
        assertLaunched(group);
    }

    private String group(String role) {
        String name = "ebs-key-" + UUID.randomUUID();
        autoScaling.createAutoScalingGroup(r -> r.autoScalingGroupName(name).minSize(1).maxSize(1)
                .availabilityZones("eu-west-2a").serviceLinkedRoleARN(role)
                .launchTemplate(t -> t.launchTemplateId(template).version("$Latest")));
        reconciler.reconcileAll();
        return name;
    }

    private void grantTo(String role) {
        // Decrypt is for the instance: the role can grant it only what it was granted itself.
        kms.createGrant(r -> r.keyId(key).granteePrincipal(role).operations(GrantOperation.CREATE_GRANT,
                GrantOperation.DECRYPT, GrantOperation.GENERATE_DATA_KEY_WITHOUT_PLAINTEXT));
    }

    private void assertRefused(String group) {
        assertEquals(List.of(), instances(group));
        Activity activity = autoScaling.describeScalingActivities(r -> r.autoScalingGroupName(group)).activities()
                .getFirst();
        assertEquals("Failed", activity.statusCodeAsString());
        assertEquals(REFUSED, activity.statusMessage());
    }

    private void assertLaunched(String group) {
        List<Instance> instances = instances(group);
        assertEquals(1, instances.size());
        assertEquals(List.of(key), ec2.describeVolumes(r -> r.filters(
                f -> f.name("attachment.instance-id").values(instances.getFirst().instanceId()),
                f -> f.name("encrypted").values("true"))).volumes().stream().map(Volume::kmsKeyId).toList());
    }

    private List<Instance> instances(String group) {
        return autoScaling.describeAutoScalingGroups(r -> r.autoScalingGroupNames(group)).autoScalingGroups().getFirst()
                .instances();
    }
}
