package io.floci.aws.services.codedeploy;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;

/**
 * A deployment needs more than {@code codedeploy:CreateDeployment}: "When you specify CreateDeployment permissions, you
 * must also specify GetDeploymentConfig permissions for the deployment configuration and GetApplicationRevision or
 * RegisterApplicationRevision permissions for the application revision", as the user guide's permissions reference has
 * it. The configuration is the one the request names, or else the one its deployment group has.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CodeDeployDeploymentPermissionsIamIntegrationTest {

    private static final String ACCOUNT = "111111111111";
    private static final String ARNS = "arn:aws:codedeploy:us-east-1:" + ACCOUNT + ":";
    private static final String GROUPS = "CodeDeployDefault.HalfAtATime";
    private static final String NAMED = "CodeDeployDefault.AllAtOnce";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String application = EnforcementFixtures.uniqueName("deployed-");
    private final String user = EnforcementFixtures.uniqueName("deploying-");
    private String key;

    @BeforeEach
    void createAGroupWithAConfigurationAndAUser() {
        String role = EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", application,
                policyOf("""
                        {"Effect":"Allow","Principal":{"Service":"codedeploy.amazonaws.com"},
                         "Action":"sts:AssumeRole"}"""),
                policyOf(statement("Allow", "ec2:*", "*")));
        call(ACCOUNT, "CreateApplication", """
                {"applicationName":"%s","computePlatform":"Server"}""".formatted(application)).statusCode(200);
        cleanup.register(() -> call(ACCOUNT, "DeleteApplication", "{\"applicationName\":\"" + application + "\"}"));
        call(ACCOUNT, "CreateDeploymentGroup", """
                {"applicationName":"%s","deploymentGroupName":"live","deploymentConfigName":"%s",
                 "serviceRoleArn":"%s"}""".formatted(application, GROUPS, role)).statusCode(200);
        key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), auth(ACCOUNT, "iam"), user).accessKeyId();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ",\"deploymentConfigName\":null"})
    void aDeploymentNamingNoConfigurationNeedsTheOneOfItsGroup(String configuration) {
        allow(create(), configuration(NAMED), revision("GetApplicationRevision"));
        deploy(configuration).statusCode(400).body(containsString("is not authorized to perform: "
                + "codedeploy:GetDeploymentConfig on resource: " + ARNS + "deploymentconfig:" + GROUPS));

        allow(create(), configuration(GROUPS), revision("GetApplicationRevision"));
        deploy(configuration).statusCode(200).body("deploymentId", startsWith("d-"));
    }

    @Test
    void anEmptyNameDoesNotTakeThePlaceOfTheConfigurationOfTheGroup() {
        allow(create(), configuration(""), configuration(NAMED), revision("GetApplicationRevision"));
        deploy(",\"deploymentConfigName\":\"\"").statusCode(400).body(containsString("is not authorized to perform: "
                + "codedeploy:GetDeploymentConfig on resource: " + ARNS + "deploymentconfig:" + GROUPS));
    }

    @Test
    void aDeploymentNamingAConfigurationNeedsThatOneAndNotTheOneOfItsGroup() {
        String named = ",\"deploymentConfigName\":\"" + NAMED + "\"";
        allow(create(), configuration(GROUPS), revision("GetApplicationRevision"));
        deploy(named).statusCode(400).body(containsString("is not authorized to perform: "
                + "codedeploy:GetDeploymentConfig on resource: " + ARNS + "deploymentconfig:" + NAMED));

        allow(create(), configuration(NAMED), revision("GetApplicationRevision"));
        deploy(named).statusCode(200).body("deploymentId", startsWith("d-"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"GetApplicationRevision", "RegisterApplicationRevision"})
    void eitherPermissionForTheRevisionsOfTheApplicationWillDo(String action) {
        allow(create(), configuration(GROUPS));
        deploy("").statusCode(400).body(containsString("is not authorized to perform: "
                + "codedeploy:GetApplicationRevision on resource: " + ARNS + "application:" + application));
        allow(create(), configuration(GROUPS), statement("Allow", "codedeploy:" + action, ARNS + "application:other"));
        deploy("").statusCode(400).body(containsString("is not authorized to perform: "
                + "codedeploy:GetApplicationRevision on resource: " + ARNS + "application:" + application));

        String other = action.startsWith("Get") ? "RegisterApplicationRevision" : "GetApplicationRevision";
        allow(create(), configuration(GROUPS), revision(action), statement("Deny", "codedeploy:" + other, "*"));
        deploy("").statusCode(200).body("deploymentId", startsWith("d-"));
        allow(create(), configuration(GROUPS), statement("Allow", "codedeploy:*ApplicationRevision", "*"),
                statement("Deny", "codedeploy:*ApplicationRevision", "*"));
        deploy("").statusCode(400).body(containsString("codedeploy:GetApplicationRevision"));
    }

    private String create() {
        return statement("Allow", "codedeploy:CreateDeployment", ARNS + "deploymentgroup:" + application + "/live");
    }

    private static String configuration(String name) {
        return statement("Allow", "codedeploy:GetDeploymentConfig", ARNS + "deploymentconfig:" + name);
    }

    private String revision(String action) {
        return statement("Allow", "codedeploy:" + action, ARNS + "application:" + application);
    }

    private void allow(String... statements) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(ACCOUNT, "iam"), user, "deploy",
                policyOf(String.join(",", statements)));
    }

    private ValidatableResponse deploy(String configuration) {
        return call(key, "CreateDeployment", """
                {"applicationName":"%s","deploymentGroupName":"live"%s,"revision":{"revisionType":"AppSpecContent",
                 "appSpecContent":{"content":"{\\"version\\":\\"0.0\\"}"}}}""".formatted(application, configuration));
    }

    private static ValidatableResponse call(String key, String operation, String body) {
        return given().contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "CodeDeploy_20141006." + operation)
                .header("Authorization", auth(key, "codedeploy")).body(body).when().post("/").then();
    }
}
