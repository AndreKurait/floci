package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;

/**
 * What a failed update of an {@code AWS::CodePipeline::Pipeline} leaves behind, read back through the
 * CodePipeline API: a later resource fails the update after the pipeline took a new service role and a
 * stage transition the template disabled, and the rollback gives back the role and the open transition, and
 * leaves a transition an operator had closed before the update as the operator closed it. An update whose
 * new transition entry is refused leaves the transition it dropped closed.
 */
@QuarkusTest
class CodePipelineRollbackCfnIntegrationTest {

    private static final String OLD_ROLE = "arn:aws:iam::000000000000:role/pipeline-role-old";
    private static final String NEW_ROLE = "arn:aws:iam::000000000000:role/pipeline-role-new";

    private static final String DISABLE_RELEASE = """
            ,
                "DisableInboundStageTransitions": [{"StageName": "Release", "Reason": "held by the update"}]""";

    private static final String DISABLE_A_STAGE_THE_PIPELINE_LACKS = """
            ,
                "DisableInboundStageTransitions": [{"StageName": "NoSuchStage", "Reason": "not a stage"}]""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-pipeline-rollback");

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    // Catches: a pipeline whose update changed the role it runs with kept the new role after the
    // rollback, so executions kept running with a role the stack had given back.
    @Test
    void aLaterFailureGivesThePipelineItsPreviousRole() {
        String name = "cfn-rollback-role-pipeline";
        stack.create(template(name, OLD_ROLE, "", ""));

        stack.update(template(name, NEW_ROLE, "", CfnStackWaits.failingResourceAfter("Pipeline")),
                "UPDATE_ROLLBACK_COMPLETE");

        given()
            .header("X-Amz-Target", "CodePipeline_20150709.GetPipeline")
            .contentType("application/x-amz-json-1.1")
            .body("{\"name\": \"" + name + "\"}")
        .when().post("/").then()
            .statusCode(200)
            .body("pipeline.roleArn", equalTo(OLD_ROLE));
    }

    // Catches: a pipeline whose update disabled the transition into a stage kept that transition closed
    // after the rollback, so the stage never ran again although the previous template never held it back.
    @Test
    void aLaterFailureOpensTheStageTransitionTheUpdateDisabled() {
        String name = "cfn-rollback-transition-pipeline";
        stack.create(template(name, OLD_ROLE, "", ""));

        stack.update(template(name, OLD_ROLE, DISABLE_RELEASE, CfnStackWaits.failingResourceAfter("Pipeline")),
                "UPDATE_ROLLBACK_COMPLETE");

        given()
            .header("X-Amz-Target", "CodePipeline_20150709.GetPipelineState")
            .contentType("application/x-amz-json-1.1")
            .body("{\"name\": \"" + name + "\"}")
        .when().post("/").then()
            .statusCode(200)
            .body("stageStates.find { it.stageName == 'Release' }.inboundTransitionState.enabled",
                    equalTo(true));
    }

    // Catches: a rollback that opened every stage the failed template listed also opened a stage an operator
    // had closed by hand before the update, which a waiting execution then went through although the stack
    // never held it back.
    @Test
    void aLaterFailureLeavesClosedAStageAnOperatorClosedBeforeTheUpdate() {
        String name = "cfn-rollback-operator-pipeline";
        stack.create(template(name, OLD_ROLE, "", ""));
        given()
            .header("X-Amz-Target", "CodePipeline_20150709.DisableStageTransition")
            .contentType("application/x-amz-json-1.1")
            .body("{\"pipelineName\": \"" + name + "\", \"stageName\": \"Release\", "
                    + "\"transitionType\": \"Inbound\", \"reason\": \"closed by hand\"}")
        .when().post("/").then()
            .statusCode(200);

        stack.update(template(name, OLD_ROLE, DISABLE_RELEASE, CfnStackWaits.failingResourceAfter("Pipeline")),
                "UPDATE_ROLLBACK_COMPLETE");

        given()
            .header("X-Amz-Target", "CodePipeline_20150709.GetPipelineState")
            .contentType("application/x-amz-json-1.1")
            .body("{\"name\": \"" + name + "\"}")
        .when().post("/").then()
            .statusCode(200)
            .body("stageStates.find { it.stageName == 'Release' }.inboundTransitionState.enabled",
                    equalTo(false))
            .body("stageStates.find { it.stageName == 'Release' }.inboundTransitionState.disabledReason",
                    equalTo("closed by hand"));
    }

    // Catches: an update that opened the transition it dropped before it closed the new one. The new entry names a
    // stage the pipeline does not have and is refused, the resource fails and is not replayed by the rollback,
    // so the transition stayed open with nothing to close it.
    @Test
    void aRefusedNewTransitionLeavesTheTransitionTheUpdateDroppedClosed() {
        String name = "cfn-rollback-refused-pipeline";
        stack.create(template(name, OLD_ROLE, DISABLE_RELEASE, ""));

        stack.update(template(name, OLD_ROLE, DISABLE_A_STAGE_THE_PIPELINE_LACKS, ""), "UPDATE_ROLLBACK_COMPLETE");

        given()
            .header("X-Amz-Target", "CodePipeline_20150709.GetPipelineState")
            .contentType("application/x-amz-json-1.1")
            .body("{\"name\": \"" + name + "\"}")
        .when().post("/").then()
            .statusCode(200)
            .body("stageStates.find { it.stageName == 'Release' }.inboundTransitionState.enabled",
                    equalTo(false))
            .body("stageStates.find { it.stageName == 'Release' }.inboundTransitionState.disabledReason",
                    equalTo("held by the update"));
    }

    // Catches: a pipeline renamed by an update that failed later was deleted during the update, with its execution
    // history and the approval an execution waited for, and the rollback made an empty one in its place.
    @Test
    void aRenamedPipelineIsDeletedOnlyAfterTheUpdateCommits() {
        String oldName = "cfn-rename-old-pipeline";
        String newName = "cfn-rename-new-pipeline";
        stack.create(template(oldName, OLD_ROLE, DISABLE_RELEASE, ""));
        String execution = codePipeline("StartPipelineExecution", "{\"name\": \"" + oldName + "\"}")
                .statusCode(200).extract().path("pipelineExecutionId");

        stack.update(template(newName, OLD_ROLE, "", CfnStackWaits.failingResourceAfter("Pipeline")),
                "UPDATE_ROLLBACK_COMPLETE");

        codePipeline("ListPipelineExecutions", "{\"pipelineName\": \"" + oldName + "\"}").statusCode(200)
                .body("pipelineExecutionSummaries.pipelineExecutionId", hasItem(execution));
        assertReleaseIsOpen(oldName, false);
        codePipeline("GetPipeline", "{\"name\": \"" + newName + "\"}").statusCode(400);

        // The stack still knows that it closed the transition, so dropping it from the template opens it.
        stack.update(template(oldName, OLD_ROLE, "", ""), "UPDATE_COMPLETE");
        assertReleaseIsOpen(oldName, true);

        stack.update(template(newName, OLD_ROLE, "", ""), "UPDATE_COMPLETE");
        codePipeline("GetPipeline", "{\"name\": \"" + oldName + "\"}").statusCode(400);
        codePipeline("GetPipeline", "{\"name\": \"" + newName + "\"}").statusCode(200);
    }

    // Catches: a custom action type whose version changed in an update that failed later was deleted during the
    // update, and the rollback failed with nothing left under the old version.
    @Test
    void aCustomActionTypeWithANewVersionIsDeletedOnlyAfterTheUpdateCommits() {
        stack.create(actionTypeTemplate("1", ""));

        stack.update(actionTypeTemplate("2", CfnStackWaits.failingResourceAfter("ActionType")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertActionTypeVersions("1");

        stack.update(actionTypeTemplate("2", ""), "UPDATE_COMPLETE");
        assertActionTypeVersions("2");
    }

    private static void assertReleaseIsOpen(String pipeline, boolean open) {
        codePipeline("GetPipelineState", "{\"name\": \"" + pipeline + "\"}").statusCode(200)
                .body("stageStates.find { it.stageName == 'Release' }.inboundTransitionState.enabled", equalTo(open));
    }

    private static void assertActionTypeVersions(String... versions) {
        codePipeline("ListActionTypes", "{\"actionOwnerFilter\": \"Custom\"}").statusCode(200)
                .body("actionTypes.findAll { it.id.provider == 'CfnRenameBuilder' }.id.version", contains(versions));
    }

    private static ValidatableResponse codePipeline(String action, String body) {
        return given()
            .header("X-Amz-Target", "CodePipeline_20150709." + action)
            .contentType("application/x-amz-json-1.1")
            .body(body)
        .when().post("/").then();
    }

    private static String actionTypeTemplate(String version, String failing) {
        return """
                {"Resources": {"ActionType": {"Type": "AWS::CodePipeline::CustomActionType", "Properties": {
                  "Category": "Build", "Provider": "CfnRenameBuilder", "Version": "%s",
                  "InputArtifactDetails": {"MinimumCount": 0, "MaximumCount": 1},
                  "OutputArtifactDetails": {"MinimumCount": 0, "MaximumCount": 1}}}%s}}
                """.formatted(version, failing);
    }

    private static String template(String name, String role, String properties, String failing) {
        return """
                {
                  "Resources": {
                    "Pipeline": {
                      "Type": "AWS::CodePipeline::Pipeline",
                      "Properties": {
                        "Name": "%s",
                        "RoleArn": "%s",
                        "ArtifactStore": {"Type": "S3", "Location": "cfn-artifacts"},
                        "Stages": [
                          {
                            "Name": "Gate",
                            "Actions": [
                              {
                                "Name": "HumanGate",
                                "ActionTypeId": {"Category": "Approval", "Owner": "AWS",
                                                 "Provider": "Manual", "Version": "1"},
                                "RunOrder": 1
                              }
                            ]
                          },
                          {
                            "Name": "Release",
                            "Actions": [
                              {
                                "Name": "ReleaseGate",
                                "ActionTypeId": {"Category": "Approval", "Owner": "AWS",
                                                 "Provider": "Manual", "Version": "1"},
                                "RunOrder": 1
                              }
                            ]
                          }
                        ]%s
                      }
                    }%s
                  }
                }
                """.formatted(name, role, properties, failing);
    }
}
