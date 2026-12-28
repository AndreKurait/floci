package io.floci.aws.services.elasticbeanstalk;

import io.floci.aws.services.elasticbeanstalk.model.BeanstalkApplicationVersion;
import io.floci.aws.services.elasticbeanstalk.model.BeanstalkEnvironment;
import io.floci.aws.services.elasticbeanstalk.model.ResourceLifecycle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

class VersionLifecyclePolicyTest {

    private static final Instant NOW = Instant.parse("2026-12-01T00:00:00Z");
    private static final String ROLE = "arn:aws:iam::000000000000:role/eb";

    @Test
    void theOldestVersionsOverTheCountGo() {
        assertEquals(Map.of("v30", true, "v20", true), expired(
                new ResourceLifecycle(ROLE, new ResourceLifecycle.Rule(true, 1, true), null), List.of(), 10, 30, 20));
    }

    @Test
    void versionsOlderThanTheAgeGo() {
        assertEquals(Map.of("v30", false), expired(
                new ResourceLifecycle(ROLE, null, new ResourceLifecycle.Rule(true, 20, false)), List.of(), 10, 20, 30));
    }

    @Test
    void aDisabledRuleOrOneWithoutALimitDeletesNothing() {
        assertEquals(Map.of(), expired(new ResourceLifecycle(ROLE, new ResourceLifecycle.Rule(false, 1, true),
                new ResourceLifecycle.Rule(true, null, true)), List.of(), 10, 20, 30));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void aLimitBelowOneThatWasStoredUncheckedDeletesNothing(int limit) {
        ResourceLifecycle.Rule rule = new ResourceLifecycle.Rule(true, limit, true);
        assertEquals(Map.of(), expired(new ResourceLifecycle(ROLE, rule, null), List.of(), 10, 20, 30));
        assertEquals(Map.of(), expired(new ResourceLifecycle(ROLE, null, rule), List.of(), 10, 20, 30));
    }

    @Test
    void aVersionInUseOrUsedInTheLastTenWeeksStays() {
        ResourceLifecycle one = new ResourceLifecycle(ROLE, new ResourceLifecycle.Rule(true, 1, false), null);
        assertEquals(Map.of("v40", false), expired(one, List.of(environment("v30", "Ready", 200),
                environment("v20", "Terminated", 69), environment("v40", "Terminated", 71)), 10, 20, 30, 40));
    }

    @Test
    void aVersionWhoseTerminatedEnvironmentGaveItsNameToAnotherStaysAsLong() {
        ResourceLifecycle one = new ResourceLifecycle(ROLE, new ResourceLifecycle.Rule(true, 1, false), null);
        List<BeanstalkApplicationVersion> versions = List.of(version(10), version(20), version(30));
        versions.get(1).setDeployedUntil(NOW.minus(Duration.ofDays(69)));
        versions.get(2).setDeployedUntil(NOW.minus(Duration.ofDays(71)));
        assertEquals(List.of(versions.get(2)),
                List.copyOf(VersionLifecyclePolicy.expired(one, versions, List.of(), NOW).keySet()));
    }

    @Test
    void atMostAHundredGoAtOnce() {
        ResourceLifecycle one = new ResourceLifecycle(ROLE, new ResourceLifecycle.Rule(true, 1, false), null);
        assertEquals(100, expired(one, List.of(), IntStream.rangeClosed(1, 150).toArray()).size());
    }

    /** The labels deleted of versions made {@code ages} days ago, each {@code v} and its age. */
    private static Map<String, Boolean> expired(ResourceLifecycle lifecycle, List<BeanstalkEnvironment> environments,
                                                int... ages) {
        List<BeanstalkApplicationVersion> versions = IntStream.of(ages)
                .mapToObj(VersionLifecyclePolicyTest::version).toList();
        Map<String, Boolean> labels = new LinkedHashMap<>();
        VersionLifecyclePolicy.expired(lifecycle, versions, environments, NOW)
                .forEach((version, withSource) -> labels.put(version.getVersionLabel(), withSource));
        return labels;
    }

    private static BeanstalkApplicationVersion version(int age) {
        BeanstalkApplicationVersion version = new BeanstalkApplicationVersion();
        version.setVersionLabel("v" + age);
        version.setDateCreated(NOW.minus(Duration.ofDays(age)));
        return version;
    }

    private static BeanstalkEnvironment environment(String versionLabel, String status, int updatedDaysAgo) {
        BeanstalkEnvironment environment = new BeanstalkEnvironment();
        environment.setVersionLabel(versionLabel);
        environment.setStatus(status);
        environment.setDateUpdated(NOW.minus(Duration.ofDays(updatedDaysAgo)));
        return environment;
    }
}
