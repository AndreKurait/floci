package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appconfig.AppConfigClient;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
    AppConfigAgent agent;

    private AppConfigClient client;
    private String account;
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

    private AppConfigAgent.Answer get(String functionAccount, String profile, String... flags) {
        return agent.get(new AppConfigAgent.Scope(functionAccount, "us-east-1", null, null), name, "prod", profile,
                List.of(flags), null);
    }

    /** What a function of another account, which holds none of these configurations, reads with {@code variables}. */
    private String readElsewhere(String profile, Map<String, String> variables) {
        AppConfigAgent.Answer answer = agent.get(new AppConfigAgent.Scope("000000000000", "us-east-1", null, null,
                variables), name, "prod", profile, List.of(), null);
        return answer.status() + (answer.status() == 200 ? " " + new String(answer.body(), StandardCharsets.UTF_8) : "");
    }

    private JsonNode read(String profile, String... flags) {
        AppConfigAgent.Answer answer = get(account, profile, flags);
        String body = new String(answer.body(), StandardCharsets.UTF_8);
        assertEquals(200, answer.status(), body);
        assertEquals(Map.of("Content-Type", "application/json", "Configuration-Version", "1"), answer.headers());
        return JacksonConfig.jsonMapper().readTree(body);
    }

    @Test
    void aDeployedConfigurationIsReturnedAsStored() {
        assertEquals("{\"limit\":7}", read("settings").toString());
    }

    @Test
    void aFeatureFlagProfileGivesEveryFlagAndASingleFlagOnItsOwn() {
        JsonNode all = read("flags");
        assertTrue(all.at("/checkout/enabled").asBoolean());
        assertEquals("blue", all.at("/checkout/color").asString());
        assertFalse(all.at("/beta/enabled").asBoolean());

        assertEquals(all.get("checkout"), read("flags", "checkout"));
        assertEquals(all, read("flags", "checkout", "beta"));
        assertEquals("{\"color\":\"blue\"}", read("flags", "checkout=color").toString());
    }

    @Test
    void theRoleForEveryReadHasTheAgentReadItsAccount() {
        Map<String, String> variables = Map.of("AWS_APPCONFIG_EXTENSION_ROLE_ARN",
                "arn:aws:iam::" + account + ":role/reader");

        assertEquals("200 {\"limit\":7}", readElsewhere("settings", variables));
    }

    @Test
    void aManifestsRoleIsForItsConfigurationAlone() {
        String manifest = """
                {"%s:prod:settings":{"credentials":{"roleArn":"arn:aws:iam::%s:role/reader","roleExternalId":"",
                  "roleSessionName":"agent","credentialsDuration":"30m"}},
                 "%s:prod:flags":{}}""".formatted(name, account, name);

        assertEquals("200 {\"limit\":7}", readElsewhere("settings", Map.of("AWS_APPCONFIG_EXTENSION_MANIFEST", manifest)));
        assertEquals("404", readElsewhere("flags", Map.of("AWS_APPCONFIG_EXTENSION_MANIFEST", manifest)));
        assertEquals("200 {\"limit\":7}", readElsewhere("settings", Map.of(
                "AWS_APPCONFIG_EXTENSION_ROLE_ARN", "arn:aws:iam::111122223333:role/first",
                "AWS_APPCONFIG_EXTENSION_MANIFEST", manifest)));
    }

    @Test
    void variablesThatNameNoRoleAreAnErrorAndNotAReadOfTheFunctionsAccount() {
        assertEquals("400", readElsewhere("settings", Map.of("AWS_APPCONFIG_EXTENSION_ROLE_ARN", "reader")));
        assertEquals("400", readElsewhere("settings", Map.of("AWS_APPCONFIG_EXTENSION_MANIFEST", "{\"a:b:c\"")));
    }

    @Test
    void anUnknownFlagOrConfigurationAndAnotherAccountsAreNotFound() {
        AppConfigAgent.Answer unknownFlag = get(account, "flags", "missing");
        assertEquals(404, unknownFlag.status());
        assertTrue(new String(unknownFlag.body(), StandardCharsets.UTF_8).contains("missing"));
        assertEquals(404, get(account, "no-such-profile").status());
        assertEquals(404, get("000000000000", "settings").status());
    }
}
