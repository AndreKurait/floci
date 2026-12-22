package io.floci.aws.core.common.dns;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.VpcEndpoint;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The names an isolated workload VPC depends on: a PRIVATE_ISOLATED subnet with an S3 Gateway endpoint, and
 * Interface endpoints with private DNS for ECS, ECR, Step Functions, CloudWatch Logs, SSM Messages and Inspector
 * Scan. Its Lambdas and its ECS tasks reach those services only through the endpoints, so each name must match the
 * endpoint that serves it, and a service without an endpoint must keep the routed public address an isolated subnet
 * cannot reach.
 */
class EmbeddedDnsServerIsolatedVpcEndpointsTest {

    private static final String REGION = "eu-west-1";
    private static final List<String> INTERFACE_SERVICES = List.of(
            "ecs", "ecr.api", "ecr.dkr", "states", "logs", "ssmmessages", "inspector-scan");

    @Test
    void presignedBucketHostUsesTheS3GatewayEndpoint() {
        assertEquals("s3", EmbeddedDnsServer.gatewayEndpointService(
                "example-bucket-eu-west-1.s3.eu-west-1.amazonaws.com", REGION));
        assertEquals("s3", EmbeddedDnsServer.gatewayEndpointService(
                "example-bucket-eu-west-1.s3.eu-west-1.amazonaws.com.", REGION));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "ecs.eu-west-1.amazonaws.com",
            "api.ecr.eu-west-1.amazonaws.com",
            "123456789012.dkr.ecr.eu-west-1.amazonaws.com",
            "states.eu-west-1.amazonaws.com",
            "logs.eu-west-1.amazonaws.com",
            "ssmmessages.eu-west-1.amazonaws.com",
            "inspector-scan.eu-west-1.amazonaws.com"})
    void serviceNameMatchesItsInterfaceEndpointPrivateName(String name) {
        assertTrue(EmbeddedDnsServer.isInterfaceEndpointName(name, privateNames()), name);
        assertNull(EmbeddedDnsServer.gatewayEndpointService(name, REGION), name);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "sts.eu-west-1.amazonaws.com",
            "sqs.eu-west-1.amazonaws.com",
            "monitoring.eu-west-1.amazonaws.com",
            "ecs.us-east-1.amazonaws.com"})
    void serviceWithoutAnEndpointMatchesNone(String name) {
        assertFalse(EmbeddedDnsServer.isInterfaceEndpointName(name, privateNames()), name);
        assertNull(EmbeddedDnsServer.gatewayEndpointService(name, REGION), name);
    }

    /** The private DNS names the VPC's Interface endpoints report, as CreateVpcEndpoint stores them. */
    private static Set<String> privateNames() {
        return INTERFACE_SERVICES.stream().map(service -> {
            VpcEndpoint endpoint = new VpcEndpoint();
            endpoint.setVpcEndpointType("Interface");
            endpoint.setRegion(REGION);
            endpoint.setServiceName("com.amazonaws." + REGION + "." + service);
            endpoint.setPrivateDnsEnabled(true);
            return Ec2Service.endpointPrivateDnsName(endpoint);
        }).collect(Collectors.toSet());
    }
}
