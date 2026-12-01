package io.floci.aws.config;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.ssl.AbstractSniHandler;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Future;
import io.vertx.core.buffer.Buffer;

import java.util.Locale;

/** Uses Netty's TLS record and ClientHello decoder without terminating the handshake. */
final class TlsClientHello implements AutoCloseable {
    private static final int MAX_HANDSHAKE_BYTES = 65536;
    private final EmbeddedChannel decoder;
    private boolean complete;
    private boolean closed;
    private String hostname;

    TlsClientHello() {
        decoder = new EmbeddedChannel(new AbstractSniHandler<String>(MAX_HANDSHAKE_BYTES, 0) {
            @Override
            protected Future<String> lookup(ChannelHandlerContext context, String host) {
                return context.executor().newSucceededFuture(host);
            }

            @Override
            protected void onLookupComplete(ChannelHandlerContext context, String host, Future<String> result) {
                hostname = host;
                complete = true;
                context.pipeline().remove(this);
            }
        });
    }

    boolean append(Buffer bytes) {
        decoder.writeInbound(Unpooled.wrappedBuffer(bytes.getBytes()));
        decoder.runPendingTasks();
        decoder.checkException();
        Object forwarded;
        while ((forwarded = decoder.readInbound()) != null) {
            ReferenceCountUtil.release(forwarded);
        }
        return complete;
    }

    String hostname() {
        return hostname;
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            decoder.finishAndReleaseAll();
        }
    }

    /** Whether a complete buffer still needs bytes before its ClientHello can be routed. */
    static boolean needsMore(Buffer data) {
        if (data.length() == 0) {
            return true;
        }
        if (data.getUnsignedByte(0) != 22) {
            return false;
        }
        if (data.length() < 5) {
            return true;
        }
        if (data.getUnsignedShort(3) > 16384) {
            return false;
        }
        try (TlsClientHello hello = new TlsClientHello()) {
            return !hello.append(data);
        } catch (RuntimeException malformed) {
            return false;
        }
    }

    /** The complete hello's normalized DNS name, or null for incomplete or malformed input. */
    static String serverName(Buffer data) {
        if (data.length() < 5 || data.getUnsignedByte(0) != 22 || data.getUnsignedShort(3) > 16384) {
            return null;
        }
        try (TlsClientHello hello = new TlsClientHello()) {
            if (!hello.append(data) || hello.hostname() == null) {
                return null;
            }
            String host = hello.hostname().toLowerCase(Locale.ROOT);
            if (host.endsWith(".")) {
                host = host.substring(0, host.length() - 1);
            }
            return !host.isEmpty() && host.chars().allMatch(c -> c == '.' || c == '-'
                    || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) ? host : null;
        } catch (RuntimeException malformed) {
            return null;
        }
    }
}
