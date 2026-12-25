package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CloudTrailRequests;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.FunctionStage;
import software.amazon.awssdk.services.cloudtrail.CloudTrailClient;
import software.amazon.awssdk.services.config.ConfigClient;

import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A property that switches something on or off needs the action of the request its value leads to. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationSwitchAccessIntegrationTest extends CloudFormationEnforcementFixture {

    @Test
    void aTrailStartsAndStopsLoggingOnlyAsTheCallerMay() {
        String start = "cloudtrail:StartLogging";
        String stop = "cloudtrail:StopLogging";
        String name = "trail-" + suffix;
        String arn = "arn:aws:cloudtrail:us-east-1:" + account + ":trail/" + name;
        for (String logs : List.of(name + "-one", name + "-two")) {
            EnforcementFixtures.createBucket(cleanup, port(), auth(account, "s3"), logs);
            CloudTrailRequests.acceptLogFiles(given().port(port()).header("Authorization", auth(account, "s3")), logs);
        }
        try (CloudTrailClient trails = AwsTestClients.create(CloudTrailClient.builder(), account, Region.US_EAST_1,
                baseUri)) {
            assertCreateRefused(caller(STACKS_ONLY, allow("cloudtrail:CreateTrail", stop)), trail(name, "one", true),
                    start, name);
            assertEquals(List.of(), trails.describeTrails().trailList());
            deleteStack(root);
            assertCreateRefused(caller(STACKS_ONLY, allow("cloudtrail:CreateTrail"),
                    statement("Allow", start, arn + "-other")), trail(name, "one", true), start, name);
            deleteStack(root);
            deploy("CreateStack", caller(STACKS_ONLY, allow("cloudtrail:CreateTrail"), statement("Allow", start, arn)),
                    trail(name, "one", true), "CREATE_COMPLETE");

            assertUpdateRefused(trail(name, "two", false), stop, allow("cloudtrail:UpdateTrail", start));
            assertEquals(true, trails.getTrailStatus(request -> request.name(name)).isLogging());
            assertEquals(name + "-one", trails.getTrail(request -> request.name(name)).trail().s3BucketName());

            deploy("UpdateStack", caller(STACKS_ONLY, allow("cloudtrail:UpdateTrail")), trail(name, "two", true),
                    "UPDATE_COMPLETE");
            deploy("UpdateStack", caller(STACKS_ONLY, allow("cloudtrail:UpdateTrail"), statement("Allow", stop, arn)),
                    trail(name, "two", false), "UPDATE_COMPLETE");
            assertEquals(false, trails.getTrailStatus(request -> request.name(name)).isLogging());

            assertUndoRefused(caller(STACKS_ONLY, statement("Allow", start, arn)), trail(name, "two", true), stop);
            continueRollback(caller(STACKS_ONLY, statement("Allow", stop, arn)), "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(false, trails.getTrailStatus(request -> request.name(name)).isLogging());
        }
        deleteStack(root);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            cloudtrail:PutInsightSelectors | "InsightSelectors":[{"InsightType":"ApiCallRateInsight"}] \
                | "InsightSelectors":[{"InsightType":"ApiErrorRateInsight"}]
            cloudtrail:PutEventConfiguration \
                | "AggregationConfigurations":[{"EventCategory":"Data","Templates":["API_ACTIVITY"]}] \
                | "AggregationConfigurations":[{"EventCategory":"Data","Templates":["USER_ACTIONS"]}]
            """)
    void whatATrailLogsBesideItsEventsIsGivenChangedAndTakenAwayOnlyByWhoMay(String put, String one, String two) {
        String name = "trail-" + suffix;
        String arn = "arn:aws:cloudtrail:us-east-1:" + account + ":trail/" + name;
        EnforcementFixtures.createBucket(cleanup, port(), auth(account, "s3"), name + "-one");
        CloudTrailRequests.acceptLogFiles(given().port(port()).header("Authorization", auth(account, "s3")),
                name + "-one");
        String without = trail(name, "one", false);
        String[] templates = {without.replace("\"IsLogging\"", one + ",\"IsLogging\""),
                without.replace("\"IsLogging\"", two + ",\"IsLogging\"")};
        try (CloudTrailClient trails = AwsTestClients.create(CloudTrailClient.builder(), account, Region.US_EAST_1,
                baseUri)) {
            assertCreateRefused(caller(STACKS_ONLY, allow("cloudtrail:CreateTrail"),
                    statement("Allow", put, arn + "-other")), templates[0], put, name);
            assertEquals(List.of(), trails.describeTrails().trailList());
            deleteStack(root);
            deploy("CreateStack", caller(STACKS_ONLY, allow("cloudtrail:CreateTrail"), statement("Allow", put, arn)),
                    templates[0], "CREATE_COMPLETE");
            String given = beside(trails, name);

            assertUpdateRefused(templates[1], put, allow("cloudtrail:UpdateTrail"));
            assertUpdateRefused(without, put, allow("cloudtrail:UpdateTrail"));
            assertEquals(given, beside(trails, name));

            deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", put, arn)), templates[1], "UPDATE_COMPLETE");
            assertThat(beside(trails, name), not(equalTo(given)));
            deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", put, arn)), without, "UPDATE_COMPLETE");
            assertEquals("[] false", beside(trails, name));
        }
        deleteStack(root);
    }

    /** What {@code trail} has of aggregation and Insights. */
    private static String beside(CloudTrailClient trails, String trail) {
        String aggregation = trails.getEventConfiguration(request -> request.trailName(trail))
                .aggregationConfigurations().toString();
        boolean insights = trails.getTrail(request -> request.name(trail)).trail().hasInsightSelectors();
        return aggregation + " " + (insights ? trails.getInsightSelectors(request -> request.trailName(trail))
                .insightSelectors().toString() : "false");
    }

    @Test
    void aConfigurationRecorderStartsOnlyAsTheCallerMay() {
        String start = "config:StartConfigurationRecorder";
        String arn = "arn:aws:config:us-east-1:" + account + ":configuration-recorder/";
        String put = allow("config:PutConfigurationRecorder", "iam:PassRole");
        try (ConfigClient config = AwsTestClients.create(ConfigClient.builder(), account, Region.US_EAST_1, baseUri)) {
            assertCreateRefused(caller(STACKS_ONLY, put, statement("Allow", start, arn + "other/*")), recorder(true),
                    start, arn + "main/");
            assertEquals(List.of(), config.describeConfigurationRecorders().configurationRecorders());
            deleteStack(root);
            deploy("CreateStack", caller(STACKS_ONLY, put, statement("Allow", start, arn + "main/*")), recorder(true),
                    "CREATE_COMPLETE");
            deleteStack(root);
            deploy("CreateStack", caller(STACKS_ONLY, put), recorder(false), "CREATE_COMPLETE");
        }
        deleteStack(root);
    }

    @Test
    void aFunctionIsPublishedOnlyByWhoMayPublishIt() {
        String publish = "cloudfront:PublishFunction";
        String name = "function-" + suffix;
        String arn = "arn:aws:cloudfront::" + account + ":function/" + name;
        try (CloudFrontClient cloudFront = AwsTestClients.create(CloudFrontClient.builder(), account, Region.US_EAST_1,
                baseUri)) {
            assertCreateRefused(caller(STACKS_ONLY, allow("cloudfront:CreateFunction")), function(name, "one", true),
                    publish, name);
            assertEquals(List.of(), cloudFront.listFunctions(request -> { }).functionList().items());
            deleteStack(root);
            deploy("CreateStack", caller(STACKS_ONLY, allow("cloudfront:CreateFunction"),
                    statement("Allow", publish, arn)), function(name, "one", true), "CREATE_COMPLETE");

            assertUpdateRefused(function(name, "two", true), publish, allow("cloudfront:UpdateFunction"),
                    statement("Allow", publish, arn + "-other"));
            assertEquals("one", code(cloudFront, name, FunctionStage.DEVELOPMENT));
            assertEquals("one", code(cloudFront, name, FunctionStage.LIVE));

            deploy("UpdateStack", caller(STACKS_ONLY, allow("cloudfront:UpdateFunction")), function(name, "two", false),
                    "UPDATE_COMPLETE");
            assertEquals("two", code(cloudFront, name, FunctionStage.DEVELOPMENT));
            assertEquals("one", code(cloudFront, name, FunctionStage.LIVE));
            deploy("UpdateStack", caller(STACKS_ONLY, allow("cloudfront:UpdateFunction"),
                    statement("Allow", publish, arn)), function(name, "two", true), "UPDATE_COMPLETE");
            assertEquals("two", code(cloudFront, name, FunctionStage.LIVE));
        }
        deleteStack(root);
    }

    /** Deleting a domain name ends its mutual TLS, which needs its action as DeleteDomainName sent directly does. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::ApiGateway::DomainName   | "RegionalCertificateArn":"%s","EndpointConfiguration":{"Types":["REGIONAL"]}
            AWS::ApiGatewayV2::DomainName | "DomainNameConfigurations":[{"CertificateArn":"%s"}]
            """, quoteCharacter = '\'')
    void aDomainNameWithMutualTlsIsDeletedOnlyByWhoMayTakeThatAway(String type, String certificate) {
        String domain = "tls-" + suffix + ".example.com";
        String arn = "arn:aws:apigateway:us-east-1::/domainnames/" + domain;
        String remove = "apigateway:RemoveCertificateFromDomain";
        deploy("CreateStack", root, resource(type, "\"DomainName\":\"" + domain + "\","
                + certificate.formatted("arn:aws:acm:us-east-1:" + account + ":certificate/tls")), "CREATE_COMPLETE");
        given().port(port()).header("Authorization", auth(account, "apigateway")).contentType("application/json")
                .body("""
                        {"patchOperations": [{"op": "add", "path": "/mutualTlsAuthentication/truststoreUri",
                                              "value": "s3://tls/truststore.pem"}]}""")
                .when().patch("/domainnames/" + domain).then().statusCode(200);
        String deletes = statement("Allow", "apigateway:DELETE", arn);

        cfn("DeleteStack", caller(STACKS_ONLY, deletes)).when().post("/").then().statusCode(200);
        assertEquals("DELETE_FAILED", terminal());
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + remove + " on resource: " + arn));

        deleteStack(caller(STACKS_ONLY, deletes, statement("Allow", remove, arn)));
    }

    private void assertUpdateRefused(String template, String action, String... statements) {
        deploy("UpdateStack", caller(STACKS_ONLY, String.join(",", statements)), template,
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
    }

    private static String trail(String name, String bucket, boolean logs) {
        return resource("AWS::CloudTrail::Trail", "\"TrailName\":\"" + name + "\",\"S3BucketName\":\"" + name + "-"
                + bucket + "\",\"IsLogging\":" + logs);
    }

    private String recorder(boolean starts) {
        return resource("AWS::Config::ConfigurationRecorder", "\"Name\":\"main\",\"RoleARN\":\"arn:aws:iam::" + account
                + ":role/recorder\",\"StartedOnCreate\":" + starts);
    }

    private static String function(String name, String code, boolean publishes) {
        return resource("AWS::CloudFront::Function", "\"Name\":\"" + name + "\",\"AutoPublish\":" + publishes
                + ",\"FunctionCode\":\"" + code + "\",\"FunctionConfig\":{\"Comment\":\"\","
                + "\"Runtime\":\"cloudfront-js-2.0\"}");
    }

    private static String code(CloudFrontClient cloudFront, String name, FunctionStage stage) {
        return cloudFront.getFunction(request -> request.name(name).stage(stage)).functionCode().asUtf8String();
    }
}
