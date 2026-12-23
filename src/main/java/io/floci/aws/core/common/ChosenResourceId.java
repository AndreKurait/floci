package io.floci.aws.core.common;

import java.util.function.Supplier;

/**
 * The id of the next resource this thread creates, where its caller chose one. The service that creates the resource
 * asks {@link #orElse} for it where it would generate an id.
 */
public final class ChosenResourceId {

    private static final ThreadLocal<String> CHOSEN = new ThreadLocal<>();

    private ChosenResourceId() {
    }

    /** Runs {@code creation} with this id for the first resource it creates whose ids look like it; null chooses none. */
    public static void during(String id, Runnable creation) {
        CHOSEN.set(id);
        try {
            creation.run();
        } finally {
            CHOSEN.remove();
        }
    }

    /** The chosen id when it starts with {@code prefix}, once; otherwise a generated one. */
    public static String orElse(String prefix, Supplier<String> generated) {
        String id = CHOSEN.get();
        if (id == null || !id.startsWith(prefix)) {
            return generated.get();
        }
        CHOSEN.remove();
        return id;
    }
}
