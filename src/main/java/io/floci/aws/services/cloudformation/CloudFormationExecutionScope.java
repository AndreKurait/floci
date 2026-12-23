package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.GetStackOutputRoleAuthorizer.ExecutionIdentity;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * The authenticated identity selected for a running stack operation. Account-only
 * internal scopes and legacy root fallbacks never provide provider authority.
 * No credentials are retained, and executor threads cannot inherit another task's identity.
 */
public final class CloudFormationExecutionScope {

    private static final ThreadLocal<ExecutionIdentity> CURRENT = new ThreadLocal<>();

    private CloudFormationExecutionScope() {}

    /** The signature-verified identity of the operation being run, which a provider may act with. */
    public static Optional<ExecutionIdentity> current() {
        return checked().filter(ExecutionIdentity::signatureVerified);
    }

    /**
     * The identity of the operation being run whether or not its signature was verified, for a read that is only to
     * be limited by what the identity may do. Where signatures are not validated IAM decides a request by its access
     * key, so this identity is what limits the read there; it gives a provider no authority ({@link #current}).
     */
    public static Optional<ExecutionIdentity> checked() {
        return Optional.ofNullable(CURRENT.get());
    }

    static void run(ExecutionIdentity identity, Runnable operation) {
        call(identity, () -> {
            operation.run();
            return null;
        });
    }

    static <T> T call(ExecutionIdentity identity, Supplier<T> operation) {
        ExecutionIdentity previous = CURRENT.get();
        if (identity != null && identity.caller() != null && identity.policies() != null) {
            CURRENT.set(identity);
        } else {
            CURRENT.remove();
        }
        try {
            return operation.get();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }
}
