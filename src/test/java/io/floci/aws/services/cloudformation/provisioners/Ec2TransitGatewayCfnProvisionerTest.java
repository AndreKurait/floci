package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.TransitGateway;
import io.floci.aws.services.ec2.model.TransitGatewayOptions;
import io.floci.aws.services.ec2.model.TransitGatewayRouteTable;
import io.floci.aws.testing.Ec2ServiceFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

/** {@code AWS::EC2::TransitGateway} and its route tables, over the real EC2 service. */
class Ec2TransitGatewayCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String GATEWAY = "AWS::EC2::TransitGateway";
    private static final String ROUTE_TABLE = "AWS::EC2::TransitGatewayRouteTable";
    private static final AwsException LATER = new AwsException("RequestLimitExceeded", "later", 503);
    private static final String OLD = """
            {"Description": "before", "AmazonSideAsn": 4200000001, "MulticastSupport": "enable",
             "AutoAcceptSharedAttachments": "enable", "DnsSupport": "disable", "VpnEcmpSupport": "disable",
             "SecurityGroupReferencingSupport": "enable", "EncryptionSupport": "enable",
             "TransitGatewayCidrBlocks": ["10.90.0.0/24"], "Tags": [{"Key": "team", "Value": "a"}]}""";
    private static final String CHANGED = """
            {"Description": "after", "AmazonSideAsn": 4200000001, "MulticastSupport": "enable",
             "DefaultRouteTablePropagation": "disable",
             "TransitGatewayCidrBlocks": ["10.91.0.0/24"], "Tags": [{"Key": "stage", "Value": "a"}]}""";

    private final Ec2Service ec2 = spy(Ec2ServiceFixtures.mockModeService());
    private final Ec2TransitGatewayCfnProvisioner provisioner = new Ec2TransitGatewayCfnProvisioner(ec2);

    @Test
    void aGatewayHasWhatTheTemplateSays() {
        StackResource made = provisioned(GATEWAY, OLD);

        TransitGateway held = gateway(made);
        assertBefore(held);
        assertEquals(List.of(4200000001L, "enable"),
                List.of(held.getOptions().getAmazonSideAsn(), held.getOptions().getMulticastSupport()));
        assertEquals(List.of(held.getTransitGatewayId(), held.getTransitGatewayArn(), "disabled"),
                List.of("Id", "TransitGatewayArn", "EncryptionSupportState").stream()
                        .map(made.getAttributes()::get).toList());
    }

    /** The options that AWS documents a default for go back to it when the template drops them. */
    @Test
    void anUpdateStaysOnTheGatewayAndARollbackPutsEverythingBack() {
        StackResource made = provisioned(GATEWAY, OLD);
        ec2.createTags(REGION, List.of(made.getPhysicalId()), List.of(new Tag("hand", "made")));

        StackResource updated = updated(made, OLD, CHANGED);

        assertEquals(made.getPhysicalId(), updated.getPhysicalId());
        TransitGateway held = gateway(updated);
        TransitGatewayOptions options = held.getOptions();
        assertEquals(List.of("after", "disable", "enable", "enable", "disable", "enable", "disable",
                        List.of("10.91.0.0/24")),
                List.of(held.getDescription(), options.getAutoAcceptSharedAttachments(), options.getDnsSupport(),
                        options.getVpnEcmpSupport(), options.getSecurityGroupReferencingSupport(),
                        options.getDefaultRouteTableAssociation(), options.getDefaultRouteTablePropagation(),
                        options.getTransitGatewayCidrBlocks()));
        assertEquals(Map.of("stage", "a", "hand", "made"), tags(updated));

        provisioner.rollbackUpdate(updated);

        assertEquals(made.getAttributes(), updated.getAttributes());
        ec2.deleteTags(REGION, List.of(made.getPhysicalId()), List.of(new Tag("hand", "made")));
        assertBefore(gateway(updated));
    }

    @Test
    void anUpdateThatFailsAtItsLastStepPutsEverythingBack() {
        StackResource made = provisioned(GATEWAY, OLD);
        doThrow(LATER).doCallRealMethod().when(ec2).createTags(any(), any(), any());

        assertEquals("CREATE_FAILED", updated(made, OLD, CHANGED).getStatus());

        assertBefore(gateway(made));
    }

    /** What the template does not change may have been changed outside the stack since. */
    @Test
    void anUpdateLeavesWhatItDoesNotChange() {
        StackResource made = provisioned(GATEWAY, OLD);
        TransitGatewayOptions byHand = new TransitGatewayOptions();
        byHand.setDnsSupport("enable");
        ec2.modifyTransitGateway(REGION, made.getPhysicalId(), "by hand", byHand, List.of("10.92.0.0/24"), List.of());

        provisioner.rollbackUpdate(updated(made, OLD, OLD.replace("team", "stage")));
        updated(made, OLD, OLD.replace("team", "stage"));

        TransitGateway held = gateway(made);
        assertEquals(List.of("by hand", "enable", List.of("10.90.0.0/24", "10.92.0.0/24")),
                List.of(held.getDescription(), held.getOptions().getDnsSupport(),
                        held.getOptions().getTransitGatewayCidrBlocks()));
        assertEquals(Map.of("stage", "a"), tags(made));
    }

    @Test
    void aGatewayHasOneDefaultRouteTableOfEachKind() {
        StackResource made = provisioned(GATEWAY, "{}");
        String first = gateway(made).getOptions().getAssociationDefaultRouteTableId();
        String second = provisioned(ROUTE_TABLE, on(made)).getPhysicalId();
        String chosen = "{\"AssociationDefaultRouteTableId\": \"%1$s\", \"PropagationDefaultRouteTableId\": \"%1$s\"}"
                .formatted(second);
        assertDefaults(made, first);

        StackResource updated = updated(made, "{}", chosen);

        assertDefaults(made, second);
        provisioner.rollbackUpdate(updated);
        assertDefaults(made, first);
    }

    @Test
    void aGatewayWithoutTheDefaultRouteTableItNamesIsNotLeftBehind() {
        assertRefused("InvalidRouteTableID.NotFound",
                "Transit Gateway Route Table tgw-rtb-0123456789abcdef0 was deleted or does not exist.",
                () -> provisioned(GATEWAY, "{\"AssociationDefaultRouteTableId\": \"tgw-rtb-0123456789abcdef0\"}"));

        assertEquals(List.of(), ec2.describeTransitGateways(REGION, List.of(), Map.of()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"EncryptionSupportState", "Id", "TransitGatewayArn"})
    void aTemplateThatSetsAReadOnlyPropertyMakesNoGateway(String property) {
        ProvisionContexts.assertReadOnlyRefused(provisioner, GATEWAY, OLD, property, "\"mine\"");

        assertEquals(List.of(), ec2.describeTransitGateways(REGION, List.of(), Map.of()));
    }

    @Test
    void aTemplateThatSetsTheReadOnlyRouteTableIdMakesNoRouteTable() {
        StackResource gateway = provisioned(GATEWAY, "{}");

        ProvisionContexts.assertReadOnlyRefused(provisioner, ROUTE_TABLE, on(gateway), "TransitGatewayRouteTableId",
                "\"mine\"");

        assertEquals(1, routeTables(gateway).size());
    }

    @Test
    void anotherAmazonSideAsnReplacesTheGateway() {
        StackResource made = provisioned(GATEWAY, OLD);

        StackResource moved = updated(made, OLD, OLD.replace("4200000001", "4200000002"));

        assertNotEquals(made.getPhysicalId(), moved.getPhysicalId());
        assertEquals(4200000002L, gateway(moved).getOptions().getAmazonSideAsn());
        provisioner.rollbackUpdate(moved);
        assertEquals(made.getPhysicalId(), moved.getPhysicalId());
        assertEquals(made.getAttributes(), moved.getAttributes());
        assertEquals(List.of(made.getPhysicalId()), ec2.describeTransitGateways(REGION, List.of(), Map.of()).stream()
                .map(TransitGateway::getTransitGatewayId).toList());
    }

    @Test
    void aRouteTableKeepsItsIdWhenItsTagsChange() {
        StackResource gateway = provisioned(GATEWAY, "{}");
        String before = on(gateway).replace("}", ", \"Tags\": [{\"Key\": \"team\", \"Value\": \"a\"}]}");
        StackResource made = provisioned(ROUTE_TABLE, before);
        assertEquals(made.getPhysicalId(), made.getAttributes().get("TransitGatewayRouteTableId"));

        StackResource updated = updated(made, before, before.replace("team", "stage"));

        assertEquals(made.getPhysicalId(), updated.getPhysicalId());
        assertEquals(Map.of("stage", "a"), tags(updated));
        provisioner.rollbackUpdate(updated);
        assertEquals(Map.of("team", "a"), tags(updated));
        provisioner.delete(updated, REGION);
        provisioner.delete(updated, REGION);
        assertEquals(1, routeTables(gateway).size());
    }

    /** A stack from before these types had a provisioner holds IDs that EC2 never gave. */
    @ParameterizedTest
    @ValueSource(strings = {GATEWAY, ROUTE_TABLE})
    void aStubIsGoneAlready(String type) {
        provisioner.delete(type, "Made-0123abcd", REGION);
    }

    private void assertBefore(TransitGateway held) {
        TransitGatewayOptions options = held.getOptions();
        assertEquals(List.of("before", "enable", "disable", "disable", "enable", "enable", "enable",
                        List.of("10.90.0.0/24"), Map.of("team", "a")),
                List.of(held.getDescription(), options.getAutoAcceptSharedAttachments(), options.getDnsSupport(),
                        options.getVpnEcmpSupport(), options.getSecurityGroupReferencingSupport(),
                        options.getDefaultRouteTableAssociation(), options.getDefaultRouteTablePropagation(),
                        options.getTransitGatewayCidrBlocks(),
                        Ec2Tags.current(ec2, REGION, held.getTransitGatewayId())));
        assertDefaults(held, options.getAssociationDefaultRouteTableId());
    }

    private void assertDefaults(StackResource gateway, String table) {
        assertDefaults(gateway(gateway), table);
    }

    /** The gateway names the table for both, and no other of its tables says that it is a default one. */
    private void assertDefaults(TransitGateway gateway, String table) {
        assertEquals(List.of(table, table), List.of(gateway.getOptions().getAssociationDefaultRouteTableId(),
                gateway.getOptions().getPropagationDefaultRouteTableId()));
        List<TransitGatewayRouteTable> tables = routeTables(gateway.getTransitGatewayId());
        assertEquals(List.of(table), tables.stream().filter(TransitGatewayRouteTable::isDefaultAssociationRouteTable)
                .map(TransitGatewayRouteTable::getTransitGatewayRouteTableId).toList());
        assertEquals(List.of(table), tables.stream().filter(TransitGatewayRouteTable::isDefaultPropagationRouteTable)
                .map(TransitGatewayRouteTable::getTransitGatewayRouteTableId).toList());
    }

    private TransitGateway gateway(StackResource resource) {
        return ec2.describeTransitGateways(REGION, List.of(resource.getPhysicalId()), Map.of()).getFirst();
    }

    private List<TransitGatewayRouteTable> routeTables(StackResource gateway) {
        return routeTables(gateway.getPhysicalId());
    }

    private List<TransitGatewayRouteTable> routeTables(String gatewayId) {
        return ec2.describeTransitGatewayRouteTables(REGION, List.of(),
                Map.of("transit-gateway-id", List.of(gatewayId)));
    }

    private Map<String, String> tags(StackResource resource) {
        return new TreeMap<>(Ec2Tags.current(ec2, REGION, resource.getPhysicalId()));
    }

    private static String on(StackResource gateway) {
        return "{\"TransitGatewayId\": \"" + gateway.getPhysicalId() + "\"}";
    }

    private StackResource provisioned(String type, String properties) {
        return ProvisionContexts.provisionCreate(provisioner, type, properties);
    }

    private StackResource updated(StackResource current, String before, String properties) {
        return ProvisionContexts.provisionUpdate(provisioner, current, before, properties);
    }
}
