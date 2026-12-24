package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.Ipv6Range;
import io.floci.aws.services.ec2.model.PrefixListId;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.UserIdGroupPair;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SecurityGroupPolicyTest {

    @Test
    void evaluatesLogicalPeerIdentityAndPorts() {
        SecurityGroup group = group("sg-target");
        IpPermission rule = tcp(443);
        IpRange cidr = new IpRange();
        cidr.setCidrIp("10.42.0.0/16");
        rule.getIpRanges().add(cidr);
        group.getIpPermissions().add(rule);

        assertTrue(SecurityGroupPolicy.allows(List.of(group), false, "6", 443, -1,
                peer("10.42.7.9"), Map.of()));
        assertFalse(SecurityGroupPolicy.allows(List.of(group), false, "tcp", 443, -1,
                peer("10.43.7.9"), Map.of()));
        assertFalse(SecurityGroupPolicy.allows(List.of(group), false, "tcp", 80, -1,
                peer("10.42.7.9"), Map.of()));
        assertFalse(SecurityGroupPolicy.allows(List.of(group), true, "tcp", 443, -1,
                peer("10.42.7.9"), Map.of()));
    }

    @Test
    void evaluatesReferencesPrefixListsAndIpv6() {
        SecurityGroup group = group("sg-target");
        IpPermission byGroup = tcp(80);
        UserIdGroupPair reference = new UserIdGroupPair();
        reference.setGroupId("sg-peer");
        reference.setUserId("000000000000");
        byGroup.getUserIdGroupPairs().add(reference);
        group.getIpPermissions().add(byGroup);

        assertTrue(SecurityGroupPolicy.allows(List.of(group), false, "tcp", 80, -1,
                peer("172.17.0.4"), Map.of()));
        assertFalse(SecurityGroupPolicy.allows(List.of(group), false, "tcp", 80, -1,
                new SecurityGroupPolicy.Peer("172.17.0.4", "000000000000", "vpc-other", Set.of("sg-peer")), Map.of()));

        IpPermission prefix = tcp(8080);
        PrefixListId id = new PrefixListId();
        id.setPrefixListId("pl-1");
        prefix.getPrefixListIds().add(id);
        group.getIpPermissions().add(prefix);
        assertTrue(SecurityGroupPolicy.allows(List.of(group), false, "tcp", 8080, -1,
                peer("10.42.7.9"), Map.of("pl-1", List.of("10.42.0.0/16"))));

        IpPermission ipv6 = tcp(8443);
        Ipv6Range range = new Ipv6Range();
        range.setCidrIpv6("2001:db8::/32");
        ipv6.getIpv6Ranges().add(range);
        group.getIpPermissions().add(ipv6);
        assertTrue(SecurityGroupPolicy.allows(List.of(group), false, "tcp", 8443, -1,
                peer("2001:db8::1"), Map.of()));
        assertFalse(SecurityGroupPolicy.inCidr("10.42.7.9", "invalid/16"));
    }

    /** Whoever asks compares peers of the interface's own VPC only, so the group has to be in use there too. */
    @Test
    void aReferenceCoversPeersInTheVpcsTheGroupIsAssociatedWith() {
        SecurityGroup group = group("sg-peer");
        IpPermission byGroup = tcp(80);
        UserIdGroupPair reference = new UserIdGroupPair();
        reference.setGroupId("sg-peer");
        byGroup.getUserIdGroupPairs().add(reference);
        group.getIpPermissions().add(byGroup);
        SecurityGroupPolicy.Peer other = new SecurityGroupPolicy.Peer("10.42.7.9", "000000000000", "vpc-2",
                Set.of("sg-peer"));

        assertFalse(SecurityGroupPolicy.allows(List.of(group), false, "tcp", 80, -1, other, Map.of()));
        group.setAssociatedVpcIds(List.of("vpc-2"));
        assertTrue(SecurityGroupPolicy.allows(List.of(group), false, "tcp", 80, -1, other, Map.of()));
        assertTrue(SecurityGroupPolicy.allows(List.of(group), false, "tcp", 80, -1, peer("10.42.7.9"), Map.of()));
        assertFalse(SecurityGroupPolicy.allows(List.of(group), false, "tcp", 80, -1, new SecurityGroupPolicy.Peer(
                "10.42.7.9", "000000000000", null, Set.of("sg-peer")), Map.of()));
    }

    @ParameterizedTest
    @CsvSource({
        "10.42.7.9, 10.42.0.0/16, true",
        "10.42.255.255, 10.42.0.0/16, true",
        "10.43.0.0, 10.42.0.0/16, false",
        "10.0.0.1, 10.0.0.0/31, true",
        "10.0.0.2, 10.0.0.0/31, false",
        "128.0.0.1, 128.0.0.0/1, true",
        "127.255.255.255, 128.0.0.0/1, false",
        "255.255.255.255, 0.0.0.0/0, true",
        "0.0.0.0, 0.0.0.0/32, true",
        "10.42.7.9, 10.42.7.9/33, false",
        "10.42.7.9, 10.42.7.9/-1, false",
        "10.42.7.9, 10.42.7.9/, false",
        "10.42.7.9, 10.42.7.9, false",
        "10.42.7.9, 10.42.7.9/16/16, false",
        "10.42.7.9, 10.42.7/16, false",
        "10.42.7.9, 10.42.7.9.0/16, false",
        "10.42.7.9, 10.42..9/16, false",
        "10.42.7, 0.0.0.0/0, false",
        "10.42.7.9., 0.0.0.0/0, false",
        "10.42.7.9%eth0, 0.0.0.0/0, false",
        "10.42.7.9, ::/0, false",
        "2001:db8::1, 0.0.0.0/0, false",
        "2001:db8::1, 2001:db8::/32, true",
        "::ffff:10.42.7.9, 10.42.0.0/16, true"
    })
    void readsAddressesAndRanges(String address, String cidr, boolean inside) {
        assertEquals(inside, SecurityGroupPolicy.inCidr(address, cidr));
    }

    private static SecurityGroup group(String id) {
        SecurityGroup group = new SecurityGroup();
        group.setGroupId(id);
        group.setOwnerId("000000000000");
        group.setVpcId("vpc-1");
        return group;
    }

    private static IpPermission tcp(int port) {
        IpPermission rule = new IpPermission();
        rule.setIpProtocol("tcp");
        rule.setFromPort(port);
        rule.setToPort(port);
        return rule;
    }

    private static SecurityGroupPolicy.Peer peer(String ip) {
        return new SecurityGroupPolicy.Peer(ip, "000000000000", "vpc-1", Set.of("sg-peer"));
    }
}
