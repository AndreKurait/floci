package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * DescribeSubnets refuses a filter name it does not serve, and a name it does serve narrows the answer.
 *
 * <p>The matcher answered true for a name it did not recognise, so a filter on the availability zone ID,
 * the owner or the public-address setting returned every subnet in the account instead of the ones asked for.
 */
@QuarkusTest
class Ec2DescribeSubnetsUnknownFilterIntegrationTest {

    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=test/20261222/us-east-1/ec2/aws4_request";

    private static ValidatableResponse describeSubnets(String vpcId, String filterName, String value) {
        return given()
            .formParam("Action", "DescribeSubnets")
            .formParam("Filter.1.Name", "vpc-id")
            .formParam("Filter.1.Value.1", vpcId)
            .formParam("Filter.2.Name", filterName)
            .formParam("Filter.2.Value.1", value)
            .header("Authorization", AUTH_HEADER)
        .when().post("/").then();
    }

    @Test
    void anUnknownFilterNameIsRefused() {
        describeSubnets("vpc-12345678", "not-a-filter", "anything")
            .statusCode(400)
            .body(containsString("InvalidParameterValue"))
            .body(containsString("not-a-filter"));
    }

    @Test
    void theDocumentedFilterNamesNarrowRatherThanMatchingEverySubnet() {
        String vpcId = given()
            .formParam("Action", "CreateVpc").formParam("CidrBlock", "10.92.0.0/16")
            .header("Authorization", AUTH_HEADER)
        .when().post("/").then().statusCode(200)
            .extract().path("CreateVpcResponse.vpc.vpcId");
        String subnetId = given()
            .formParam("Action", "CreateSubnet").formParam("VpcId", vpcId)
            .formParam("CidrBlock", "10.92.1.0/24").formParam("AvailabilityZone", "us-east-1a")
            .header("Authorization", AUTH_HEADER)
        .when().post("/").then().statusCode(200)
            .extract().path("CreateSubnetResponse.subnet.subnetId");

        describeSubnets(vpcId, "availability-zone-id", "use1-az2").statusCode(200).body(not(containsString(subnetId)));
        describeSubnets(vpcId, "availability-zone-id", "use1-az1").statusCode(200).body(containsString(subnetId));
        describeSubnets(vpcId, "available-ip-address-count", "250").statusCode(200).body(not(containsString(subnetId)));
        describeSubnets(vpcId, "available-ip-address-count", "251").statusCode(200).body(containsString(subnetId));
        describeSubnets(vpcId, "owner-id", "999999999999").statusCode(200).body(not(containsString(subnetId)));
        describeSubnets(vpcId, "map-public-ip-on-launch", "true").statusCode(200).body(not(containsString(subnetId)));
        describeSubnets(vpcId, "map-public-ip-on-launch", "false").statusCode(200).body(containsString(subnetId));
        describeSubnets(vpcId, "outpost-arn", "*").statusCode(200).body(not(containsString(subnetId)));
    }
}
