package io.floci.aws.services.ec2;

import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;

@ApplicationScoped
public class Ec2Startup {

    /** After the lifecycle's boot hooks and persistent-path validation; what a restored instance needs goes before. */
    public static final int RESTORE_PRIORITY = Interceptor.Priority.APPLICATION + 600;

    private final Ec2Service service;

    @Inject
    public Ec2Startup(Ec2Service service) {
        this.service = service;
    }

    void onStart(@Observes @Priority(RESTORE_PRIORITY) StartupEvent ignored) {
        service.restoreMetadataRegistrations();
        service.seedDefaultRegionIfEnabled();
    }
}
