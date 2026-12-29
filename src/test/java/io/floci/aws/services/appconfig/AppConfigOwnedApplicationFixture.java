package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.ManualClock;
import io.floci.aws.testing.SdkWireCapture;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusMock;
import io.smallrye.common.annotation.Identifier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.awscore.AwsResponse;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.http.apache.ApacheHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appconfig.AppConfigClient;
import software.amazon.awssdk.services.appconfig.model.ConfigurationProfileSummary;
import software.amazon.awssdk.services.appconfig.model.DeploymentSummary;
import software.amazon.awssdk.services.appconfig.model.GetConfigurationProfileResponse;
import software.amazon.awssdk.services.appconfig.model.GetDeploymentResponse;
import software.amazon.awssdk.services.appconfig.model.HostedConfigurationVersionSummary;
import software.amazon.awssdk.services.appconfig.model.ListConfigurationProfilesResponse;
import software.amazon.awssdk.services.appconfig.model.ListDeploymentsResponse;
import software.amazon.awssdk.services.appconfig.model.ListHostedConfigurationVersionsResponse;
import software.amazon.awssdk.services.appconfig.model.Monitor;
import software.amazon.awssdk.services.appconfig.model.StartDeploymentResponse;
import software.amazon.awssdk.services.appconfig.model.Validator;
import software.amazon.awssdk.services.appconfig.model.ValidatorType;
import software.amazon.awssdk.services.appconfigdata.AppConfigDataClient;
import software.amazon.awssdk.services.appconfigdata.model.GetLatestConfigurationResponse;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An AppConfig application with two profiles, an environment and an all-at-once strategy, in an
 * account of its own unless the class names another {@link #accessKey}.
 */
abstract class AppConfigOwnedApplicationFixture {
    static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    static final byte[] LABELED = "{\"release\":1}".getBytes(StandardCharsets.UTF_8);
    static final byte[] UNLABELED = "{\"release\":2}".getBytes(StandardCharsets.UTF_8);
    static final byte[] INDEPENDENT = "{\"release\":3}".getBytes(StandardCharsets.UTF_8);
    static final String SCHEMA = """
            {"type":"object","required":["release"],"properties":{"release":{"type":"integer"}}}
            """;

    @RegisterExtension
    final TestAccount account = new TestAccount();
    final String marker = "appconfig-" + UUID.randomUUID();
    /** The answers of the control plane as they came. */
    final SdkWireCapture wire = new SdkWireCapture();
    AppConfigClient client;
    AppConfigDataClient data;
    String application;
    String profile;
    String independent;
    String environment;
    String strategy;

    String accessKey() {
        return account.id();
    }

    @BeforeEach
    void openClients() {
        openClients(Region.US_EAST_1);
    }

    void openClients(Region region) {
        // The SDK updates a resource with PATCH, which URLConnection does not send.
        client = AwsTestClients.create(AppConfigClient.builder().overrideConfiguration(config ->
                config.addExecutionInterceptor(wire)), accessKey(), region, ApacheHttpClient.builder());
        data = AwsTestClients.create(AppConfigDataClient.builder(), accessKey(), region);
    }

    @AfterEach
    void closeClients() {
        client.close();
        data.close();
    }

    void createApplication(boolean schema) {
        application = client.createApplication(request -> request.name(marker).description(marker)).id();
        profile = createProfile("primary", schema);
        independent = createProfile("independent", false);
        environment = client.createEnvironment(request -> request.applicationId(application)
                .name(marker).description(marker).monitors(monitors())).id();
        strategy = client.createDeploymentStrategy(request -> request.name(marker).description(marker)
                .deploymentDurationInMinutes(0).finalBakeTimeInMinutes(0).growthFactor(100.0F)
                .growthType("LINEAR").replicateTo("NONE")).id();
    }

    /** What the environment watches, nothing if it is null. */
    Collection<Monitor> monitors() {
        return null;
    }

    /** For a test whose account isn't its own. */
    void deleteApplication() {
        client.deleteEnvironment(request -> request.applicationId(application).environmentId(environment)
                .deletionProtectionCheck("BYPASS"));
        for (String selected : List.of(profile, independent)) {
            client.listHostedConfigurationVersions(request -> request.applicationId(application)
                    .configurationProfileId(selected)).items().forEach(version ->
                    client.deleteHostedConfigurationVersion(request -> request.applicationId(application)
                            .configurationProfileId(selected).versionNumber(version.versionNumber())));
            client.deleteConfigurationProfile(request -> request.applicationId(application)
                    .configurationProfileId(selected).deletionProtectionCheck("BYPASS"));
        }
        client.deleteApplication(request -> request.applicationId(application));
        client.deleteDeploymentStrategy(request -> request.deploymentStrategyId(strategy));
    }

    /** The application with a labeled and an unlabeled version in the first profile and one in the second. */
    void createVersionedApplication(boolean schema) {
        createApplication(schema);
        assertEquals(1, createVersion(profile, "release-a", LABELED));
        assertEquals(2, createVersion(profile, null, UNLABELED));
        assertEquals(1, createVersion(independent, "release-a", INDEPENDENT));
    }

    private String createProfile(String suffix, boolean schema) {
        return client.createConfigurationProfile(request -> {
            request.applicationId(application).name(marker + "-" + suffix).description(marker)
                    .locationUri("hosted").type("AWS.Freeform");
            if (schema) {
                request.validators(schemaValidator(SCHEMA));
            }
        }).id();
    }

    static Validator schemaValidator(String schema) {
        return Validator.builder().type(ValidatorType.JSON_SCHEMA).content(schema).build();
    }

    int createVersion(String selected, String label, byte[] content) {
        return client.createHostedConfigurationVersion(request -> request.applicationId(application)
                .configurationProfileId(selected).description(marker).versionLabel(label)
                .contentType("application/json").content(SdkBytes.fromByteArray(content))).versionNumber();
    }

    GetConfigurationProfileResponse getProfile() {
        return getProfile(profile);
    }

    GetConfigurationProfileResponse getProfile(String selected) {
        return client.getConfigurationProfile(request -> request.applicationId(application)
                .configurationProfileId(selected));
    }

    GetDeploymentResponse getDeployment(int number) {
        return client.getDeployment(request -> request.applicationId(application).environmentId(environment)
                .deploymentNumber(number));
    }

    StartDeploymentResponse start(String version) {
        return start(profile, version);
    }

    StartDeploymentResponse start(String selected, String version) {
        return client.startDeployment(request -> request.applicationId(application).environmentId(environment)
                .configurationProfileId(selected).configurationVersion(version).deploymentStrategyId(strategy)
                .description(marker));
    }

    Outcome validate(String version) {
        return attempt(() -> client.validateConfiguration(request -> request.applicationId(application)
                .configurationProfileId(profile).configurationVersion(version)));
    }

    String newSession() {
        return newSession(profile);
    }

    String newSession(String selected) {
        String token = data.startConfigurationSession(request -> request.applicationIdentifier(application)
                .environmentIdentifier(environment).configurationProfileIdentifier(selected)
                .requiredMinimumPollIntervalInSeconds(15)).initialConfigurationToken();
        assertNotNull(token);
        return token;
    }

    GetLatestConfigurationResponse poll(String token) {
        return data.getLatestConfiguration(request -> request.configurationToken(token));
    }

    /** The clock the data plane times a session's poll interval by, to pass the interval on. */
    static ManualClock dataClock() {
        ManualClock clock = new ManualClock(Instant.now());
        QuarkusMock.installMockForType(clock, Clock.class, Identifier.Literal.of("appconfigdata"));
        return clock;
    }

    static Outcome attempt(Supplier<? extends AwsResponse> request) {
        try {
            return new Outcome(request.get().sdkHttpResponse().statusCode(), null);
        } catch (AwsServiceException error) {
            return new Outcome(error.statusCode(), error.awsErrorDetails().errorCode());
        }
    }

    /** {@code response} without what belongs to its request alone. */
    static AwsResponse modeled(AwsResponse response) {
        AwsResponse.Builder builder = response.toBuilder();
        builder.sdkHttpResponse(null);
        builder.responseMetadata(null);
        AwsResponse state = builder.build();
        assertTrue(response.equalsBySdkFields(state), "Every modeled field must survive transport-metadata removal");
        return state;
    }

    /** All that AppConfig answers about the application, its strategy and what is in it. */
    Map<String, AwsResponse> snapshot() {
        Map<String, AwsResponse> state = new LinkedHashMap<>();
        state.put("application", modeled(client.getApplication(request -> request.applicationId(application))));
        state.put("strategy", modeled(client.getDeploymentStrategy(request -> request.deploymentStrategyId(strategy))));
        ListConfigurationProfilesResponse profiles = client.listConfigurationProfiles(request ->
                request.applicationId(application));
        state.put("profiles", modeled(profiles));
        for (ConfigurationProfileSummary item : profiles.items()) {
            state.put("profile/" + item.id(), modeled(getProfile(item.id())));
            ListHostedConfigurationVersionsResponse versions = client.listHostedConfigurationVersions(request ->
                    request.applicationId(application).configurationProfileId(item.id()));
            state.put("versions/" + item.id(), modeled(versions));
            for (HostedConfigurationVersionSummary version : versions.items()) {
                state.put("version/" + item.id() + "/" + version.versionNumber(),
                        modeled(client.getHostedConfigurationVersion(request -> request.applicationId(application)
                                .configurationProfileId(item.id()).versionNumber(version.versionNumber()))));
            }
        }
        state.put("environments", modeled(client.listEnvironments(request -> request.applicationId(application))));
        state.put("environment", modeled(client.getEnvironment(request -> request.applicationId(application)
                .environmentId(environment))));
        ListDeploymentsResponse deployments = client.listDeployments(request -> request.applicationId(application)
                .environmentId(environment));
        state.put("deployments", modeled(deployments));
        for (DeploymentSummary deployment : deployments.items()) {
            state.put("deployment/" + deployment.deploymentNumber(),
                    modeled(getDeployment(deployment.deploymentNumber())));
        }
        return state;
    }

    /** {@link #snapshot} without {@code excluded}, which a test changes. */
    Map<String, AwsResponse> snapshotWithout(String... excluded) {
        Map<String, AwsResponse> state = snapshot();
        state.keySet().removeAll(List.of(excluded));
        return state;
    }

    record Outcome(int status, String code) {}
}
