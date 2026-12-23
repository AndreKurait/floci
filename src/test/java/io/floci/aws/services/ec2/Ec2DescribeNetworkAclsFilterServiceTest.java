package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.NetworkAcl;
import io.floci.aws.services.ec2.model.NetworkAclAssociation;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Tag;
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
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The DescribeNetworkAcls filters whose names the service accepts, each answered from what the network ACL, its
 * entries and its subnet associations store: a filter that does not match an ACL must leave it out, not return every
 * ACL. The names are those of the Filter.N list in the
 * <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DescribeNetworkAcls.html">DescribeNetworkAcls</a>
 * API reference page.
 */
class Ec2DescribeNetworkAclsFilterServiceTest {

    private static final String REGION = "us-east-1";
    // A value that no network ACL has for any filter.
    private static final String NO_SUCH_VALUE = "floci-no-such-value";

    private final Ec2Service service = mockModeService();

    // The VPC's default ACL, a custom ACL with entries of its own and one with none. The account's default VPC shares
    // the region, so each lookup is scoped to this VPC with a vpc-id filter, which also joins two filters.
    private Vpc vpc;
    private NetworkAcl defaultAcl;
    private NetworkAcl web;
    private NetworkAcl bare;
    private Subnet subnet;
    private String webAssociationId;

    private void createAcls() throws Exception {
        vpc = service.createVpc(REGION, "10.70.0.0/16", false);
        subnet = service.createSubnet(REGION, vpc.getVpcId(), "10.70.1.0/24", "us-east-1a");
        defaultAcl = service.describeNetworkAcls(REGION, List.of(),
                List.of(entry("vpc-id", vpc.getVpcId()), entry("default", "true"))).getFirst();
        web = service.createNetworkAcl(REGION, vpc.getVpcId());
        bare = service.createNetworkAcl(REGION, vpc.getVpcId());
        service.createNetworkAclEntry(REGION, web.getNetworkAclId(), 100, "tcp", "allow", false, "10.71.0.0/16", null,
                null, null, 80, 443, false);
        service.createNetworkAclEntry(REGION, web.getNetworkAclId(), 110, "icmp", "deny", true, "192.168.0.0/16", null,
                8, 0, null, null, false);
        service.createNetworkAclEntry(REGION, web.getNetworkAclId(), 120, "17", "allow", false, null, "2001:db8::/32",
                null, null, 53, 53, false);
        String defaultAssociationId = defaultAcl.getAssociations().stream()
                .filter(a -> subnet.getSubnetId().equals(a.getSubnetId()))
                .map(NetworkAclAssociation::getNetworkAclAssociationId)
                .findFirst().orElseThrow();
        webAssociationId = service.replaceNetworkAclAssociation(REGION, defaultAssociationId, web.getNetworkAclId())
                .getNetworkAclAssociationId();
        service.createTags(REGION, List.of(web.getNetworkAclId()), List.of(new Tag("Name", "web")));
    }

    @Test
    void defaultFilterReturnsOnlyTheDefaultOrOnlyTheCustomAcls() throws Exception {
        createAcls();

        assertEquals(Set.of(defaultAcl.getNetworkAclId()), described("default", "true"));
        assertEquals(Set.of(web.getNetworkAclId(), bare.getNetworkAclId()), described("default", "false"));
    }

    @Test
    void associationFiltersReturnOnlyTheAclTheSubnetIsAssociatedWith() throws Exception {
        createAcls();

        assertEquals(Set.of(web.getNetworkAclId()), described("association.subnet-id", subnet.getSubnetId()));
        assertEquals(Set.of(web.getNetworkAclId()), described("association.association-id", webAssociationId));
        assertEquals(Set.of(web.getNetworkAclId()),
                described("association.network-acl-association-id", webAssociationId));
        assertEquals(Set.of(web.getNetworkAclId()), described("association.network-acl-id", web.getNetworkAclId()));
        assertEquals(Set.of(), described("association.subnet-id", "subnet-0123456789abcdef0"));
        assertEquals(Set.of(), described("association.association-id", "aclassoc-0123456789abcdef0"));
        assertEquals(Set.of(), described("association.network-acl-id", bare.getNetworkAclId()));
    }

    @Test
    void entryAddressFiltersReturnOnlyAclsWithAnEntryForThatRange() throws Exception {
        createAcls();

        assertEquals(Set.of(web.getNetworkAclId()), described("entry.cidr", "10.71.0.0/16"));
        assertEquals(Set.of(web.getNetworkAclId()), described("entry.cidr", "192.168.0.0/16"));
        assertEquals(allOfTheVpc(), described("entry.cidr", "0.0.0.0/0"));
        assertEquals(Set.of(), described("entry.cidr", "10.99.0.0/16"));
        assertEquals(Set.of(web.getNetworkAclId()), described("entry.ipv6-cidr", "2001:db8::/32"));
        assertEquals(Set.of(), described("entry.ipv6-cidr", "2001:db8:1::/48"));
    }

    @Test
    void entryPortAndIcmpFiltersReturnOnlyAclsWithAnEntryForThem() throws Exception {
        createAcls();

        assertEquals(Set.of(web.getNetworkAclId()), described("entry.port-range.from", "80"));
        assertEquals(Set.of(web.getNetworkAclId()), described("entry.port-range.to", "443"));
        assertEquals(Set.of(web.getNetworkAclId()), described("entry.port-range.from", "53"));
        assertEquals(Set.of(), described("entry.port-range.from", "22"));
        assertEquals(Set.of(), described("entry.port-range.to", "22"));
        assertEquals(Set.of(web.getNetworkAclId()), described("entry.icmp.type", "8"));
        assertEquals(Set.of(web.getNetworkAclId()), described("entry.icmp.code", "0"));
        assertEquals(Set.of(), described("entry.icmp.type", "3"));
        assertEquals(Set.of(), described("entry.icmp.code", "4"));
    }

    @Test
    void entryProtocolFilterTakesTheNameOrTheNumberOfTheProtocol() throws Exception {
        createAcls();

        assertEquals(Set.of(web.getNetworkAclId()), described("entry.protocol", "tcp"));
        assertEquals(Set.of(web.getNetworkAclId()), described("entry.protocol", "6"));
        assertEquals(Set.of(web.getNetworkAclId()), described("entry.protocol", "icmp"));
        assertEquals(Set.of(web.getNetworkAclId()), described("entry.protocol", "1"));
        assertEquals(Set.of(web.getNetworkAclId()), described("entry.protocol", "udp"));
        assertEquals(Set.of(web.getNetworkAclId()), described("entry.protocol", "17"));
        assertEquals(allOfTheVpc(), described("entry.protocol", "-1"));
        assertEquals(Set.of(), described("entry.protocol", "icmpv6"));
        assertEquals(Set.of(), described("entry.protocol", "47"));
    }

    @Test
    void entryRuleFiltersReturnOnlyAclsWithAnEntryWithThatActionDirectionOrNumber() throws Exception {
        createAcls();

        Set<String> defaultAndWeb = Set.of(defaultAcl.getNetworkAclId(), web.getNetworkAclId());

        assertEquals(defaultAndWeb, described("entry.rule-action", "allow"));
        assertEquals(allOfTheVpc(), described("entry.rule-action", "deny"));
        assertEquals(allOfTheVpc(), described("entry.egress", "true"));
        assertEquals(defaultAndWeb, described("entry.rule-number", "100"));
        assertEquals(Set.of(web.getNetworkAclId()), described("entry.rule-number", "110"));
        assertEquals(allOfTheVpc(), described("entry.rule-number", "32767"));
        assertEquals(Set.of(), described("entry.rule-number", "200"));
    }

    @Test
    void ownerIdFilterReturnsOnlyAclsOfThatAccount() throws Exception {
        createAcls();

        assertEquals(allOfTheVpc(), described("owner-id", web.getOwnerId()));
        assertEquals(Set.of(), described("owner-id", "999999999999"));
    }

    @Test
    void tagFiltersReturnOnlyTheAclsThatCarryTheTag() throws Exception {
        createAcls();

        assertEquals(Set.of(web.getNetworkAclId()), described("tag:Name", "web"));
        assertEquals(Set.of(), described("tag:Name", "other"));
        assertEquals(Set.of(web.getNetworkAclId()), described("tag-key", "Name"));
        assertEquals(Set.of(), described("tag-key", "Owner"));
        assertEquals(Set.of(web.getNetworkAclId()), described("tag-value", "web"));
    }

    @Test
    void noAcceptedFilterNameMatchesEveryAclForAValueNoAclHas() throws Exception {
        createAcls();
        Set<String> names = new TreeSet<>(Ec2Service.DESCRIBE_NETWORK_ACLS_FILTER_NAMES);
        names.add("tag:Name");

        List<String> matchingEverything = new ArrayList<>();
        for (String name : names) {
            if (described(name, NO_SUCH_VALUE).size() == allOfTheVpc().size()) {
                matchingEverything.add(name);
            }
        }

        assertEquals(List.of(), matchingEverything);
    }

    @Test
    void aFilterWithoutValuesMatchesNoAclWhateverItsName() throws Exception {
        createAcls();
        Set<String> names = new TreeSet<>(Ec2Service.DESCRIBE_NETWORK_ACLS_FILTER_NAMES);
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
    void aFilterNameNoNetworkAclFilterTakesIsRefused() throws Exception {
        createAcls();

        AwsException refused = assertThrows(AwsException.class, () -> described("not-a-filter", "anything"));

        assertEquals("InvalidParameterValue", refused.getErrorCode());
    }

    private Set<String> allOfTheVpc() {
        return Set.of(defaultAcl.getNetworkAclId(), web.getNetworkAclId(), bare.getNetworkAclId());
    }

    private static Map.Entry<String, List<String>> entry(String name, String value) {
        return new SimpleEntry<>(name, List.of(value));
    }

    private Set<String> described(String filterName, String value) {
        return describedWithValues(filterName, List.of(value));
    }

    private Set<String> describedWithValues(String filterName, List<String> values) {
        List<Map.Entry<String, List<String>>> filters = List.of(
                entry("vpc-id", vpc.getVpcId()), new SimpleEntry<>(filterName, values));
        return service.describeNetworkAcls(REGION, List.of(), filters).stream()
                .map(NetworkAcl::getNetworkAclId).collect(Collectors.toSet());
    }
}
