package io.floci.aws.services.autoscaling;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.AutoScalingException;
import software.amazon.awssdk.services.autoscaling.model.LaunchTemplateOverrides;
import software.amazon.awssdk.services.autoscaling.model.MixedInstancesPolicy;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The Auto Scaling keys on what a group is made with, decided on from the group's own request, as the example policies of
 * the Amazon EC2 Auto Scaling user guide use them. The names in the requests need not exist: a request the policy lets
 * through is refused for that, and not by IAM.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AutoScalingGroupKeysIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final Region REGION = Region.EU_CENTRAL_1;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    private String run;

    @BeforeEach
    void name() {
        run = UUID.randomUUID().toString().substring(0, 8);
    }

    /** "only if a launch template and the version number of the launch template are specified" */
    @Test
    void aGroupIsMadeAndChangedOnlyWithANumberedVersionOfItsLaunchTemplate() {
        String numbered = "{\"Bool\":{\"autoscaling:LaunchTemplateVersionSpecified\":\"true\"}}";
        AutoScalingClient caller = caller(allow("*", null, "NotAction", "autoscaling:*"),
                allow("*", numbered, "Action", "autoscaling:CreateAutoScalingGroup",
                        "autoscaling:UpdateAutoScalingGroup"));

        for (String version : new String[]{null, "$Latest", "$Default"}) {
            assertAccessDenied(() -> create(caller, version));
            assertAccessDenied(() -> caller.updateAutoScalingGroup(r -> r.autoScalingGroupName("group-" + run)
                    .launchTemplate(t -> t.launchTemplateName("template-" + run).version(version))));
            assertAccessDenied(() -> create(caller, policy("1", version, "m5.large")));
        }
        assertAccessDenied(() -> caller.createAutoScalingGroup(r -> r.autoScalingGroupName("group-" + run)
                .launchConfigurationName("configuration-" + run).minSize(0).maxSize(0)
                .availabilityZones("eu-central-1a")));
        assertNotAccessDenied(() -> create(caller, "3"));
        assertNotAccessDenied(() -> create(caller, policy("1", "2", "m5.large")));
        assertNotAccessDenied(() -> caller.updateAutoScalingGroup(r -> r.autoScalingGroupName("group-" + run)
                .launchTemplate(t -> t.launchTemplateName("template-" + run).version("3"))));
    }

    /** What the policy allows as a numbered version makes no group of a launch configuration. */
    @Test
    void aVersionWithoutALaunchTemplateMakesNoGroup() {
        AutoScalingClient admin = AwsTestClients.create(AutoScalingClient.builder(), ACCOUNT, REGION, endpoint);
        String group = "group-" + run;
        admin.createLaunchConfiguration(r -> r.launchConfigurationName(group).imageId("ami-12345678")
                .instanceType("t3.micro"));
        cleanup.register(() -> admin.deleteLaunchConfiguration(r -> r.launchConfigurationName(group)));
        AutoScalingClient caller = caller(allow("*", null, "NotAction", "autoscaling:*"), allow("*",
                "{\"Bool\":{\"autoscaling:LaunchTemplateVersionSpecified\":\"true\"}}", "Action",
                "autoscaling:CreateAutoScalingGroup"));

        AutoScalingException refused = assertThrows(AutoScalingException.class, () -> caller.createAutoScalingGroup(
                r -> r.autoScalingGroupName(group).launchConfigurationName(group).launchTemplate(t -> t.version("3"))
                        .minSize(0).maxSize(0).availabilityZones("eu-central-1a")));

        assertEquals("ValidationError", refused.awsErrorDetails().errorCode(), refused.getMessage());
        assertEquals(List.of(), admin.describeAutoScalingGroups(r -> r.autoScalingGroupNames(group))
                .autoScalingGroups());
    }

    @Test
    void eachInstanceTypeOfAMixedInstancesPolicyIsDecidedOn() {
        AutoScalingClient caller = caller(allow("*", null, "Action", "*"), deny("autoscaling:CreateAutoScalingGroup",
                "{\"ForAnyValue:StringLike\":{\"autoscaling:InstanceTypes\":\"p*\"}}"));

        assertAccessDenied(() -> create(caller, policy("1", "1", "m5.large", "p5.48xlarge")));
        assertNotAccessDenied(() -> create(caller, policy("1", "1", "m5.large", "c5.large")));
    }

    @Test
    void theCapacityReservationsAGroupLaunchesIntoAreDecidedOn() {
        AutoScalingClient caller = caller(allow("*", null, "Action", "*"), deny("autoscaling:UpdateAutoScalingGroup",
                "{\"ForAnyValue:StringEquals\":{\"autoscaling:CapacityReservationIds\":\"cr-2\"}}"));

        assertAccessDenied(() -> reserve(caller, "cr-1", "cr-2"));
        assertNotAccessDenied(() -> reserve(caller, "cr-1"));
    }

    @Test
    void aForcedDeleteIsRefusedByThePolicyThatForbidsIt() {
        AutoScalingClient admin = AwsTestClients.create(AutoScalingClient.builder(), ACCOUNT, REGION, endpoint);
        String group = "group-" + run;
        admin.createLaunchConfiguration(r -> r.launchConfigurationName(group).imageId("ami-12345678")
                .instanceType("t3.micro"));
        cleanup.register(() -> admin.deleteLaunchConfiguration(r -> r.launchConfigurationName(group)));
        admin.createAutoScalingGroup(r -> r.autoScalingGroupName(group).launchConfigurationName(group).minSize(0)
                .maxSize(0).availabilityZones("eu-central-1a"));
        AutoScalingClient caller = caller(allow("*", null, "Action", "*"), deny("autoscaling:DeleteAutoScalingGroup",
                "{\"Bool\":{\"autoscaling:ForceDelete\":\"true\"}}"));

        assertAccessDenied(() -> caller.deleteAutoScalingGroup(r -> r.autoScalingGroupName(group).forceDelete(true)));
        caller.deleteAutoScalingGroup(r -> r.autoScalingGroupName(group));
    }

    private void create(AutoScalingClient caller, String version) {
        caller.createAutoScalingGroup(r -> r.autoScalingGroupName("group-" + run)
                .launchTemplate(t -> t.launchTemplateName("template-" + run).version(version)).minSize(0).maxSize(0)
                .availabilityZones("eu-central-1a"));
    }

    private void create(AutoScalingClient caller, MixedInstancesPolicy policy) {
        caller.createAutoScalingGroup(r -> r.autoScalingGroupName("group-" + run).mixedInstancesPolicy(policy)
                .minSize(0).maxSize(0).availabilityZones("eu-central-1a"));
    }

    /** A policy whose first override has a launch template of its own, at {@code other}. */
    private MixedInstancesPolicy policy(String version, String other, String... instanceTypes) {
        List<LaunchTemplateOverrides> overrides = Stream.of(instanceTypes).map(type -> LaunchTemplateOverrides.builder()
                .instanceType(type).applyMutation(override -> {
                    if (type.equals(instanceTypes[0])) {
                        override.launchTemplateSpecification(t -> t.launchTemplateName("other-" + run).version(other));
                    }
                }).build()).toList();
        return MixedInstancesPolicy.builder().launchTemplate(t -> t.launchTemplateSpecification(s -> s
                .launchTemplateName("template-" + run).version(version)).overrides(overrides)).build();
    }

    private void reserve(AutoScalingClient caller, String... reservations) {
        caller.updateAutoScalingGroup(r -> r.autoScalingGroupName("group-" + run).capacityReservationSpecification(
                s -> s.capacityReservationPreference("capacity-reservations-only")
                        .capacityReservationTarget(t -> t.capacityReservationIds(reservations))));
    }

    private AutoScalingClient caller(String... statements) {
        String user = "scaling-group-" + run;
        UserCredentials key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(),
                EnforcementFixtures.auth(ACCOUNT, "iam"), user);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), EnforcementFixtures.auth(ACCOUNT, "iam"), user, "scaling",
                EnforcementFixtures.policyOf(String.join(",", statements)));
        return AwsTestClients.create(AutoScalingClient.builder(), key.accessKeyId(), key.secretAccessKey(), REGION,
                endpoint);
    }

    private static String allow(String resource, String condition, String member, String... actions) {
        return "{\"Effect\":\"Allow\",\"" + member + "\":[\"" + String.join("\",\"", actions) + "\"],\"Resource\":\""
                + resource + "\"" + (condition == null ? "" : ",\"Condition\":" + condition) + "}";
    }

    private static String deny(String action, String condition) {
        return "{\"Effect\":\"Deny\",\"Action\":\"" + action + "\",\"Resource\":\"*\",\"Condition\":" + condition + "}";
    }

    private static void assertAccessDenied(Runnable call) {
        AutoScalingException refused = assertThrows(AutoScalingException.class, call::run);
        assertEquals("AccessDenied", refused.awsErrorDetails().errorCode(), refused.getMessage());
    }

    /** The call is allowed: whatever it then answers, IAM does not refuse it. */
    private static void assertNotAccessDenied(Runnable call) {
        try {
            call.run();
        } catch (AutoScalingException e) {
            assertNotEquals("AccessDenied", e.awsErrorDetails().errorCode(), e.getMessage());
        }
    }
}
