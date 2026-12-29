package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.RequestConditionSpelling;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.List;
import java.util.function.Function;

/**
 * The protocol and the security policy {@link ElbV2Service#createListener} makes a listener with where its request
 * names none, as which {@code elasticloadbalancing:ListenerProtocol} and {@code elasticloadbalancing:SecurityPolicy}
 * hold them.
 */
@ApplicationScoped
public class ElbV2OmittedMembers implements RequestConditionSpelling {

    private static final String CREATE_LISTENER = "elasticloadbalancing:CreateListener";

    @Override
    public String namespace() {
        return "elasticloadbalancing";
    }

    @Override
    public String spell(String shape, String value) {
        return value;
    }

    @Override
    public List<String> omitted(String action, String member, Function<String, List<String>> values) {
        if (!CREATE_LISTENER.equals(action) || !values.apply(member).isEmpty()) {
            return List.of();
        }
        return switch (member) {
            case "Protocol" -> protocol(values);
            case "SslPolicy" -> {
                List<String> given = values.apply("Protocol");
                yield (given.isEmpty() ? protocol(values) : given).stream().anyMatch(ElbV2Service::servesCertificates)
                        ? List.of(ElbV2Service.DEFAULT_SSL_POLICY) : List.of();
            }
            default -> List.of();
        };
    }

    /** None for a Gateway Load Balancer's listener: "You can't specify a protocol for a Gateway Load Balancer". */
    private static List<String> protocol(Function<String, List<String>> values) {
        return values.apply("LoadBalancerArn").stream()
                .anyMatch(arn -> arn.contains(":" + ElbResourceType.GATEWAY_LOAD_BALANCER.prefix()))
                ? List.of() : List.of(ElbV2Service.DEFAULT_PROTOCOL);
    }
}
