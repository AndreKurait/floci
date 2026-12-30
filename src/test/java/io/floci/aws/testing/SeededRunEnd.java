package io.floci.aws.testing;

import org.junit.jupiter.api.function.Executable;

/**
 * The ways a resource ends for a Floci that runs in memory and read it from a seed file. None of them may take its
 * data, which the state directory still names.
 */
public enum SeededRunEnd {
    END_OF_THE_RUN,
    DELETE,
    RESET;

    /** Ends the resource this way, {@code delete} being its caller's own, and then the run. */
    public void of(PackagedFloci floci, Executable delete) throws Throwable {
        switch (this) {
            case END_OF_THE_RUN -> { }
            case DELETE -> delete.execute();
            case RESET -> floci.reset();
        }
        floci.stop();
    }
}
