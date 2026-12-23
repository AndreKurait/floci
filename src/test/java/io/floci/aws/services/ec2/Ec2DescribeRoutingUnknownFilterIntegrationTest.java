package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * DescribeRouteTables, DescribeInternetGateways and DescribeNatGateways refuse a filter name they do not serve, and
 * a name they do serve narrows the answer.
 *
 * <p>The matchers answered true for a name they did not evaluate, so a lookup of a route table by the destination or
 * the target of one of its routes returned every route table of the account instead of the ones asked for.
 */
@QuarkusTest
class Ec2DescribeRoutingUnknownFilterIntegrationTest {

    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=test/20261222/us-east-1/ec2/aws4_request";

    private static ValidatableResponse describe(String action, String filterName, String value) {
        return given()
            .formParam("Action", action)
            .formParam("Filter.1.Name", filterName)
            .formParam("Filter.1.Value.1", value)
            .header("Authorization", AUTH_HEADER)
        .when().post("/").then();
    }

    private static ValidatableResponse describeRouteTables(String vpcId, String filterName, String value) {
        return given()
            .formParam("Action", "DescribeRouteTables")
            .formParam("Filter.1.Name", "vpc-id")
            .formParam("Filter.1.Value.1", vpcId)
            .formParam("Filter.2.Name", filterName)
            .formParam("Filter.2.Value.1", value)
            .header("Authorization", AUTH_HEADER)
        .when().post("/").then();
    }

    private static String create(String action, String path, String... params) {
        RequestSpecification request = given().formParam("Action", action)
            .header("Authorization", AUTH_HEADER);
        for (int i = 0; i < params.length; i += 2) {
            request = request.formParam(params[i], params[i + 1]);
        }
        return request.when().post("/").then().statusCode(200).extract().path(path);
    }

    private static void call(String action, String... params) {
        RequestSpecification request = given().formParam("Action", action)
            .header("Authorization", AUTH_HEADER);
        for (int i = 0; i < params.length; i += 2) {
            request = request.formParam(params[i], params[i + 1]);
        }
        request.when().post("/").then().statusCode(200);
    }

    @Test
    void anUnknownFilterNameIsRefusedByEachCall() {
        for (String action : new String[] {"DescribeRouteTables", "DescribeInternetGateways", "DescribeNatGateways"}) {
            describe(action, "not-a-filter", "anything")
                .statusCode(400)
                .body(containsString("InvalidParameterValue"))
                .body(containsString("not-a-filter"));
        }
    }

    @Test
    void theRouteFiltersNarrowRatherThanMatchingEveryRouteTable() {
        String vpcId = create("CreateVpc", "CreateVpcResponse.vpc.vpcId", "CidrBlock", "10.93.0.0/16");
        String igwId = create("CreateInternetGateway",
                "CreateInternetGatewayResponse.internetGateway.internetGatewayId");
        call("AttachInternetGateway", "InternetGatewayId", igwId, "VpcId", vpcId);
        String routeTableId = create("CreateRouteTable", "CreateRouteTableResponse.routeTable.routeTableId",
                "VpcId", vpcId);
        try {
            call("CreateRoute", "RouteTableId", routeTableId, "DestinationCidrBlock", "198.51.100.0/24",
                    "GatewayId", igwId);

            describeRouteTables(vpcId, "route.destination-cidr-block", "203.0.113.0/24")
                .statusCode(200).body(not(containsString(routeTableId)));
            describeRouteTables(vpcId, "route.destination-cidr-block", "198.51.100.0/24")
                .statusCode(200).body(containsString(routeTableId));
            describeRouteTables(vpcId, "route.gateway-id", "igw-0123456789abcdef0")
                .statusCode(200).body(not(containsString(routeTableId)));
            describeRouteTables(vpcId, "route.gateway-id", igwId)
                .statusCode(200).body(containsString(routeTableId));
            describeRouteTables(vpcId, "route.origin", "CreateRoute")
                .statusCode(200).body(containsString(routeTableId));
            describeRouteTables(vpcId, "route.nat-gateway-id", "nat-0123456789abcdef0")
                .statusCode(200).body(not(containsString(routeTableId)));
            describeRouteTables(vpcId, "owner-id", "999999999999")
                .statusCode(200).body(not(containsString(routeTableId)));

            describe("DescribeInternetGateways", "attachment.state", "attaching")
                .statusCode(200).body(not(containsString(igwId)));
            describe("DescribeInternetGateways", "attachment.state", "available")
                .statusCode(200).body(containsString(igwId));
        } finally {
            call("DeleteRouteTable", "RouteTableId", routeTableId);
            call("DetachInternetGateway", "InternetGatewayId", igwId, "VpcId", vpcId);
            call("DeleteInternetGateway", "InternetGatewayId", igwId);
            call("DeleteVpc", "VpcId", vpcId);
        }
    }
}
