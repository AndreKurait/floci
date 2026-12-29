package io.floci.aws.services.ec2;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The fields a flow log record can carry, each with the version it came with, as the
 * <a href="https://docs.aws.amazon.com/vpc/latest/userguide/flow-log-records.html">Flow log records</a> page lists
 * them, and those of a
 * <a href="https://docs.aws.amazon.com/vpc/latest/tgw/tgw-flow-logs.html">transit gateway's records</a>.
 */
final class FlowLogFields {

    private static final Map<String, Integer> NETWORK_FIELDS = versions("""
            2 version account-id interface-id srcaddr dstaddr srcport dstport protocol packets bytes start end action
            2 log-status
            3 vpc-id subnet-id instance-id tcp-flags type pkt-srcaddr pkt-dstaddr
            4 region az-id sublocation-type sublocation-id
            5 pkt-src-aws-service pkt-dst-aws-service flow-direction traffic-path
            7 ecs-cluster-arn ecs-cluster-name ecs-container-instance-arn ecs-container-instance-id ecs-container-id
            7 ecs-second-container-id ecs-service-name ecs-task-definition-arn ecs-task-arn ecs-task-id
            8 reject-reason
            9 resource-id
            10 encryption-status
            11 instance-tag instance-tag-2 interface-tag interface-tag-2 asg-tag asg-tag-2 interface-type
            11 next-hop-interface-id next-hop-subnet-id next-hop-az-id next-hop-vpc-id next-hop-interface-type
            12 eks-cluster-arn eks-pod-name eks-pod-uid eks-pod-namespace eks-node-name eks-label-app
            12 eks-label-app-kubernetes-io-name eks-label-app-kubernetes-io-instance
            12 eks-label-app-kubernetes-io-managed-by eks-label-app-kubernetes-io-version
            12 eks-label-app-kubernetes-io-component eks-label-1 eks-label-2 eks-label-3 eks-label-4
            """);

    private static final Map<String, Integer> TRANSIT_GATEWAY_FIELDS = versions("""
            2 version account-id srcaddr dstaddr srcport dstport protocol packets bytes start end log-status
            3 type tcp-flags
            4 region
            5 flow-direction pkt-src-aws-service pkt-dst-aws-service
            6 resource-type tgw-id tgw-attachment-id tgw-src-vpc-account-id tgw-dst-vpc-account-id tgw-src-vpc-id
            6 tgw-dst-vpc-id tgw-src-subnet-id tgw-dst-subnet-id tgw-src-eni tgw-dst-eni tgw-src-az-id tgw-dst-az-id
            6 tgw-pair-attachment-id packets-lost-no-route packets-lost-blackhole packets-lost-mtu-exceeded
            6 packets-lost-ttl-expired
            13 src-nat-addr dst-nat-addr
            14 packets-lost-no-policy src-ctx-data
            """);

    /** One {@code ${field}} of a LogFormat, whatever it names. */
    private static final Pattern TOKEN = Pattern.compile("\\$\\{([^}\\s]+)\\}");

    /** "Specify the fields using the ${field-id} format, separated by spaces" (CreateFlowLogs, LogFormat). */
    private static final Pattern FORMAT = Pattern.compile("\\s*" + TOKEN.pattern() + "(\\s+" + TOKEN.pattern()
            + ")*\\s*");

    private FlowLogFields() {
    }

    static boolean isFormat(String logFormat) {
        return FORMAT.matcher(logFormat).matches();
    }

    /** The fields {@code logFormat} names, in its order. */
    static List<String> named(String logFormat) {
        List<String> fields = new ArrayList<>();
        Matcher token = TOKEN.matcher(logFormat);
        while (token.find()) {
            fields.add(token.group(1));
        }
        return List.copyOf(fields);
    }

    /**
     * Those of {@code fields} that no record has, in order. AWS does not say what it answers to a field that only the
     * records of another type of resource have, so that is none of them.
     */
    static List<String> unknown(List<String> fields) {
        return fields.stream()
                .filter(field -> !NETWORK_FIELDS.containsKey(field) && !TRANSIT_GATEWAY_FIELDS.containsKey(field))
                .distinct().sorted().toList();
    }

    /**
     * "If you use a custom format, the version is the highest version among the specified fields" (Flow log records). A
     * field of no version, which a flow log stored earlier can still name, counts for none.
     */
    static int version(List<String> fields) {
        return fields.stream().mapToInt(field -> NETWORK_FIELDS.getOrDefault(field,
                TRANSIT_GATEWAY_FIELDS.getOrDefault(field, 2))).max().orElse(2);
    }

    private static Map<String, Integer> versions(String table) {
        Map<String, Integer> versions = new HashMap<>();
        for (String line : table.lines().toList()) {
            String[] cells = line.split(" ");
            for (int i = 1; i < cells.length; i++) {
                versions.put(cells[i], Integer.valueOf(cells[0]));
            }
        }
        return Map.copyOf(versions);
    }
}
