package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.codebuild.CodeBuildJsonHandler;
import io.floci.aws.services.codebuild.CodeBuildRunner;
import io.floci.aws.services.codebuild.CodeBuildService;
import io.floci.aws.services.codebuild.model.Project;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** The CodeBuild CFN provisioner in isolation, with the handler mocked but for what an update leaves to roll back. */
class CodeBuildCfnProvisionerTest {

    private final CodeBuildJsonHandler handler = mock(CodeBuildJsonHandler.class);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final CodeBuildService service =
            new CodeBuildService(mock(CodeBuildRunner.class), mock(EmulatorConfig.class), null);
    private final CodeBuildCfnProvisioner provisioner =
            new CodeBuildCfnProvisioner(handler, service, mock(RegionResolver.class), mapper);
    private final CodeBuildCfnProvisioner stored = new CodeBuildCfnProvisioner(
            new CodeBuildJsonHandler(service, mapper, null), service, mock(RegionResolver.class), mapper);

    private ProvisionContext ctx() {
        return update(null, null);
    }

    private static ProvisionContext update(String physicalId, JsonNode prior) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        return new ProvisionContext(engine, "us-east-1", "000000000000", "cfn-stack", physicalId, event -> { }, prior);
    }

    @Test
    void projectPropertiesAreLoweredIncludingIrregularBuildspec() throws Exception {
        ObjectNode project = mapper.createObjectNode();
        project.putObject("project").put("arn",
                "arn:aws:codebuild:us-east-1:000000000000:project/installer");
        when(handler.handle(eq("CreateProject"), any(), eq("us-east-1"), eq("000000000000")))
                .thenReturn(Response.ok(project).build());

        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "installer");
        props.put("ServiceRole", "arn:aws:iam::000000000000:role/build");
        ObjectNode source = props.putObject("Source");
        source.put("Type", "CODEPIPELINE");
        source.put("BuildSpec", "version: 0.2");
        props.putObject("Artifacts").put("Type", "CODEPIPELINE");
        ObjectNode environment = props.putObject("Environment");
        environment.put("ComputeType", "BUILD_GENERAL1_MEDIUM");
        environment.put("Image", "aws/codebuild/standard:7.0");
        environment.putArray("EnvironmentVariables").addObject()
                .put("Name", "PREFIX").put("Value", "AWSAccelerator").put("Type", "PLAINTEXT");

        StackResource r = new StackResource();
        r.setLogicalId("Installer");
        r.setResourceType("AWS::CodeBuild::Project");
        r.setAttributes(new HashMap<>());
        provisioner.provision(r, props, ctx());

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(handler).handle(eq("CreateProject"), request.capture(), eq("us-east-1"), eq("000000000000"));
        JsonNode sent = request.getValue();
        assertEquals("installer", sent.path("name").asString());
        assertEquals("CODEPIPELINE", sent.path("source").path("type").asString());
        assertEquals("version: 0.2", sent.path("source").path("buildspec").asString());
        assertEquals("BUILD_GENERAL1_MEDIUM", sent.path("environment").path("computeType").asString());
        assertEquals("PREFIX", sent.path("environment").path("environmentVariables")
                .get(0).path("name").asString());

        assertEquals("installer", r.getPhysicalId());
        assertEquals("arn:aws:codebuild:us-east-1:000000000000:project/installer",
                r.getAttributes().get("Arn"));
    }

    @Test
    void aDeleteFailsUnlessTheProjectIsGoneAlready() throws Exception {
        AwsException failure = new AwsException("InternalFailure", "try again", 500);
        when(handler.handle(eq("DeleteProject"), any(), any(), any()))
                .thenThrow(new AwsException("ResourceNotFoundException", "Project not found: installer", 400))
                .thenThrow(failure);

        provisioner.delete("AWS::CodeBuild::Project", "installer", "us-east-1");
        assertSame(failure, assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::CodeBuild::Project", "installer", "us-east-1")));
    }

    @Test
    void existingPhysicalIdRoutesToUpdateProject() throws Exception {
        when(handler.handle(eq("UpdateProject"), any(), any(), any()))
                .thenReturn(Response.ok(mapper.createObjectNode()).build());
        StackResource r = new StackResource();
        r.setLogicalId("Installer");
        r.setResourceType("AWS::CodeBuild::Project");
        r.setAttributes(new HashMap<>());
        r.setPhysicalId("installer");

        ObjectNode props = properties("installer", "one");
        stored.provision(resource(), props, ctx());
        provisioner.provision(r, props, update("installer", props));

        verify(handler).handle(eq("UpdateProject"), any(), eq("us-east-1"), eq("000000000000"));
    }

    @Test
    void mapEntityFromHandlerIsConvertedNotDropped() throws Exception {
        // The real handler returns Response.ok(Map.of(...)) — a Map/POJO entity, never a JsonNode —
        // so a plain instanceof check silently drops the project and falls back to the guessed ARN.
        Map<String, Object> project = new HashMap<>();
        project.put("arn", "arn:aws:codebuild:us-east-1:000000000000:project/from-handler");
        Map<String, Object> entity = Map.of("project", project);
        when(handler.handle(eq("CreateProject"), any(), eq("us-east-1"), eq("000000000000")))
                .thenReturn(Response.ok(entity).build());

        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "installer");
        StackResource r = new StackResource();
        r.setLogicalId("Installer");
        r.setResourceType("AWS::CodeBuild::Project");
        r.setAttributes(new HashMap<>());

        provisioner.provision(r, props, ctx());

        assertEquals("arn:aws:codebuild:us-east-1:000000000000:project/from-handler",
                r.getAttributes().get("Arn"));
    }

    @Test
    void aProjectWithoutTriggersOrVisibilityMakesNoFurtherCall() throws Exception {
        when(handler.handle(eq("CreateProject"), any(), any(), any()))
                .thenReturn(Response.ok(mapper.createObjectNode()).build());

        provisioner.provision(resource(), mapper.createObjectNode().put("Name", "installer"), ctx());

        verify(handler).handle(eq("CreateProject"), any(), any(), any());
        verifyNoMoreInteractions(handler);
    }

    @Test
    void triggersAndVisibilityAreAppliedToTheCreatedProject() throws Exception {
        when(handler.handle(any(), any(), any(), any()))
                .thenAnswer(inv -> Response.ok(mapper.createObjectNode()).build());
        ObjectNode props = mapper.createObjectNode().put("Name", "installer").put("Visibility", "PUBLIC_READ")
                .put("ResourceAccessRole", "arn:aws:iam::000000000000:role/public");
        ObjectNode triggers = props.putObject("Triggers").put("Webhook", "true").put("BuildType", "BUILD");
        triggers.putArray("FilterGroups").addArray().addObject().put("Type", "EVENT").put("Pattern", "PUSH")
                .put("ExcludeMatchedPattern", false);
        triggers.putObject("ScopeConfiguration").put("Name", "acme").put("Scope", "GITHUB_ORGANIZATION");
        triggers.putObject("PullRequestBuildPolicy").put("RequiresCommentApproval", "DISABLED");

        provisioner.provision(resource(), props, ctx());

        verify(handler).handle("CreateWebhook", mapper.readTree("""
                {"projectName":"installer","buildType":"BUILD",
                 "filterGroups":[[{"type":"EVENT","pattern":"PUSH","excludeMatchedPattern":false}]],
                 "scopeConfiguration":{"name":"acme","scope":"GITHUB_ORGANIZATION"},
                 "pullRequestBuildPolicy":{"requiresCommentApproval":"DISABLED"}}"""), "us-east-1", "000000000000");
        verify(handler).handle("UpdateProjectVisibility", mapper.readTree("""
                {"projectArn":"arn:aws:codebuild:us-east-1:000000000000:project/installer",
                 "projectVisibility":"PUBLIC_READ","resourceAccessRole":"arn:aws:iam::000000000000:role/public"}"""),
                "us-east-1", "000000000000");
    }

    @Test
    void aWebhookThatIsAsTheTemplateAsksIsLeftAlone() throws Exception {
        existingWebhook("""
                {"payloadUrl":"http://localhost/hook","manualCreation":true,"status":"ACTIVE",
                 "filterGroups":[[{"type":"EVENT","pattern":"PUSH"}]]}""");
        ObjectNode props = mapper.createObjectNode().put("Name", "installer");
        props.putObject("Triggers").put("Webhook", true).putArray("FilterGroups").addArray().addObject()
                .put("Type", "EVENT").put("Pattern", "PUSH");

        updateInstaller(props);

        verify(handler).handle(eq("UpdateProject"), any(), any(), any());
        verifyNoMoreInteractions(handler);
    }

    @Test
    void webhookSettingsTheTemplateDroppedGoBackToTheirDefaults() throws Exception {
        existingWebhook("""
                {"payloadUrl":"http://localhost/hook","branchFilter":"main","buildType":"BUILD_BATCH",
                 "filterGroups":[[{"type":"EVENT","pattern":"PUSH"}]],
                 "pullRequestBuildPolicy":{"requiresCommentApproval":"DISABLED"}}""");
        ObjectNode props = mapper.createObjectNode().put("Name", "installer");
        props.putObject("Triggers").put("Webhook", true);

        updateInstaller(props);

        verify(handler).handle("UpdateWebhook", mapper.readTree("""
                {"projectName":"installer","branchFilter":"","buildType":"BUILD","filterGroups":[],
                 "pullRequestBuildPolicy":{"requiresCommentApproval":"ALL_PULL_REQUESTS"}}"""),
                "us-east-1", "000000000000");
    }

    /** They are not what the template says any more: others changed them, and the update was not asked to. */
    @Test
    void anUpdateOfAnotherPropertyLeavesTheVisibilityAndTheWebhook() throws Exception {
        existingWebhook("{\"payloadUrl\":\"http://localhost/hook\",\"branchFilter\":\"outside\"}");

        updateInstaller(visible("one", "PUSH", true), visible("two", "PUSH", true));

        verify(handler).handle(eq("UpdateProject"), any(), any(), any());
        verifyNoMoreInteractions(handler);
    }

    /** One request writes both, so the other is named as it is, or not at all: it may be changed outside the stack. */
    @ParameterizedTest
    @CsvSource(textBlock = """
            PUBLIC_READ, one, PUBLIC_READ, two, PRIVATE, two
            PUBLIC_READ, one, PRIVATE, one, PRIVATE,
            '', one, '', two, PUBLIC_READ, two
            '', one, PUBLIC_READ, one, PUBLIC_READ,
            """)
    void anUpdateOfTheVisibilityOrTheRoleLeavesTheOther(String before, String roleBefore, String now, String roleNow,
                                                       String written, String roleWritten) throws Exception {
        String held = "PUBLIC_READ".equals(before) ? "PRIVATE" : "PUBLIC_READ";
        ObjectNode answer = mapper.createObjectNode();
        answer.putObject("project").put("projectVisibility", held);
        when(handler.handle(any(), any(), any(), any())).thenAnswer(inv -> Response.ok(answer).build());

        updateInstaller(viewed(before, roleBefore), viewed(now, roleNow));

        ObjectNode request = mapper.createObjectNode()
                .put("projectArn", "arn:aws:codebuild:us-east-1:000000000000:project/installer")
                .put("projectVisibility", written);
        if (roleWritten != null) {
            request.put("resourceAccessRole", roleWritten);
        }
        verify(handler).handle("UpdateProjectVisibility", request, "us-east-1", "000000000000");
    }

    private ObjectNode viewed(String visibility, String role) {
        ObjectNode props = properties("installer", "one").put("ResourceAccessRole", role);
        return visibility.isEmpty() ? props : props.put("Visibility", visibility);
    }

    /** A webhook goes with the one that the template before asked for. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anUpdateTakesAwayTheWebhookOfItsStackAlone(boolean ofTheStack) throws Exception {
        existingWebhook("{\"payloadUrl\":\"http://localhost/hook\"}");

        updateInstaller(visible("one", "PUSH", ofTheStack), visible("one", "RELEASED", false));

        verify(handler).handle(eq("UpdateProject"), any(), any(), any());
        verify(handler, times(ofTheStack ? 1 : 0)).handle("DeleteWebhook",
                mapper.createObjectNode().put("projectName", "installer"), "us-east-1", "000000000000");
        verifyNoMoreInteractions(handler);
    }

    private ObjectNode visible(String description, String event, boolean webhook) {
        ObjectNode props = properties("installer", description).put("Visibility", "PUBLIC_READ");
        props.putObject("Triggers").put("Webhook", webhook).putArray("FilterGroups").addArray().addObject()
                .put("Type", "EVENT").put("Pattern", event);
        return props;
    }

    private void existingWebhook(String webhook) throws Exception {
        ObjectNode answer = mapper.createObjectNode();
        answer.putObject("project").set("webhook", mapper.readTree(webhook));
        when(handler.handle(any(), any(), any(), any())).thenAnswer(inv -> Response.ok(answer).build());
    }

    private void updateInstaller(ObjectNode props) {
        updateInstaller(properties("installer", "one"), props);
    }

    private void updateInstaller(ObjectNode before, ObjectNode props) {
        stored.provision(resource(), properties("installer", "one"), ctx());
        StackResource installed = resource();
        installed.setPhysicalId("installer");
        provisioner.provision(installed, props, update("installer", before));
    }

    /** The one an update changed is gone when its rollback comes, or another has its name. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anUpdateIsRolledBackOnTheProjectItChangedOnly(boolean another) {
        StackResource r = resource();
        stored.provision(r, properties("installer", "one"), ctx());
        stored.provision(r, properties("installer", "two"), update("installer", properties("installer", "one")));
        service.deleteProject("us-east-1", "installer");
        Project made = another ? madeOutside("installer") : null;

        assertThrows(AwsException.class, () -> stored.rollbackUpdate(r));

        assertEquals(another ? List.of("installer") : List.of(), service.listProjects("us-east-1"));
        if (another) {
            assertSame(made, project("installer"));
            assertEquals("three", made.getDescription());
        }
    }

    /** The rollback deletes the project a replacement made, and not one made since under its name. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aReplacementIsRolledBackOnTheProjectItMadeOnly(boolean another) {
        StackResource r = resource();
        stored.provision(r, properties("first", "one"), ctx());
        Map<String, String> before = new HashMap<>(r.getAttributes());
        ProvisionContext ctx = update("first", properties("first", "one"));
        stored.provision(r, properties("second", "two"), ctx);
        ReplacementCleanup.record(r, ctx, before);
        if (another) {
            service.deleteProject("us-east-1", "second");
            madeOutside("second");
        }

        stored.rollbackUpdate(r);

        assertEquals("first", r.getPhysicalId());
        assertEquals("one", project("first").getDescription());
        assertEquals(another ? 2 : 1, service.listProjects("us-east-1").size());
    }

    private Project madeOutside(String name) {
        stored.provision(resource(), properties(name, "three"), ctx());
        Project project = project(name);
        project.setCreated(1.0);
        return project;
    }

    private Project project(String name) {
        return service.batchGetProjects("us-east-1", List.of(name)).getFirst();
    }

    private static StackResource resource() {
        StackResource r = new StackResource();
        r.setLogicalId("Installer");
        r.setResourceType("AWS::CodeBuild::Project");
        r.setAttributes(new HashMap<>());
        return r;
    }

    private ObjectNode properties(String name, String description) {
        ObjectNode props = mapper.createObjectNode().put("Name", name).put("Description", description)
                .put("ServiceRole", "arn:aws:iam::000000000000:role/build");
        props.putObject("Source").put("Type", "NO_SOURCE").put("BuildSpec", "version: 0.2");
        props.putObject("Artifacts").put("Type", "NO_ARTIFACTS");
        props.putObject("Environment").put("Type", "LINUX_CONTAINER").put("Image", "busybox")
                .put("ComputeType", "BUILD_GENERAL1_SMALL");
        return props;
    }
}
