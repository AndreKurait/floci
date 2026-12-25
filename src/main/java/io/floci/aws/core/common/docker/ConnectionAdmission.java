package io.floci.aws.core.common.docker;

import io.vertx.core.Context;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.net.NetSocket;
import io.vertx.core.net.SocketAddress;
import io.vertx.core.net.impl.ConnectionBase;
import io.vertx.ext.web.RoutingContext;
import org.jboss.logging.Logger;

import java.net.InetAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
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
        READ_DOCKER,
        /**
         * Only an event the admission waits for can tell, such as a Runtime API server's pin: {@link #awaitVerdict}
         * says when to ask again, holding no thread meanwhile and none of the Docker reads' slots.
         */
        AWAIT
    }

    /** Without blocking: {@link Verdict#READ_DOCKER} when only a read of Docker's networks can tell. */
    Verdict verdict(InetAddress local, InetAddress peer);

    /** Whether the connection may go on; may block for a read of Docker's networks. */
    boolean admits(InetAddress local, InetAddress peer);

    /**
     * {@link #admits(InetAddress, InetAddress)} for a connection to {@code localPort} of {@code local}, so an admission
     * that logs a refusal can say which listener refused it. One that tells nothing by the port needs no override.
     */
    default boolean admits(InetAddress local, int localPort, InetAddress peer) {
        return admits(local, peer);
    }

    /**
     * {@link #admits(InetAddress, int, InetAddress)} for {@code connection}, the same object for each request on one
     * connection, for an admission that lets a connection stay once it let it in.
     */
    default boolean admits(InetAddress local, int localPort, InetAddress peer, Object connection) {
        return admits(local, localPort, peer);
    }

    /** {@link #admits(InetAddress, int, InetAddress)} for a connection just accepted, of which nothing is read yet. */
    default boolean admits(Socket connection) {
        return admits(connection.getLocalAddress(), connection.getLocalPort(), connection.getInetAddress());
    }

    /**
     * For {@link Verdict#AWAIT}: completes once the verdict can have changed, true to ask {@link #verdict} again, false
     * to refuse the connection now, as when too many already wait. An admission that never says AWAIT refuses.
     */
    default CompletionStage<Boolean> awaitVerdict(InetAddress local, InetAddress peer) {
        return CompletableFuture.completedFuture(false);
    }

    /**
     * Admits a connection only when both {@code first} and {@code second} admit it: refused when either refuses at
     * once, and waits for the other's answer when only that can tell.
     */
    static ConnectionAdmission both(ConnectionAdmission first, ConnectionAdmission second) {
        if (first == ALL) {
            return second;
        }
        if (second == ALL) {
            return first;
        }
        return new ConnectionAdmission() {
            @Override
            public Verdict verdict(InetAddress local, InetAddress peer) {
                Verdict one = first.verdict(local, peer);
                Verdict other = second.verdict(local, peer);
                if (one == Verdict.REFUSE || other == Verdict.REFUSE) {
                    return Verdict.REFUSE;
                }
                // An event waited for comes first: asked again after it, the other may still need Docker read.
                if (one == Verdict.AWAIT || other == Verdict.AWAIT) {
                    return Verdict.AWAIT;
                }
                return one == Verdict.ADMIT && other == Verdict.ADMIT ? Verdict.ADMIT : Verdict.READ_DOCKER;
            }

            @Override
            public boolean admits(InetAddress local, InetAddress peer) {
                return first.admits(local, peer) && second.admits(local, peer);
            }

            @Override
            public boolean admits(InetAddress local, int localPort, InetAddress peer) {
                return first.admits(local, localPort, peer) && second.admits(local, localPort, peer);
            }

            @Override
            public boolean admits(InetAddress local, int localPort, InetAddress peer, Object connection) {
                return first.admits(local, localPort, peer, connection)
                        && second.admits(local, localPort, peer, connection);
            }

            @Override
            public CompletionStage<Boolean> awaitVerdict(InetAddress local, InetAddress peer) {
                return first.verdict(local, peer) == Verdict.AWAIT ? first.awaitVerdict(local, peer)
                        : second.awaitVerdict(local, peer);
            }
        };
    }

    /**
     * {@code next}, for the requests {@code admission} admits; any other request's connection is closed. A request
     * only a read of Docker's networks can admit is paused while a worker reads them.
     */
    static Handler<HttpServerRequest> requests(Vertx vertx, ConnectionAdmission admission,
                                               Handler<HttpServerRequest> next) {
        return requests(vertx, admission, HttpServerRequest::remoteAddress, next);
    }

    /**
     * {@link #requests} from the peers {@code peer} tells, for a listener behind a proxy of Floci's, whose address
     * its requests come from: the transport's peers, never what a request's headers say.
     */
    static Handler<HttpServerRequest> requests(Vertx vertx, ConnectionAdmission admission,
                                               Function<HttpServerRequest, SocketAddress> peer,
                                               Handler<HttpServerRequest> next) {
        return requests(vertx, admission, HttpServerRequest::localAddress, peer, next);
    }

    private static Handler<HttpServerRequest> requests(Vertx vertx, ConnectionAdmission admission,
                                                       Function<HttpServerRequest, SocketAddress> local,
                                                       Function<HttpServerRequest, SocketAddress> peer,
                                                       Handler<HttpServerRequest> next) {
        if (admission == ALL) {
            return next;
        }
        return request -> gate(vertx, admission, local.apply(request), peer.apply(request), request,
                (admitted, go) -> {
                    if (!go) {
                        request.connection().close();
                    } else {
                        next.handle(admitted);
                    }
                }, () -> hold(request), () -> release(request));
    }

    /**
     * {@link #requests} for a listener that may read a PROXY preface: judged by the addresses of the connection itself,
     * whatever a preface says they are.
     */
    static Handler<HttpServerRequest> prefacedRequests(Vertx vertx, ConnectionAdmission admission,
                                                       Handler<HttpServerRequest> next) {
        return requests(vertx, admission, request -> request.connection().localAddress(true),
                request -> request.connection().remoteAddress(true), next);
    }

    /**
     * {@link #requests} as a router's first route, for listeners that own their request handler, as
     * {@link NetworkListeners} does: the routes after it see only the requests {@code admission} admits.
     */
    static Handler<RoutingContext> routing(Vertx vertx, ConnectionAdmission admission) {
        return routing(vertx, admission, HttpServerRequest::localAddress, HttpServerRequest::remoteAddress);
    }

    /**
     * {@link #routing} for listeners that read a PROXY preface: judged by the addresses of the connection itself,
     * whatever its preface says they are.
     */
    static Handler<RoutingContext> prefacedRouting(Vertx vertx, ConnectionAdmission admission) {
        return routing(vertx, admission, request -> request.connection().localAddress(true),
                request -> request.connection().remoteAddress(true));
    }

    private static Handler<RoutingContext> routing(Vertx vertx, ConnectionAdmission admission,
                                                   Function<HttpServerRequest, SocketAddress> local,
                                                   Function<HttpServerRequest, SocketAddress> peer) {
        if (admission == ALL) {
            return RoutingContext::next;
        }
        return ctx -> gate(vertx, admission, local.apply(ctx.request()), peer.apply(ctx.request()), ctx,
                (admitted, go) -> {
                    if (!go) {
                        admitted.request().connection().close();
                    } else {
                        admitted.next();
                    }
                }, () -> hold(ctx.request()), () -> release(ctx.request()));
    }

    /**
     * Pauses a request, and its connection with it. A client may end its side once it has sent its request; a server
     * that reads that closes the connection, and the answer is lost. HTTP/2 ends the request's stream instead.
     */
    private static void hold(HttpServerRequest request) {
        request.pause();
        if (oneRequestAtATime(request)) {
            readConnection(request.connection(), false);
        }
    }

    private static void release(HttpServerRequest request) {
        request.resume();
        if (oneRequestAtATime(request)) {
            readConnection(request.connection(), true);
        }
    }

    private static boolean oneRequestAtATime(HttpServerRequest request) {
        return request.version() == HttpVersion.HTTP_1_1 || request.version() == HttpVersion.HTTP_1_0;
    }

    /** As {@link #hold(HttpServerRequest)}, for a client that ends its side once it has sent what it has to say. */
    private static void hold(NetSocket socket) {
        socket.pause();
        readConnection(socket, false);
    }

    private static void release(NetSocket socket) {
        socket.resume();
        readConnection(socket, true);
    }

    /** Vert.x has no public way to stop reading a connection: pausing what it carries goes on reading what follows. */
    private static void readConnection(Object connection, boolean read) {
        if (connection instanceof ConnectionBase held) {
            held.channel().config().setAutoRead(read);
        }
    }

    /** {@link #requests} for raw TCP connections. */
    static Handler<NetSocket> sockets(Vertx vertx, ConnectionAdmission admission, Handler<NetSocket> next) {
        return sockets(vertx, admission, NetSocket::localAddress, NetSocket::remoteAddress, next);
    }

    /** {@link #prefacedRequests} for raw TCP connections. */
    static Handler<NetSocket> prefacedSockets(Vertx vertx, ConnectionAdmission admission, Handler<NetSocket> next) {
        return sockets(vertx, admission, socket -> socket.localAddress(true), socket -> socket.remoteAddress(true),
                next);
    }

    private static Handler<NetSocket> sockets(Vertx vertx, ConnectionAdmission admission,
                                              Function<NetSocket, SocketAddress> local,
                                              Function<NetSocket, SocketAddress> peer, Handler<NetSocket> next) {
        if (admission == ALL) {
            return next;
        }
        return socket -> gate(vertx, admission, local.apply(socket), peer.apply(socket), socket,
                (admitted, go) -> {
                    if (!go) {
                        socket.close();
                    } else {
                        next.handle(admitted);
                    }
                }, () -> hold(socket), () -> release(socket));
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
        judge(vertx, vertx.getOrCreateContext(), admission, local, localAddress.port(), peer, connection, decide, pause,
                resume, false);
    }

    /**
     * Decides a connection by {@code admission}'s verdict: at once, after a read of Docker's networks on a worker, or,
     * paused with no thread held, after the event an {@link Verdict#AWAIT} waits for, asked again on {@code context}.
     */
    private static <T> void judge(Vertx vertx, Context context, ConnectionAdmission admission, InetAddress local,
                                  int localPort, InetAddress peer, T connection, BiConsumer<T, Boolean> decide,
                                  Runnable pause, Runnable resume, boolean paused) {
        switch (admission.verdict(local, peer)) {
            case ADMIT -> {
                if (paused) {
                    // Resumed before the handler is attached: the buffered bytes are delivered on a later turn.
                    resume.run();
                }
                decide.accept(connection, true);
            }
            case REFUSE -> {
                Log.LOG.debugv("Refused a connection to {0} from {1}, which is on no Docker network",
                        local.getHostAddress(), peer.getHostAddress());
                decide.accept(connection, false);
            }
            case AWAIT -> {
                if (!paused) {
                    pause.run();
                }
                CompletionStage<Boolean> event;
                try {
                    event = admission.awaitVerdict(local, peer);
                } catch (RuntimeException e) {
                    event = CompletableFuture.completedFuture(false);
                }
                event.whenComplete((again, failure) -> context.runOnContext(ignored -> {
                    if (failure == null && Boolean.TRUE.equals(again)) {
                        judge(vertx, context, admission, local, localPort, peer, connection, decide, pause, resume,
                                true);
                    } else {
                        Log.LOG.debugv("Refused a connection to {0} from {1}: what it waited for did not come",
                                local.getHostAddress(), peer.getHostAddress());
                        decide.accept(connection, false);
                    }
                }));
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
                    if (!paused) {
                        pause.run();
                    }
                    vertx.<Boolean>executeBlocking(() -> admission.admits(local, localPort, peer,
                            connectionOf(connection)), false).onComplete(result -> {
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

    /** The connection a request came on; anything else that is gated is a connection itself. */
    private static Object connectionOf(Object gated) {
        return switch (gated) {
            case HttpServerRequest request -> request.connection();
            case RoutingContext ctx -> ctx.request().connection();
            default -> gated;
        };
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
