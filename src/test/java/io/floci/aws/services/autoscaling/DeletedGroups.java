package io.floci.aws.services.autoscaling;

import org.junit.jupiter.api.function.Executable;

import java.time.Duration;

import static org.awaitility.Awaitility.await;

/** For tests that tidy up behind a group deleted with its instances, which stays until they are terminated. */
public final class DeletedGroups {
    private DeletedGroups() {
    }

    /** Repeats {@code cleanup}, which is refused while the group still uses what it deletes, until it succeeds. */
    public static void onceGone(Executable cleanup) {
        await().atMost(Duration.ofSeconds(30)).ignoreExceptions().untilAsserted(cleanup::execute);
    }
}
