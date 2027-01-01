package io.floci.aws.services.iam;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

import java.util.HashMap;
import java.util.Map;

/** The same with IAM enforcement, where each start asks Floci's registry for the image with the permissions of the function's role. */
@QuarkusTest
@TestProfile(LambdaImageIdentityEnforcedDockerIntegrationTest.Enforced.class)
class LambdaImageIdentityEnforcedDockerIntegrationTest extends LambdaImageIdentityDockerIntegrationTest {

    public static class Enforced extends LambdaImageIdentityDockerIntegrationTest.Enabled {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.put("floci.services.iam.enforcement-enabled", "true");
            return overrides;
        }
    }
}
