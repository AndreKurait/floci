package io.floci.aws.services.glue;

import io.floci.aws.services.glue.model.JobRun;
import io.floci.aws.services.glue.model.NotificationProperty;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** Every response about a job run is written from a copy, so a field the copy left out would be missing from all. */
class JobRunCopyTest {

    @Test
    void aCopyHasEveryFieldOfTheRun() throws Exception {
        JobRun run = new JobRun();
        for (Field field : JobRun.class.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers())) {
                field.setAccessible(true);
                field.set(run, valueOf(field));
            }
        }

        JobRun copy = new JobRun(run);

        for (Field field : JobRun.class.getDeclaredFields()) {
            field.setAccessible(true);
            assertNotNull(field.get(run), field.getName());
            assertEquals(field.get(run), field.get(copy), field.getName());
        }
    }

    private static Object valueOf(Field field) {
        Class<?> type = field.getType();
        if (type == String.class) {
            return field.getName();
        }
        if (type == Integer.class) {
            return 7;
        }
        if (type == Double.class) {
            return 7.5;
        }
        if (type == Boolean.class) {
            return true;
        }
        if (type == Instant.class) {
            return Instant.EPOCH;
        }
        if (type == Map.class) {
            return Map.of("--key", "value");
        }
        if (type == NotificationProperty.class) {
            return new NotificationProperty();
        }
        throw new AssertionError("Give " + field + " a value here, and copy it in JobRun");
    }
}
