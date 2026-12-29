package io.floci.aws.services.codedeploy;

import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A member of a CodeDeploy request that is sent as null is one left out. */
@QuarkusTest
class CodeDeployNullMembersIntegrationTest {

    private static final String AUTH = auth("318273645504", "us-east-1", "codedeploy");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeEach
    void createApplicationAndGroup() {
        codeDeploy("CreateApplication", "{\"applicationName\": \"nulls\"}");
        cleanup.register(() -> codeDeploy("DeleteApplication", "{\"applicationName\": \"nulls\"}"));
        codeDeploy("CreateDeploymentGroup", """
                {"applicationName": "nulls", "deploymentGroupName": "web",
                 "serviceRoleArn": "arn:aws:iam::318273645504:role/deploy",
                 "deploymentConfigName": "CodeDeployDefault.AllAtOnce",
                 "ec2TagFilters": [{"Key": "team", "Value": "web", "Type": "KEY_AND_VALUE"}],
                 "outdatedInstancesStrategy": "IGNORE", "terminationHookEnabled": true}""");
        cleanup.register(() -> codeDeploy("DeleteDeploymentGroup",
                "{\"applicationName\": \"nulls\", \"deploymentGroupName\": \"web\"}"));
    }

    @Test
    void anApplicationKeepsItsNameWhenTheNewOneIsNull() {
        codeDeploy("UpdateApplication", "{\"applicationName\": \"nulls\", \"newApplicationName\": null}");

        codeDeploy("GetApplication", "{\"applicationName\": \"nulls\"}")
                .body("application.applicationName", equalTo("nulls"));
    }

    @Test
    void anApplicationCreatedWithANullPlatformHasTheDefault() {
        codeDeploy("CreateApplication", "{\"applicationName\": \"defaults\", \"computePlatform\": null}");
        cleanup.register(() -> codeDeploy("DeleteApplication", "{\"applicationName\": \"defaults\"}"));

        codeDeploy("GetApplication", "{\"applicationName\": \"defaults\"}")
                .body("application.computePlatform", equalTo("Server"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"newDeploymentGroupName", "deploymentConfigName", "serviceRoleArn",
            "outdatedInstancesStrategy", "terminationHookEnabled"})
    void anUpdateKeepsTheSettingItGivesAsNull(String member) {
        Map<String, Object> before = group("web");

        update("\"" + member + "\": null");

        assertEquals(before, group("web"));
    }

    @Test
    void aNullInANestedStructureIsLeftOut() {
        update("\"alarmConfiguration\": {\"enabled\": false, \"ignorePollAlarmFailure\": null}");

        assertEquals(Map.of("enabled", false), group("web").get("alarmConfiguration"));
    }

    @Test
    void anUpdateRemovesTheTagFiltersWithAnEmptyList() {
        update("\"ec2TagFilters\": [], \"serviceRoleArn\": null");

        assertEquals(List.of(), group("web").get("ec2TagFilters"));
    }

    @Test
    void aGroupCreatedWithNullsHasTheDefaults() {
        codeDeploy("CreateDeploymentGroup", """
                {"applicationName": "nulls", "deploymentGroupName": "defaults", "deploymentConfigName": null,
                 "serviceRoleArn": "arn:aws:iam::318273645504:role/deploy", "computePlatform": null}""");
        cleanup.register(() -> codeDeploy("DeleteDeploymentGroup",
                "{\"applicationName\": \"nulls\", \"deploymentGroupName\": \"defaults\"}"));

        assertEquals("CodeDeployDefault.OneAtATime", group("defaults").get("deploymentConfigName"));
    }

    private static Map<String, Object> group(String name) {
        return codeDeploy("GetDeploymentGroup",
                "{\"applicationName\": \"nulls\", \"deploymentGroupName\": \"" + name + "\"}")
                .extract().path("deploymentGroupInfo");
    }

    private static void update(String members) {
        codeDeploy("UpdateDeploymentGroup",
                "{\"applicationName\": \"nulls\", \"currentDeploymentGroupName\": \"web\", " + members + "}");
    }

    private static ValidatableResponse codeDeploy(String action, String body) {
        return given().header("Authorization", AUTH).header("X-Amz-Target", "CodeDeploy_20141006." + action)
                .contentType("application/x-amz-json-1.1").body(body).when().post("/").then().statusCode(200);
    }
}
