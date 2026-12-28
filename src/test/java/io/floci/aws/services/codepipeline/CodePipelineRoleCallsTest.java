package io.floci.aws.services.codepipeline;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.codebuild.CodeBuildService;
import io.floci.aws.services.codebuild.model.Build;
import io.floci.aws.services.codedeploy.CodeDeployService;
import io.floci.aws.services.codedeploy.model.Deployment;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.TestTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Each call a running pipeline makes is preceded by the check of the role its action or rule makes it as, on the
 * request it sends, those that only follow a build or a deployment among them.
 */
class CodePipelineRoleCallsTest {

    private static final String REGION = "eu-west-1";
    private static final String ACCOUNT = "111122223333";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final CodeBuildService builds = mock(CodeBuildService.class);
    private final CodeDeployService deployments = mock(CodeDeployService.class);
    private final LambdaService lambda = mock(LambdaService.class);
    private final S3Service s3 = mock(S3Service.class);
    private final CodePipelineRoleAccess access = mock(CodePipelineRoleAccess.class);
    private final TestTime time = TestTime.create();
    private final CodePipelineService service = new CodePipelineService(new InMemoryStorageFactory(ACCOUNT), mapper,
            builds, deployments, lambda, s3, access, new CodePipelineEventPublisher(null, null, access, mapper), 500L,
            1L, TimeUnit.SECONDS.toNanos(5), () -> { }, time.scheduler());
    private final PipelineExecutionWaits executions = new PipelineExecutionWaits(mapper, REGION, ACCOUNT,
            Duration.ofSeconds(10));

    @BeforeEach
    void functionsSucceed() {
        when(lambda.invoke(eq(REGION), eq("last"), any(byte[].class), any(InvocationType.class)))
                .thenReturn(new InvokeResult(200, null, null, null, "1"));
    }

    @AfterEach
    void shutdown() {
        service.shutdown();
    }

    @Test
    void aBuildIsStartedAndFollowedAsTheActionsRole() {
        when(builds.startBuild(REGION, ACCOUNT, "app", null, null, null, null, null, null, null))
                .thenReturn(build(false));
        when(builds.getBuild(REGION, ACCOUNT, "app:1")).thenReturn(build(true));

        run("Succeeded", "Build", "CodeBuild", "\"ProjectName\":\"app\"");

        verifyCheckedThen("codebuild:StartBuild", "{\"projectName\":\"app\"}", builds, sent ->
                sent.startBuild(REGION, ACCOUNT, "app", null, null, null, null, null, null, null));
        verifyCheckedThen("codebuild:BatchGetBuilds", "{\"ids\":[\"app:1\"]}", builds, sent ->
                sent.getBuild(REGION, ACCOUNT, "app:1"));
    }

    @Test
    void aBuildOfARoleOfAnotherAccountRunsInThatAccount() {
        String other = "444455556666";
        when(builds.startBuild(REGION, other, "app", null, null, null, null, null, null, null))
                .thenReturn(build(false));
        when(builds.getBuild(REGION, other, "app:1")).thenReturn(build(true));
        String action = mapper.readValue(action("Build", "CodeBuild", "\"ProjectName\":\"app\""), ObjectNode.class)
                .put("roleArn", "arn:aws:iam::" + other + ":role/build").toString();
        createPipeline("calls", "{\"name\":\"First\",\"actions\":[" + action + "]}");

        executions.awaitStatus(service, "calls", start("calls"), "Succeeded");

        verify(builds).getBuild(REGION, other, "app:1");
    }

    /** A project, a fleet and a function of the action's Region, not those by the same name in the pipeline's. */
    @Test
    void anActionsCallsAreMadeInTheRegionItNames() {
        String other = "us-west-2";
        when(builds.startBuild(other, ACCOUNT, "app", null, null, null, null, null, null, null))
                .thenReturn(build(false));
        when(builds.getBuild(other, ACCOUNT, "app:1")).thenReturn(build(true));
        Deployment deployment = new Deployment();
        deployment.setStatus("Succeeded");
        when(deployments.createDeployment(other, "app", "fleet", null, null, "CodePipeline execution"))
                .thenReturn("d-1");
        when(deployments.getDeployment(other, "d-1")).thenReturn(deployment);
        when(lambda.invoke(eq(other), eq("check"), any(byte[].class), any(InvocationType.class)))
                .thenReturn(new InvokeResult(200, null, null, null, "1"));
        String actions = Stream.of(action("Build", "CodeBuild", "\"ProjectName\":\"app\""),
                        action("Deploy", "CodeDeploy", "\"ApplicationName\":\"app\",\"DeploymentGroupName\":\"fleet\""),
                        action("Invoke", "Lambda", "\"FunctionName\":\"check\""))
                .map(action -> mapper.readValue(action, ObjectNode.class).put("region", other).toString())
                .collect(Collectors.joining(","));
        createPipeline("calls", "{\"name\":\"First\",\"actions\":[" + actions + "]}");

        executions.awaitStatus(service, "calls", start("calls"), "Succeeded");

        verify(builds).getBuild(other, ACCOUNT, "app:1");
        verify(deployments).getDeployment(other, "d-1");
        verify(lambda).invoke(eq(other), eq("check"), any(byte[].class), any(InvocationType.class));
    }

    @Test
    void aBuildTheRoleMayNotFollowFailsItsAction() {
        when(builds.startBuild(REGION, ACCOUNT, "app", null, null, null, null, null, null, null))
                .thenReturn(build(false));
        refuse("codebuild:BatchGetBuilds");

        JsonNode execution = run("Failed", "Build", "CodeBuild", "\"ProjectName\":\"app\"");

        assertEquals("Action Act failed: refused codebuild:BatchGetBuilds", execution.path("statusSummary").asString());
    }

    @Test
    void aDeploymentIsCreatedAndFollowedAsTheActionsRole() {
        Deployment deployment = new Deployment();
        deployment.setStatus("Succeeded");
        when(deployments.createDeployment(REGION, "app", "fleet", null, null, "CodePipeline execution"))
                .thenReturn("d-1");
        when(deployments.getDeployment(REGION, "d-1")).thenReturn(deployment);

        run("Succeeded", "Deploy", "CodeDeploy",
                "\"ApplicationName\":\"app\",\"DeploymentGroupName\":\"fleet\"");

        verifyCheckedThen("codedeploy:CreateDeployment",
                "{\"applicationName\":\"app\",\"deploymentGroupName\":\"fleet\"}", deployments, sent ->
                sent.createDeployment(REGION, "app", "fleet", null, null, "CodePipeline execution"));
        verifyCheckedThen("codedeploy:GetDeployment", "{\"deploymentId\":\"d-1\"}", deployments, sent ->
                sent.getDeployment(REGION, "d-1"));
    }

    @Test
    void aRuleInvokesNoFunctionItsRoleMayNot() {
        refuse("lambda:Invoke");
        createPipeline("gated", """
                {"name":"First","beforeEntry":{"conditions":[{"result":"FAIL","rules":[{"name":"Check",
                  "ruleTypeId":{"category":"Rule","owner":"AWS","provider":"LambdaInvoke","version":"1"},
                  "roleArn":"arn:aws:iam::111122223333:role/rule","configuration":{"FunctionName":"gate"}}]}]},
                 "actions":[%s]}""".formatted(action("Build", "CodeBuild", "\"ProjectName\":\"app\"")));

        JsonNode execution = executions.awaitStatus(service, "gated", start("gated"), "Failed");

        assertEquals("Condition BEFORE_ENTRY failed in stage First.", execution.path("statusSummary").asString());
        verify(access).require(any(), argThat(rule -> "Check".equals(rule.path("name").asString())),
                eq("lambda:Invoke"), eq(mapper.readTree("{\"FunctionName\":\"gate\"}")));
        verifyNoInteractions(lambda, builds);
    }

    /** A pipeline whose role may not read its source is created, and the sources of the others are still polled. */
    @Test
    void aSourceItsRoleMayNotReadIsNotPolled() {
        when(s3.headObject("open", "app.zip")).thenReturn(object("one"));
        doThrow(refusal("s3:HeadObject")).when(access).require(any(), any(), eq("s3:HeadObject"),
                eq(mapper.readTree("{\"Bucket\":\"closed\",\"Key\":\"app.zip\"}")));
        createPipeline("a-closed", source("closed"));
        createPipeline("b-open", source("open"));
        service.resumePersistedExecutions();

        when(s3.headObject("open", "app.zip")).thenReturn(object("two"));
        time.advance(Duration.ofMillis(500));

        assertEquals(1, executionsOf("b-open"));
        assertEquals(0, executionsOf("a-closed"));
        verify(s3, never()).headObject("closed", "app.zip");
    }

    /** Runs a pipeline of one action, and one invoking a function, until it has {@code status}. */
    private JsonNode run(String status, String category, String provider, String configuration) {
        createPipeline("calls", "{\"name\":\"First\",\"actions\":[" + action(category, provider, configuration) + "]}");
        return executions.awaitStatus(service, "calls", start("calls"), status);
    }

    private void createPipeline(String name, String firstStage) {
        service.handle("CreatePipeline", mapper.readTree("""
                {"pipeline":{"name":"%s","roleArn":"arn:aws:iam::111122223333:role/pipeline",
                 "artifactStore":{"type":"S3","location":"artifacts"},"stages":[%s,{"name":"Last","actions":[%s]}]}}"""
                .formatted(name, firstStage, action("Invoke", "Lambda", "\"FunctionName\":\"last\""))),
                REGION, ACCOUNT);
    }

    private static String action(String category, String provider, String configuration) {
        return """
                {"name":"Act","configuration":{%s},
                 "actionTypeId":{"category":"%s","owner":"AWS","provider":"%s","version":"1"}}"""
                .formatted(configuration, category, provider);
    }

    private static String source(String bucket) {
        return "{\"name\":\"First\",\"actions\":[" + action("Source", "S3",
                "\"S3Bucket\":\"" + bucket + "\",\"S3ObjectKey\":\"app.zip\"") + "]}";
    }

    private String start(String pipeline) {
        return service.handle("StartPipelineExecution", mapper.createObjectNode().put("name", pipeline), REGION,
                ACCOUNT).path("pipelineExecutionId").asString();
    }

    private int executionsOf(String pipeline) {
        return service.handle("ListPipelineExecutions", mapper.createObjectNode().put("pipelineName", pipeline),
                REGION, ACCOUNT).path("pipelineExecutionSummaries").size();
    }

    /** Verifies that {@code request} was checked for {@code operation} right before {@code call} was made. */
    private <T> void verifyCheckedThen(String operation, String request, T called, Consumer<T> call) {
        InOrder order = inOrder(access, called);
        order.verify(access).require(any(), argThat(action -> "Act".equals(action.path("name").asString())),
                eq(operation), eq(mapper.readTree(request)));
        call.accept(order.verify(called));
    }

    private static Build build(boolean complete) {
        Build build = new Build();
        build.setId("app:1");
        build.setBuildComplete(complete);
        build.setBuildStatus(complete ? "SUCCEEDED" : "IN_PROGRESS");
        return build;
    }

    private static S3Object object(String version) {
        S3Object object = new S3Object();
        object.setVersionId(version);
        return object;
    }

    private void refuse(String operation) {
        doThrow(refusal(operation)).when(access).require(any(), any(), eq(operation), any());
    }

    private static AwsException refusal(String operation) {
        return new AwsException("AccessDeniedException", "refused " + operation, 403);
    }
}
