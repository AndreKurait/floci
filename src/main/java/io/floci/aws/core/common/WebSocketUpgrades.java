package io.floci.aws.core.common;

import io.vertx.core.Context;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClosedException;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.net.NetSocket;
import org.jboss.logging.Logger;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntConsumer;

/**
 * The parts of proxying a WebSocket handshake that the proxies Floci emulates share. An ALB and a
 * CloudFront distribution both forward a WebSocket upgrade to their origin with its upgrade headers
 * intact, which an ordinary proxied request cannot do: {@code Connection} and {@code Upgrade} are
 * hop-by-hop and are stripped. AWS only tunnels WebSocket upgrades, over HTTP/1.1.
 */
public final class WebSocketUpgrades {

    private static final Logger LOG = Logger.getLogger(WebSocketUpgrades.class);

    private WebSocketUpgrades() {
    }

    /** Whether the request is an HTTP/1.1 GET asking to upgrade the connection to WebSocket. */
    public static boolean isHandshake(HttpServerRequest req) {
        if (req.version() != HttpVersion.HTTP_1_1 || req.method() != HttpMethod.GET) {
            return false;
        }
        if (!"websocket".equalsIgnoreCase(req.getHeader("Upgrade"))) {
            return false;
        }
        for (String connection : req.headers().getAll("Connection")) {
            for (String token : connection.split(",")) {
                if ("upgrade".equalsIgnoreCase(token.trim())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Releases a refused connect() request once forwarding has finished or failed. Reading its
     * response does not finish the request, so the connection still holds a pool slot. Only the
     * expected closed-connection notification from this deliberate cleanup is logged at debug.
     */
    public static void closeRefusedRequest(HttpClientRequest request) {
        HttpConnection connection = request.connection();
        request.exceptionHandler(err -> {
            if (err instanceof HttpClosedException) {
                LOG.debugv("Refused WebSocket origin connection closed: {0}", connection.remoteAddress());
            } else {
                LOG.warnv(err, "Unexpected error closing refused WebSocket origin connection to {0}",
                        connection.remoteAddress());
            }
        });
        connection.close().onFailure(err ->
                LOG.warnv(err, "Could not close refused WebSocket origin connection to {0}", connection.remoteAddress()));
    }

    /**
     * Joins two connections into a byte tunnel, as an upgraded WebSocket's two ends: each reads into the other until
     * either ends, closes or fails, which closes both, and then {@code closed} runs, once.
     */
    public static void splice(NetSocket one, NetSocket other, Runnable closed) {
        AtomicBoolean over = new AtomicBoolean();
        Runnable close = () -> {
            if (over.compareAndSet(false, true)) {
                one.close();
                other.close();
                closed.run();
            }
        };
        IntConsumer onData = ignored -> { };
        relay(one, other, onData, close);
        relay(other, one, onData, close);
    }

    /**
     * Copies everything {@code source} reads to {@code destination}, pausing the source while the
     * destination's write queue is full. {@code onData} takes each buffer's length, and {@code close}
     * runs when the source ends, closes or fails, after everything it sent before that.
     */
    public static void relay(NetSocket source, NetSocket destination, IntConsumer onData, Runnable close) {
        relay(source, destination, onData, close, close);
    }

    /** {@link #relay} for a source that {@link HalfClose} allows to end its side alone: {@code ended} runs for that. */
    public static void relay(NetSocket source, NetSocket destination, IntConsumer onData, Runnable ended,
                             Runnable close) {
        Backlog backlog = new Backlog(source);
        backlog.awaitDelivery(Vertx.currentContext());
        source.handler(buffer -> {
            Context context = Vertx.currentContext();
            onData.accept(buffer.length());
            // A destination that has gone never drains: what the source still sends is read to its end, for nothing.
            destination.write(buffer).onFailure(gone -> context.runOnContext(ignored -> backlog.resume(context)));
            if (destination.writeQueueFull()) {
                backlog.pause();
                destination.drainHandler(ignored -> context.runOnContext(drained -> backlog.resume(context)));
            }
        });
        // Not the close handler: a paused connection closes before it delivers its last bytes, and ends after them.
        source.endHandler(ignored -> backlog.end(close));
        source.exceptionHandler(err -> backlog.end(close));
        HalfClose.onEnd(source, () -> backlog.end(ended));
    }

    /**
     * What a source has read and not delivered, because it is paused until its destination takes more. The source's end
     * can be told before that is delivered, as the client's side of an upgrade tells it, so the end waits for it here.
     * Used on the source's context alone.
     */
    private static final class Backlog {
        private final NetSocket source;
        private boolean paused;
        private boolean undelivered;
        /** What to do about the source's end, once it is known. */
        private Runnable onEnd;

        private Backlog(NetSocket source) {
            this.source = source;
        }

        private void pause() {
            paused = true;
            undelivered = true;
            source.pause();
        }

        private void resume(Context context) {
            if (!paused) {
                return;
            }
            paused = false;
            source.resume();
            context.runOnContext(this::delivered);
        }

        /** For a source that was paused until now and is resumed in this turn: it can have ended meanwhile. */
        private void awaitDelivery(Context context) {
            undelivered = true;
            context.runOnContext(resumed -> context.runOnContext(this::delivered));
        }

        /** A resumed source delivers on a turn of its own, which comes before the one that this runs on. */
        private void delivered(Void ignored) {
            if (!paused) {
                undelivered = false;
                if (onEnd != null) {
                    onEnd.run();
                }
            }
        }

        private void end(Runnable then) {
            onEnd = then;
            if (!undelivered) {
                then.run();
            }
        }
    }
}
