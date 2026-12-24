package io.floci.aws.services.codebuild;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.codebuild.model.Build;
import io.floci.aws.services.codebuild.model.ProjectArtifacts;
import io.floci.aws.services.codebuild.model.ProjectEnvironment;
import io.floci.aws.services.codebuild.model.ProjectSource;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The service role and the encryption key a build is started with are the ones StartBuild names, else the project's:
 * the role the build's calls are decided as and the key its artifacts are encrypted under are read from the build,
 * and a retry runs with those of the build it retries.
 */
class CodeBuildStartBuildOverrideTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String PROJECT = "override-builds";
    private static final String PROJECT_ROLE = "arn:aws:iam::000000000000:role/project-role";
    private static final String PROJECT_KEY = "arn:aws:kms:us-east-1:000000000000:key/project-key";
    private static final String OTHER_ROLE = "arn:aws:iam::000000000000:role/other-role";
    private static final String OTHER_KEY = "arn:aws:kms:us-east-1:000000000000:key/other-key";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final CodeBuildRunner runner = mock(CodeBuildRunner.class);
    private final ServiceRoleCallAuthorizer roles = mock(ServiceRoleCallAuthorizer.class);
    private final CodeBuildService service = new CodeBuildService(
            runner, mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), null);
    private final CodeBuildJsonHandler handler = new CodeBuildJsonHandler(service, mapper, roles);

    @BeforeEach
    void createProject() {
        ProjectSource source = new ProjectSource();
        source.setType("NO_SOURCE");
        ProjectArtifacts artifacts = new ProjectArtifacts();
        artifacts.setType("NO_ARTIFACTS");
        service.createProject(REGION, ACCOUNT, PROJECT, null, source, null, null,
                artifacts, null, new ProjectEnvironment(), PROJECT_ROLE,
                null, null, PROJECT_KEY, null, null, null, null);
        when(roles.heldRoleArn(eq(ACCOUNT), any())).thenReturn(Optional.empty());
    }

    @Test
    void aBuildWithNoOverrideKeepsTheProjectsRoleAndKey() throws Exception {
        JsonNode started = start(mapper.createObjectNode());

        assertEquals(PROJECT_ROLE, started.path("serviceRole").asString());
        assertEquals(PROJECT_KEY, started.path("encryptionKey").asString());
        assertEquals(PROJECT_ROLE, runBuild().getServiceRole());
    }

    @Test
    void theRoleAndKeyAStartBuildNamesAreTheOnesTheBuildRunsWith() throws Exception {
        ObjectNode request = mapper.createObjectNode();
        request.put("serviceRoleOverride", OTHER_ROLE);
        request.put("encryptionKeyOverride", OTHER_KEY);

        JsonNode started = start(request);

        assertEquals(OTHER_ROLE, started.path("serviceRole").asString());
        assertEquals(OTHER_KEY, started.path("encryptionKey").asString());
        Build run = runBuild();
        assertEquals(OTHER_ROLE, run.getServiceRole());
        assertEquals(OTHER_KEY, run.getEncryptionKey());
    }

    @Test
    void anOverrideOfTheKeyAloneLeavesTheProjectsRole() throws Exception {
        ObjectNode request = mapper.createObjectNode();
        request.put("encryptionKeyOverride", OTHER_KEY);

        JsonNode started = start(request);

        assertEquals(PROJECT_ROLE, started.path("serviceRole").asString());
        assertEquals(OTHER_KEY, started.path("encryptionKey").asString());
    }

    @Test
    void aRoleNamedByItsShortNameIsTheRoleOfThatNameInTheProjectsAccount() throws Exception {
        ObjectNode request = mapper.createObjectNode();
        request.put("serviceRoleOverride", "other-role");

        assertEquals(OTHER_ROLE, start(request).path("serviceRole").asString());
    }

    @Test
    void aRoleNamedByItsShortNameIsTheOneIamHoldsUnderThatNameWhateverItsPath() throws Exception {
        String pathed = "arn:aws:iam::000000000000:role/team/other-role";
        when(roles.heldRoleArn(ACCOUNT, "other-role")).thenReturn(Optional.of(pathed));
        ObjectNode request = mapper.createObjectNode();
        request.put("serviceRoleOverride", "other-role");

        assertEquals(pathed, start(request).path("serviceRole").asString());
    }

    @Test
    void aRetryRunsWithTheRoleAndKeyTheBuildWasStartedWith() throws Exception {
        ObjectNode request = mapper.createObjectNode();
        request.put("serviceRoleOverride", OTHER_ROLE);
        request.put("encryptionKeyOverride", OTHER_KEY);
        String id = start(request).path("id").asString();

        JsonNode retried = retry(id);

        assertEquals(OTHER_ROLE, retried.path("serviceRole").asString());
        assertEquals(OTHER_KEY, retried.path("encryptionKey").asString());
        Build run = retriedRun();
        assertEquals(OTHER_ROLE, run.getServiceRole());
        assertEquals(OTHER_KEY, run.getEncryptionKey());
    }

    @Test
    void aRetryOfABuildWithNoOverrideRunsWithTheProjectsRoleAndKey() throws Exception {
        String id = start(mapper.createObjectNode()).path("id").asString();

        JsonNode retried = retry(id);

        assertEquals(PROJECT_ROLE, retried.path("serviceRole").asString());
        assertEquals(PROJECT_KEY, retried.path("encryptionKey").asString());
        Build run = retriedRun();
        assertEquals(PROJECT_ROLE, run.getServiceRole());
        assertEquals(PROJECT_KEY, run.getEncryptionKey());
    }

    @Test
    void aBuildLogsToCloudWatchLogsUnlessItsProjectSaysOtherwise() throws Exception {
        assertEquals(mapper.readTree("{\"status\":\"ENABLED\"}"),
                start(mapper.createObjectNode()).path("logs").path("cloudWatchLogs"));

        service.updateProject(REGION, PROJECT, null, null, null, null, null, null, null, null, null, null, null, null,
                Map.of("cloudWatchLogs", Map.of("status", "DISABLED")), null, null);
        assertEquals(mapper.readTree("{\"status\":\"DISABLED\"}"),
                start(mapper.createObjectNode()).path("logs").path("cloudWatchLogs"));
    }

    @Test
    void theLogSettingsAStartBuildNamesAreTheOnesTheBuildAndItsRetryRunWith() throws Exception {
        JsonNode settings = mapper.readTree(
                "{\"status\":\"ENABLED\",\"groupName\":\"builds\",\"streamName\":\"web\"}");
        ObjectNode request = mapper.createObjectNode();
        request.putObject("logsConfigOverride").set("cloudWatchLogs", settings);

        JsonNode started = start(request);

        assertEquals(settings, started.path("logs").path("cloudWatchLogs"));
        assertEquals(settings, retry(started.path("id").asString()).path("logs").path("cloudWatchLogs"));
    }

    private JsonNode start(ObjectNode request) throws Exception {
        request.put("projectName", PROJECT);
        Response response = handler.handle("StartBuild", request, REGION, ACCOUNT);
        return mapper.valueToTree(response.getEntity()).path("build");
    }

    private JsonNode retry(String buildId) throws Exception {
        ObjectNode request = mapper.createObjectNode();
        request.put("id", buildId);
        Response response = handler.handle("RetryBuild", request, REGION, ACCOUNT);
        return mapper.valueToTree(response.getEntity()).path("build");
    }

    private Build runBuild() {
        ArgumentCaptor<Build> build = ArgumentCaptor.forClass(Build.class);
        verify(runner).startBuild(eq(REGION), build.capture(), any(), any());
        return build.getValue();
    }

    private Build retriedRun() {
        ArgumentCaptor<Build> builds = ArgumentCaptor.forClass(Build.class);
        verify(runner, times(2)).startBuild(eq(REGION), builds.capture(), any(), any());
        return builds.getAllValues().get(1);
    }
}
