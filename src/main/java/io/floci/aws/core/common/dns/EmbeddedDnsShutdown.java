package io.floci.aws.core.common.dns;

import io.quarkus.runtime.ShutdownEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.interceptor.Interceptor;

/**
 * Closes the listeners of the {@link EmbeddedDnsServer} after all other parts of Floci, as containers ask for names until
 * they have stopped. The server cannot wait for its own destruction: Vert.x, which has the sockets, is closed by then.
 */
@ApplicationScoped
public class EmbeddedDnsShutdown {

    void onStop(@Observes @Priority(Interceptor.Priority.PLATFORM_AFTER) ShutdownEvent ignored,
                EmbeddedDnsServer dnsServer) {
        dnsServer.stop();
    }
}
