package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.UriPaths;
import io.vertx.core.http.HttpServerRequest;

/**
 * What a load balancer sends a target in place of what the client sent; a null part goes to the target as received.
 *
 * @param hostHeader   the Host header
 * @param uri          the path and query string
 * @param holdsInFloci whether the rule in use, with its rewrite, is also the one for the page Floci as the target
 *                     would answer
 */
record ElbV2TargetRequest(String hostHeader, String uri, boolean holdsInFloci) {

    /** A request no rule was asked about, which is not for Floci itself. */
    ElbV2TargetRequest(String hostHeader, String uri) {
        this(hostHeader, uri, false);
    }

    String uri(HttpServerRequest received) {
        return uri != null ? uri : received.uri();
    }

    /** {@link #uri} for a target that is Floci itself. */
    String uriToFloci(HttpServerRequest received) {
        String sent = uri(received);
        int path = sent.indexOf('?') < 0 ? sent.length() : sent.indexOf('?');
        return UriPaths.semicolonsEncoded(sent.substring(0, path)) + sent.substring(path);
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
