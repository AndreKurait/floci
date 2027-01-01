package io.floci.aws.core.common;

import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.impl.io.HttpRequestExecutor;
import org.apache.hc.core5.http.io.HttpClientConnection;
import org.apache.hc.core5.http.io.HttpResponseInformationCallback;
import org.apache.hc.core5.http.protocol.HttpContext;

import javax.net.ssl.SSLSession;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Objects;

/** Sends a request's forwarding headers through the relay when its connection leads to Floci itself. */
public final class RelayingRequestExecutor extends HttpRequestExecutor {

    private final ForwardedHeaderRelay relay;

    public RelayingRequestExecutor(ForwardedHeaderRelay relay) {
        this.relay = Objects.requireNonNull(relay);
    }

    @Override
    public ClassicHttpResponse execute(ClassicHttpRequest request, HttpClientConnection connection,
                                       HttpResponseInformationCallback informationCallback, HttpContext context)
            throws IOException, HttpException {
        SSLSession tls = connection.getSSLSession();
        if (connection.getRemoteAddress() instanceof InetSocketAddress remote && relay.reaches(
                remote.getAddress(), remote.getPort(),
                tls == null ? null : Objects.requireNonNullElse(tls.getPeerHost(), ""))) {
            for (Header header : request.getHeaders()) {
                if (relay.carries(header.getName())) {
                    request.removeHeader(header);
                    request.addHeader(ForwardedHeaderRelay.HEADER,
                            relay.carried(header.getName(), header.getValue()));
                }
            }
        }
        return super.execute(request, connection, informationCallback, context);
    }
}
