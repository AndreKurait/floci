package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * The transit gateway describes refuse a filter name they do not serve, and a name they do serve narrows the answer.
 *
 * <p>The matchers answered true for a name they did not evaluate, so a lookup of an attachment by its route table
 * association, or of a gateway by whether it associates attachments by default, returned every resource of the account
 * instead of the ones asked for.
 */
@QuarkusTest
class Ec2DescribeTransitGatewaysFilterIntegrationTest {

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

    private static ValidatableResponse describeIn(String action, String gatewayId, String filterName, String value) {
        return given()
            .formParam("Action", action)
            .formParam("Filter.1.Name", "transit-gateway-id")
            .formParam("Filter.1.Value.1", gatewayId)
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
        for (String action : new String[] {
                "DescribeTransitGateways", "DescribeTransitGatewayVpcAttachments", "DescribeTransitGatewayAttachments",
                "DescribeTransitGatewayPeeringAttachments", "DescribeTransitGatewayRouteTables"}) {
            describe(action, "not-a-filter", "anything")
                .statusCode(400)
                .body(containsString("InvalidParameterValue"))
                .body(containsString("not-a-filter"));
        }
    }

    @Test
    void theVpcAttachmentCallRefusesTheAssociationFilterOnlyTheResourceAgnosticCallTakes() {
        describe("DescribeTransitGatewayVpcAttachments", "association.state", "associated")
            .statusCode(400)
            .body(containsString("InvalidParameterValue"))
            .body(containsString("association.state"));
        describe("DescribeTransitGatewayAttachments", "association.state", "associated").statusCode(200);
    }

    @Test
    void theAssociationAndOwnerFiltersNarrowRatherThanMatchingEveryAttachment() {
        String gatewayId = create("CreateTransitGateway", "CreateTransitGatewayResponse.transitGateway.transitGatewayId",
                "Description", "filter host");
        String vpcId = create("CreateVpc", "CreateVpcResponse.vpc.vpcId", "CidrBlock", "10.98.0.0/16");
        String subnetId = create("CreateSubnet", "CreateSubnetResponse.subnet.subnetId", "VpcId", vpcId,
                "CidrBlock", "10.98.1.0/24", "AvailabilityZone", "us-east-1a");
        String attachmentId = create("CreateTransitGatewayVpcAttachment",
                "CreateTransitGatewayVpcAttachmentResponse.transitGatewayVpcAttachment.transitGatewayAttachmentId",
                "TransitGatewayId", gatewayId, "VpcId", vpcId, "SubnetIds.1", subnetId);
        try {
            describeIn("DescribeTransitGatewayAttachments", gatewayId, "association.state", "associated")
                .statusCode(200).body(containsString(attachmentId));
            describeIn("DescribeTransitGatewayAttachments", gatewayId, "association.state", "disassociated")
                .statusCode(200).body(not(containsString(attachmentId)));
            describeIn("DescribeTransitGatewayAttachments", gatewayId, "association.transit-gateway-route-table-id",
                    "tgw-rtb-0000000000000000a")
                .statusCode(200).body(not(containsString(attachmentId)));
            describeIn("DescribeTransitGatewayAttachments", gatewayId, "resource-owner-id", "999999999999")
                .statusCode(200).body(not(containsString(attachmentId)));
            describeIn("DescribeTransitGatewayAttachments", gatewayId, "transit-gateway-owner-id", "999999999999")
                .statusCode(200).body(not(containsString(attachmentId)));
            describeIn("DescribeTransitGatewayAttachments", gatewayId, "resource-owner-id", "000000000000")
                .statusCode(200).body(containsString(attachmentId));
        } finally {
            call("DeleteTransitGatewayVpcAttachment", "TransitGatewayAttachmentId", attachmentId);
            call("DeleteTransitGateway", "TransitGatewayId", gatewayId);
            call("DeleteSubnet", "SubnetId", subnetId);
            call("DeleteVpc", "VpcId", vpcId);
        }
    }

    @Test
    void theOptionFiltersNarrowRatherThanMatchingEveryGateway() {
        String gatewayId = create("CreateTransitGateway", "CreateTransitGatewayResponse.transitGateway.transitGatewayId",
                "Description", "option host");
        try {
            describe("DescribeTransitGateways", "options.default-route-table-association", "enable")
                .statusCode(200).body(containsString(gatewayId));
            describe("DescribeTransitGateways", "options.default-route-table-association", "disable")
                .statusCode(200).body(not(containsString(gatewayId)));
            describe("DescribeTransitGateways", "options.default-route-table-propagation", "disable")
                .statusCode(200).body(not(containsString(gatewayId)));
            describe("DescribeTransitGateways", "options.auto-accept-shared-attachments", "disable")
                .statusCode(200).body(containsString(gatewayId));
            describe("DescribeTransitGateways", "options.auto-accept-shared-attachments", "enable")
                .statusCode(200).body(not(containsString(gatewayId)));
        } finally {
            call("DeleteTransitGateway", "TransitGatewayId", gatewayId);
        }
    }

    @Test
    void theDefaultRouteTableFiltersNarrowRatherThanMatchingEveryRouteTable() {
        String gatewayId = create("CreateTransitGateway", "CreateTransitGatewayResponse.transitGateway.transitGatewayId",
                "Description", "table host");
        String customTableId = create("CreateTransitGatewayRouteTable",
                "CreateTransitGatewayRouteTableResponse.transitGatewayRouteTable.transitGatewayRouteTableId",
                "TransitGatewayId", gatewayId);
        try {
            describeIn("DescribeTransitGatewayRouteTables", gatewayId, "default-association-route-table", "false")
                .statusCode(200).body(containsString(customTableId));
            describeIn("DescribeTransitGatewayRouteTables", gatewayId, "default-association-route-table", "true")
                .statusCode(200).body(not(containsString(customTableId)));
            describeIn("DescribeTransitGatewayRouteTables", gatewayId, "default-propagation-route-table", "true")
                .statusCode(200).body(not(containsString(customTableId)));
        } finally {
            call("DeleteTransitGatewayRouteTable", "TransitGatewayRouteTableId", customTableId);
            call("DeleteTransitGateway", "TransitGatewayId", gatewayId);
        }
    }
}
