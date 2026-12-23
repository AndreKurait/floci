package io.floci.aws.config;

import io.quarkus.arc.DefaultBean;
import io.smallrye.common.annotation.Identifier;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;

import java.time.Clock;

@ApplicationScoped
public class ClockProducer {

    @Produces
    @ApplicationScoped
    public Clock clock() {
        return Clock.systemUTC();
    }

    @Produces
    @DefaultBean
    @Identifier("appconfig")
    public Clock appConfigClock() {
        return Clock.systemUTC();
    }

    /**
     * The clock AppConfig Data times a session's required poll interval by: normal-scoped, so a test can stand in
     * for it.
     */
    @Produces
    @ApplicationScoped
    @Identifier("appconfigdata")
    public Clock appConfigDataClock() {
        return Clock.systemUTC();
    }
}
