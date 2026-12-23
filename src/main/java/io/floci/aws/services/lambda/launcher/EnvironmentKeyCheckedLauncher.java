package io.floci.aws.services.lambda.launcher;

import io.floci.aws.services.lambda.LambdaEnvironmentKeyAuthorizer;
import io.floci.aws.services.lambda.model.LambdaFunction;

import java.util.List;
import java.util.Objects;

/**
 * Puts the check of a function's environment key in front of every environment the selected launcher starts. Lambda
 * decrypts the environment variables of a function to start an environment with them, so none that runs the function's
 * init code starts while its customer managed key is disabled, in a state that cannot decrypt, or (with IAM enforcement
 * on) gone: a call's cold start, an environment started ahead of calls, one of provisioned concurrency, and the first
 * one of a SnapStart version alike. Because the check sits here and not at each of those starts, a way to start that
 * is added later cannot skip it. The refusal is {@link EnvironmentKeyRefusedException}, before anything is started.
 */
public final class EnvironmentKeyCheckedLauncher implements LambdaRuntimeLauncher {

    private final LambdaRuntimeLauncher delegate;
    private final LambdaEnvironmentKeyAuthorizer keys;

    public EnvironmentKeyCheckedLauncher(LambdaRuntimeLauncher delegate, LambdaEnvironmentKeyAuthorizer keys) {
        this.delegate = Objects.requireNonNull(delegate);
        this.keys = Objects.requireNonNull(keys);
    }

    /** The launcher that starts what the check lets through. */
    LambdaRuntimeLauncher delegate() {
        return delegate;
    }

    @Override
    public ContainerHandle launch(LambdaFunction fn) {
        requireUsableKey(fn);
        return delegate.launch(fn);
    }

    @Override
    public boolean supportsProvisionedConcurrency() {
        return delegate.supportsProvisionedConcurrency();
    }

    @Override
    public ContainerHandle launchProvisioned(LambdaFunction fn) {
        requireUsableKey(fn);
        return delegate.launchProvisioned(fn);
    }

    @Override
    public void stop(ContainerHandle handle) {
        delegate.stop(handle);
    }

    @Override
    public void retireFunctionCode(List<LambdaFunction> deletedFunctions) {
        delegate.retireFunctionCode(deletedFunctions);
    }

    @Override
    public boolean givesNetworkInterface(LambdaFunction fn) {
        return delegate.givesNetworkInterface(fn);
    }

    @Override
    public boolean isAlive(ContainerHandle handle) {
        return delegate.isAlive(handle);
    }

    private void requireUsableKey(LambdaFunction fn) {
        keys.invocationRefusal(fn).ifPresent(refusal -> {
            throw new EnvironmentKeyRefusedException(refusal);
        });
    }
}
