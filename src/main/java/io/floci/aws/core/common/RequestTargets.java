package io.floci.aws.core.common;

import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.HostAndPort;
import io.vertx.ext.web.Router;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;

import java.util.regex.Pattern;

/**
 * Answers 400 to a request whose target has none of the forms of RFC 9112 section 3.2, before anything reads it. Every
 * other target has the same path in the request as in its URI.
 */
@ApplicationScoped
public class RequestTargets {

    /** Ahead of every other route of Floci, {@link ForwardedHeaderRelay}'s too. */
    private static final int ROUTE_ORDER = -1100;

    private static final Pattern SCHEME = Pattern.compile("[A-Za-z][A-Za-z0-9+.-]*+");

    /** Of a host, an IPv6 address in brackets or a port: no user information (RFC 9110 section 4.2.4). */
    private static final String HOST_CHARACTER = "[\\w.~%!$&'()*+,;=:\\[\\]-]";

    private static final Pattern HOST = Pattern.compile(HOST_CHARACTER + "*+");

    /** What follows the scheme: a host, and a path or nothing. */
    private static final Pattern HOST_AND_PATH = Pattern.compile(HOST_CHARACTER + "++(?:/.*+)?", Pattern.DOTALL);

    void register(@Observes Router router) {
        router.route().order(ROUTE_ORDER).handler(context -> {
            if (isWellFormed(context.request())) {
                context.next();
            } else {
                context.response().setStatusCode(400).end();
            }
        });
    }

    /**
     * Whether the target of {@code request} is a path, {@code *}, or a URI of the request's own scheme, none with a
     * fragment. Vert.x reads only that scheme's as a URI, in the same letters. An HTTP/2 client names the scheme
     * itself, and a trusted proxy may name another, such as {@code wss}. The proxy may name the host as well, which
     * the request's URI starts with, so that has to be a host alone.
     */
    public static boolean isWellFormed(HttpServerRequest request) {
        String target = request.uri();
        String scheme = request.scheme();
        if (target == null || target.indexOf('#') >= 0 || scheme == null || !SCHEME.matcher(scheme).matches()
                || !namesAHostAlone(request.authority())) {
            return false;
        }
        String origin = scheme + "://";
        return target.startsWith("/") || target.equals("*")
                || target.startsWith(origin) && HOST_AND_PATH.matcher(target.substring(origin.length())).matches();
    }

    /** None, or an empty one, is that of a request without a {@code Host}, which HTTP/1.0 allows. */
    private static boolean namesAHostAlone(HostAndPort authority) {
        return authority == null || HOST.matcher(authority.host()).matches();
    }
}
