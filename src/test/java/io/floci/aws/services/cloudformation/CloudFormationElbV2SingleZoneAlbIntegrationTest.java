package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.LinkedHashMap;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;

/**
 * {@code floci.services.elbv2.single-zone-alb-accounts} on the CloudFormation path: a stack provisions
 * on a background thread under its own account's request scope, so a stack in a listed account creates
 * an Application Load Balancer on one subnet, and the same template in another account fails as on AWS.
 */
@QuarkusTest
@TestProfile(CloudFormationElbV2SingleZoneAlbIntegrationTest.SingleZoneAlbProfile.class)
class CloudFormationElbV2SingleZoneAlbIntegrationTest {

    private static final String GRANTED = "111111111111";
    private static final String OTHER = "222222222222";

    public static class SingleZoneAlbProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.elbv2.single-zone-alb-accounts", GRANTED);
        }
    }

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @CsvSource({GRANTED + ", CREATE_COMPLETE", OTHER + ", ROLLBACK_COMPLETE"})
    void onlyAStackInAGrantedAccountCreatesAOneSubnetApplicationLoadBalancer(String account, String status) {
        String name = "alb-one-" + Long.toString(System.nanoTime(), 36);
        try {
            request(account, "cloudformation", "CreateStack", "StackName", name, "TemplateBody", template(name))
                    .statusCode(200);
            CfnStackWaits.awaitStatus(name, status, auth(account, "cloudformation"));
            if (account.equals(GRANTED)) {
                request(account, "elasticloadbalancing", "DescribeLoadBalancers", "Names.member.1", name)
                        .statusCode(200)
                        .body(containsString("<ZoneName>us-east-1a</ZoneName>"));
            } else {
                assertThat(CfnStackWaits.failedResourceReason(name, auth(account, "cloudformation")), containsString(
                        "At least two subnets in two different Availability Zones must be specified"));
            }
        } finally {
            request(account, "cloudformation", "DeleteStack", "StackName", name);
        }
    }

    private static String template(String name) {
        return """
            {
              "Resources": {
                "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.98.0.0/16"}},
                "SubnetA": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                            "CidrBlock": "10.98.1.0/24", "AvailabilityZone": "us-east-1a"}},
                "Alb": {
                  "Type": "AWS::ElasticLoadBalancingV2::LoadBalancer",
                  "Properties": {"Name": "%s", "Scheme": "internal", "Subnets": [{"Ref": "SubnetA"}]}
                }
              }
            }
            """.formatted(name);
    }

    private static String auth(String account, String service) {
        return "AWS4-HMAC-SHA256 Credential=" + account + "/20261104/us-east-1/" + service + "/aws4_request";
    }

    private static ValidatableResponse request(String account, String service, String action, String... values) {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("Action", action);
        for (int i = 0; i < values.length; i += 2) {
            parameters.put(values[i], values[i + 1]);
        }
        return given().contentType("application/x-www-form-urlencoded").header("Authorization", auth(account, service))
                .formParams(parameters).when().post("/").then().log().ifValidationFails();
    }
}
