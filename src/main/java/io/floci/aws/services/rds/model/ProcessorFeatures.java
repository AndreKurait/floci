package io.floci.aws.services.rds.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/** The CPU cores of a DB instance and the threads of each, where they are not those of its class. */
@RegisterForReflection
public record ProcessorFeatures(int coreCount, int threadsPerCore) {

    public static final String CORE_COUNT = "coreCount";
    public static final String THREADS_PER_CORE = "threadsPerCore";
}
