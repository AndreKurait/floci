package io.floci.aws.services.ecs;

import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.EcsTask;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EcsHealthCheckGracePeriodServiceTest {

    private static final Instant STARTED = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void aTaskIsPastItsGracePeriodOnlyOnceTheGraceHasRun() {
        EcsServiceModel service = new EcsServiceModel();
        service.setHealthCheckGracePeriodSeconds(60);
        EcsTask task = new EcsTask();
        task.setStartedAt(STARTED);

        assertFalse(EcsService.pastHealthCheckGracePeriod(task, service, STARTED.plusSeconds(59)));
        assertTrue(EcsService.pastHealthCheckGracePeriod(task, service, STARTED.plusSeconds(60)));
    }

    @Test
    void aServiceWithoutAGracePeriodReplacesFromTheStartOfTheTask() {
        EcsServiceModel service = new EcsServiceModel();
        EcsTask task = new EcsTask();
        task.setStartedAt(STARTED);

        assertTrue(EcsService.pastHealthCheckGracePeriod(task, service, STARTED));
    }

    @Test
    void aTaskThatNeverStartedIsNotPastAnyGracePeriod() {
        EcsServiceModel service = new EcsServiceModel();
        service.setHealthCheckGracePeriodSeconds(0);

        assertFalse(EcsService.pastHealthCheckGracePeriod(new EcsTask(), service, STARTED.plusSeconds(3600)));
    }
}
