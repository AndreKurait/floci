package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.TransitGateway;
import software.amazon.awssdk.services.ec2.model.TransitGatewayRouteTable;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** A stack's transit gateway with its route table, as EC2 reports them. */
@QuarkusTest
class Ec2TransitGatewayCfnIntegrationTest {

    private static final String BEFORE = """
            "Description": "before", "DnsSupport": "disable", "TransitGatewayCidrBlocks": ["10.90.0.0/24"],""";
    private static final String AFTER = """
            "Description": "after", "TransitGatewayCidrBlocks": ["10.91.0.0/24"],""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-tgw");
    private Ec2Client ec2;

    @BeforeEach
    void setUp() {
        ec2 = stack.client(Ec2Client.builder());
    }

    @Test
    void aGatewayWithItsRouteTableFollowsTheStack() {
        Stack created = stack.create(template(BEFORE, "before", ""));
        assertHeld(created, "before", "disable", "10.90.0.0/24");
        String id = output(created, "Gateway");
        assertEquals(List.of(id, gateway(id).transitGatewayArn(), "disabled", output(created, "Table")),
                List.of(output(created, "Id"), output(created, "Arn"), output(created, "Encryption"),
                        output(created, "TableId")));

        stack.update(template(AFTER, "after", CfnStackWaits.failingResourceAfter("Table")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertHeld(created, "before", "disable", "10.90.0.0/24");

        Stack updated = stack.update(template(AFTER, "after", ""), "UPDATE_COMPLETE");
        assertHeld(updated, "after", "enable", "10.91.0.0/24");
        assertEquals(List.of(id, output(created, "Table")),
                List.of(output(updated, "Gateway"), output(updated, "Table")));

        Stack replaced = stack.update(template("\"AmazonSideAsn\": 4200000001," + AFTER, "after", ""),
                "UPDATE_COMPLETE");
        String second = output(replaced, "Gateway");
        assertNotEquals(id, second);
        assertEquals(4200000001L, gateway(second).options().amazonSideAsn());
        assertHeld(replaced, "after", "enable", "10.91.0.0/24");
        assertGone(id);

        CfnStackWaits.deleteStack(stack.name());
        assertGone(second);
    }

    private void assertHeld(Stack current, String stage, String dns, String cidrBlock) {
        String id = output(current, "Gateway");
        TransitGateway held = gateway(id);
        assertEquals(List.of("available", stage, dns, List.of(cidrBlock), List.of(stage)),
                List.of(held.stateAsString(), held.description(), held.options().dnsSupportAsString(),
                        held.options().transitGatewayCidrBlocks(), stages(held.tags())));
        TransitGatewayRouteTable table = ec2.describeTransitGatewayRouteTables(request -> request
                .transitGatewayRouteTableIds(output(current, "Table"))).transitGatewayRouteTables().getFirst();
        assertEquals(List.of(id, List.of(stage)), List.of(table.transitGatewayId(), stages(table.tags())));
    }

    private static List<String> stages(List<Tag> tags) {
        return tags.stream().filter(tag -> "stage".equals(tag.key())).map(Tag::value).toList();
    }

    private TransitGateway gateway(String id) {
        return ec2.describeTransitGateways(request -> request.transitGatewayIds(id)).transitGateways().getFirst();
    }

    private void assertGone(String id) {
        AwsSdkErrors.assertAwsError("InvalidTransitGatewayID.NotFound", 400, () -> gateway(id));
    }

    private static String template(String gateway, String stage, String more) {
        return """
                {"Resources": {
                   "Gateway": {"Type": "AWS::EC2::TransitGateway", "Properties": {%1$s
                     "Tags": [{"Key": "stage", "Value": "%2$s"}]}},
                   "Table": {"Type": "AWS::EC2::TransitGatewayRouteTable", "Properties": {
                     "TransitGatewayId": {"Ref": "Gateway"}, "Tags": [{"Key": "stage", "Value": "%2$s"}]}}%3$s},
                 "Outputs": {
                   "Gateway": {"Value": {"Ref": "Gateway"}}, "Table": {"Value": {"Ref": "Table"}},
                   "Id": {"Value": {"Fn::GetAtt": ["Gateway", "Id"]}},
                   "Arn": {"Value": {"Fn::GetAtt": ["Gateway", "TransitGatewayArn"]}},
                   "Encryption": {"Value": {"Fn::GetAtt": ["Gateway", "EncryptionSupportState"]}},
                   "TableId": {"Value": {"Fn::GetAtt": ["Table", "TransitGatewayRouteTableId"]}}}}"""
                .formatted(gateway, stage, more);
    }
}
