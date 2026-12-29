package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;

/**
 * An entry of a network ACL that a request writes or deletes, checked as AWS does. Its answers are recorded for the
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_asgssh_nacl_rule_number_outside_1_to_32766_rejected.py">
 * rule number</a>, the
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_asgssh_nacl_protocol_keyword_instead_of_number_rejected.py">
 * name of a protocol</a>, the
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/wire/ec2/network-acl-entry-rule-action-outside-allow-deny-refused.json">
 * action</a>, a
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_asgssh_nacl_tcp_entry_without_port_range_rejected.py">
 * missing port range</a>,
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_create_network_acl_entry_cidr_and_ipv6_cidr_mutually_exclusive_rejected.py">
 * two blocks</a>, a
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_network_acl_entry_malformed_ipv6_cidr_rejected.py">
 * malformed block</a> and an
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/wire/ec2/network-acl-create-configure-entries-delete.json">
 * entry that is not there</a>. Not recorded, and kept as it is given: an entry without a block, ports that cannot exist
 * or are in reverse, and an ICMP entry without a type or a code.
 */
final class NetworkAclEntryCheck {

    private static final String INVALID = "InvalidParameterValue";
    private static final int LAST_NUMBER = 32766;

    private NetworkAclEntryCheck() {
    }

    static void requireWritable(int ruleNumber, String protocol, String ruleAction, String cidrBlock,
                                String ipv6CidrBlock, Integer from, Integer to) {
        requireNumber(ruleNumber);
        if (!isNumber(protocol)) {
            throw SecurityGroupRuleTraffic.unknownProtocol(protocol);
        }
        if (!"allow".equalsIgnoreCase(ruleAction) && !"deny".equalsIgnoreCase(ruleAction)) {
            throw new AwsException(INVALID, "Value (" + ruleAction + ") for parameter ruleAction is invalid."
                    + " Not a valid action.", 400);
        }
        if ("6".equals(protocol) || "17".equals(protocol)) {
            requireGiven("portRange.from", from);
            requireGiven("portRange.to", to);
        }
        if (cidrBlock != null && ipv6CidrBlock != null) {
            throw new AwsException("InvalidParameterCombination",
                    "The parameter cidrBlock cannot be used with the parameter ipv6CidrBlock", 400);
        }
        requireWellFormed(cidrBlock, false);
        requireWellFormed(ipv6CidrBlock, true);
    }

    static void requireNumber(int ruleNumber) {
        if (!isOfAnEntry(ruleNumber)) {
            throw new AwsException(INVALID, "Value (" + ruleNumber + ") for parameter ruleNumber is invalid. Rulenumber"
                    + " must be in range 1.." + LAST_NUMBER, 400);
        }
    }

    /** False for the number of the rule that ends every network ACL, too. */
    static boolean isOfAnEntry(int ruleNumber) {
        return ruleNumber >= 1 && ruleNumber <= LAST_NUMBER;
    }

    static AwsException notFound(String networkAclId, int ruleNumber, boolean egress) {
        return new AwsException("InvalidNetworkAclEntry.NotFound", "no " + (egress ? "egress" : "ingress")
                + " entry with number " + ruleNumber + " in network ACL " + networkAclId, 400);
    }

    private static boolean isNumber(String protocol) {
        return "-1".equals(protocol) || SecurityGroupRuleTraffic.isProtocolNumber(protocol);
    }

    private static void requireGiven(String name, Integer port) {
        if (port == null) {
            throw new AwsException("MissingParameter", "The request must contain the parameter " + name, 400);
        }
    }

    private static void requireWellFormed(String block, boolean ipv6) {
        if (block != null && (ipv6 != block.contains(":") || CidrCanonicalizer.canonicalize(block).isEmpty())) {
            throw new AwsException(INVALID, "CIDR block " + block + " is malformed", 400);
        }
    }
}
