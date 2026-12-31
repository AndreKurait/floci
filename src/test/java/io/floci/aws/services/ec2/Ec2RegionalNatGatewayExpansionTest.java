package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.Address;
import io.floci.aws.services.ec2.model.NatGateway;
import io.floci.aws.services.ec2.model.NatGatewayAddress;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.Ec2ServiceFixtures.ACCOUNT;
import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** What a reader of the stored gateway sees while a new network interface adds a zone to an automatic regional one. */
class Ec2RegionalNatGatewayExpansionTest {

    private static final String REGION = "us-east-1";

    @Test
    void aGatewaysAddressListIsReplacedAndNeverChangedWhileItGainsAZone() {
        ObservedAddresses store = new ObservedAddresses();
        Ec2Service service = mockModeService(new InMemoryStorageFactory(ACCOUNT)
                .withStore("ec2-addresses.json", store));
        String vpcId = service.createVpc(REGION, "10.97.0.0/16", false).getVpcId();
        service.attachInternetGateway(REGION, service.createInternetGateway(REGION).getInternetGatewayId(), vpcId);
        networkInterface(service, vpcId, "10.97.1.0/24", REGION + "a");
        String natGatewayId = service.createRegionalNatGateway(REGION, vpcId, List.of(), List.of(), null, false)
                .getNatGatewayId();

        // Each write of an Elastic IP is a moment in the expansion at which another reader can start on the list.
        List<List<NatGatewayAddress>> read = new ArrayList<>();
        List<List<NatGatewayAddress>> asRead = new ArrayList<>();
        store.onPut = () -> {
            List<NatGatewayAddress> addresses = service.natGatewaysAsStored(REGION).getFirst().getNatGatewayAddresses();
            read.add(addresses);
            asRead.add(List.copyOf(addresses));
        };
        networkInterface(service, vpcId, "10.97.2.0/24", REGION + "b");
        NatGateway described = service.describeNatGateways(REGION, List.of(natGatewayId), Map.of()).getFirst();
        store.onPut = () -> { };

        assertFalse(read.isEmpty());
        assertEquals(asRead, read);
        assertEquals(List.of(REGION + "a", REGION + "b"), described.getNatGatewayAddresses().stream()
                .map(NatGatewayAddress::getAvailabilityZone).toList());
    }

    private static void networkInterface(Ec2Service service, String vpcId, String cidr, String zone) {
        String subnetId = service.createSubnet(REGION, vpcId, cidr, zone).getSubnetId();
        service.createNetworkInterface(REGION, subnetId, null, null, List.of(), List.of(), List.of());
    }

    private static final class ObservedAddresses extends InMemoryStorage<String, Address> {

        private Runnable onPut = () -> { };

        @Override
        public void put(String key, Address address) {
            super.put(key, address);
            onPut.run();
        }
    }
}
