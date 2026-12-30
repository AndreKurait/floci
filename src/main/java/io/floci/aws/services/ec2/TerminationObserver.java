package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.Instance;

import java.util.function.Consumer;

/** Is given each instance that a request ends, once and only when its guest is gone. */
public interface TerminationObserver extends Consumer<Instance> {

    /**
     * {@code instance} is shutting down or terminated, whether or not the request fails. Told before the request returns
     * or throws.
     */
    default void ending(Instance instance) {
    }
}
