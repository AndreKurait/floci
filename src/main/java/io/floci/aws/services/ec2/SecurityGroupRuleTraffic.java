package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.IpPermission;

import java.util.regex.Pattern;

/**
 * The protocol and ports of a rule that a request authorizes, checked and written as AWS does. Its answers are recorded
 * for protocols by
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_security_group_protocol_keywords_are_case_insensitive_aliases.py">
 * name</a>, by the
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_asgdx_sg_ingress_by_protocol_number_is_stored_as_the_protocol_name.py">
 * number of a named one</a>, by
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_security_group_numbered_protocol_ignores_ports_so_a_second_range_is_rejected_as_duplicate.py">
 * another number</a>,
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_security_group_unknown_protocol_or_icmpv6_zero_ports_rejected.py">
 * unknown ones and ICMPv6</a>, and
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_security_group_ingress_permission_without_a_protocol_rejected.py">
 * none</a>; for TCP and UDP ports that are
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_egress_tcp_rule_without_a_port_range_rejected.py">
 * missing</a> or
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_ec2mr_inv2_authorize_ingress_rejects_an_inverted_port_range.py">
 * in reverse</a>; for
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_security_group_icmp_all_types_with_one_code_rejected.py">
 * one code of every ICMP type</a> and for
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_authorize_ingress_icmpv6_without_ports_stored_as_all_types_and_codes.py">
 * ICMPv6 without a type</a>. ICMP needs a type and a code too, by the page of
 * <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_IpPermission.html">IpPermission</a>, but what AWS
 * answers without them is not recorded. Neither is its answer to a port, type or code that cannot exist: such a rule is
 * kept and matches nothing.
 */
final class SecurityGroupRuleTraffic {

    private static final String INVALID = "InvalidParameterValue";
    /** Every ICMP type, or every code. */
    private static final int ALL = -1;
    private static final Pattern NUMBER = Pattern.compile("0|[1-9][0-9]{0,2}");

    private SecurityGroupRuleTraffic() {
    }

    /** Refuses a permission that AWS refuses, and gives another one the form in which AWS keeps it. */
    static void prepare(IpPermission permission) {
        String protocol = protocol(permission.getIpProtocol());
        Integer from = SecurityGroupPolicy.keptPort(protocol, permission.getFromPort());
        Integer to = SecurityGroupPolicy.keptPort(protocol, permission.getToPort());
        switch (protocol) {
            case "tcp", "udp" -> requirePortRange(from, to);
            case "icmp" -> requireTypeAndCode(permission.getFromPort(), permission.getToPort());
            case "icmpv6" -> requireEveryTypeFromIpv4(permission, from, to);
            default -> { }
        }
        permission.setIpProtocol(protocol);
        permission.setFromPort(from);
        permission.setToPort(to);
    }

    private static void requirePortRange(Integer from, Integer to) {
        if (from == null || to == null) {
            throw new AwsException(INVALID, "Invalid value for portRange. Must specify both from and to ports with"
                    + " TCP/UDP.", 400);
        }
        if (from > to) {
            throw new AwsException(INVALID, "Invalid TCP/UDP port range(" + from + ":" + to + ")", 400);
        }
    }

    private static void requireTypeAndCode(Integer type, Integer code) {
        if (type == null || code == null) {
            throw new AwsException(INVALID, "Invalid value for portRange. Must specify both from and to ports with"
                    + " ICMP.", 400);
        }
        if (type == ALL && code != ALL) {
            throw new AwsException(INVALID, "Wildcard ICMP type MUST have wildcard ICMP code", 400);
        }
    }

    /** Recorded for an IPv4 block only, although the text would cover an IPv6 one, which keeps its type here. */
    private static void requireEveryTypeFromIpv4(IpPermission permission, int type, int code) {
        if (!permission.getIpRanges().isEmpty() && (type != ALL || code != ALL)) {
            throw new AwsException(INVALID, "When protocol is 58 and remote-ip-range is specified, port range must"
                    + " either not be specified or must be specified as from=-1 and to=-1.", 400);
        }
    }

    private static String protocol(String requested) {
        if (requested == null) {
            throw new AwsException(INVALID, "Invalid value 'null' for protocol. VPC security group rules must specify"
                    + " protocols explicitly.", 400);
        }
        String protocol = SecurityGroupPolicy.normalizeProtocol(requested);
        if ("-1".equals(protocol) || SecurityGroupPolicy.hasPorts(protocol)
                || NUMBER.matcher(protocol).matches() && Integer.parseInt(protocol) <= 255) {
            return protocol;
        }
        throw new AwsException(INVALID, "Invalid value '" + requested + "' for IP protocol. Unknown protocol.", 400);
    }
}
