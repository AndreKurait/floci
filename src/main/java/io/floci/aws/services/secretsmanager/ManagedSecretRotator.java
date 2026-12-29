package io.floci.aws.services.secretsmanager;

import java.util.function.Supplier;

/** Supplies the backend credential change for a service-owned secret rotation. */
public interface ManagedSecretRotator {

    boolean supports(String secretArn, String region);

    default void reserve(String secretArn, String region) { }

    default void release(String secretArn, String region) { }

    void rotate(String secretArn, String region, Rotation rotation);

    /** Commits a backend password change and its corresponding secret value as one rotation. */
    interface Rotation {
        void commit(Supplier<String> changeBackend, Runnable rollbackBackend);

        /**
         * Stores the secret value the backend gets next as AWSPENDING, so that it isn't lost where the change is cut
         * off. It stays there where the rollback of {@link #commit} fails.
         */
        default void stage(String value) { }

        /** The value an earlier try of this rotation left AWSPENDING, which the backend may have; null without one. */
        default String staged() {
            return null;
        }
    }
}
