package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.TransitGateway;
import io.floci.aws.services.ec2.model.TransitGatewayOptions;
import io.floci.aws.services.ec2.model.TransitGatewayRouteTable;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class Ec2TransitGatewayDefaultRouteTableTest {

    private static final String REGION = "us-east-1";
    private final Ec2Service service =
            Ec2ServiceFixtures.mockModeService(new InMemoryStorageFactory(Ec2ServiceFixtures.ACCOUNT));

    @Test
    void anotherDefaultRouteTableTakesTheMarkerFromTheEarlierOne() {
        TransitGateway gateway = service.createTransitGateway(REGION, null, null, List.of());
        String first = gateway.getOptions().getAssociationDefaultRouteTableId();
        String second = service.createTransitGatewayRouteTable(REGION, gateway.getTransitGatewayId(), List.of())
                .getTransitGatewayRouteTableId();

        change(gateway, second, null);
        assertEquals(List.of(second), defaults("default-association-route-table"));
        assertEquals(List.of(first), defaults("default-propagation-route-table"));

        change(gateway, first, second);
        assertEquals(List.of(first), defaults("default-association-route-table"));
        assertEquals(List.of(second), defaults("default-propagation-route-table"));
    }

    private void change(TransitGateway gateway, String association, String propagation) {
        TransitGatewayOptions options = new TransitGatewayOptions();
        options.setAssociationDefaultRouteTableId(association);
        options.setPropagationDefaultRouteTableId(propagation);
        service.modifyTransitGateway(REGION, gateway.getTransitGatewayId(), null, options, List.of(), List.of());
    }

    private List<String> defaults(String filter) {
        return service.describeTransitGatewayRouteTables(REGION, List.of(), Map.of(filter, List.of("true"))).stream()
                .map(TransitGatewayRouteTable::getTransitGatewayRouteTableId).toList();
    }
}
