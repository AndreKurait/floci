package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.codedeploy.CodeDeployClient;
import software.amazon.awssdk.services.codedeploy.model.ComputePlatform;
import software.amazon.awssdk.services.lambda.model.GetAliasResponse;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An {@code AWS::Lambda::Alias} whose version changes under a {@code CodeDeployLambdaAliasUpdate} policy starts a
 * deployment, which takes the permissions AWS lists for the type's update handler on the group of that policy, for an
 * update as for the rollback that moves the alias back.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationAliasDeploymentEnforcementIntegrationTest extends AnotherAccountsFunctionFixture {

    private static final String CONFIGURATION = "CodeDeployDefault.LambdaAllAtOnce";

    private final String arns = "arn:aws:codedeploy:us-east-1:" + account + ":";
    private final String application = "shifting-" + suffix;
    private CodeDeployClient codeDeploy;

    @BeforeEach
    void theFunctionHasTwoVersionsAndItsApplicationTwoGroups() {
        own.updateFunctionCode(request -> request.functionName(name).publish(true).zipFile(SdkBytes.fromByteArray(
                LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 2;"))));
        String role = EnforcementFixtures.createRole(cleanup, port(), account, "/", application,
                TRUST_CLOUDFORMATION.replace("cloudformation.", "codedeploy."), policyOf(allow("lambda:*")));
        codeDeploy = AwsTestClients.create(CodeDeployClient.builder(), account, Region.US_EAST_1, baseUri);
        codeDeploy.createApplication(request -> request.applicationName(application)
                .computePlatform(ComputePlatform.LAMBDA));
        cleanup.register(() -> {
            try (CodeDeployClient deleting =
                         AwsTestClients.create(CodeDeployClient.builder(), account, Region.US_EAST_1, baseUri)) {
                deleting.deleteApplication(request -> request.applicationName(application));
            }
        });
        for (String group : List.of("first", "second")) {
            codeDeploy.createDeploymentGroup(request -> request.applicationName(application).deploymentGroupName(group)
                    .deploymentConfigName(CONFIGURATION).serviceRoleArn(role));
        }
    }

    @AfterEach
    void closeClient() {
        codeDeploy.close();
    }

    @Test
    void theListOfTheHandlerHasNoActionOnARevision() {
        List<String> listed = CfnHandlerPermissions.of("AWS::Lambda::Alias", CfnHandlerPermissions.Handler.UPDATE)
                .orElseThrow();
        assertTrue(listed.containsAll(List.of("codedeploy:CreateDeployment", "codedeploy:GetDeploymentConfig")));
        assertEquals(List.of(), listed.stream().filter(action -> action.endsWith("Revision")).toList());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void anAliasStaysWhereItIsWithoutAPermissionOfItsDeployment(int held) {
        // A create starts no deployment.
        deploy("CreateStack", caller(EVERYTHING), template("first", "1", "of the stack"), "CREATE_COMPLETE");
        List<String> needed = List.of("codedeploy:CreateDeployment on resource: " + arns + "deploymentgroup:"
                        + application + "/first", "codedeploy:GetDeploymentConfig on resource: " + arns
                        + "deploymentconfig:" + CONFIGURATION);
        List<String> statements = new ArrayList<>(deploying("second").subList(0, 1));
        statements.addAll(deploying("first").subList(0, held));

        deploy("UpdateStack", caller(statements), template("first", "2", "of the update"), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(failure(), containsString("is not authorized to perform: " + needed.get(held)));
        assertEquals("1 of the stack", alias());
        assertEquals(0, deployments("first"));
    }

    @Test
    void anAliasMovesWithThemAndChangesInPlaceWithoutThem() {
        deploy("CreateStack", caller(EVERYTHING), template("first", "1", "of the stack"), "CREATE_COMPLETE");

        deploy("UpdateStack", caller(EVERYTHING), template("first", "1", "of the update"), "UPDATE_COMPLETE");
        assertEquals("1 of the update", alias());
        assertEquals(0, deployments("first"));

        deploy("UpdateStack", caller(deploying("first")), template("first", "2", "of the move"), "UPDATE_COMPLETE");
        assertEquals("2 of the move", alias());
        assertEquals(1, deployments("first"));
    }

    @Test
    void aRollbackMovesTheAliasBackOnlyWithThemOnTheGroupOfThePreviousTemplate() {
        deploy("CreateStack", caller(EVERYTHING), template("first", "1", "of the stack"), "CREATE_COMPLETE");

        assertUndoRefused(caller(deploying("second")), template("second", "2", "of the update"),
                "codedeploy:CreateDeployment on resource: " + arns + "deploymentgroup:" + application + "/first");
        assertEquals("2 of the update", alias());
        assertEquals(1, deployments("second"));
        assertEquals(0, deployments("first"));

        continueRollback(caller(deploying("first")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("1 of the stack", alias());
        assertEquals(1, deployments("first"));
    }

    /** The update left the alias at its version, so only the rollback can know that it takes a deployment. */
    @Test
    void anAliasMovedOutsideTheStackGoesBackOnlyWithThem() {
        deploy("CreateStack", caller(EVERYTHING), template("first", "1", "of the stack"), "CREATE_COMPLETE");
        cfn("UpdateStack", caller(EVERYTHING)).formParam("DisableRollback", "true")
                .formParam("TemplateBody", failingAfter("Resource", template("first", "1", "of the update")))
                .when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "UPDATE_FAILED", root.get("Authorization"));
        assertEquals("1 of the update", alias());
        moveOutsideTheStack("2");

        cfn("RollbackStack", caller(EVERYTHING)).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_FAILED", root.get("Authorization"));
        assertThat(stackEvents(), containsString("is not authorized to perform: codedeploy:CreateDeployment on "
                + "resource: " + arns + "deploymentgroup:" + application + "/first"));
        assertEquals("2 of the update", alias());
        assertEquals(0, deployments("first"));

        continueRollback(caller(deploying("first")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("1 of the stack", alias());
        assertEquals(1, deployments("first"));
    }

    @Test
    void anAliasMovedBackOutsideTheStackNeedsThemNoMore() {
        deploy("CreateStack", caller(EVERYTHING), template("first", "1", "of the stack"), "CREATE_COMPLETE");
        assertUndoRefused(caller(deploying("second")), template("second", "2", "of the update"),
                "codedeploy:CreateDeployment on resource: " + arns + "deploymentgroup:" + application + "/first");
        moveOutsideTheStack("1");

        continueRollback(caller(EVERYTHING), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("1 of the stack", alias());
        assertEquals(0, deployments("first"));
    }

    private void moveOutsideTheStack(String version) {
        own.updateAlias(request -> request.functionName(name).name("live").functionVersion(version));
    }

    private Map<String, String> caller(List<String> statements) {
        List<String> all = new ArrayList<>(statements);
        all.add(EVERYTHING);
        return caller(all.toArray(String[]::new));
    }

    /** Without an action on application revisions, which the handler's list has none of. */
    private List<String> deploying(String group) {
        return List.of(
                statement("Allow", "codedeploy:CreateDeployment",
                        arns + "deploymentgroup:" + application + "/" + group),
                statement("Allow", "codedeploy:GetDeploymentConfig", arns + "deploymentconfig:" + CONFIGURATION));
    }

    private String template(String group, String version, String description) {
        return """
                {"Resources":{"Resource":{"Type":"AWS::Lambda::Alias",
                 "UpdatePolicy":{"CodeDeployLambdaAliasUpdate":{"ApplicationName":"%s","DeploymentGroupName":"%s"}},
                 "Properties":{"FunctionName":"%s","Name":"live","FunctionVersion":"%s","Description":"%s"}}}}"""
                .formatted(application, group, name, version, description);
    }

    /** The version the alias is on, and its description. */
    private String alias() {
        GetAliasResponse alias = own.getAlias(request -> request.functionName(name).name("live"));
        return alias.functionVersion() + " " + alias.description();
    }

    private int deployments(String group) {
        return codeDeploy.listDeployments(request -> request.applicationName(application).deploymentGroupName(group))
                .deployments().size();
    }
}
