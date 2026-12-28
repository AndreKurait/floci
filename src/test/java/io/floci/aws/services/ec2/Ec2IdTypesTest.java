package io.floci.aws.services.ec2;

import io.floci.aws.core.common.StoredResourceArns;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Ec2IdTypesTest {

    @ParameterizedTest
    @CsvSource({
            "vpc-0123456789abcdef0, vpc",
            "vpc-default-us-east-1, vpc",
            "subnet-12345678, subnet",
            "scr-0123456789abcdef0, subnet-cidr-reservation",
            "nat-0123456789abcdef0, natgateway",
            "tgw-0123456789abcdef0, transit-gateway",
            "tgw-attach-0123456789abcdef0, transit-gateway-attachment",
            "tgw-rtb-0123456789abcdef0, transit-gateway-route-table",
            "vpce-0123456789abcdef0, vpc-endpoint",
            "vpce-svc-0123456789abcdef0, vpc-endpoint-service",
            "ipam-pool-alloc-0123456789abcdef0123456789abcdef0, ipam-pool-allocation",
            "fleet-12a34b55-67cd-8ef9-ba9b-9208dEXAMPLE, ",
            "fleet-73fbd2ce-aa30-494c-8788-1cee4a1b2c3d, fleet",
            "pg-0123456789abcdef0, placement-group",
            "traf-mir-fil-0123456789abcdef0, traffic-mirror-filter",
            "traf-mir-tar-0123456789abcdef0, traffic-mirror-target",
            "fl-0123456789abcdef0, vpc-flow-log"})
    void anIdsPrefixTellsItsType(String id, String type) {
        assertEquals(Optional.ofNullable(type), Ec2IdTypes.of(id));
    }

    /** A type of resource whose ids start with another's prefix, not known here, is not taken for that other. */
    @ParameterizedTest
    @ValueSource(strings = {"tgw-connect-peer-0123456789abcdef0", "vpc-bpa-exclude-0123456789abcdef0",
            "eni-attach-0123456789abcdef0", "vpc-cidr-assoc-0123456789abcdef0", "r-0123456789abcdef0", "vpc-one", "vpc",
            "vpc-*", "VPC-0123456789abcdef0", " vpc-0123456789abcdef0", ""})
    void anotherIdHasNone(String id) {
        assertEquals(Optional.empty(), Ec2IdTypes.of(id));
    }

    @Test
    void aKeyPairIsNamedByItsName() {
        Ec2Service ec2 = mock(Ec2Service.class);
        when(ec2.keyPairArn("us-east-1", "key-0123456789abcdef0"))
                .thenReturn(Optional.of("arn:aws:ec2:us-east-1:000000000000:key-pair/team/deploy:1"));
        when(ec2.keyPairArn("us-east-1", "key-0123456789abcdef1")).thenReturn(Optional.empty());
        Ec2StoredResourceArns stored = new Ec2StoredResourceArns(ec2, null);
        assertEquals(Optional.of(new StoredResourceArns.Identified("key-pair", "team/deploy:1")),
                stored.identified("key-0123456789abcdef0", "us-east-1"));
        assertEquals(Optional.empty(), stored.identified("key-0123456789abcdef1", "us-east-1"));
        assertEquals(Optional.of(new StoredResourceArns.Identified("vpc", "vpc-12345678")),
                stored.identified("vpc-12345678", "us-east-1"));
    }
}
