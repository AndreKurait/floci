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
import software.amazon.awssdk.services.autoscaling.model.TrafficSourceIdentifier;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Auto Scaling's {@code autoscaling:TrafficSourceIdentifiers} key holds the identifier of each traffic source a request
 * attaches: a Deny on one identifier refuses the attachment of that traffic source, and an attachment of another
 * traffic source is not refused by it.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AutoScalingTrafficSourceIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final Region REGION = Region.EU_CENTRAL_1;
    private static final String DENIED = "arn:aws:elasticloadbalancing:eu-central-1:" + ACCOUNT
            + ":targetgroup/denied/1234567890123456";
    private static final String OTHER = "arn:aws:elasticloadbalancing:eu-central-1:" + ACCOUNT
            + ":targetgroup/other/1234567890123456";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void aDenyOnATrafficSourceIdentifierRefusesThatAttachmentOnly() {
        String run = UUID.randomUUID().toString().substring(0, 8);
        String user = "scaling-traffic-" + run;
        String group = "traffic-" + run;
        AutoScalingClient admin = AwsTestClients.create(AutoScalingClient.builder(), ACCOUNT, REGION, endpoint);
        admin.createLaunchConfiguration(r -> r.launchConfigurationName(group).imageId("ami-12345678")
                .instanceType("t3.micro"));
        cleanup.register(() -> admin.deleteLaunchConfiguration(r -> r.launchConfigurationName(group)));
        admin.createAutoScalingGroup(r -> r.autoScalingGroupName(group).launchConfigurationName(group)
                .minSize(0).maxSize(2).desiredCapacity(0).availabilityZones("eu-central-1a"));
        cleanup.register(() -> admin.deleteAutoScalingGroup(r -> r.autoScalingGroupName(group).forceDelete(true)));

        UserCredentials key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(),
                EnforcementFixtures.auth(ACCOUNT, "iam"), user);
        AutoScalingClient caller = AwsTestClients.create(AutoScalingClient.builder(), key.accessKeyId(),
                key.secretAccessKey(), REGION, endpoint);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), EnforcementFixtures.auth(ACCOUNT, "iam"), user,
                "scaling", EnforcementFixtures.policyOf(
                        EnforcementFixtures.statement("Allow", "autoscaling:AttachTrafficSources", "*") + ","
                        + "{\"Effect\":\"Deny\",\"Action\":\"autoscaling:AttachTrafficSources\",\"Resource\":\"*\","
                        + "\"Condition\":{\"ForAnyValue:StringEquals\":{\"autoscaling:TrafficSourceIdentifiers\":"
                        + "[\"" + DENIED + "\"]}}}"));

        AutoScalingException denial = assertThrows(AutoScalingException.class, () -> caller.attachTrafficSources(
                r -> r.autoScalingGroupName(group).trafficSources(List.of(traffic(DENIED)))));
        assertEquals("AccessDenied", denial.awsErrorDetails().errorCode(), denial.getMessage());

        try {
            caller.attachTrafficSources(r -> r.autoScalingGroupName(group).trafficSources(List.of(traffic(OTHER))));
        } catch (AutoScalingException refused) {
            assertNotEquals("AccessDenied", refused.awsErrorDetails().errorCode(), refused.getMessage());
        }
    }

    private static TrafficSourceIdentifier traffic(String identifier) {
        return TrafficSourceIdentifier.builder().identifier(identifier).type("elbv2").build();
    }
}
