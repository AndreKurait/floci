package io.floci.aws.services.codedeploy;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.codedeploy.CodeDeployClient;
import software.amazon.awssdk.services.codedeploy.model.DeploymentConfigAlreadyExistsException;
import software.amazon.awssdk.services.codedeploy.model.DeploymentConfigDoesNotExistException;
import software.amazon.awssdk.services.codedeploy.model.DeploymentConfigInfo;
import software.amazon.awssdk.services.codedeploy.model.DeploymentGroupInfo;
import software.amazon.awssdk.services.codedeploy.model.InvalidTrafficRoutingConfigurationException;
import software.amazon.awssdk.services.codedeploy.model.RevisionLocationType;
import software.amazon.awssdk.services.codedeploy.model.TimeRange;
import software.amazon.awssdk.services.codedeploy.model.TrafficRoutingConfig;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CodeDeployIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @CsvSource({",Server", "Lambda,Lambda", "ECS,ECS"})
    void deploymentGroupReadsReturnTheApplicationPlatform(String requestedPlatform, String expectedPlatform) {
        String app = "group-platform-" + UUID.randomUUID();
        String group = "production";
        try (CodeDeployClient client = AwsTestClients.create(
                CodeDeployClient.builder(), "000000000000", Region.US_EAST_1)) {
            client.createApplication(request -> request.applicationName(app).computePlatform(requestedPlatform));
            try {
                client.createDeploymentGroup(request -> request.applicationName(app).deploymentGroupName(group)
                        .serviceRoleArn("arn:aws:iam::000000000000:role/codedeploy-role"));
                DeploymentGroupInfo single = client.getDeploymentGroup(request -> request
                        .applicationName(app).deploymentGroupName(group)).deploymentGroupInfo();
                DeploymentGroupInfo batched = client.batchGetDeploymentGroups(request -> request
                        .applicationName(app).deploymentGroupNames(group)).deploymentGroupsInfo().getFirst();
                assertAll(
                        () -> assertEquals(expectedPlatform, single.computePlatformAsString()),
                        () -> assertEquals(expectedPlatform, batched.computePlatformAsString()));
            } finally {
                client.deleteApplication(request -> request.applicationName(app));
            }
        }
    }

    @Test
    void listDeploymentsKeepsOnlyDeploymentsCreatedInTheTimeRange() {
        String app = "time-range-" + UUID.randomUUID();
        String group = "production";
        try (CodeDeployClient client = AwsTestClients.create(
                CodeDeployClient.builder(), "000000000000", Region.US_EAST_1)) {
            client.createApplication(request -> request.applicationName(app).computePlatform("Server"));
            try {
                client.createDeploymentGroup(request -> request.applicationName(app).deploymentGroupName(group)
                        .serviceRoleArn("arn:aws:iam::000000000000:role/codedeploy-role"));
                String id = client.createDeployment(request -> request.applicationName(app)
                        .deploymentGroupName(group)
                        .revision(revision -> revision.revisionType(RevisionLocationType.APP_SPEC_CONTENT)
                                .appSpecContent(content -> content.content("os: linux"))))
                        .deploymentId();
                Instant created = client.getDeployment(request -> request.deploymentId(id))
                        .deploymentInfo().createTime();
                Instant before = created.minus(Duration.ofHours(1));
                Instant after = created.plus(Duration.ofHours(1));
                Function<TimeRange, List<String>> listed = range -> client.listDeployments(request -> request
                        .applicationName(app).deploymentGroupName(group).createTimeRange(range)).deployments();

                assertAll(
                        () -> assertEquals(List.of(id), listed.apply(TimeRange.builder()
                                .start(before).end(after).build())),
                        () -> assertEquals(List.of(), listed.apply(TimeRange.builder().start(after).build())),
                        () -> assertEquals(List.of(), listed.apply(TimeRange.builder().end(before).build())),
                        () -> assertEquals(List.of(id), listed.apply(TimeRange.builder().start(before).build())),
                        () -> assertEquals(List.of(id), listed.apply(TimeRange.builder().end(after).build())));
            } finally {
                client.deleteApplication(request -> request.applicationName(app));
            }
        }
    }

    @Test
    void listDeploymentsRefusesACreateTimeRangeBoundThatIsNoTimestamp() {
        given()
            .header("X-Amz-Target", "CodeDeploy_20141006.ListDeployments")
            .contentType(CONTENT_TYPE)
            .body("""
                {"createTimeRange": {"start": "yesterday"}}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("InvalidTimeRangeException"));
    }

    @Test
    void duplicateDeploymentConfigKeepsTheOriginalIdAndTrafficSettings() {
        String name = "existing-config-" + UUID.randomUUID();
        TrafficRoutingConfig original = trafficStep("Canary", 25, 5);
        try (CodeDeployClient client = AwsTestClients.create(
                CodeDeployClient.builder(), "000000000000", Region.US_EAST_1)) {
            String id = client.createDeploymentConfig(request -> request.deploymentConfigName(name)
                    .computePlatform("Lambda").trafficRoutingConfig(original)).deploymentConfigId();
            try {
                assertThrows(DeploymentConfigAlreadyExistsException.class,
                        () -> client.createDeploymentConfig(request -> request.deploymentConfigName(name)
                                .computePlatform("Lambda").trafficRoutingConfig(trafficStep("Linear", 50, 2))));
                DeploymentConfigInfo stored = client.getDeploymentConfig(request -> request.deploymentConfigName(name))
                        .deploymentConfigInfo();
                assertEquals(id, stored.deploymentConfigId());
                assertEquals(original, stored.trafficRoutingConfig());
            } finally {
                client.deleteDeploymentConfig(request -> request.deploymentConfigName(name));
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"Canary,0,1", "Canary,100,1", "Linear,0,1", "Linear,100,1", "Canary,25,-1", "Linear,25,-1"})
    void invalidTrafficStepsAreRejectedByCreateDeploymentConfig(String mode, int percentage, int interval) {
        String name = "invalid-steps-" + UUID.randomUUID();
        try (CodeDeployClient client = AwsTestClients.create(
                CodeDeployClient.builder(), "000000000000", Region.US_EAST_1)) {
            assertThrows(InvalidTrafficRoutingConfigurationException.class,
                    () -> client.createDeploymentConfig(request -> request.deploymentConfigName(name)
                            .computePlatform("Lambda").trafficRoutingConfig(trafficStep(mode, percentage, interval))));
            assertThrows(DeploymentConfigDoesNotExistException.class,
                    () -> client.getDeploymentConfig(request -> request.deploymentConfigName(name)));
        }
    }

    @ParameterizedTest
    @CsvSource({"Canary,1", "Canary,99", "Linear,1", "Linear,99"})
    void createDeploymentConfigAcceptsBothPercentageLimits(String mode, int percentage) {
        String name = "valid-steps-" + UUID.randomUUID();
        TrafficRoutingConfig traffic = trafficStep(mode, percentage, 0);
        try (CodeDeployClient client = AwsTestClients.create(
                CodeDeployClient.builder(), "000000000000", Region.US_EAST_1)) {
            client.createDeploymentConfig(request -> request.deploymentConfigName(name)
                    .computePlatform("Lambda").trafficRoutingConfig(traffic));
            try {
                assertEquals(traffic, client.getDeploymentConfig(request -> request.deploymentConfigName(name))
                        .deploymentConfigInfo().trafficRoutingConfig());
            } finally {
                client.deleteDeploymentConfig(request -> request.deploymentConfigName(name));
            }
        }
    }

    private static TrafficRoutingConfig trafficStep(String mode, int percentage, int interval) {
        TrafficRoutingConfig.Builder traffic = TrafficRoutingConfig.builder().type("TimeBased" + mode);
        if ("Canary".equals(mode)) {
            traffic.timeBasedCanary(step -> step.canaryPercentage(percentage).canaryInterval(interval));
        } else {
            traffic.timeBasedLinear(step -> step.linearPercentage(percentage).linearInterval(interval));
        }
        return traffic.build();
    }

    @Test
    @Order(1)
    void listDeploymentConfigsIncludesBuiltIns() {
        given()
            .header("X-Amz-Target", "CodeDeploy_20141006.ListDeploymentConfigs")
            .contentType(CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("deploymentConfigsList", hasItem("CodeDeployDefault.AllAtOnce"))
            .body("deploymentConfigsList", hasItem("CodeDeployDefault.HalfAtATime"))
            .body("deploymentConfigsList", hasItem("CodeDeployDefault.OneAtATime"))
            .body("deploymentConfigsList", hasItem("CodeDeployDefault.LambdaAllAtOnce"))
            .body("deploymentConfigsList", hasItem("CodeDeployDefault.ECSAllAtOnce"));
    }

    @Test
    @Order(2)
    void getBuiltInDeploymentConfig() {
        given()
            .header("X-Amz-Target", "CodeDeploy_20141006.GetDeploymentConfig")
            .contentType(CONTENT_TYPE)
            .body("""
                {"deploymentConfigName": "CodeDeployDefault.LambdaAllAtOnce"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("deploymentConfigInfo.deploymentConfigName", equalTo("CodeDeployDefault.LambdaAllAtOnce"))
            .body("deploymentConfigInfo.computePlatform", equalTo("Lambda"))
            .body("deploymentConfigInfo.trafficRoutingConfig.type", equalTo("AllAtOnce"));
    }

    @Test
    @Order(3)
    void createApplication() {
        given()
            .header("X-Amz-Target", "CodeDeploy_20141006.CreateApplication")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                    "applicationName": "my-lambda-app",
                    "computePlatform": "Lambda"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("applicationId", notNullValue());
    }

    @Test
    @Order(4)
    void createDuplicateApplicationFails() {
        given()
            .header("X-Amz-Target", "CodeDeploy_20141006.CreateApplication")
            .contentType(CONTENT_TYPE)
            .body("""
                {"applicationName": "my-lambda-app", "computePlatform": "Lambda"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ApplicationAlreadyExistsException"));
    }

    @Test
    @Order(5)
    void getApplication() {
        given()
            .header("X-Amz-Target", "CodeDeploy_20141006.GetApplication")
            .contentType(CONTENT_TYPE)
            .body("""
                {"applicationName": "my-lambda-app"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("application.applicationName", equalTo("my-lambda-app"))
            .body("application.computePlatform", equalTo("Lambda"))
            .body("application.linkedToGitHub", equalTo(false));
    }

    @Test
    @Order(6)
    void listApplications() {
        given()
            .header("X-Amz-Target", "CodeDeploy_20141006.ListApplications")
            .contentType(CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("applications", hasItem("my-lambda-app"));
    }

    @Test
    @Order(7)
    void batchGetApplications() {
        given()
            .header("X-Amz-Target", "CodeDeploy_20141006.BatchGetApplications")
            .contentType(CONTENT_TYPE)
            .body("""
                {"applicationNames": ["my-lambda-app"]}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("applicationsInfo", hasSize(1))
            .body("applicationsInfo[0].applicationName", equalTo("my-lambda-app"));
    }

    @Test
    @Order(8)
    void createDeploymentGroup() {
        given()
            .header("X-Amz-Target", "CodeDeploy_20141006.CreateDeploymentGroup")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                    "applicationName": "my-lambda-app",
                    "deploymentGroupName": "my-lambda-dg",
                    "deploymentConfigName": "CodeDeployDefault.LambdaAllAtOnce",
                    "serviceRoleArn": "arn:aws:iam::000000000000:role/codedeploy-role",
                    "deploymentStyle": {
                        "deploymentType": "BLUE_GREEN",
                        "deploymentOption": "WITH_TRAFFIC_CONTROL"
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("deploymentGroupId", notNullValue());
    }

    @Test
    @Order(9)
    void getDeploymentGroup() {
        given()
            .header("X-Amz-Target", "CodeDeploy_20141006.GetDeploymentGroup")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                    "applicationName": "my-lambda-app",
                    "deploymentGroupName": "my-lambda-dg"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("deploymentGroupInfo.deploymentGroupName", equalTo("my-lambda-dg"))
            .body("deploymentGroupInfo.applicationName", equalTo("my-lambda-app"))
            .body("deploymentGroupInfo.deploymentConfigName", equalTo("CodeDeployDefault.LambdaAllAtOnce"))
            .body("deploymentGroupInfo.serviceRoleArn", equalTo("arn:aws:iam::000000000000:role/codedeploy-role"));
    }

    @Test
    @Order(10)
    void listDeploymentGroups() {
        given()
            .header("X-Amz-Target", "CodeDeploy_20141006.ListDeploymentGroups")
            .contentType(CONTENT_TYPE)
            .body("""
                {"applicationName": "my-lambda-app"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("applicationName", equalTo("my-lambda-app"))
            .body("deploymentGroups", hasItem("my-lambda-dg"));
    }

    @Test
    @Order(10)
    void listDeploymentGroupsWithoutApplicationNameFails() {
        given()
            .header("X-Amz-Target", "CodeDeploy_20141006.ListDeploymentGroups")
            .contentType(CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ApplicationNameRequiredException"));
    }

    @Test
    @Order(11)
    void batchGetDeploymentGroups() {
        given()
            .header("X-Amz-Target", "CodeDeploy_20141006.BatchGetDeploymentGroups")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                    "applicationName": "my-lambda-app",
                    "deploymentGroupNames": ["my-lambda-dg"]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("deploymentGroupsInfo", hasSize(1))
            .body("deploymentGroupsInfo[0].deploymentGroupName", equalTo("my-lambda-dg"));
    }

    @Test
    @Order(12)
    void createCustomDeploymentConfig() {
        given()
            .header("X-Amz-Target", "CodeDeploy_20141006.CreateDeploymentConfig")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                    "deploymentConfigName": "MyCustomConfig",
                    "minimumHealthyHosts": {
                        "type": "FLEET_PERCENT",
                        "value": 75
                    },
                    "computePlatform": "Server"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("deploymentConfigId", notNullValue());
    }

    @Test
    @Order(13)
    void getCustomDeploymentConfig() {
        given()
            .header("X-Amz-Target", "CodeDeploy_20141006.GetDeploymentConfig")
            .contentType(CONTENT_TYPE)
            .body("""
                {"deploymentConfigName": "MyCustomConfig"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("deploymentConfigInfo.deploymentConfigName", equalTo("MyCustomConfig"))
            .body("deploymentConfigInfo.computePlatform", equalTo("Server"))
            .body("deploymentConfigInfo.minimumHealthyHosts.type", equalTo("FLEET_PERCENT"))
            .body("deploymentConfigInfo.minimumHealthyHosts.value", equalTo(75));
    }

    @Test
    @Order(14)
    void cannotCreateDeploymentConfigWithBuiltInPrefix() {
        given()
            .header("X-Amz-Target", "CodeDeploy_20141006.CreateDeploymentConfig")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                    "deploymentConfigName": "CodeDeployDefault.MyCustom",
                    "minimumHealthyHosts": {"type": "FLEET_PERCENT", "value": 50}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("InvalidDeploymentConfigNameException"));
    }

    @Test
    @Order(15)
    void tagAndUntagResource() {
        String appArn = "arn:aws:codedeploy:us-east-1:000000000000:application:my-lambda-app";

        given()
            .header("X-Amz-Target", "CodeDeploy_20141006.TagResource")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                    "ResourceArn": "arn:aws:codedeploy:us-east-1:000000000000:application:my-lambda-app",
                    "Tags": [
                        {"Key": "env", "Value": "test"},
                        {"Key": "team", "Value": "platform"}
                    ]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "CodeDeploy_20141006.ListTagsForResource")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ResourceArn": "arn:aws:codedeploy:us-east-1:000000000000:application:my-lambda-app"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Tags", hasSize(2))
            .body("Tags.Key", hasItems("env", "team"));

        given()
            .header("X-Amz-Target", "CodeDeploy_20141006.UntagResource")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                    "ResourceArn": "arn:aws:codedeploy:us-east-1:000000000000:application:my-lambda-app",
                    "TagKeys": ["team"]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "CodeDeploy_20141006.ListTagsForResource")
            .contentType(CONTENT_TYPE)
            .body("""
                {"ResourceArn": "arn:aws:codedeploy:us-east-1:000000000000:application:my-lambda-app"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Tags", hasSize(1))
            .body("Tags[0].Key", equalTo("env"));
    }

    @Test
    @Order(16)
    void deleteDeploymentGroupAndApplication() {
        given()
            .header("X-Amz-Target", "CodeDeploy_20141006.DeleteDeploymentGroup")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                    "applicationName": "my-lambda-app",
                    "deploymentGroupName": "my-lambda-dg"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "CodeDeploy_20141006.DeleteApplication")
            .contentType(CONTENT_TYPE)
            .body("""
                {"applicationName": "my-lambda-app"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(17)
    void deleteCustomDeploymentConfig() {
        given()
            .header("X-Amz-Target", "CodeDeploy_20141006.DeleteDeploymentConfig")
            .contentType(CONTENT_TYPE)
            .body("""
                {"deploymentConfigName": "MyCustomConfig"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(18)
    void cannotDeleteBuiltInDeploymentConfig() {
        given()
            .header("X-Amz-Target", "CodeDeploy_20141006.DeleteDeploymentConfig")
            .contentType(CONTENT_TYPE)
            .body("""
                {"deploymentConfigName": "CodeDeployDefault.AllAtOnce"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("InvalidOperationException"))
            .body("message", equalTo("Can not delete a predefined deployment configuration"));
    }

    /**
     * A request without the name or ID it needs is refused as CodeDeploy refuses it, and changes nothing. APP and
     * GROUP stand for an application and a deployment group that exist.
     *
     * <p>For an empty name, the API Reference is the reason where no answer of AWS is recorded: the pages
     * API_CreateDeploymentGroup, API_CreateDeploymentConfig, API_DeleteDeploymentConfig, API_DeleteApplication and
     * API_UpdateApplication give the name a minimum length of 1 and list the error for a missing one.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
            "UpdateApplication|{}|Application",
            "UpdateApplication|{'applicationName':'','newApplicationName':'renamed'}|Application",
            "UpdateApplication|{'applicationName':'APP','newApplicationName':''}|Application",
            "DeleteApplication|{}|Application",
            "DeleteApplication|{'applicationName':''}|Application",
            "GetDeploymentGroup|{'deploymentGroupName':'GROUP'}|Application",
            "CreateDeploymentGroup|{'applicationName':'APP','serviceRoleArn':'ROLE'}|Deployment Group",
            "CreateDeploymentGroup|{'applicationName':'APP','serviceRoleArn':'ROLE','deploymentGroupName':null}"
                    + "|Deployment Group",
            "CreateDeploymentGroup|{'applicationName':'APP','serviceRoleArn':'ROLE','deploymentGroupName':''}"
                    + "|Deployment Group",
            "GetDeploymentGroup|{'applicationName':'APP'}|Deployment Group",
            "UpdateDeploymentGroup|{'applicationName':'APP'}|Deployment Group",
            "UpdateDeploymentGroup|{'applicationName':'APP','currentDeploymentGroupName':''}|Deployment Group",
            "UpdateDeploymentGroup|{'applicationName':'APP','currentDeploymentGroupName':'GROUP',"
                    + "'newDeploymentGroupName':''}|Deployment Group",
            "DeleteDeploymentGroup|{'applicationName':'APP'}|Deployment Group",
            "DeleteDeploymentGroup|{'applicationName':'APP','deploymentGroupName':''}|Deployment Group",
            "CreateDeploymentConfig|{'minimumHealthyHosts':{'type':'HOST_COUNT','value':1}}|Deployment Config",
            "CreateDeploymentConfig|{'deploymentConfigName':null}|Deployment Config",
            "CreateDeploymentConfig|{'deploymentConfigName':''}|Deployment Config",
            "GetDeploymentConfig|{}|Deployment Config",
            "DeleteDeploymentConfig|{}|Deployment Config",
            "DeleteDeploymentConfig|{'deploymentConfigName':''}|Deployment Config"})
    void aRequestWithoutTheNameItNeedsIsRefusedAndChangesNothing(String operation, String body, String missing) {
        String app = "names-" + UUID.randomUUID();
        call("CreateApplication", "{'applicationName':'" + app + "','computePlatform':'Lambda'}").statusCode(200);
        try {
            call("CreateDeploymentGroup", "{'applicationName':'" + app + "','deploymentGroupName':'production',"
                    + "'serviceRoleArn':'arn:aws:iam::000000000000:role/codedeploy-role'}").statusCode(200);

            call(operation, body.replace("APP", app).replace("GROUP", "production")
                    .replace("ROLE", "arn:aws:iam::000000000000:role/codedeploy-role")).statusCode(400)
                    .body("__type", equalTo(missing.replace(" ", "") + "NameRequiredException"))
                    .body("message", equalTo(missing + " name is missing"));

            call("GetApplication", "{'applicationName':'" + app + "'}").statusCode(200);
            call("ListApplications", "{}").statusCode(200).body("applications", not(hasItem("")));
            call("ListDeploymentGroups", "{'applicationName':'" + app + "'}").statusCode(200)
                    .body("deploymentGroups", equalTo(List.of("production")));
            call("ListDeploymentConfigs", "{}").statusCode(200).body("deploymentConfigsList", not(hasItem("")));
        } finally {
            call("DeleteApplication", "{'applicationName':'" + app + "'}").statusCode(200);
        }
    }

    /** A new name of null is one left out, so the application and the group keep their names. */
    @Test
    void aNewNameOfNullIsNoRename() {
        String app = "null-name-" + UUID.randomUUID();
        call("CreateApplication", "{'applicationName':'" + app + "','computePlatform':'Lambda'}").statusCode(200);
        try {
            call("CreateDeploymentGroup", "{'applicationName':'" + app + "','deploymentGroupName':'production',"
                    + "'serviceRoleArn':'arn:aws:iam::000000000000:role/codedeploy-role'}").statusCode(200);

            call("UpdateDeploymentGroup", "{'applicationName':'" + app + "',"
                    + "'currentDeploymentGroupName':'production','newDeploymentGroupName':null}").statusCode(200);
            call("ListDeploymentGroups", "{'applicationName':'" + app + "'}").statusCode(200)
                    .body("deploymentGroups", equalTo(List.of("production")));
            call("UpdateApplication", "{'applicationName':'" + app + "','newApplicationName':null}").statusCode(200);
            call("GetApplication", "{'applicationName':'" + app + "'}").statusCode(200);
        } finally {
            call("DeleteApplication", "{'applicationName':'" + app + "'}");
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
            "GetDeployment|{}|DeploymentIdRequiredException|DeploymentId is required",
            "GetDeployment|{'deploymentId':''}|DeploymentIdRequiredException|DeploymentId is required",
            "StopDeployment|{}|DeploymentIdRequiredException|DeploymentId is required",
            "PutLifecycleEventHookExecutionStatus|{'lifecycleEventHookExecutionId':'hook','status':'Succeeded'}"
                    + "|DeploymentIdRequiredException|DeploymentId is required",
            "PutLifecycleEventHookExecutionStatus|{'deploymentId':'d-1','status':'Succeeded'}"
                    + "|InvalidLifecycleEventHookExecutionIdException|The lifecycleEventHookExecutionId is invalid"})
    void aRequestWithoutTheIdItNeedsIsRefused(String operation, String body, String error, String message) {
        call(operation, body).statusCode(400).body("__type", equalTo(error)).body("message", equalTo(message));
    }

    private static ValidatableResponse call(String operation, String body) {
        return given()
            .header("X-Amz-Target", "CodeDeploy_20141006." + operation)
            .contentType(CONTENT_TYPE)
            .body(body.replace('\'', '"'))
        .when()
            .post("/")
        .then();
    }
}
