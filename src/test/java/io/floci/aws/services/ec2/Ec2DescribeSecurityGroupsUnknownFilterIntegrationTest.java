package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * DescribeSecurityGroups and GetSecurityGroupsForVpc refuse a filter name they do not serve, and a rule or owner
 * filter narrows the answer.
 *
 * <p>The matcher answered true for a name it did not recognise, so a filter on a rule's port, source or protocol, or
 * on the owner, returned every group of the VPC instead of the ones asked for.
 */
@QuarkusTest
class Ec2DescribeSecurityGroupsUnknownFilterIntegrationTest {

    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=test/20261222/us-east-1/ec2/aws4_request";

    private static ValidatableResponse describeGroups(String vpcId, String filterName, String value) {
        return given()
            .formParam("Action", "DescribeSecurityGroups")
            .formParam("Filter.1.Name", "vpc-id")
            .formParam("Filter.1.Value.1", vpcId)
            .formParam("Filter.2.Name", filterName)
            .formParam("Filter.2.Value.1", value)
            .header("Authorization", AUTH_HEADER)
        .when().post("/").then();
    }

    private static ValidatableResponse groupsForVpc(String vpcId, String filterName, String value) {
        return given()
            .formParam("Action", "GetSecurityGroupsForVpc")
            .formParam("VpcId", vpcId)
            .formParam("Filter.1.Name", filterName)
            .formParam("Filter.1.Value.1", value)
            .header("Authorization", AUTH_HEADER)
        .when().post("/").then();
    }

    private static String createGroup(String name, String vpcId) {
        return given()
            .formParam("Action", "CreateSecurityGroup")
            .formParam("GroupName", name)
            .formParam("GroupDescription", name)
            .formParam("VpcId", vpcId)
            .header("Authorization", AUTH_HEADER)
        .when().post("/").then().statusCode(200)
            .extract().path("CreateSecurityGroupResponse.groupId");
    }

    private static void authorizeIngress(String groupId, String protocol, String port, String cidr) {
        given()
            .formParam("Action", "AuthorizeSecurityGroupIngress")
            .formParam("GroupId", groupId)
            .formParam("IpPermissions.1.IpProtocol", protocol)
            .formParam("IpPermissions.1.FromPort", port)
            .formParam("IpPermissions.1.ToPort", port)
            .formParam("IpPermissions.1.IpRanges.1.CidrIp", cidr)
            .header("Authorization", AUTH_HEADER)
        .when().post("/").then().statusCode(200);
    }

    @Test
    void anUnknownFilterNameIsRefused() {
        describeGroups("vpc-12345678", "not-a-filter", "anything")
            .statusCode(400)
            .body(containsString("InvalidParameterValue"))
            .body(containsString("not-a-filter"));
    }

    @Test
    void getSecurityGroupsForVpcRefusesAnUnknownFilterName() {
        String vpcId = given()
            .formParam("Action", "CreateVpc").formParam("CidrBlock", "10.94.0.0/16")
            .header("Authorization", AUTH_HEADER)
        .when().post("/").then().statusCode(200)
            .extract().path("CreateVpcResponse.vpc.vpcId");

        groupsForVpc(vpcId, "not-a-filter", "anything")
            .statusCode(400)
            .body(containsString("InvalidParameterValue"))
            .body(containsString("not-a-filter"));
    }

    @Test
    void theRuleAndOwnerFiltersNarrowRatherThanMatchingEveryGroup() {
        String vpcId = given()
            .formParam("Action", "CreateVpc").formParam("CidrBlock", "10.95.0.0/16")
            .header("Authorization", AUTH_HEADER)
        .when().post("/").then().statusCode(200)
            .extract().path("CreateVpcResponse.vpc.vpcId");
        String web = createGroup("web-tier", vpcId);
        String db = createGroup("db-tier", vpcId);
        authorizeIngress(web, "tcp", "4431", "10.95.0.0/16");
        authorizeIngress(db, "udp", "5300", "10.95.1.0/24");

        describeGroups(vpcId, "ip-permission.from-port", "4431")
            .statusCode(200).body(containsString(web)).body(not(containsString(db)));
        describeGroups(vpcId, "ip-permission.protocol", "udp")
            .statusCode(200).body(containsString(db)).body(not(containsString(web)));
        describeGroups(vpcId, "ip-permission.cidr", "10.95.1.0/24")
            .statusCode(200).body(containsString(db)).body(not(containsString(web)));
        describeGroups(vpcId, "ip-permission.to-port", "9")
            .statusCode(200).body(not(containsString(web))).body(not(containsString(db)));
        describeGroups(vpcId, "egress.ip-permission.from-port", "4431")
            .statusCode(200).body(not(containsString(web))).body(not(containsString(db)));
        describeGroups(vpcId, "owner-id", "999999999999")
            .statusCode(200).body(not(containsString(web))).body(not(containsString(db)));
        groupsForVpc(vpcId, "primary-vpc-id", vpcId)
            .statusCode(200).body(containsString(web)).body(containsString(db));
        groupsForVpc(vpcId, "primary-vpc-id", "vpc-0000000000000dead")
            .statusCode(200).body(not(containsString(web))).body(not(containsString(db)));
        groupsForVpc(vpcId, "group-name", "db-tier")
            .statusCode(200).body(containsString(db)).body(not(containsString(web)));
    }
}
