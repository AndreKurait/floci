package io.floci.aws.services.appconfig;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appconfig.AppConfigClient;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Under IAM enforcement the AppConfig agent reads as the function's execution role session: a read needs
 * {@code appconfig:StartConfigurationSession} and then {@code appconfig:GetLatestConfiguration} on the configuration
 * the request names, decided by the session's own policies, and a refused read is answered 403 with nothing read.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AppConfigAgentEnforcementIntegrationTest {

    private static final String REGION = "us-east-1";

    @Inject
    AppConfigAgent agent;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI baseUri;

    private String account;
    private String name;
    private String application;
    private String environment;
    private String settings;
    private String other;

    @BeforeEach
    void deployTwoProfiles() {
        account = Long.toString(ThreadLocalRandom.current().nextLong(790000000000L, 799999999999L));
        name = "agent-iam-" + UUID.randomUUID();
        try (AppConfigClient client = AwsTestClients.create(AppConfigClient.builder(), account, Region.US_EAST_1)) {
            application = client.createApplication(request -> request.name(name)).id();
            environment = client.createEnvironment(request -> request.applicationId(application).name("prod")).id();
            String strategy = client.createDeploymentStrategy(request -> request.name(name)
                    .deploymentDurationInMinutes(0).finalBakeTimeInMinutes(0).growthFactor(100.0F)
                    .growthType("LINEAR").replicateTo("NONE")).id();
            settings = deploy(client, strategy, "settings", "{\"limit\":7}");
            other = deploy(client, strategy, "other", "{\"limit\":9}");
        }
    }

    private String deploy(AppConfigClient client, String strategy, String profileName, String content) {
        String profile = client.createConfigurationProfile(request -> request.applicationId(application)
                .name(profileName).locationUri("hosted").type("AWS.Freeform")).id();
        int version = client.createHostedConfigurationVersion(request -> request.applicationId(application)
                .configurationProfileId(profile).contentType("application/json")
                .content(SdkBytes.fromString(content, StandardCharsets.UTF_8))).versionNumber();
        client.startDeployment(request -> request.applicationId(application).environmentId(environment)
                .configurationProfileId(profile).configurationVersion(Integer.toString(version))
                .deploymentStrategyId(strategy));
        return profile;
    }

    @Test
    void aSessionAllowedBothActionsOnTheConfigurationReadsIt() {
        AppConfigAgent.Scope function = functionWith(policy(configuration(settings), "appconfig:StartConfigurationSession",
                "appconfig:GetLatestConfiguration"));

        assertReads(function, "settings", "{\"limit\":7}");
    }

    @Test
    void aSessionAllowedOnlyToGetTheLatestConfigurationIsRefusedWithNothingRead() {
        AppConfigAgent.Scope function = functionWith(policy(configuration(settings), "appconfig:GetLatestConfiguration"));

        assertRefused(function, "settings");
    }

    @Test
    void aSessionAllowedOnlyOnAnotherProfileIsRefused() {
        AppConfigAgent.Scope function = functionWith(policy(configuration(other), "appconfig:StartConfigurationSession",
                "appconfig:GetLatestConfiguration"));

        assertRefused(function, "settings");
        assertReads(function, "other", "{\"limit\":9}");
    }

    @Test
    void aSessionWhosePolicyIsRemovedIsRefused() {
        String roleName = "agent-" + UUID.randomUUID().toString().substring(0, 8);
        AppConfigAgent.Scope function = functionWith(roleName, policy(configuration(settings), "appconfig:StartConfigurationSession",
                "appconfig:GetLatestConfiguration"));
        assertReads(function, "settings", "{\"limit\":7}");

        EnforcementFixtures.query(baseUri.getPort(), EnforcementFixtures.auth(account, "iam"), "DeleteRolePolicy",
                "RoleName", roleName, "PolicyName", "p").statusCode(200);

        assertRefused(function, "settings");
    }

    @Test
    void aSessionWhoseRoleIsDeletedIsRefused() {
        String roleName = "agent-" + UUID.randomUUID().toString().substring(0, 8);
        AppConfigAgent.Scope function = functionWith(roleName, policy(configuration(settings), "appconfig:StartConfigurationSession",
                "appconfig:GetLatestConfiguration"));
        assertReads(function, "settings", "{\"limit\":7}");

        EnforcementFixtures.removeRole(baseUri.getPort(), EnforcementFixtures.auth(account, "iam"), roleName);

        assertRefused(function, "settings");
    }

    @Test
    void aFunctionWithNoExecutionRoleSessionIsRefusedBeforeAnyRead() {
        AppConfigAgent.Scope function = function(null);

        assertRefused(function, "settings");
    }

    private String configuration(String profile) {
        return "arn:aws:appconfig:" + REGION + ":" + account + ":application/" + application + "/environment/"
                + environment + "/configuration/" + profile;
    }

    private static String policy(String resource, String... actions) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["%s"],"Resource":"%s"}]}"""
                .formatted(String.join("\",\"", actions), resource);
    }

    private AppConfigAgent.Scope functionWith(String policy) {
        return functionWith("agent-" + UUID.randomUUID().toString().substring(0, 8), policy);
    }

    /** A function whose execution role {@code roleName} holds {@code policy}, in a session of it. */
    private AppConfigAgent.Scope functionWith(String roleName, String policy) {
        String roleArn = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), account, "/", roleName, policy);
        return function(EnforcementFixtures.assumeRole(baseUri.getPort(), account, roleArn).accessKeyId());
    }

    private AppConfigAgent.Scope function(String accessKeyId) {
        return new AppConfigAgent.Scope(account, REGION, "arn:aws:lambda:" + REGION + ":" + account + ":function:reader",
                accessKeyId);
    }

    private void assertReads(AppConfigAgent.Scope function, String profile, String expected) {
        AppConfigAgent.Answer answer = agent.get(function, name, "prod", profile, List.of(), null);
        assertEquals("200 " + expected, answer.status() + " " + new String(answer.body(), StandardCharsets.UTF_8));
    }

    private void assertRefused(AppConfigAgent.Scope function, String profile) {
        AppConfigAgent.Answer answer = agent.get(function, name, "prod", profile, List.of(), null);
        assertEquals("403 ", answer.status() + " " + new String(answer.body(), StandardCharsets.UTF_8));
    }
}
