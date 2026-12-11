package io.floci.aws.services.ec2;

import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.ec2.model.Route;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.TransitGatewayVpcAttachment;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;

class Ec2TransitGatewayRouteStateIndexTest {
    private static final String ACCOUNT = Ec2ServiceFixtures.ACCOUNT;
    private static final String REGION = "us-east-1";
    private final InMemoryStorage<String, RouteTable> tables = new InMemoryStorage<>();
    private final CountingAttachments attachments = new CountingAttachments();
    private Ec2Service service;

    @BeforeEach
    void initializeDefaultResourcesBeforeMeasuringTheDescribe() {
        service = Ec2ServiceFixtures.mockModeService(new InMemoryStorageFactory(ACCOUNT)
                .withStore("ec2-route-tables.json", tables)
                .withStore("ec2-transit-gateway-vpc-attachments.json", attachments));
        service.describeRouteTables(REGION, List.of(), Map.of());
        attachments.scans = 0;
    }

    @Test
    void distinctPairsShareOneFreshAccountAndRegionAttachmentScanPerDescribe() {
        List<String> identifiers = new ArrayList<>();
        for (int index = 0; index < 6; index++) {
            String id = "rtb-index-" + index;
            identifiers.add(id);
            storeTable(id, "vpc-index-" + index, "tgw-index-" + index);
        }
        storeAttachment(ACCOUNT, REGION, "available", 0, "available");
        storeAttachment(ACCOUNT, REGION, "deleted", 1, "deleted");
        storeAttachment(ACCOUNT, REGION, "pending", 2, "pending");
        storeAttachment("999999999999", REGION, "foreign-account", 3, "available");
        storeAttachment(ACCOUNT, "us-west-2", "foreign-region", 4, "available");

        List<RouteTable> described = service.describeRouteTables(ACCOUNT, REGION, identifiers, List.of());
        assertEquals(6, described.size());
        for (RouteTable table : described) {
            String expected = table.getRouteTableId().equals("rtb-index-0") ? "active" : "blackhole";
            assertEquals(expected, table.getRoutes().getFirst().getState(), table.getRouteTableId());
        }
        assertEquals(1, attachments.scans, "distinct VPC/gateway pairs share the describe's attachment snapshot");

        storeAttachment(ACCOUNT, REGION, "available", 0, "deleted");
        attachments.scans = 0;
        List<RouteTable> refreshed = service.describeRouteTables(ACCOUNT, REGION, identifiers, List.of());
        for (RouteTable table : refreshed) {
            assertEquals("blackhole", table.getRoutes().getFirst().getState(), table.getRouteTableId());
        }
        assertEquals(1, attachments.scans, "a later describe reads a fresh snapshot");
    }

    @Test
    void aDescribeWithoutTransitGatewayRoutesDoesNotScanAttachments() {
        storeTable("rtb-index-igw", "vpc-index-igw", null);
        List<RouteTable> described = service.describeRouteTables(ACCOUNT, REGION, List.of("rtb-index-igw"), List.of());
        assertEquals(1, described.size());
        assertEquals("igw-index", described.getFirst().getRoutes().getFirst().getGatewayId());
        assertEquals(0, attachments.scans);
    }

    private void storeTable(String id, String vpc, String gateway) {
        Route route = new Route("198.51.100.0/24", gateway == null ? "igw-index" : null, "CreateRoute");
        route.setTransitGatewayId(gateway);
        RouteTable table = new RouteTable();
        table.setRouteTableId(id);
        table.setVpcId(vpc);
        table.setOwnerId(ACCOUNT);
        table.setRegion(REGION);
        table.setRoutes(List.of(route));
        tables.put(ACCOUNT + "/" + REGION + "::" + id, table);
    }

    private void storeAttachment(String account, String region, String id, int pair, String state) {
        TransitGatewayVpcAttachment attachment = new TransitGatewayVpcAttachment();
        attachment.setTransitGatewayAttachmentId("tgw-attach-" + id);
        attachment.setTransitGatewayId("tgw-index-" + pair);
        attachment.setVpcId("vpc-index-" + pair);
        attachment.setVpcOwnerId(account);
        attachment.setRegion(region);
        attachment.setState(state);
        attachments.put(account + "/" + region + "::tgw-attach-" + id, attachment);
    }

    private static final class CountingAttachments extends InMemoryStorage<String, TransitGatewayVpcAttachment> {
        private int scans;

        @Override
        public List<TransitGatewayVpcAttachment> scan(Predicate<String> keyFilter) {
            scans++;
            return super.scan(keyFilter);
        }
    }
}
