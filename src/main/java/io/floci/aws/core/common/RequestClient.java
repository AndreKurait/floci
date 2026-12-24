package io.floci.aws.core.common;

import io.vertx.ext.web.RoutingContext;

import java.util.function.BooleanSupplier;

/**
 * Whether the client of a request still waits for the answer. A long poll asks before it takes a task or a message:
 * a worker that was stopped while it polled leaves its poll behind, and what that poll takes nobody works on until it
 * times out.
 */
public final class RequestClient {

    private RequestClient() {
    }

    /**
     * Answers, on any thread, whether the client of the request being served has closed its connection. Off a request,
     * as for a poll of Floci's own, no client is ever gone.
     */
    public static BooleanSupplier gone() {
        RoutingContext request = AwsRequestIds.currentRequest();
        return request == null ? () -> false : () -> request.response().closed();
    }
}
