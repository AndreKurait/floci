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
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.AutoScalingException;

import java.net.URI;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Auto Scaling's {@code autoscaling:ImageId} key holds the image a launch configuration is created with: a Deny on that
 * image refuses the creation of a launch configuration with it, and no other.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AutoScalingImageIdIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final Region REGION = Region.EU_CENTRAL_1;
    private static final String DENIED_IMAGE = "ami-12345678";
    private static final String OTHER_IMAGE = "ami-87654321";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void aDenyOnTheImageIdRefusesALaunchConfigurationOfThatImageOnly() {
        String run = UUID.randomUUID().toString().substring(0, 8);
        String user = "scaling-image-" + run;
        AutoScalingClient admin = AwsTestClients.create(AutoScalingClient.builder(), ACCOUNT, REGION, endpoint);
        UserCredentials key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(),
                EnforcementFixtures.auth(ACCOUNT, "iam"), user);
        AutoScalingClient caller = AwsTestClients.create(AutoScalingClient.builder(), key.accessKeyId(),
                key.secretAccessKey(), REGION, endpoint);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), EnforcementFixtures.auth(ACCOUNT, "iam"), user,
                "scaling", EnforcementFixtures.policyOf(
                        EnforcementFixtures.statement("Allow", "autoscaling:CreateLaunchConfiguration", "*") + ","
                        + "{\"Effect\":\"Deny\",\"Action\":\"autoscaling:CreateLaunchConfiguration\","
                        + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"autoscaling:ImageId\":\""
                        + DENIED_IMAGE + "\"}}}"));

        String refused = "image-denied-" + run;
        Executable create = () -> caller.createLaunchConfiguration(r -> r.launchConfigurationName(refused)
                .imageId(DENIED_IMAGE).instanceType("t3.micro"));
        AutoScalingException denial = assertThrows(AutoScalingException.class, create);
        assertEquals("AccessDenied", denial.awsErrorDetails().errorCode(), denial.getMessage());
        assertEquals(0, admin.describeLaunchConfigurations(r -> r.launchConfigurationNames(refused))
                .launchConfigurations().size());

        String allowed = "image-allowed-" + run;
        caller.createLaunchConfiguration(r -> r.launchConfigurationName(allowed)
                .imageId(OTHER_IMAGE).instanceType("t3.micro"));
        cleanup.register(() -> admin.deleteLaunchConfiguration(r -> r.launchConfigurationName(allowed)));
        assertEquals(OTHER_IMAGE, admin.describeLaunchConfigurations(r -> r.launchConfigurationNames(allowed))
                .launchConfigurations().getFirst().imageId());
    }
}
