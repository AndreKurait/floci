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
import software.amazon.awssdk.services.autoscaling.model.InstanceMetadataOptions;

import java.net.URI;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Auto Scaling's {@code autoscaling:MetadataHttpTokens} key holds the {@code HttpTokens} of a launch configuration's
 * {@code MetadataOptions}, {@code optional} or {@code required}: a Deny on {@code required} refuses the creation of a
 * launch configuration that requires tokens, and not one that does not.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AutoScalingMetadataIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final Region REGION = Region.EU_CENTRAL_1;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void aDenyOnTheMetadataTokensRefusesALaunchConfigurationRequiringThemOnly() {
        String run = UUID.randomUUID().toString().substring(0, 8);
        String user = "scaling-metadata-" + run;
        AutoScalingClient admin = AwsTestClients.create(AutoScalingClient.builder(), ACCOUNT, REGION, endpoint);
        UserCredentials key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(),
                EnforcementFixtures.auth(ACCOUNT, "iam"), user);
        AutoScalingClient caller = AwsTestClients.create(AutoScalingClient.builder(), key.accessKeyId(),
                key.secretAccessKey(), REGION, endpoint);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), EnforcementFixtures.auth(ACCOUNT, "iam"), user,
                "scaling", EnforcementFixtures.policyOf(
                        EnforcementFixtures.statement("Allow", "autoscaling:CreateLaunchConfiguration", "*") + ","
                        + "{\"Effect\":\"Deny\",\"Action\":\"autoscaling:CreateLaunchConfiguration\","
                        + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":"
                        + "{\"autoscaling:MetadataHttpTokens\":\"required\"}}}"));

        String refused = "metadata-required-" + run;
        Executable create = () -> caller.createLaunchConfiguration(r -> r.launchConfigurationName(refused)
                .imageId("ami-12345678").instanceType("t3.micro")
                .metadataOptions(InstanceMetadataOptions.builder().httpTokens("required").build()));
        AutoScalingException denial = assertThrows(AutoScalingException.class, create);
        assertEquals("AccessDenied", denial.awsErrorDetails().errorCode(), denial.getMessage());
        assertEquals(0, admin.describeLaunchConfigurations(r -> r.launchConfigurationNames(refused))
                .launchConfigurations().size());

        String allowed = "metadata-optional-" + run;
        caller.createLaunchConfiguration(r -> r.launchConfigurationName(allowed)
                .imageId("ami-12345678").instanceType("t3.micro")
                .metadataOptions(InstanceMetadataOptions.builder().httpTokens("optional").build()));
        cleanup.register(() -> admin.deleteLaunchConfiguration(r -> r.launchConfigurationName(allowed)));
        assertEquals(1, admin.describeLaunchConfigurations(r -> r.launchConfigurationNames(allowed))
                .launchConfigurations().size());
    }
}
