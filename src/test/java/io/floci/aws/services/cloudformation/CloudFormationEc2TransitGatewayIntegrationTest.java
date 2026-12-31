package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.TransitGateway;
import software.amazon.awssdk.services.ec2.model.TransitGatewayRoute;
import software.amazon.awssdk.services.ec2.model.TransitGatewayRouteTable;
import software.amazon.awssdk.services.ec2.model.TransitGatewayRouteTableAssociation;
import software.amazon.awssdk.services.ec2.model.TransitGatewayRouteTablePropagation;
import software.amazon.awssdk.services.ec2.model.TransitGatewayVpcAttachment;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A transit gateway with its attachments, route tables and routes through the AWS SDK. */
@QuarkusTest
class CloudFormationEc2TransitGatewayIntegrationTest {

    private static final String GATEWAY = "\"DefaultRouteTableAssociation\":\"disable\","
            + "\"DefaultRouteTablePropagation\":\"disable\",";
    private static final String BEFORE = template(GATEWAY + "\"Description\":\"before\",\"DnsSupport\":\"disable\","
                    + "\"AutoAcceptSharedAttachments\":\"enable\",\"TransitGatewayCidrBlocks\":[\"10.90.0.0/24\"],"
                    + "\"Tags\":[{\"Key\":\"stage\",\"Value\":\"old\"},{\"Key\":\"dropped\",\"Value\":\"x\"}]",
            "\"SubnetIds\":[{\"Ref\":\"SubnetA\"}],\"Options\":{\"ApplianceModeSupport\":\"enable\"},"
                    + "\"Tags\":[{\"Key\":\"stage\",\"Value\":\"old\"}]",
            "One", "\"TransitGatewayAttachmentId\":{\"Ref\":\"Attachment\"}", "");
    private static final String AFTER_GATEWAY = GATEWAY + "\"Description\":\"after\","
            + "\"TransitGatewayCidrBlocks\":[\"10.91.0.0/24\"],\"Tags\":[{\"Key\":\"stage\",\"Value\":\"new\"}]";
    private static final String AFTER_ATTACHMENT = "\"SubnetIds\":[{\"Ref\":\"SubnetB\"}],"
            + "\"Options\":{\"ApplianceModeSupport\":\"disable\"},\"Tags\":[{\"Key\":\"stage\",\"Value\":\"new\"}]";

    private final String stackName = "cfn-tgw-" + UUID.randomUUID();
    private CloudFormationClient cfn;
    private Ec2Client ec2;
    private boolean stackLive = true;

    @BeforeEach
    void clients() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1);
    }

    @AfterEach
    void closeClients() {
        try {
            if (stackLive) {
                CfnStackWaits.deleteStack(cfn, stackName);
            }
        } finally {
            ec2.close();
            cfn.close();
        }
    }

    @Test
    void aGatewayWithItsTablesAndRoutesIsMadeChangedAndRemovedWithTheStack() {
        Stack stack = CfnStackWaits.createStack(cfn, stackName, BEFORE, "CREATE_COMPLETE");
        assertBefore(stack);
        String gatewayId = CfnStackWaits.output(stack, "Gateway");
        assertEquals(gatewayId, CfnStackWaits.output(stack, "GatewayAttribute"));
        assertEquals(gateway(gatewayId).transitGatewayArn(), CfnStackWaits.output(stack, "Arn"));
        assertEquals("disabled", CfnStackWaits.output(stack, "Encryption"));
        assertEquals(CfnStackWaits.output(stack, "One") + "|10.8.0.0/16", CfnStackWaits.output(stack, "Route"));

        CfnStackWaits.updateStack(cfn, stackName, template(AFTER_GATEWAY, AFTER_ATTACHMENT, "Two",
                "\"Blackhole\":true", CfnStackWaits.failingResourceAfter("VpcRoute")), "UPDATE_ROLLBACK_COMPLETE");
        assertBefore(stack);

        CfnStackWaits.updateStack(cfn, stackName, template(AFTER_GATEWAY, AFTER_ATTACHMENT, "Two",
                "\"Blackhole\":true", ""), "UPDATE_COMPLETE");
        TransitGateway updated = gateway(gatewayId);
        assertEquals("after", updated.description());
        assertEquals("enable", updated.options().dnsSupportAsString());
        assertEquals("disable", updated.options().autoAcceptSharedAttachmentsAsString());
        assertEquals(List.of("10.91.0.0/24"), updated.options().transitGatewayCidrBlocks());
        assertEquals(Map.of("stage", "new"), tags(updated.tags()));
        TransitGatewayVpcAttachment attachment = attachment(CfnStackWaits.output(stack, "Attachment"));
        assertEquals(List.of(CfnStackWaits.output(stack, "SubnetB")), attachment.subnetIds());
        assertEquals("disable", attachment.options().applianceModeSupportAsString());
        assertEquals(Map.of("stage", "new"), tags(attachment.tags()));
        String one = CfnStackWaits.output(stack, "One");
        String two = CfnStackWaits.output(stack, "Two");
        assertEquals(List.of(), associated(one));
        assertEquals(List.of(attachment.transitGatewayAttachmentId()), associated(two));
        assertEquals(List.of(), propagated(one));
        assertEquals(List.of(attachment.transitGatewayAttachmentId()), propagated(two));
        assertEquals("blackhole", route(one).stateAsString());

        CfnStackWaits.deleteStack(cfn, stackName);
        stackLive = false;
        assertEquals("deleted", gateway(gatewayId).stateAsString());
    }

    /** The deleted gateway is still described by its id, but there is nothing the update or its rollback could change. */
    @Test
    void anUpdateOfAGatewayDeletedOutsideTheStackFailsAndRollsBack() {
        Stack stack = CfnStackWaits.createStack(cfn, stackName, gatewayAlone("before"), "CREATE_COMPLETE");
        String gatewayId = CfnStackWaits.output(stack, "Gateway");
        ec2.deleteTransitGateway(request -> request.transitGatewayId(gatewayId));

        CfnStackWaits.updateStack(cfn, stackName, gatewayAlone("after"), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stackName),
                containsString("Transit Gateway " + gatewayId + " was deleted or does not exist."));
    }

    private static String gatewayAlone(String description) {
        return """
                {"Resources": {"Gateway": {"Type": "AWS::EC2::TransitGateway", "Properties": {
                   "Description": "%s"}}},
                 "Outputs": {"Gateway": {"Value": {"Ref": "Gateway"}}}}""".formatted(description);
    }

    @Test
    void anotherAmazonSideAsnReplacesTheGatewayAndEverythingOnIt() {
        Stack stack = CfnStackWaits.createStack(cfn, stackName, BEFORE, "CREATE_COMPLETE");
        String replacing = BEFORE.replace(GATEWAY, GATEWAY + "\"AmazonSideAsn\":4200000001,");

        CfnStackWaits.updateStack(cfn, stackName, replacing.replace("},\"Outputs\"",
                CfnStackWaits.failingResourceAfter("VpcRoute") + "},\"Outputs\""), "UPDATE_ROLLBACK_COMPLETE");
        assertBefore(stack);

        Stack replaced = CfnStackWaits.updateStack(cfn, stackName, replacing, "UPDATE_COMPLETE");
        assertNotEquals(CfnStackWaits.output(stack, "Gateway"), CfnStackWaits.output(replaced, "Gateway"));
        assertBefore(replaced);
        assertEquals(4200000001L, gateway(CfnStackWaits.output(replaced, "Gateway")).options().amazonSideAsn());
        assertEquals("deleted", gateway(CfnStackWaits.output(stack, "Gateway")).stateAsString());
    }

    @Test
    void aVpcAttachmentAddsAndRemovesTheSubnetsItNames() {
        String template = vpcAttachment("");
        Stack stack = CfnStackWaits.createStack(cfn, stackName, template, "CREATE_COMPLETE");
        String id = CfnStackWaits.output(stack, "Attachment");
        String subnetA = CfnStackWaits.output(stack, "SubnetA");
        String subnetB = CfnStackWaits.output(stack, "SubnetB");
        assertEquals(List.of(subnetA), attachment(id).subnetIds());
        String moved = vpcAttachment(",\"AddSubnetIds\":[{\"Ref\":\"SubnetB\"}],"
                + "\"RemoveSubnetIds\":[{\"Ref\":\"SubnetA\"}]");

        CfnStackWaits.updateStack(cfn, stackName, moved.replace("},\"Outputs\"",
                CfnStackWaits.failingResourceAfter("Attachment") + "},\"Outputs\""), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(subnetA), attachment(id).subnetIds());

        CfnStackWaits.updateStack(cfn, stackName, moved, "UPDATE_COMPLETE");
        assertEquals(List.of(subnetB), attachment(id).subnetIds());

        CfnStackWaits.updateStack(cfn, stackName, moved.replace("\"Attachment\": {\"Type\"",
                "\"Second\": {\"Type\": \"AWS::EC2::TransitGatewayRouteTableAssociation\", \"Properties\": {"
                        + "\"TransitGatewayAttachmentId\": {\"Ref\": \"Attachment\"},"
                        + "\"TransitGatewayRouteTableId\": {\"Ref\": \"Table\"}}},\"Attachment\": {\"Type\""),
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stackName), containsString("already associated"));
        assertEquals(List.of(subnetB), attachment(id).subnetIds());
    }

    @Test
    void aGatewayTakesAnotherDefaultRouteTable() {
        String template = """
                {"Resources": {"Gateway": {"Type": "AWS::EC2::TransitGateway", "Properties": {"Description": "x"%s}}%s},
                 "Outputs": {"Gateway": {"Value": {"Ref": "Gateway"}}}}""";
        String id = CfnStackWaits.output(CfnStackWaits.createStack(cfn, stackName, template.formatted("", ""),
                "CREATE_COMPLETE"), "Gateway");
        String first = gateway(id).options().associationDefaultRouteTableId();
        String second = ec2.createTransitGatewayRouteTable(request -> request.transitGatewayId(id))
                .transitGatewayRouteTable().transitGatewayRouteTableId();
        String chosen = ", \"AssociationDefaultRouteTableId\": \"" + second + "\"";

        CfnStackWaits.updateStack(cfn, stackName, template.formatted(chosen,
                CfnStackWaits.failingResourceAfter("Gateway")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(first, gateway(id).options().associationDefaultRouteTableId());
        assertEquals(List.of(first), defaultAssociationTables(id));

        CfnStackWaits.updateStack(cfn, stackName, template.formatted(chosen, ""), "UPDATE_COMPLETE");
        assertEquals(second, gateway(id).options().associationDefaultRouteTableId());
        assertEquals(List.of(second), defaultAssociationTables(id));
    }

    private void assertBefore(Stack stack) {
        TransitGateway gateway = gateway(CfnStackWaits.output(stack, "Gateway"));
        assertEquals("before", gateway.description());
        assertEquals("disable", gateway.options().dnsSupportAsString());
        assertEquals("enable", gateway.options().autoAcceptSharedAttachmentsAsString());
        assertEquals(List.of("10.90.0.0/24"), gateway.options().transitGatewayCidrBlocks());
        assertEquals(Map.of("stage", "old", "dropped", "x"), tags(gateway.tags()));
        TransitGatewayVpcAttachment attachment = attachment(CfnStackWaits.output(stack, "Attachment"));
        assertEquals("available", attachment.stateAsString());
        assertEquals(gateway.transitGatewayId(), attachment.transitGatewayId());
        assertEquals(List.of(CfnStackWaits.output(stack, "SubnetA")), attachment.subnetIds());
        assertEquals("enable", attachment.options().applianceModeSupportAsString());
        assertEquals(Map.of("stage", "old"), tags(attachment.tags()));
        String one = CfnStackWaits.output(stack, "One");
        String two = CfnStackWaits.output(stack, "Two");
        assertEquals(List.of(attachment.transitGatewayAttachmentId()), associated(one));
        assertEquals(List.of(), associated(two));
        assertEquals(List.of(attachment.transitGatewayAttachmentId()), propagated(one));
        assertEquals(List.of(), propagated(two));
        assertEquals("active", route(one).stateAsString());
        assertEquals(attachment.transitGatewayAttachmentId(),
                route(one).transitGatewayAttachments().getFirst().transitGatewayAttachmentId());
        assertTrue(ec2.describeRouteTables(request -> request.routeTableIds(CfnStackWaits.output(stack, "Routes")))
                .routeTables().getFirst().routes().stream()
                .anyMatch(route -> gateway.transitGatewayId().equals(route.transitGatewayId())
                        && "active".equals(route.stateAsString())));
    }

    private static String template(String gateway, String attachment, String table, String target, String more) {
        return network("{" + gateway + "}") + """
                ,
                  "Attachment": {"Type": "AWS::EC2::TransitGatewayAttachment", "Properties": {
                    "TransitGatewayId": {"Ref": "Gateway"}, "VpcId": {"Ref": "Vpc"}, %s}},
                  "One": {"Type": "AWS::EC2::TransitGatewayRouteTable", "Properties": {
                    "TransitGatewayId": {"Ref": "Gateway"}}},
                  "Two": {"Type": "AWS::EC2::TransitGatewayRouteTable", "Properties": {
                    "TransitGatewayId": {"Ref": "Gateway"}}},
                  "Association": {"Type": "AWS::EC2::TransitGatewayRouteTableAssociation", "Properties": {
                    "TransitGatewayAttachmentId": {"Ref": "Attachment"},
                    "TransitGatewayRouteTableId": {"Ref": "%s"}}},
                  "Propagation": {"Type": "AWS::EC2::TransitGatewayRouteTablePropagation", "DependsOn": "Association",
                    "Properties": {"TransitGatewayAttachmentId": {"Ref": "Attachment"},
                      "TransitGatewayRouteTableId": {"Ref": "%s"}}},
                  "Route": {"Type": "AWS::EC2::TransitGatewayRoute", "DependsOn": "Propagation", "Properties": {
                    "TransitGatewayRouteTableId": {"Ref": "One"}, "DestinationCidrBlock": "10.8.0.0/16", %s}},
                  "Routes": {"Type": "AWS::EC2::RouteTable", "Properties": {"VpcId": {"Ref": "Vpc"}}},
                  "VpcRoute": {"Type": "AWS::EC2::Route", "DependsOn": "Route", "Properties": {
                    "RouteTableId": {"Ref": "Routes"}, "DestinationCidrBlock": "10.8.0.0/16",
                    "TransitGatewayId": {"Ref": "Gateway"}}}""".formatted(attachment, table, table, target)
                + more + """
                },"Outputs": {
                  "GatewayAttribute": {"Value": {"Fn::GetAtt": ["Gateway", "Id"]}},
                  "Arn": {"Value": {"Fn::GetAtt": ["Gateway", "TransitGatewayArn"]}},
                  "Encryption": {"Value": {"Fn::GetAtt": ["Gateway", "EncryptionSupportState"]}},
                  "One": {"Value": {"Fn::GetAtt": ["One", "TransitGatewayRouteTableId"]}},
                  "Two": {"Value": {"Ref": "Two"}},
                  "Route": {"Value": {"Ref": "Route"}},
                  "Routes": {"Value": {"Ref": "Routes"}},""" + outputs();
    }

    private static String vpcAttachment(String subnets) {
        return network("{\"DefaultRouteTablePropagation\": \"disable\"}") + """
                ,
                  "Table": {"Type": "AWS::EC2::TransitGatewayRouteTable", "Properties": {
                    "TransitGatewayId": {"Ref": "Gateway"}}},
                  "Attachment": {"Type": "AWS::EC2::TransitGatewayVpcAttachment", "Properties": {
                    "TransitGatewayId": {"Ref": "Gateway"}, "VpcId": {"Ref": "Vpc"},
                    "SubnetIds": [{"Ref": "SubnetA"}]%s}}},"Outputs": {""".formatted(subnets) + outputs();
    }

    private static String network(String gateway) {
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.7.0.0/16"}},
                  "SubnetA": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.7.1.0/24", "AvailabilityZone": "us-east-1a"}},
                  "SubnetB": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.7.2.0/24", "AvailabilityZone": "us-east-1b"}},
                  "Gateway": {"Type": "AWS::EC2::TransitGateway", "Properties": %s}""".formatted(gateway);
    }

    private static String outputs() {
        return """
                  "Gateway": {"Value": {"Ref": "Gateway"}},
                  "Attachment": {"Value": {"Fn::GetAtt": ["Attachment", "Id"]}},
                  "SubnetA": {"Value": {"Ref": "SubnetA"}},
                  "SubnetB": {"Value": {"Ref": "SubnetB"}}}}""";
    }

    private TransitGateway gateway(String id) {
        return ec2.describeTransitGateways(request -> request.transitGatewayIds(id)).transitGateways().getFirst();
    }

    private TransitGatewayVpcAttachment attachment(String id) {
        return ec2.describeTransitGatewayVpcAttachments(request -> request.transitGatewayAttachmentIds(id))
                .transitGatewayVpcAttachments().getFirst();
    }

    private List<String> associated(String table) {
        return ec2.getTransitGatewayRouteTableAssociations(request -> request.transitGatewayRouteTableId(table))
                .associations().stream().map(TransitGatewayRouteTableAssociation::transitGatewayAttachmentId).toList();
    }

    private List<String> propagated(String table) {
        return ec2.getTransitGatewayRouteTablePropagations(request -> request.transitGatewayRouteTableId(table))
                .transitGatewayRouteTablePropagations().stream()
                .map(TransitGatewayRouteTablePropagation::transitGatewayAttachmentId).toList();
    }

    private TransitGatewayRoute route(String table) {
        return ec2.searchTransitGatewayRoutes(request -> request.transitGatewayRouteTableId(table)
                .filters(filter -> filter.name("type").values("static"))).routes().getFirst();
    }

    private List<String> defaultAssociationTables(String gatewayId) {
        return ec2.describeTransitGatewayRouteTables(request -> request.filters(
                        filter -> filter.name("transit-gateway-id").values(gatewayId),
                        filter -> filter.name("default-association-route-table").values("true")))
                .transitGatewayRouteTables().stream()
                .map(TransitGatewayRouteTable::transitGatewayRouteTableId).toList();
    }

    private static Map<String, String> tags(List<Tag> tags) {
        return tags.stream().filter(tag -> !tag.key().startsWith("aws:"))
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }
}
