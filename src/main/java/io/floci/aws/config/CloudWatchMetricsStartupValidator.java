package io.floci.aws.config;

import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

/** Stops a start with a retention that would drop every datapoint. */
@ApplicationScoped
public class CloudWatchMetricsStartupValidator {

    private final EmulatorConfig config;

    @Inject
    public CloudWatchMetricsStartupValidator(EmulatorConfig config) {
        this.config = config;
    }

    void onStart(@Observes StartupEvent ignored) {
        if (config.services().cloudwatchmetrics().retentionDays() < 1) {
            throw new IllegalArgumentException("floci.services.cloudwatchmetrics.retention-days must be at least 1");
        }
    }
}
