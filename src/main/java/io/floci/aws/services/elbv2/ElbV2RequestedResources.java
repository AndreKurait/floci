package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsQueryLists;
import jakarta.ws.rs.core.MultivaluedMap;

import java.util.List;

/**
 * Checks the ARNs and names of a request before anything is looked up. An ARN of another type, of another Region than
 * the request's or with a longer name than Elastic Load Balancing gives is refused as no ARN of the kind, not as one
 * that is not there. The operations left out here take any ARN and answer that nothing was found.
 */
final class ElbV2RequestedResources {

    private static final int MAX_DESCRIBED = 20;
    private static final int MAX_NAME_LENGTH = 32;

    private ElbV2RequestedResources() {
    }

    static void check(String action, MultivaluedMap<String, String> p, String region) {
        switch (action) {
            case "DescribeLoadBalancers" -> loadBalancers(p, region);
            case "DescribeTargetGroups" -> targetGroups(p, region);
            case "DescribeListeners" -> requireEither(p, "ListenerArns", "LoadBalancerArn",
                    "You must specify either listener ARNs or a load balancer ARN");
            case "DescribeRules" -> requireEither(p, "RuleArns", "ListenerArn",
                    "You must specify either listener rule ARNs or a listener ARN");
            case "DescribeTags" -> {
                if (values(p, "ResourceArns").size() > MAX_DESCRIBED) {
                    throw invalid("Cannot have more than " + MAX_DESCRIBED + " resources described");
                }
            }
            case "DescribeTargetHealth" -> requireTargetGroup(region, p.getFirst("TargetGroupArn"));
            case "DescribeLoadBalancerAttributes" -> requireArn(region, p.getFirst("LoadBalancerArn"));
            case "DescribeTargetGroupAttributes" -> requireArn(region, p.getFirst("TargetGroupArn"));
            case "ModifyListener", "ModifyListenerAttributes", "DescribeListenerAttributes",
                 "AddListenerCertificates", "RemoveListenerCertificates", "DescribeListenerCertificates" ->
                    require(region, p.getFirst("ListenerArn"), ElbResourceType.LISTENER, 2, "listener");
            default -> { }
        }
    }

    private static void loadBalancers(MultivaluedMap<String, String> p, String region) {
        List<String> arns = values(p, "LoadBalancerArns");
        List<String> names = values(p, "Names");
        if (!arns.isEmpty() && !names.isEmpty()) {
            throw invalid("Load balancer names and load balancer ARNs cannot be specified at the same time");
        }
        int specified = arns.size() + names.size();
        if (specified > MAX_DESCRIBED) {
            throw invalid("Up to " + MAX_DESCRIBED + " load balancers can be described at a time, but " + specified
                    + " were specified");
        }
        if (specified > 0 && (isGiven(p, "PageSize") || isGiven(p, "Marker"))) {
            throw invalid("Pagination is not supported when specifying load balancers");
        }
        arns.forEach(arn -> requireLoadBalancer(region, arn));
        for (String name : names) {
            if (name.length() > MAX_NAME_LENGTH) {
                throw invalid("The load balancer name '" + name + "' cannot be longer than '" + MAX_NAME_LENGTH
                        + "' characters");
            }
        }
    }

    private static void targetGroups(MultivaluedMap<String, String> p, String region) {
        List<String> arns = values(p, "TargetGroupArns");
        List<String> names = values(p, "Names");
        boolean ofLoadBalancer = isGiven(p, "LoadBalancerArn");
        if (!arns.isEmpty() && !names.isEmpty() || ofLoadBalancer && !(arns.isEmpty() && names.isEmpty())) {
            throw invalid("Target group names, target group ARNs, and a load balancer ARN cannot be specified at the "
                    + "same time");
        }
        if (arns.size() + names.size() > MAX_DESCRIBED) {
            throw invalid("You cannot describe more than '" + MAX_DESCRIBED + "' target groups at a time");
        }
        if (ofLoadBalancer) {
            requireLoadBalancer(region, p.getFirst("LoadBalancerArn"));
        }
        arns.forEach(arn -> requireTargetGroup(region, arn));
    }

    private static void requireEither(MultivaluedMap<String, String> p, String list, String single, String message) {
        if (values(p, list).isEmpty() && !isGiven(p, single)) {
            throw invalid(message);
        }
    }

    private static void requireLoadBalancer(String region, String arn) {
        require(region, arn, ElbResourceType.LOAD_BALANCER, 2, "load balancer");
    }

    private static void requireTargetGroup(String region, String arn) {
        require(region, arn, ElbResourceType.TARGET_GROUP, 1, "target group");
    }

    /** @param namePart where the name stands among the parts of the ARN's resource */
    private static void require(String region, String arn, ElbResourceType type, int namePart, String called) {
        if (isOfRegion(region, arn)) {
            String resource = AwsArnUtils.parse(arn).resource();
            String[] parts = resource.split("/");
            if (resource.startsWith(type.prefix())
                    && (parts.length <= namePart || parts[namePart].length() <= MAX_NAME_LENGTH)) {
                return;
            }
        }
        throw invalid("'" + arn + "' is not a valid " + called + " ARN");
    }

    private static void requireArn(String region, String arn) {
        if (!isOfRegion(region, arn)) {
            throw invalid("'" + arn + "' must be in ARN format");
        }
    }

    private static boolean isOfRegion(String region, String arn) {
        return AwsArnUtils.isArnFor(arn, "elasticloadbalancing") && region.equals(AwsArnUtils.parse(arn).region());
    }

    private static List<String> values(MultivaluedMap<String, String> p, String list) {
        return AwsQueryLists.sentValues(p, list, null);
    }

    private static boolean isGiven(MultivaluedMap<String, String> p, String parameter) {
        String value = p.getFirst(parameter);
        return value != null && !value.isEmpty();
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationError", message, 400);
    }
}
