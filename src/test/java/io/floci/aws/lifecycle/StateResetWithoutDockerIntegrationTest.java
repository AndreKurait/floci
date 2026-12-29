package io.floci.aws.lifecycle;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

/**
 * A reset of a Floci without a Docker daemon. VPC networks are on by default, but off in the tests' configuration.
 * Security group enforcement is the other way round, and with it Floci does not start without Docker.
 */
@QuarkusTest
@TestProfile(StateResetWithoutDockerIntegrationTest.WithoutDocker.class)
class StateResetWithoutDockerIntegrationTest {

    public static class WithoutDocker implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.docker.docker-host", "unix:///nonexistent/docker.sock",
                    "floci.services.ec2.vpc-networks.enabled", "true",
                    "floci.network.security-group-enforcement.enabled", "false");
        }
    }

    @Test
    void aResetClearsTheVpcsWithoutDocker() {
        given().formParam("Action", "CreateVpc").formParam("Version", "2016-11-15")
                .formParam("CidrBlock", "10.77.0.0/16")
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=test/20260101/us-east-1/ec2/aws4_request")
                .when().post("/").then().statusCode(200);

        given().when().post("/_floci/state/reset").then().statusCode(200).body("status", equalTo("OK"));

        given().formParam("Action", "DescribeVpcs").formParam("Version", "2016-11-15")
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=test/20260101/us-east-1/ec2/aws4_request")
                .when().post("/").then().statusCode(200).body(not(containsString("10.77.0.0/16")));
    }
}
