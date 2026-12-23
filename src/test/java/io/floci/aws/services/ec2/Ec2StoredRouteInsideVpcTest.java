package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.model.Route;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A route that storage holds to a block inside the VPC, with a target a new request for it would be refused, as one
 * written before the target was checked: it is still described and deleted, and only a request that writes a route
 * is held to the rule.
 */
class Ec2StoredRouteInsideVpcTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000422";
    private static final String INSIDE = "10.70.1.0/24";
    private static final String GATEWAY = "igw-0stored0before0";

    private Ec2Service service;
    private String tableId;

    @BeforeEach
    void storeARouteTheRuleWouldRefuse() {
        InMemoryStorageFactory factory = new InMemoryStorageFactory(ACCOUNT);
        service = new Ec2Service(config(), mock(Ec2ContainerManager.class), mock(Ec2PortForwardManager.class),
                mock(AmiImageResolver.class), mock(Ec2ImageCatalog.class), new Ec2InstanceTypeCatalog(), factory);
        String vpcId = service.createVpc(REGION, "10.70.0.0/16", false).getVpcId();
        tableId = service.createRouteTable(REGION, vpcId).getRouteTableId();
        AccountAwareStorageBackend<RouteTable> tables = factory.create("ec2", "ec2-route-tables.json",
                new TypeReference<Map<String, RouteTable>>() {});
        String key = REGION + "::" + tableId;
        RouteTable stored = tables.get(key).orElseThrow();
        List<Route> routes = new ArrayList<>(stored.getRoutes());
        routes.add(new Route(INSIDE, GATEWAY, "CreateRoute"));
        stored.setRoutes(routes);
        tables.put(key, stored);
    }

    @Test
    void theStoredRouteIsStillDescribed() {
        Route route = describedRoute();

        assertEquals(GATEWAY, route.getGatewayId());
    }

    @Test
    void theStoredRouteIsStillDeleted() {
        service.deleteRoute(REGION, tableId, INSIDE, null, null);

        assertTrue(service.describeRouteTables(REGION, List.of(tableId), Map.of()).getFirst().getRoutes().stream()
                .noneMatch(route -> INSIDE.equals(route.getDestinationCidrBlock())));
    }

    @Test
    void repeatingTheStoredRouteWritesNothingAndIsNotRefused() {
        service.createRoute(REGION, tableId, INSIDE, null, null, GATEWAY, null, null, null);

        assertEquals(GATEWAY, describedRoute().getGatewayId());
    }

    @Test
    void repointingTheStoredRouteToAnotherTargetTheRuleRefusesIsRefusedAndLeavesIt() {
        AwsException error = assertThrows(AwsException.class, () -> service.replaceRoute(REGION, tableId, INSIDE,
                null, null, "igw-0another0gateway0", null, null));

        assertEquals("InvalidParameterValue", error.getErrorCode());
        assertEquals(GATEWAY, describedRoute().getGatewayId());
    }

    private Route describedRoute() {
        return service.describeRouteTables(REGION, List.of(tableId), Map.of()).getFirst().getRoutes().stream()
                .filter(route -> INSIDE.equals(route.getDestinationCidrBlock())).findFirst().orElseThrow();
    }

    private static EmulatorConfig config() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.Ec2ServiceConfig ec2 = mock(EmulatorConfig.Ec2ServiceConfig.class);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.services()).thenReturn(services);
        when(services.ec2()).thenReturn(ec2);
        when(ec2.mock()).thenReturn(true);
        when(ec2.mockPublicAddresses()).thenReturn(EmulatorConfig.Ec2ServiceConfig.MockPublicAddresses.NONE);
        return config;
    }
}
