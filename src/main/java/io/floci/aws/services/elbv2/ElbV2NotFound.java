package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.AwsException;

import java.util.List;

/**
 * The refusals of a resource that is not there, in AWS's words. An operation on one resource names its ARN; one that
 * takes a list of resources does not say which of them is missing.
 */
final class ElbV2NotFound {

    private static final String LOAD_BALANCER = "LoadBalancerNotFound";
    private static final String LISTENER = "ListenerNotFound";
    private static final String TARGET_GROUP = "TargetGroupNotFound";
    private static final String RULE = "RuleNotFound";

    private ElbV2NotFound() {
    }

    static AwsException loadBalancer(String arn) {
        return refusal(LOAD_BALANCER, "Load balancer '" + arn + "' not found");
    }

    static AwsException loadBalancers() {
        return refusal(LOAD_BALANCER, "One or more load balancers not found");
    }

    /** @param names those of the names asked for that no load balancer has */
    static AwsException loadBalancersNamed(List<String> names) {
        return refusal(LOAD_BALANCER, "Load balancers '" + names + "' not found");
    }

    static AwsException listener(String arn) {
        return refusal(LISTENER, "Listener '" + arn + "' not found");
    }

    static AwsException listeners() {
        return refusal(LISTENER, "One or more listeners not found");
    }

    static AwsException targetGroup(String arn) {
        return refusal(TARGET_GROUP, "Target groups '" + arn + "' not found");
    }

    static AwsException targetGroups() {
        return refusal(TARGET_GROUP, "One or more target groups not found");
    }

    static AwsException rule(String arn) {
        return refusal(RULE, "Rule '" + arn + "' not found");
    }

    static AwsException rules() {
        return refusal(RULE, "One or more rules not found");
    }

    private static AwsException refusal(String code, String message) {
        return new AwsException(code, message, 400);
    }
}
