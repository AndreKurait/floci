package io.floci.aws.services.ec2;

import io.floci.aws.testing.QueryRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * AssociateRouteTable refuses a subnet from another VPC and one that has a route table of its own, and
 * DisassociateRouteTable refuses the main association.
 */
@QuarkusTest
class Ec2RouteTableAssociationChecksIntegrationTest {

    private static XmlPath call(int status, String... params) {
        return QueryRequests.request("test", "ec2", params[0], Arrays.copyOfRange(params, 1, params.length))
                .post("/").then().statusCode(status).extract().xmlPath();
    }

    @Test
    void crossVpcAssociationRejected() {
        String vpcA = call(200, "CreateVpc", "CidrBlock", "10.201.0.0/16").getString("CreateVpcResponse.vpc.vpcId");
        String vpcB = call(200, "CreateVpc", "CidrBlock", "10.202.0.0/16").getString("CreateVpcResponse.vpc.vpcId");
        String subnetA = call(200, "CreateSubnet", "VpcId", vpcA, "CidrBlock", "10.201.1.0/24")
                .getString("CreateSubnetResponse.subnet.subnetId");
        String subnetB = call(200, "CreateSubnet", "VpcId", vpcB, "CidrBlock", "10.202.1.0/24")
                .getString("CreateSubnetResponse.subnet.subnetId");
        String rtb = call(200, "CreateRouteTable", "VpcId", vpcA)
                .getString("CreateRouteTableResponse.routeTable.routeTableId");

        call(200, "AssociateRouteTable", "RouteTableId", rtb, "SubnetId", subnetA);
        XmlPath err = call(400, "AssociateRouteTable", "RouteTableId", rtb, "SubnetId", subnetB);
        assertEquals("InvalidParameterValue", err.getString("Response.Errors.Error.Code"));
        assertEquals("route table " + rtb + " and subnet " + subnetB + " belong to different networks",
                err.getString("Response.Errors.Error.Message"));
        // read back: only the same-VPC association exists
        XmlPath rt = call(200, "DescribeRouteTables", "RouteTableId.1", rtb);
        assertEquals(subnetA,
                rt.getString("DescribeRouteTablesResponse.routeTableSet.item.associationSet.item.subnetId"));
    }

    /**
     * As recorded from AWS:
     * https://github.com/aws/aws-emulator-evaluation-suite/blob/f50b34c641b6bf6672ece25e44e6ac269475d276/behavioral/ec2/check_associate_route_table_subnet_already_explicitly_associated_rejected.py
     * and check_associate_route_table_same_table_again_for_subnet_returns_existing_association.py beside it.
     */
    @Test
    void aSubnetHasOneRouteTableOfItsOwn() {
        String vpc = call(200, "CreateVpc", "CidrBlock", "10.207.0.0/16").getString("CreateVpcResponse.vpc.vpcId");
        String subnet = call(200, "CreateSubnet", "VpcId", vpc, "CidrBlock", "10.207.1.0/24")
                .getString("CreateSubnetResponse.subnet.subnetId");
        String first = call(200, "CreateRouteTable", "VpcId", vpc)
                .getString("CreateRouteTableResponse.routeTable.routeTableId");
        String second = call(200, "CreateRouteTable", "VpcId", vpc)
                .getString("CreateRouteTableResponse.routeTable.routeTableId");
        String held = associate(first, subnet);

        XmlPath refused = call(400, "AssociateRouteTable", "RouteTableId", second, "SubnetId", subnet);
        assertEquals("Resource.AlreadyAssociated", refused.getString("Response.Errors.Error.Code"));
        assertEquals("the specified association for route table " + second + " conflicts with an existing association",
                refused.getString("Response.Errors.Error.Message"));
        assertEquals(held, associate(first, subnet), "the table it has already");
        assertEquals(first + held, tablesOf(subnet));

        String moved = call(200, "ReplaceRouteTableAssociation", "AssociationId", held, "RouteTableId", second)
                .getString("ReplaceRouteTableAssociationResponse.newAssociationId");
        assertEquals(second + moved, tablesOf(subnet));
        call(200, "DisassociateRouteTable", "AssociationId", moved);
        assertEquals(first + associate(first, subnet), tablesOf(subnet));
    }

    private static String associate(String table, String subnet) {
        return call(200, "AssociateRouteTable", "RouteTableId", table, "SubnetId", subnet)
                .getString("AssociateRouteTableResponse.associationId");
    }

    /** Of the route tables associated with the subnet, their ids and those of all their associations. */
    private static String tablesOf(String subnet) {
        XmlPath tables = call(200, "DescribeRouteTables", "Filter.1.Name", "association.subnet-id",
                "Filter.1.Value.1", subnet);
        return tables.getString("DescribeRouteTablesResponse.routeTableSet.item.routeTableId")
                + tables.getString("DescribeRouteTablesResponse.routeTableSet.item.associationSet.item"
                        + ".routeTableAssociationId");
    }

    @Test
    void crossVpcAssociationRefusalPrecedesDryRun() {
        String vpcA = call(200, "CreateVpc", "CidrBlock", "10.205.0.0/16").getString("CreateVpcResponse.vpc.vpcId");
        String vpcB = call(200, "CreateVpc", "CidrBlock", "10.206.0.0/16").getString("CreateVpcResponse.vpc.vpcId");
        String subnetB = call(200, "CreateSubnet", "VpcId", vpcB, "CidrBlock", "10.206.1.0/24")
                .getString("CreateSubnetResponse.subnet.subnetId");
        String rtb = call(200, "CreateRouteTable", "VpcId", vpcA)
                .getString("CreateRouteTableResponse.routeTable.routeTableId");

        XmlPath err = call(400, "AssociateRouteTable", "RouteTableId", rtb, "SubnetId", subnetB, "DryRun", "true");
        assertEquals("InvalidParameterValue", err.getString("Response.Errors.Error.Code"));
        assertEquals("route table " + rtb + " and subnet " + subnetB + " belong to different networks",
                err.getString("Response.Errors.Error.Message"));
        // read back: the dry run created nothing
        XmlPath rt = call(200, "DescribeRouteTables", "RouteTableId.1", rtb);
        assertEquals("", rt.getString("DescribeRouteTablesResponse.routeTableSet.item.associationSet.item.subnetId"));
    }

    @Test
    void mainAssociationCannotBeDisassociated() {
        String vpc = call(200, "CreateVpc", "CidrBlock", "10.203.0.0/16").getString("CreateVpcResponse.vpc.vpcId");
        String mainAssoc = call(200, "DescribeRouteTables", "Filter.1.Name", "vpc-id", "Filter.1.Value.1", vpc,
                "Filter.2.Name", "association.main", "Filter.2.Value.1", "true")
                .getString("DescribeRouteTablesResponse.routeTableSet.item.associationSet.item.routeTableAssociationId");
        XmlPath err = call(400, "DisassociateRouteTable", "AssociationId", mainAssoc);
        assertEquals("InvalidParameterValue", err.getString("Response.Errors.Error.Code"));
        assertEquals("cannot disassociate the main route table association " + mainAssoc,
                err.getString("Response.Errors.Error.Message"));
        // read back: the main association is still there
        assertEquals(mainAssoc, call(200, "DescribeRouteTables", "Filter.1.Name", "vpc-id", "Filter.1.Value.1", vpc,
                "Filter.2.Name", "association.main", "Filter.2.Value.1", "true")
                .getString("DescribeRouteTablesResponse.routeTableSet.item.associationSet.item.routeTableAssociationId"));
    }

    @Test
    void mainAssociationRefusalPrecedesDryRun() {
        String vpc = call(200, "CreateVpc", "CidrBlock", "10.204.0.0/16").getString("CreateVpcResponse.vpc.vpcId");
        String mainAssoc = call(200, "DescribeRouteTables", "Filter.1.Name", "vpc-id", "Filter.1.Value.1", vpc,
                "Filter.2.Name", "association.main", "Filter.2.Value.1", "true")
                .getString("DescribeRouteTablesResponse.routeTableSet.item.associationSet.item.routeTableAssociationId");
        XmlPath err = call(400, "DisassociateRouteTable", "AssociationId", mainAssoc, "DryRun", "true");
        assertEquals("InvalidParameterValue", err.getString("Response.Errors.Error.Code"));
    }
}
