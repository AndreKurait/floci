package io.floci.aws.services.elbv2;

import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static io.floci.aws.testing.AlbFixtures.createLoadBalancer;
import static io.floci.aws.testing.AlbFixtures.deleteLoadBalancer;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/** A bucket policy's {@code aws:RequestedRegion} conditions on the access logs a load balancer writes. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ElbV2AccessLogsRegionIntegrationTest {

    private static final String AUTH =
            "AWS4-HMAC-SHA256 Credential=000000000000/20261101/us-east-1/%s/aws4_request";
    private static final String BUCKET = "alb-logs-requested-region";

    private String loadBalancerArn;

    @BeforeEach
    void createLoadBalancerAndBucket() {
        loadBalancerArn = createLoadBalancer("access-logs-region");
        given().header("Authorization", AUTH.formatted("s3")).put("/" + BUCKET).then().statusCode(200);
    }

    @AfterEach
    void deleteTheLoadBalancer() {
        deleteLoadBalancer(loadBalancerArn);
    }

    /** The principals the guide's bucket policies grant: the log delivery service, and the account of us-east-1. */
    @ParameterizedTest
    @ValueSource(strings = {"{\"Service\":\"logdelivery.elasticloadbalancing.amazonaws.com\"}",
            "{\"AWS\":\"arn:aws:iam::127311923021:root\"}"})
    void theBucketPolicySeesTheRegionTheLogsAreWrittenIn(String writer) {
        String allow = "{\"Effect\":\"Allow\",\"Principal\":" + writer + ",";
        String deny = "{\"Effect\":\"Deny\",\"Principal\":\"*\",";

        putBucketPolicy(statement(allow, null) + "," + statement(deny, "us-east-1"));
        enableAccessLogs().then().statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("InvalidConfigurationRequest"));
        putBucketPolicy(statement(allow, "us-west-2"));
        enableAccessLogs().then().statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("InvalidConfigurationRequest"));

        putBucketPolicy(statement(allow, null) + "," + statement(deny, "us-west-2"));
        enableAccessLogs().then().statusCode(200);
        putBucketPolicy(statement(allow, "us-east-1"));
        enableAccessLogs().then().statusCode(200);
    }

    private static String statement(String effectAndPrincipal, String region) {
        return effectAndPrincipal + "\"Action\":\"s3:PutObject\",\"Resource\":\"arn:aws:s3:::" + BUCKET + "/*\""
                + (region == null ? "}"
                        : ",\"Condition\":{\"StringEquals\":{\"aws:RequestedRegion\":\"" + region + "\"}}}");
    }

    private static void putBucketPolicy(String statements) {
        given().header("Authorization", AUTH.formatted("s3"))
                .contentType("application/json")
                .body("{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}")
                .put("/" + BUCKET + "?policy")
                .then().statusCode(200);
    }

    private Response enableAccessLogs() {
        return given()
                .formParam("Action", "ModifyLoadBalancerAttributes")
                .formParam("LoadBalancerArn", loadBalancerArn)
                .formParam("Attributes.member.1.Key", "access_logs.s3.enabled")
                .formParam("Attributes.member.1.Value", "true")
                .formParam("Attributes.member.2.Key", "access_logs.s3.bucket")
                .formParam("Attributes.member.2.Value", BUCKET)
                .header("Authorization", AUTH.formatted("elasticloadbalancing"))
                .post("/");
    }
}
