package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.net.URI;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class AppConfigCfnIntegrationTest {
    @TestHTTPResource
    URI endpoint;

    private static final String STACK = "appconfig-owned-resources-test";
    private static final String ALARM = "arn:aws:cloudwatch:us-east-1:000000000000:alarm:configuration";
    private static final String TEMPLATE = """
            {
              "Resources": {
                "Alarm": {"Type":"AWS::CloudWatch::Alarm","Properties":{
                  "AlarmName":"configuration","Namespace":"AppConfigLifecycle","MetricName":"Errors",
                  "Statistic":"Sum","Period":60,"EvaluationPeriods":1,"Threshold":1,
                  "ComparisonOperator":"GreaterThanThreshold","ActionsEnabled":false}},
                "Application": {"Type":"AWS::AppConfig::Application","Properties":{"Name":"cfn-configuration-test"}},
                "Environment": {"Type":"AWS::AppConfig::Environment","Properties":{
                  "ApplicationId":{"Ref":"Application"},"Name":"testing",
                  "Monitors":[{"AlarmArn":{"Fn::GetAtt":["Alarm","Arn"]},
                    "AlarmRoleArn":"arn:aws:iam::000000000000:role/appconfig-alarm-monitor"}]}},
                "Profile": {"Type":"AWS::AppConfig::ConfigurationProfile","Properties":{
                  "ApplicationId":{"Ref":"Application"},"Name":"settings","LocationUri":"hosted"}},
                "Strategy": {"Type":"AWS::AppConfig::DeploymentStrategy","Properties":{
                  "Name":"configuration-test-immediate","DeploymentDurationInMinutes":0,
                  "FinalBakeTimeInMinutes":0,"GrowthFactor":100,"ReplicateTo":"NONE"}}
              },
              "Outputs": {
                "AppRef":{"Value":{"Ref":"Application"}},"AppId":{"Value":{"Fn::GetAtt":["Application","ApplicationId"]}},
                "EnvRef":{"Value":{"Ref":"Environment"}},"EnvId":{"Value":{"Fn::GetAtt":["Environment","EnvironmentId"]}},
                "ProfileRef":{"Value":{"Ref":"Profile"}},"ProfileId":{"Value":{"Fn::GetAtt":["Profile","ConfigurationProfileId"]}},
                "StrategyRef":{"Value":{"Ref":"Strategy"}},"StrategyId":{"Value":{"Fn::GetAtt":["Strategy","Id"]}}
              }
            }
            """;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void sdkStackDeleteAfterApplicationRemovalPreservesIdNamedApplication() {
        String stack = "appconfig-exact-delete-stack";
        String other = null;
        try (CloudFormationClient client = CloudFormationClient.builder().endpointOverride(endpoint)
                .region(Region.US_EAST_1).credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create("test", "test"))).build()) {
            try {
                client.createStack(request -> request.stackName(stack).templateBody("""
                        {"Resources":{"Application":{"Type":"AWS::AppConfig::Application",
                        "Properties":{"Name":"stack-original-application"}}}}
                        """));
                assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack).status());
                String original = client.describeStackResource(request -> request.stackName(stack)
                        .logicalResourceId("Application")).stackResourceDetail().physicalResourceId();
                other = appconfig().body(Map.of("Name", original)).post("/applications")
                        .then().statusCode(201).extract().path("Id");
                appconfig().delete("/applications/" + original).then().statusCode(204);
                client.deleteStack(request -> request.stackName(stack));
                CfnStackWaits.awaitStackDeleted(stack);
                appconfig().get("/applications/" + other).then().statusCode(200).body("Id", equalTo(other));
            } finally {
                client.deleteStack(request -> request.stackName(stack));
                CfnStackWaits.awaitStackDeleted(stack);
                if (other != null) {
                    appconfig().delete("/applications/" + other).then().statusCode(204);
                }
            }
        }
    }

    @Test
    void stackCreatesRealConfigurationResourcesAndDeletesTheirDeployedState() {
        cfn("CreateStack").formParam("TemplateBody", TEMPLATE).post("/").then().statusCode(200);
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(STACK).status());
        String described = cfn("DescribeStacks").post("/").then().statusCode(200)
                .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>")).extract().asString();
        Map<String, String> outputs = XmlParser.extractPairs(described, "Outputs", "OutputKey", "OutputValue");
        for (String resource : List.of("App", "Env", "Profile", "Strategy")) {
            assertEquals(outputs.get(resource + "Ref"), outputs.get(resource + "Id"));
        }
        String app = outputs.get("AppId");
        String env = outputs.get("EnvId");
        String profile = outputs.get("ProfileId");
        String strategy = outputs.get("StrategyId");
        String envPath = "/applications/" + app + "/environments/" + env;
        String profilePath = "/applications/" + app + "/configurationprofiles/" + profile;
        try {
            appconfig().get(envPath).then().statusCode(200)
                    .body("ApplicationId", equalTo(app), "Monitors[0].AlarmArn", equalTo(ALARM))
                    .body("Monitors[0].AlarmRoleArn", equalTo("arn:aws:iam::000000000000:role/appconfig-alarm-monitor"));
            appconfig().get(profilePath).then().statusCode(200)
                    .body("Name", equalTo("settings"), "LocationUri", equalTo("hosted"),
                            "Type", equalTo("AWS.Freeform"));
            appconfig().get("/deploymentstrategies/" + strategy).then().statusCode(200)
                    .body("DeploymentDurationInMinutes", equalTo(0), "GrowthFactor", equalTo(100f));
            appconfig().body("{\"enabled\":true}").post(profilePath + "/hostedconfigurationversions")
                    .then().statusCode(201).header("Version-Number", equalTo("1"));
            int deployment = appconfig().body(Map.of("ConfigurationProfileId", profile,
                            "ConfigurationVersion", "1", "DeploymentStrategyId", strategy))
                    .post(envPath + "/deployments").then().statusCode(201)
                    .body("ConfigurationLocationUri", equalTo("hosted"), "ConfigurationName", equalTo("settings"))
                    .extract().path("DeploymentNumber");
            appconfig().get(envPath + "/deployments/" + deployment).then().statusCode(200)
                    .body("ApplicationId", equalTo(app), "EnvironmentId", equalTo(env),
                            "ConfigurationProfileId", equalTo(profile), "ConfigurationLocationUri", equalTo("hosted"));
            cfn("UpdateStack").formParam("TemplateBody", TEMPLATE).post("/").then().statusCode(400)
                    .body(containsString("No updates are to be performed"));
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(STACK).status());
            appconfig().get(envPath).then().statusCode(200).body("Id", equalTo(env));
            cfn("DeleteStack").post("/").then().statusCode(200);
            CfnStackWaits.awaitStackDeleted(STACK);
            appconfig().get(envPath).then().statusCode(404);
            appconfig().get(profilePath).then().statusCode(404);
            appconfig().get(profilePath + "/hostedconfigurationversions/1").then().statusCode(404);
            appconfig().get(envPath + "/deployments/" + deployment).then().statusCode(404);
            appconfig().get("/deploymentstrategies/" + strategy).then().statusCode(404);
            appconfig().get("/applications/" + app).then().statusCode(404);
        } finally {
            cfn("DeleteStack").post("/");
        }
    }

    @Test
    void aProfilesKmsKeyIdentifierIsKeptChangedAndClearedWithTheTemplate() {
        String stack = "appconfig-profile-kms-key-stack";
        try (CloudFormationClient client = CloudFormationClient.builder().endpointOverride(endpoint)
                .region(Region.US_EAST_1).credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create("test", "test"))).build()) {
            try {
                Stack created = CfnStackWaits.createStack(client, stack, profileTemplate("\"alias/first\""),
                        "CREATE_COMPLETE");
                String profilePath = "/applications/" + CfnStackWaits.output(created, "AppId")
                        + "/configurationprofiles/" + CfnStackWaits.output(created, "ProfileId");
                appconfig().get(profilePath).then().statusCode(200).body("KmsKeyIdentifier", equalTo("alias/first"));
                CfnStackWaits.updateStack(client, stack, profileTemplate("\"alias/second\""), "UPDATE_COMPLETE");
                appconfig().get(profilePath).then().statusCode(200).body("KmsKeyIdentifier", equalTo("alias/second"));
                CfnStackWaits.updateStack(client, stack, profileTemplate(null), "UPDATE_COMPLETE");
                appconfig().get(profilePath).then().statusCode(200).body("KmsKeyIdentifier", nullValue());
            } finally {
                CfnStackWaits.deleteStack(client, stack);
            }
        }
    }

    private static String profileTemplate(String kmsKeyIdentifier) {
        String key = kmsKeyIdentifier == null ? "" : ",\"KmsKeyIdentifier\":" + kmsKeyIdentifier;
        return """
                {"Resources":{
                  "Application":{"Type":"AWS::AppConfig::Application","Properties":{"Name":"cfn-profile-kms-key"}},
                  "Profile":{"Type":"AWS::AppConfig::ConfigurationProfile","Properties":{
                    "ApplicationId":{"Ref":"Application"},"Name":"settings","LocationUri":"hosted"%s}}},
                 "Outputs":{
                  "AppId":{"Value":{"Fn::GetAtt":["Application","ApplicationId"]}},
                  "ProfileId":{"Value":{"Fn::GetAtt":["Profile","ConfigurationProfileId"]}}}}
                """.formatted(key);
    }

    private static RequestSpecification cfn(String action) {
        return given().contentType("application/x-www-form-urlencoded")
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=test/20261008/us-east-1/cloudformation/aws4_request")
                .formParam("Action", action).formParam("StackName", STACK);
    }

    private static RequestSpecification appconfig() {
        return given().contentType(ContentType.JSON)
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=test/20261008/us-east-1/appconfig/aws4_request");
    }
}
