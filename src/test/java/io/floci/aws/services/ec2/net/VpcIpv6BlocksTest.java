package io.floci.aws.services.ec2.net;

import io.floci.aws.services.ec2.model.VpcIpv6CidrBlockAssociation;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class VpcIpv6BlocksTest {
    private static final String OWN = "2600:1f18:0:a600::/56";

    @Test
    void blocksThatOverlapAreShared() {
        assertEquals(Set.of(), VpcIpv6Blocks.shared(List.of(OWN, "2600:1f18:0:a700::/56", "fd80::/60", "fd80:0:0:10::/60")));
        assertEquals(Set.of("2600:1f18:0:b600::/56", "2600:1f18:0:b680::/60", "2600:1f18:0:b6f0::/60", OWN),
                VpcIpv6Blocks.shared(List.of("2600:1f18:0:b6f0::/60", OWN, "2600:1f18:0:a700::/56", "2600:1f18:0:b680::/60",
                        "2600:1f18:0:b600::/56", OWN)));
    }

    @Test
    void onlyAPublicBlockOfOneVpcCrosses() {
        VpcIpv6CidrBlockAssociation inPrivateScope = block("2600:1f18:0:c600::/56");
        inPrivateScope.setIpv6AddressAttribute("private");
        VpcIpv6CidrBlockAssociation leaving = block("2600:1f18:0:c700::/56");
        leaving.setIpv6CidrBlockState("disassociating");
        VpcIpv6Blocks blocks = VpcIpv6Blocks.of(List.of(block("2600:1F18:0:A600::/56"), inPrivateScope, leaving, block("fd80::/56"),
                block("2600:1f18:0:b600::/56"), block("2600:1f18:0:b680::/60")));
        assertEquals(Set.of(OWN), blocks.crossing());
        assertEquals(Set.of("2600:1f18:0:b600::/56", "2600:1f18:0:b680::/60"), blocks.shared());
        assertEquals(6, blocks.all().size());
    }

    private static VpcIpv6CidrBlockAssociation block(String cidr) {
        return new VpcIpv6CidrBlockAssociation("vpc-cidr-assoc-1", cidr, "us-east-1");
    }
}
