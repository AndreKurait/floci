package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Address;
import software.amazon.awssdk.services.ec2.model.AutoProvisionZonesState;
import software.amazon.awssdk.services.ec2.model.AutoScalingIpsState;
import software.amazon.awssdk.services.ec2.model.AvailabilityMode;
import software.amazon.awssdk.services.ec2.model.AvailabilityZoneAddress;
import software.amazon.awssdk.services.ec2.model.CreateNatGatewayRequest;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.NatGateway;
import software.amazon.awssdk.services.ec2.model.NatGatewayAddress;
import software.amazon.awssdk.services.ec2.model.NatGatewayState;
import software.amazon.awssdk.services.ec2.model.RouteTable;
import software.amazon.awssdk.services.ec2.model.ServiceManaged;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** NAT gateways of a VPC instead of a subnet, with an address in each zone they serve. */
@QuarkusTest
class Ec2RegionalNatGatewayZonesIntegrationTest {

    private static final AtomicLong ACCOUNTS = new AtomicLong(868800000000L);
    private static final String A = "us-east-1a";
    private static final String B = "us-east-1b";

    @TestHTTPResource
    URI baseUri;

    private Ec2Client ec2;
    private String vpc;
    private String internetGateway;

    @BeforeEach
    void aVpcWithAnInternetGateway() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), Long.toString(ACCOUNTS.incrementAndGet()), Region.US_EAST_1,
                baseUri);
        vpc = ec2.createVpc(request -> request.cidrBlock("10.31.0.0/16")).vpc().vpcId();
        internetGateway = ec2.createInternetGateway().internetGateway().internetGatewayId();
        ec2.attachInternetGateway(request -> request.vpcId(vpc).internetGatewayId(internetGateway));
    }

    @AfterEach
    void close() {
        ec2.close();
    }

    @Test
    void aGatewayWithoutZonesFollowsTheInterfacesOfItsVpc() {
        String inA = networkInterface(subnet(A, 1));
        String subnetB = subnet(B, 2);

        NatGateway created = create(request -> { });
        assertEquals(AvailabilityMode.REGIONAL, created.availabilityMode());
        assertEquals(AutoProvisionZonesState.ENABLED, created.autoProvisionZones());
        assertEquals(AutoScalingIpsState.ENABLED, created.autoScalingIps());
        assertEquals(vpc, created.vpcId());
        assertNull(created.subnetId());
        assertEquals(List.of(A), zones(created));

        NatGatewayAddress first = created.natGatewayAddresses().getFirst();
        assertEquals(zoneId(A), first.availabilityZoneId());
        assertNull(first.networkInterfaceId());
        assertNull(first.isPrimary());
        Address managed = address(first.allocationId());
        assertEquals(ServiceManaged.RNAT, managed.serviceManaged());
        assertEquals(first.publicIp(), managed.publicIp());
        assertEquals(first.associationId(), managed.associationId());
        assertError("InvalidIPAddress.InUse",
                () -> ec2.releaseAddress(request -> request.allocationId(first.allocationId())));

        String inB = networkInterface(subnetB);
        NatGateway both = describe(created.natGatewayId());
        assertEquals(List.of(A, B), zones(both));
        assertEquals(first, both.natGatewayAddresses().getFirst());
        assertEquals(List.of(), ec2.describeNatGateways(request -> request.filter(
                filter -> filter.name("subnet-id").values(subnetB))).natGateways());

        ec2.deleteNetworkInterface(request -> request.networkInterfaceId(inB));
        NatGateway one = describe(created.natGatewayId());
        assertEquals(List.of(first), one.natGatewayAddresses());
        assertEquals(List.of(first.allocationId()), allocations());

        ec2.deleteNatGateway(request -> request.natGatewayId(created.natGatewayId()));
        assertEquals(List.of(), allocations());
        ec2.deleteNetworkInterface(request -> request.networkInterfaceId(inA));
    }

    @Test
    void aGatewayHasTheElasticIpsGivenForEachZone() {
        networkInterface(subnet("us-east-1c", 3));
        String first = elasticIp();
        String second = elasticIp();
        String third = elasticIp();

        NatGateway created = create(request -> request.availabilityZoneAddresses(
                AvailabilityZoneAddress.builder().availabilityZone(A).allocationIds(first, second).build(),
                AvailabilityZoneAddress.builder().availabilityZoneId(zoneId(B)).allocationIds(third).build()));
        for (NatGateway gateway : List.of(created, describe(created.natGatewayId()))) {
            assertEquals(AutoProvisionZonesState.DISABLED, gateway.autoProvisionZones());
            assertEquals(AutoScalingIpsState.DISABLED, gateway.autoScalingIps());
            assertEquals(Map.of(first, A, second, A, third, B), gateway.natGatewayAddresses().stream()
                    .collect(Collectors.toMap(NatGatewayAddress::allocationId, NatGatewayAddress::availabilityZone)));
        }
        assertNull(address(first).serviceManaged());
        assertNotNull(address(third).associationId());
        assertError("InvalidIPAddress.InUse", () -> ec2.releaseAddress(request -> request.allocationId(third)));

        ec2.deleteNatGateway(request -> request.natGatewayId(created.natGatewayId()));
        assertNull(address(third).associationId());
        ec2.releaseAddress(request -> request.allocationId(third));
    }

    @Test
    void anElasticIpInUseFailsTheGatewayAsItDoesAZonalOne() {
        String taken = elasticIp();
        NatGateway holder = create(request -> request.availabilityZoneAddresses(zone(A, taken)));
        int tables = routeTables().size();

        NatGateway failed = create(request -> request.availabilityZoneAddresses(zone(B, taken)));
        assertEquals(NatGatewayState.FAILED, failed.state());
        assertEquals("Resource.AlreadyAssociated", failed.failureCode());
        assertEquals(List.of(), failed.natGatewayAddresses());
        assertEquals(tables, routeTables().size());
        assertEquals(holder.natGatewayAddresses().getFirst().associationId(), address(taken).associationId());

    }

    @Test
    void aVpcWithoutAnInternetGatewayGetsAFailedGatewayThatHoldsNothing() {
        String taken = elasticIp();
        create(request -> request.availabilityZoneAddresses(zone(A, taken)));
        String bare = ec2.createVpc(request -> request.cidrBlock("10.32.0.0/16")).vpc().vpcId();
        String subnet = ec2.createSubnet(request -> request.vpcId(bare).cidrBlock("10.32.1.0/24")
                .availabilityZone(A)).subnet().subnetId();
        String inA = networkInterface(subnet);
        List<String> allocations = allocations();

        for (NatGateway gateway : List.of(create(request -> request.vpcId(bare)),
                create(request -> request.vpcId(bare).availabilityZoneAddresses(zone(A, taken))))) {
            NatGateway failed = describe(gateway.natGatewayId());
            assertEquals(NatGatewayState.FAILED, failed.state());
            assertEquals("Gateway.NotAttached", failed.failureCode());
            assertEquals("Network " + bare + " has no Internet gateway attached", failed.failureMessage());
            assertEquals(List.of(), failed.natGatewayAddresses());
            assertNull(failed.routeTableId());
        }
        assertEquals(allocations, allocations());

        ec2.deleteNetworkInterface(request -> request.networkInterfaceId(inA));
        ec2.deleteSubnet(request -> request.subnetId(subnet));
        ec2.deleteVpc(request -> request.vpcId(bare));
    }

    @Test
    void theGatewaysRouteTableIsItsOwn() {
        String subnet = subnet(A, 1);
        NatGateway gateway = create(request -> { });
        String own = gateway.routeTableId();
        RouteTable table = routeTables().stream().filter(each -> own.equals(each.routeTableId())).findFirst()
                .orElseThrow();
        assertTrue(table.routes().stream().anyMatch(route -> "0.0.0.0/0".equals(route.destinationCidrBlock())
                && internetGateway.equals(route.gatewayId())), table.toString());

        assertError("InvalidParameterValue",
                () -> ec2.associateRouteTable(request -> request.routeTableId(own).subnetId(subnet)));
        String other = ec2.createRouteTable(request -> request.vpcId(vpc)).routeTable().routeTableId();
        String association = ec2.associateRouteTable(request -> request.routeTableId(other).subnetId(subnet))
                .associationId();
        assertError("InvalidParameterValue", () -> ec2.replaceRouteTableAssociation(
                request -> request.associationId(association).routeTableId(own)));
        assertError("DependencyViolation", () -> ec2.deleteRouteTable(request -> request.routeTableId(own)));
        ec2.createRoute(request -> request.routeTableId(other).destinationCidrBlock("0.0.0.0/0")
                .natGatewayId(gateway.natGatewayId()));

        ec2.deleteNatGateway(request -> request.natGatewayId(gateway.natGatewayId()));
        assertTrue(routeTables().stream().noneMatch(each -> own.equals(each.routeTableId())));
    }

    @Test
    void theVpcStaysWhileItHasTheGatewayAndItsSubnetsDoNot() {
        String subnet = subnet(A, 1);
        NatGateway gateway = create(request -> { });

        ec2.deleteSubnet(request -> request.subnetId(subnet));
        ec2.detachInternetGateway(request -> request.vpcId(vpc).internetGatewayId(internetGateway));
        assertError("DependencyViolation", () -> ec2.deleteVpc(request -> request.vpcId(vpc)));
        ec2.deleteNatGateway(request -> request.natGatewayId(gateway.natGatewayId()));
        ec2.deleteVpc(request -> request.vpcId(vpc));
    }

    @Test
    void aRepeatedClientTokenGivesTheSameGateway() {
        String elasticIp = elasticIp();
        Consumer<CreateNatGatewayRequest.Builder> request =
                each -> each.clientToken("regional-token").availabilityZoneAddresses(zone(A, elasticIp));
        String first = create(request).natGatewayId();
        assertEquals(first, create(request).natGatewayId());
        assertError("IdempotentParameterMismatch",
                () -> create(each -> each.clientToken("regional-token").availabilityZoneAddresses(zone(B, elasticIp))));
        assertError("IdempotentParameterMismatch", () -> create(each -> each.clientToken("regional-token")));
        assertEquals(1, gateways().size());
    }

    @Test
    void aDryRunLeavesNothing() {
        String elasticIp = elasticIp();
        int tables = routeTables().size();
        assertError("DryRunOperation",
                () -> create(request -> request.dryRun(true).availabilityZoneAddresses(zone(A, elasticIp))));
        assertError("InvalidAllocationID.NotFound", () -> create(request -> request.dryRun(true)
                .availabilityZoneAddresses(zone(A, "eipalloc-0123456789abcdef0"))));
        assertEquals(List.of(), gateways());
        assertEquals(tables, routeTables().size());
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            SubnetId,               InvalidParameterCombination
            AllocationId,           InvalidParameterCombination
            PrivateIpAddress,       InvalidParameterCombination
            SecondaryAllocationIds, InvalidParameterCombination
            private,                InvalidParameterCombination
            zonal,                  InvalidParameterCombination
            no VPC,                 MissingParameter
            unknown VPC,            InvalidVpcID.NotFound
            unknown zone,           InvalidParameterValue
            no zone,                MissingParameter
            no Elastic IP,          MissingParameter
            unknown Elastic IP,     InvalidAllocationID.NotFound
            Elastic IP twice,       InvalidParameterValue
            zone twice,             InvalidParameterValue
            """)
    void aRequestThatDoesNotFitIsRefusedAndLeavesNothing(String what, String code) {
        String subnet = subnet(A, 1);
        String elasticIp = elasticIp();
        int tables = routeTables().size();
        assertError(code, () -> create(request -> {
            switch (what) {
                case "SubnetId" -> request.subnetId(subnet);
                case "AllocationId" -> request.allocationId(elasticIp);
                case "PrivateIpAddress" -> request.privateIpAddress("10.31.1.9");
                case "SecondaryAllocationIds" -> request.secondaryAllocationIds(elasticIp);
                case "private" -> request.connectivityType("private");
                case "zonal" -> request.availabilityMode("zonal").subnetId(subnet).allocationId(elasticIp)
                        .availabilityZoneAddresses(zone(A, elasticIp()));
                case "no VPC" -> request.vpcId(null);
                case "unknown VPC" -> request.vpcId("vpc-0123456789abcdef0");
                case "unknown zone" -> request.availabilityZoneAddresses(zone("us-east-1z", elasticIp));
                case "no zone" -> request.availabilityZoneAddresses(zone(null, elasticIp));
                case "no Elastic IP" -> request.availabilityZoneAddresses(zone(A));
                case "unknown Elastic IP" ->
                        request.availabilityZoneAddresses(zone(A, "eipalloc-0123456789abcdef0"));
                case "Elastic IP twice" ->
                        request.availabilityZoneAddresses(zone(A, elasticIp), zone(B, elasticIp));
                case "zone twice" ->
                        request.availabilityZoneAddresses(zone(A, elasticIp), zone(A, elasticIp()));
                default -> throw new IllegalArgumentException(what);
            }
        }));
        assertEquals(List.of(), gateways());
        assertEquals(tables, routeTables().size());
        assertNull(address(elasticIp).associationId());
    }

    @Test
    void theVpcOfAZonalRequestIsTheOneOfItsSubnet() {
        String subnet = subnet(A, 1);
        String elasticIp = elasticIp();
        String other = ec2.createVpc(request -> request.cidrBlock("10.32.0.0/16")).vpc().vpcId();
        Consumer<CreateNatGatewayRequest.Builder> zonal =
                request -> request.availabilityMode((String) null).subnetId(subnet).allocationId(elasticIp);
        assertError("InvalidParameterCombination", () -> create(zonal.andThen(request -> request.vpcId(other))));
        assertEquals(AvailabilityMode.ZONAL, create(zonal).availabilityMode());
    }

    private NatGateway create(Consumer<CreateNatGatewayRequest.Builder> change) {
        CreateNatGatewayRequest.Builder request = CreateNatGatewayRequest.builder().vpcId(vpc)
                .availabilityMode(AvailabilityMode.REGIONAL);
        change.accept(request);
        return ec2.createNatGateway(request.build()).natGateway();
    }

    private NatGateway describe(String id) {
        return ec2.describeNatGateways(request -> request.natGatewayIds(id)).natGateways().getFirst();
    }

    private List<NatGateway> gateways() {
        return ec2.describeNatGateways().natGateways();
    }

    private List<RouteTable> routeTables() {
        return ec2.describeRouteTables(request -> request.filters(filter -> filter.name("vpc-id").values(vpc)))
                .routeTables();
    }

    private String subnet(String zone, int octet) {
        return ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock("10.31." + octet + ".0/24")
                .availabilityZone(zone)).subnet().subnetId();
    }

    private String networkInterface(String subnet) {
        return ec2.createNetworkInterface(request -> request.subnetId(subnet)).networkInterface()
                .networkInterfaceId();
    }

    private String elasticIp() {
        return ec2.allocateAddress(request -> request.domain("vpc")).allocationId();
    }

    private Address address(String allocation) {
        return ec2.describeAddresses(request -> request.allocationIds(allocation)).addresses().getFirst();
    }

    private List<String> allocations() {
        return ec2.describeAddresses().addresses().stream().map(Address::allocationId).toList();
    }

    private String zoneId(String zone) {
        return ec2.describeAvailabilityZones(request -> request.zoneNames(zone)).availabilityZones().getFirst()
                .zoneId();
    }

    private static List<String> zones(NatGateway gateway) {
        return gateway.natGatewayAddresses().stream().map(NatGatewayAddress::availabilityZone).toList();
    }

    private static AvailabilityZoneAddress zone(String zone, String... allocations) {
        return AvailabilityZoneAddress.builder().availabilityZone(zone).allocationIds(allocations).build();
    }

    private static void assertError(String code, Runnable request) {
        assertEquals(code, assertThrows(Ec2Exception.class, request::run).awsErrorDetails().errorCode());
    }
}
