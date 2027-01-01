package io.floci.aws.services.elbv2;

import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http2.Http2ConnectionDecoder;
import io.netty.handler.codec.http2.Http2ConnectionHandler;
import io.netty.handler.codec.http2.Http2Exception;
import io.netty.handler.codec.http2.Http2FrameListener;
import io.netty.handler.codec.http2.Http2FrameListenerDecorator;
import io.netty.handler.codec.http2.Http2Headers;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.net.impl.ConnectionBase;

import java.util.List;

/**
 * Lets an HTTP/2 request name its host both in {@code :authority} and in {@code Host}, once with the scheme's default
 * port and once without. RFC 9113 section 8.3.1 has a server refuse a {@code Host} that "identifies an entity that
 * differs from the entity in the ':authority' pseudo-header field", and {@code example.com} and
 * {@code example.com:443} are the same one under {@code https}. Vert.x compares the two without the scheme and resets
 * the stream, so {@code :authority} gets the spelling of {@code Host} before Vert.x sees it. Two different hosts or
 * ports stay as they are, and are still refused.
 * {@code ConnectionBase} is internal to Vert.x and is used only to reach Netty's decoder.
 */
final class ElbV2Http2Authority {

    private ElbV2Http2Authority() {
    }

    /** Starts with the first request on {@code connection}. An HTTP/1.x connection is left alone. */
    static void install(HttpConnection connection) {
        if (connection instanceof ConnectionBase base
                && base.channelHandlerContext().handler() instanceof Http2ConnectionHandler http2) {
            Http2ConnectionDecoder decoder = http2.decoder();
            decoder.frameListener(new Listener(decoder.frameListener()));
        }
    }

    static void align(Http2Headers headers) {
        List<CharSequence> hosts = headers.getAll(HttpHeaderNames.HOST);
        if (headers.authority() == null || headers.scheme() == null || hosts.size() != 1) {
            return;
        }
        String scheme = headers.scheme().toString();
        String host = hosts.getFirst().toString();
        if (withoutDefaultPort(host, scheme)
                .equalsIgnoreCase(withoutDefaultPort(headers.authority().toString(), scheme))) {
            headers.authority(host);
        }
    }

    private static String withoutDefaultPort(String authority, String scheme) {
        String port = "https".equalsIgnoreCase(scheme) ? ":443" : ":80";
        int separator = ElbV2HostHeader.portSeparator(authority);
        return separator > 0 && authority.substring(separator).equals(port)
                ? authority.substring(0, separator) : authority;
    }

    private static final class Listener extends Http2FrameListenerDecorator {

        private Listener(Http2FrameListener vertx) {
            super(vertx);
        }

        @Override
        public void onHeadersRead(ChannelHandlerContext ctx, int streamId, Http2Headers headers, int padding,
                                  boolean endOfStream) throws Http2Exception {
            align(headers);
            super.onHeadersRead(ctx, streamId, headers, padding, endOfStream);
        }

        @Override
        public void onHeadersRead(ChannelHandlerContext ctx, int streamId, Http2Headers headers, int streamDependency,
                                  short weight, boolean exclusive, int padding, boolean endOfStream)
                throws Http2Exception {
            align(headers);
            super.onHeadersRead(ctx, streamId, headers, streamDependency, weight, exclusive, padding, endOfStream);
        }
    }
}
