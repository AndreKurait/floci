package io.floci.aws.testing;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * JUnit resolves {@link EksRealWorkerProfile} while it discovers the tests, before a class's own conditions can skip
 * it, so a runner without the private worker harness, such as the hosted nightly selection, must get no overrides
 * instead of a failed Surefire fork that takes every other test in the group with it. A runner that does use the
 * harness must still fail on a missing property, not skip.
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class EksRealWorkerProfileGateTest {

    private static final Path TESTS = Path.of("src/test/java");
    private static final Pattern USES_THE_PROFILE = Pattern.compile(
            "@TestProfile\\(\\s*EksRealWorkerProfile\\.class\\s*\\)");
    private static final Pattern SKIPPED_WITHOUT_THE_NAMESPACE = Pattern.compile(
            "@EnabledIfSystemProperty\\(\\s*named\\s*=\\s*\"" + Pattern.quote(EksRealWorkerProfile.NAMESPACE_PROPERTY)
                    + "\"\\s*,\\s*matches\\s*=\\s*\"\\.\\+\"\\s*\\)");

    private final Map<String, String> inherited = new HashMap<>();

    @BeforeEach
    void runnerWithoutTheHarness() {
        for (String name : harnessProperties()) {
            inherited.put(name, System.getProperty(name));
            System.clearProperty(name);
        }
    }

    @AfterEach
    void restoreTheRunnersProperties() {
        harnessProperties().forEach(System::clearProperty);
        inherited.forEach(System::setProperty);
    }

    @Test
    void aRunnerWithoutTheHarnessGetsNoOverridesInsteadOfAFailedDiscovery() {
        assertEquals(Map.of(), new EksRealWorkerProfile().getConfigOverrides());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            EksRealWorkerProfile.BIND_ADDRESS_PROPERTY, EksRealWorkerProfile.HTTP_PORT_PROPERTY,
            EksRealWorkerProfile.HTTP_HOST_PROPERTY, EksRealWorkerProfile.CATALOG_PROPERTY,
            EksRealWorkerProfile.NETWORK_PROPERTY, EksRealWorkerProfile.NAMESPACE_PROPERTY,
            EksRealWorkerProfile.CONTROL_PLANE_IMAGE_PROPERTY, EksRealWorkerProfile.BOUNDED_PROPERTY,
            EksRealWorkerProfile.GUEST_VM_KVM_PROPERTY, EksRealWorkerProfile.GUEST_VM_KVM_GROUP_PROPERTY,
            EksRealWorkerProfile.PROPERTY_PREFIX + "guest-vm-image",
            EksRealWorkerProfile.PROPERTY_PREFIX + "workload-image"})
    void aHalfConfiguredHarnessFailsInsteadOfSkipping(String name) {
        System.setProperty(name, "set");

        assertThrows(IllegalArgumentException.class, () -> new EksRealWorkerProfile().getConfigOverrides());
    }

    @Test
    void aBlankHarnessPropertyStillCountsAsTheHarness() {
        System.setProperty(EksRealWorkerProfile.NAMESPACE_PROPERTY, "");

        assertThrows(IllegalArgumentException.class, () -> new EksRealWorkerProfile().getConfigOverrides());
    }

    @Test
    void aHarnessThatOmitsAPropertyNamesIt() {
        System.setProperty(EksRealWorkerProfile.NAMESPACE_PROPERTY, "recovery-eks-worker-check");

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> new EksRealWorkerProfile().getConfigOverrides());
        assertTrue(refused.getMessage().contains(EksRealWorkerProfile.BIND_ADDRESS_PROPERTY), refused.getMessage());
    }

    /**
     * The profile returns nothing without the harness only because every class on it is skipped by the same
     * namespace property, so a class added without that condition would run against a default application.
     */
    @Test
    void everyClassOnTheProfileIsSkippedUntilTheHarnessSetsItsNamespace() throws IOException {
        Set<String> users = new TreeSet<>();
        List<String> unconditioned = new ArrayList<>();
        try (Stream<Path> files = Files.walk(TESTS)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                String source = Files.readString(file);
                if (USES_THE_PROFILE.matcher(source).find()) {
                    users.add(file.getFileName().toString());
                    if (!SKIPPED_WITHOUT_THE_NAMESPACE.matcher(source).find()) {
                        unconditioned.add(TESTS.relativize(file).toString());
                    }
                }
            }
        }

        assertFalse(users.isEmpty(), "no class names the profile, so this guard checks nothing");
        assertTrue(unconditioned.isEmpty(), "Classes on EksRealWorkerProfile without an @EnabledIfSystemProperty on "
                + EksRealWorkerProfile.NAMESPACE_PROPERTY + ": " + unconditioned);
    }

    private static Set<String> harnessProperties() {
        return System.getProperties().stringPropertyNames().stream()
                .filter(name -> name.startsWith(EksRealWorkerProfile.PROPERTY_PREFIX))
                .collect(Collectors.toCollection(TreeSet::new));
    }
}
