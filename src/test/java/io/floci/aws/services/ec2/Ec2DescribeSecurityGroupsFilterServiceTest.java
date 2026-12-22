package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.Ipv6Range;
import io.floci.aws.services.ec2.model.PrefixListEntry;
import io.floci.aws.services.ec2.model.PrefixListId;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.UserIdGroupPair;
import io.floci.aws.services.ec2.model.Vpc;
import org.junit.jupiter.api.Test;

import java.util.AbstractMap.SimpleEntry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The DescribeSecurityGroups and GetSecurityGroupsForVpc filters whose names the service accepts, each answered from
 * what the group stores: a filter that does not match a group must leave it out, not return every group. The names
 * are those of the Filter.N lists on the DescribeSecurityGroups and GetSecurityGroupsForVpc pages of the EC2 API
 * reference.
 */
class Ec2DescribeSecurityGroupsFilterServiceTest {

    private static final String REGION = "us-east-1";
    // A value that no group has for any filter.
    private static final String NO_SUCH_VALUE = "floci-no-such-value";

    private final Ec2Service service = mockModeService();

    // Three groups of one VPC the filters below tell apart. The VPC's default group shares it, so each lookup is
    // scoped to these three with a group-id filter, which also joins two filters.
    //   web:  in tcp 443 from 0.0.0.0/0 and ::/0, in tcp 22 from 10.60.0.0/16; out -1 to 0.0.0.0/0
    //   app:  in tcp 8080-8081 from web, in udp 53 from the prefix list;
    //         out tcp 5432 to 10.60.9.0/24, out tcp 443 to the prefix list, out tcp 6379 to web
    //   bare: no inbound rule; out -1 to 0.0.0.0/0
    private Vpc vpc;
    private SecurityGroup web;
    private SecurityGroup app;
    private SecurityGroup bare;
    private String prefixListId;

    private void createGroups() {
        vpc = service.createVpc(REGION, "10.60.0.0/16", false);
        web = service.createSecurityGroup(REGION, "web", "web tier", vpc.getVpcId());
        app = service.createSecurityGroup(REGION, "app", "app tier", vpc.getVpcId());
        bare = service.createSecurityGroup(REGION, "bare", "no inbound rules", vpc.getVpcId());
        prefixListId = service.createManagedPrefixList(REGION, "corp", "IPv4", 2,
                List.of(new PrefixListEntry("10.9.0.0/16", null)), List.of()).getPrefixListId();

        IpPermission https = cidrRule("tcp", 443, 443, "0.0.0.0/0");
        https.setIpv6Ranges(List.of(new Ipv6Range("::/0")));
        service.authorizeSecurityGroupIngress(REGION, web.getGroupId(),
                List.of(https, cidrRule("tcp", 22, 22, "10.60.0.0/16")));
        service.authorizeSecurityGroupIngress(REGION, app.getGroupId(),
                List.of(groupRule("tcp", 8080, 8081, web), prefixRule("udp", 53, 53)));
        service.revokeSecurityGroupEgress(REGION, app.getGroupId(), List.of(cidrRule("-1", null, null, "0.0.0.0/0")));
        service.authorizeSecurityGroupEgress(REGION, app.getGroupId(), List.of(
                cidrRule("tcp", 5432, 5432, "10.60.9.0/24"), prefixRule("tcp", 443, 443),
                groupRule("tcp", 6379, 6379, web)));
    }

    @Test
    void ownerIdFilterReturnsOnlyTheGroupsOfThatAccount() {
        createGroups();

        assertEquals(allOfThem(), described("owner-id", web.getOwnerId()));
        assertEquals(Set.of(), described("owner-id", "999999999999"));
    }

    @Test
    void ipPermissionProtocolAndPortFiltersLookAtTheInboundRules() {
        createGroups();

        assertEquals(ids(web, app), described("ip-permission.protocol", "tcp"));
        assertEquals(ids(app), described("ip-permission.protocol", "udp"));
        assertEquals(Set.of(), described("ip-permission.protocol", "icmp"));
        assertEquals(ids(web), described("ip-permission.from-port", "443"));
        assertEquals(ids(app), described("ip-permission.from-port", "8080"));
        assertEquals(ids(web), described("ip-permission.to-port", "22"));
        assertEquals(ids(app), described("ip-permission.to-port", "8081"));
        assertEquals(ids(app), described("ip-permission.from-port", "53"));
        assertEquals(Set.of(), described("ip-permission.from-port", "5432"));
    }

    @Test
    void ipPermissionSourceFiltersLookAtTheInboundRules() {
        createGroups();

        assertEquals(ids(web), described("ip-permission.cidr", "0.0.0.0/0"));
        assertEquals(ids(web), described("ip-permission.cidr", "10.60.*"));
        assertEquals(Set.of(), described("ip-permission.cidr", "10.60.9.0/24"));
        assertEquals(ids(web), described("ip-permission.ipv6-cidr", "::/0"));
        assertEquals(ids(app), described("ip-permission.group-id", web.getGroupId()));
        assertEquals(ids(app), described("ip-permission.group-name", "web"));
        assertEquals(ids(app), described("ip-permission.user-id", app.getOwnerId()));
        assertEquals(ids(app), described("ip-permission.prefix-list-id", prefixListId));
        assertEquals(Set.of(), described("ip-permission.group-id", app.getGroupId()));
    }

    @Test
    void aGroupWithNoInboundRuleMatchesNoIpPermissionFilter() {
        createGroups();

        for (String name : List.of("protocol", "from-port", "to-port", "cidr", "ipv6-cidr", "group-id",
                "group-name", "user-id", "prefix-list-id")) {
            assertFalse(described("ip-permission." + name, "*").contains(bare.getGroupId()), name);
        }
    }

    @Test
    void egressIpPermissionFiltersLookAtTheOutboundRules() {
        createGroups();

        assertEquals(ids(web, bare), described("egress.ip-permission.protocol", "-1"));
        assertEquals(ids(app), described("egress.ip-permission.protocol", "tcp"));
        assertEquals(ids(web, bare), described("egress.ip-permission.cidr", "0.0.0.0/0"));
        assertEquals(ids(app), described("egress.ip-permission.cidr", "10.60.9.0/24"));
        assertEquals(ids(app), described("egress.ip-permission.from-port", "5432"));
        assertEquals(ids(app), described("egress.ip-permission.to-port", "6379"));
        assertEquals(Set.of(), described("egress.ip-permission.from-port", "22"));
        assertEquals(ids(app), described("egress.ip-permission.group-id", web.getGroupId()));
        assertEquals(ids(app), described("egress.ip-permission.group-name", "web"));
        assertEquals(ids(app), described("egress.ip-permission.user-id", app.getOwnerId()));
        assertEquals(ids(app), described("egress.ip-permission.prefix-list-id", prefixListId));
        assertEquals(Set.of(), described("egress.ip-permission.ipv6-cidr", "::/0"));
    }

    @Test
    void anInboundFilterDoesNotLookAtTheOutboundRulesNorTheOtherWayRound() {
        createGroups();

        // 443 is an inbound port of web and an outbound port of app, 22 only inbound, 5432 and 6379 only outbound.
        assertEquals(ids(web), described("ip-permission.from-port", "443"));
        assertEquals(ids(app), described("egress.ip-permission.from-port", "443"));
        assertEquals(Set.of(), described("egress.ip-permission.from-port", "22"));
        assertEquals(Set.of(), described("egress.ip-permission.from-port", "8080"));
        assertEquals(Set.of(), described("ip-permission.from-port", "5432"));
        assertEquals(Set.of(), described("ip-permission.from-port", "6379"));
    }

    @Test
    void twoRuleFiltersAreEachMetByAnyRuleOfTheGroup() {
        createGroups();

        // 443 is one inbound rule of web and 10.60.0.0/16 another, so web meets both filters.
        assertEquals(ids(web), describedBy(
                entry("ip-permission.from-port", "443"), entry("ip-permission.cidr", "10.60.0.0/16")));
        assertEquals(Set.of(), describedBy(
                entry("ip-permission.from-port", "443"), entry("ip-permission.protocol", "udp")));
    }

    @Test
    void noAcceptedFilterNameMatchesEveryGroupForAValueNoGroupHas() {
        createGroups();
        Set<String> names = new TreeSet<>(Ec2Service.DESCRIBE_SECURITY_GROUPS_FILTER_NAMES);
        names.add("tag:Name");

        List<String> matchingEverything = new ArrayList<>();
        for (String name : names) {
            if (described(name, NO_SUCH_VALUE).size() == allOfThem().size()) {
                matchingEverything.add(name);
            }
        }

        assertEquals(List.of(), matchingEverything);
    }

    @Test
    void aFilterWithoutValuesMatchesNoGroupWhateverItsName() {
        createGroups();
        Set<String> names = new TreeSet<>(Ec2Service.DESCRIBE_SECURITY_GROUPS_FILTER_NAMES);
        names.add("tag:Name");

        List<String> matchingSome = new ArrayList<>();
        for (String name : names) {
            if (!describedWithValues(name, List.of()).isEmpty()) {
                matchingSome.add(name);
            }
        }

        assertEquals(List.of(), matchingSome);
    }

    @Test
    void aFilterNameDescribeSecurityGroupsDoesNotTakeIsRefused() {
        createGroups();

        for (String name : List.of("not-a-filter", "primary-vpc-id", "ip-permission.nothing",
                "egress.ip-permission.nothing")) {
            AwsException refused = assertThrows(AwsException.class, () -> described(name, "anything"), name);

            assertEquals("InvalidParameterValue", refused.getErrorCode(), name);
        }
    }

    @Test
    void getSecurityGroupsForVpcAnswersPrimaryVpcIdAndOwnerId() {
        createGroups();

        // The VPC's default group is returned with the three.
        assertTrue(forVpc("primary-vpc-id", vpc.getVpcId()).containsAll(allOfThem()));
        assertEquals(Set.of(), forVpc("primary-vpc-id", "vpc-0000000000000dead"));
        assertTrue(forVpc("owner-id", web.getOwnerId()).containsAll(allOfThem()));
        assertEquals(ids(web), forVpc("group-name", "web"));
        assertEquals(ids(app), forVpc("description", "app tier"));
        assertEquals(Set.of(), forVpc("owner-id", "999999999999"));
    }

    @Test
    void getSecurityGroupsForVpcMatchesNoGroupForAValueNoGroupHasOrNoValueAtAll() {
        createGroups();
        Set<String> names = new TreeSet<>(Ec2Service.GET_SECURITY_GROUPS_FOR_VPC_FILTER_NAMES);
        names.add("tag:Name");

        List<String> matchingEverything = new ArrayList<>();
        List<String> matchingWithoutValues = new ArrayList<>();
        for (String name : names) {
            if (!forVpc(name, NO_SUCH_VALUE).isEmpty()) {
                matchingEverything.add(name);
            }
            if (!forVpcWithValues(name, List.of()).isEmpty()) {
                matchingWithoutValues.add(name);
            }
        }

        assertEquals(List.of(), matchingEverything);
        assertEquals(List.of(), matchingWithoutValues);
    }

    @Test
    void getSecurityGroupsForVpcRefusesAFilterNameItDoesNotTake() {
        createGroups();

        for (String name : List.of("not-a-filter", "ip-permission.cidr")) {
            AwsException refused = assertThrows(AwsException.class, () -> forVpc(name, "anything"), name);

            assertEquals("InvalidParameterValue", refused.getErrorCode(), name);
        }
    }

    private Set<String> ids(SecurityGroup... groups) {
        return List.of(groups).stream().map(SecurityGroup::getGroupId).collect(Collectors.toSet());
    }

    private Set<String> allOfThem() {
        return ids(web, app, bare);
    }

    private Set<String> described(String filterName, String... values) {
        return describedWithValues(filterName, List.of(values));
    }

    private Set<String> describedWithValues(String filterName, List<String> values) {
        return describedBy(new SimpleEntry<>(filterName, values));
    }

    @SafeVarargs
    private Set<String> describedBy(Map.Entry<String, List<String>>... filters) {
        List<Map.Entry<String, List<String>>> all = new ArrayList<>();
        all.add(new SimpleEntry<>("group-id", List.of(web.getGroupId(), app.getGroupId(), bare.getGroupId())));
        all.addAll(List.of(filters));
        return service.describeSecurityGroups(REGION, List.of(), List.of(), all).stream()
                .map(SecurityGroup::getGroupId).collect(Collectors.toSet());
    }

    private Set<String> forVpc(String filterName, String value) {
        return forVpcWithValues(filterName, List.of(value));
    }

    private Set<String> forVpcWithValues(String filterName, List<String> values) {
        List<Map.Entry<String, List<String>>> filters = List.of(new SimpleEntry<>(filterName, values));
        return service.getSecurityGroupsForVpc(REGION, vpc.getVpcId(), filters).stream()
                .map(SecurityGroup::getGroupId).collect(Collectors.toSet());
    }

    private static Map.Entry<String, List<String>> entry(String name, String value) {
        return new SimpleEntry<>(name, List.of(value));
    }

    private static IpPermission rule(String protocol, Integer fromPort, Integer toPort) {
        IpPermission permission = new IpPermission();
        permission.setIpProtocol(protocol);
        permission.setFromPort(fromPort);
        permission.setToPort(toPort);
        return permission;
    }

    private static IpPermission cidrRule(String protocol, Integer fromPort, Integer toPort, String cidr) {
        IpPermission permission = rule(protocol, fromPort, toPort);
        permission.setIpRanges(List.of(new IpRange(cidr)));
        return permission;
    }

    private static IpPermission groupRule(String protocol, Integer fromPort, Integer toPort, SecurityGroup source) {
        UserIdGroupPair pair = new UserIdGroupPair();
        pair.setGroupId(source.getGroupId());
        pair.setGroupName(source.getGroupName());
        IpPermission permission = rule(protocol, fromPort, toPort);
        permission.setUserIdGroupPairs(List.of(pair));
        return permission;
    }

    private IpPermission prefixRule(String protocol, Integer fromPort, Integer toPort) {
        IpPermission permission = rule(protocol, fromPort, toPort);
        permission.setPrefixListIds(List.of(new PrefixListId(prefixListId, null)));
        return permission;
    }
}
