package io.floci.aws.services.appconfig;

import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HashMap;
import java.util.Map;

@QuarkusTest
@TestProfile(AppConfigTagOnCreateUnknownRegionIntegrationTest.ChinaProfile.class)
class AppConfigTagOnCreateUnknownRegionIntegrationTest {
    public static class ChinaProfile extends SignedIamEnforcementProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.put("floci.default-region", "cn-north-1");
            overrides.put("floci.partitions.allow-unknown-regions", "true");
            return overrides;
        }
    }

    public static class GovProfile extends ChinaProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.put("floci.default-region", "us-gov-west-1");
            return overrides;
        }
    }

    @RegisterExtension
    final TestAccount account = new TestAccount();

    @ParameterizedTest
    @CsvSource({"CreateApplication,application", "CreateDeploymentStrategy,deploymentstrategy"})
    void unknownRegionUsesTheConfiguredPartitionForTheExactTagScope(String operation, String type) {
        AppConfigTagOnCreateIntegrationTest.grantUsesOnlyTheCreatedTypeInTheRequestScope(
                account, operation, type, "polygondwanaland-west-1", partition());
    }

    String partition() {
        return "aws-cn";
    }
}
