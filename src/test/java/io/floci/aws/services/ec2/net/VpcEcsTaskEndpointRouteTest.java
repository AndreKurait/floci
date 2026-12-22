package io.floci.aws.services.ec2.net;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

class VpcEcsTaskEndpointRouteTest {

    // Catches: an awsvpc ECS task in a VPC-routed namespace timing out on its task-role credentials
    // (http://169.254.170.2/v2/credentials/...), because the route chain's final drop caught the endpoint
    // the security-group ruleset admits (PacMan's sandbox task never sent its Step Functions token).
    @Test
    void theEcsTaskEndpointPassesTheRouteChainBeforeItsFinalDrop() {
        String rules = VpcRoutingCommands.endpointWithFrontends("10.0.16.12", "eth1", List.of(), List.of(),
                List.of(), List.of(), List.of(), false, null, List.of(), List.of(), null, List.of(), null, List.of());

        String accept = "add rule inet floci_vpc_routes egress ip daddr 169.254.170.2 tcp dport 80 counter accept";
        assertTrue(rules.contains(accept));
        assertTrue(rules.indexOf(accept) < rules.indexOf("add rule inet floci_vpc_routes egress counter drop"));
    }

    // Catches: the same timeout on an internal Docker network, where the namespace's output hook rewrites the endpoint
    // to the credentials proxy's address inside the subnet and the final drop then caught the rewritten connection.
    @Test
    void theRewrittenEcsTaskEndpointPassesTheRouteChainBeforeItsFinalDrop() {
        String rules = VpcRoutingCommands.endpointWithFrontends("10.0.16.12", "eth1", List.of(), List.of(),
                List.of(), List.of(), List.of(), false, null, List.of(), List.of(), null, List.of(), null, List.of());

        String accept = "add rule inet floci_vpc_routes egress meta l4proto tcp ct direction original ct status dnat"
                + " ct original ip daddr 169.254.170.2 ct original proto-dst 80 counter accept";
        assertTrue(rules.contains(accept));
        assertTrue(rules.indexOf(accept) < rules.indexOf("add rule inet floci_vpc_routes egress counter drop"));
    }
}
