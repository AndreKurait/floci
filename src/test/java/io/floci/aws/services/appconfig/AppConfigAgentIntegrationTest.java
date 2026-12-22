package io.floci.aws.services.appconfig;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appconfig.AppConfigClient;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * What a function with the AWS AppConfig agent layer reads from {@code localhost:2772}: the deployed configuration of
 * its own account, with the agent's {@code flag} selection of a feature flag profile.
 */
@QuarkusTest
class AppConfigAgentIntegrationTest {

    private static final String FLAGS = """
            {"version":"1","flags":{"checkout":{"name":"checkout","attributes":{"color":{"constraints":{"type":"string"}}}},
              "beta":{"name":"beta"}},
             "values":{"checkout":{"enabled":true,"color":"blue"},"beta":{"enabled":false}}}
            """;

    @Inject
    AppConfigAgentRegistry registry;

    private AppConfigClient client;
    private String account;
    private String token;
    private final String name = "agent-" + UUID.randomUUID();
    private String application;

    @BeforeEach
    void deployFlagsAndAFreeformDocument() {
        account = Long.toString(ThreadLocalRandom.current().nextLong(780000000000L, 789999999999L));
        client = AwsTestClients.create(AppConfigClient.builder(), account, Region.US_EAST_1);
        application = client.createApplication(request -> request.name(name)).id();
        String environment = client.createEnvironment(request -> request.applicationId(application).name("prod")).id();
        String strategy = client.createDeploymentStrategy(request -> request.name(name)
                .deploymentDurationInMinutes(0).finalBakeTimeInMinutes(0).growthFactor(100.0F)
                .growthType("LINEAR").replicateTo("NONE")).id();
        deploy(environment, strategy, "flags", "AWS.AppConfig.FeatureFlags", FLAGS);
        deploy(environment, strategy, "settings", "AWS.Freeform", "{\"limit\":7}");
        token = registry.register(account, "us-east-1", null, null);
    }

    private void deploy(String environment, String strategy, String profileName, String type, String content) {
        String profile = client.createConfigurationProfile(request -> request.applicationId(application)
                .name(profileName).locationUri("hosted").type(type)).id();
        int version = client.createHostedConfigurationVersion(request -> request.applicationId(application)
                .configurationProfileId(profile).contentType("application/json")
                .content(SdkBytes.fromString(content, StandardCharsets.UTF_8))).versionNumber();
        client.startDeployment(request -> request.applicationId(application).environmentId(environment)
                .configurationProfileId(profile).configurationVersion(Integer.toString(version))
                .deploymentStrategyId(strategy));
    }

    @AfterEach
    void forgetTheFunction() {
        registry.unregister(token);
    }

    private String path(String profile) {
        return "/_floci/appconfig-agent/" + token + "/applications/" + name + "/environments/prod/configurations/" + profile;
    }

    @Test
    void aDeployedConfigurationIsReturnedAsStored() {
        given().when().get(path("settings")).then().statusCode(200)
                .contentType("application/json").body("limit", equalTo(7));
    }

    @Test
    void aFeatureFlagProfileGivesEveryFlagAndASingleFlagOnItsOwn() {
        given().when().get(path("flags")).then().statusCode(200)
                .body("checkout.enabled", equalTo(true)).body("checkout.color", equalTo("blue"))
                .body("beta.enabled", equalTo(false));
        given().when().get(path("flags") + "?flag=checkout").then().statusCode(200)
                .body("enabled", equalTo(true)).body("color", equalTo("blue"));
        given().when().get(path("flags") + "?flag=checkout&flag=beta").then().statusCode(200)
                .body("checkout.color", equalTo("blue")).body("beta.enabled", equalTo(false));
        given().when().get(path("flags") + "?flag=checkout%3Dcolor").then().statusCode(200)
                .body("color", equalTo("blue"));
    }

    @Test
    void anUnknownFlagOrConfigurationIsNotFound() {
        given().when().get(path("flags") + "?flag=missing").then().statusCode(404)
                .body(containsString("missing"));
        given().when().get(path("no-such-profile")).then().statusCode(404);
    }

    @Test
    void aTokenThatServesNoFunctionIsRefusedAndAnotherAccountsConfigurationIsNotReachable() {
        given().when().get("/_floci/appconfig-agent/" + "0".repeat(32) + "/applications/" + name
                + "/environments/prod/configurations/settings").then().statusCode(404);
        String otherAccount = registry.register("000000000000", "us-east-1", null, null);
        try {
            given().when().get("/_floci/appconfig-agent/" + otherAccount + "/applications/" + name
                    + "/environments/prod/configurations/settings").then().statusCode(404);
        } finally {
            registry.unregister(otherAccount);
        }
    }
}
