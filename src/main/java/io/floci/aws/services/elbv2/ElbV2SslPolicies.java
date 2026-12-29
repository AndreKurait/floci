package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The security policies of AWS, in the order {@code DescribeSSLPolicies} gives them. */
final class ElbV2SslPolicies {

    /** The types of load balancer that every policy supports. */
    static final List<String> LOAD_BALANCER_TYPES = List.of("application", "network");
    private static final Map<String, SslPolicy> POLICIES = VendoredResources.read("aws/elbv2-ssl-policies.json",
            "Elastic Load Balancing v2 SSL policies", input -> read(JsonMapper.shared().readTree(input)));

    /**
     * @param place its place in the list, for a marker
     * @param ciphers by priority, the first is 1
     */
    record SslPolicy(String place, String name, List<String> protocols, List<String> ciphers) {}

    private ElbV2SslPolicies() {
    }

    /** The policies of these names, or all of them, that a load balancer of the type can have. */
    static List<SslPolicy> find(List<String> names, String loadBalancerType) {
        List<SslPolicy> supported = loadBalancerType == null || LOAD_BALANCER_TYPES.contains(loadBalancerType)
                ? List.copyOf(POLICIES.values()) : List.of();
        if (names.isEmpty()) {
            return supported;
        }
        List<SslPolicy> found = supported.stream().filter(policy -> names.contains(policy.name())).toList();
        if (found.size() < names.stream().distinct().count()) {
            throw new AwsException("SSLPolicyNotFound", "One or more SSL policies not found", 400);
        }
        return found;
    }

    static void requirePresent(String name) {
        if (!POLICIES.containsKey(name)) {
            throw new AwsException("SSLPolicyNotFound", "SSL policy '" + name + "' not found", 400);
        }
    }

    private static Map<String, SslPolicy> read(JsonNode document) {
        Map<String, SslPolicy> policies = new LinkedHashMap<>();
        for (JsonNode policy : document.path("policies")) {
            String name = policy.path("name").asString();
            policies.put(name, new SslPolicy("%03d".formatted(policies.size()), name,
                    strings(policy.path("protocols")), strings(policy.path("ciphers"))));
        }
        return policies;
    }

    private static List<String> strings(JsonNode values) {
        List<String> strings = new ArrayList<>();
        values.forEach(value -> strings.add(value.asString()));
        return List.copyOf(strings);
    }
}
