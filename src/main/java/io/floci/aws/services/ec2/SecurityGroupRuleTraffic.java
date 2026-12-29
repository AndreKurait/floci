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
 * missing</a>,
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_ec2mr_inv2_authorize_ingress_rejects_an_inverted_port_range.py">
 * in reverse</a>,
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/wire/ec2/security-group-ingress-port-bounds-by-protocol.json">
 * below 0</a> or
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/wire/ec2/sshp-traj-ssh-ingress-rule-authoring-mistakes.json">
 * above 65535</a>; for ICMP and ICMPv6 types and codes that are
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/wire/ec2/security-group-ingress-icmp-type-and-code-validation.json">
 * missing or above 255</a>, for
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_security_group_icmp_all_types_with_one_code_rejected.py">
 * one code of every ICMP type</a> and for
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_authorize_ingress_icmpv6_without_ports_stored_as_all_types_and_codes.py">
 * ICMPv6 without a type</a>. A type or code below -1 is not recorded and is refused like one above 255.
 */
final class SecurityGroupRuleTraffic {

    private static final String INVALID = "InvalidParameterValue";
    /** Every ICMP type, or every code. */
    private static final int ALL = -1;
    private static final int LAST_PORT = 65535;
    private static final int LAST_ICMP = 255;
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
            case "icmp" -> requireTypeAndCode("ICMP", permission.getFromPort(), permission.getToPort());
            case "icmpv6" -> {
                requireEveryTypeFromIpv4(permission, from, to);
                if (permission.getFromPort() != null || permission.getToPort() != null) {
                    requireTypeAndCode("ICMPv6", permission.getFromPort(), permission.getToPort());
                }
            }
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
        requireInRange("TCP/UDP (from) port", from, 0, LAST_PORT);
        requireInRange("TCP/UDP (to) port", to, 0, LAST_PORT);
        if (from > to) {
            throw new AwsException(INVALID, "Invalid TCP/UDP port range(" + from + ":" + to + ")", 400);
        }
    }

    private static void requireTypeAndCode(String protocol, Integer type, Integer code) {
        if (type == null || code == null) {
            throw new AwsException(INVALID, "Invalid value for portRange. Must specify both from and to ports with "
                    + protocol + ".", 400);
        }
        if (type == ALL && code != ALL) {
            throw new AwsException(INVALID, "Wildcard " + protocol + " type MUST have wildcard " + protocol + " code",
                    400);
        }
        requireInRange(protocol + " type", type, ALL, LAST_ICMP);
        requireInRange(protocol + " code", code, ALL, LAST_ICMP);
    }

    private static void requireInRange(String what, int value, int first, int last) {
        if (value < first || value > last) {
            throw new AwsException(INVALID, what + " (" + value + ") out of range", 400);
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
        if ("-1".equals(protocol) || SecurityGroupPolicy.hasPorts(protocol) || isProtocolNumber(protocol)) {
            return protocol;
        }
        throw unknownProtocol(requested);
    }

    static boolean isProtocolNumber(String protocol) {
        return protocol != null && NUMBER.matcher(protocol).matches() && Integer.parseInt(protocol) <= 255;
    }

    static AwsException unknownProtocol(String requested) {
        return new AwsException(INVALID, "Invalid value '" + requested + "' for IP protocol. Unknown protocol.", 400);
    }
}
