package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.IpPermission;

import java.util.regex.Pattern;

/**
 * The protocol of a rule that a request authorizes, checked and written as AWS does. Its answers are recorded for
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_security_group_protocol_keywords_are_case_insensitive_aliases.py">
 * names</a>,
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_asgdx_sg_ingress_by_protocol_number_is_stored_as_the_protocol_name.py">
 * numbers of named protocols</a>,
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_security_group_numbered_protocol_ignores_ports_so_a_second_range_is_rejected_as_duplicate.py">
 * other numbers</a>,
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_security_group_unknown_protocol_or_icmpv6_zero_ports_rejected.py">
 * unknown ones</a> and
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_security_group_ingress_permission_without_a_protocol_rejected.py">
 * none</a>.
 */
final class SecurityGroupRuleTraffic {

    private static final String INVALID = "InvalidParameterValue";
    private static final Pattern NUMBER = Pattern.compile("0|[1-9][0-9]{0,2}");

    private SecurityGroupRuleTraffic() {
    }

    /** Refuses a permission that AWS refuses, and gives another one the form in which AWS keeps it. */
    static void prepare(IpPermission permission) {
        String protocol = protocol(permission.getIpProtocol());
        permission.setIpProtocol(protocol);
        if (!SecurityGroupPolicy.hasPorts(protocol)) {
            permission.setFromPort(null);
            permission.setToPort(null);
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
