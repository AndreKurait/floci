package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.Deployment;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An update that makes another {@code AWS::ApiGateway::Deployment} (a new description, or another REST API)
 * leaves the old deployment to the update's cleanup: deleted once the update commits, kept under
 * {@code UpdateReplacePolicy: Retain}, and left standing when a later resource fails the update and it
 * rolls back (the new deployment is deleted instead and the stage is back on the old one).
 */
@QuarkusTest
class CloudFormationApiGatewayDeploymentReplacementIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-apigw-deploy-move");

    // Catches: the old deployment staying on the API after an update made another one, one more
    // deployment with every template change.
    @Test
    void aNewDescriptionDeletesTheOldDeploymentOnceTheUpdateCommits() {
        Stack created = stack.create(template("ApiA", "one", "", true, ""));
        String apiA = output(created, "ApiA");
        String first = output(created, "Deployment");
        assertEquals(List.of(first), deployments(apiA));

        Stack updated = stack.update(template("ApiA", "two", "", true, ""), "UPDATE_COMPLETE");

        String second = output(updated, "Deployment");
        assertEquals(List.of(second), deployments(apiA));
        assertEquals(second, stageDeployment(apiA));
    }

    // Catches: a deployment moved to another API leaving the old API's deployment behind, which nothing
    // in the stack names any more.
    @Test
    void movingTheDeploymentToAnotherApiDeletesTheOldApisDeployment() {
        Stack created = stack.create(template("ApiA", "one", "", false, ""));
        String apiA = output(created, "ApiA");
        String apiB = output(created, "ApiB");
        assertEquals(1, deployments(apiA).size());

        Stack updated = stack.update(template("ApiB", "one", "", false, ""), "UPDATE_COMPLETE");

        assertEquals(List.of(), deployments(apiA));
        assertEquals(List.of(output(updated, "Deployment")), deployments(apiB));
    }

    // Catches: a rolled-back update ending UPDATE_ROLLBACK_FAILED, keeping the replacement deployment, or
    // leaving the stage on a deployment that was deleted.
    @Test
    void aRolledBackUpdateDeletesTheNewDeploymentAndPutsTheStageBackOnTheOldOne() {
        Stack created = stack.create(template("ApiA", "one", "", true, ""));
        String apiA = output(created, "ApiA");
        String first = output(created, "Deployment");

        stack.update(template("ApiA", "two", "", true, CfnStackWaits.failingResourceAfter("Stage")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(List.of(first), deployments(apiA));
        assertEquals(first, stageDeployment(apiA));
    }

    // Catches: an update of a deployment with an inline StageName ending UPDATE_ROLLBACK_FAILED, because the stage
    // it moved to the new deployment still served it when the rollback deleted that deployment.
    @Test
    void aRolledBackUpdateOfADeploymentWithAStageNamePutsTheStageBackOnTheOldDeployment() {
        Stack created = stack.create(inlineStageTemplate("one", ""));
        String apiA = output(created, "ApiA");
        String first = output(created, "Deployment");
        assertEquals(List.of(first), deployments(apiA));

        stack.update(inlineStageTemplate("two", CfnStackWaits.failingResourceAfter("Deployment")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(List.of(first), deployments(apiA));
        assertEquals(first, stageDeployment(apiA));
        assertEquals("stage one", stageDescription(apiA));
    }

    // Guard, passes without the change too: a committed update of that deployment still moves the stage on to the
    // new deployment and deletes the old one.
    @Test
    void aCommittedUpdateOfADeploymentWithAStageNameMovesTheStageToTheNewDeployment() {
        Stack created = stack.create(inlineStageTemplate("one", ""));
        String apiA = output(created, "ApiA");

        Stack updated = stack.update(inlineStageTemplate("two", ""), "UPDATE_COMPLETE");

        String second = output(updated, "Deployment");
        assertEquals(List.of(second), deployments(apiA));
        assertEquals(second, stageDeployment(apiA));
        assertEquals("stage two", stageDescription(apiA));
    }

    // Catches: UpdateReplacePolicy: Retain being ignored for a replaced deployment, which deleted the old
    // deployment anyway.
    @Test
    void aNewDescriptionUnderRetainKeepsTheOldDeployment() {
        String retain = "\"UpdateReplacePolicy\": \"Retain\",";
        Stack created = stack.create(template("ApiA", "one", retain, false, ""));
        String apiA = output(created, "ApiA");
        String first = output(created, "Deployment");

        Stack updated = stack.update(template("ApiA", "two", retain, false, ""), "UPDATE_COMPLETE");

        String second = output(updated, "Deployment");
        assertEquals(List.of(first, second).stream().sorted().toList(), deployments(apiA));
    }

    private List<String> deployments(String api) {
        return client().getDeployments(request -> request.restApiId(api)).items().stream()
                .map(Deployment::id)
                .sorted()
                .toList();
    }

    private String stageDeployment(String api) {
        return client().getStage(request -> request.restApiId(api).stageName("prod")).deploymentId();
    }

    private String stageDescription(String api) {
        return client().getStage(request -> request.restApiId(api).stageName("prod")).description();
    }

    private ApiGatewayClient client() {
        return stack.client(ApiGatewayClient.builder());
    }

    /** One API with a method, and a deployment of it that makes the stage prod itself, from its StageName. */
    private static String inlineStageTemplate(String description, String failing) {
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
                """.formatted(description, description, failing);
    }

    /**
     * Two APIs with a method each, and a deployment of {@code api} with {@code description}; the stage, when
     * there is one, serves it from {@code ApiA}.
     */
    private static String template(String api, String description, String policy, boolean withStage,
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
                    "Properties": {"RestApiId": {"Ref": "%s"}, "Description": "%s"}}%s%s
                }, "Outputs": {
                  "ApiA": {"Value": {"Ref": "ApiA"}},
                  "ApiB": {"Value": {"Ref": "ApiB"}},
                  "Deployment": {"Value": {"Ref": "Deployment"}}
                }}
                """.formatted(policy, api, description, stage, failing);
    }
}
