package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.DhcpConfiguration;
import io.floci.aws.services.ec2.model.DhcpOptions;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.NetworkInterfacePermission;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.SecurityGroupRule;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.Vpc;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.AbstractMap.SimpleEntry;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The DescribeSecurityGroupRules, DescribeNetworkInterfacePermissions and DescribeDhcpOptions filters whose names the
 * service accepts: a filter that does not match must leave the resource out, and a filter with no values matches
 * nothing, not everything. The names are those of the Filter.N lists in the API reference of each call.
 */
class Ec2DescribeRulesPermissionsDhcpFilterServiceTest {

    private static final String REGION = "us-east-1";
    // A value that nothing has for any filter.
    private static final String NO_SUCH_VALUE = "floci-no-such-value";
    private static final List<String> PERMISSION_FILTER_NAMES = List.of(
            "network-interface-permission.network-interface-permission-id",
            "network-interface-permission.network-interface-id",
            "network-interface-permission.aws-account-id",
            "network-interface-permission.aws-service",
            "network-interface-permission.permission");
    private static final List<String> DHCP_FILTER_NAMES = List.of(
            "dhcp-options-id", "owner-id", "key", "value", "tag-key", "tag-value", "tag:Name");

    private final Ec2Service service = mockModeService();

    private SecurityGroup ssh;
    private SecurityGroup https;
    private String sshRule;
    private String httpsRule;
    private NetworkInterface granted;
    private NetworkInterfacePermission permission;
    private DhcpOptions tagged;
    private DhcpOptions untagged;

    @BeforeEach
    void createFixtures() {
        Vpc vpc = service.createVpc(REGION, "10.80.0.0/16", false);
        ssh = service.createSecurityGroup(REGION, "ssh", "ssh tier", vpc.getVpcId());
        https = service.createSecurityGroup(REGION, "https", "https tier", vpc.getVpcId());
        sshRule = service.authorizeSecurityGroupIngress(REGION, ssh.getGroupId(),
                List.of(cidrRule(22, "10.80.0.0/16"))).getFirst().getSecurityGroupRuleId();
        httpsRule = service.authorizeSecurityGroupIngress(REGION, https.getGroupId(),
                List.of(cidrRule(443, "0.0.0.0/0"))).getFirst().getSecurityGroupRuleId();
        service.createTags(REGION, List.of(sshRule), List.of(new Tag("Name", "ssh-in")));

        String subnet = service.createSubnet(REGION, vpc.getVpcId(), "10.80.1.0/24", "us-east-1a").getSubnetId();
        granted = service.createNetworkInterface(REGION, subnet, "granted", "10.80.1.10",
                List.of(), List.of(), List.of());
        permission = service.createNetworkInterfacePermission(REGION, granted.getNetworkInterfaceId(),
                "111111111111", null, Ec2Service.INSTANCE_ATTACH);

        tagged = service.createDhcpOptions(REGION,
                List.of(new DhcpConfiguration("domain-name", List.of("a.example"))));
        untagged = service.createDhcpOptions(REGION,
                List.of(new DhcpConfiguration("domain-name", List.of("b.example"))));
        service.createTags(REGION, List.of(tagged.getDhcpOptionsId()), List.of(new Tag("Name", "tagged")));
    }

    @Test
    void securityGroupRuleFiltersAreAnsweredFromWhatTheRuleStores() {
        assertEquals(Set.of(sshRule), rules("security-group-rule-id", sshRule));
        assertTrue(rules("security-group-rule-id", "sgr-*").containsAll(Set.of(sshRule, httpsRule)));
        assertEquals(Set.of(sshRule, httpsRule), rules("security-group-rule-id", sshRule, httpsRule));
        assertEquals(Set.of(), rules("security-group-rule-id", "sgr-00000000000000000"));
        assertEquals(Set.of(sshRule), withoutEgress(rules("group-id", ssh.getGroupId())));
        assertEquals(Set.of(httpsRule), withoutEgress(rules("group-id", https.getGroupId())));
        assertEquals(Set.of(sshRule), rules("tag-key", "Name"));
        assertEquals(Set.of(sshRule), rules("tag:Name", "ssh-in"));
        assertEquals(Set.of(), rules("tag:Name", "other"));
        assertEquals(Set.of(), rules("tag:Other", "ssh-in"));
    }

    @Test
    void securityGroupRuleFiltersAreJoinedWithAndAndNarrowTheRequestedIds() {
        List<Map.Entry<String, List<String>>> both = List.of(
                new SimpleEntry<>("group-id", List.of(ssh.getGroupId())),
                new SimpleEntry<>("security-group-rule-id", List.of(httpsRule)));
        assertEquals(Set.of(), ruleIds(service.describeSecurityGroupRulesMatching(REGION, List.of(), both)));
        assertEquals(Set.of(sshRule), ruleIds(service.describeSecurityGroupRulesMatching(REGION,
                List.of(sshRule, httpsRule), filter("group-id", ssh.getGroupId()))));
        assertEquals(Set.of(), ruleIds(service.describeSecurityGroupRulesMatching(REGION,
                List.of(httpsRule), filter("group-id", ssh.getGroupId()))));
    }

    @Test
    void aSecurityGroupRuleFilterWithAValueNothingHasMatchesNoRuleWhateverItsName() {
        for (String name : withTagName(Ec2Service.DESCRIBE_SECURITY_GROUP_RULES_FILTER_NAMES)) {
            assertEquals(Set.of(), rules(name, NO_SUCH_VALUE), name);
        }
    }

    @Test
    void aSecurityGroupRuleFilterWithoutValuesMatchesNoRuleWhateverItsName() {
        for (String name : withTagName(Ec2Service.DESCRIBE_SECURITY_GROUP_RULES_FILTER_NAMES)) {
            assertEquals(Set.of(), rules(name), name);
        }
    }

    @Test
    void aSecurityGroupRuleFilterNameAwsDoesNotDocumentIsRefused() {
        for (String name : List.of("not-a-filter", "tag-value", "description")) {
            AwsException refused = assertThrows(AwsException.class, () -> rules(name, "x"), name);
            assertEquals("InvalidParameterValue", refused.getErrorCode(), name);
            assertEquals(400, refused.getHttpStatus(), name);
        }
    }

    @Test
    void networkInterfacePermissionFiltersAreAnsweredFromWhatThePermissionStores() {
        String id = permission.getNetworkInterfacePermissionId();
        assertEquals(Set.of(id), permissions("network-interface-permission.network-interface-permission-id", id));
        assertEquals(Set.of(id), permissions("network-interface-permission.network-interface-id",
                granted.getNetworkInterfaceId()));
        assertEquals(Set.of(id), permissions("network-interface-permission.aws-account-id", "111111111111"));
        assertEquals(Set.of(id), permissions("network-interface-permission.permission", "INSTANCE-ATTACH"));
        assertEquals(Set.of(), permissions("network-interface-permission.permission", "EIP-ASSOCIATE"));
        assertEquals(Set.of(), permissions("network-interface-permission.aws-service", "*"));
    }

    @Test
    void aNetworkInterfacePermissionFilterWithAValueNothingHasMatchesNoPermissionWhateverItsName() {
        for (String name : PERMISSION_FILTER_NAMES) {
            assertEquals(Set.of(), permissions(name, NO_SUCH_VALUE), name);
        }
    }

    @Test
    void aNetworkInterfacePermissionFilterWithoutValuesMatchesNoPermissionWhateverItsName() {
        for (String name : PERMISSION_FILTER_NAMES) {
            assertEquals(Set.of(), permissions(name), name);
        }
    }

    @Test
    void aNetworkInterfacePermissionFilterNameAwsDoesNotDocumentIsRefused() {
        AwsException refused = assertThrows(AwsException.class, () -> permissions("not-a-filter", "x"));
        assertEquals("InvalidParameterValue", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
    }

    @Test
    void dhcpOptionsFiltersAreAnsweredFromWhatTheOptionsStore() {
        String taggedId = tagged.getDhcpOptionsId();
        String untaggedId = untagged.getDhcpOptionsId();
        assertEquals(Set.of(taggedId), dhcp("dhcp-options-id", taggedId));
        assertEquals(Set.of(untaggedId), dhcp("value", "b.example"));
        assertEquals(Set.of(taggedId, untaggedId), withoutDefault(dhcp("key", "domain-name")));
        assertEquals(Set.of(taggedId), dhcp("tag-key", "Name"));
        assertEquals(Set.of(taggedId), dhcp("tag:Name", "tagged"));
        assertEquals(Set.of(), dhcp("tag:Name", "other"));
    }

    @Test
    void aDhcpOptionsFilterWithAValueNothingHasMatchesNoOptionsWhateverItsName() {
        for (String name : DHCP_FILTER_NAMES) {
            assertEquals(Set.of(), dhcp(name, NO_SUCH_VALUE), name);
        }
    }

    @Test
    void aDhcpOptionsFilterWithoutValuesMatchesNoOptionsWhateverItsName() {
        for (String name : DHCP_FILTER_NAMES) {
            assertEquals(Set.of(), dhcp(name), name);
        }
    }

    private static Set<String> withTagName(Set<String> names) {
        Set<String> all = new TreeSet<>(names);
        all.add("tag:Name");
        return all;
    }

    private static List<Map.Entry<String, List<String>>> filter(String name, String... values) {
        return List.of(new SimpleEntry<>(name, List.of(values)));
    }

    private static IpPermission cidrRule(int port, String cidr) {
        IpPermission rule = new IpPermission();
        rule.setIpProtocol("tcp");
        rule.setFromPort(port);
        rule.setToPort(port);
        rule.setIpRanges(List.of(new IpRange(cidr)));
        return rule;
    }

    private Set<String> rules(String name, String... values) {
        return ruleIds(service.describeSecurityGroupRulesMatching(REGION, List.of(), filter(name, values)));
    }

    private Set<String> ruleIds(List<SecurityGroupRule> rules) {
        return rules.stream().map(SecurityGroupRule::getSecurityGroupRuleId).collect(Collectors.toSet());
    }

    // A new group also carries its default egress rule; the ingress rule the test authorized is the one it asks for.
    private Set<String> withoutEgress(Set<String> ruleIds) {
        return ruleIds.stream()
                .filter(id -> service.describeSecurityGroupRules(REGION, List.of(), List.of(id)).stream()
                        .noneMatch(SecurityGroupRule::isEgress))
                .collect(Collectors.toSet());
    }

    private Set<String> permissions(String name, String... values) {
        return service.describeNetworkInterfacePermissions(REGION, List.of(), filter(name, values), null, null)
                .permissions().stream().map(NetworkInterfacePermission::getNetworkInterfacePermissionId)
                .collect(Collectors.toSet());
    }

    private Set<String> dhcp(String name, String... values) {
        return service.describeDhcpOptions(REGION, List.of(), filter(name, values), 0, null).items().stream()
                .map(DhcpOptions::getDhcpOptionsId).collect(Collectors.toSet());
    }

    private static Set<String> withoutDefault(Set<String> ids) {
        return ids.stream().filter(id -> !"dopt-default".equals(id)).collect(Collectors.toSet());
    }
}
