package io.floci.aws.services.ec2;

import io.floci.aws.testing.QueryRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static io.floci.aws.services.ec2.Ec2QueryCalls.ec2;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * DescribeSecurityGroupRules answers its documented filters from what the rule stores and refuses a name AWS does not
 * document, DescribeNetworkInterfacePermissions refuses an undocumented name, and a filter that carries no value
 * matches nothing in these calls and in DescribeDhcpOptions.
 *
 * <p>Each test runs in an account of its own, so the rules, groups and options of other tests are not in the answer.
 */
@QuarkusTest
class Ec2DescribeRulesPermissionsDhcpFilterIntegrationTest {

    private static final AtomicLong ACCOUNTS = new AtomicLong(726600000000L);
    private static final String RULES = "DescribeSecurityGroupRulesResponse.securityGroupRuleSet.item";
    private static final String DHCP_OPTIONS = "DescribeDhcpOptionsResponse.dhcpOptionsSet.item";

    private final String account = Long.toString(ACCOUNTS.incrementAndGet());

    private String createVpc(String cidr) {
        return ec2(account, "CreateVpc", "CidrBlock", cidr).getString("CreateVpcResponse.vpc.vpcId");
    }

    private String createGroup(String vpcId, String name) {
        return ec2(account, "CreateSecurityGroup", "GroupName", name, "GroupDescription", name, "VpcId", vpcId)
                .getString("CreateSecurityGroupResponse.groupId");
    }

    private String allowIngress(String groupId, String port) {
        return ec2(account, "AuthorizeSecurityGroupIngress", "GroupId", groupId, "IpPermissions.1.IpProtocol", "tcp",
                "IpPermissions.1.FromPort", port, "IpPermissions.1.ToPort", port,
                "IpPermissions.1.IpRanges.1.CidrIp", "10.0.0.0/8")
                .getString("AuthorizeSecurityGroupIngressResponse.securityGroupRuleSet.item.securityGroupRuleId");
    }

    private int ruleCount(String... params) {
        return ec2(account, "DescribeSecurityGroupRules", params).getInt(RULES + ".size()");
    }

    @Test
    void securityGroupRulesAreNarrowedByEveryDocumentedFilter() {
        String vpcId = createVpc("10.81.0.0/16");
        String sshGroup = createGroup(vpcId, "ssh");
        String httpsGroup = createGroup(vpcId, "https");
        String sshRule = allowIngress(sshGroup, "22");
        String httpsRule = allowIngress(httpsGroup, "443");
        ec2(account, "CreateTags", "ResourceId.1", sshRule, "Tag.1.Key", "Name", "Tag.1.Value", "ssh-in");

        // A group holds the rule just added plus its default egress rule.
        assertThat(ruleCount("Filter.1.Name", "group-id", "Filter.1.Value.1", sshGroup), equalTo(2));
        assertThat(ruleCount("Filter.1.Name", "security-group-rule-id", "Filter.1.Value.1", sshRule), equalTo(1));
        assertThat(ruleCount("Filter.1.Name", "security-group-rule-id", "Filter.1.Value.1", "sgr-0000000000000000"),
                equalTo(0));
        assertThat(ruleCount("Filter.1.Name", "tag:Name", "Filter.1.Value.1", "ssh-in"), equalTo(1));
        assertThat(ruleCount("Filter.1.Name", "tag:Name", "Filter.1.Value.1", "other"), equalTo(0));
        assertThat(ruleCount("Filter.1.Name", "tag-key", "Filter.1.Value.1", "Name"), equalTo(1));
        assertThat(ruleCount("Filter.1.Name", "group-id", "Filter.1.Value.1", httpsGroup,
                "Filter.2.Name", "security-group-rule-id", "Filter.2.Value.1", sshRule), equalTo(0));
        assertThat(ruleCount("SecurityGroupRuleId.1", httpsRule,
                "Filter.1.Name", "group-id", "Filter.1.Value.1", httpsGroup), equalTo(1));
    }

    private RequestSpecification inAccount(String action, String... params) {
        return QueryRequests.request(account, "ec2", action, params);
    }

    @Test
    void aSecurityGroupRuleFilterNameAwsDoesNotDocumentIsRefused() {
        inAccount("DescribeSecurityGroupRules", "Filter.1.Name", "description", "Filter.1.Value.1", "anything")
                .post("/").then().statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"))
                .body("Response.Errors.Error.Message", containsString("description"));
    }

    @Test
    void aNetworkInterfacePermissionFilterNameAwsDoesNotDocumentIsRefused() {
        inAccount("DescribeNetworkInterfacePermissions",
                        "Filter.1.Name", "not-a-filter", "Filter.1.Value.1", "anything")
                .post("/").then().statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"))
                .body("Response.Errors.Error.Message", containsString("not-a-filter"));
    }

    @Test
    void aFilterWithoutValuesMatchesNothingInRulesAndDhcpOptions() {
        allowIngress(createGroup(createVpc("10.82.0.0/16"), "ssh"), "22");
        String optionsId = ec2(account, "CreateDhcpOptions", "DhcpConfiguration.1.Key", "domain-name",
                "DhcpConfiguration.1.Value.1", "filter-probe.example")
                .getString("CreateDhcpOptionsResponse.dhcpOptions.dhcpOptionsId");

        assertThat(ruleCount("Filter.1.Name", "group-id"), equalTo(0));
        assertThat(ec2(account, "DescribeDhcpOptions", "Filter.1.Name", "dhcp-options-id")
                .getInt(DHCP_OPTIONS + ".size()"), equalTo(0));
        assertThat(ec2(account, "DescribeDhcpOptions", "Filter.1.Name", "dhcp-options-id",
                "Filter.1.Value.1", optionsId).getString(DHCP_OPTIONS + ".dhcpOptionsId"), equalTo(optionsId));
    }
}
