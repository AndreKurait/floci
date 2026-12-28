package io.floci.aws.services.codepipeline;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.codedeploy.CodeDeployService;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * Under IAM enforcement a pipeline's actions make their calls as the pipeline's role, which has to trust CodePipeline
 * for the pipeline, or as the role an action names, which has to trust the pipeline's. Every pipeline here reads its
 * source as a role of the source action's own, and makes the next action's call as its own role.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CodePipelineRoleIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String OTHER = "444455556666";
    private static final String REGION = "us-east-1";
    private static final String OTHER_REGION = "us-west-2";
    private static final String OWN = REGION + ":" + ACCOUNT + ":";

    /**
     * An action, its configuration, what the role needs and on what, what its service answers a role that may: nothing
     * where the test makes the target, else that there is none, and what the role needs beside it.
     */
    enum Action {
        S3("Deploy", "S3", "'BucketName':'%1$s','ObjectKey':'out.zip','Extract':'false'", "s3:PutObject",
                "arn:aws:s3:::%s/out.zip", ""),
        LAMBDA("Invoke", "Lambda", "'FunctionName':'%1$s'", "lambda:InvokeFunction",
                "arn:aws:lambda:" + OWN + "function:%s", "Function not found"),
        CODEBUILD("Build", "CodeBuild", "'ProjectName':'%1$s'", "codebuild:StartBuild",
                "arn:aws:codebuild:" + OWN + "project/%s", "%s"),
        CODEDEPLOY("Deploy", "CodeDeploy", "'ApplicationName':'%1$s','DeploymentGroupName':'%1$s'",
                "codedeploy:CreateDeployment", "arn:aws:codedeploy:" + OWN + "deploymentgroup:%1$s/%1$s",
                "No application found", "codedeploy:GetApplicationRevision"),
        CODEPIPELINE("Invoke", "CodePipeline", "'PipelineName':'%1$s-nested'", "codepipeline:StartPipelineExecution",
                "arn:aws:codepipeline:" + OWN + "%s-nested", "Pipeline not found");

        private final String category;
        private final String provider;
        private final String configuration;
        private final String permission;
        private final String resource;
        private final String answer;
        private final List<String> besides;

        Action(String category, String provider, String configuration, String permission, String resource,
               String answer, String... besides) {
            this.category = category;
            this.provider = provider;
            this.configuration = configuration.replace('\'', '"');
            this.permission = permission;
            this.resource = resource;
            this.answer = answer;
            this.besides = List.of(besides);
        }

        /** The statements that allow the action's own permission on {@code resource}, and the others it needs. */
        private String[] on(String resource) {
            return Stream.concat(Stream.of(statement(permission, resource)),
                    besides.stream().map(other -> statement(other, "*"))).toArray(String[]::new);
        }
    }

    @Inject
    CodePipelineService pipelines;

    @Inject
    IamService iam;

    @Inject
    S3Service s3;

    @Inject
    KmsService kms;

    @Inject
    CodeDeployService deployments;

    @InjectSpy
    SnsService sns;

    @Inject
    ObjectMapper mapper;

    private final String target = "pipeline-role-" + System.nanoTime();
    private final String sourceRole = target + "-source";
    private final String object = "arn:aws:s3:::" + target + "/app.zip";

    @BeforeEach
    void setUp() {
        s3.createBucket(target, REGION);
        s3.putBucketVersioning(target, "Enabled");
        s3.putObject(target, "app.zip", "source".getBytes(StandardCharsets.UTF_8), "application/zip", Map.of());
        iam.createRole(target, "/", trust("\"Service\":\"codepipeline.amazonaws.com\""), null, 0, null);
        allow(target, "s3:PutObject", "arn:aws:s3:::none/*");
        iam.createRole(sourceRole, "/", trust("\"AWS\":\"arn:aws:iam::" + ACCOUNT + ":role/" + target + "\""), null, 0,
                null);
        allow(sourceRole, "s3:GetObject", object);
    }

    @AfterEach
    void cleanUp() {
        call("DeletePipeline", "{\"name\":\"" + target + "\"}");
        for (String role : List.of(target, sourceRole)) {
            iam.deleteRolePolicy(role, "Calls");
            iam.deleteRole(role);
        }
    }

    @ParameterizedTest
    @EnumSource(Action.class)
    void anActionIsMadeOnlyByARoleAllowedTheRequestItSends(Action action) {
        createPipeline(action.category, action.provider, action.configuration.formatted(target));
        allowStatements(target, action.on(action.resource.formatted("another")));

        String refusal = failureOf("Next");
        assertTrue(refusal.contains("is not authorized to perform: " + action.permission), refusal);

        for (String other : action.besides) {
            allow(target, action.permission, action.resource.formatted(target));
            refusal = failureOf("Next");
            assertTrue(refusal.contains("is not authorized to perform: " + other), refusal);
        }

        allowStatements(target, action.on(action.resource.formatted(target)));
        String failure = failureOf("Next");

        assertTrue(action.answer.isEmpty() ? failure.isEmpty()
                : !failure.contains("not authorized") && failure.contains(action.answer.formatted(target)), failure);
    }

    /**
     * A role of another account makes the call in its account, where the CodeDeploy application and the pipeline are
     * that the action finds; the one of the pipeline's account by the same name is not what it asks for.
     */
    @ParameterizedTest
    @CsvSource({"LAMBDA, Function not found", "CODEBUILD, pipeline-role-", "CODEDEPLOY, No Deployment Group found",
            "CODEPIPELINE,"})
    void anActionOfARoleOfAnotherAccountUsesTheResourcesOfThatAccount(Action action, String answer) {
        String resource = action.resource.formatted(target);
        createRoleOfTheOtherAccount();
        RequestScopes.runAs(OTHER, REGION, () -> deployments.createApplication(REGION, target, "Server", List.of()));
        call("CreatePipeline", pipeline(target + "-nested", "", "Approval", "Manual", ""), OTHER);
        createPipeline(otherRole(), action.category, action.provider, action.configuration.formatted(target));
        try {
            allowTheOtherRole(action.on(resource));
            String refusal = failureOf("Next");
            assertTrue(refusal.contains("is not authorized to perform: " + action.permission + " on resource: "
                    + resource.replace(ACCOUNT, OTHER)), refusal);

            allowTheOtherRole(action.on(resource.replace(ACCOUNT, OTHER)));
            String failure = failureOf("Next");
            assertTrue(answer == null ? failure.isEmpty()
                    : !failure.contains("not authorized") && failure.contains(answer), failure);
        } finally {
            call("DeletePipeline", "{\"name\":\"" + target + "-nested\"}", OTHER);
            RequestScopes.runAs(OTHER, REGION, () -> deployments.deleteApplication(REGION, target));
            deleteRoleOfTheOtherAccount();
        }
    }

    /** "Specifying the key ID will use the key from the other account", as the S3 deploy action's page has it. */
    @Test
    void aKeyIdOfAnActionOfARoleOfAnotherAccountIsAKeyOfThatAccount() {
        String bucket = target + "-other";
        createRoleOfTheOtherAccount();
        KmsKey key = RequestScopes.callAs(OTHER, REGION, () -> {
            s3.createBucket(bucket, REGION);
            return kms.createKey(target, REGION);
        });
        createPipeline(otherRole(), "Deploy", "S3", Action.S3.configuration.formatted(bucket)
                + ",\"KMSEncryptionKeyARN\":\"" + key.getKeyId() + "\"");
        try {
            allowTheOtherRole("s3:PutObject", "*");
            String refusal = failureOf("Next");
            assertTrue(refusal.contains("is not authorized to perform: kms:GenerateDataKey"), refusal);

            allowTheOtherRole("*", "*");
            assertEquals("", failureOf("Next"));
            assertEquals(key.getArn(), RequestScopes.callAs(OTHER, REGION, () ->
                    s3.headObject(bucket, "out.zip")).getSseKmsKeyId());
        } finally {
            deleteRoleOfTheOtherAccount();
        }
    }

    /**
     * A source is polled and read in one and the same bucket, of the account of the action's role or of the pipeline's,
     * and only while the role may: the change made while it may not starts the pipeline once it may again.
     */
    @ParameterizedTest
    @ValueSource(strings = {ACCOUNT, OTHER})
    void aSourceOfEitherAccountIsPolledAndReadOnlyWhileARoleOfAnotherAccountMay(String owner) {
        String bucket = target + "-source";
        createRoleOfTheOtherAccount();
        allowStatements(target, statement("sts:AssumeRole", otherRole()),
                statement("s3:PutObject", "arn:aws:s3:::" + target + "/out.zip"));
        RequestScopes.runAs(owner, REGION, () -> s3.createBucket(bucket, REGION));
        putSource(owner, bucket, "first");
        letTheOtherRoleRead(owner, bucket, "app.zip");
        call("CreatePipeline", pipeline(target, "", "Deploy", "S3", Action.S3.configuration.formatted(target))
                .replace("arn:aws:iam::" + ACCOUNT + ":role/" + sourceRole, otherRole())
                .replace("\"S3Bucket\":\"" + target, "\"S3Bucket\":\"" + bucket)
                .replace("\"PollForSourceChanges\":\"false\"", "\"PollForSourceChanges\":\"true\""));
        try {
            letTheOtherRoleRead(owner, bucket, "none");
            putSource(owner, bucket, "second");
            String refusal = failureOf("Source");
            assertTrue(refusal.contains("is not authorized to perform: s3:GetObject on"), refusal);
            assertEquals(List.of(), polledExecutions());

            letTheOtherRoleRead(owner, bucket, "app.zip");
            await().atMost(Duration.ofSeconds(20)).until(() -> !polledExecutions().isEmpty());
            awaitEnd(polledExecutions().getFirst());
            assertEquals("Succeeded", status("Next"));
            assertEquals("second", new String(s3.getObject(target, "out.zip").getData(), StandardCharsets.UTF_8));
        } finally {
            deleteRoleOfTheOtherAccount();
        }
    }

    /** A bucket of the pipeline's account is one the role of another account may use when its policy lets it too. */
    @Test
    void aRoleOfAnotherAccountWritesToABucketOfThePipelinesAccountThatLetsIt() {
        createRoleOfTheOtherAccount();
        createPipeline(otherRole(), "Deploy", "S3", Action.S3.configuration.formatted(target));
        try {
            allowTheOtherRole("s3:PutObject", "arn:aws:s3:::" + target + "/out.zip");
            String refusal = failureOf("Next");
            assertTrue(refusal.contains("is not authorized to perform: s3:PutObject"), refusal);

            s3.putBucketPolicy(target, """
                    {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},
                     "Action":"s3:PutObject","Resource":"arn:aws:s3:::%s/*"}]}""".formatted(otherRole(), target));
            assertEquals("", failureOf("Next"));
            assertEquals("source", new String(s3.getObject(target, "out.zip").getData(), StandardCharsets.UTF_8));
        } finally {
            deleteRoleOfTheOtherAccount();
        }
    }

    @Test
    void aSourceIsReadOnlyByARoleAllowedTheVersionItNames() {
        createPipeline("Deploy", "S3", Action.S3.configuration.formatted(target));
        allow(target, "s3:PutObject", "*");
        String version = s3.headObject(target, "app.zip").getVersionId();

        assertEquals("", failureOf("Source"));
        String refusal = failureOf("Source", version);
        assertTrue(refusal.contains("is not authorized to perform: s3:GetObjectVersion"), refusal);

        allow(sourceRole, "s3:GetObjectVersion", object);
        assertEquals("", failureOf("Source", version));
        refusal = failureOf("Source");
        assertTrue(refusal.contains("is not authorized to perform: s3:GetObject on"), refusal);
    }

    @Test
    void anObjectIsEncryptedWithTheKeyOfItsActionOnlyByARoleThatMayUseIt() {
        String key = kms.createKey(target, REGION).getArn();
        createPipeline("Deploy", "S3", Action.S3.configuration.formatted(target)
                + ",\"KMSEncryptionKeyARN\":\"" + key + "\"");
        String put = """
                {"Effect":"Allow","Action":"s3:PutObject","Resource":"arn:aws:s3:::%s/out.zip",
                 "Condition":{"StringEquals":{"s3:x-amz-server-side-encryption-aws-kms-key-id":"%s"}}}""";
        String use = "{\"Effect\":\"Allow\",\"Action\":\"kms:GenerateDataKey\",\"Resource\":\"" + key + "\"}";

        allowStatements(target, put.formatted(target, key + "0"), use);
        String refusal = failureOf("Next");
        assertTrue(refusal.contains("is not authorized to perform: s3:PutObject"), refusal);

        allowStatements(target, put.formatted(target, key));
        refusal = failureOf("Next");
        assertTrue(refusal.contains("is not authorized to perform: kms:GenerateDataKey"), refusal);

        allowStatements(target, put.formatted(target, key), use);
        assertEquals("", failureOf("Next"));
        S3Object written = s3.headObject(target, "out.zip");
        assertEquals("aws:kms", written.getServerSideEncryption());
        assertEquals(key, written.getSseKmsKeyId());
    }

    /** An action's role needs its permission on what is in the Region the action names, and finds what is there. */
    @ParameterizedTest
    @CsvSource({"LAMBDA, Function not found", "CODEBUILD, pipeline-role-", "CODEDEPLOY, No Deployment Group found",
            "CODEPIPELINE,"})
    void anActionOfAnotherRegionUsesTheResourcesOfThatRegion(Action action, String answer) {
        String resource = action.resource.formatted(target);
        deployments.createApplication(OTHER_REGION, target, "Server", List.of());
        pipelines.handle("CreatePipeline", mapper.readTree(pipeline(target + "-nested", "", "Approval", "Manual", "")),
                OTHER_REGION, ACCOUNT);
        call("CreatePipeline", pipeline(target, "", action.category, action.provider,
                action.configuration.formatted(target))
                .replace("{\"name\":\"Next\",\"roleArn\"",
                        "{\"name\":\"Next\",\"region\":\"" + OTHER_REGION + "\",\"roleArn\""));
        try {
            allowStatements(target, action.on(resource));
            String refusal = failureOf("Next");
            assertTrue(refusal.contains("is not authorized to perform: " + action.permission + " on resource: "
                    + resource.replace(REGION, OTHER_REGION)), refusal);

            allowStatements(target, action.on(resource.replace(REGION, OTHER_REGION)));
            String failure = failureOf("Next");
            assertTrue(answer == null ? failure.isEmpty()
                    : !failure.contains("not authorized") && failure.contains(answer), failure);
        } finally {
            pipelines.handle("DeletePipeline", mapper.readTree("{\"name\":\"" + target + "-nested\"}"), OTHER_REGION,
                    ACCOUNT);
            deployments.deleteApplication(OTHER_REGION, target);
        }
    }

    /** "codedeploy:GetDeploymentConfig" is among what the CodeDeploy action's page has a role need. */
    @Test
    void aDeploymentIsMadeOnlyByARoleThatMayReadTheConfigurationOfItsGroup() {
        iam.updateAssumeRolePolicy(target,
                trust("\"Service\":[\"codepipeline.amazonaws.com\",\"codedeploy.amazonaws.com\"]"));
        deployments.createApplication(REGION, target, "Server", List.of());
        try {
            deployments.createDeploymentGroup(REGION, target, target, "CodeDeployDefault.AllAtOnce",
                    "arn:aws:iam::" + ACCOUNT + ":role/" + target, Map.of(), List.of());
            createPipeline("Deploy", "CodeDeploy", Action.CODEDEPLOY.configuration.formatted(target));
            String configurations = "arn:aws:codedeploy:" + OWN + "deploymentconfig:CodeDeployDefault.";
            String[] others = Action.CODEDEPLOY.on(Action.CODEDEPLOY.resource.formatted(target));

            allowStatements(target, others[0], others[1],
                    statement("codedeploy:GetDeploymentConfig", configurations + "OneAtATime"));
            String refusal = failureOf("Next");
            assertTrue(refusal.contains("is not authorized to perform: codedeploy:GetDeploymentConfig on resource: "
                    + configurations + "AllAtOnce"), refusal);

            allowStatements(target, others[0], others[1],
                    statement("codedeploy:GetDeploymentConfig", configurations + "AllAtOnce"));
            refusal = failureOf("Next");
            // With no input artifact CodeDeploy refuses the revision, once the role may make the request.
            assertTrue(!refusal.contains("not authorized") && refusal.contains("An S3 bucket, key and"), refusal);
        } finally {
            deployments.deleteApplication(REGION, target);
        }
    }

    /** "s3:PutObjectAcl" is among what the S3 deploy action's page has a role need. */
    @Test
    void anObjectGetsTheAclAndTheCacheControlOfItsActionOnlyByARoleThatMaySetAnAcl() {
        s3.deletePublicAccessBlock(target);
        s3.putBucketOwnershipControls(target, "<OwnershipControls><Rule><ObjectOwnership>ObjectWriter"
                + "</ObjectOwnership></Rule></OwnershipControls>");
        createPipeline("Deploy", "S3", Action.S3.configuration.formatted(target)
                + ",\"CannedACL\":\"public-read\",\"CacheControl\":\"public, max-age=0, no-transform\"");
        String written = "arn:aws:s3:::" + target + "/out.zip";
        String put = statement("s3:PutObject", written);

        allowStatements(target, put);
        String refusal = failureOf("Next");
        assertTrue(refusal.contains("is not authorized to perform: s3:PutObjectAcl"), refusal);

        allowStatements(target, put, statement("s3:PutObjectAcl", written));
        assertEquals("", failureOf("Next"));
        assertEquals("public, max-age=0, no-transform", s3.headObject(target, "out.zip").getCacheControl());
        String acl = s3.getObjectAcl(target, "out.zip", null);
        assertTrue(acl.contains("http://acs.amazonaws.com/groups/global/AllUsers"), acl);
    }

    @Test
    void aRoleThatDoesNotTrustThePipelinesRoleMakesNoCall() {
        createPipeline("Deploy", "S3", Action.S3.configuration.formatted(target));
        iam.updateAssumeRolePolicy(sourceRole, trust("\"Service\":\"codepipeline.amazonaws.com\""));

        String refusal = failureOf("Source");

        assertTrue(refusal.contains("is not authorized to perform: sts:AssumeRole"), refusal);
    }

    @Test
    void aPipelineRoleThatDoesNotTrustCodePipelineMakesNoCall() {
        createPipeline("Deploy", "S3", Action.S3.configuration.formatted(target));
        iam.updateAssumeRolePolicy(target, trust("\"Service\":\"codebuild.amazonaws.com\""));

        String refusal = failureOf("Source");

        assertTrue(refusal.contains("does not trust codepipeline.amazonaws.com"), refusal);
    }

    @Test
    void anApprovalIsAnnouncedOnlyToATopicTheRoleMayPublishTo() {
        String topic = sns.createTopic(target, null, null, REGION).getTopicArn();
        createPipeline("Approval", "Manual", "\"NotificationArn\":\"" + topic + "\"");

        String refused = start(null);
        await().atMost(Duration.ofSeconds(20)).until(() -> "InProgress".equals(status("Next")));
        call("StopPipelineExecution", "{\"pipelineName\":\"" + target + "\",\"pipelineExecutionId\":\"" + refused
                + "\",\"abandon\":true}");
        awaitEnd(refused);
        verify(sns, never()).publish(eq(topic), any(), any(), any(), any());

        allow(target, "sns:Publish", topic);
        String allowed = start(null);

        verify(sns, timeout(20_000)).publish(eq(topic), any(), any(), any(), any());
        call("StopPipelineExecution", "{\"pipelineName\":\"" + target + "\",\"pipelineExecutionId\":\"" + allowed
                + "\",\"abandon\":true}");
        awaitEnd(allowed);
        sns.deleteTopic(topic, REGION);
    }

    private void createPipeline(String category, String provider, String configuration) {
        createPipeline("", category, provider, configuration);
    }

    private void createPipeline(String nextRole, String category, String provider, String configuration) {
        call("CreatePipeline", pipeline(target, nextRole, category, provider, configuration));
    }

    private String pipeline(String name, String nextRole, String category, String provider, String configuration) {
        return """
                {"pipeline":{"name":"%7$s","roleArn":"arn:aws:iam::%2$s:role/%1$s",
                 "artifactStore":{"type":"S3","location":"%1$s"},"stages":[
                 {"name":"Source","actions":[{"name":"Source","roleArn":"arn:aws:iam::%2$s:role/%3$s",
                  "actionTypeId":{"category":"Source","owner":"AWS","provider":"S3","version":"1"},
                  "configuration":{"S3Bucket":"%1$s","S3ObjectKey":"app.zip","PollForSourceChanges":"false"},
                  "outputArtifacts":[{"name":"App"}]}]},
                 {"name":"Next","actions":[{"name":"Next","roleArn":"%8$s","inputArtifacts":[{"name":"App"}],
                  "actionTypeId":{"category":"%4$s","owner":"AWS","provider":"%5$s","version":"1"},
                  "configuration":{%6$s}}]}]}}"""
                .formatted(target, ACCOUNT, sourceRole, category, provider, configuration, name, nextRole);
    }

    private String otherRole() {
        return "arn:aws:iam::" + OTHER + ":role/" + target;
    }

    private void createRoleOfTheOtherAccount() {
        allow(target, "sts:AssumeRole", otherRole());
        RequestScopes.runAs(OTHER, () -> iam.createRole(target, "/",
                trust("\"AWS\":\"arn:aws:iam::" + ACCOUNT + ":role/" + target + "\""), null, 0, null));
    }

    private void allowTheOtherRole(String action, String resource) {
        allowTheOtherRole(statement(action, resource));
    }

    private void allowTheOtherRole(String... statements) {
        RequestScopes.runAs(OTHER, () -> allowStatements(target, statements));
    }

    private void putSource(String owner, String bucket, String content) {
        RequestScopes.runAs(owner, REGION, () -> s3.putObject(bucket, "app.zip",
                content.getBytes(StandardCharsets.UTF_8), "application/zip", Map.of()));
    }

    /** Lets the role read {@code key} alone: by its own policy and, in the pipeline's account, by the bucket's too. */
    private void letTheOtherRoleRead(String owner, String bucket, String key) {
        String object = "arn:aws:s3:::" + bucket + "/" + key;
        if (OTHER.equals(owner)) {
            allowTheOtherRole("s3:GetObject", object);
            return;
        }
        allowTheOtherRole("s3:GetObject", "arn:aws:s3:::" + bucket + "/*");
        s3.putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},
                 "Action":"s3:GetObject","Resource":"%s"}]}""".formatted(otherRole(), object));
    }

    private void deleteRoleOfTheOtherAccount() {
        RequestScopes.runAs(OTHER, () -> {
            iam.deleteRolePolicy(target, "Calls");
            iam.deleteRole(target);
        });
    }

    /** Runs the pipeline: the message the action of {@code stage} failed with, or an empty text when it was made. */
    private String failureOf(String stage) {
        return failureOf(stage, null);
    }

    private String failureOf(String stage, String version) {
        awaitEnd(start(version));
        return "Failed".equals(status(stage)) ? latest(stage).path("summary").asString() : "";
    }

    private String start(String version) {
        String overrides = version == null ? "" : """
                ,"sourceRevisions":[{"actionName":"Source","revisionType":"S3_OBJECT_VERSION_ID",
                "revisionValue":"%s"}]"""
                .formatted(version);
        return call("StartPipelineExecution", "{\"name\":\"" + target + "\"" + overrides + "}")
                .path("pipelineExecutionId").asString();
    }

    private void awaitEnd(String execution) {
        await().atMost(Duration.ofSeconds(20)).until(() -> List.of("Succeeded", "Failed", "Stopped").contains(
                call("GetPipelineExecution", "{\"pipelineName\":\"" + target + "\",\"pipelineExecutionId\":\""
                        + execution + "\"}").at("/pipelineExecution/status").asString()));
    }

    private List<String> polledExecutions() {
        List<String> polled = new ArrayList<>();
        for (JsonNode execution : call("ListPipelineExecutions", "{\"pipelineName\":\"" + target + "\"}")
                .path("pipelineExecutionSummaries")) {
            if ("PollForSourceChanges".equals(execution.at("/trigger/triggerType").asString(""))) {
                polled.add(execution.path("pipelineExecutionId").asString());
            }
        }
        return polled;
    }

    private String status(String stage) {
        return latest(stage).path("status").asString("");
    }

    private JsonNode latest(String stage) {
        for (JsonNode state : call("GetPipelineState", "{\"name\":\"" + target + "\"}").path("stageStates")) {
            if (stage.equals(state.path("stageName").asString())) {
                return state.at("/actionStates/0/latestExecution");
            }
        }
        throw new AssertionError("No stage " + stage);
    }

    private JsonNode call(String operation, String request) {
        return call(operation, request, ACCOUNT);
    }

    private JsonNode call(String operation, String request, String account) {
        return pipelines.handle(operation, mapper.readTree(request), REGION, account);
    }

    private static String trust(String principal) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{%s},"Action":"sts:AssumeRole"}]}"""
                .formatted(principal);
    }

    private void allow(String role, String action, String resource) {
        allowStatements(role, statement(action, resource));
    }

    private static String statement(String action, String resource) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"" + resource + "\"}";
    }

    private void allowStatements(String role, String... statements) {
        iam.putRolePolicy(role, "Calls",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}");
    }
}
