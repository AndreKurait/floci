package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.Ec2Requests;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.FlowLog;
import software.amazon.awssdk.services.ec2.model.TagFieldSpecificationResponse;

import java.util.List;

import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CreateFlowLogs keeps the cross-account delivery role and the tag fields it was given, and
 * DescribeFlowLogs reports them: a client comparing its declared values against the live flow log
 * saw them as unset and replaced the flow log on every plan.
 */
@QuarkusTest
class Ec2FlowLogTagFieldsIntegrationTest {

    private static final String ROLE = "arn:aws:iam::111122223333:role/flow-delivery";
    private static final String ITEM = "DescribeFlowLogsResponse.flowLogSet.item";

    private static ValidatableResponse ec2(String action, String... formParams) {
        RequestSpecification request = Ec2Requests.ec2(action, "test", "us-east-1");
        for (int i = 0; i < formParams.length; i += 2) {
            request = request.formParam(formParams[i], formParams[i + 1]);
        }
        return request.when().post("/").then();
    }

    private static String vpc() {
        return ec2("CreateVpc", "CidrBlock", "10.73.0.0/16")
            .statusCode(200).extract().path("CreateVpcResponse.vpc.vpcId");
    }

    private static ValidatableResponse createFlowLog(String... extraParams) {
        String[] params = {
            "ResourceId.1", vpc(),
            "ResourceType", "VPC",
            "TrafficType", "ALL",
            "LogDestinationType", "cloud-watch-logs",
            "LogGroupName", "flow-tag-fields",
            "DeliverLogsPermissionArn", ROLE
        };
        String[] all = new String[params.length + extraParams.length];
        System.arraycopy(params, 0, all, 0, params.length);
        System.arraycopy(extraParams, 0, all, params.length, extraParams.length);
        return ec2("CreateFlowLogs", all);
    }

    @Test
    void theCrossAccountRoleAndTagFieldsSurviveTheRoundTripThroughTheSdk() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
            String vpcId = ec2.createVpc(request -> request.cidrBlock("10.73.0.0/16")).vpc().vpcId();
            String flowLogId = ec2.createFlowLogs(request -> request
                    .resourceIds(vpcId)
                    .resourceType("VPC")
                    .trafficType("ALL")
                    .logDestinationType("cloud-watch-logs")
                    .logGroupName("flow-tag-fields")
                    .deliverLogsPermissionArn(ROLE)
                    .deliverCrossAccountRole(ROLE)
                    .tagFieldSpecifications(
                            spec -> spec.resourceType("network-interface").tagKeys("Env", "Team"),
                            spec -> spec.resourceType("instance").tagKeys("Owner")))
                .flowLogIds().getFirst();

            FlowLog flowLog = ec2.describeFlowLogs(request -> request.flowLogIds(flowLogId)).flowLogs().getFirst();

            assertEquals(ROLE, flowLog.deliverCrossAccountRole());
            List<TagFieldSpecificationResponse> specifications = flowLog.tagFieldSpecifications();
            assertEquals(2, specifications.size());
            assertEquals("network-interface", specifications.get(0).resourceTypeAsString());
            assertEquals(List.of("Env", "Team"), specifications.get(0).tagKeys());
            assertEquals("instance", specifications.get(1).resourceTypeAsString());
            assertEquals(List.of("Owner"), specifications.get(1).tagKeys());
        }
    }

    @Test
    void aFlowLogCreatedWithoutThemReportsNeither() {
        String flowLogId = createFlowLog().statusCode(200).extract().path("CreateFlowLogsResponse.flowLogIdSet.item");

        ec2("DescribeFlowLogs", "FlowLogId.1", flowLogId)
            .statusCode(200)
            .body(ITEM + ".children().collect { it.name() }", not(hasItem("deliverCrossAccountRole")))
            .body(ITEM + ".children().collect { it.name() }", not(hasItem("tagFieldSpecificationSet")));
    }

    @Test
    void theTagFieldsAreReportedInTheOrderTheyWereGiven() {
        String flowLogId = createFlowLog(
                "TagFieldSpecification.1.ResourceType", "auto-scaling-group",
                "TagFieldSpecification.1.TagKey.1", "Stage",
                "TagFieldSpecification.2.ResourceType", "instance",
                "TagFieldSpecification.2.TagKey.1", "Env",
                "TagFieldSpecification.2.TagKey.2", "Team")
            .statusCode(200).extract().path("CreateFlowLogsResponse.flowLogIdSet.item");

        ec2("DescribeFlowLogs", "FlowLogId.1", flowLogId)
            .statusCode(200)
            .body(ITEM + ".tagFieldSpecificationSet.item[0].resourceType", equalTo("auto-scaling-group"))
            .body(ITEM + ".tagFieldSpecificationSet.item[0].tagKeySet.item", equalTo("Stage"))
            .body(ITEM + ".tagFieldSpecificationSet.item[1].resourceType", equalTo("instance"))
            .body(ITEM + ".tagFieldSpecificationSet.item[1].tagKeySet.item", hasItem("Team"));
    }

    @ParameterizedTest
    @CsvSource({
        "bogus-type, 1",
        "instance, 3"
    })
    void aTagFieldSpecificationOutsideTheLimitsIsRefused(String resourceType, int keys) {
        String[] params = new String[2 + keys * 2];
        params[0] = "TagFieldSpecification.1.ResourceType";
        params[1] = resourceType;
        for (int i = 1; i <= keys; i++) {
            params[2 * i] = "TagFieldSpecification.1.TagKey." + i;
            params[2 * i + 1] = "Key" + i;
        }

        createFlowLog(params)
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"));
    }

    @Test
    void aFourthTagFieldSpecificationIsRefused() {
        createFlowLog(
                "TagFieldSpecification.1.ResourceType", "instance",
                "TagFieldSpecification.1.TagKey.1", "A",
                "TagFieldSpecification.2.ResourceType", "network-interface",
                "TagFieldSpecification.2.TagKey.1", "B",
                "TagFieldSpecification.3.ResourceType", "auto-scaling-group",
                "TagFieldSpecification.3.TagKey.1", "C",
                "TagFieldSpecification.4.ResourceType", "instance",
                "TagFieldSpecification.4.TagKey.1", "D")
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"));
    }

    @Test
    void aTagKeyLongerThan128CharactersIsRefused() {
        createFlowLog(
                "TagFieldSpecification.1.ResourceType", "instance",
                "TagFieldSpecification.1.TagKey.1", "k".repeat(129))
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"));
    }

    @Test
    void aRefusedFlowLogIsNotCreated() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
            int before = ec2.describeFlowLogs().flowLogs().size();

            createFlowLog(
                    "TagFieldSpecification.1.ResourceType", "bogus-type",
                    "TagFieldSpecification.1.TagKey.1", "Env")
                .statusCode(400);

            assertEquals(before, ec2.describeFlowLogs().flowLogs().size());
        }
    }
}
