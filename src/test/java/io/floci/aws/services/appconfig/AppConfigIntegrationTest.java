package io.floci.aws.services.appconfig;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AppConfigIntegrationTest {

    private static String appId;
    private static String envId;
    private static String profileId;
    private static String strategyId;
    private static String configToken;
    private static String nextConfigToken;
    private static String unchangedConfigToken;
    private static String intervalToken;
    private static String emptyAppId;
    private static String emptyEnvId;
    private static String emptyProfileId;
    private static String deploymentNextToken;
    private static String secondDeploymentNextToken;
    private static String variantFlagsSessionBody;

    @BeforeAll
    static void setup() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test @Order(1)
    void createApplication() {
        appId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\": \"test-app\", \"Description\": \"Test App\"}")
                .when().post("/applications")
                .then()
                .statusCode(201)
                .body("Name", equalTo("test-app"))
                .extract().path("Id");
    }

    @Test @Order(2)
    void createEnvironment() {
        envId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\": \"test-env\"}")
                .when().post("/applications/" + appId + "/environments")
                .then()
                .statusCode(201)
                .body("Name", equalTo("test-env"))
                .body("State", equalTo("ReadyForDeployment"))
                .extract().path("Id");
    }

    @Test @Order(3)
    void createConfigurationProfile() {
        profileId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\": \"test-profile\", \"LocationUri\": \"hosted\", \"Type\": \"AWS.Freeform\"}")
                .when().post("/applications/" + appId + "/configurationprofiles")
                .then()
                .statusCode(201)
                .body("Name", equalTo("test-profile"))
                .extract().path("Id");
    }

    @Test @Order(4)
    void createHostedConfigurationVersion() {
        given()
                .header("Content-Type", "application/json")
                .header("Description", "v1")
                .body("{\"foo\": \"bar\"}".getBytes())
                .when().post("/applications/" + appId + "/configurationprofiles/" + profileId + "/hostedconfigurationversions")
                .then()
                .statusCode(201)
                .header("Version-Number", equalTo("1"));
    }

    @Test @Order(5)
    void createDeploymentStrategy() {
        strategyId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\": \"immediate\", \"DeploymentDurationInMinutes\": 0, \"GrowthFactor\": 100, \"FinalBakeTimeInMinutes\": 0}")
                .when().post("/deploymentstrategies")
                .then()
                .statusCode(201)
                .body("Name", equalTo("immediate"))
                .extract().path("Id");
    }

    @Test @Order(6)
    void startDeployment() {
        given()
                .contentType(ContentType.JSON)
                .body("{\"ConfigurationProfileId\": \"" + profileId + "\", \"ConfigurationVersion\": \"1\", \"DeploymentStrategyId\": \"" + strategyId + "\"}")
                .when().post("/applications/" + appId + "/environments/" + envId + "/deployments")
                .then()
                .statusCode(201)
                .body("State", equalTo("COMPLETE"));
    }

    @Test @Order(7)
    void startConfigurationSession() {
        configToken = given()
                .contentType(ContentType.JSON)
                .body("{\"ApplicationIdentifier\": \"" + appId + "\", \"EnvironmentIdentifier\": \"" + envId + "\", \"ConfigurationProfileIdentifier\": \"" + profileId + "\"}")
                .when().post("/configurationsessions")
                .then()
                .statusCode(201)
                .body("InitialConfigurationToken", notNullValue())
                .extract().path("InitialConfigurationToken");
    }

    @Test @Order(8)
    void getLatestConfiguration() {
        nextConfigToken = given()
                .queryParam("configuration_token", configToken)
                .when().get("/configuration")
                .then()
                .statusCode(200)
                .header("Content-Type", startsWith("application/json"))
                .header("Version-Label", nullValue())
                .header("Next-Poll-Configuration-Token", notNullValue())
                .header("Next-Poll-Configuration-Token", not(equalTo(configToken)))
                .header("Next-Poll-Interval-In-Seconds", equalTo("15"))
                .body("foo", equalTo("bar"))
                .extract().header("Next-Poll-Configuration-Token");
    }

    @Test @Order(9)
    void staleConfigurationTokenIsRejected() {
        given()
                .queryParam("configuration_token", configToken)
                .when().get("/configuration")
                .then()
                .statusCode(400)
                .body("__type", equalTo("BadRequestException"))
                .body("message", equalTo("Invalid configuration token"));
    }

    @Test @Order(10)
    void invalidConfigurationTokenIsRejected() {
        given()
                .queryParam("configuration_token", "not-a-real-token")
                .when().get("/configuration")
                .then()
                .statusCode(400)
                .body("__type", equalTo("BadRequestException"))
                .body("message", equalTo("Invalid configuration token"));
    }

    @Test @Order(11)
    void repeatedPollWithSameVersionReturnsEmptyPayload() {
        String storedContentType = given()
                .when().get("/applications/" + appId + "/configurationprofiles/" + profileId
                        + "/hostedconfigurationversions/1")
                .then().statusCode(200)
                .header("Content-Type", startsWith("application/json"))
                .extract().header("Content-Type");
        unchangedConfigToken = given()
                .queryParam("configuration_token", nextConfigToken)
                .when().get("/configuration")
                .then()
                .statusCode(200)
                .header("Content-Type", equalTo(storedContentType))
                .header("Version-Label", nullValue())
                .header("Next-Poll-Configuration-Token", notNullValue())
                .header("Next-Poll-Configuration-Token", not(equalTo(nextConfigToken)))
                .header("Next-Poll-Interval-In-Seconds", equalTo("15"))
                .body(equalTo(""))
                .extract().header("Next-Poll-Configuration-Token");
    }

    @Test @Order(12)
    void updatedDeploymentIsVisibleOnNextPollToken() {
        given()
                .header("Content-Type", "application/json")
                .header("Description", "v2")
                .header("VersionLabel", "release-two")
                .body("{\"foo\": \"baz\"}".getBytes())
                .when().post("/applications/" + appId + "/configurationprofiles/" + profileId + "/hostedconfigurationversions")
                .then()
                .statusCode(201)
                .header("Version-Number", equalTo("2"));

        given()
                .contentType(ContentType.JSON)
                .body("{\"ConfigurationProfileId\": \"" + profileId + "\", \"ConfigurationVersion\": \"2\", \"DeploymentStrategyId\": \"" + strategyId + "\"}")
                .when().post("/applications/" + appId + "/environments/" + envId + "/deployments")
                .then()
                .statusCode(201)
                .body("State", equalTo("COMPLETE"));

        given()
                .queryParam("configuration_token", unchangedConfigToken)
                .when().get("/configuration")
                .then()
                .statusCode(200)
                .header("Content-Type", startsWith("application/json"))
                .header("Version-Label", equalTo("release-two"))
                .header("Next-Poll-Configuration-Token", notNullValue())
                .header("Next-Poll-Configuration-Token", not(equalTo(unchangedConfigToken)))
                .body("foo", equalTo("baz"));
    }

    @Test @Order(13)
    void concurrentSessionsTrackLastVersionIndependently() {
        String firstToken = given()
                .contentType(ContentType.JSON)
                .body("{\"ApplicationIdentifier\": \"" + appId + "\", \"EnvironmentIdentifier\": \"" + envId + "\", \"ConfigurationProfileIdentifier\": \"" + profileId + "\"}")
                .when().post("/configurationsessions")
                .then()
                .statusCode(201)
                .extract().path("InitialConfigurationToken");

        String secondToken = given()
                .contentType(ContentType.JSON)
                .body("{\"ApplicationIdentifier\": \"" + appId + "\", \"EnvironmentIdentifier\": \"" + envId + "\", \"ConfigurationProfileIdentifier\": \"" + profileId + "\"}")
                .when().post("/configurationsessions")
                .then()
                .statusCode(201)
                .extract().path("InitialConfigurationToken");

        String firstNextToken = given()
                .queryParam("configuration_token", firstToken)
                .when().get("/configuration")
                .then()
                .statusCode(200)
                .header("Version-Label", equalTo("release-two"))
                .body("foo", equalTo("baz"))
                .extract().header("Next-Poll-Configuration-Token");

        given()
                .queryParam("configuration_token", secondToken)
                .when().get("/configuration")
                .then()
                .statusCode(200)
                .header("Version-Label", equalTo("release-two"))
                .body("foo", equalTo("baz"));

        given()
                .queryParam("configuration_token", firstNextToken)
                .when().get("/configuration")
                .then()
                .statusCode(200)
                .header("Version-Label", nullValue())
                .body(equalTo(""));
    }

    @Test @Order(14)
    @DisplayName("Poll interval: requested minimum is returned to the client")
    void requiredMinimumPollIntervalIsReturned() {
        intervalToken = given()
                .contentType(ContentType.JSON)
                .body("{\"ApplicationIdentifier\": \"" + appId + "\", \"EnvironmentIdentifier\": \"" + envId + "\", \"ConfigurationProfileIdentifier\": \"" + profileId + "\", \"RequiredMinimumPollIntervalInSeconds\": 60}")
                .when().post("/configurationsessions")
                .then()
                .statusCode(201)
                .body("InitialConfigurationToken", notNullValue())
                .extract().path("InitialConfigurationToken");

        String immediateNextToken = given()
                .queryParam("configuration_token", intervalToken)
                .when().get("/configuration")
                .then()
                .statusCode(200)
                .header("Next-Poll-Configuration-Token", notNullValue())
                .header("Next-Poll-Interval-In-Seconds", equalTo("60"))
                .extract().header("Next-Poll-Configuration-Token");

        // The session requires 60 s between polls, so the token the poll handed back is refused until then.
        given()
                .queryParam("configuration_token", immediateNextToken)
                .when().get("/configuration")
                .then()
                .statusCode(400)
                .header("Next-Poll-Configuration-Token", nullValue())
                .body("__type", equalTo("BadRequestException"))
                .body("message", equalTo("Request too early"))
                .body("Reason", equalTo("InvalidParameters"))
                .body("Details.InvalidParameters.ConfigurationToken.Problem", equalTo("PollIntervalNotSatisfied"));
    }

    @Test @Order(34)
    void requiredMinimumPollIntervalMustBeWithinAwsLimits() {
        given()
                .contentType(ContentType.JSON)
                .body("{\"ApplicationIdentifier\": \"" + appId + "\", \"EnvironmentIdentifier\": \"" + envId + "\", \"ConfigurationProfileIdentifier\": \"" + profileId + "\", \"RequiredMinimumPollIntervalInSeconds\": 14}")
                .when().post("/configurationsessions")
                .then()
                .statusCode(400)
                .body("__type", equalTo("BadRequestException"));
    }

    @Test @Order(35)
    void requiredMinimumPollIntervalAcceptsAwsUpperBoundary() {
        String token = startSessionWithInterval(86400);

        given()
                .queryParam("configuration_token", token)
                .when().get("/configuration")
                .then()
                .statusCode(200)
                .header("Next-Poll-Interval-In-Seconds", equalTo("86400"));
    }

    @Test @Order(36)
    void requiredMinimumPollIntervalRejectsValuesAboveAwsMaximum() {
        given()
                .contentType(ContentType.JSON)
                .body("{\"ApplicationIdentifier\": \"" + appId + "\", \"EnvironmentIdentifier\": \"" + envId + "\", \"ConfigurationProfileIdentifier\": \"" + profileId + "\", \"RequiredMinimumPollIntervalInSeconds\": 86401}")
                .when().post("/configurationsessions")
                .then()
                .statusCode(400)
                .body("__type", equalTo("BadRequestException"));
    }

    @Test @Order(37)
    void requiredMinimumPollIntervalRejectsFractionalValues() {
        given()
                .contentType(ContentType.JSON)
                .body("{\"ApplicationIdentifier\": \"" + appId + "\", \"EnvironmentIdentifier\": \"" + envId + "\", \"ConfigurationProfileIdentifier\": \"" + profileId + "\", \"RequiredMinimumPollIntervalInSeconds\": 60.5}")
                .when().post("/configurationsessions")
                .then()
                .statusCode(400)
                .body("__type", equalTo("BadRequestException"));
    }

    @Test @Order(38)
    void requiredMinimumPollIntervalRejectsOversizedValues() {
        given()
                .contentType(ContentType.JSON)
                .body("{\"ApplicationIdentifier\": \"" + appId + "\", \"EnvironmentIdentifier\": \"" + envId + "\", \"ConfigurationProfileIdentifier\": \"" + profileId + "\", \"RequiredMinimumPollIntervalInSeconds\": 4294967296}")
                .when().post("/configurationsessions")
                .then()
                .statusCode(400)
                .body("__type", equalTo("BadRequestException"));
    }

    private String startSessionWithInterval(int interval) {
        return given()
                .contentType(ContentType.JSON)
                .body("{\"ApplicationIdentifier\": \"" + appId + "\", \"EnvironmentIdentifier\": \"" + envId + "\", \"ConfigurationProfileIdentifier\": \"" + profileId + "\", \"RequiredMinimumPollIntervalInSeconds\": " + interval + "}")
                .when().post("/configurationsessions")
                .then()
                .statusCode(201)
                .extract().path("InitialConfigurationToken");
    }

    // ──────────────────────────── Hosted Configuration Version list ────────────────────────────

    @Test @Order(15)
    void listHostedConfigurationVersionsReturnsBothVersions() {
        given()
                .when().get("/applications/" + appId + "/configurationprofiles/" + profileId + "/hostedconfigurationversions")
                .then()
                .statusCode(200)
                .body("Items.size()", equalTo(2))
                .body("Items[0].VersionNumber", equalTo(1))
                .body("Items[0].ContentType", startsWith("application/json"))
                .body("Items[0].ApplicationId", equalTo(appId))
                .body("Items[0].ConfigurationProfileId", equalTo(profileId))
                .body("Items[1].VersionNumber", equalTo(2))
                .body("Items.Content", everyItem(nullValue()));
    }

    // ──────────────────────────── Builtin deployment strategies ────────────────────────────

    @Test @Order(16)
    void builtinStrategyAllAtOnceCanBeUsedWithoutCreating() {
        given()
                .contentType(ContentType.JSON)
                .body("{\"ConfigurationProfileId\": \"" + profileId + "\", \"ConfigurationVersion\": \"1\", \"DeploymentStrategyId\": \"AppConfig.AllAtOnce\"}")
                .when().post("/applications/" + appId + "/environments/" + envId + "/deployments")
                .then()
                .statusCode(201)
                .body("State", equalTo("BAKING"))
                .body("PercentageComplete", equalTo(100.0f))
                .body("DeploymentStrategyId", equalTo("AppConfig.AllAtOnce"));

        given()
                .when().get("/applications/" + appId + "/environments/" + envId)
                .then()
                .statusCode(200)
                .body("State", equalTo("Deploying"));
    }

    @Test @Order(39)
    void listDeploymentsReturnsDescendingFirstPage() {
        deploymentNextToken = given()
                .queryParam("max_results", 1)
                .when().get("/applications/" + appId + "/environments/" + envId + "/deployments")
                .then()
                .statusCode(200)
                .body("Items.size()", equalTo(1))
                .body("Items[0].DeploymentNumber", equalTo(3))
                .body("Items[0].ConfigurationProfileId", equalTo(profileId))
                .body("Items[0].ConfigurationVersion", equalTo("1"))
                .body("Items[0].State", equalTo("BAKING"))
                .body("Items[0].PercentageComplete", equalTo(100.0f))
                .body("Items[0].ConfigurationName", equalTo("test-profile"))
                // A summary's Type is the deployment type (USER or MANAGED), not the profile type:
                // AWS lists a deployment a user started as USER (measured on AWS).
                .body("Items[0].Type", equalTo("USER"))
                .extract().path("NextToken");
    }

    @Test @Order(40)
    void listDeploymentsReturnsSecondPageAndConsumesFinalToken() {
        secondDeploymentNextToken = given()
                .queryParam("max_results", 1)
                .queryParam("next_token", deploymentNextToken)
                .when().get("/applications/" + appId + "/environments/" + envId + "/deployments")
                .then()
                .statusCode(200)
                .body("Items.size()", equalTo(1))
                .body("Items[0].DeploymentNumber", equalTo(2))
                .body("NextToken", notNullValue())
                .extract().path("NextToken");

        given()
                .queryParam("max_results", 1)
                .queryParam("next_token", secondDeploymentNextToken)
                .when().get("/applications/" + appId + "/environments/" + envId + "/deployments")
                .then()
                .statusCode(200)
                .body("Items[0].DeploymentNumber", equalTo(1))
                .body("NextToken", nullValue());

        given()
                .queryParam("next_token", secondDeploymentNextToken)
                .when().get("/applications/" + appId + "/environments/" + envId + "/deployments")
                .then()
                .statusCode(400)
                .body("__type", equalTo("BadRequestException"));
    }

    @Test @Order(41)
    void listDeploymentsRejectsInvalidPagination() {
        given()
                .queryParam("max_results", 0)
                .when().get("/applications/" + appId + "/environments/" + envId + "/deployments")
                .then()
                .statusCode(400)
                .body("__type", equalTo("BadRequestException"));

        given()
                .queryParam("max_results", 51)
                .when().get("/applications/" + appId + "/environments/" + envId + "/deployments")
                .then()
                .statusCode(400)
                .body("__type", equalTo("BadRequestException"));

        given()
                .queryParam("max_results", "not-a-number")
                .when().get("/applications/" + appId + "/environments/" + envId + "/deployments")
                .then()
                .statusCode(400)
                .body("__type", equalTo("BadRequestException"));
    }

    @Test @Order(42)
    void listDeploymentsRejectsMissingResources() {
        given()
                .when().get("/applications/missing-app/environments/" + envId + "/deployments")
                .then()
                .statusCode(404)
                .body("__type", equalTo("ResourceNotFoundException"));

        given()
                .when().get("/applications/" + appId + "/environments/missing-env/deployments")
                .then()
                .statusCode(404)
                .body("__type", equalTo("ResourceNotFoundException"));
    }

    /** The environment above has three deployments by now; a new one of the same application starts at 1. */
    @Test @Order(42)
    void deploymentNumbersCountFromOneInEachEnvironment() {
        String otherEnvId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\": \"numbered-env\"}")
                .when().post("/applications/" + appId + "/environments")
                .then().statusCode(201)
                .extract().path("Id");
        String deployments = "/applications/" + appId + "/environments/" + otherEnvId + "/deployments";
        try {
            for (int number = 1; number <= 2; number++) {
                given()
                        .when().get(deployments + "/" + number)
                        .then().statusCode(404)
                        .body("__type", equalTo("ResourceNotFoundException"));
                given()
                        .contentType(ContentType.JSON)
                        .body("{\"ConfigurationProfileId\": \"" + profileId + "\", \"ConfigurationVersion\": \"1\", "
                                + "\"DeploymentStrategyId\": \"" + strategyId + "\"}")
                        .when().post(deployments)
                        .then().statusCode(201)
                        .body("DeploymentNumber", equalTo(number));
                given()
                        .when().get(deployments + "/" + number)
                        .then().statusCode(200)
                        .body("EnvironmentId", equalTo(otherEnvId));
            }
            given()
                    .when().get(deployments)
                    .then().statusCode(200)
                    .body("Items.DeploymentNumber", equalTo(List.of(2, 1)));
        } finally {
            given()
                    .when().delete("/applications/" + appId + "/environments/" + otherEnvId)
                    .then().statusCode(204);
        }
    }

    /** AWS names the deployment also when the application or the environment is what is missing. */
    @Test @Order(42)
    void aMissingDeploymentIsNamedWithItsApplicationAndEnvironment() {
        for (String[] ids : new String[][] {{appId, "zzzzzzz"}, {"zzzzzzz", envId}, {appId, envId}}) {
            String path = "/applications/" + ids[0] + "/environments/" + ids[1] + "/deployments/99";
            String message = "Deployment with Application Id " + ids[0] + ", Environment Id " + ids[1]
                    + ", and deploymentNumber 99 could not be found for account 000000000000.";
            given()
                    .when().get(path)
                    .then().statusCode(404)
                    .body("__type", equalTo("ResourceNotFoundException"))
                    .body("message", equalTo(message));
            given()
                    .when().delete(path)
                    .then().statusCode(404)
                    .body("__type", equalTo("ResourceNotFoundException"))
                    .body("message", equalTo(message));
        }
    }

    /** The application is named only where the request is about it, or is what a create or a deployment starts from. */
    @Test @Order(42)
    void aMissingResourceIsNamedAsAwsNamesIt() {
        String noApplication = "Application with Id zzzzzzz could not be found for account 000000000000.";
        for (String route : List.of("GET ", "PATCH ", "DELETE ", "GET /environments", "POST /environments",
                "GET /configurationprofiles", "POST /configurationprofiles",
                "POST /environments/" + envId + "/deployments",
                "POST /configurationprofiles/" + profileId + "/hostedconfigurationversions")) {
            assertNotFound(route, "zzzzzzz", noApplication);
        }
        for (String[] ids : new String[][] {{appId, "zzzzzzz"}, {"zzzzzzz", envId}}) {
            String environment = "Environment with Application Id " + ids[0] + " and Environment Id " + ids[1]
                    + " could not be found for account 000000000000.";
            String path = "/environments/" + ids[1];
            for (String route : List.of("GET " + path, "PATCH " + path, "DELETE " + path,
                    "GET " + path + "/deployments")) {
                assertNotFound(route, ids[0], environment);
            }
        }
        assertNotFound("POST /environments/zzzzzzz/deployments", appId, "Environment with Application Id " + appId
                + " and Environment Id zzzzzzz could not be found for account 000000000000.");
        for (String[] ids : new String[][] {{appId, "zzzzzzz"}, {"zzzzzzz", profileId}}) {
            String profile = "Configuration Profile with Application Id " + ids[0] + " and Configuration Profile Id "
                    + ids[1] + " could not be found for account 000000000000.";
            String path = "/configurationprofiles/" + ids[1];
            for (String route : List.of("GET " + path, "PATCH " + path, "DELETE " + path,
                    "POST " + path + "/validators?configuration_version=1",
                    "GET " + path + "/hostedconfigurationversions")) {
                assertNotFound(route, ids[0], profile);
            }
        }
        for (String[] ids : new String[][] {{appId, "zzzzzzz"}, {"zzzzzzz", profileId}, {appId, profileId}}) {
            for (String method : List.of("GET", "DELETE")) {
                assertNotFound(method + " /configurationprofiles/" + ids[1] + "/hostedconfigurationversions/99",
                        ids[0], "Hosted Configuration Version with Application Id " + ids[0]
                                + ", Configuration Profile Id " + ids[1]
                                + ", and Version 99 could not be found for account 000000000000");
            }
        }
    }

    @Test @Order(42)
    void aMissingDeploymentStrategyIsNamedAsAwsNamesIt() {
        for (String route : List.of("GET /deploymentstrategies/", "PATCH /deploymentstrategies/",
                "DELETE /deployementstrategies/")) {
            String[] methodAndPath = route.split(" ");
            RequestSpecification request = given();
            if ("PATCH".equals(methodAndPath[0])) {
                request.contentType(ContentType.JSON).body("{}");
            }
            request.when().request(methodAndPath[0], methodAndPath[1] + "zzzzzzz")
                    .then().statusCode(404)
                    .body("__type", equalTo("ResourceNotFoundException"))
                    .body("message", equalTo("DeploymentStrategy with Id zzzzzzz could not be found."));
        }
    }

    @Test @Order(42)
    void aDeploymentOfAMissingProfileOrVersionNamesIt() {
        String deployments = "/applications/" + appId + "/environments/" + envId + "/deployments";
        String profileName = given()
                .when().get("/applications/" + appId + "/configurationprofiles/" + profileId)
                .then().statusCode(200)
                .extract().path("Name");
        Map<String, String> missing = Map.of(
                "zzzzzzz 1", "Configuration Profile with Application Id " + appId
                        + " and Configuration Profile Id zzzzzzz could not be found for account 000000000000.",
                profileId + " 77", "Could not find configuration " + profileName + " with version number 77",
                profileId + " autumn", "Could not find configuration " + profileName + " with version label autumn");
        missing.forEach((selected, message) -> {
            String[] profileAndVersion = selected.split(" ");
            given()
                    .contentType(ContentType.JSON)
                    .body(Map.of("ConfigurationProfileId", profileAndVersion[0],
                            "ConfigurationVersion", profileAndVersion[1], "DeploymentStrategyId", strategyId))
                    .when().post(deployments)
                    .then().statusCode(404)
                    .body("__type", equalTo("ResourceNotFoundException"))
                    .body("message", equalTo(message));
        });
    }

    /** {@code route} is a method and what follows the application's path. */
    private static void assertNotFound(String route, String application, String message) {
        String[] methodAndPath = route.split(" ", 2);
        RequestSpecification request = given();
        if ("POST".equals(methodAndPath[0]) || "PATCH".equals(methodAndPath[0])) {
            request.contentType(ContentType.JSON).body(Map.of("Name", "missing", "LocationUri", "hosted",
                    "ConfigurationProfileId", profileId, "ConfigurationVersion", "1",
                    "DeploymentStrategyId", strategyId));
        }
        request.when().request(methodAndPath[0], "/applications/" + application + methodAndPath[1])
                .then().statusCode(404)
                .body("__type", equalTo("ResourceNotFoundException"))
                .body("message", equalTo(message));
    }

    /** AWS answers an identifier past its maximum before it looks anything up; one at its maximum is not found. */
    @Test @Order(42)
    void anIdentifierPastItsMaximumLengthIsRefused() {
        String application = "/applications/{app}";
        String environment = application + "/environments/{env}";
        String profile = application + "/configurationprofiles/{profile}";
        for (String route : List.of("GET " + application, "PATCH " + application, "DELETE " + application,
                "GET " + application + "/environments", "POST " + application + "/environments",
                "GET " + environment, "PATCH " + environment, "DELETE " + environment,
                "GET " + environment + "/deployments", "POST " + environment + "/deployments",
                "GET " + environment + "/deployments/1", "DELETE " + environment + "/deployments/1",
                "GET " + application + "/configurationprofiles", "POST " + application + "/configurationprofiles",
                "GET " + profile, "PATCH " + profile, "DELETE " + profile,
                "POST " + profile + "/validators?configuration_version=1",
                "GET " + profile + "/hostedconfigurationversions", "POST " + profile + "/hostedconfigurationversions",
                "GET " + profile + "/hostedconfigurationversions/1",
                "DELETE " + profile + "/hostedconfigurationversions/1")) {
            String longApplication = tooLong("applicationId", 64);
            requestWithIds(route, 65, 7, 7).statusCode(400)
                    .body("__type", equalTo("BadRequestException"))
                    .body("message", equalTo("1 validation error detected: " + longApplication));
            requestWithIds(route, 64, 64, 128).statusCode(404)
                    .body("__type", equalTo("ResourceNotFoundException"));
            if (route.contains("{env}") || route.contains("{profile}")) {
                String longMember = route.contains("{env}")
                        ? tooLong("environmentId", 64) : tooLong("configurationProfileId", 128);
                requestWithIds(route, 7, 65, 129).statusCode(400)
                        .body("message", equalTo("1 validation error detected: " + longMember));
                requestWithIds(route, 65, 65, 129).statusCode(400)
                        .body("message", equalTo("2 validation errors detected: " + longMember + "; "
                                + longApplication));
            }
        }
    }

    private static String tooLong(String member, int max) {
        return "Value '" + "z".repeat(max + 1) + "' at '" + member
                + "' failed to satisfy constraint: Member must have length less than or equal to " + max;
    }

    private static ValidatableResponse requestWithIds(String route, int application, int environment, int profile) {
        String[] methodAndPath = route.split(" ");
        String path = methodAndPath[1].replace("{app}", "z".repeat(application))
                .replace("{env}", "z".repeat(environment)).replace("{profile}", "z".repeat(profile));
        RequestSpecification request = given();
        if ("POST".equals(methodAndPath[0]) || "PATCH".equals(methodAndPath[0])) {
            request.contentType(ContentType.JSON).body("{\"Name\": \"long-ids\", \"LocationUri\": \"hosted\", "
                    + "\"ConfigurationProfileId\": \"abcd123\", \"ConfigurationVersion\": \"1\", "
                    + "\"DeploymentStrategyId\": \"AppConfig.AllAtOnce\"}");
        }
        return request.when().request(methodAndPath[0], path).then();
    }

    // ──────────────────────────── Application tagging ────────────────────────────

    @Test @Order(17)
    void listTagsOnNewApplicationIsEmpty() {
        String arn = "arn:aws:appconfig:us-east-1:000000000000:application/" + appId;
        given().urlEncodingEnabled(false)
                .when().get(tagsPath(arn))
                .then()
                .statusCode(200)
                .body("Tags", anEmptyMap());
    }

    @Test @Order(18)
    void tagApplication() {
        String arn = "arn:aws:appconfig:us-east-1:000000000000:application/" + appId;
        given().urlEncodingEnabled(false)
                .contentType(ContentType.JSON)
                .body("{\"Tags\": {\"env\": \"local\", \"team\": \"platform\"}}")
                .when().post(tagsPath(arn))
                .then()
                .statusCode(204);
    }

    @Test @Order(19)
    void listTagsAfterTagging() {
        String arn = "arn:aws:appconfig:us-east-1:000000000000:application/" + appId;
        given().urlEncodingEnabled(false)
                .when().get(tagsPath(arn))
                .then()
                .statusCode(200)
                .body("Tags.env", equalTo("local"))
                .body("Tags.team", equalTo("platform"));
    }

    @Test @Order(20)
    void untagApplication() {
        String arn = "arn:aws:appconfig:us-east-1:000000000000:application/" + appId;
        given().urlEncodingEnabled(false)
                .when().delete(tagsPath(arn) + "?tagKeys=env")
                .then()
                .statusCode(204);
    }

    @Test @Order(21)
    void listTagsAfterUntagging() {
        String arn = "arn:aws:appconfig:us-east-1:000000000000:application/" + appId;
        given().urlEncodingEnabled(false)
                .when().get(tagsPath(arn))
                .then()
                .statusCode(200)
                .body("Tags", not(hasKey("env")))
                .body("Tags.team", equalTo("platform"));
    }

    // ──────────────────────────── Tags on newly created child resources ────────────────────────────

    @Test @Order(22)
    void listTagsForEnvironmentArnReturnsEmpty() {
        String arn = "arn:aws:appconfig:us-east-1:000000000000:application/" + appId + "/environment/" + envId;
        given().urlEncodingEnabled(false)
                .when().get(tagsPath(arn))
                .then()
                .statusCode(200)
                .body("Tags", anEmptyMap());
    }

    @Test @Order(23)
    void listTagsForDeploymentArnReturnsEmpty() {
        String arn = "arn:aws:appconfig:us-east-1:000000000000:application/" + appId + "/environment/" + envId + "/deployment/1";
        given().urlEncodingEnabled(false)
                .when().get(tagsPath(arn))
                .then()
                .statusCode(200)
                .body("Tags", anEmptyMap());
    }

    // ──────────── Tags on top-level resource ARNs ────────────
    // These top-level resource ARNs have no application component.

    @Test @Order(24)
    void listTagsForDeploymentStrategyArnIsAcceptedNotRejected() {
        String arn = "arn:aws:appconfig:us-east-1:000000000000:deploymentstrategy/" + strategyId;
        given().urlEncodingEnabled(false)
                .when().get(tagsPath(arn))
                .then()
                .statusCode(200)
                .body("Tags", anEmptyMap());
    }

    @Test @Order(25)
    void tagDeploymentStrategyArnIsAcceptedNotRejected() {
        String arn = "arn:aws:appconfig:us-east-1:000000000000:deploymentstrategy/" + strategyId;
        given().urlEncodingEnabled(false)
                .contentType(ContentType.JSON)
                .body("{\"Tags\": {\"env\": \"local\"}}")
                .when().post(tagsPath(arn))
                .then()
                .statusCode(204);
    }

    @Test @Order(26)
    void listTagsForExtensionAndExtensionAssociationArnsIsAcceptedNotRejected() {
        String extensionArn = "arn:aws:appconfig:us-east-1:000000000000:extension/some-extension-id";
        String associationArn = "arn:aws:appconfig:us-east-1:000000000000:extensionassociation/some-association-id";
        given().urlEncodingEnabled(false)
                .when().get(tagsPath(extensionArn))
                .then()
                .statusCode(200)
                .body("Tags", anEmptyMap());
        given().urlEncodingEnabled(false)
                .when().get(tagsPath(associationArn))
                .then()
                .statusCode(200)
                .body("Tags", anEmptyMap());
    }

    @Test @Order(27)
    void emptyConfigurationReturnsEmptyPayload() {
        emptyAppId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\": \"empty-app\"}")
                .when().post("/applications")
                .then()
                .statusCode(201)
                .extract().path("Id");

        emptyEnvId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\": \"empty-env\"}")
                .when().post("/applications/" + emptyAppId + "/environments")
                .then()
                .statusCode(201)
                .extract().path("Id");

        emptyProfileId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\": \"empty-profile\", \"LocationUri\": \"hosted\", \"Type\": \"AWS.Freeform\"}")
                .when().post("/applications/" + emptyAppId + "/configurationprofiles")
                .then()
                .statusCode(201)
                .extract().path("Id");

        String emptyToken = given()
                .contentType(ContentType.JSON)
                .body("{\"ApplicationIdentifier\": \"" + emptyAppId + "\", \"EnvironmentIdentifier\": \"" + emptyEnvId + "\", \"ConfigurationProfileIdentifier\": \"" + emptyProfileId + "\"}")
                .when().post("/configurationsessions")
                .then()
                .statusCode(201)
                .extract().path("InitialConfigurationToken");

        given()
                .queryParam("configuration_token", emptyToken)
                .when().get("/configuration")
                .then()
                .statusCode(200)
                .header("Content-Type", equalTo("application/octet-stream"))
                // HTTP transport returns "" for empty Version-Label.
                // SDK deserializes this as null (see AppConfigTest).
                .header("Version-Label", equalTo(""))
                .body(equalTo(""));
    }

    // ──────────────────────────── Delete/list operations that previously 404'd ────────────────────────────
    // DeleteConfigurationProfile, DeleteHostedConfigurationVersion, ListDeploymentStrategies, and
    // DeleteDeploymentStrategy had no route at all, so requests fell through to S3's generic
    // path-style catch-all (GET/DELETE /{bucket}[/{key}]) and returned a misleading NoSuchBucket
    // 404 instead of a real AppConfig response.

    @Test @Order(28)
    void deleteConfigurationProfileRemovesIt() {
        String throwawayProfileId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\": \"throwaway-profile\", \"LocationUri\": \"hosted\", \"Type\": \"AWS.Freeform\"}")
                .when().post("/applications/" + appId + "/configurationprofiles")
                .then()
                .statusCode(201)
                .extract().path("Id");

        given()
                .when().delete("/applications/" + appId + "/configurationprofiles/" + throwawayProfileId)
                .then()
                .statusCode(204);

        given()
                .when().get("/applications/" + appId + "/configurationprofiles/" + throwawayProfileId)
                .then()
                .statusCode(404);
    }

    @Test @Order(29)
    void deleteHostedConfigurationVersionRemovesIt() {
        String versionNumberHeader = given()
                .header("Content-Type", "application/json")
                .body("{\"throwaway\": true}".getBytes())
                .when().post("/applications/" + appId + "/configurationprofiles/" + profileId + "/hostedconfigurationversions")
                .then()
                .statusCode(201)
                .extract().header("Version-Number");
        int versionNumber = Integer.parseInt(versionNumberHeader);

        given()
                .when().delete("/applications/" + appId + "/configurationprofiles/" + profileId
                        + "/hostedconfigurationversions/" + versionNumber)
                .then()
                .statusCode(204);

        given()
                .when().get("/applications/" + appId + "/configurationprofiles/" + profileId
                        + "/hostedconfigurationversions/" + versionNumber)
                .then()
                .statusCode(404);
    }

    @Test @Order(30)
    void listDeploymentStrategiesIncludesBuiltinsAndCustom() {
        given()
                .when().get("/deploymentstrategies")
                .then()
                .statusCode(200)
                .body("Items.Id", hasItems("AppConfig.AllAtOnce", "AppConfig.Linear50PercentEvery30Seconds",
                        "AppConfig.Canary10Percent20Minutes", strategyId));
    }

    @Test @Order(31)
    void deleteDeploymentStrategyRemovesIt() {
        String throwawayStrategyId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\": \"throwaway-strategy\", \"DeploymentDurationInMinutes\": 0, \"GrowthFactor\": 100, \"FinalBakeTimeInMinutes\": 0}")
                .when().post("/deploymentstrategies")
                .then()
                .statusCode(201)
                .extract().path("Id");

        // AWS's own API model spells DeleteDeploymentStrategy's path "deployementstrategies"
        // (extra "e") - every other deployment-strategy operation correctly uses
        // "deploymentstrategies". Confirmed against the real API reference and reproduced
        // against the real AWS SDK for Java v2 (see AppConfigController#deleteDeploymentStrategy).
        given()
                .when().delete("/deployementstrategies/" + throwawayStrategyId)
                .then()
                .statusCode(204);

        given()
                .when().get("/deploymentstrategies/" + throwawayStrategyId)
                .then()
                .statusCode(404);

        // AWS refuses the second delete.
        given()
                .when().delete("/deployementstrategies/" + throwawayStrategyId)
                .then()
                .statusCode(404)
                .body("__type", equalTo("ResourceNotFoundException"))
                .body("message", equalTo("DeploymentStrategy with Id " + throwawayStrategyId
                        + " could not be found."));
    }

    @Test @Order(32)
    void deleteConfigurationProfileUnderWrongApplicationIsRejectedNotDeleted() {
        // emptyProfileId belongs to emptyAppId (created in @Order(25)), not appId - a caller
        // guessing/reusing a profileId under the wrong application must not be able to delete it.
        given()
                .when().delete("/applications/" + appId + "/configurationprofiles/" + emptyProfileId)
                .then()
                .statusCode(404);

        given()
                .when().get("/applications/" + emptyAppId + "/configurationprofiles/" + emptyProfileId)
                .then()
                .statusCode(200);
    }

    @Test @Order(33)
    void deleteDeploymentStrategyOnPredefinedStrategyIsRejected() {
        given()
                .when().delete("/deployementstrategies/AppConfig.AllAtOnce")
                .then()
                .statusCode(400);

        given()
                .when().get("/deploymentstrategies/AppConfig.AllAtOnce")
                .then()
                .statusCode(200);
    }

    @Test @Order(43)
    void getLatestConfigurationReturnsFeatureFlagsRetrievalFormat() {
        String featureFlagsAppId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\":\"feature-flags-app\"}")
                .when().post("/applications")
                .then().statusCode(201)
                .extract().path("Id");

        String featureFlagsEnvId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\":\"test\"}")
                .when().post("/applications/" + featureFlagsAppId + "/environments")
                .then().statusCode(201)
                .extract().path("Id");

        String featureFlagsProfileId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\":\"flags\",\"LocationUri\":\"hosted\","
                        + "\"Type\":\"AWS.AppConfig.FeatureFlags\"}")
                .when().post("/applications/" + featureFlagsAppId + "/configurationprofiles")
                .then().statusCode(201)
                .extract().path("Id");

        String content = "{\"flags\":{\"enabled\":{\"name\":\"enabled\"},"
                + "\"disabled\":{\"name\":\"disabled\"}},\"values\":{"
                + "\"enabled\":{\"enabled\":true,\"number\":0,\"beta\":false,"
                + "\"_createdAt\":\"created\",\"_updatedAt\":\"updated\"},"
                + "\"disabled\":{\"enabled\":false,\"secret\":\"must-not-leak\"}},"
                + "\"version\":\"1\"}";

        given()
                .header("Content-Type", "application/json")
                .body(content.getBytes(StandardCharsets.UTF_8))
                .when().post("/applications/" + featureFlagsAppId + "/configurationprofiles/"
                        + featureFlagsProfileId + "/hostedconfigurationversions")
                .then().statusCode(201).header("Version-Number", equalTo("1"));

        given()
                .when().get("/applications/" + featureFlagsAppId + "/configurationprofiles/"
                        + featureFlagsProfileId + "/hostedconfigurationversions/1")
                .then().statusCode(200)
                .body("flags.enabled.name", equalTo("enabled"))
                .body("values.enabled.enabled", equalTo(true))
                .body("version", equalTo("1"));

        given()
                .contentType(ContentType.JSON)
                .body("{\"ConfigurationProfileId\":\"" + featureFlagsProfileId + "\","
                        + "\"ConfigurationVersion\":\"1\","
                        + "\"DeploymentStrategyId\":\"AppConfig.AllAtOnce\"}")
                .when().post("/applications/" + featureFlagsAppId + "/environments/"
                        + featureFlagsEnvId + "/deployments")
                .then().statusCode(201);

        String featureFlagsToken = given()
                .contentType(ContentType.JSON)
                .body("{\"ApplicationIdentifier\":\"" + featureFlagsAppId + "\","
                        + "\"EnvironmentIdentifier\":\"" + featureFlagsEnvId + "\","
                        + "\"ConfigurationProfileIdentifier\":\"" + featureFlagsProfileId + "\"}")
                .when().post("/configurationsessions")
                .then().statusCode(201)
                .extract().path("InitialConfigurationToken");

        given()
                .queryParam("configuration_token", featureFlagsToken)
                .when().get("/configuration")
                .then().statusCode(200)
                .header("Content-Type", startsWith("application/json"))
                .header("Version-Label", nullValue())
                .header("Next-Poll-Configuration-Token", notNullValue())
                .body("flags", nullValue())
                .body("values", nullValue())
                .body("version", nullValue())
                .body("enabled.enabled", equalTo(true))
                .body("enabled.number", equalTo(0))
                .body("enabled.beta", equalTo(false))
                .body("enabled._createdAt", nullValue())
                .body("enabled._updatedAt", nullValue())
                .body("disabled.enabled", equalTo(false))
                .body("disabled.secret", nullValue());
    }

    @Test @Order(44)
    void startConfigurationSessionAcceptsResourceNames() {
        String token = given()
                .contentType(ContentType.JSON)
                .body("{\"ApplicationIdentifier\": \"test-app\", \"EnvironmentIdentifier\": \"test-env\", "
                        + "\"ConfigurationProfileIdentifier\": \"test-profile\"}")
                .when().post("/configurationsessions")
                .then()
                .statusCode(201)
                .extract().path("InitialConfigurationToken");

        given()
                .queryParam("configuration_token", token)
                .when().get("/configuration")
                .then()
                .statusCode(200)
                .body("foo", notNullValue());
    }

    @Test @Order(45)
    void startConfigurationSessionRejectsUnknownEnvironmentName() {
        given()
                .contentType(ContentType.JSON)
                .body("{\"ApplicationIdentifier\": \"test-app\", \"EnvironmentIdentifier\": \"no-such-env\", "
                        + "\"ConfigurationProfileIdentifier\": \"test-profile\"}")
                .when().post("/configurationsessions")
                .then()
                .statusCode(404)
                .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test @Order(46)
    void startConfigurationSessionPrefersIdOverAnotherResourcesName() {
        // A second environment and profile named after the first ones' IDs: the ID must still select the original.
        String decoyEnvironmentId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\": \"" + envId + "\"}")
                .when().post("/applications/" + appId + "/environments")
                .then().statusCode(201)
                .extract().path("Id");
        String decoyProfileId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\": \"" + profileId + "\", \"LocationUri\": \"hosted\", \"Type\": \"AWS.Freeform\"}")
                .when().post("/applications/" + appId + "/configurationprofiles")
                .then().statusCode(201)
                .extract().path("Id");

        String token = given()
                .contentType(ContentType.JSON)
                .body("{\"ApplicationIdentifier\": \"" + appId + "\", \"EnvironmentIdentifier\": \"" + envId
                        + "\", \"ConfigurationProfileIdentifier\": \"" + profileId + "\"}")
                .when().post("/configurationsessions")
                .then().statusCode(201)
                .extract().path("InitialConfigurationToken");

        given()
                .queryParam("configuration_token", token)
                .when().get("/configuration")
                .then()
                .statusCode(200)
                .body("foo", notNullValue());

        given()
                .when().delete("/applications/" + appId + "/environments/" + decoyEnvironmentId)
                .then().statusCode(204);
        given()
                .when().delete("/applications/" + appId + "/configurationprofiles/" + decoyProfileId)
                .then().statusCode(204);
    }

    @Test @Order(47)
    void startConfigurationSessionSkipsResourcesWithoutAName() {
        given()
                .contentType(ContentType.JSON)
                .body("{}")
                .when().post("/applications/" + appId + "/environments")
                .then().statusCode(201);
        given()
                .contentType(ContentType.JSON)
                .body("{\"LocationUri\": \"hosted\", \"Type\": \"AWS.Freeform\"}")
                .when().post("/applications/" + appId + "/configurationprofiles")
                .then().statusCode(201);
        given()
                .contentType(ContentType.JSON)
                .body("{}")
                .when().post("/applications")
                .then().statusCode(201);

        given()
                .contentType(ContentType.JSON)
                .body("{\"ApplicationIdentifier\": \"test-app\", \"EnvironmentIdentifier\": \"test-env\", "
                        + "\"ConfigurationProfileIdentifier\": \"test-profile\"}")
                .when().post("/configurationsessions")
                .then().statusCode(201);
        given()
                .contentType(ContentType.JSON)
                .body("{\"ApplicationIdentifier\": \"test-app\", \"EnvironmentIdentifier\": \"no-such-env\", "
                        + "\"ConfigurationProfileIdentifier\": \"test-profile\"}")
                .when().post("/configurationsessions")
                .then().statusCode(404)
                .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test @Order(48)
    void startConfigurationSessionWithoutAnIdentifierIsABadRequest() {
        for (String missing : new String[] {"ApplicationIdentifier", "EnvironmentIdentifier", "ConfigurationProfileIdentifier"}) {
            String body = "{\"ApplicationIdentifier\": \"test-app\", \"EnvironmentIdentifier\": \"test-env\", "
                    + "\"ConfigurationProfileIdentifier\": \"test-profile\"}";
            body = body.replaceFirst("\"" + missing + "\": \"[^\"]*\"(, )?", "").replaceFirst(", }$", "}");
            given()
                    .contentType(ContentType.JSON)
                    .body(body)
                    .when().post("/configurationsessions")
                    .then()
                    .statusCode(400)
                    .body("__type", equalTo("BadRequestException"));
        }
    }

    @Test @Order(49)
    void getLatestConfigurationReturnsVariantFlagsAsIonToACallerThatAcceptsIt() {
        String variantAppId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\":\"variant-flags-app\"}")
                .when().post("/applications")
                .then().statusCode(201)
                .extract().path("Id");

        String variantEnvId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\":\"test\"}")
                .when().post("/applications/" + variantAppId + "/environments")
                .then().statusCode(201)
                .extract().path("Id");

        String variantProfileId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\":\"flags\",\"LocationUri\":\"hosted\","
                        + "\"Type\":\"AWS.AppConfig.FeatureFlags\"}")
                .when().post("/applications/" + variantAppId + "/configurationprofiles")
                .then().statusCode(201)
                .extract().path("Id");

        String content = "{\"flags\":{},\"version\":\"1\",\"values\":{\"promo\":{\"_variants\":["
                + "{\"attributeValues\":{\"storeId\":\"uk\"},\"enabled\":true,\"name\":\"uk\","
                + "\"rule\":\"(eq $storeId \\\"uk\\\")\"},"
                + "{\"enabled\":false,\"name\":\"default\"}]},"
                + "\"banner\":{\"enabled\":true,\"colour\":\"red\"}}}";

        given()
                .header("Content-Type", "application/json")
                .body(content.getBytes(StandardCharsets.UTF_8))
                .when().post("/applications/" + variantAppId + "/configurationprofiles/"
                        + variantProfileId + "/hostedconfigurationversions")
                .then().statusCode(201).header("Version-Number", equalTo("1"));

        given()
                .contentType(ContentType.JSON)
                .body("{\"ConfigurationProfileId\":\"" + variantProfileId + "\","
                        + "\"ConfigurationVersion\":\"1\","
                        + "\"DeploymentStrategyId\":\"AppConfig.AllAtOnce\"}")
                .when().post("/applications/" + variantAppId + "/environments/" + variantEnvId + "/deployments")
                .then().statusCode(201);

        String sessionBody = "{\"ApplicationIdentifier\":\"" + variantAppId + "\","
                + "\"EnvironmentIdentifier\":\"" + variantEnvId + "\","
                + "\"ConfigurationProfileIdentifier\":\"" + variantProfileId + "\"}";

        String agentToken = given()
                .contentType(ContentType.JSON).body(sessionBody)
                .when().post("/configurationsessions")
                .then().statusCode(201)
                .extract().path("InitialConfigurationToken");

        byte[] ion = given()
                .header("Accept", "application/ion;type=AWS.AppConfig.FeatureFlags;q=1.0,*/*;q=0.1")
                .queryParam("configuration_token", agentToken)
                .when().get("/configuration")
                .then().statusCode(200)
                .header("Content-Type", startsWith("application/ion"))
                .header("Content-Type", containsString("type=AWS.AppConfig.FeatureFlags"))
                .header("Version-Label", nullValue())
                .extract().asByteArray();
        assertEquals(IonTestSupport.parse("promo::[uk::[(eq $storeId \"uk\"), "
                        + "'''{\"_variant\":\"uk\",\"enabled\":true,\"storeId\":\"uk\"}'''],"
                        + "'''{\"_variant\":\"default\",\"enabled\":false}'''] "
                        + "banner::'''{\"enabled\":true,\"colour\":\"red\"}'''"),
                IonTestSupport.decode(ion));

        // Without Accept for Ion, the stored document, as before.
        String plainToken = given()
                .contentType(ContentType.JSON).body(sessionBody)
                .when().post("/configurationsessions")
                .then().statusCode(201)
                .extract().path("InitialConfigurationToken");

        given()
                .queryParam("configuration_token", plainToken)
                .when().get("/configuration")
                .then().statusCode(200)
                .header("Content-Type", startsWith("application/json"))
                .body("values.promo._variants[0].name", equalTo("uk"));
    }

    @Test @Order(50)
    void aFreeformProfileKeepsItsOwnContentTypeWhateverTheCallerAccepts() {
        String appId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\":\"binary-app\"}")
                .when().post("/applications")
                .then().statusCode(201)
                .extract().path("Id");

        String envId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\":\"test\"}")
                .when().post("/applications/" + appId + "/environments")
                .then().statusCode(201)
                .extract().path("Id");

        String profileId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\":\"blob\",\"LocationUri\":\"hosted\",\"Type\":\"AWS.Freeform\"}")
                .when().post("/applications/" + appId + "/configurationprofiles")
                .then().statusCode(201)
                .extract().path("Id");

        byte[] stored = {(byte) 0xE0, 0x01, 0x00, (byte) 0xEA};
        given()
                .header("Content-Type", "application/octet-stream")
                .body(stored)
                .when().post("/applications/" + appId + "/configurationprofiles/" + profileId
                        + "/hostedconfigurationversions")
                .then().statusCode(201);

        given()
                .contentType(ContentType.JSON)
                .body("{\"ConfigurationProfileId\":\"" + profileId + "\",\"ConfigurationVersion\":\"1\","
                        + "\"DeploymentStrategyId\":\"AppConfig.AllAtOnce\"}")
                .when().post("/applications/" + appId + "/environments/" + envId + "/deployments")
                .then().statusCode(201);

        String token = given()
                .contentType(ContentType.JSON)
                .body("{\"ApplicationIdentifier\":\"" + appId + "\",\"EnvironmentIdentifier\":\"" + envId + "\","
                        + "\"ConfigurationProfileIdentifier\":\"" + profileId + "\"}")
                .when().post("/configurationsessions")
                .then().statusCode(201)
                .extract().path("InitialConfigurationToken");

        byte[] body = given()
                .header("Accept", "application/ion;type=AWS.AppConfig.FeatureFlags;q=1.0,*/*;q=0.1")
                .queryParam("configuration_token", token)
                .when().get("/configuration")
                .then().statusCode(200)
                .header("Content-Type", startsWith("application/octet-stream"))
                .extract().asByteArray();
        assertArrayEquals(stored, body);
    }

    @Test @Order(51)
    void deleteEnvironmentRemovesIt() {
        String token = given()
                .contentType(ContentType.JSON)
                .body("{\"ApplicationIdentifier\":\"" + appId + "\",\"EnvironmentIdentifier\":\""
                        + envId + "\",\"ConfigurationProfileIdentifier\":\"" + profileId + "\"}")
                .when().post("/configurationsessions")
                .then().statusCode(201)
                .extract().path("InitialConfigurationToken");

        given()
                .when().delete("/applications/test-app/environments/test-env")
                .then().statusCode(204);

        given()
                .when().get("/applications/" + appId + "/environments/" + envId)
                .then().statusCode(404);

        given()
                .when().get("/applications/" + appId + "/environments/" + envId + "/deployments/1")
                .then().statusCode(404);

        given()
                .queryParam("configuration_token", token)
                .when().get("/configuration")
                .then().statusCode(404);
    }

    @Test @Order(52)
    void getLatestConfigurationServesIonForAQuotedFeatureFlagsType() {
        getLatestVariantFlagsAccepting("application/ion; type=\"AWS.AppConfig.FeatureFlags\", */*;q=0.1")
                .header("Content-Type", startsWith("application/ion"))
                .header("Content-Type", containsString("type=AWS.AppConfig.FeatureFlags"));
    }

    @Test @Order(53)
    void getLatestConfigurationServesIonForAnUnquotedFeatureFlagsType() {
        getLatestVariantFlagsAccepting("application/ion; type=AWS.AppConfig.FeatureFlags, */*;q=0.1")
                .header("Content-Type", startsWith("application/ion"))
                .header("Content-Type", containsString("type=AWS.AppConfig.FeatureFlags"));
    }

    @Test @Order(54)
    void getLatestConfigurationServesIonForAQuotedFeatureFlagsTypeWithAQuotedPair() {
        getLatestVariantFlagsAccepting("application/ion; type=\"AWS.AppConfig.Feature\\Flags\", */*;q=0.1")
                .header("Content-Type", startsWith("application/ion"))
                .header("Content-Type", containsString("type=AWS.AppConfig.FeatureFlags"));
    }

    @Test @Order(55)
    void getLatestConfigurationServesStoredJsonForAQuotedOtherType() {
        getLatestVariantFlagsAccepting("application/ion; type=\"AWS.AppConfig.Other\", */*;q=0.1")
                .header("Content-Type", startsWith("application/json"))
                .body("values.promo._variants[0].name", equalTo("uk"));
    }

    @Test @Order(56)
    void updateApplicationPreservesOmittedFields() {
        String applicationId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\":\"update-app\",\"Description\":\"original\"}")
                .when().post("/applications")
                .then().statusCode(201)
                .extract().path("Id");

        given()
                .contentType(ContentType.JSON)
                .body("{\"Name\":\"updated-app\"}")
                .when().patch("/applications/" + applicationId)
                .then().statusCode(200)
                .body("Id", equalTo(applicationId))
                .body("Name", equalTo("updated-app"))
                .body("Description", equalTo("original"));

        given()
                .contentType(ContentType.JSON)
                .body("{\"Description\":\"updated\"}")
                .when().patch("/applications/updated-app")
                .then().statusCode(200)
                .body("Id", equalTo(applicationId))
                .body("Name", equalTo("updated-app"))
                .body("Description", equalTo("updated"));

        given()
                .when().delete("/applications/" + applicationId)
                .then().statusCode(204);
    }

    @Test @Order(57)
    void updateApplicationRejectsNonStringFieldsWithoutChangingTheApplication() {
        String applicationId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\":\"validation-app\",\"Description\":\"original\"}")
                .when().post("/applications")
                .then().statusCode(201)
                .extract().path("Id");

        given()
                .contentType(ContentType.JSON)
                .body("{\"Name\":123}")
                .when().patch("/applications/" + applicationId)
                .then().statusCode(400)
                .body("__type", equalTo("BadRequestException"));

        given()
                .contentType(ContentType.JSON)
                .body("{\"Name\":\"should-not-stick\",\"Description\":false}")
                .when().patch("/applications/" + applicationId)
                .then().statusCode(400)
                .body("__type", equalTo("BadRequestException"));

        given()
                .when().get("/applications/" + applicationId)
                .then().statusCode(200)
                .body("Name", equalTo("validation-app"))
                .body("Description", equalTo("original"));

        given()
                .when().delete("/applications/" + applicationId)
                .then().statusCode(204);
    }

    /** Polls a new session on a feature flag profile with variants, deployed on first use. */
    private static ValidatableResponse getLatestVariantFlagsAccepting(String accept) {
        if (variantFlagsSessionBody == null) {
            variantFlagsSessionBody = deployVariantFlags();
        }
        String token = given()
                .contentType(ContentType.JSON).body(variantFlagsSessionBody)
                .when().post("/configurationsessions")
                .then().statusCode(201)
                .extract().path("InitialConfigurationToken");

        return given()
                .header("Accept", accept)
                .queryParam("configuration_token", token)
                .when().get("/configuration")
                .then().statusCode(200)
                .header("Version-Label", nullValue());
    }

    /** Deploys a feature flag profile whose one flag has variants; returns the StartConfigurationSession body. */
    private static String deployVariantFlags() {
        String app = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\":\"quoted-ion-type-app\"}")
                .when().post("/applications")
                .then().statusCode(201)
                .extract().path("Id");
        String env = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\":\"test\"}")
                .when().post("/applications/" + app + "/environments")
                .then().statusCode(201)
                .extract().path("Id");
        String profile = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\":\"flags\",\"LocationUri\":\"hosted\",\"Type\":\"AWS.AppConfig.FeatureFlags\"}")
                .when().post("/applications/" + app + "/configurationprofiles")
                .then().statusCode(201)
                .extract().path("Id");

        String content = "{\"flags\":{},\"version\":\"1\",\"values\":{\"promo\":{\"_variants\":["
                + "{\"attributeValues\":{\"storeId\":\"uk\"},\"enabled\":true,\"name\":\"uk\","
                + "\"rule\":\"(eq $storeId \\\"uk\\\")\"},"
                + "{\"enabled\":false,\"name\":\"default\"}]}}}";
        given()
                .header("Content-Type", "application/json")
                .body(content.getBytes(StandardCharsets.UTF_8))
                .when().post("/applications/" + app + "/configurationprofiles/" + profile
                        + "/hostedconfigurationversions")
                .then().statusCode(201);
        given()
                .contentType(ContentType.JSON)
                .body("{\"ConfigurationProfileId\":\"" + profile + "\",\"ConfigurationVersion\":\"1\","
                        + "\"DeploymentStrategyId\":\"AppConfig.AllAtOnce\"}")
                .when().post("/applications/" + app + "/environments/" + env + "/deployments")
                .then().statusCode(201);

        return "{\"ApplicationIdentifier\":\"" + app + "\",\"EnvironmentIdentifier\":\"" + env + "\","
                + "\"ConfigurationProfileIdentifier\":\"" + profile + "\"}";
    }

    // ──────────────────────────── Tags given at creation ────────────────────────────

    @Test @Order(60)
    void createApplicationAppliesTagsFromRequest() {
        String taggedAppId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\": \"tagged-app\", \"Tags\": {\"Team\": \"a\"}}")
                .when().post("/applications")
                .then().statusCode(201)
                .extract().path("Id");

        given().urlEncodingEnabled(false)
                .when().get(tagsPath("arn:aws:appconfig:us-east-1:000000000000:application/" + taggedAppId))
                .then()
                .statusCode(200)
                .body("Tags.Team", equalTo("a"));
    }

    @Test @Order(61)
    void createEnvironmentAppliesTagsFromRequest() {
        String taggedEnvId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\": \"tagged-env\", \"Tags\": {\"Team\": \"a\"}}")
                .when().post("/applications/" + appId + "/environments")
                .then().statusCode(201)
                .extract().path("Id");

        given().urlEncodingEnabled(false)
                .when().get(tagsPath("arn:aws:appconfig:us-east-1:000000000000:application/" + appId
                        + "/environment/" + taggedEnvId))
                .then()
                .statusCode(200)
                .body("Tags.Team", equalTo("a"));
    }

    @Test @Order(62)
    void tagResourceOnEnvironmentIsListedBack() {
        String untaggedEnvId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\": \"env-tagged-later\"}")
                .when().post("/applications/" + appId + "/environments")
                .then().statusCode(201)
                .extract().path("Id");
        String arn = "arn:aws:appconfig:us-east-1:000000000000:application/" + appId + "/environment/" + untaggedEnvId;
        given().urlEncodingEnabled(false)
                .contentType(ContentType.JSON)
                .body("{\"Tags\": {\"Owner\": \"ops\"}}")
                .when().post(tagsPath(arn))
                .then().statusCode(204);

        given().urlEncodingEnabled(false)
                .when().get(tagsPath(arn))
                .then()
                .statusCode(200)
                .body("Tags.Owner", equalTo("ops"));
    }

    @Test @Order(63)
    void createApplicationRejectsTagsThatAreNotAMapOfStrings() {
        for (String tags : new String[] {"{\"Team\": 123}", "[\"Team\"]"}) {
            given()
                    .contentType(ContentType.JSON)
                    .body("{\"Name\": \"bad-tags-app\", \"Tags\": " + tags + "}")
                    .when().post("/applications")
                    .then()
                    .statusCode(400)
                    .body("__type", equalTo("BadRequestException"));
        }
    }

    @Test @Order(64)
    void createEnvironmentRejectsTagsThatAreNotAMapOfStrings() {
        given()
                .contentType(ContentType.JSON)
                .body("{\"Name\": \"bad-tags-env\", \"Tags\": {\"Team\": 123}}")
                .when().post("/applications/" + appId + "/environments")
                .then()
                .statusCode(400)
                .body("__type", equalTo("BadRequestException"));
    }

    @Test @Order(65)
    void applicationAnswersLeaveTagsOutWhileTheApplicationKeepsThem() {
        String taggedAppId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\": \"wire-app\", \"Tags\": {\"Team\": \"a\"}}")
                .when().post("/applications")
                .then().statusCode(201)
                .body("$", not(hasKey("tags")))
                .body("$", not(hasKey("Tags")))
                .extract().path("Id");

        given().when().get("/applications/" + taggedAppId)
                .then().statusCode(200)
                .body("$", not(hasKey("tags")));
        given().contentType(ContentType.JSON).body("{\"Description\": \"changed\"}")
                .when().patch("/applications/" + taggedAppId)
                .then().statusCode(200)
                .body("$", not(hasKey("tags")));
        given().when().get("/applications")
                .then().statusCode(200)
                .body("Items.find { it.Id == '" + taggedAppId + "' }", not(hasKey("tags")));
        given().urlEncodingEnabled(false)
                .when().get(tagsPath("arn:aws:appconfig:us-east-1:000000000000:application/" + taggedAppId))
                .then().statusCode(200)
                .body("Tags.Team", equalTo("a"));
    }

    @Test @Order(66)
    void environmentAnswersLeaveTagsOutWhileTheEnvironmentKeepsThem() {
        String taggedEnvId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\": \"wire-env\", \"Tags\": {\"Team\": \"a\"}}")
                .when().post("/applications/" + appId + "/environments")
                .then().statusCode(201)
                .body("$", not(hasKey("tags")))
                .body("$", not(hasKey("Tags")))
                .extract().path("Id");

        given().when().get("/applications/" + appId + "/environments/" + taggedEnvId)
                .then().statusCode(200)
                .body("$", not(hasKey("tags")));
        given().when().get("/applications/" + appId + "/environments")
                .then().statusCode(200)
                .body("Items.find { it.Id == '" + taggedEnvId + "' }", not(hasKey("tags")));
        given().urlEncodingEnabled(false)
                .when().get(tagsPath("arn:aws:appconfig:us-east-1:000000000000:application/" + appId
                        + "/environment/" + taggedEnvId))
                .then().statusCode(200)
                .body("Tags.Team", equalTo("a"));
    }

    /** A configuration profile keeps its create-time Tags and those TagResource adds, and answers leave them out. */
    @Test @Order(67)
    void aConfigurationProfileKeepsItsTags() {
        String taggedProfileId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\": \"tagged-profile\", \"LocationUri\": \"hosted\", \"Tags\": {\"Team\": \"a\"}}")
                .when().post("/applications/" + appId + "/configurationprofiles")
                .then().statusCode(201)
                .body("$", not(hasKey("tags")))
                .extract().path("Id");
        given().when().get("/applications/" + appId + "/configurationprofiles/" + taggedProfileId)
                .then().statusCode(200)
                .body("$", not(hasKey("tags")));
        given().when().get("/applications/" + appId + "/configurationprofiles")
                .then().statusCode(200)
                .body("Items.find { it.Id == '" + taggedProfileId + "' }", not(hasKey("tags")));

        assertTagsRoundTrip("arn:aws:appconfig:us-east-1:000000000000:application/" + appId
                + "/configurationprofile/" + taggedProfileId);

        given().when().delete("/applications/" + appId + "/configurationprofiles/" + taggedProfileId)
                .then().statusCode(204);
    }

    /** A deployment strategy keeps its create-time Tags and those TagResource adds, and answers leave them out. */
    @Test @Order(68)
    void aDeploymentStrategyKeepsItsTags() {
        String taggedStrategyId = given()
                .contentType(ContentType.JSON)
                .body("{\"Name\": \"tagged-strategy\", \"DeploymentDurationInMinutes\": 0, "
                        + "\"GrowthFactor\": 100, \"ReplicateTo\": \"NONE\", \"Tags\": {\"Team\": \"a\"}}")
                .when().post("/deploymentstrategies")
                .then().statusCode(201)
                .body("$", not(hasKey("tags")))
                .extract().path("Id");
        given().when().get("/deploymentstrategies/" + taggedStrategyId)
                .then().statusCode(200)
                .body("$", not(hasKey("tags")));
        given().when().get("/deploymentstrategies")
                .then().statusCode(200)
                .body("Items.find { it.Id == '" + taggedStrategyId + "' }", not(hasKey("tags")));

        assertTagsRoundTrip("arn:aws:appconfig:us-east-1:000000000000:deploymentstrategy/" + taggedStrategyId);

        given().when().delete("/deployementstrategies/" + taggedStrategyId).then().statusCode(204);
    }

    /** The resource {@code arn} names was created with Team=a: TagResource adds a tag, UntagResource removes one. */
    private static void assertTagsRoundTrip(String arn) {
        given().urlEncodingEnabled(false).when().get(tagsPath(arn))
                .then().statusCode(200)
                .body("Tags", equalTo(Map.of("Team", "a")));
        given().urlEncodingEnabled(false).contentType(ContentType.JSON)
                .body("{\"Tags\": {\"env\": \"local\"}}")
                .when().post(tagsPath(arn))
                .then().statusCode(204);
        given().urlEncodingEnabled(false).when().delete(tagsPath(arn) + "?tagKeys=Team")
                .then().statusCode(204);
        given().urlEncodingEnabled(false).when().get(tagsPath(arn))
                .then().statusCode(200)
                .body("Tags", equalTo(Map.of("env", "local")));
    }

    /** The modeled {@code /tags/{ResourceArn}} for an ARN, encoded as one path segment as an SDK sends it. */
    private static String tagsPath(String arn) {
        return "/tags/" + URLEncoder.encode(arn, StandardCharsets.UTF_8);
    }
}
