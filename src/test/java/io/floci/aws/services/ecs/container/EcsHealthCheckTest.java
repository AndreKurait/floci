package io.floci.aws.services.ecs.container;

import io.floci.aws.services.ecs.model.HealthCheck;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

// Docker's HealthCheck is qualified throughout: it clashes with the ECS model's, imported here.
class EcsHealthCheckTest {

    private static final long SECOND = 1_000_000_000L;

    @Test
    void everyMemberReachesDockerWithSecondsAsNanoseconds() {
        com.github.dockerjava.api.model.HealthCheck docker = EcsHealthCheck.toDocker(
                new HealthCheck(List.of("CMD-SHELL", "curl -f http://localhost/"), 10, 4, 2, 60), 0);

        assertEquals(List.of("CMD-SHELL", "curl -f http://localhost/"), docker.getTest());
        assertEquals(10 * SECOND, docker.getInterval());
        assertEquals(4 * SECOND, docker.getTimeout());
        assertEquals(2, docker.getRetries());
        assertEquals(60 * SECOND, docker.getStartPeriod());
        assertNull(docker.getStartInterval());
    }

    /** Docker would otherwise take the members left out from the image's HEALTHCHECK. */
    @Test
    void membersLeftOutGetTheEcsDefaults() {
        com.github.dockerjava.api.model.HealthCheck docker = EcsHealthCheck.toDocker(
                new HealthCheck(List.of("CMD", "true"), null, null, null, null), 0);

        assertEquals(30 * SECOND, docker.getInterval());
        assertEquals(5 * SECOND, docker.getTimeout());
        assertEquals(3, docker.getRetries());
        assertNull(docker.getStartPeriod());
    }

    @Test
    void aDefinitionWithoutOneTurnsTheImagesCheckOff() {
        assertEquals(List.of("NONE"), EcsHealthCheck.toDocker(null, 5000).getTest());
    }

    /**
     * Docker checks at the start interval during the start period only, and counts no failure in it. So a definition
     * without one gets the interval as its start period: its first check would have come only then.
     */
    @ParameterizedTest(name = "interval {0}, start period {1}, at most {2} ms: start interval {3} ms, start period {4}")
    @CsvSource(nullValues = "none", value = {
        "none, none, 5000,  5000, 30",
        "30,   10,   5000,  5000, 30",
        "30,   60,   5000,  5000, 60",
        "10,   0,    500,   500,  10",
        "5,    none, 5000,  none, none",
        "5,    60,   30000, none, 60",
    })
    void aContainerIsCheckedMoreOftenUntilItIsHealthyForTheFirstTime(Integer interval, Integer startPeriod, long maximum,
                                                                      Long startInterval, Integer dockerStartPeriod) {
        com.github.dockerjava.api.model.HealthCheck docker = EcsHealthCheck.toDocker(
                new HealthCheck(List.of("CMD", "true"), interval, null, 4, startPeriod), maximum);

        assertEquals(startInterval == null ? null : Long.valueOf(startInterval * SECOND / 1000), docker.getStartInterval());
        assertEquals(dockerStartPeriod == null ? null : Long.valueOf(dockerStartPeriod * SECOND), docker.getStartPeriod());
        assertEquals((interval == null ? 30 : interval) * SECOND, docker.getInterval(), "its later checks keep their interval");
        assertEquals(4, docker.getRetries());
    }
}
