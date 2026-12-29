package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.AwsException;

import java.util.regex.Pattern;

/** The settings that CreateTargetGroup and ModifyTargetGroup take together. */
final class ElbV2TargetGroupRules {

    private static final Pattern HEALTH_CHECK_PATH = Pattern.compile("/[!-~]*");

    private ElbV2TargetGroupRules() {
    }

    /** Refuses a port, protocol or VPC for a Lambda function, and a group of other targets without a port or a VPC. */
    static void requireNetwork(String targetType, String protocol, Integer port, String vpcId) {
        if ("lambda".equals(targetType)) {
            requireAbsentForLambda("Port", port);
            requireAbsentForLambda("Protocol", protocol);
            requireAbsentForLambda("VPC ID", vpcId);
        } else if (port == null) {
            throw invalid("A port must be specified");
        } else if (vpcId == null || vpcId.isEmpty()) {
            throw invalid("A VPC ID must be specified");
        }
    }

    private static void requireAbsentForLambda(String setting, Object value) {
        if (value != null) {
            throw invalid(setting + " cannot be specified for target groups with target type 'lambda'");
        }
    }

    /** Refuses a protocol version outside HTTP and HTTPS, and an Application Load Balancer as target outside TCP. */
    static void requireProtocol(String protocol, String protocolVersion, String targetType) {
        if (protocolVersion != null && !ElbV2Service.isHttpProtocol(protocol)) {
            throw unsupported("You cannot specify the protocol version for a target group with the '" + protocol
                    + "' protocol");
        }
        if ("alb".equals(targetType) && !"TCP".equals(protocol)) {
            throw unsupported("Target type 'alb' is not supported for target groups with " + protocol + " protocol");
        }
    }

    static void requireHealthCheckPath(String path) {
        if (path != null && !HEALTH_CHECK_PATH.matcher(path).matches()) {
            throw invalid("Health check path '" + path + "' must begin with a '/' character and can only contain "
                    + "printable ASCII characters, without spaces");
        }
    }

    static void requireTimeoutWithinInterval(Integer interval, Integer timeout) {
        if (interval != null && timeout != null && interval < timeout) {
            throw invalid("Health check interval must be greater than the timeout.");
        }
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationError", message, 400);
    }

    private static AwsException unsupported(String message) {
        return new AwsException("InvalidConfigurationRequest", message, 400);
    }
}
