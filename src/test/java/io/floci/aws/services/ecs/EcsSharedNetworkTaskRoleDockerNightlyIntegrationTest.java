package io.floci.aws.services.ecs;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.util.HashMap;
import java.util.Map;

/**
 * {@link EcsSecurityGroupTaskRoleDockerNightlyIntegrationTest} in the shared task network without enforcement of
 * security groups. The helper that holds the task's namespace has no privileges there, so it can set no route. The task
 * starts all the same and reads its role credentials from 169.254.170.2.
 */
@QuarkusTest
@TestProfile(EcsSharedNetworkTaskRoleDockerNightlyIntegrationTest.SharedProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class EcsSharedNetworkTaskRoleDockerNightlyIntegrationTest extends EcsSecurityGroupTaskRoleDockerNightlyIntegrationTest {

    /** The parent's configuration with one namespace for a task's containers, and no firewall in it. */
    public static class SharedProfile extends ProtectedTaskRoleProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.put("floci.docker.resource-namespace", "ecs-shared-task-role-it");
            overrides.put("floci.network.security-group-enforcement.enabled", "false");
            overrides.put("floci.services.ecs.shared-task-network", "true");
            return overrides;
        }
    }

    @Override
    boolean enforced() {
        return false;
    }

    /** Floci listens on the host's loopback address alone here, and only a firewall brings its own way to it. */
    @Override
    boolean guestReachesApi() {
        return false;
    }
}
