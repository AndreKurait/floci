package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.NetworkAcl;
import software.amazon.awssdk.services.ec2.model.NetworkAclAssociation;

import java.time.Duration;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * End-to-end check that CloudFormation provisions the network ACL family
 * (issue #2000): a custom ACL with an entry, and a subnet moved onto it via
 * SubnetNetworkAclAssociation. Metadata-only — Docker-free.
 */
@QuarkusTest
class CloudFormationNetworkAclIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";
    private static final String EC2_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/ec2/aws4_request";

    @RegisterExtension
    final CfnTestStack moving = new CfnTestStack("cfn-nacl-move");

    @Test
    void aclEntryAndSubnetAssociationProvision() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-nacl-stack-" + suffix;

        String template = """
                {
                  "Resources": {
                    "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.70.0.0/16"}},
                    "Subnet": {
                      "Type": "AWS::EC2::Subnet",
                      "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.70.1.0/24"}
                    },
                    "Acl": {"Type": "AWS::EC2::NetworkAcl", "Properties": {"VpcId": {"Ref": "Vpc"}}},
                    "DenyAllInbound": {
                      "Type": "AWS::EC2::NetworkAclEntry",
                      "Properties": {
                        "NetworkAclId": {"Ref": "Acl"},
                        "RuleNumber": 100,
                        "Protocol": "6",
                        "RuleAction": "deny",
                        "CidrBlock": "0.0.0.0/0",
                        "PortRange": {"From": 22, "To": 22}
                      }
                    },
                    "Assoc": {
                      "Type": "AWS::EC2::SubnetNetworkAclAssociation",
                      "Properties": {
                        "SubnetId": {"Ref": "Subnet"},
                        "NetworkAclId": {"Ref": "Acl"}
                      }
                    }
                  },
                  "Outputs": {
                    "AclId": {"Value": {"Ref": "Acl"}},
                    "SubnetId": {"Value": {"Ref": "Subnet"}}
                  }
                }
                """;

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        XmlPath stack = given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"))
            .extract().xmlPath();

        String outputs = "DescribeStacksResponse.DescribeStacksResult.Stacks.member.Outputs.member";
        String aclId = stack.getString(outputs + ".find { it.OutputKey == 'AclId' }.OutputValue");
        String subnetId = stack.getString(outputs + ".find { it.OutputKey == 'SubnetId' }.OutputValue");

        // The custom ACL carries the deny entry and the subnet's association.
        describeNetworkAcl(aclId)
            .body("DescribeNetworkAclsResponse.networkAclSet.item[0].networkAclId", equalTo(aclId))
            .body(containsString("<ruleNumber>100</ruleNumber>"))
            .body(containsString("deny"))
            .body(containsString(subnetId));

        // Deleting the stack reverts the subnet to the default ACL and removes the custom one.
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DeleteStack")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        await("network ACL " + aclId + " to be deleted").atMost(Duration.ofSeconds(5))
                .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(50))
                .until(() -> describeNetworkAcl(aclId).extract().xmlPath()
                        .getList("DescribeNetworkAclsResponse.networkAclSet.item.networkAclId", String.class), empty());
    }

    /** An ACL with an entry and a subnet, all of them in {@code vpc}, beside two VPCs. */
    private static String aclIn(String vpc, String moreResources) {
        return """
                {
                  "Resources": {
                    "VpcA": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.71.0.0/16"}},
                    "VpcB": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.71.0.0/16"}},
                    "Subnet": {"Type": "AWS::EC2::Subnet",
                      "Properties": {"VpcId": {"Ref": "%1$s"}, "CidrBlock": "10.71.1.0/24"}},
                    "Acl": {"Type": "AWS::EC2::NetworkAcl", "Properties": {"VpcId": {"Ref": "%1$s"},
                      "Tags": [{"Key": "vpc", "Value": "%1$s"}]}},
                    "Entry": {"Type": "AWS::EC2::NetworkAclEntry", "Properties": {"NetworkAclId": {"Ref": "Acl"},
                      "RuleNumber": 100, "Protocol": "6", "RuleAction": "deny", "CidrBlock": "0.0.0.0/0",
                      "PortRange": {"From": 22, "To": 22}}},
                    "Assoc": {"Type": "AWS::EC2::SubnetNetworkAclAssociation",
                      "Properties": {"SubnetId": {"Ref": "Subnet"}, "NetworkAclId": {"Ref": "Acl"}}}%2$s
                  },
                  "Outputs": {
                    "Acl": {"Value": {"Ref": "Acl"}},
                    "Subnet": {"Value": {"Ref": "Subnet"}},
                    "Vpc": {"Value": {"Ref": "%1$s"}}
                  }
                }
                """.formatted(vpc, moreResources);
    }

    @Test
    void anotherVpcReplacesTheAclWithItsEntryAndSubnetAndAFailedUpdateKeepsThem() {
        Stack created = moving.create(aclIn("VpcA", ""));
        String old = CfnStackWaits.output(created, "Acl");

        Stack rolledBack = moving.update(aclIn("VpcB", CfnStackWaits.failingResourceAfter("Assoc")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(old, CfnStackWaits.output(rolledBack, "Acl"));
        assertHoldsSubnetAndEntry(rolledBack, "VpcA");

        Stack moved = moving.update(aclIn("VpcB", ""), "UPDATE_COMPLETE");
        assertNotEquals(old, CfnStackWaits.output(moved, "Acl"));
        assertHoldsSubnetAndEntry(moved, "VpcB");
        describeNetworkAcl(old).body("DescribeNetworkAclsResponse.networkAclSet.item.size()", equalTo(0));
    }

    /** The stack's ACL is the only one of its VPC beside the default one, and it has the stack's subnet and entry. */
    private void assertHoldsSubnetAndEntry(Stack stack, String tag) {
        List<NetworkAcl> acls = moving.client(Ec2Client.builder()).describeNetworkAcls(request -> request
                .filters(filter -> filter.name("vpc-id").values(CfnStackWaits.output(stack, "Vpc")),
                        filter -> filter.name("default").values("false"))).networkAcls();
        assertEquals(List.of(CfnStackWaits.output(stack, "Acl")),
                acls.stream().map(NetworkAcl::networkAclId).toList());
        NetworkAcl acl = acls.getFirst();
        assertEquals(List.of(CfnStackWaits.output(stack, "Subnet")),
                acl.associations().stream().map(NetworkAclAssociation::subnetId).toList());
        assertEquals(1, acl.entries().stream().filter(entry -> entry.ruleNumber() == 100).count());
        assertEquals(List.of(tag), acl.tags().stream().filter(t -> "vpc".equals(t.key())).map(t -> t.value()).toList());
    }

    private static ValidatableResponse describeNetworkAcl(String aclId) {
        return given()
            .formParam("Action", "DescribeNetworkAcls")
            .formParam("Filter.1.Name", "network-acl-id")
            .formParam("Filter.1.Value.1", aclId)
            .header("Authorization", EC2_AUTH)
        .when().post("/")
        .then().statusCode(200);
    }
}
