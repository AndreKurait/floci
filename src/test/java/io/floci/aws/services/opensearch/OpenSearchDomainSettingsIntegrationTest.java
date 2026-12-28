package io.floci.aws.services.opensearch;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;

/** The domain settings that {@code CreateDomain} and {@code UpdateDomainConfig} check, keep and report. */
@QuarkusTest
class OpenSearchDomainSettingsIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String DOMAINS = "/2021-01-01/opensearch/domain";

    private final String domain = uniqueName("set-");
    private final String logGroup = "/aws/opensearch/" + domain;

    @AfterEach
    void cleanup() {
        openSearch().delete(DOMAINS + "/" + domain);
        logs("DeleteLogGroup", "{\"logGroupName\": \"" + logGroup + "\"}");
    }

    @Test
    void theSettingsAreKeptAndReported() {
        logs("CreateLogGroup", "{\"logGroupName\": \"" + logGroup + "\"}").statusCode(200);
        create("""
                "LogPublishingOptions": {"INDEX_SLOW_LOGS": {"Enabled": true, "CloudWatchLogsLogGroupArn": "%s:*"}},
                "SnapshotOptions": {"AutomatedSnapshotStartHour": 5}, "UseCase": "SEARCH", "EngineMode": "OPTIMIZED",
                "DeploymentStrategyOptions": {"DeploymentStrategy": "CapacityOptimized"},
                "AutomatedSnapshotPauseOptions": {"Enabled": true, "StartTime": 4102444800},
                "AIMLOptions": {"S3VectorsEngine": {"Enabled": true},
                  "NaturalLanguageQueryGenerationOptions": {"DesiredState": "ENABLED"}}""".formatted(logGroupArn()))
                .statusCode(200)
                .body("DomainStatus.SnapshotOptions.AutomatedSnapshotStartHour", equalTo(5));

        openSearch().get(DOMAINS + "/" + domain).then().statusCode(200)
                .body("DomainStatus.LogPublishingOptions.INDEX_SLOW_LOGS.Enabled", equalTo(true))
                .body("DomainStatus.LogPublishingOptions.INDEX_SLOW_LOGS.CloudWatchLogsLogGroupArn",
                        equalTo(logGroupArn() + ":*"))
                .body("DomainStatus.UseCase", equalTo("SEARCH"))
                .body("DomainStatus.EngineMode", equalTo("OPTIMIZED"))
                .body("DomainStatus.DeploymentStrategyOptions.DeploymentStrategy", equalTo("CapacityOptimized"))
                .body("DomainStatus.AutomatedSnapshotPauseOptions.State", equalTo("Scheduled"))
                .body("DomainStatus.AIMLOptions.S3VectorsEngine.Enabled", equalTo(true))
                .body("DomainStatus.AIMLOptions.NaturalLanguageQueryGenerationOptions.CurrentState",
                        equalTo("ENABLE_COMPLETE"))
                .body("DomainStatus.CognitoOptions.Enabled", equalTo(false));

        update("{\"SnapshotOptions\": {\"AutomatedSnapshotStartHour\": 7}, \"UseCase\": \"MIXED\"}").statusCode(200)
                .body("DomainConfig.SnapshotOptions.Options.AutomatedSnapshotStartHour", equalTo(7))
                .body("DomainConfig.SnapshotOptions.Status.State", equalTo("Active"))
                .body("DomainConfig.UseCase.Options", equalTo("MIXED"))
                .body("DomainConfig.LogPublishingOptions.Options.INDEX_SLOW_LOGS.Enabled", equalTo(true));
    }

    /** The guide documents both defaults; a setting without one is not reported before it is given. */
    @Test
    void aDomainWithoutThemHasTheDefaults() {
        create("\"EngineVersion\": \"OpenSearch_2.17\"").statusCode(200)
                .body("DomainStatus.CognitoOptions.Enabled", equalTo(false))
                .body("DomainStatus.SnapshotOptions.AutomatedSnapshotStartHour", equalTo(0))
                .body("DomainStatus", not(hasKey("LogPublishingOptions")))
                .body("DomainStatus", not(hasKey("UseCase")));
    }

    @Test
    void aLogGroupThatIsNotThereIsRefusedAndTheDomainNotCreated() {
        create("\"LogPublishingOptions\": {\"INDEX_SLOW_LOGS\": {\"Enabled\": true, \"CloudWatchLogsLogGroupArn\": \""
                + logGroupArn() + "\"}}").statusCode(400).body(containsString("does not exist"));
        openSearch().get(DOMAINS + "/" + domain).then().statusCode(409);

        create("\"UseCase\": \"SEARCH\"").statusCode(200);
        String logsOn = "{\"LogPublishingOptions\": {\"INDEX_SLOW_LOGS\": {\"Enabled\": true,"
                + " \"CloudWatchLogsLogGroupArn\": \"" + logGroupArn() + "\"}}, \"UseCase\": \"MIXED\"}";
        update(logsOn).statusCode(400);
        update(logsOn.replaceFirst("\\{", "{\"DryRun\": true, ")).statusCode(400);
        openSearch().get(DOMAINS + "/" + domain).then().statusCode(200)
                .body("DomainStatus.UseCase", equalTo("SEARCH"))
                .body("DomainStatus", not(hasKey("LogPublishingOptions")));
    }

    @Test
    void cognitoAuthenticationNeedsAUserPoolWithADomainAndAnIdentityPool() {
        String userPool = cognito("AWSCognitoIdentityProviderService.CreateUserPool", "cognito-idp",
                "{\"PoolName\": \"" + domain + "\"}").statusCode(200).extract().path("UserPool.Id");
        create(cognitoOptions("us-east-1_absent", "us-east-1:00000000-0000-0000-0000-000000000000"))
                .statusCode(400).body(containsString("User pool does not exist"));
        create(cognitoOptions(userPool, "us-east-1:00000000-0000-0000-0000-000000000000"))
                .statusCode(400).body(containsString("Domain needs to be specified for user pool"));

        cognito("AWSCognitoIdentityProviderService.CreateUserPoolDomain", "cognito-idp",
                "{\"UserPoolId\": \"" + userPool + "\", \"Domain\": \"" + domain + "\"}").statusCode(200);
        create(cognitoOptions(userPool, "us-east-1:00000000-0000-0000-0000-000000000000"))
                .statusCode(400).body(containsString("IdentityPool not found"));

        String identityPool = cognito("AWSCognitoIdentityService.CreateIdentityPool", "cognito-identity",
                "{\"IdentityPoolName\": \"" + domain + "\", \"AllowUnauthenticatedIdentities\": false}")
                .statusCode(200).extract().path("IdentityPoolId");
        create(cognitoOptions(userPool, identityPool)).statusCode(200)
                .body("DomainStatus.CognitoOptions.Enabled", equalTo(true))
                .body("DomainStatus.CognitoOptions.UserPoolId", equalTo(userPool))
                .body("DomainStatus.CognitoOptions.IdentityPoolId", equalTo(identityPool));

        // Off again, it keeps what it was given.
        update("{\"CognitoOptions\": {\"Enabled\": false}}").statusCode(200)
                .body("DomainConfig.CognitoOptions.Options.Enabled", equalTo(false))
                .body("DomainConfig.CognitoOptions.Options.UserPoolId", equalTo(userPool));

        cognito("AWSCognitoIdentityProviderService.DeleteUserPoolDomain", "cognito-idp",
                "{\"UserPoolId\": \"" + userPool + "\", \"Domain\": \"" + domain + "\"}").statusCode(200);
        cognito("AWSCognitoIdentityProviderService.DeleteUserPool", "cognito-idp",
                "{\"UserPoolId\": \"" + userPool + "\"}").statusCode(200);
        cognito("AWSCognitoIdentityService.DeleteIdentityPool", "cognito-identity",
                "{\"IdentityPoolId\": \"" + identityPool + "\"}").statusCode(200);
    }

    @Test
    void theEngineModeCannotChangeLater() {
        create("\"EngineMode\": \"OPTIMIZED\"").statusCode(200);
        update("{\"EngineMode\": \"GENERAL\"}").statusCode(400).body(containsString("engine mode"));
        update("{\"EngineMode\": \"OPTIMIZED\"}").statusCode(200)
                .body("DomainConfig.EngineMode.Options", equalTo("OPTIMIZED"));
    }

    private static String cognitoOptions(String userPool, String identityPool) {
        return "\"CognitoOptions\": {\"Enabled\": true, \"UserPoolId\": \"" + userPool + "\", \"IdentityPoolId\": \""
                + identityPool + "\", \"RoleArn\": \"arn:aws:iam::" + ACCOUNT + ":role/cognito-access\"}";
    }

    private String logGroupArn() {
        return "arn:aws:logs:us-east-1:" + ACCOUNT + ":log-group:" + logGroup;
    }

    private ValidatableResponse create(String members) {
        return openSearch().body("{\"DomainName\": \"" + domain + "\", " + members + "}").post(DOMAINS).then();
    }

    private ValidatableResponse update(String body) {
        return openSearch().body(body).post(DOMAINS + "/" + domain + "/config").then();
    }

    private static RequestSpecification openSearch() {
        return given().header("Authorization", auth(ACCOUNT, "es")).contentType("application/json");
    }

    private static ValidatableResponse logs(String action, String body) {
        return json("Logs_20140328." + action, "logs", body);
    }

    private static ValidatableResponse cognito(String target, String service, String body) {
        return json(target, service, body);
    }

    private static ValidatableResponse json(String target, String service, String body) {
        return given().header("Authorization", auth(ACCOUNT, service)).header("X-Amz-Target", target)
                .contentType("application/x-amz-json-1.1").body(body).post("/").then();
    }
}
