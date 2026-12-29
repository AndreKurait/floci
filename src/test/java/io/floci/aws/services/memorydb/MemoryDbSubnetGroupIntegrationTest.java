package io.floci.aws.services.memorydb;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItems;

/** The subnet group operations over JSON 1.1, and clusters in a group, which mock mode makes without a container. */
@QuarkusTest
@TestProfile(MemoryDbSubnetGroupIntegrationTest.MockMode.class)
class MemoryDbSubnetGroupIntegrationTest {

    public static class MockMode implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.memorydb.mock", "true");
        }
    }

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aGroupHoldsItsClustersUntilTheyAreDeleted() {
        String vpc = ec2("CreateVpc", "CidrBlock", "10.71.0.0/16").extract().path("CreateVpcResponse.vpc.vpcId");
        String subnet = ec2("CreateSubnet", "VpcId", vpc, "CidrBlock", "10.71.1.0/24", "AvailabilityZone", "us-east-1a")
                .extract().path("CreateSubnetResponse.subnet.subnetId");

        String arn = memorydb("CreateSubnetGroup", """
                {"SubnetGroupName":"It-Orders","Description":"Testing","SubnetIds":["%s"],
                 "Tags":[{"Key":"team","Value":"a"}]}
                """.formatted(subnet))
                .statusCode(200)
                .body("SubnetGroup.Name", equalTo("it-orders"))
                .body("SubnetGroup.Description", equalTo("Testing"))
                .body("SubnetGroup.VpcId", equalTo(vpc))
                .body("SubnetGroup.Subnets[0].Identifier", equalTo(subnet))
                .body("SubnetGroup.Subnets[0].AvailabilityZone.Name", equalTo("us-east-1a"))
                .body("SubnetGroup.ARN", equalTo("arn:aws:memorydb:us-east-1:000000000000:subnetgroup/it-orders"))
                .extract().path("SubnetGroup.ARN");
        memorydb("DescribeSubnetGroups", "{}").statusCode(200)
                .body("SubnetGroups.Name", hasItems("default", "it-orders"));
        memorydb("UpdateSubnetGroup", "{\"SubnetGroupName\":\"it-orders\",\"Description\":\"Changed\"}").statusCode(200)
                .body("SubnetGroup.Description", equalTo("Changed"))
                .body("SubnetGroup.Subnets.Identifier", equalTo(List.of(subnet)));

        memorydb("TagResource", "{\"ResourceArn\":\"" + arn + "\",\"Tags\":[{\"Key\":\"env\",\"Value\":\"dev\"}]}")
                .statusCode(200).body("TagList.Key", equalTo(List.of("team", "env")));
        memorydb("UntagResource", "{\"ResourceArn\":\"" + arn + "\",\"TagKeys\":[\"team\"]}").statusCode(200);
        memorydb("ListTags", "{\"ResourceArn\":\"" + arn + "\"}").statusCode(200)
                .body("TagList.Key", equalTo(List.of("env")));

        memorydb("CreateCluster", """
                {"ClusterName":"it-lost","NodeType":"db.t4g.small","ACLName":"open-access","SubnetGroupName":"it-gone"}
                """).statusCode(400).body("__type", equalTo("InvalidParameterCombinationException"));
        memorydb("CreateCluster", """
                {"ClusterName":"it-plain","NodeType":"db.t4g.small","ACLName":"open-access"}
                """).statusCode(200).body("Cluster.SubnetGroupName", equalTo("default"));
        memorydb("CreateCluster", """
                {"ClusterName":"it-placed","NodeType":"db.t4g.small","ACLName":"open-access",
                 "SubnetGroupName":"IT-ORDERS"}
                """).statusCode(200).body("Cluster.SubnetGroupName", equalTo("it-orders"));

        memorydb("DeleteSubnetGroup", "{\"SubnetGroupName\":\"it-orders\"}").statusCode(400)
                .body("__type", equalTo("SubnetGroupInUseFault"));
        memorydb("DeleteCluster", "{\"ClusterName\":\"it-placed\"}").statusCode(200);
        memorydb("DeleteCluster", "{\"ClusterName\":\"it-plain\"}").statusCode(200);
        memorydb("DeleteSubnetGroup", "{\"SubnetGroupName\":\"it-orders\"}").statusCode(200)
                .body("SubnetGroup.Name", equalTo("it-orders"));
        memorydb("DescribeSubnetGroups", "{\"SubnetGroupName\":\"it-orders\"}").statusCode(400)
                .body("__type", equalTo("SubnetGroupNotFoundFault"));
        memorydb("ListTags", "{\"ResourceArn\":\"" + arn + "\"}").statusCode(400)
                .body("__type", equalTo("SubnetGroupNotFoundFault"))
                .body("message", equalTo("it-orders is not present"));
    }

    private static ValidatableResponse memorydb(String action, String body) {
        return given()
                .header("Authorization",
                        "AWS4-HMAC-SHA256 Credential=test/20260412/us-east-1/memorydb/aws4_request")
                .header("X-Amz-Target", "AmazonMemoryDB." + action)
                .contentType("application/x-amz-json-1.1")
                .body(body)
                .post("/").then();
    }

    private static ValidatableResponse ec2(String action, String... parameters) {
        RequestSpecification request = given()
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=test/20260412/us-east-1/ec2/aws4_request")
                .formParam("Action", action);
        for (int i = 0; i < parameters.length; i += 2) {
            request.formParam(parameters[i], parameters[i + 1]);
        }
        return request.post("/").then().statusCode(200);
    }
}
