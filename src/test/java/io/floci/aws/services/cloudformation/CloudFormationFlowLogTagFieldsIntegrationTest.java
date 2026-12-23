package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.FlowLog;
import software.amazon.awssdk.services.ec2.model.TagFieldSpecificationResponse;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudFormationFlowLogTagFieldsIntegrationTest {

    private static final String ROLE = "arn:aws:iam::111122223333:role/flow-delivery";

    @Test
    void theCrossAccountRoleAndTagFieldsAreStoredAndAChangeIsNotApplied() {
        String stackName = "flow-tag-fields-" + UUID.randomUUID();
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
            try {
                Stack created = CfnStackWaits.createStack(cfn, stackName, template(ROLE, "Env"), "CREATE_COMPLETE");
                String flowId = CfnStackWaits.output(created, "FlowId");
                assertStored(ec2, flowId, ROLE, "Env");

                // A tag-only update keeps the flow log and both values.
                cfn.updateStack(request -> request.stackName(stackName).templateBody(template(ROLE, "Env"))
                        .parameters(parameter -> parameter.parameterKey("Marker").parameterValue("updated")));
                Stack reapplied = CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_COMPLETE");
                assertEquals(flowId, CfnStackWaits.output(reapplied, "FlowId"));
                assertStored(ec2, flowId, ROLE, "Env");

                // Neither value can change in place, and the stack says so instead of reporting success.
                CfnStackWaits.updateStack(cfn, stackName, template(ROLE, "Team"), "UPDATE_ROLLBACK_COMPLETE");
                assertTrue(CfnStackWaits.failedResourceReason(stackName).contains("TagFieldSpecifications"));
                assertStored(ec2, flowId, ROLE, "Env");
            } finally {
                CfnStackWaits.deleteStack(cfn, stackName);
            }
        }
    }

    private static void assertStored(Ec2Client ec2, String flowId, String role, String tagKey) {
        FlowLog flowLog = ec2.describeFlowLogs(request -> request.flowLogIds(flowId)).flowLogs().getFirst();
        assertEquals(role, flowLog.deliverCrossAccountRole());
        List<TagFieldSpecificationResponse> specifications = flowLog.tagFieldSpecifications();
        assertEquals(1, specifications.size());
        assertEquals("network-interface", specifications.getFirst().resourceTypeAsString());
        assertEquals(List.of(tagKey), specifications.getFirst().tagKeys());
    }

    private static String template(String role, String tagKey) {
        return """
                {
                  "Parameters": {"Marker": {"Type": "String", "Default": "initial"}},
                  "Resources": {
                    "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.46.0.0/16"}},
                    "Flow": {
                      "Type": "AWS::EC2::FlowLog",
                      "Properties": {
                        "ResourceId": {"Ref": "Vpc"},
                        "ResourceType": "VPC",
                        "TrafficType": "ALL",
                        "LogDestinationType": "cloud-watch-logs",
                        "LogGroupName": "flow-tag-fields",
                        "DeliverCrossAccountRole": "%s",
                        "TagFieldSpecifications": [
                          {"ResourceType": "network-interface", "TagKeys": ["%s"]}
                        ],
                        "Tags": [{"Key": "marker", "Value": {"Ref": "Marker"}}]
                      }
                    }
                  },
                  "Outputs": {"FlowId": {"Value": {"Ref": "Flow"}}}
                }
                """.formatted(role, tagKey);
    }
}
