package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * DescribeNetworkInterfaces refuses a filter name it does not serve, and a name it does serve narrows the answer.
 *
 * <p>The matcher answered true for a name it did not recognise, so a filter on the availability zone, the secondary
 * addresses or the attachment returned every interface in the account instead of the ones asked for.
 */
@QuarkusTest
class Ec2DescribeNetworkInterfacesUnknownFilterIntegrationTest {

    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=test/20261222/us-east-1/ec2/aws4_request";

    private static ValidatableResponse describeInterfaces(String vpcId, String filterName, String value) {
        return given()
            .formParam("Action", "DescribeNetworkInterfaces")
            .formParam("Filter.1.Name", "vpc-id")
            .formParam("Filter.1.Value.1", vpcId)
            .formParam("Filter.2.Name", filterName)
            .formParam("Filter.2.Value.1", value)
            .header("Authorization", AUTH_HEADER)
        .when().post("/").then();
    }

    @Test
    void anUnknownFilterNameIsRefused() {
        describeInterfaces("vpc-12345678", "not-a-filter", "anything")
            .statusCode(400)
            .body(containsString("InvalidParameterValue"))
            .body(containsString("not-a-filter"));
    }

    @Test
    void theDocumentedFilterNamesNarrowRatherThanMatchingEveryInterface() {
        String vpcId = given()
            .formParam("Action", "CreateVpc").formParam("CidrBlock", "10.93.0.0/16")
            .header("Authorization", AUTH_HEADER)
        .when().post("/").then().statusCode(200)
            .extract().path("CreateVpcResponse.vpc.vpcId");
        String subnetId = given()
            .formParam("Action", "CreateSubnet").formParam("VpcId", vpcId)
            .formParam("CidrBlock", "10.93.1.0/24").formParam("AvailabilityZone", "us-east-1a")
            .header("Authorization", AUTH_HEADER)
        .when().post("/").then().statusCode(200)
            .extract().path("CreateSubnetResponse.subnet.subnetId");
        String interfaceId = given()
            .formParam("Action", "CreateNetworkInterface").formParam("SubnetId", subnetId)
            .formParam("PrivateIpAddress", "10.93.1.10")
            .formParam("PrivateIpAddresses.1.PrivateIpAddress", "10.93.1.11")
            .header("Authorization", AUTH_HEADER)
        .when().post("/").then().statusCode(200)
            .extract().path("CreateNetworkInterfaceResponse.networkInterface.networkInterfaceId");

        try {
            describeInterfaces(vpcId, "availability-zone", "us-east-1b").statusCode(200)
                .body(not(containsString(interfaceId)));
            describeInterfaces(vpcId, "availability-zone", "us-east-1a").statusCode(200)
                .body(containsString(interfaceId));
            describeInterfaces(vpcId, "addresses.private-ip-address", "10.93.1.11").statusCode(200)
                .body(containsString(interfaceId));
            describeInterfaces(vpcId, "addresses.private-ip-address", "10.93.1.99").statusCode(200)
                .body(not(containsString(interfaceId)));
            describeInterfaces(vpcId, "attachment.status", "attached").statusCode(200)
                .body(not(containsString(interfaceId)));
            describeInterfaces(vpcId, "source-dest-check", "true").statusCode(200)
                .body(containsString(interfaceId));
            describeInterfaces(vpcId, "operator.managed", "true").statusCode(200)
                .body(not(containsString(interfaceId)));
        } finally {
            // The interface is left available otherwise, and other classes count the available interfaces.
            delete("DeleteNetworkInterface", "NetworkInterfaceId", interfaceId);
            delete("DeleteSubnet", "SubnetId", subnetId);
            delete("DeleteVpc", "VpcId", vpcId);
        }
    }

    private static void delete(String action, String idParameter, String id) {
        given()
            .formParam("Action", action).formParam(idParameter, id)
            .header("Authorization", AUTH_HEADER)
        .when().post("/").then().statusCode(200);
    }
}
