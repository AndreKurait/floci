package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.Deployment;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A changed {@code Description} keeps an {@code AWS::ApiGateway::Deployment}, as AWS documents it: "Update requires: No
 * interruption", where {@code RestApiId} and {@code DeploymentCanarySettings} have "Replacement"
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
        Stack created = stack.create(inlineStageTemplate("one", "one", ""));
        String apiA = output(created, "ApiA");
        String first = output(created, "Deployment");
        assertEquals(List.of(first), deployments(apiA));

        stack.update(inlineStageTemplate("one", "two", CfnStackWaits.failingResourceAfter("Deployment")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(List.of(first), deployments(apiA));
        assertEquals(first, stageDeployment(apiA));
        assertEquals("stage one", stageDescription(apiA));
    }

    // Guard, passes without the change too: a committed update of that deployment still moves the stage on to the
    // new deployment and deletes the old one.
    @Test
    void aCommittedUpdateOfADeploymentWithAStageNameMovesTheStageToTheNewDeployment() {
        Stack created = stack.create(inlineStageTemplate("one", "one", ""));
        String apiA = output(created, "ApiA");

        Stack updated = stack.update(inlineStageTemplate("one", "two", ""), "UPDATE_COMPLETE");

        String second = output(updated, "Deployment");
        assertEquals(List.of(second), deployments(apiA));
        assertEquals(second, stageDeployment(apiA));
        assertEquals("stage two", stageDescription(apiA));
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
        return client().getStage(request -> request.restApiId(api).stageName("prod")).deploymentId();
    }

    private String stageDescription(String api) {
        return client().getStage(request -> request.restApiId(api).stageName("prod")).description();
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
