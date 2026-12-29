package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.testing.InMemoryStorageFactory;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The routes IAM resolves by name act on the IDs IAM resolved. A name that is renamed to another
 * resource's, or deleted and created again, between the IAM decision and the handler cannot move the request.
 */
class AppConfigPinnedRoutesTest {
    private static final byte[] ORIGINAL = "original".getBytes(StandardCharsets.UTF_8);
    private static final byte[] INTRUDER = "intruder".getBytes(StandardCharsets.UTF_8);

    private final RegionResolver regions = new RegionResolver("us-east-1", "000000000000");
    private final InMemoryStorageFactory storage = new InMemoryStorageFactory("000000000000");
    private final AppConfigService service = new AppConfigService(storage, regions);
    private final AppConfigRequestTargets targets = new AppConfigRequestTargets(service);
    private final AppConfigController controller = new AppConfigController(service,
            new AppConfigDataService(storage, service, JacksonConfig.jsonMapper(), regions),
            JacksonConfig.jsonMapper(), targets);
    private final UriInfo uri = mock(UriInfo.class);
    private final HttpHeaders headers = mock(HttpHeaders.class);

    private String app;
    private String env;
    private String profile;
    private String strategy;

    @BeforeEach
    void deployTheOriginal() {
        when(uri.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        app = service.createApplication(Map.of("Name", "orders")).getId();
        env = service.createEnvironment(app, Map.of("Name", "production")).getId();
        strategy = service.createDeploymentStrategy(Map.of("Name", "now")).getId();
        profile = hostedProfile("p", ORIGINAL);
        deploy(env, profile);
    }

    private String hostedProfile(String name, byte[] content) {
        String id = service.createConfigurationProfile(app, Map.of("Name", name, "LocationUri", "hosted")).getId();
        service.createHostedConfigurationVersion(app, id, content, "application/json", null);
        return id;
    }

    private void deploy(String environment, String profileId) {
        service.startDeployment(app, environment, Map.of("ConfigurationProfileId", profileId,
                "ConfigurationVersion", "1", "DeploymentStrategyId", strategy));
    }

    /** What IAM resolved for the names the request carries. */
    private void iamResolves() {
        targets.application("orders");
        targets.environment("orders", "production");
        targets.profile("orders", "p");
    }

    @Test
    void renamedProfileAndEnvironmentStayTheOnesIamResolved() throws Exception {
        iamResolves();
        // The original profile and environment are renamed away and others take their names.
        service.updateConfigurationProfile(app, profile, Map.of("Name", "retired", "Description", "old"));
        String otherProfile = hostedProfile("p", INTRUDER);
        service.updateEnvironment(app, env, Map.of("Name", "retired"));
        service.createEnvironment(app, Map.of("Name", "production"));

        assertArrayEquals(ORIGINAL, (byte[]) controller.getHostedConfigurationVersion("orders", "p", 1, headers, uri)
                .getEntity());
        JsonNode list = (JsonNode) controller.listHostedConfigurationVersions("orders", "p", null, null, uri).getEntity();
        assertEquals(profile, list.path("Items").get(0).path("ConfigurationProfileId").asString());
        assertEquals(1, list.path("Items").size());
        controller.createHostedConfigurationVersion("orders", "p", "application/json", null, headers, uri,
                "second".getBytes(StandardCharsets.UTF_8));
        assertEquals(2, service.listHostedConfigurationVersions(app, profile).size());
        assertEquals(1, service.listHostedConfigurationVersions(app, otherProfile).size());
        controller.deleteHostedConfigurationVersion("orders", "p", 2);
        assertEquals(1, service.listHostedConfigurationVersions(app, profile).size());
        assertEquals(1, service.listHostedConfigurationVersions(app, otherProfile).size());
        controller.validateConfiguration("orders", "p", "1");

        assertArrayEquals(ORIGINAL, (byte[]) controller.getConfiguration("orders", "production", "p", "client", null,
                headers, uri).getEntity());
        JsonNode started = (JsonNode) controller.startDeployment("orders", "production", headers, uri, """
                {"ConfigurationProfileId":"p","ConfigurationVersion":"1","DeploymentStrategyId":"%s"}
                """.formatted(strategy)).getEntity();
        assertEquals(profile, started.path("ConfigurationProfileId").asString());
        assertEquals(env, started.path("EnvironmentId").asString());
        JsonNode read = (JsonNode) controller.getDeployment("orders", "production", 1).getEntity();
        assertEquals(env, read.path("EnvironmentId").asString());
        JsonNode deployments = (JsonNode) controller.listDeployments("orders", "production", null, null).getEntity();
        assertEquals(2, deployments.path("Items").size());
        // The original environment's completed deployment answers "cannot be stopped"; the environment now called
        // production has none.
        assertEquals("BadRequestException", assertThrows(AwsException.class,
                () -> controller.stopDeployment("orders", "production", 1, false)).getErrorCode());
    }

    @Test
    void deletedAndCreatedAgainUnderTheSameNameIsRefusedNotRedirected() {
        iamResolves();
        service.deleteConfigurationProfileById(profile);
        String otherProfile = hostedProfile("p", INTRUDER);
        service.deleteEnvironmentById(env);
        String otherEnv = service.createEnvironment(app, Map.of("Name", "production")).getId();
        deploy(otherEnv, otherProfile);

        assertNotFound(() -> controller.getHostedConfigurationVersion("orders", "p", 1, headers, uri));
        assertNotFound(() -> controller.listHostedConfigurationVersions("orders", "p", null, null, uri));
        assertNotFound(() -> controller.createHostedConfigurationVersion("orders", "p", "application/json", null,
                headers, uri, "second".getBytes(StandardCharsets.UTF_8)));
        assertNotFound(() -> controller.deleteHostedConfigurationVersion("orders", "p", 1));
        assertNotFound(() -> controller.validateConfiguration("orders", "p", "1"));
        assertNotFound(() -> controller.startDeployment("orders", "production", headers, uri, """
                {"ConfigurationProfileId":"p","ConfigurationVersion":"1","DeploymentStrategyId":"%s"}
                """.formatted(strategy)));
        assertNotFound(() -> controller.getDeployment("orders", "production", 1));
        assertNotFound(() -> controller.listDeployments("orders", "production", null, null));
        assertNotFound(() -> controller.stopDeployment("orders", "production", 1, false));
        // The legacy GetConfiguration answers a missing environment as an undeployed one.
        assertEquals("BadRequestException", assertThrows(AwsException.class,
                () -> controller.getConfiguration("orders", "production", "p", "client", null, headers,
                        uri)).getErrorCode());
        // The intruder's content and deployments are untouched.
        assertEquals(1, service.listHostedConfigurationVersions(app, otherProfile).size());
        assertEquals(1, service.listDeployments(app, otherEnv, 50, null).items().size());
    }

    @Test
    void aProfileNameNobodyResolvedStillWorksWithoutAPriorIamResolution() throws Exception {
        assertArrayEquals(ORIGINAL, (byte[]) controller.getHostedConfigurationVersion("orders", "p", 1, headers, uri)
                .getEntity());
        Response noContent = controller.validateConfiguration("orders", "p", "1");
        assertEquals(204, noContent.getStatus());
    }

    private static void assertNotFound(Executable route) {
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class, route).getErrorCode());
    }
}
