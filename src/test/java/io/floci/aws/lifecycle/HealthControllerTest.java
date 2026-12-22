package io.floci.aws.lifecycle;

import io.floci.aws.config.FidelityConfigSource;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.eclipse.microprofile.config.spi.ConfigSource;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class HealthControllerTest {

    @Test
    void fidelityNamesTheProfileAndTheKeysTheUserSetButNoValues() {
        SmallRyeConfig config = configWith(awsProfile(),
                new PropertiesConfigSource(Map.of("floci.services.s3.global-bucket-namespace", "false"),
                        "application.yml", 255),
                new PropertiesConfigSource(Map.of("floci.services.iam.enforcement-enabled", "false"),
                        "config/application.yml", 265),
                new PropertiesConfigSource(Map.of("floci.tls.enabled", "false"), "env", 300));

        // In the order the profile lists its keys; a key only the bundled yml or the profile sets is not listed.
        assertEquals(Map.of("profile", "aws",
                        "overrides", List.of("floci.tls.enabled", "floci.services.iam.enforcement-enabled")),
                HealthController.fidelity("aws", config));
    }

    @Test
    void fidelityOfTheDefaultProfileListsWhatTheUserSet() {
        SmallRyeConfig untouched = configWith(
                new PropertiesConfigSource(Map.of("floci.tls.enabled", "false"), "application.yml", 255),
                new PropertiesConfigSource(Map.of("floci.dns.spoof-aws-endpoints", "false"), "host-defaults",
                        FidelityConfigSource.ORDINAL));
        assertEquals(Map.of("profile", "default", "overrides", List.of()),
                HealthController.fidelity("default", untouched));

        SmallRyeConfig set = configWith(
                new PropertiesConfigSource(Map.of("floci.tls.enabled", "true"), "system", 400));
        assertEquals(Map.of("profile", "default", "overrides", List.of("floci.tls.enabled")),
                HealthController.fidelity("default", set));
    }

    @Test
    void theHealthBodyCarriesOnlyTheProfileAndTheOverriddenKeys() {
        Map<?, ?> fidelity = (Map<?, ?>) HealthController.body(Map.of(), "test").get("fidelity");
        assertEquals(Set.of("profile", "overrides"), fidelity.keySet());
    }

    /** What {@link FidelityConfigSource} serves under the {@code aws} profile, at its ordinal. */
    private static ConfigSource awsProfile() {
        return new PropertiesConfigSource(FidelityConfigSource.AWS, "floci-fidelity", FidelityConfigSource.ORDINAL);
    }

    private static SmallRyeConfig configWith(ConfigSource... sources) {
        return new SmallRyeConfigBuilder().withSources(sources).build();
    }
}
