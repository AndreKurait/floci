package io.floci.aws.core.common;

import io.netty.channel.ChannelOption;
import io.netty.channel.socket.ChannelInputShutdownEvent;
import io.netty.channel.socket.DuplexChannel;
import io.netty.util.ReferenceCountUtil;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.internal.net.NetSocketInternal;
import io.vertx.core.net.NetSocket;

/**
 * A TCP client that has ended its side and still waits for its answer, as {@code nc} does with its input at an end.
 * Vert.x closes a connection when the other side ends, and has no public way to keep it open. TLS connections are left
 * as they are.
 */
public final class HalfClose {

    private HalfClose() {
    }

    /** Keeps {@code socket} open once its client has ended its side; {@link #onEnd} tells of that. */
    public static void allow(NetSocket socket) {
        DuplexChannel channel = channel(socket);
        if (channel != null) {
            channel.config().setOption(ChannelOption.ALLOW_HALF_CLOSURE, true);
        }
    }

    /**
     * Runs {@code ended} when the client of {@code socket} ends its side, or now if it has: what it sent before that
     * may still be queued. Never for a socket that {@link #allow} did not take, which closes then.
     */
    static void onEnd(NetSocket socket, Runnable ended) {
        DuplexChannel channel = channel(socket);
        if (channel == null || !Boolean.TRUE.equals(channel.config().getOption(ChannelOption.ALLOW_HALF_CLOSURE))) {
            return;
        }
        ((NetSocketInternal) socket).eventHandler(event -> {
            if (event == ChannelInputShutdownEvent.INSTANCE) {
                ended.run();
            } else {
                ReferenceCountUtil.release(event);
            }
        });
        if (channel.isInputShutdown()) {
            ended.run();
        }
    }

    /** Ends this side of {@code socket} after all that was written to it, and goes on reading what comes back. */
    public static void end(NetSocket socket) {
        DuplexChannel channel = channel(socket);
        if (channel == null) {
            socket.close();
        } else {
            socket.write(Buffer.buffer()).onSuccess(flushed -> channel.shutdownOutput());
        }
    }

    private static DuplexChannel channel(NetSocket socket) {
        return !socket.isSsl() && socket instanceof NetSocketInternal internal
                && internal.channelHandlerContext().channel() instanceof DuplexChannel channel ? channel : null;
    }
}
