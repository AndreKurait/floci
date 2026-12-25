package io.floci.aws.services.elbv2;

import io.vertx.core.http.HttpServerRequest;

/**
 * What a load balancer sends a target in place of what the client sent; a null part goes to the target as received.
 *
 * @param hostHeader the Host header
 * @param uri        the path and query string
 */
record ElbV2TargetRequest(String hostHeader, String uri) {

    String uri(HttpServerRequest received) {
        return uri != null ? uri : received.uri();
    }

    String path(HttpServerRequest received) {
        return uri != null ? uri.split("\\?", 2)[0] : received.path();
    }

    String query(HttpServerRequest received) {
        if (uri == null) {
            return received.query();
        }
        int query = uri.indexOf('?');
        return query < 0 ? null : uri.substring(query + 1);
    }
}
