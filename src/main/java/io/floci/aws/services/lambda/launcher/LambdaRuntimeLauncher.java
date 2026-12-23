package io.floci.aws.services.lambda.launcher;

import io.floci.aws.services.lambda.model.LambdaFunction;

import java.util.List;

/**
 * Starts and stops Lambda execution environments. Implementations back each
 * environment with a concrete runtime: a Docker container ({@link ContainerLauncher}),
 * a Kubernetes pod ({@code KubernetesPodLauncher}) or a local process ({@link ProcessLauncher}). Selected at startup by
 * {@code floci.services.lambda.executor}.
 */
public interface LambdaRuntimeLauncher {

    ContainerHandle launch(LambdaFunction fn);

    default boolean supportsProvisionedConcurrency() {
        return false;
    }

    default ContainerHandle launchProvisioned(LambdaFunction fn) {
        throw new UnsupportedOperationException("Provisioned concurrency is not supported by this Lambda executor");
    }

    void stop(ContainerHandle handle);

    default void retireFunctionCode(List<LambdaFunction> deletedFunctions) {
    }

    /** Whether each environment of {@code fn} holds a network interface in the function's VPC until it is stopped. */
    default boolean givesNetworkInterface(LambdaFunction fn) {
        return false;
    }

    boolean isAlive(ContainerHandle handle);
}
