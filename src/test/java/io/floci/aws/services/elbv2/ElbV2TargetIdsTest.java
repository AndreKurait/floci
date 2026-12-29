package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ElbV2TargetIdsTest {

    private static final String INSTANCE = "i-0123456789abcdef0";
    private static final String BALANCER = "balancer/app/there/50dc6c495c0c9188";

    @ParameterizedTest
    @ValueSource(strings = {"10.0.0.1", "172.16.0.1", "172.31.255.254", "192.168.1.1", "100.64.0.1", "100.127.255.254",
            "127.0.0.1", "198.51.100.7"})
    void anAddressOfTheVpcOrAPrivateOneIsTaken(String id) {
        assertDoesNotThrow(() -> require("ip", "ipv4", id));
    }

    @ParameterizedTest
    @ValueSource(strings = {"203.0.113.10", "8.8.8.8", "172.15.255.255", "172.32.0.1", "192.169.0.1", "100.63.255.255",
            "100.128.0.1", "11.0.0.1", "0.0.0.0", "198.51.100.200", "255.255.255.255"})
    void aPublicAddressIsRefused(String id) {
        assertEquals("The IP address '" + id + "' is not allowed, as it must be an address from a VPC subnet, "
                + "RFC1918, or RFC6598", refusal("ip", "ipv4", "10.0.0.1", id));
    }

    @ParameterizedTest
    @ValueSource(strings = {INSTANCE, "example.com", "host.docker.internal", "10.1", "167772161", "10.0.0.256",
            "0x0a.0.0.1", "::1", "::ffff:10.0.0.1", "10.0.0.1 ", ""})
    void whatIsNoIpv4AddressInFullIsRefused(String id) {
        assertEquals("The IP address '" + id + "' is not a valid IPv4 address", refusal("ip", "ipv4", id));
    }

    @ParameterizedTest
    @ValueSource(strings = {"fd12:3456::1", "::1", "2001:db8:1::5"})
    void anIpv6GroupTakesAnAddressOfTheVpcOrAPrivateOne(String id) {
        assertDoesNotThrow(() -> require("ip", "ipv6", id));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            2001:db8:2::5         | is not allowed, as it must be an address from a VPC subnet, RFC1918, or RFC6598
            ::ffff:203.0.113.10   | is not a valid IPv6 address
            ::ffff:10.0.0.1       | is not a valid IPv6 address
            10.0.0.1              | is not a valid IPv6 address
            """)
    void anIpv6GroupRefusesTheRest(String id, String reason) {
        assertEquals("The IP address '" + id + "' " + reason, refusal("ip", "ipv6", id));
    }

    @Test
    void aGroupOfInstancesTakesInstancesThatAreThere() {
        assertDoesNotThrow(() -> require("instance", "ipv4", INSTANCE));
        assertEquals("Instance ID '10.152.1.77' is not valid", refusal("instance", "ipv4", INSTANCE, "10.152.1.77"));
        assertEquals("The following targets are not valid instances: 'i-0aaaaaaaaaaaaaaa1'",
                refusal("instance", "ipv4", INSTANCE, "i-0aaaaaaaaaaaaaaa1"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"203.0.113.10", "10.0.0.1", "example.com", "balancer/app/gone/50dc6c495c0c9188"})
    void aGroupOfLoadBalancersTakesNothingElse(String id) {
        assertDoesNotThrow(() -> require("alb", "ipv4", BALANCER));
        assertEquals("The following targets are not valid application load balancers: '" + id + "'",
                refusal("alb", "ipv4", BALANCER, id));
    }

    @ParameterizedTest
    @ValueSource(strings = {"IP", "container"})
    void aGroupStoredWithATypeAwsDoesNotHaveTakesNoTarget(String type) {
        assertEquals("Target type '" + type + "' is not valid", refusal(type, "ipv4", "10.0.0.1"));
    }

    private static String refusal(String type, String addressType, String... ids) {
        AwsException refused = assertThrows(AwsException.class, () -> require(type, addressType, ids));
        assertEquals("ValidationError", refused.getErrorCode());
        return refused.getMessage();
    }

    private static void require(String type, String addressType, String... ids) {
        TargetGroup group = new TargetGroup();
        group.setTargetType(type);
        group.setIpAddressType(addressType);
        List<TargetDescription> targets = Stream.of(ids).map(id -> {
            TargetDescription target = new TargetDescription();
            target.setId(id);
            return target;
        }).toList();
        ElbV2TargetIds.require(group, targets, () -> List.of("198.51.100.0/25", "2001:db8:1::/64"), INSTANCE::equals,
                BALANCER::equals);
    }
}
