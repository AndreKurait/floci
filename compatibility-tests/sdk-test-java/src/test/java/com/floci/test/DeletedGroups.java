package com.floci.test;

import software.amazon.awssdk.services.autoscaling.model.ResourceInUseException;

/** For tests that tidy up behind a group deleted with its instances, which stays until they are terminated. */
final class DeletedGroups {
    private DeletedGroups() {
    }

    /** Repeats {@code cleanup} while the group still uses what it deletes, for a minute at most. */
    static void onceGone(Runnable cleanup) {
        long deadline = System.nanoTime() + 60_000_000_000L;
        while (true) {
            try {
                cleanup.run();
                return;
            } catch (ResourceInUseException used) {
                if (System.nanoTime() > deadline) {
                    throw used;
                }
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }
}
