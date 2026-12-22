package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.SdkWireCapture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.awscore.AwsResponse;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.retry.RetryPolicy;
import software.amazon.awssdk.http.apache.ApacheHttpClient;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appconfig.AppConfigClient;
import software.amazon.awssdk.services.appconfig.model.AppConfigException;
import software.amazon.awssdk.services.appconfig.model.Application;
import software.amazon.awssdk.services.appconfig.model.ConfigurationProfileSummary;
import software.amazon.awssdk.services.appconfig.model.DeploymentStrategy;
import software.amazon.awssdk.services.appconfig.model.DeploymentSummary;
import software.amazon.awssdk.services.appconfig.model.Environment;
import software.amazon.awssdk.services.appconfig.model.GetConfigurationProfileResponse;
import software.amazon.awssdk.services.appconfig.model.HostedConfigurationVersionSummary;
import software.amazon.awssdk.services.appconfig.model.ListConfigurationProfilesResponse;
import software.amazon.awssdk.services.appconfig.model.ListDeploymentsResponse;
import software.amazon.awssdk.services.appconfig.model.ListEnvironmentsResponse;
import software.amazon.awssdk.services.appconfig.model.ListHostedConfigurationVersionsResponse;
import software.amazon.awssdk.services.appconfig.model.ResourceNotFoundException;
import software.amazon.awssdk.services.appconfig.model.StartDeploymentResponse;
import software.amazon.awssdk.services.appconfig.model.Validator;
import software.amazon.awssdk.services.appconfig.model.ValidatorType;
import software.amazon.awssdk.services.appconfigdata.AppConfigDataClient;
import software.amazon.awssdk.services.appconfigdata.model.GetLatestConfigurationResponse;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One owned AppConfig application for a hosted-configuration test: a primary profile holding a
 * labeled and an unlabeled hosted version, an independent sibling profile, an environment and an
 * all-at-once strategy, every one named or described by the class's random {@link #marker}, reached
 * by bounded clients that capture every exchange. The cleanup finds what the marker owns even when a
 * create's outcome was never seen, removes each resource independently with a typed absence check,
 * requires the account's application and strategy inventories to match what they were before the
 * test, and saves the capture under the receipt directory.
 */
abstract class AppConfigOwnedApplicationFixture {
    static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    static final byte[] LABELED = "{\"release\":1}".getBytes(StandardCharsets.UTF_8);
    static final byte[] UNLABELED = "{\"release\":2}".getBytes(StandardCharsets.UTF_8);
    static final byte[] INDEPENDENT = "{\"release\":3}".getBytes(StandardCharsets.UTF_8);
    static final String SCHEMA = """
            {"type":"object","required":["release"],"properties":{"release":{"type":"integer"}}}
            """;

    final String marker;
    final SdkWireCapture wire = new SdkWireCapture(262144).limit(2000);
    private final String receiptProperty;
    private final String receiptDefault;
    private final boolean primaryRenamable;
    String caseName;
    AppConfigClient client;
    AppConfigDataClient data;
    String application;
    String profile;
    String independent;
    String environment;
    String strategy;
    private List<Application> initialApplications;
    private List<DeploymentStrategy> initialStrategies;

    /**
     * Owns resources named {@code prefix} plus a random suffix, saving the capture to the directory the
     * system property {@code receiptProperty} names, else {@code receiptDefault}. With
     * {@code primaryRenamable} the cleanup also removes the primary profile after a test renamed it.
     */
    AppConfigOwnedApplicationFixture(String prefix, String receiptProperty, String receiptDefault,
                                     boolean primaryRenamable) {
        this.marker = prefix + UUID.randomUUID();
        this.receiptProperty = receiptProperty;
        this.receiptDefault = receiptDefault;
        this.primaryRenamable = primaryRenamable;
    }

    /** Opens the control and data clients in {@code account} and records the inventories the cleanup restores. */
    void openClientsIn(String account) {
        client = AwsTestClients.create(bounded(AppConfigClient.builder()), account, Region.US_EAST_1, ApacheHttpClient.builder()
                .connectionTimeout(Duration.ofSeconds(3)).socketTimeout(Duration.ofSeconds(6)));
        data = AwsTestClients.create(bounded(AppConfigDataClient.builder()), account, Region.US_EAST_1,
                UrlConnectionHttpClient.builder().connectionTimeout(Duration.ofSeconds(3)).socketTimeout(Duration.ofSeconds(6)));
        recordInitialInventories();
    }

    /** A control client signed with {@code key} and {@code secret}, sent to {@code endpoint}. */
    AppConfigClient signedClient(String key, String secret, URI endpoint) {
        return AwsTestClients.create(bounded(AppConfigClient.builder()), key, secret, Region.US_EAST_1,
                ApacheHttpClient.builder().connectionTimeout(Duration.ofSeconds(3)).socketTimeout(Duration.ofSeconds(6)),
                endpoint);
    }

    void recordInitialInventories() {
        initialApplications = applications();
        initialStrategies = strategies();
    }

    private <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C> B bounded(B builder) {
        return builder.overrideConfiguration(config -> config
                .apiCallTimeout(Duration.ofSeconds(10)).apiCallAttemptTimeout(Duration.ofSeconds(8))
                .retryPolicy(RetryPolicy.none()).addExecutionInterceptor(wire));
    }

    GetConfigurationProfileResponse getProfile() {
        return client.getConfigurationProfile(request -> request.applicationId(application).configurationProfileId(profile));
    }

    Map<String, AwsResponse> unrelatedState() {
        Map<String, AwsResponse> state = snapshot();
        // Profile list summaries legitimately change with mutable profile metadata. Each sibling's full
        // profile and every hosted version payload remain in this comparison, along with deployment state.
        state.keySet().removeIf(key -> key.equals("profile/" + profile) || key.startsWith("profiles/"));
        assertEquals(2, profiles(application).size());
        assertTrue(profiles(application).stream().anyMatch(item -> profile.equals(item.id())));
        assertTrue(profiles(application).stream().anyMatch(item -> independent.equals(item.id())));
        return state;
    }

    String createProfile(String suffix) {
        return createProfile(suffix, false);
    }

    String createProfile(String suffix, boolean schema) {
        return client.createConfigurationProfile(request -> {
            request.applicationId(application).name(marker + "-" + suffix).description(marker)
                    .locationUri("hosted").type("AWS.Freeform");
            if (schema) {
                request.validators(Validator.builder().type(ValidatorType.JSON_SCHEMA).content(SCHEMA).build());
            }
        }).id();
    }

    int createVersion(String selected, String label, byte[] content) {
        return client.createHostedConfigurationVersion(request -> request.applicationId(application)
                .configurationProfileId(selected).description(marker).versionLabel(label)
                .contentType("application/json").content(SdkBytes.fromByteArray(content))).versionNumber();
    }

    void configureSchema(boolean enabled) {
        // The unique names and description are reserved before each request, including uncertain outcomes.
        application = client.createApplication(request -> request.name(marker).description(marker)).id();
        profile = createProfile("primary", enabled);
        independent = createProfile("independent");
        environment = client.createEnvironment(request -> request.applicationId(application)
                .name(marker).description(marker)).id();
        strategy = client.createDeploymentStrategy(request -> request.name(marker).description(marker)
                .deploymentDurationInMinutes(0).finalBakeTimeInMinutes(0).growthFactor(100.0F)
                .growthType("LINEAR").replicateTo("NONE")).id();
        assertEquals(1, createVersion(profile, "release-a", LABELED));
        assertEquals(2, createVersion(profile, null, UNLABELED));
        assertEquals(1, createVersion(independent, "release-a", INDEPENDENT));
    }

    StartDeploymentResponse start(String selector) {
        return client.startDeployment(request -> request.applicationId(application).environmentId(environment)
                .configurationProfileId(profile).configurationVersion(selector).deploymentStrategyId(strategy)
                .description(marker));
    }

    String newSession() {
        String token = data.startConfigurationSession(request -> request.applicationIdentifier(application)
                .environmentIdentifier(environment).configurationProfileIdentifier(profile)
                .requiredMinimumPollIntervalInSeconds(15)).initialConfigurationToken();
        assertNotNull(token);
        return token;
    }

    GetLatestConfigurationResponse poll(String token) {
        return data.getLatestConfiguration(request -> request.configurationToken(token));
    }

    static Outcome attempt(Supplier<? extends AwsResponse> request) {
        try {
            return new Outcome(request.get().sdkHttpResponse().statusCode(), null);
        } catch (AppConfigException error) {
            return new Outcome(error.statusCode(), error.awsErrorDetails().errorCode());
        }
    }

    static AwsResponse modeled(AwsResponse response) {
        AwsResponse.Builder builder = response.toBuilder();
        builder.sdkHttpResponse(null);
        builder.responseMetadata(null);
        AwsResponse state = builder.build();
        assertTrue(response.equalsBySdkFields(state), "Every modeled field must survive transport-metadata removal");
        return state;
    }

    Map<String, AwsResponse> snapshot() {
        Map<String, AwsResponse> state = new LinkedHashMap<>();
        state.put("application", modeled(client.getApplication(request -> request.applicationId(application))));
        state.put("strategy", modeled(client.getDeploymentStrategy(request -> request.deploymentStrategyId(strategy))));
        int profilePage = 0;
        for (ListConfigurationProfilesResponse page : client.listConfigurationProfilesPaginator(request ->
                request.applicationId(application).maxResults(50))) {
            state.put("profiles/" + profilePage++, modeled(page));
            for (ConfigurationProfileSummary selected : page.items()) {
                state.put("profile/" + selected.id(), modeled(client.getConfigurationProfile(request ->
                        request.applicationId(application).configurationProfileId(selected.id()))));
                int versionPage = 0;
                for (ListHostedConfigurationVersionsResponse versions : client.listHostedConfigurationVersionsPaginator(request ->
                        request.applicationId(application).configurationProfileId(selected.id()).maxResults(50))) {
                    state.put("versions/" + selected.id() + "/" + versionPage++, modeled(versions));
                    for (HostedConfigurationVersionSummary version : versions.items()) {
                        state.put("version/" + selected.id() + "/" + version.versionNumber(),
                                modeled(client.getHostedConfigurationVersion(request -> request.applicationId(application)
                                        .configurationProfileId(selected.id()).versionNumber(version.versionNumber()))));
                    }
                }
            }
        }
        int environmentPage = 0;
        for (ListEnvironmentsResponse page : client.listEnvironmentsPaginator(request ->
                request.applicationId(application).maxResults(50))) {
            state.put("environments/" + environmentPage++, modeled(page));
            for (Environment selected : page.items()) {
                state.put("environment/" + selected.id(), modeled(client.getEnvironment(request ->
                        request.applicationId(application).environmentId(selected.id()))));
                int deploymentPage = 0;
                for (ListDeploymentsResponse deployments : client.listDeploymentsPaginator(request ->
                        request.applicationId(application).environmentId(selected.id()).maxResults(50))) {
                    state.put("deployments/" + selected.id() + "/" + deploymentPage++, modeled(deployments));
                    for (DeploymentSummary deployment : deployments.items()) {
                        state.put("deployment/" + selected.id() + "/" + deployment.deploymentNumber(),
                                modeled(client.getDeployment(request -> request.applicationId(application)
                                        .environmentId(selected.id()).deploymentNumber(deployment.deploymentNumber()))));
                    }
                }
            }
        }
        return state;
    }

    List<Application> applications() {
        List<Application> result = new ArrayList<>();
        client.listApplicationsPaginator(request -> request.maxResults(50)).forEach(page -> result.addAll(page.items()));
        return result.stream().sorted(Comparator.comparing(Application::id)).toList();
    }

    List<DeploymentStrategy> strategies() {
        List<DeploymentStrategy> result = new ArrayList<>();
        client.listDeploymentStrategiesPaginator(request -> request.maxResults(50))
                .forEach(page -> result.addAll(page.items()));
        return result.stream().sorted(Comparator.comparing(DeploymentStrategy::id)).toList();
    }

    List<ConfigurationProfileSummary> profiles(String owner) {
        List<ConfigurationProfileSummary> result = new ArrayList<>();
        client.listConfigurationProfilesPaginator(request -> request.applicationId(owner).maxResults(50))
                .forEach(page -> result.addAll(page.items()));
        return result;
    }

    List<Environment> environments(String owner) {
        List<Environment> result = new ArrayList<>();
        client.listEnvironmentsPaginator(request -> request.applicationId(owner).maxResults(50))
                .forEach(page -> result.addAll(page.items()));
        return result;
    }

    List<HostedConfigurationVersionSummary> versions(String selected) {
        return versions(application, selected);
    }

    List<HostedConfigurationVersionSummary> versions(String owner, String selected) {
        List<HostedConfigurationVersionSummary> result = new ArrayList<>();
        client.listHostedConfigurationVersionsPaginator(request -> request.applicationId(owner)
                        .configurationProfileId(selected).maxResults(50))
                .forEach(page -> result.addAll(page.items()));
        return result;
    }

    List<DeploymentSummary> deployments(String selectedEnvironment) {
        return deployments(application, selectedEnvironment);
    }

    List<DeploymentSummary> deployments(String owner, String selectedEnvironment) {
        List<DeploymentSummary> result = new ArrayList<>();
        client.listDeploymentsPaginator(request -> request.applicationId(owner)
                        .environmentId(selectedEnvironment).maxResults(50))
                .forEach(page -> result.addAll(page.items()));
        return result;
    }

    @AfterEach
    void removeEveryOwnedResourceIncludingUnknownCreateOutcomes() {
        List<Executable> failures = new ArrayList<>();
        try {
            if (client != null) {
                cleanupAttempt(failures, () -> {
                    for (Application app : applications()) {
                        if (marker.equals(app.name()) && marker.equals(app.description())) {
                            cleanupAttempt(failures, () -> removeApplication(app.id(), failures));
                        }
                    }
                });
                cleanupAttempt(failures, () -> {
                    for (DeploymentStrategy item : strategies()) {
                        if (marker.equals(item.name()) && marker.equals(item.description())) {
                            cleanupAttempt(failures, () -> {
                                client.deleteDeploymentStrategy(request -> request.deploymentStrategyId(item.id()));
                                assertThrows(ResourceNotFoundException.class, () -> client.getDeploymentStrategy(request ->
                                        request.deploymentStrategyId(item.id())));
                            });
                        }
                    }
                });
                if (initialApplications != null) {
                    cleanupAttempt(failures, () -> assertEquals(initialApplications, applications()));
                }
                if (initialStrategies != null) {
                    cleanupAttempt(failures, () -> assertEquals(initialStrategies, strategies()));
                }
            }
        } finally {
            Map<String, Object> receipt = new LinkedHashMap<>();
            if (caseName != null) {
                receipt.put("case", caseName);
            }
            receipt.put("marker", marker);
            cleanupAttempt(failures, () -> wire.save(
                    Path.of(System.getProperty(receiptProperty, receiptDefault), marker + ".json"), receipt));
            if (data != null) {
                cleanupAttempt(failures, data::close);
            }
            if (client != null) {
                cleanupAttempt(failures, client::close);
            }
        }
        assertAll("Independent owned cleanup, typed absence and full root inventories", failures);
    }

    private void removeApplication(String owner, List<Executable> failures) {
        cleanupAttempt(failures, () -> {
            for (Environment item : environments(owner)) {
                cleanupAttempt(failures, () -> {
                    assertEquals(marker, item.name());
                    assertEquals(marker, item.description());
                    for (DeploymentSummary deployment : deployments(owner, item.id())) {
                        assertEquals(marker, client.getDeployment(request -> request.applicationId(owner)
                                .environmentId(item.id()).deploymentNumber(deployment.deploymentNumber())).description());
                    }
                    client.deleteEnvironment(request -> request.applicationId(owner).environmentId(item.id()));
                    assertThrows(ResourceNotFoundException.class, () -> client.getEnvironment(request ->
                            request.applicationId(owner).environmentId(item.id())));
                });
            }
        });
        cleanupAttempt(failures, () -> {
            for (ConfigurationProfileSummary item : profiles(owner)) {
                cleanupAttempt(failures, () -> {
                    boolean renamedPrimary = primaryRenamable && item.id().equals(profile);
                    assertTrue(renamedPrimary || item.name().startsWith(marker + "-"));
                    if (!renamedPrimary) {
                        assertEquals(marker, client.getConfigurationProfile(request -> request.applicationId(owner)
                                .configurationProfileId(item.id())).description());
                    }
                    for (HostedConfigurationVersionSummary version : versions(owner, item.id())) {
                        cleanupAttempt(failures, () -> {
                            assertEquals(marker, version.description());
                            client.deleteHostedConfigurationVersion(request -> request.applicationId(owner)
                                    .configurationProfileId(item.id()).versionNumber(version.versionNumber()));
                            assertThrows(ResourceNotFoundException.class, () -> client.getHostedConfigurationVersion(request ->
                                    request.applicationId(owner).configurationProfileId(item.id())
                                            .versionNumber(version.versionNumber())));
                        });
                    }
                    assertTrue(versions(owner, item.id()).isEmpty());
                    client.deleteConfigurationProfile(request -> request.applicationId(owner).configurationProfileId(item.id()));
                    assertThrows(ResourceNotFoundException.class, () -> client.getConfigurationProfile(request ->
                            request.applicationId(owner).configurationProfileId(item.id())));
                });
            }
        });
        cleanupAttempt(failures, () -> {
            assertTrue(environments(owner).isEmpty());
            assertTrue(profiles(owner).isEmpty());
            client.deleteApplication(request -> request.applicationId(owner));
            assertThrows(ResourceNotFoundException.class, () -> client.getApplication(request -> request.applicationId(owner)));
        });
    }

    private static void cleanupAttempt(List<Executable> failures, Executable action) {
        try {
            action.execute();
        } catch (Throwable failure) {
            failures.add(() -> {
                throw failure;
            });
        }
    }

    record Outcome(int status, String code) {}
}
