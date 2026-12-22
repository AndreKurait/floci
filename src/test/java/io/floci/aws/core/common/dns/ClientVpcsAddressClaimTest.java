package io.floci.aws.core.common.dns;

import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The VPC of the client at an address, as a request is routed through a gateway endpoint by it
 * ({@link ClientVpcs#of}): the one VPC every source that claims the address agrees on. An address two sources claim
 * for two VPCs, as overlapping address spaces give, is in none, so its request is given no endpoint and none of the
 * keys of one.
 */
class ClientVpcsAddressClaimTest {

    private static final ClientVpc VPC_A = new ClientVpc("000000000000", "us-east-1", "vpc-a");
    private static final ClientVpc VPC_B = new ClientVpc("000000000000", "us-east-1", "vpc-b");

    @Test
    void anAddressTwoSourcesClaimForTwoVpcsIsInNone() {
        ClientVpcs vpcs = new ClientVpcs(sources(Map.of("10.0.0.5", VPC_A, "10.0.0.7", VPC_A),
                Map.of("10.0.0.7", VPC_B, "10.0.0.5", VPC_A)), null);

        assertEquals(Optional.of(VPC_A), vpcs.of("10.0.0.5"), "both sources name the one VPC");
        assertEquals(Optional.empty(), vpcs.of("10.0.0.7"), "two VPCs claim it");
        assertEquals(Optional.empty(), vpcs.of("172.17.0.1"), "unclaimed");
    }

    @SuppressWarnings("unchecked")
    private static Instance<DnsClientVpcSource> sources(Map<String, ClientVpc> first, Map<String, ClientVpc> second) {
        List<DnsClientVpcSource> list = List.of(address -> Optional.ofNullable(first.get(address)),
                address -> Optional.ofNullable(second.get(address)));
        Instance<DnsClientVpcSource> instance = mock(Instance.class);
        when(instance.iterator()).thenAnswer(call -> list.iterator());
        return instance;
    }
}
