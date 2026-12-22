package io.floci.aws.core.common.dns;

import io.floci.aws.core.common.dns.ClientVpcs.Claim;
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

    // Catches: an address in no VPC as far as the sources that answered know, taken for one certainly in none.
    @Test
    void aClaimIsCertainOnlyWhenEverySourceAnswersAndNoTwoDisagree() {
        ClientVpcs vpcs = new ClientVpcs(sources(Map.of("10.0.0.5", VPC_A, "10.0.0.7", VPC_A),
                Map.of("10.0.0.7", VPC_B)), null);

        assertEquals(new Claim(VPC_A, true), vpcs.claimOf("10.0.0.5"));
        assertEquals(new Claim(null, true), vpcs.claimOf("172.17.0.1"));
        assertEquals(new Claim(null, false), vpcs.claimOf("10.0.0.7"));

        ClientVpcs failing = new ClientVpcs(sources(address -> {
            throw new IllegalStateException("store is down");
        }, address -> Optional.ofNullable(Map.of("10.0.0.5", VPC_A).get(address))), null);

        assertEquals(new Claim(VPC_A, false), failing.claimOf("10.0.0.5"));
        assertEquals(new Claim(null, false), failing.claimOf("172.17.0.1"));
    }

    private static Instance<DnsClientVpcSource> sources(Map<String, ClientVpc> first, Map<String, ClientVpc> second) {
        return sources(address -> Optional.ofNullable(first.get(address)),
                address -> Optional.ofNullable(second.get(address)));
    }

    @SuppressWarnings("unchecked")
    private static Instance<DnsClientVpcSource> sources(DnsClientVpcSource... sources) {
        List<DnsClientVpcSource> list = List.of(sources);
        Instance<DnsClientVpcSource> instance = mock(Instance.class);
        when(instance.iterator()).thenAnswer(call -> list.iterator());
        return instance;
    }
}
