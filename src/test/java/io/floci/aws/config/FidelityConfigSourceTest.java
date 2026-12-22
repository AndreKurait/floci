package io.floci.aws.config;

import io.floci.aws.testing.ParallelLocks;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import io.smallrye.config.source.yaml.YamlConfigSource;
import org.eclipse.microprofile.config.spi.ConfigSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ResourceLock(ParallelLocks.TLS_CONFIG)
class FidelityConfigSourceTest {

    @Test
    void theDefaultProfileSetsNothing() {
        assertTrue(new FidelityConfigSource(null, null).getProperties().isEmpty());
        assertTrue(new FidelityConfigSource("default", null).getProperties().isEmpty());
        assertTrue(new FidelityConfigSource(" ", "").getProperties().isEmpty());
    }

    @Test
    void theAwsProfileComesFromThePropertyOrTheEnvironmentAndThePropertyWins() {
        assertEquals(FidelityConfigSource.AWS, new FidelityConfigSource("aws", null).getProperties());
        assertEquals(FidelityConfigSource.AWS, new FidelityConfigSource(null, "AWS").getProperties());
        assertTrue(new FidelityConfigSource("default", "aws").getProperties().isEmpty());
        assertEquals("aws", FidelityConfigSource.profile(null, " aws "));
    }

    @Test
    void anUnknownProfileFailsStartupNamingTheValue() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> new FidelityConfigSource("strict", null));
        assertTrue(failure.getMessage().contains("strict"), failure.getMessage());
    }

    @Test
    void everyKeyTheAwsProfileSetsIsDeclaredAndResolvesUnderTheBundledDefaults() throws Exception {
        SmallRyeConfig config = configWith(new FidelityConfigSource("aws", null));
        for (Map.Entry<String, String> setting : FidelityConfigSource.AWS.entrySet()) {
            assertEquals(setting.getValue(), config.getConfigValue(setting.getKey()).getValue(), setting.getKey());
        }
        // The bundled yml is the baseline: each of those keys is there, and the profile changes it or restates it.
        SmallRyeConfig baseline = configWith(new FidelityConfigSource(null, null));
        for (String key : FidelityConfigSource.AWS.keySet()) {
            assertTrue(baseline.getConfigValue(key).getValue() != null,
                    key + " is not a key the bundled application.yml declares");
        }
        assertEquals("false", baseline.getConfigValue("floci.services.s3.global-bucket-namespace").getValue());
        assertEquals("true", config.getConfigValue("floci.services.s3.global-bucket-namespace").getValue());
    }

    @Test
    void aKeyTheUserSetsExplicitlyStillWins() throws Exception {
        SmallRyeConfig fromYaml = configWith(new FidelityConfigSource("aws", null),
                new PropertiesConfigSource(Map.of("floci.tls.enabled", "false"), "config/application.yml", 265));
        assertEquals("false", fromYaml.getConfigValue("floci.tls.enabled").getValue());
        SmallRyeConfig fromEnvironment = configWith(new FidelityConfigSource("aws", null),
                new PropertiesConfigSource(Map.of("floci.services.iam.enforcement-enabled", "false"), "env", 300));
        assertEquals("false", fromEnvironment.getConfigValue("floci.services.iam.enforcement-enabled").getValue());
        assertEquals("true", fromEnvironment.getConfigValue("floci.tls.enabled").getValue());
    }

    @Test
    void theOrdinalOverridesOnlyTheBundledYaml() {
        int ordinal = new FidelityConfigSource(null, null).getOrdinal();
        assertTrue(ordinal > 255 && ordinal < 265, "ordinal " + ordinal);
        assertNull(new FidelityConfigSource(null, null).getValue("floci.tls.enabled"));
        assertFalse(FidelityConfigSource.AWS.isEmpty());
    }

    @Test
    void theTlsCertificateSeesTheProfileWhichItCannotReadFromApplicationYaml() {
        String previous = System.getProperty(FidelityConfigSource.PROPERTY);
        try {
            System.setProperty(FidelityConfigSource.PROPERTY, "aws");
            assertTrue(TlsConfigSource.spoofAwsEndpointsVisibleToTls());
            assertTrue(TlsConfigSource.tlsEnabledVisibleToTls());
            System.setProperty("floci.dns.spoof-aws-endpoints", "false");
            assertFalse(TlsConfigSource.spoofAwsEndpointsVisibleToTls(), "an explicit value still wins");
        } finally {
            System.clearProperty("floci.dns.spoof-aws-endpoints");
            if (previous == null) {
                System.clearProperty(FidelityConfigSource.PROPERTY);
            } else {
                System.setProperty(FidelityConfigSource.PROPERTY, previous);
            }
        }
    }

    private static SmallRyeConfig configWith(ConfigSource... overrides) throws Exception {
        SmallRyeConfigBuilder builder = new SmallRyeConfigBuilder().addDefaultInterceptors();
        builder.withSources(new YamlConfigSource(Path.of("src/main/resources/application.yml").toUri().toURL(), 255));
        return builder.withSources(overrides).build();
    }
}
