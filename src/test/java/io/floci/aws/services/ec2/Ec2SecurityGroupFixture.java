package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.TestAccount;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.SecurityGroup;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRule;

import java.util.ArrayList;
import java.util.List;

/** A new account with two security groups in a VPC of their own, and what the tests of a group's rules ask for. */
abstract class Ec2SecurityGroupFixture {

    @RegisterExtension
    final TestAccount account = new TestAccount();

    final Ec2Client ec2 = account.client(Ec2Client.builder());
    String vpc;
    String group;
    String peerGroup;
    private final List<String> vpcs = new ArrayList<>();
    private final List<String> groups = new ArrayList<>();

    @BeforeEach
    void createGroups() {
        vpc = newVpc("10.94.0.0/16");
        group = newGroup(vpc, "target");
        peerGroup = newGroup(vpc, "peer");
    }

    /** No rule or peering that a test took away again holds a group or its VPC. */
    @AfterEach
    void deleteGroups() {
        groups.forEach(made -> ec2.deleteSecurityGroup(request -> request.groupId(made)));
        vpcs.forEach(made -> ec2.deleteVpc(request -> request.vpcId(made)));
    }

    String newVpc(String cidr) {
        String made = ec2.createVpc(request -> request.cidrBlock(cidr)).vpc().vpcId();
        vpcs.add(made);
        return made;
    }

    /** Without a VPC it is a group of the account's default one. */
    String newGroup(String vpc, String name) {
        String made = ec2.createSecurityGroup(request -> request.vpcId(vpc).groupName(name)
                .description("Rules of a group")).groupId();
        groups.add(made);
        return made;
    }

    List<SecurityGroupRule> authorize(boolean egress, IpPermission... permissions) {
        return egress
                ? ec2.authorizeSecurityGroupEgress(request -> request.groupId(group).ipPermissions(permissions))
                        .securityGroupRules()
                : ec2.authorizeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(permissions))
                        .securityGroupRules();
    }

    SecurityGroup describedGroup() {
        return ec2.describeSecurityGroups(request -> request.groupIds(group)).securityGroups().getFirst();
    }

    List<SecurityGroupRule> rules(String of) {
        return ec2.describeSecurityGroupRules(request -> request.filters(filter -> filter.name("group-id").values(of)))
                .securityGroupRules();
    }

    List<SecurityGroupRule> rules(boolean egress) {
        return rules(group).stream().filter(rule -> rule.isEgress() == egress).toList();
    }

    static IpPermission tcp(int port, String source) {
        return permission("tcp", port, port, source);
    }

    static IpPermission permission(String protocol, Integer from, Integer to, String source) {
        return permission(protocol, from, to, source, null);
    }

    /** The source is a group, a prefix list, an IPv6 or an IPv4 block, as its form says. */
    static IpPermission permission(String protocol, Integer from, Integer to, String source, String description) {
        IpPermission.Builder permission = IpPermission.builder().ipProtocol(protocol).fromPort(from).toPort(to);
        if (source.startsWith("sg-")) {
            permission.userIdGroupPairs(pair -> pair.groupId(source).description(description));
        } else if (source.startsWith("pl-")) {
            permission.prefixListIds(list -> list.prefixListId(source).description(description));
        } else if (source.contains(":")) {
            permission.ipv6Ranges(range -> range.cidrIpv6(source).description(description));
        } else {
            permission.ipRanges(range -> range.cidrIp(source).description(description));
        }
        return permission.build();
    }

    static void assertDuplicate(String rule, Executable call) {
        AwsSdkErrors.assertAwsError("InvalidPermission.Duplicate", 400, "the specified rule \"peer: " + rule
                + ", ALLOW\" already exists", call);
    }
}
