package io.floci.aws.services.autoscaling;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.AutoScalingException;
import software.amazon.awssdk.services.autoscaling.model.Tag;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Auto Scaling's operations are checked on the group or launch configuration they act on, which the Service
 * Authorization Reference names by an id Auto Scaling mints and the name a request gives:
 * {@code autoScalingGroup:<id>:autoScalingGroupName/<name>}.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AutoScalingResourceIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final Region REGION = Region.EU_CENTRAL_1;
    private static final String ARNS = "arn:aws:autoscaling:eu-central-1:" + ACCOUNT + ":";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    AutoScalingReconciler reconciler;

    private final String run = UUID.randomUUID().toString().substring(0, 8);
    private final String own = "own-" + run;
    private final String other = "other-" + run;
    private final String user = "scaling-" + run;
    private AutoScalingClient admin;
    private AutoScalingClient caller;

    @BeforeEach
    void createAUserAndTwoGroups() {
        admin = AwsTestClients.create(AutoScalingClient.builder(), ACCOUNT, REGION, endpoint);
        UserCredentials key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam(), user);
        caller = AwsTestClients.create(AutoScalingClient.builder(), key.accessKeyId(), key.secretAccessKey(), REGION,
                endpoint);
        for (String name : List.of(own, other)) {
            admin.createLaunchConfiguration(r -> r.launchConfigurationName(name).imageId("ami-12345678")
                    .instanceType("t3.micro"));
            cleanup.register(() -> quietly(() -> admin.deleteLaunchConfiguration(r -> r.launchConfigurationName(name))));
            group(admin, name);
        }
        policy(allow("autoScalingGroup:*:autoScalingGroupName/own-*") + ","
                + allow("launchConfiguration:*:launchConfigurationName/own-*"));
    }

    @Test
    void aGroupAndALaunchConfigurationAreCheckedByTheNameTheRequestGives() {
        refused(() -> caller.updateAutoScalingGroup(r -> r.autoScalingGroupName(other).maxSize(4)));
        refused(() -> caller.deleteAutoScalingGroup(r -> r.autoScalingGroupName(other).forceDelete(true)));
        refused(() -> caller.deleteLaunchConfiguration(r -> r.launchConfigurationName(other)));
        refused(() -> group(caller, other + "-new"));
        group(caller, own + "-new");
        caller.updateAutoScalingGroup(r -> r.autoScalingGroupName(own).maxSize(4));

        // The id of a stored group is its own, so a statement naming that one group by its whole ARN applies.
        String arn = admin.describeAutoScalingGroups(r -> r.autoScalingGroupNames(own)).autoScalingGroups().getFirst()
                .autoScalingGroupARN();
        policy("{\"Effect\":\"Allow\",\"Action\":\"autoscaling:*\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Deny\",\"Action\":\"autoscaling:Delete*\",\"Resource\":\"" + arn + "\"}");
        refused(() -> caller.deleteAutoScalingGroup(r -> r.autoScalingGroupName(own).forceDelete(true)));
        caller.deleteAutoScalingGroup(r -> r.autoScalingGroupName(other).forceDelete(true));
        DeletedGroups.onceGone(() -> caller.deleteLaunchConfiguration(r -> r.launchConfigurationName(other)));
    }

    @Test
    void aTagCallIsCheckedOnEveryGroupItsTagsName() {
        Tag owned = tag(own);
        refused(() -> caller.createOrUpdateTags(r -> r.tags(owned, tag(other))));
        refused(() -> caller.deleteTags(r -> r.tags(tag(other))));
        caller.createOrUpdateTags(r -> r.tags(owned));

        // The tag it stored is the group's own, which a tag condition reads.
        policy("{\"Effect\":\"Allow\",\"Action\":\"autoscaling:*\",\"Resource\":\"*\",\"Condition\":"
                + "{\"StringEquals\":{\"autoscaling:ResourceTag/team\":\"blue\"}}}");
        refused(() -> caller.setDesiredCapacity(r -> r.autoScalingGroupName(other).desiredCapacity(0)));
        caller.setDesiredCapacity(r -> r.autoScalingGroupName(own).desiredCapacity(0));
    }

    @Test
    void aPolicyNamedWithoutItsGroupIsCheckedOnEachGroupItIsOn() {
        String ownPolicy = scalingPolicy(own);
        String otherPolicy = scalingPolicy(other);
        refused(() -> caller.deletePolicy(r -> r.policyName(otherPolicy)));
        refused(() -> caller.deletePolicy(r -> r.policyName("scale-out")));
        assertEquals(2, admin.describePolicies(r -> r.policyNames("scale-out")).scalingPolicies().stream()
                .filter(held -> List.of(own, other).contains(held.autoScalingGroupName())).count());
        caller.deletePolicy(r -> r.policyName(ownPolicy));
        assertEquals(List.of(), admin.describePolicies(r -> r.autoScalingGroupName(own)).scalingPolicies());
    }

    @Test
    void aPolicyNamedWithItsGroupIsCheckedOnThatGroupAlone() {
        scalingPolicy(own);
        scalingPolicy(other);
        refused(() -> caller.deletePolicy(r -> r.autoScalingGroupName(other).policyName("scale-out")));
        caller.deletePolicy(r -> r.autoScalingGroupName(own).policyName("scale-out"));
        assertEquals(List.of(), admin.describePolicies(r -> r.autoScalingGroupName(own)).scalingPolicies());
        assertEquals(1, admin.describePolicies(r -> r.autoScalingGroupName(other)).scalingPolicies().size());
    }

    @Test
    void anInstanceIsCheckedOnTheGroupItIsInWhateverGroupTheRequestNames() {
        String ownInstance = instance(own);
        String otherInstance = instance(other);
        refused(() -> caller.setInstanceHealth(r -> r.instanceId(otherInstance).healthStatus("Unhealthy")));
        refused(() -> caller.terminateInstanceInAutoScalingGroup(r -> r.instanceId(otherInstance)
                .shouldDecrementDesiredCapacity(true)));
        refused(() -> caller.terminateInstanceInAutoScalingGroup(r -> r.instanceId(otherInstance)
                .autoScalingGroupName(own).shouldDecrementDesiredCapacity(true)));
        caller.setInstanceHealth(r -> r.instanceId(ownInstance).healthStatus("Healthy"));
        caller.terminateInstanceInAutoScalingGroup(r -> r.instanceId(ownInstance).shouldDecrementDesiredCapacity(true));
    }

    private void group(AutoScalingClient client, String name) {
        client.createAutoScalingGroup(r -> r.autoScalingGroupName(name)
                .launchConfigurationName(name.startsWith("own-") ? own : other).minSize(0).maxSize(2).desiredCapacity(0)
                .availabilityZones("eu-central-1a"));
        cleanup.register(() -> quietly(() -> admin.deleteAutoScalingGroup(r -> r.autoScalingGroupName(name)
                .forceDelete(true))));
    }

    private String scalingPolicy(String group) {
        return admin.putScalingPolicy(r -> r.autoScalingGroupName(group).policyName("scale-out")
                .adjustmentType("ChangeInCapacity").scalingAdjustment(1)).policyARN();
    }

    private String instance(String group) {
        admin.setDesiredCapacity(r -> r.autoScalingGroupName(group).desiredCapacity(1));
        reconciler.reconcileAll();
        return admin.describeAutoScalingGroups(r -> r.autoScalingGroupNames(group)).autoScalingGroups().getFirst()
                .instances().getFirst().instanceId();
    }

    private static Tag tag(String group) {
        return Tag.builder().resourceId(group).resourceType("auto-scaling-group").key("team").value("blue")
                .propagateAtLaunch(false).build();
    }

    private static String allow(String resource) {
        return "{\"Effect\":\"Allow\",\"Action\":\"autoscaling:*\",\"Resource\":\"" + ARNS + resource + "\"}";
    }

    private void policy(String statements) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam(), user, "scaling",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}");
    }

    private static String iam() {
        return EnforcementFixtures.auth(ACCOUNT, "iam");
    }

    private static void refused(Executable call) {
        AutoScalingException refusal = assertThrows(AutoScalingException.class, call);
        assertEquals("AccessDenied", refusal.awsErrorDetails().errorCode(), refusal.getMessage());
    }

    private static void quietly(Runnable removal) {
        try {
            removal.run();
        } catch (AutoScalingException absent) {
            // The test deleted it.
        }
    }
}
