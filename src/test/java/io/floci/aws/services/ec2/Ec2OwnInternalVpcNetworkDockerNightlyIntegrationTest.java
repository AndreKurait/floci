package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * {@link Ec2OwnVpcNetworkDockerNightlyIntegrationTest} on internal VPC networks. With Floci in a container, which joins
 * the network, the instance is on its VPC network alone, reaches Floci there, its only way out, and has no SSH host
 * port, as Docker publishes none from an internal network. With Floci running natively, as in CI, which is not on the
 * network, the instance is on it and the EC2 control network alone, reaches Floci at the control network's gateway,
 * and has no SSH host port either. {@link Ec2ControlNetworkDockerNightlyIntegrationTest} checks what it cannot reach.
 */
@QuarkusTest
@TestProfile(Ec2OwnInternalVpcNetworkDockerNightlyIntegrationTest.InternalProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
class Ec2OwnInternalVpcNetworkDockerNightlyIntegrationTest extends Ec2OwnVpcNetworkDockerNightlyIntegrationTest {

    /** Internal Docker-backed VPC networks under a namespace of their own, with Floci's DNS listener for containers. */
    public static final class InternalProfile extends Profile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.put("floci.services.ec2.vpc-networks.internal", "true");
            overrides.put("floci.dns.bridge-listener-enabled", "true");
            overrides.put("floci.docker.resource-namespace", "ec2-own-internal-vpc-network-it");
            return overrides;
        }
    }

    @Override
    boolean internalNetworks() {
        return true;
    }
}
