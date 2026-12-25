package io.floci.aws.services.autoscaling;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.AutoScalingException;

import java.net.URI;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Auto Scaling's {@code autoscaling:VPCZoneIdentifiers} key holds each subnet of a group's
 * {@code VPCZoneIdentifier}, which a request sends as one comma-separated string: a Deny on one subnet refuses a
 * request naming it among two, and a ForAllValues Allow over two subnets allows a request naming both and refuses one
 * naming a third. A member without a comma, and another string with one, are read as they were.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AutoScalingSubnetIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final Region REGION = Region.EU_CENTRAL_1;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void aDenyOnOneSubnetRefusesARequestNamingItAmongTwo() {
        String run = UUID.randomUUID().toString().substring(0, 8);
        String user = "scaling-subnet-" + run;
        AutoScalingClient admin = admin();
        String group = group(admin, run);
        AutoScalingClient caller = caller(user,
                "{\"Effect\":\"Allow\",\"Action\":\"autoscaling:*\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Deny\",\"Action\":\"autoscaling:CreateAutoScalingGroup\",\"Resource\":\"*\","
                + "\"Condition\":{\"ForAnyValue:StringEquals\":{\"autoscaling:VPCZoneIdentifiers\":[\"subnet-b\"]}}},"
                + "{\"Effect\":\"Deny\",\"Action\":\"autoscaling:UpdateAutoScalingGroup\",\"Resource\":\"*\","
                + "\"Condition\":{\"ForAnyValue:StringEquals\":{\"autoscaling:VPCZoneIdentifiers\":[\"subnet-b\"]}}}");

        AutoScalingException created = assertThrows(AutoScalingException.class, () -> caller
                .createAutoScalingGroup(r -> r.autoScalingGroupName("created-" + run)
                        .launchConfigurationName(group).minSize(0).maxSize(0)
                        .vpcZoneIdentifier("subnet-a,subnet-b")));
        assertEquals("AccessDenied", created.awsErrorDetails().errorCode(), created.getMessage());

        AutoScalingException updated = assertThrows(AutoScalingException.class, () -> caller
                .updateAutoScalingGroup(r -> r.autoScalingGroupName(group).vpcZoneIdentifier("subnet-a, subnet-b")));
        assertEquals("AccessDenied", updated.awsErrorDetails().errorCode(), updated.getMessage());

        assertNotAccessDenied(() -> caller.updateAutoScalingGroup(r -> r.autoScalingGroupName(group)
                .vpcZoneIdentifier("subnet-a")));
    }

    @Test
    void aForAllValuesAllowOverTwoSubnetsAllowsARequestNamingBothOnly() {
        String run = UUID.randomUUID().toString().substring(0, 8);
        String user = "scaling-zones-" + run;
        AutoScalingClient admin = admin();
        String group = group(admin, run);
        AutoScalingClient caller = caller(user,
                "{\"Effect\":\"Allow\",\"Action\":\"autoscaling:UpdateAutoScalingGroup\","
                + "\"Resource\":\"*\",\"Condition\":{\"ForAllValues:StringEquals\":{\"autoscaling:VPCZoneIdentifiers\":"
                + "[\"subnet-a\",\"subnet-b\"]}}}");

        assertNotAccessDenied(() -> caller.updateAutoScalingGroup(r -> r.autoScalingGroupName(group)
                .vpcZoneIdentifier("subnet-a,subnet-b")));
        AutoScalingException refused = assertThrows(AutoScalingException.class, () -> caller
                .updateAutoScalingGroup(r -> r.autoScalingGroupName(group).vpcZoneIdentifier("subnet-a,subnet-c")));
        assertEquals("AccessDenied", refused.awsErrorDetails().errorCode(), refused.getMessage());
    }

    @Test
    void aSingleSubnetAndAnotherStringWithACommaAreReadAsTheyWere() {
        String run = UUID.randomUUID().toString().substring(0, 8);
        String user = "scaling-plain-" + run;
        AutoScalingClient admin = admin();
        String group = group(admin, run);
        AutoScalingClient caller = caller(user,
                "{\"Effect\":\"Allow\",\"Action\":\"autoscaling:*\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Deny\",\"Action\":\"autoscaling:UpdateAutoScalingGroup\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"autoscaling:VPCZoneIdentifiers\":\"subnet-a\"}}}");

        AutoScalingException single = assertThrows(AutoScalingException.class, () -> caller
                .updateAutoScalingGroup(r -> r.autoScalingGroupName(group).vpcZoneIdentifier("subnet-a")));
        assertEquals("AccessDenied", single.awsErrorDetails().errorCode(), single.getMessage());
        assertNotAccessDenied(() -> caller.updateAutoScalingGroup(r -> r.autoScalingGroupName(group)
                .vpcZoneIdentifier("subnet-b")));

        String name = "named-" + run;
        AutoScalingClient named = caller(user + "-name", "{\"Effect\":\"Allow\",\"Action\":\"autoscaling:*\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Deny\",\"Action\":\"autoscaling:CreateAutoScalingGroup\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"autoscaling:LaunchConfigurationName\":\"x\"}}}");
        assertNotAccessDenied(() -> named.createAutoScalingGroup(r -> r.autoScalingGroupName(name)
                .launchConfigurationName("x,y").minSize(0).maxSize(0)));
    }

    private AutoScalingClient admin() {
        return AwsTestClients.create(AutoScalingClient.builder(), ACCOUNT, REGION, endpoint);
    }

    private String group(AutoScalingClient admin, String run) {
        String group = "subnet-" + run;
        admin.createLaunchConfiguration(r -> r.launchConfigurationName(group).imageId("ami-12345678")
                .instanceType("t3.micro"));
        cleanup.register(() -> admin.deleteLaunchConfiguration(r -> r.launchConfigurationName(group)));
        admin.createAutoScalingGroup(r -> r.autoScalingGroupName(group).launchConfigurationName(group)
                .minSize(0).maxSize(2).desiredCapacity(0).availabilityZones("eu-central-1a"));
        cleanup.register(() -> admin.deleteAutoScalingGroup(r -> r.autoScalingGroupName(group).forceDelete(true)));
        return group;
    }

    private AutoScalingClient caller(String user, String statements) {
        UserCredentials key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(),
                EnforcementFixtures.auth(ACCOUNT, "iam"), user);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), EnforcementFixtures.auth(ACCOUNT, "iam"), user, "scaling",
                EnforcementFixtures.policyOf(statements));
        return AwsTestClients.create(AutoScalingClient.builder(), key.accessKeyId(), key.secretAccessKey(), REGION,
                endpoint);
    }

    /** The call is allowed: whatever it then answers, IAM does not refuse it. */
    private static void assertNotAccessDenied(Runnable call) {
        try {
            call.run();
        } catch (AutoScalingException answered) {
            assertNotEquals("AccessDenied", answered.awsErrorDetails().errorCode(), answered.getMessage());
        }
    }
}
