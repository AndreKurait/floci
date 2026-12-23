package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.TransitGateway;
import io.floci.aws.services.ec2.model.TransitGatewayOptions;
import io.floci.aws.services.ec2.model.TransitGatewayPeeringAttachment;
import io.floci.aws.services.ec2.model.TransitGatewayRouteTable;
import io.floci.aws.services.ec2.model.TransitGatewayVpcAttachment;
import io.floci.aws.testing.Ec2ServiceFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.AbstractMap.SimpleEntry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The transit gateway describe filters whose names the service accepts, each answered from what the gateway,
 * attachment or route table stores: a filter that does not match must leave the resource out, not return every one.
 * The names are those of the Filter.N lists in the API reference of DescribeTransitGateways,
 * DescribeTransitGatewayVpcAttachments, DescribeTransitGatewayAttachments, DescribeTransitGatewayPeeringAttachments
 * and DescribeTransitGatewayRouteTables.
 */
class Ec2DescribeTransitGatewaysFilterServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = Ec2ServiceFixtures.ACCOUNT;
    // A value that nothing has for any filter.
    private static final String NO_SUCH_VALUE = "floci-no-such-value";

    private final Ec2Service service = mockModeService();

    // The first gateway keeps the default route table for association and propagation, the second turns both off.
    private TransitGateway hub;
    private TransitGateway spoke;
    private TransitGatewayVpcAttachment hubAttachment;
    private TransitGatewayVpcAttachment spokeAttachment;
    private TransitGatewayRouteTable hubDefaultTable;
    private TransitGatewayRouteTable hubCustomTable;
    private TransitGatewayPeeringAttachment peering;

    @BeforeEach
    void createFixtures() {
        hub = service.createTransitGateway(REGION, "hub", null, List.of(new Tag("Name", "hub")));
        TransitGatewayOptions unassociated = new TransitGatewayOptions();
        unassociated.setDefaultRouteTableAssociation("disable");
        unassociated.setDefaultRouteTablePropagation("disable");
        unassociated.setAutoAcceptSharedAttachments("enable");
        spoke = service.createTransitGateway(REGION, "spoke", unassociated, List.of());

        hubAttachment = attach(hub, "10.90.0.0/16", List.of(new Tag("Name", "hub-attachment")));
        spokeAttachment = attach(spoke, "10.91.0.0/16", List.of());

        String defaultTableId = hub.getOptions().getAssociationDefaultRouteTableId();
        hubDefaultTable = service.describeTransitGatewayRouteTables(REGION, List.of(defaultTableId), Map.of())
                .getFirst();
        hubCustomTable = service.createTransitGatewayRouteTable(REGION, hub.getTransitGatewayId(),
                List.of(new Tag("Name", "custom")));

        peering = service.createTransitGatewayPeeringAttachment(REGION, hub.getTransitGatewayId(),
                spoke.getTransitGatewayId(), ACCOUNT, REGION, null, List.of(new Tag("Name", "link")));
    }

    private TransitGatewayVpcAttachment attach(TransitGateway gateway, String vpcCidr, List<Tag> tags) {
        String vpcId = service.createVpc(REGION, vpcCidr, false).getVpcId();
        String subnetId = service.createSubnet(REGION, vpcId, vpcCidr.replace(".0.0/16", ".1.0/24"), "us-east-1a")
                .getSubnetId();
        return service.createTransitGatewayVpcAttachment(REGION, gateway.getTransitGatewayId(), vpcId,
                List.of(subnetId), null, tags);
    }

    @Test
    void gatewayOptionFiltersAreAnsweredFromTheOptionsTheGatewayStores() {
        assertEquals(ids(hub), gateways("options.default-route-table-association", "enable"));
        assertEquals(ids(spoke), gateways("options.default-route-table-association", "disable"));
        assertEquals(ids(hub), gateways("options.default-route-table-propagation", "enable"));
        assertEquals(ids(spoke), gateways("options.default-route-table-propagation", "disable"));
        assertEquals(ids(spoke), gateways("options.auto-accept-shared-attachments", "enable"));
        assertEquals(ids(hub), gateways("options.auto-accept-shared-attachments", "disable"));
        assertEquals(ids(hub), gateways("options.association-default-route-table-id",
                hub.getOptions().getAssociationDefaultRouteTableId()));
        assertEquals(ids(hub, spoke), gateways("options.dns-support", "enable"));
        assertEquals(ids(hub), gateways("tag:Name", "hub"));
    }

    @Test
    void noAcceptedGatewayFilterNameMatchesEveryGatewayForAValueNoGatewayHas() {
        assertEquals(List.of(), matchingForAbsentValue(Ec2Service.DESCRIBE_TRANSIT_GATEWAYS_FILTER_NAMES,
                this::gateways));
    }

    @Test
    void aGatewayFilterWithoutValuesMatchesNoGatewayWhateverItsName() {
        assertEquals(List.of(), matchingWithoutValues(Ec2Service.DESCRIBE_TRANSIT_GATEWAYS_FILTER_NAMES,
                this::gateways));
    }

    @Test
    void attachmentsAnswerTheAssociationFiltersOnlyForTheAttachmentsThatHaveAnAssociation() {
        String hubTable = hub.getOptions().getAssociationDefaultRouteTableId();

        assertEquals(ids(hubAttachment), attachments("association.state", "associated"));
        assertEquals(Set.of(), attachments("association.state", "disassociated"));
        assertEquals(ids(hubAttachment), attachments("association.transit-gateway-route-table-id", hubTable));
        assertEquals(Set.of(), attachments("association.transit-gateway-route-table-id",
                hubCustomTable.getTransitGatewayRouteTableId()));
    }

    @Test
    void attachmentsAnswerTheOwnerFiltersFromTheOwnersTheAttachmentStores() {
        assertEquals(ids(hubAttachment, spokeAttachment),
                attachments("transit-gateway-owner-id", hubAttachment.getTransitGatewayOwnerId()));
        assertEquals(ids(hubAttachment, spokeAttachment),
                attachments("resource-owner-id", hubAttachment.getVpcOwnerId()));
        assertEquals(ids(hubAttachment, spokeAttachment), attachments("vpc-owner-id", hubAttachment.getVpcOwnerId()));
        assertEquals(Set.of(), attachments("transit-gateway-owner-id", "999999999999"));
        assertEquals(Set.of(), attachments("resource-owner-id", "999999999999"));
    }

    @Test
    void attachmentsAnswerTheFiltersTheVpcAttachmentCallAnswers() {
        assertEquals(ids(spokeAttachment), attachments("transit-gateway-id", spoke.getTransitGatewayId()));
        assertEquals(ids(hubAttachment), attachments("vpc-id", hubAttachment.getVpcId()));
        assertEquals(ids(hubAttachment), attachments("resource-id", hubAttachment.getVpcId()));
        assertEquals(ids(hubAttachment, spokeAttachment), attachments("resource-type", "vpc"));
        assertEquals(ids(hubAttachment), attachments("tag:Name", "hub-attachment"));
    }

    @Test
    void noAcceptedAttachmentFilterNameMatchesEveryAttachmentForAValueNoAttachmentHas() {
        assertEquals(List.of(), matchingForAbsentValue(Ec2Service.DESCRIBE_TRANSIT_GATEWAY_ATTACHMENTS_FILTER_NAMES,
                this::attachments));
        assertEquals(List.of(), matchingForAbsentValue(
                Ec2Service.DESCRIBE_TRANSIT_GATEWAY_VPC_ATTACHMENTS_FILTER_NAMES, this::vpcAttachments));
    }

    @Test
    void anAttachmentFilterWithoutValuesMatchesNoAttachmentWhateverItsName() {
        assertEquals(List.of(), matchingWithoutValues(Ec2Service.DESCRIBE_TRANSIT_GATEWAY_ATTACHMENTS_FILTER_NAMES,
                this::attachments));
        assertEquals(List.of(), matchingWithoutValues(
                Ec2Service.DESCRIBE_TRANSIT_GATEWAY_VPC_ATTACHMENTS_FILTER_NAMES, this::vpcAttachments));
    }

    @Test
    void theVpcAttachmentCallRefusesTheNamesOnlyTheResourceAgnosticCallTakes() {
        for (String name : List.of("association.state", "association.transit-gateway-route-table-id",
                "resource-owner-id", "transit-gateway-owner-id")) {
            AwsException refused = assertThrows(AwsException.class, () -> vpcAttachments(name, "anything"));

            assertEquals("InvalidParameterValue", refused.getErrorCode(), name);
        }
    }

    @Test
    void peeringAttachmentFiltersAreAnsweredFromTheAttachmentsStateAndOwners() {
        String id = peering.getTransitGatewayAttachmentId();

        assertEquals(Set.of(id), peerings("state", "pendingAcceptance"));
        assertEquals(Set.of(), peerings("state", "available"));
        assertEquals(Set.of(id), peerings("local-owner-id", ACCOUNT));
        assertEquals(Set.of(id), peerings("remote-owner-id", ACCOUNT));
        assertEquals(Set.of(), peerings("remote-owner-id", "999999999999"));
        assertEquals(Set.of(id), peerings("transit-gateway-id", hub.getTransitGatewayId()));
        assertEquals(Set.of(id), peerings("transit-gateway-id", spoke.getTransitGatewayId()));
        assertEquals(Set.of(id), peerings("tag:Name", "link"));
    }

    @Test
    void noAcceptedPeeringFilterNameMatchesEveryAttachmentForAValueNoAttachmentHas() {
        assertEquals(List.of(), matchingForAbsentValue(
                Ec2Service.DESCRIBE_TRANSIT_GATEWAY_PEERING_ATTACHMENTS_FILTER_NAMES, this::peerings));
    }

    @Test
    void aPeeringFilterWithoutValuesMatchesNoAttachmentWhateverItsName() {
        assertEquals(List.of(), matchingWithoutValues(
                Ec2Service.DESCRIBE_TRANSIT_GATEWAY_PEERING_ATTACHMENTS_FILTER_NAMES, this::peerings));
    }

    @Test
    void routeTableFiltersAreAnsweredFromTheTableFlagsAndItsGateway() {
        Set<String> defaultTable = Set.of(hubDefaultTable.getTransitGatewayRouteTableId());
        Set<String> customTable = Set.of(hubCustomTable.getTransitGatewayRouteTableId());

        assertEquals(defaultTable, routeTables("default-association-route-table", "true"));
        assertEquals(customTable, routeTables("default-association-route-table", "false"));
        assertEquals(defaultTable, routeTables("default-propagation-route-table", "true"));
        assertEquals(customTable, routeTables("default-propagation-route-table", "false"));
        assertEquals(customTable, routeTables("transit-gateway-route-table-id",
                hubCustomTable.getTransitGatewayRouteTableId()));
        assertEquals(Set.of(), routeTables("transit-gateway-id", spoke.getTransitGatewayId()));
        assertEquals(customTable, routeTables("tag:Name", "custom"));
    }

    @Test
    void noAcceptedRouteTableFilterNameMatchesEveryTableForAValueNoTableHas() {
        assertEquals(List.of(), matchingForAbsentValue(
                Ec2Service.DESCRIBE_TRANSIT_GATEWAY_ROUTE_TABLES_FILTER_NAMES, this::routeTables));
    }

    @Test
    void aRouteTableFilterWithoutValuesMatchesNoTableWhateverItsName() {
        assertEquals(List.of(), matchingWithoutValues(
                Ec2Service.DESCRIBE_TRANSIT_GATEWAY_ROUTE_TABLES_FILTER_NAMES, this::routeTables));
    }

    @Test
    void aFilterNameNoTransitGatewayDescribeTakesIsRefused() {
        List<BiFunction<String, String[], Set<String>>> describes = List.of(
                this::gateways, this::vpcAttachments, this::attachments, this::peerings, this::routeTables);

        for (BiFunction<String, String[], Set<String>> describe : describes) {
            AwsException refused = assertThrows(AwsException.class, () -> describe.apply("not-a-filter",
                    new String[] {"anything"}));

            assertEquals("InvalidParameterValue", refused.getErrorCode());
        }
    }

    // Every name the call accepts, plus a tag name, that a value nothing has still lets some resource through.
    private List<String> matchingForAbsentValue(Set<String> accepted,
                                                BiFunction<String, String[], Set<String>> describe) {
        List<String> matching = new ArrayList<>();
        for (String name : withTagName(accepted)) {
            if (!describe.apply(name, new String[] {NO_SUCH_VALUE}).isEmpty()) {
                matching.add(name);
            }
        }
        return matching;
    }

    // Every name the call accepts, plus a tag name, that a filter with no values still lets some resource through.
    private List<String> matchingWithoutValues(Set<String> accepted,
                                               BiFunction<String, String[], Set<String>> describe) {
        List<String> matching = new ArrayList<>();
        for (String name : withTagName(accepted)) {
            if (!describe.apply(name, new String[0]).isEmpty()) {
                matching.add(name);
            }
        }
        return matching;
    }

    private static Set<String> withTagName(Set<String> accepted) {
        Set<String> names = new TreeSet<>(accepted);
        names.add("tag:Name");
        return names;
    }

    private static Set<String> ids(TransitGateway... gateways) {
        return List.of(gateways).stream().map(TransitGateway::getTransitGatewayId).collect(Collectors.toSet());
    }

    private static Set<String> ids(TransitGatewayVpcAttachment... attachments) {
        return List.of(attachments).stream().map(TransitGatewayVpcAttachment::getTransitGatewayAttachmentId)
                .collect(Collectors.toSet());
    }

    private static List<Map.Entry<String, List<String>>> filter(String name, String... values) {
        return List.of(new SimpleEntry<>(name, List.of(values)));
    }

    private Set<String> gateways(String name, String... values) {
        return service.describeTransitGateways(REGION, List.of(), filter(name, values)).stream()
                .map(TransitGateway::getTransitGatewayId).collect(Collectors.toSet());
    }

    private Set<String> vpcAttachments(String name, String... values) {
        return service.describeTransitGatewayVpcAttachments(REGION, List.of(), filter(name, values)).stream()
                .map(TransitGatewayVpcAttachment::getTransitGatewayAttachmentId).collect(Collectors.toSet());
    }

    private Set<String> attachments(String name, String... values) {
        return service.describeTransitGatewayAttachments(REGION, List.of(), filter(name, values)).stream()
                .map(TransitGatewayVpcAttachment::getTransitGatewayAttachmentId).collect(Collectors.toSet());
    }

    private Set<String> peerings(String name, String... values) {
        return service.describeTransitGatewayPeeringAttachments(REGION, List.of(), filter(name, values)).stream()
                .map(TransitGatewayPeeringAttachment::getTransitGatewayAttachmentId).collect(Collectors.toSet());
    }

    private Set<String> routeTables(String name, String... values) {
        return service.describeTransitGatewayRouteTables(REGION, List.of(), filter(name, values)).stream()
                .map(TransitGatewayRouteTable::getTransitGatewayRouteTableId).collect(Collectors.toSet());
    }
}
