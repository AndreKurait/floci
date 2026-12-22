package io.floci.aws.services.ecs;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.util.HashMap;
import java.util.Map;

/**
 * {@link EcsSecurityGroupTaskRoleDockerNightlyIntegrationTest} on a Docker network created
 * {@code --internal}. Docker drops, on such a network's bridge, every packet whose source or
 * destination is outside the network's subnet, and with bridge netfilter on that includes the
 * link-local hop from a task to 169.254.170.2: the task's connection never left SYN-SENT and it
 * got no credentials. The task still reads its role credentials from 169.254.170.2, calls STS with
 * them, and has its security group drop the port it does not allow.
 */
// Selected on its own for a nightly run on this commit.
@QuarkusTest
@TestProfile(EcsInternalNetworkTaskRoleDockerNightlyIntegrationTest.InternalProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class EcsInternalNetworkTaskRoleDockerNightlyIntegrationTest extends EcsSecurityGroupTaskRoleDockerNightlyIntegrationTest {

    private static final String SUBNET = "172.29.213.0/24";
    private static final String GATEWAY = "172.29.213.1";

    /** The parent's configuration under a resource namespace of its own. */
    public static class InternalProfile extends ProtectedTaskRoleProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.put("floci.docker.resource-namespace", "ecs-internal-task-role-it");
            // Floci runs on the host here, so the one address an internal network's proxy can dial is the
            // network's own gateway, which the host holds. A fleet's Floci is a container on the network instead.
            overrides.put("floci.docker.host-override", GATEWAY);
            overrides.put("floci.services.ecs.task-role-credentials.host", "0.0.0.0");
            overrides.put("floci.security.allow-unsafe-network-exposure", "true");
            return overrides;
        }
    }

    @Override
    boolean guestReachesApi() {
        return false;
    }

    @Override
    String networkSubnet() {
        return SUBNET;
    }

    @Override
    boolean internalNetwork() {
        return true;
    }
}
