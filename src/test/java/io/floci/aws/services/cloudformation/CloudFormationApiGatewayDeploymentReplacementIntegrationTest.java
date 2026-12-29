package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.Deployment;
import software.amazon.awssdk.services.apigateway.model.GetStageResponse;
import software.amazon.awssdk.services.apigateway.model.Op;
import software.amazon.awssdk.services.apigateway.model.PatchOperation;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A changed {@code Description} or {@code StageDescription} keeps an {@code AWS::ApiGateway::Deployment}, as AWS
 * documents them: "Update requires: No interruption", where {@code RestApiId} and {@code DeploymentCanarySettings} have
 * "Replacement"
 * (docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-apigateway-deployment.html).
 * An update that makes another deployment (one of these two, or another stage) leaves the old deployment to the
 * update's cleanup: deleted once the update commits, kept under {@code UpdateReplacePolicy: Retain}, and left standing
 * when a later resource fails the update and it rolls back (the new deployment is deleted instead and the stage is back
 * on the old one).
 */
@QuarkusTest
class CloudFormationApiGatewayDeploymentReplacementIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-apigw-deploy-move");

    // Catches: a changed description making another deployment, which the page above says it does not.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aNewDescriptionKeepsTheDeploymentAndItsStage(boolean inlineStage) {
        Stack created = stack.create(described("one", inlineStage, ""));
        String apiA = output(created, "ApiA");
        String first = output(created, "Deployment");

        stack.update(described("two", inlineStage, CfnStackWaits.failingResourceAfter("Deployment")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(first), deployments(apiA));
        assertEquals("one", description(apiA, first));

        Stack updated = stack.update(described("two", inlineStage, ""), "UPDATE_COMPLETE");
        assertEquals(first, output(updated, "Deployment"));
        assertEquals(List.of(first), deployments(apiA));
        assertEquals("two", description(apiA, first));
        assertEquals(first, stageDeployment(apiA));

        stack.update(described("two", inlineStage, "").replace("\"two\"", "{\"Ref\": \"AWS::NoValue\"}"),
                "UPDATE_COMPLETE");
        assertEquals(List.of(first), deployments(apiA));
        assertNull(description(apiA, first));
    }

    // Catches: a changed description of the stage making another deployment, which publishes what changed in the API,
    // what the stage had from elsewhere being lost, and a rollback leaving the stage as the failed update had it.
    @Test
    void aNewStageDescriptionChangesTheStageAndKeepsTheDeployment() {
        String one = "\"Description\": \"stage one\", \"Variables\": {\"env\": \"dev\", \"old\": \"yes\"}";
        String two = "\"Variables\": {\"env\": \"prod\", \"new\": \"yes\"}";
        String template = inlineStageTemplate("one", "one", "").replace("\"Description\": \"stage one\"", one);
        Stack created = stack.create(template);
        String apiA = output(created, "ApiA");
        String first = output(created, "Deployment");
        // The stack's own client goes through URLConnection, which has no PATCH.
        try (ApiGatewayClient patching = AwsTestClients.create(ApiGatewayClient.builder(), "test", Region.US_EAST_1,
                Apache5HttpClient.builder())) {
            patching.updateStage(request -> request.restApiId(apiA).stageName("prod").patchOperations(
                    PatchOperation.builder().op(Op.REPLACE).path("/variables/mine").value("kept").build(),
                    PatchOperation.builder().op(Op.REPLACE).path("/tracingEnabled").value("true").build()));
        }

        stack.update(template.replace(one, two).replace("\n}, \"Outputs\"",
                CfnStackWaits.failingResourceAfter("Deployment") + "\n}, \"Outputs\""), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("stage one", stageDescription(apiA));
        assertEquals(Map.of("env", "dev", "old", "yes", "mine", "kept"), stage(apiA).variables());
        assertEquals(List.of(first), deployments(apiA));

        Stack updated = stack.update(template.replace(one, two), "UPDATE_COMPLETE");
        assertEquals(first, output(updated, "Deployment"));
        assertEquals(List.of(first), deployments(apiA));
        assertEquals(first, stageDeployment(apiA));
        assertNull(stageDescription(apiA));
        assertEquals(Map.of("env", "prod", "new", "yes", "mine", "kept"), stage(apiA).variables());
        assertTrue(stage(apiA).tracingEnabled());
    }

    // Guard, passes without the change too: a stage that is gone is made again, on another deployment.
    @Test
    void aNewDescriptionOfAStageThatIsGoneMakesItAgain() {
        Stack created = stack.create(inlineStageTemplate("one", "one", ""));
        String apiA = output(created, "ApiA");
        client().deleteStage(request -> request.restApiId(apiA).stageName("prod"));

        Stack updated = stack.update(inlineStageTemplate("one", "two", ""), "UPDATE_COMPLETE");

        assertEquals(output(updated, "Deployment"), stageDeployment(apiA));
        assertEquals("stage two", stageDescription(apiA));
    }

    // Catches: the old deployment staying on the API after an update made another one, one more
    // deployment with every template change.
    @Test
    void anotherDeploymentDeletesTheOldOneOnceTheUpdateCommits() {
        Stack created = stack.create(template("ApiA", 10, "", true, ""));
        String apiA = output(created, "ApiA");
        String first = output(created, "Deployment");
        assertEquals(List.of(first), deployments(apiA));

        Stack updated = stack.update(template("ApiA", 20, "", true, ""), "UPDATE_COMPLETE");

        String second = output(updated, "Deployment");
        assertEquals(List.of(second), deployments(apiA));
        assertEquals(second, stageDeployment(apiA));
    }

    // Catches: a deployment moved to another API leaving the old API's deployment behind, which nothing
    // in the stack names any more.
    @Test
    void movingTheDeploymentToAnotherApiDeletesTheOldApisDeployment() {
        Stack created = stack.create(template("ApiA", 10, "", false, ""));
        String apiA = output(created, "ApiA");
        String apiB = output(created, "ApiB");
        assertEquals(1, deployments(apiA).size());

        Stack updated = stack.update(template("ApiB", 10, "", false, ""), "UPDATE_COMPLETE");

        assertEquals(List.of(), deployments(apiA));
        assertEquals(List.of(output(updated, "Deployment")), deployments(apiB));
    }

    // Catches: a rolled-back update ending UPDATE_ROLLBACK_FAILED, keeping the replacement deployment, or
    // leaving the stage on a deployment that was deleted.
    @Test
    void aRolledBackUpdateDeletesTheNewDeploymentAndPutsTheStageBackOnTheOldOne() {
        Stack created = stack.create(template("ApiA", 10, "", true, ""));
        String apiA = output(created, "ApiA");
        String first = output(created, "Deployment");

        stack.update(template("ApiA", 20, "", true, CfnStackWaits.failingResourceAfter("Stage")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(List.of(first), deployments(apiA));
        assertEquals(first, stageDeployment(apiA));
    }

    // Catches: an update of a deployment with an inline StageName ending UPDATE_ROLLBACK_FAILED, because the stage
    // it moved to the new deployment still served it when the rollback deleted that deployment.
    @Test
    void aRolledBackUpdateOfADeploymentWithAStageNamePutsTheStageBackOnTheOldDeployment() {
        String apiA = createAndTakeAnotherStage();
        String first = stageDeployment(apiA);
        List<String> before = deployments(apiA);
        assertEquals(2, before.size());

        stack.update(inlineStageTemplate("one", "two", CfnStackWaits.failingResourceAfter("Deployment")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(before, deployments(apiA));
        assertEquals(first, stageDeployment(apiA));
        assertEquals("stage one", stageDescription(apiA));
    }

    // Guard, passes without the change too: a committed update of that deployment still moves the stage on to the
    // new deployment.
    @Test
    void aCommittedUpdateOfADeploymentWithAStageNameMovesTheStageToTheNewDeployment() {
        String apiA = createAndTakeAnotherStage();
        String first = stageDeployment(apiA);

        Stack updated = stack.update(inlineStageTemplate("one", "two", ""), "UPDATE_COMPLETE");

        String second = output(updated, "Deployment");
        assertNotEquals(first, second);
        assertEquals(second, stageDeployment(apiA));
        assertEquals("stage two", stageDescription(apiA));
    }

    /** Leaves the stage prod on the first deployment, and the stack with another one that made the stage beta. */
    private String createAndTakeAnotherStage() {
        Stack created = stack.create(inlineStageTemplate("one", "one", ""));
        stack.update(inlineStageTemplate("one", "one", "").replace("\"prod\"", "\"beta\""), "UPDATE_COMPLETE");
        return output(created, "ApiA");
    }

    // Catches: UpdateReplacePolicy: Retain being ignored for a replaced deployment, which deleted the old
    // deployment anyway.
    @Test
    void anotherDeploymentUnderRetainKeepsTheOldOne() {
        String retain = "\"UpdateReplacePolicy\": \"Retain\",";
        Stack created = stack.create(template("ApiA", 10, retain, false, ""));
        String apiA = output(created, "ApiA");
        String first = output(created, "Deployment");

        Stack updated = stack.update(template("ApiA", 20, retain, false, ""), "UPDATE_COMPLETE");

        String second = output(updated, "Deployment");
        assertEquals(List.of(first, second).stream().sorted().toList(), deployments(apiA));
    }

    private static String described(String description, boolean inlineStage, String failing) {
        return inlineStage ? inlineStageTemplate(description, "one", failing)
                : template("ApiA", 10, "", true, failing).replace("\"Description\": \"one\"",
                        "\"Description\": \"" + description + "\"");
    }

    private List<String> deployments(String api) {
        return client().getDeployments(request -> request.restApiId(api)).items().stream()
                .map(Deployment::id)
                .sorted()
                .toList();
    }

    private String description(String api, String deployment) {
        return client().getDeployment(request -> request.restApiId(api).deploymentId(deployment)).description();
    }

    private String stageDeployment(String api) {
        return stage(api).deploymentId();
    }

    private String stageDescription(String api) {
        return stage(api).description();
    }

    private GetStageResponse stage(String api) {
        return client().getStage(request -> request.restApiId(api).stageName("prod"));
    }

    private ApiGatewayClient client() {
        return stack.client(ApiGatewayClient.builder());
    }

    /** One API with a method, and a deployment of it that makes the stage prod itself, from its StageName. */
    private static String inlineStageTemplate(String description, String stage, String failing) {
        return """
                {"Resources": {
                  "ApiA": {"Type": "AWS::ApiGateway::RestApi", "Properties": {"Name": "cfn-deploy-a"}},
                  "MethodA": {"Type": "AWS::ApiGateway::Method", "Properties": {
                    "RestApiId": {"Ref": "ApiA"}, "ResourceId": {"Fn::GetAtt": ["ApiA", "RootResourceId"]},
                    "HttpMethod": "GET", "AuthorizationType": "NONE", "Integration": {"Type": "MOCK"}}},
                  "Deployment": {"Type": "AWS::ApiGateway::Deployment", "DependsOn": ["MethodA"],
                    "Properties": {"RestApiId": {"Ref": "ApiA"}, "Description": "%s", "StageName": "prod",
                      "StageDescription": {"Description": "stage %s"}}}%s
                }, "Outputs": {
                  "ApiA": {"Value": {"Ref": "ApiA"}},
                  "Deployment": {"Value": {"Ref": "Deployment"}}
                }}
                """.formatted(description, stage, failing);
    }

    /**
     * Two APIs with a method each, and a deployment of {@code api} with {@code percent} for its canary release, which
     * another value replaces; the stage, when there is one, serves it from {@code ApiA}.
     */
    private static String template(String api, int percent, String policy, boolean withStage,
                                   String failing) {
        String stage = withStage ? """
                ,
                  "Stage": {"Type": "AWS::ApiGateway::Stage", "Properties": {
                    "RestApiId": {"Ref": "ApiA"}, "StageName": "prod", "DeploymentId": {"Ref": "Deployment"}}}"""
                : "";
        return """
                {"Resources": {
                  "ApiA": {"Type": "AWS::ApiGateway::RestApi", "Properties": {"Name": "cfn-deploy-a"}},
                  "ApiB": {"Type": "AWS::ApiGateway::RestApi", "Properties": {"Name": "cfn-deploy-b"}},
                  "MethodA": {"Type": "AWS::ApiGateway::Method", "Properties": {
                    "RestApiId": {"Ref": "ApiA"}, "ResourceId": {"Fn::GetAtt": ["ApiA", "RootResourceId"]},
                    "HttpMethod": "GET", "AuthorizationType": "NONE", "Integration": {"Type": "MOCK"}}},
                  "MethodB": {"Type": "AWS::ApiGateway::Method", "Properties": {
                    "RestApiId": {"Ref": "ApiB"}, "ResourceId": {"Fn::GetAtt": ["ApiB", "RootResourceId"]},
                    "HttpMethod": "GET", "AuthorizationType": "NONE", "Integration": {"Type": "MOCK"}}},
                  "Deployment": {"Type": "AWS::ApiGateway::Deployment", %s "DependsOn": ["MethodA", "MethodB"],
                    "Properties": {"RestApiId": {"Ref": "%s"}, "Description": "one",
                      "DeploymentCanarySettings": {"PercentTraffic": %d}}}%s%s
                }, "Outputs": {
                  "ApiA": {"Value": {"Ref": "ApiA"}},
                  "ApiB": {"Value": {"Ref": "ApiB"}},
                  "Deployment": {"Value": {"Ref": "Deployment"}}
                }}
                """.formatted(policy, api, percent, stage, failing);
    }
}
