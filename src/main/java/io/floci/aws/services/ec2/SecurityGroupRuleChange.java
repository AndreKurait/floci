package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.Ipv6Range;
import io.floci.aws.services.ec2.model.PrefixListId;
import io.floci.aws.services.ec2.model.ReferencedSecurityGroup;
import io.floci.aws.services.ec2.model.SecurityGroupRule;
import io.floci.aws.services.ec2.model.UserIdGroupPair;

import java.util.List;
import java.util.Map;

/**
 * An update of ModifySecurityGroupRules that is about more than a rule's description. By the page of
 * <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_SecurityGroupRuleRequest.html">
 * SecurityGroupRuleRequest</a> it names exactly one source, of the type that the rule has. So it is read as the whole
 * rule, and what it leaves out is not taken from the rule before it. What AWS answers to another number of sources or
 * to another type is not recorded.
 */
final class SecurityGroupRuleChange {

    static final String DESCRIPTION = "Description";
    private static final String CIDR_IPV4 = "CidrIpv4";
    private static final String CIDR_IPV6 = "CidrIpv6";
    private static final String PREFIX_LIST = "PrefixListId";
    private static final String GROUP = "ReferencedGroupId";
    private static final List<String> SOURCES = List.of(CIDR_IPV4, CIDR_IPV6, PREFIX_LIST, GROUP);
    /** The members of an update beside the rule's ID. */
    static final List<String> MEMBERS = List.of(DESCRIPTION, "IpProtocol", "FromPort", "ToPort", CIDR_IPV4, CIDR_IPV6,
            PREFIX_LIST, GROUP);

    private SecurityGroupRuleChange() {
    }

    /** Whether {@code update} describes the rule, and not its description alone. */
    static boolean isOfTraffic(Map<String, String> update) {
        return MEMBERS.stream().anyMatch(member -> !DESCRIPTION.equals(member) && update.get(member) != null);
    }

    /** The permission that {@code update} makes of {@code rule}, its protocol and ports as they were sent. */
    static IpPermission permission(SecurityGroupRule rule, Map<String, String> update) {
        List<String> sources = SOURCES.stream().filter(source -> update.get(source) != null).toList();
        if (sources.isEmpty()) {
            throw new AwsException("MissingParameter", "The request must contain one of " + String.join(", ", SOURCES)
                    + " for the security group rule '" + rule.getSecurityGroupRuleId() + "'", 400);
        }
        if (sources.size() > 1) {
            throw new AwsException("InvalidParameterCombination", "Specify only one of " + String.join(", ", sources)
                    + " for the security group rule '" + rule.getSecurityGroupRuleId() + "'", 400);
        }
        String source = sources.getFirst();
        if (!source.equals(sourceOf(rule))) {
            throw new AwsException("InvalidParameterValue", "The type of the security group rule '"
                    + rule.getSecurityGroupRuleId() + "' cannot be changed to " + source, 400);
        }
        IpPermission permission = new IpPermission();
        permission.setIpProtocol(update.get("IpProtocol"));
        permission.setFromPort(port(update.get("FromPort")));
        permission.setToPort(port(update.get("ToPort")));
        String value = update.get(source);
        String description = update.get(DESCRIPTION);
        switch (source) {
            case CIDR_IPV4 -> permission.setIpRanges(List.of(new IpRange(block(value, false), description)));
            case CIDR_IPV6 -> permission.setIpv6Ranges(List.of(new Ipv6Range(block(value, true), description)));
            case PREFIX_LIST -> permission.setPrefixListIds(List.of(new PrefixListId(value, description)));
            default -> permission.setUserIdGroupPairs(List.of(reference(rule, value, description)));
        }
        return permission;
    }

    private static String sourceOf(SecurityGroupRule rule) {
        if (rule.getCidrIpv4() != null) {
            return CIDR_IPV4;
        }
        if (rule.getCidrIpv6() != null) {
            return CIDR_IPV6;
        }
        if (rule.getPrefixListId() != null) {
            return PREFIX_LIST;
        }
        return rule.getReferencedGroupInfo() != null ? GROUP : null;
    }

    /** A block of the other family would make another type of the rule. */
    private static String block(String cidr, boolean ipv6) {
        return CidrCanonicalizer.canonicalize(cidr).filter(block -> block.contains(":") == ipv6)
                .orElseThrow(() -> new AwsException("InvalidParameterValue",
                        "CIDR block " + XmlBuilder.cleaned(cidr) + " is malformed", 400));
    }

    /** An update has no member for the group's account, so the group that the rule names already keeps its own. */
    private static UserIdGroupPair reference(SecurityGroupRule rule, String groupId, String description) {
        ReferencedSecurityGroup before = rule.getReferencedGroupInfo();
        UserIdGroupPair pair = new UserIdGroupPair();
        pair.setGroupId(groupId);
        pair.setUserId(groupId.equals(before.getGroupId()) ? before.getUserId() : null);
        pair.setDescription(description);
        return pair;
    }

    private static Integer port(String value) {
        if (value == null) {
            return null;
        }
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParameterValue", "Invalid integer value " + XmlBuilder.cleaned(value), 400);
        }
    }
}
