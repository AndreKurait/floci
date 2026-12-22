package io.floci.aws.core.common.docker;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.regex.Pattern;

/**
 * Surfaces what the socat relay containers Floci launches write, so a relay that accepts a connection and drops it
 * leaves a trace in the Floci log. Errors and fatals become warnings; the per-connection notices a relay prints at
 * its verbose levels stay at debug.
 */
@ApplicationScoped
public class RelayLogs {

    private static final Logger LOG = Logger.getLogger(RelayLogs.class);
    private static final Pattern SOCAT_ERROR = Pattern.compile("socat\\[\\d+] [EF] ");

    private final ContainerLogStreamer streamer;

    @Inject
    public RelayLogs(ContainerLogStreamer streamer) {
        this.streamer = streamer;
    }

    /** Follows the output of a started relay container until the container is removed. */
    public void follow(String containerId, String relay) {
        try {
            streamer.observe(containerId, line -> log(relay, line));
        } catch (RuntimeException e) {
            LOG.warnv("Cannot follow the log of {0} relay container {1}: {2}", relay, containerId, e.getMessage());
        }
    }

    static void log(String relay, String line) {
        if (SOCAT_ERROR.matcher(line).find()) {
            LOG.warnv("[relay:{0}] {1}", relay, line);
        } else {
            LOG.debugv("[relay:{0}] {1}", relay, line);
        }
    }
}
