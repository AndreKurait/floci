package io.floci.aws.services.ec2;

import io.floci.aws.testing.QueryRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * DescribeFlowLogs and DescribeVolumesModifications refuse a filter name AWS does not document, answer the documented
 * names from what the resource stores, and match nothing for a filter that carries no value.
 *
 * <p>DescribeFlowLogs ignored its filters altogether and DescribeVolumesModifications let a name it did not evaluate
 * through, so a lookup by a flow log's resource, tag or a misspelled name returned every flow log or modification.
 */
@QuarkusTest
class Ec2DescribeFlowLogsVolumeModificationsFilterIntegrationTest {

    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=test/20261222/us-east-1/ec2/aws4_request";
    private static final String ACCOUNT = "726500000001";

    private static RequestSpecification form(String action, String... params) {
        RequestSpecification request = given().formParam("Action", action).header("Authorization", AUTH_HEADER);
        for (int i = 0; i < params.length; i += 2) {
            request = request.formParam(params[i], params[i + 1]);
        }
        return request;
    }

    private static ValidatableResponse describe(String action, String filterName, String... values) {
        RequestSpecification request = form(action, "Filter.1.Name", filterName);
        for (int i = 0; i < values.length; i++) {
            request = request.formParam("Filter.1.Value." + (i + 1), values[i]);
        }
        return request.when().post("/").then();
    }

    private static String create(String action, String path, String... params) {
        return form(action, params).when().post("/").then().statusCode(200).extract().path(path);
    }

    @Test
    void anUnknownFilterNameIsRefusedByBothCalls() {
        for (String action : new String[] {"DescribeFlowLogs", "DescribeVolumesModifications"}) {
            describe(action, "not-a-filter", "anything")
                .statusCode(400)
                .body(containsString("InvalidParameterValue"))
                .body(containsString("not-a-filter"));
        }
    }

    @Test
    void theFlowLogFiltersNarrowRatherThanReturningEveryFlowLog() {
        String action = "DescribeFlowLogs";
        String vpcId = create("CreateVpc", "CreateVpcResponse.vpc.vpcId", "CidrBlock", "10.71.0.0/16");
        String flowLogId = create("CreateFlowLogs", "CreateFlowLogsResponse.flowLogIdSet.item[0]",
                "ResourceType", "VPC", "ResourceId.1", vpcId, "TrafficType", "REJECT", "LogDestinationType", "s3",
                "LogDestination", "arn:aws:s3:::flow-logs-filter-bucket", "TagSpecification.1.ResourceType",
                "vpc-flow-log", "TagSpecification.1.Tag.1.Key", "FilterProbe", "TagSpecification.1.Tag.1.Value",
                "flows");
        try {
            describe(action, "resource-id", vpcId).statusCode(200).body(containsString(flowLogId));
            describe(action, "resource-id", "vpc-0000000000000000")
                .statusCode(200).body(not(containsString(flowLogId)));
            describe(action, "traffic-type", "REJECT").statusCode(200).body(containsString(flowLogId));
            describe(action, "traffic-type", "ACCEPT").statusCode(200).body(not(containsString(flowLogId)));
            describe(action, "log-destination-type", "cloud-watch-logs")
                .statusCode(200).body(not(containsString(flowLogId)));
            describe(action, "flow-log-id", flowLogId).statusCode(200).body(containsString(flowLogId));
            describe(action, "tag:FilterProbe", "flows").statusCode(200).body(containsString(flowLogId));
            describe(action, "tag:FilterProbe", "other").statusCode(200).body(not(containsString(flowLogId)));
            describe(action, "tag-key", "FilterProbe").statusCode(200).body(containsString(flowLogId));
            describe(action, "resource-id").statusCode(200).body(not(containsString(flowLogId)));
        } finally {
            form("DeleteFlowLogs", "FlowLogId.1", flowLogId).when().post("/").then().statusCode(200);
            form("DeleteVpc", "VpcId", vpcId).when().post("/").then().statusCode(200);
        }
    }

    @Test
    void theVolumeModificationFiltersNarrowRatherThanReturningEveryModification() {
        // A modification record outlives DeleteVolume, so this test keeps its own account out of the shared one.
        String action = "DescribeVolumesModifications";
        String volumeId = inAccount("CreateVolume", "AvailabilityZone", "us-east-1a", "Size", "8", "VolumeType", "gp3")
                .when().post("/").then().statusCode(200).extract().path("CreateVolumeResponse.volumeId");
        inAccount("ModifyVolume", "VolumeId", volumeId, "Size", "16").when().post("/").then().statusCode(200);

        describeIn(action, "volume-id", volumeId).statusCode(200).body(containsString(volumeId));
        describeIn(action, "target-size", "16").statusCode(200).body(containsString(volumeId));
        describeIn(action, "target-size", "99").statusCode(200).body(not(containsString(volumeId)));
        describeIn(action, "original-size", "8").statusCode(200).body(containsString(volumeId));
        describeIn(action, "modification-state", "failed").statusCode(200).body(not(containsString(volumeId)));
        describeIn(action, "target-volume-type", "io2").statusCode(200).body(not(containsString(volumeId)));
        describeIn(action, "target-size").statusCode(200).body(not(containsString(volumeId)));
    }

    private static RequestSpecification inAccount(String action, String... params) {
        return QueryRequests.request(ACCOUNT, "ec2", action, params);
    }

    private static ValidatableResponse describeIn(String action, String filterName, String... values) {
        RequestSpecification request = inAccount(action, "Filter.1.Name", filterName);
        for (int i = 0; i < values.length; i++) {
            request = request.formParam("Filter.1.Value." + (i + 1), values[i]);
        }
        return request.when().post("/").then();
    }
}
