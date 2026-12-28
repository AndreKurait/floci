package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.testing.InMemoryStorageFactory;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.JsonNode;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The metadata routes and the configuration session act on the IDs IAM resolved. A name that is renamed to another
 * resource's, or deleted and created again, between the IAM decision and the handler cannot move the request.
 */
class AppConfigPinnedMetadataTest {
    private final RegionResolver regions = new RegionResolver("us-east-1", "000000000000");
    private final InMemoryStorageFactory storage = new InMemoryStorageFactory("000000000000");
    private final AppConfigService service = new AppConfigService(storage, regions);
    private final AppConfigRequestTargets targets = new AppConfigRequestTargets(service);
    private final AppConfigDataService data =
            new AppConfigDataService(storage, service, JacksonConfig.jsonMapper(), regions);
    private final AppConfigController controller =
            new AppConfigController(service, data, JacksonConfig.jsonMapper(), targets);
    private final AppConfigDataController sessions =
            new AppConfigDataController(data, JacksonConfig.jsonMapper(), targets);
    private final UriInfo uri = mock(UriInfo.class);

    private String app;
    private String env;
    private String profile;

    @BeforeEach
    void theOriginal() {
        when(uri.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        app = service.createApplication(Map.of("Name", "orders")).getId();
        env = service.createEnvironment(app, Map.of("Name", "production")).getId();
        profile = service.createConfigurationProfile(app, Map.of("Name", "p", "LocationUri", "hosted")).getId();
    }

    /** What IAM resolved for the names the request carries. */
    private void iamResolves() {
        targets.application("orders");
        targets.environment("orders", "production");
        targets.profile("orders", "p");
    }

    /** Another application that takes the name "orders", with its own "production" and "p". */
    private String intruder() {
        service.updateApplication(app, "retired", null);
        String other = service.createApplication(Map.of("Name", "orders")).getId();
        service.createEnvironment(other, Map.of("Name", "production"));
        service.createConfigurationProfile(other, Map.of("Name", "p", "LocationUri", "hosted"));
        return other;
    }

    @Test
    void theMetadataRoutesActOnTheApplicationIamResolvedAfterItIsRenamed() throws Exception {
        iamResolves();
        String other = intruder();

        assertEquals(app, ((JsonNode) controller.getApplication("orders").getEntity()).path("Id").asString());
        assertEquals(app, ((JsonNode) controller.updateApplication("orders", "{\"Description\":\"mine\"}")
                .getEntity()).path("Id").asString());
        assertEquals("mine", service.getApplication(app).getDescription());
        assertEquals(null, service.getApplication(other).getDescription());

        JsonNode environments = (JsonNode) controller.listEnvironments("orders", null, null, uri).getEntity();
        assertEquals(env, environments.path("Items").get(0).path("Id").asString());
        assertEquals(1, environments.path("Items").size());
        JsonNode profiles = (JsonNode) controller.listConfigurationProfiles("orders", null, null, uri).getEntity();
        assertEquals(profile, profiles.path("Items").get(0).path("Id").asString());
        assertEquals(1, profiles.path("Items").size());
        assertEquals(profile, ((JsonNode) controller.getConfigurationProfile("orders", "p").getEntity())
                .path("Id").asString());

        controller.createEnvironment("orders", "{\"Name\":\"staging\"}");
        controller.createConfigurationProfile("orders", "{\"Name\":\"q\",\"LocationUri\":\"hosted\"}");
        assertEquals(2, service.listEnvironments(app).size());
        assertEquals(2, service.listConfigurationProfiles(app).size());
        assertEquals(1, service.listEnvironments(other).size());
        assertEquals(1, service.listConfigurationProfiles(other).size());

        controller.updateConfigurationProfile("orders", "p", "{\"Description\":\"mine\"}");
        assertEquals("mine", service.getConfigurationProfile(app, profile).getDescription());
        assertEquals(null, service.listConfigurationProfiles(other).get(0).getDescription());

        controller.updateEnvironment("orders", "production", "{\"Description\":\"mine\"}");
        assertEquals("mine", service.getEnvironment(app, env).getDescription());
        assertEquals(null, service.listEnvironments(other).get(0).getDescription());

        controller.deleteConfigurationProfile("orders", "p", null);
        controller.deleteEnvironment("orders", "production", null);
        assertEquals(1, service.listConfigurationProfiles(app).size());
        assertEquals(1, service.listEnvironments(app).size());
        assertEquals(1, service.listConfigurationProfiles(other).size());
        assertEquals(1, service.listEnvironments(other).size());

        controller.deleteApplication("orders");
        assertTrue(service.findApplication(app).isEmpty());
        assertTrue(service.findApplication(other).isPresent());
    }

    @Test
    void aDeletedApplicationRecreatedUnderTheSameNameIsRefusedNotRedirected() {
        iamResolves();
        service.deleteApplicationById(app);
        String other = service.createApplication(Map.of("Name", "orders")).getId();

        assertNotFound(() -> controller.getApplication("orders"));
        assertNotFound(() -> controller.updateApplication("orders", "{\"Description\":\"mine\"}"));
        assertNotFound(() -> controller.createEnvironment("orders", "{\"Name\":\"staging\"}"));
        assertNotFound(() -> controller.createConfigurationProfile("orders",
                "{\"Name\":\"q\",\"LocationUri\":\"hosted\"}"));
        assertNotFound(() -> controller.listEnvironments("orders", null, null, uri));
        assertNotFound(() -> controller.listConfigurationProfiles("orders", null, null, uri));
        assertNotFound(() -> controller.getConfigurationProfile("orders", "p"));
        assertNotFound(() -> controller.updateConfigurationProfile("orders", "p", "{\"Description\":\"mine\"}"));
        assertNotFound(() -> controller.updateEnvironment("orders", "production", "{\"Description\":\"mine\"}"));
        assertNotFound(() -> controller.deleteEnvironment("orders", "production", null));
        assertNotFound(() -> controller.deleteConfigurationProfile("orders", "p", null));
        // What IAM resolved is gone, so it is not found: the application now called orders stays.
        assertNotFound(() -> controller.deleteApplication("orders"));
        assertTrue(service.findApplication(other).isPresent());
        assertEquals(0, service.listEnvironments(other).size());
        assertEquals(0, service.listConfigurationProfiles(other).size());
    }

    @Test
    void anApplicationNobodyResolvedIsDeletedByNameAsBefore() {
        assertEquals(204, controller.deleteApplication("orders").getStatus());
        assertTrue(service.findApplication(app).isEmpty());
        assertNotFound(() -> controller.deleteApplication("nothing"));
    }

    @Test
    void aSessionStartedAfterARenameKeepsTheResourcesIamResolved() throws Exception {
        iamResolves();
        service.updateEnvironment(app, env, Map.of("Name", "retired"));
        service.updateConfigurationProfile(app, profile, Map.of("Name", "retired"));
        String otherEnv = service.createEnvironment(app, Map.of("Name", "production")).getId();
        String otherProfile = service.createConfigurationProfile(app,
                Map.of("Name", "p", "LocationUri", "hosted")).getId();

        String token = startSession();

        Map<String, String> ids = data.configurationForToken(token);
        assertEquals(app, ids.get("ApplicationId"));
        assertEquals(env, ids.get("EnvironmentId"));
        assertEquals(profile, ids.get("ConfigurationProfileId"));
        assertTrue(!otherEnv.equals(ids.get("EnvironmentId")) && !otherProfile.equals(ids.get("ConfigurationProfileId")));
    }

    @Test
    void aSessionIsRefusedWhenWhatIamResolvedIsGoneAndTheNameIsTakenAgain() {
        iamResolves();
        service.deleteConfigurationProfileById(profile);
        service.deleteEnvironmentById(env);
        service.createEnvironment(app, Map.of("Name", "production"));
        service.createConfigurationProfile(app, Map.of("Name", "p", "LocationUri", "hosted"));

        assertNotFound(this::startSession);
    }

    @Test
    void aSessionStartedWithNoIamResolutionResolvesTheNamesItself() throws Exception {
        String token = startSession();

        Map<String, String> ids = data.configurationForToken(token);
        assertEquals(app, ids.get("ApplicationId"));
        assertEquals(env, ids.get("EnvironmentId"));
        assertEquals(profile, ids.get("ConfigurationProfileId"));
    }

    @Test
    void aPollReadsTheIdsTheSessionStoredAsIdsNeverAsTheNameOfAnotherResource() throws Exception {
        String token = startSession();
        // The environment of the session is deleted and another takes its ID as its name.
        service.deleteEnvironmentById(env);
        service.createEnvironment(app, Map.of("Name", env));

        assertNotFound(() -> data.getLatestConfiguration(token));
    }

    private String startSession() throws Exception {
        JsonNode created = JacksonConfig.jsonMapper().valueToTree(sessions.startConfigurationSession("""
                {"ApplicationIdentifier":"orders","EnvironmentIdentifier":"production",
                 "ConfigurationProfileIdentifier":"p"}
                """).getEntity());
        return created.path("InitialConfigurationToken").asString();
    }

    private static void assertNotFound(Executable route) {
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class, route).getErrorCode());
    }
}
