package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;

import java.util.List;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * The IDs a request may register in a target group other than one of functions. A public address is refused, so a load
 * balancer forwards to a network's own addresses alone. AWS refuses loopback addresses as well; Floci takes them,
 * because that is where a container's published port is reached.
 */
final class ElbV2TargetIds {

    private static final Pattern IPV4 = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");
    private static final List<String> PRIVATE_IPV4 = List.of(
            "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "100.64.0.0/10", "127.0.0.0/8");
    private static final List<String> PRIVATE_IPV6 = List.of("fc00::/7", "::1/128");

    private ElbV2TargetIds() {
    }

    /**
     * Refuses the first target that {@code group} may not have, given the blocks of its network, the instances and the
     * application load balancers. A group stored with a type AWS does not have takes none.
     */
    static void require(TargetGroup group, List<TargetDescription> targets, Supplier<List<String>> blocks,
                        Predicate<String> isInstance, Predicate<String> isApplicationLoadBalancer) {
        switch (group.getTargetType()) {
            case "lambda" -> { }
            case "ip" -> targets.forEach(target -> requireAddress(group, target.getId(), blocks));
            case "instance" -> {
                targets.forEach(target -> requireInstanceId(target.getId()));
                requireAll(targets, isInstance, "instances");
            }
            case "alb" -> requireAll(targets, isApplicationLoadBalancer, "application load balancers");
            default -> throw invalid("Target type '" + group.getTargetType() + "' is not valid");
        }
    }

    private static void requireAll(List<TargetDescription> targets, Predicate<String> isThere, String kind) {
        List<String> absent = targets.stream().map(TargetDescription::getId).filter(isThere.negate()).toList();
        if (!absent.isEmpty()) {
            throw invalid("The following targets are not valid " + kind + ": '" + String.join("', '", absent) + "'");
        }
    }

    private static void requireAddress(TargetGroup group, String id, Supplier<List<String>> blocks) {
        boolean ipv6 = isIpv6(group);
        if (!isAddress(id, ipv6)) {
            throw invalid("The IP address '" + id + "' is not a valid " + (ipv6 ? "IPv6" : "IPv4") + " address");
        }
        Predicate<String> holdsAddress = block -> CidrCanonicalizer.contains(block, id);
        if ((ipv6 ? PRIVATE_IPV6 : PRIVATE_IPV4).stream().noneMatch(holdsAddress)
                && blocks.get().stream().noneMatch(holdsAddress)) {
            throw invalid("The IP address '" + id + "' is not allowed, as it must be an address from a VPC subnet, "
                    + "RFC1918, or RFC6598");
        }
    }

    static boolean isIpv6(TargetGroup group) {
        return "ipv6".equals(group.getIpAddressType());
    }

    static boolean isAddress(String id) {
        return isAddress(id, false) || isAddress(id, true);
    }

    /** An address in full: the shorter forms Java reads, such as {@code 10.1}, are none to AWS. */
    private static boolean isAddress(String id, boolean ipv6) {
        return id != null && (ipv6 ? id.indexOf(':') >= 0 && CidrCanonicalizer.contains("::/0", id)
                : IPV4.matcher(id).matches() && CidrCanonicalizer.contains("0.0.0.0/0", id));
    }

    private static void requireInstanceId(String id) {
        if (id == null || !id.startsWith("i-")) {
            throw invalid("Instance ID '" + id + "' is not valid");
        }
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationError", message, 400);
    }
}
