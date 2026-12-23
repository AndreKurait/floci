package io.floci.aws.core.common.docker;

import io.floci.aws.core.common.RepeatedWarnings;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.regex.Pattern;

/**
 * Surfaces what the socat relay containers Floci launches write, so a relay that accepts a connection and drops it
 * leaves a trace in the Floci log. A relay prints one error per failed connection, so its errors and fatals become
 * one warning per relay in each {@link RepeatedWarnings#WINDOW}, with those in between at debug and counted into the
 * next; the per-connection notices a relay prints at its verbose levels stay at debug.
 */
@ApplicationScoped
public class RelayLogs {

    private static final Logger LOG = Logger.getLogger(RelayLogs.class);
    private static final Pattern SOCAT_ERROR = Pattern.compile("socat\\[\\d+] [EF] ");

    private final ContainerLogStreamer streamer;
    private final RepeatedWarnings<String> errors;

    @Inject
    public RelayLogs(ContainerLogStreamer streamer) {
        this(streamer, new RepeatedWarnings<>());
    }

    RelayLogs(ContainerLogStreamer streamer, RepeatedWarnings<String> errors) {
        this.streamer = streamer;
        this.errors = errors;
    }

    /**
     * Follows the output of a started relay container until the container is removed. A relay lives as long as what
     * it serves, so its log is read on a timer rather than over a connection held for its whole life.
     */
    public void follow(String containerId, String relay) {
        try {
            streamer.observePolled(containerId, line -> log(relay, line));
        } catch (RuntimeException e) {
            LOG.warnv("Cannot follow the log of {0} relay container {1}: {2}", relay, containerId, e.getMessage());
        }
    }

    void log(String relay, String line) {
        String text = SigV4RequestValidator.sanitizeForLog(line);
        if (SOCAT_ERROR.matcher(text).find()) {
            RepeatedWarnings.Decision decision = errors.record(relay);
            if (decision.warn()) {
                LOG.warnv("[relay:{0}] {1}{2}", relay, text, decision.more());
                return;
            }
        }
        LOG.debugv("[relay:{0}] {1}", relay, text);
    }
}
