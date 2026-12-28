package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appconfig.AppConfigClient;
import software.amazon.awssdk.services.appconfig.model.GetDeploymentResponse;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * AppConfig uses the customer managed keys of a stack's hosted version and deployment as who the stack acts as: its
 * service role, or the caller of the operation without one.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationAppConfigKeyIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String APPCONFIG = allow("appconfig:*");

    // Catches: a stack that writes or deploys a version under a key neither its role nor its caller may use.
    @Test
    void aStacksVersionAndDeploymentUnderAKeyNeedTheRightToUseTheKey() {
        String versionKey = key("version");
        String deploymentKey = key("deployment");
        try (AppConfigClient appconfig = AwsTestClients.create(AppConfigClient.builder(), account, Region.US_EAST_1)) {
            String application = appconfig.createApplication(request -> request.name(stack)).id();
            String environment = appconfig.createEnvironment(request -> request.applicationId(application)
                    .name("prod")).id();
            String profile = appconfig.createConfigurationProfile(request -> request.applicationId(application)
                    .name("settings").locationUri("hosted").kmsKeyIdentifier(versionKey)).id();
            String strategy = appconfig.createDeploymentStrategy(request -> request.name(stack)
                    .deploymentDurationInMinutes(0).finalBakeTimeInMinutes(0).growthFactor(100.0F)
                    .growthType("LINEAR").replicateTo("NONE")).id();
            String template = """
                    {"Resources": {
                      "Version": {"Type": "AWS::AppConfig::HostedConfigurationVersion", "Properties": {
                        "ApplicationId": "%1$s", "ConfigurationProfileId": "%2$s", "Content": "one",
                        "ContentType": "text/plain"}},
                      "Deployment": {"Type": "AWS::AppConfig::Deployment", "Properties": {
                        "ApplicationId": "%1$s", "EnvironmentId": "%3$s", "ConfigurationProfileId": "%2$s",
                        "ConfigurationVersion": {"Ref": "Version"}, "DeploymentStrategyId": "%4$s",
                        "KmsKeyIdentifier": "%5$s"}}}}""".formatted(application, profile, environment, strategy,
                        deploymentKey);
            String writes = statement("Allow", List.of("kms:GenerateDataKey", "kms:Decrypt"), versionKey);

            refused(caller(STACKS_ONLY, APPCONFIG), template, "kms:GenerateDataKey on resource: " + versionKey);
            refused(caller(STACKS_ONLY, APPCONFIG, writes), template,
                    "kms:GenerateDataKey on resource: " + deploymentKey);

            String role = serviceRole("stack", String.join(",", APPCONFIG, writes,
                    statement("Allow", "kms:GenerateDataKey", deploymentKey)));
            createAs(root, template, role);
            assertEquals("CREATE_COMPLETE", terminal());
            GetDeploymentResponse deployed = appconfig.getDeployment(request -> request.applicationId(application)
                    .environmentId(environment).deploymentNumber(1));
            assertEquals(List.of(deploymentKey, "COMPLETE"),
                    List.of(deployed.kmsKeyArn(), deployed.stateAsString()));
        }
    }

    private void refused(Map<String, String> caller, String template, String reason) {
        createAs(caller, template, null);
        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), containsString(reason));
        deleteStack(root);
    }

    private String key(String name) {
        return EnforcementFixtures.createKmsKeyNamed(port(), auth(account, "kms"), "alias/" + name + "-" + suffix);
    }
}
