package io.floci.aws.services.ec2;

import io.floci.aws.testing.Ec2Requests;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * DescribeInstanceStatus and DescribeIamInstanceProfileAssociations over the wire: a filter name the API reference
 * does not list is refused with InvalidParameterValue, the documented names narrow the answer, and a filter that
 * names a value Floci does not report, or has no values, returns nothing instead of every row.
 */
@QuarkusTest
class Ec2DescribeInstanceStatusFilterIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "726800000001";
    private static final String STATUS = "DescribeInstanceStatusResponse.instanceStatusSet.item.instanceId";
    private static final String ASSOCIATIONS =
            "DescribeIamInstanceProfileAssociationsResponse.iamInstanceProfileAssociationSet.item";
    private static final String EC2_AUTH = "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/ec2/aws4_request";
    private static final String IAM_AUTH = "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/iam/aws4_request";

    private static String run() {
        return Ec2Requests.ec2("RunInstances", ACCOUNT, REGION)
                .formParam("ImageId", "ami-0abcdef1234567891").formParam("InstanceType", "t3.micro")
                .formParam("MinCount", "1").formParam("MaxCount", "1")
                .when().post("/").then().statusCode(200).extract().xmlPath()
                .getString("RunInstancesResponse.instancesSet.item[0].instanceId");
    }

    private static void terminate(String instanceId) {
        Ec2Requests.ec2("TerminateInstances", ACCOUNT, REGION).formParam("InstanceId.1", instanceId)
                .when().post("/").then().statusCode(200);
    }

    private static List<String> status(String name, String... values) {
        RequestSpecification request = Ec2Requests.ec2("DescribeInstanceStatus", ACCOUNT, REGION)
                .formParam("Filter.1.Name", name);
        for (int i = 0; i < values.length; i++) {
            request.formParam("Filter.1.Value." + (i + 1), values[i]);
        }
        XmlPath body = request.when().post("/").then().statusCode(200).extract().xmlPath();
        return body.getList(STATUS);
    }

    @Test
    void anInstanceStatusFilterNameTheApiDoesNotListIsRefused() {
        for (String name : List.of("instance-id", "tag:env", "no-such-filter")) {
            Ec2Requests.ec2("DescribeInstanceStatus", ACCOUNT, REGION)
                    .formParam("Filter.1.Name", name).formParam("Filter.1.Value.1", "x")
                    .when().post("/").then().statusCode(400)
                    .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"))
                    .body("Response.Errors.Error.Message", containsString(name));
        }
    }

    @Test
    void theDocumentedStatusNamesNarrowTheListAndTheUnreportedOnesMatchNothing() {
        String instanceId = run();
        try {
            assertEquals(List.of(instanceId), status("instance-status.status", "ok"));
            assertEquals(List.of(instanceId), status("system-status.reachability", "passed"));
            assertEquals(List.of(instanceId), status("instance-state-name", "running"));
            assertEquals(List.of(), status("instance-status.status", "impaired"));
            assertEquals(List.of(), status("event.code", "instance-reboot"));
            assertEquals(List.of(), status("attached-ebs-status.status", "ok"));
            assertEquals(List.of(), status("instance-state-name"));
        } finally {
            terminate(instanceId);
        }
    }

    @Test
    void anAssociationFilterNameTheApiDoesNotListIsRefused() {
        for (String name : List.of("association-id", "tag:env", "no-such-filter")) {
            given().header("Authorization", EC2_AUTH).formParam("Action", "DescribeIamInstanceProfileAssociations")
                    .formParam("Filter.1.Name", name).formParam("Filter.1.Value.1", "x")
                    .post("/").then().statusCode(400)
                    .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"))
                    .body("Response.Errors.Error.Message", containsString(name));
        }
    }

    @Test
    void theAssociationStateAndInstanceIdFiltersNarrowTheAnswer() {
        String profile = "status-filter-" + Long.toString(System.nanoTime(), 36);
        createProfile(profile);
        String instanceId = given().header("Authorization", EC2_AUTH).formParam("Action", "RunInstances")
                .formParam("ImageId", "ami-0abcdef1234567890").formParam("InstanceType", "t3.micro")
                .post("/").then().statusCode(200)
                .extract().path("RunInstancesResponse.instancesSet.item.instanceId");
        try {
            given().header("Authorization", EC2_AUTH).formParam("Action", "AssociateIamInstanceProfile")
                    .formParam("InstanceId", instanceId).formParam("IamInstanceProfile.Name", profile)
                    .post("/").then().statusCode(200);

            associations(instanceId, "state", "associated").body(ASSOCIATIONS + ".instanceId", equalTo(instanceId));
            associations(instanceId, "state", "assoc*").body(ASSOCIATIONS + ".instanceId", equalTo(instanceId));
            associations(instanceId, "state", "associating").body(ASSOCIATIONS + ".size()", equalTo(0));
            associations(instanceId, "state", "disassociated").body(ASSOCIATIONS + ".size()", equalTo(0));
            associations("i-0000000000000000f", "state", "associated").body(ASSOCIATIONS + ".size()", equalTo(0));
            // A filter with no values matches nothing.
            given().header("Authorization", EC2_AUTH).formParam("Action", "DescribeIamInstanceProfileAssociations")
                    .formParam("Filter.1.Name", "instance-id").formParam("Filter.1.Value.1", instanceId)
                    .formParam("Filter.2.Name", "state")
                    .post("/").then().statusCode(200).body(ASSOCIATIONS + ".size()", equalTo(0));
        } finally {
            given().header("Authorization", EC2_AUTH).formParam("Action", "TerminateInstances")
                    .formParam("InstanceId.1", instanceId).post("/").then().statusCode(200);
            deleteProfile(profile);
        }
    }

    private static ValidatableResponse associations(String instanceId, String name, String value) {
        return given().header("Authorization", EC2_AUTH).formParam("Action", "DescribeIamInstanceProfileAssociations")
                .formParam("Filter.1.Name", "instance-id").formParam("Filter.1.Value.1", instanceId)
                .formParam("Filter.2.Name", name).formParam("Filter.2.Value.1", value)
                .post("/").then().statusCode(200);
    }

    private static void createProfile(String name) {
        given().header("Authorization", IAM_AUTH).formParam("Action", "CreateInstanceProfile")
                .formParam("InstanceProfileName", name).post("/").then().statusCode(200);
    }

    private static void deleteProfile(String name) {
        given().header("Authorization", IAM_AUTH).formParam("Action", "DeleteInstanceProfile")
                .formParam("InstanceProfileName", name).post("/").then().statusCode(200);
    }
}
