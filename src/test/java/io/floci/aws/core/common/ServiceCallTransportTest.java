package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A request Floci makes for a service is sent over TLS, as AWS's pages say ("All data that passes between Step
 * Functions and integrated services is encrypted using Transport Layer Security (TLS)"), and the request context of
 * every request holds {@code aws:SecureTransport} ("This key is always included in the request context").
 */
class ServiceCallTransportTest {

    @Test
    void aServiceCallIsSentOverTls() {
        Map<String, List<String>> context = new HashMap<>();

        IamConditionContextResolver.putServiceCallTransport(context);

        assertEquals(Map.of("aws:SecureTransport", List.of("true")), context);
    }

    @Test
    void aTransportTheContextAlreadyHoldsIsKept() {
        Map<String, List<String>> context = new HashMap<>(Map.of("aws:SecureTransport", List.of("false")));

        IamConditionContextResolver.putServiceCallTransport(context);

        assertEquals(Map.of("aws:SecureTransport", List.of("false")), context);
    }
}
