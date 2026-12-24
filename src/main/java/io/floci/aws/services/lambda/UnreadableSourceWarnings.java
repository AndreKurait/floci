package io.floci.aws.services.lambda;

import io.floci.aws.services.lambda.model.EventSourceMapping;
import org.jboss.logging.Logger;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Logs why the role of a mapping's function may not read its source, once: a mapping polls every second, so the same
 * reason is not logged again until a poll finds the source readable, the reason changes or the mapping stops.
 */
final class UnreadableSourceWarnings {

    private static final Logger LOG = Logger.getLogger(UnreadableSourceWarnings.class);

    private final Map<String, String> reasons = new ConcurrentHashMap<>();

    void warn(EventSourceMapping esm, String reason) {
        if (!reason.equals(reasons.put(esm.getUuid(), reason))) {
            LOG.warnv("ESM {0}: the role of function {1} may not read {2}: {3}", esm.getUuid(),
                    esm.getFunctionName(), esm.getEventSourceArn(), reason);
        }
    }

    /** The mapping's source can be read, or the mapping has stopped. */
    void forget(String uuid) {
        reasons.remove(uuid);
    }

    void clear() {
        reasons.clear();
    }
}
