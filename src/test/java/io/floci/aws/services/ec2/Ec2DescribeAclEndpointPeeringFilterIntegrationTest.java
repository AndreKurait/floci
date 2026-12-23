package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * DescribeNetworkAcls, DescribeVpcEndpoints and DescribeVpcPeeringConnections refuse a filter name they do not serve,
 * and a name they do serve narrows the answer.
 *
 * <p>The matchers answered true for a name they did not evaluate, so a lookup of a network ACL by one of its entries,
 * of an endpoint by its address type or of a peering connection by the CIDR block of a VPC returned every resource of
 * the account instead of the ones asked for.
 */
@QuarkusTest
class Ec2DescribeAclEndpointPeeringFilterIntegrationTest {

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

    private static ValidatableResponse describeIn(String action, String vpcFilterName, String vpcId,
                                                  String filterName, String value) {
        return given()
            .formParam("Action", action)
            .formParam("Filter.1.Name", vpcFilterName)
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
        for (String action : new String[] {
                "DescribeNetworkAcls", "DescribeVpcEndpoints", "DescribeVpcPeeringConnections"}) {
            describe(action, "not-a-filter", "anything")
                .statusCode(400)
                .body(containsString("InvalidParameterValue"))
                .body(containsString("not-a-filter"));
        }
    }

    @Test
    void theEntryAndTagFiltersNarrowRatherThanMatchingEveryNetworkAcl() {
        String vpcId = create("CreateVpc", "CreateVpcResponse.vpc.vpcId", "CidrBlock", "10.94.0.0/16");
        String aclId = create("CreateNetworkAcl", "CreateNetworkAclResponse.networkAcl.networkAclId", "VpcId", vpcId);
        try {
            call("CreateNetworkAclEntry", "NetworkAclId", aclId, "RuleNumber", "100", "Protocol", "6",
                    "RuleAction", "allow", "Egress", "false", "CidrBlock", "198.51.100.0/24",
                    "PortRange.From", "8080", "PortRange.To", "8081");
            call("CreateTags", "ResourceId.1", aclId, "Tag.1.Key", "Name", "Tag.1.Value", "edge");

            describeIn("DescribeNetworkAcls", "vpc-id", vpcId, "entry.cidr", "203.0.113.0/24")
                .statusCode(200).body(not(containsString(aclId)));
            describeIn("DescribeNetworkAcls", "vpc-id", vpcId, "entry.cidr", "198.51.100.0/24")
                .statusCode(200).body(containsString(aclId));
            describeIn("DescribeNetworkAcls", "vpc-id", vpcId, "entry.port-range.from", "8080")
                .statusCode(200).body(containsString(aclId));
            describeIn("DescribeNetworkAcls", "vpc-id", vpcId, "entry.port-range.from", "22")
                .statusCode(200).body(not(containsString(aclId)));
            describeIn("DescribeNetworkAcls", "vpc-id", vpcId, "entry.protocol", "tcp")
                .statusCode(200).body(containsString(aclId));
            describeIn("DescribeNetworkAcls", "vpc-id", vpcId, "entry.protocol", "udp")
                .statusCode(200).body(not(containsString(aclId)));
            describeIn("DescribeNetworkAcls", "vpc-id", vpcId, "tag:Name", "edge")
                .statusCode(200).body(containsString(aclId));
            describeIn("DescribeNetworkAcls", "vpc-id", vpcId, "tag:Name", "core")
                .statusCode(200).body(not(containsString(aclId)));
            describeIn("DescribeNetworkAcls", "vpc-id", vpcId, "owner-id", "999999999999")
                .statusCode(200).body(not(containsString(aclId)));
        } finally {
            call("DeleteNetworkAcl", "NetworkAclId", aclId);
            call("DeleteVpc", "VpcId", vpcId);
        }
    }

    @Test
    void theAddressTypeFilterNarrowsRatherThanMatchingEveryEndpoint() {
        String vpcId = create("CreateVpc", "CreateVpcResponse.vpc.vpcId", "CidrBlock", "10.95.0.0/16");
        String endpointId = create("CreateVpcEndpoint", "CreateVpcEndpointResponse.vpcEndpoint.vpcEndpointId",
                "VpcId", vpcId, "ServiceName", "com.amazonaws.us-east-1.s3");
        try {
            describeIn("DescribeVpcEndpoints", "vpc-id", vpcId, "ip-address-type", "ipv4")
                .statusCode(200).body(containsString(endpointId));
            describeIn("DescribeVpcEndpoints", "vpc-id", vpcId, "ip-address-type", "dualstack")
                .statusCode(200).body(not(containsString(endpointId)));
            describeIn("DescribeVpcEndpoints", "vpc-id", vpcId, "service-region", "us-east-1")
                .statusCode(200).body(not(containsString(endpointId)));
        } finally {
            call("DeleteVpcEndpoints", "VpcEndpointId.1", endpointId);
            call("DeleteVpc", "VpcId", vpcId);
        }
    }

    @Test
    void theCidrBlockFiltersNarrowRatherThanMatchingEveryPeeringConnection() {
        String requesterId = create("CreateVpc", "CreateVpcResponse.vpc.vpcId", "CidrBlock", "10.96.0.0/16");
        String accepterId = create("CreateVpc", "CreateVpcResponse.vpc.vpcId", "CidrBlock", "10.97.0.0/16");
        String peeringId = create("CreateVpcPeeringConnection",
                "CreateVpcPeeringConnectionResponse.vpcPeeringConnection.vpcPeeringConnectionId",
                "VpcId", requesterId, "PeerVpcId", accepterId);
        try {
            describe("DescribeVpcPeeringConnections", "requester-vpc-info.cidr-block", "10.96.0.0/16")
                .statusCode(200).body(containsString(peeringId));
            describe("DescribeVpcPeeringConnections", "requester-vpc-info.cidr-block", "10.97.0.0/16")
                .statusCode(200).body(not(containsString(peeringId)));
            describe("DescribeVpcPeeringConnections", "accepter-vpc-info.cidr-block", "10.97.0.0/16")
                .statusCode(200).body(containsString(peeringId));
            describe("DescribeVpcPeeringConnections", "accepter-vpc-info.cidr-block", "10.96.0.0/16")
                .statusCode(200).body(not(containsString(peeringId)));
            describe("DescribeVpcPeeringConnections", "status-message", "Pending Acceptance by *")
                .statusCode(200).body(containsString(peeringId));
            describe("DescribeVpcPeeringConnections", "status-message", "Active")
                .statusCode(200).body(not(containsString(peeringId)));
        } finally {
            call("DeleteVpcPeeringConnection", "VpcPeeringConnectionId", peeringId);
            call("DeleteVpc", "VpcId", requesterId);
            call("DeleteVpc", "VpcId", accepterId);
        }
    }
}
