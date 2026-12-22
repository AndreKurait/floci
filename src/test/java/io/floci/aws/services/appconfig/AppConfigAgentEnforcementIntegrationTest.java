package io.floci.aws.services.appconfig;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appconfig.AppConfigClient;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.equalTo;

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
    AppConfigAgentRegistry registry;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI baseUri;

    private final List<String> tokens = new ArrayList<>();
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

    @AfterEach
    void forgetTheFunctions() {
        tokens.forEach(registry::unregister);
    }

    @Test
    void aSessionAllowedBothActionsOnTheConfigurationReadsIt() {
        String token = agentFor(policy(configuration(settings), "appconfig:StartConfigurationSession",
                "appconfig:GetLatestConfiguration"));

        get(token, "settings").statusCode(200).body("limit", equalTo(7));
    }

    @Test
    void aSessionAllowedOnlyToGetTheLatestConfigurationIsRefusedWithNothingRead() {
        String token = agentFor(policy(configuration(settings), "appconfig:GetLatestConfiguration"));

        get(token, "settings").statusCode(403).body(emptyString());
    }

    @Test
    void aSessionAllowedOnlyOnAnotherProfileIsRefused() {
        String token = agentFor(policy(configuration(other), "appconfig:StartConfigurationSession",
                "appconfig:GetLatestConfiguration"));

        get(token, "settings").statusCode(403).body(emptyString());
        get(token, "other").statusCode(200).body("limit", equalTo(9));
    }

    @Test
    void aSessionWhosePolicyIsRemovedIsRefused() {
        String roleName = "agent-" + UUID.randomUUID().toString().substring(0, 8);
        String token = agentFor(roleName, policy(configuration(settings), "appconfig:StartConfigurationSession",
                "appconfig:GetLatestConfiguration"));
        get(token, "settings").statusCode(200);

        EnforcementFixtures.query(baseUri.getPort(), EnforcementFixtures.auth(account, "iam"), "DeleteRolePolicy",
                "RoleName", roleName, "PolicyName", "p").statusCode(200);

        get(token, "settings").statusCode(403).body(emptyString());
    }

    @Test
    void aSessionWhoseRoleIsDeletedIsRefused() {
        String roleName = "agent-" + UUID.randomUUID().toString().substring(0, 8);
        String token = agentFor(roleName, policy(configuration(settings), "appconfig:StartConfigurationSession",
                "appconfig:GetLatestConfiguration"));
        get(token, "settings").statusCode(200);

        EnforcementFixtures.removeRole(baseUri.getPort(), EnforcementFixtures.auth(account, "iam"), roleName);

        get(token, "settings").statusCode(403).body(emptyString());
    }

    @Test
    void aFunctionWithNoExecutionRoleSessionIsRefusedBeforeAnyRead() {
        String token = register(null);

        get(token, "settings").statusCode(403).body(emptyString());
    }

    @Test
    void aTokenThatServesNoFunctionIsNotFound() {
        given().when().get("/_floci/appconfig-agent/" + "0".repeat(32) + "/applications/" + name
                + "/environments/prod/configurations/settings").then().statusCode(404);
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

    private String agentFor(String policy) {
        return agentFor("agent-" + UUID.randomUUID().toString().substring(0, 8), policy);
    }

    /** The token of a function whose execution role {@code roleName} holds {@code policy}, in a session of it. */
    private String agentFor(String roleName, String policy) {
        String roleArn = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), account, "/", roleName, policy);
        return register(EnforcementFixtures.assumeRole(baseUri.getPort(), account, roleArn).accessKeyId());
    }

    private String register(String accessKeyId) {
        String token = registry.register(account, REGION,
                "arn:aws:lambda:" + REGION + ":" + account + ":function:reader", accessKeyId);
        tokens.add(token);
        return token;
    }

    private ValidatableResponse get(String token, String profile) {
        return given().when().get("/_floci/appconfig-agent/" + token + "/applications/" + name
                + "/environments/prod/configurations/" + profile).then();
    }
}
