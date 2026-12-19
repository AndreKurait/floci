package io.floci.aws.core.common.docker;

import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.NetSocket;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.RoutingContext;
import org.jboss.logging.Logger;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * Whether a connection a data-plane listener accepted may go on, by the address it arrived at and its peer's.
 * {@link HostListenerAddresses} admits a connection on the Docker bridge side of the host only from a Docker network
 * or this host, as {@link BridgeGatewayRelay} does: Linux accepts a packet for any of its own addresses on any
 * interface, so a LAN neighbour that routes the bridge address through this host would otherwise reach the listener.
 */
public interface ConnectionAdmission {

    /** Admits every connection: a listener that binds no bridge-side address. */
    ConnectionAdmission ALL = new ConnectionAdmission() {
        @Override
        public Verdict verdict(InetAddress local, InetAddress peer) {
            return Verdict.ADMIT;
        }

        @Override
        public boolean admits(InetAddress local, InetAddress peer) {
            return true;
        }
    };

    /** What {@link #verdict} can tell without blocking. */
    enum Verdict {
        ADMIT,
        REFUSE,
        /** Only a read of Docker's networks, through {@link #admits}, can tell. */
        READ_DOCKER
    }

    /** Without blocking: {@link Verdict#READ_DOCKER} when only a read of Docker's networks can tell. */
    Verdict verdict(InetAddress local, InetAddress peer);

    /** Whether the connection may go on; may block for a read of Docker's networks. */
    boolean admits(InetAddress local, InetAddress peer);

    /**
     * {@code next}, for the requests {@code admission} admits; any other request's connection is closed. A request
     * only a read of Docker's networks can admit is paused while a worker reads them.
     */
    static Handler<HttpServerRequest> requests(Vertx vertx, ConnectionAdmission admission,
                                               Handler<HttpServerRequest> next) {
        if (admission == ALL) {
            return next;
        }
        return request -> gate(vertx, admission, request.localAddress(), request.remoteAddress(), request,
                (admitted, go) -> {
                    if (!go) {
                        request.connection().close();
                    } else {
                        next.handle(admitted);
                    }
                }, request::pause, request::resume);
    }

    /**
     * {@link #requests} as a router's first route, for listeners that own their request handler, as
     * {@link NetworkListeners} does: the routes after it see only the requests {@code admission} admits.
     */
    static Handler<RoutingContext> routing(Vertx vertx, ConnectionAdmission admission) {
        if (admission == ALL) {
            return RoutingContext::next;
        }
        return ctx -> gate(vertx, admission, ctx.request().localAddress(), ctx.request().remoteAddress(), ctx,
                (admitted, go) -> {
                    if (!go) {
                        admitted.request().connection().close();
                    } else {
                        admitted.next();
                    }
                }, ctx.request()::pause, ctx.request()::resume);
    }

    /** {@link #requests} for raw TCP connections. */
    static Handler<NetSocket> sockets(Vertx vertx, ConnectionAdmission admission, Handler<NetSocket> next) {
        if (admission == ALL) {
            return next;
        }
        return socket -> gate(vertx, admission, socket.localAddress(), socket.remoteAddress(), socket,
                (admitted, go) -> {
                    if (!go) {
                        socket.close();
                    } else {
                        next.handle(admitted);
                    }
                }, socket::pause, socket::resume);
    }

    /**
     * {@link #requests} for a connection that cannot be paused, such as an MQTT endpoint, whose client waits for the
     * broker's answer to its CONNECT; {@code refuse} closes it.
     */
    static <T> Handler<T> connections(Vertx vertx, ConnectionAdmission admission, Handler<T> next,
                                      Function<T, SocketAddress> local,
                                      Function<T, SocketAddress> peer,
                                      Handler<T> refuse) {
        if (admission == ALL) {
            return next;
        }
        return connection -> gate(vertx, admission, local.apply(connection), peer.apply(connection), connection,
                (admitted, go) -> {
                    if (!go) {
                        refuse.handle(admitted);
                    } else {
                        next.handle(admitted);
                    }
                }, () -> { }, () -> { });
    }

    private static <T> void gate(Vertx vertx, ConnectionAdmission admission, SocketAddress localAddress,
                                 SocketAddress peerAddress, T connection, BiConsumer<T, Boolean> decide,
                                 Runnable pause, Runnable resume) {
        InetAddress local = inet(localAddress);
        InetAddress peer = inet(peerAddress);
        if (local == null || peer == null) {
            // Not an IP connection, such as a domain socket: nothing tells where it came from, so it is refused.
            Log.LOG.debugv("Refused a connection whose addresses are not IP addresses: {0} from {1}", localAddress,
                    peerAddress);
            decide.accept(connection, false);
            return;
        }
        switch (admission.verdict(local, peer)) {
            case ADMIT -> decide.accept(connection, true);
            case REFUSE -> {
                Log.LOG.debugv("Refused a connection to {0} from {1}, which is on no Docker network",
                        local.getHostAddress(), peer.getHostAddress());
                decide.accept(connection, false);
            }
            case READ_DOCKER -> {
                if (Log.WAITING.incrementAndGet() > Log.MAX_WAITING) {
                    // A burst of new peers, spoofed or not, must not queue up the workers: the rest are refused.
                    Log.WAITING.decrementAndGet();
                    Log.LOG.debugv("Refused a connection to {0} from {1}: {2} connections already wait for Docker",
                            local.getHostAddress(), peer.getHostAddress(), String.valueOf(Log.MAX_WAITING));
                    decide.accept(connection, false);
                    return;
                }
                try {
                    pause.run();
                    vertx.<Boolean>executeBlocking(() -> admission.admits(local, peer), false).onComplete(result -> {
                        Log.WAITING.decrementAndGet();
                        boolean go = result.succeeded() && Boolean.TRUE.equals(result.result());
                        if (!go) {
                            Log.LOG.debugv("Refused a connection to {0} from {1}, which is on no Docker network",
                                    local.getHostAddress(), peer.getHostAddress());
                            decide.accept(connection, false);
                            return;
                        }
                        // Resumed before the handler is attached: the buffered bytes are delivered on a later turn.
                        resume.run();
                        decide.accept(connection, true);
                    });
                } catch (RuntimeException e) {
                    // Nothing will complete the wait: give its slot back, and refuse the connection.
                    Log.WAITING.decrementAndGet();
                    Log.LOG.debugv("Refused a connection to {0} from {1}: could not wait for Docker: {2}",
                            local.getHostAddress(), peer.getHostAddress(), e.getMessage());
                    decide.accept(connection, false);
                }
            }
        }
    }

    /** An IP literal's address, parsed without a lookup; null for anything else, such as a domain socket. */
    private static InetAddress inet(SocketAddress address) {
        String host = address == null ? null : address.hostAddress();
        if (host == null || host.isBlank() || !(host.indexOf(':') >= 0 || Character.isDigit(host.charAt(0)))) {
            return null;
        }
        try {
            return InetAddress.getByName(host);
        } catch (UnknownHostException e) {
            return null;
        }
    }

    /** Holds the interface's logger and counters, which an interface cannot keep as private fields. */
    final class Log {
        static final Logger LOG = Logger.getLogger(ConnectionAdmission.class);
        /** The connections that may wait for a read of Docker's networks at once; past it, the rest are refused. */
        static final int MAX_WAITING = 64;
        static final AtomicInteger WAITING = new AtomicInteger();

        private Log() {
        }
    }
}
