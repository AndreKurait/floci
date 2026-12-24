package io.floci.aws.services.elasticbeanstalk.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/** The tier of an environment, which a create sets and nothing changes after that. */
@RegisterForReflection
public record BeanstalkEnvironmentTier(String name, String type, String version) {

    private static final String WORKER = "Worker";

    /** The tier a request names by {@code name}, {@code type} and {@code version}, each null for its default. */
    public static BeanstalkEnvironmentTier of(String name, String type, String version) {
        String tier = name == null ? "WebServer" : name;
        return new BeanstalkEnvironmentTier(tier,
                type != null ? type : WORKER.equals(tier) ? "SQS/HTTP" : "Standard", version == null ? "1.0" : version);
    }
}
