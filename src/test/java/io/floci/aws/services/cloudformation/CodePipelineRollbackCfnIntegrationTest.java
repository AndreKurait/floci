package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * What a failed update of an {@code AWS::CodePipeline::Pipeline} leaves behind, read back through the
 * CodePipeline API: a later resource fails the update after the pipeline took a new service role and a
 * stage transition the template disabled, and the rollback gives back the role and the open transition, and
 * leaves a transition an operator had closed before the update as the operator closed it.
 */
@QuarkusTest
class CodePipelineRollbackCfnIntegrationTest {

    private static final String OLD_ROLE = "arn:aws:iam::000000000000:role/pipeline-role-old";
    private static final String NEW_ROLE = "arn:aws:iam::000000000000:role/pipeline-role-new";

    private static final String DISABLE_RELEASE = """
            ,
                "DisableInboundStageTransitions": [{"StageName": "Release", "Reason": "held by the update"}]""";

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
