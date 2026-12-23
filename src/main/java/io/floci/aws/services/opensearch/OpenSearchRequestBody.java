package io.floci.aws.services.opensearch;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.http.HttpServerRequest;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Reads the body of a request for a domain whole, which goes on to the domain's node in one piece. */
final class OpenSearchRequestBody {

    /** The largest body a request can carry, as the node's own {@code http.max_content_length} defaults to. */
    static final int MAX_BYTES = 100 * 1024 * 1024;

    private OpenSearchRequestBody() {
    }

    /**
     * Gives {@code whole} the body of {@code request}. One of more than {@code maxBytes} is answered as the node
     * answers it: 413, and the connection closed, the rest of the body unread.
     */
    static void read(HttpServerRequest request, int maxBytes, Consumer<Buffer> whole) {
        String declared = request.getHeader(HttpHeaders.CONTENT_LENGTH);
        if (declared != null && tooLarge(declared, maxBytes)) {
            refuseTooLarge(request);
            return;
        }
        Buffer body = Buffer.buffer();
        AtomicBoolean refused = new AtomicBoolean();
        request.handler(chunk -> {
            if (refused.get()) {
                return;
            }
            if (body.length() + chunk.length() > maxBytes) {
                refused.set(true);
                refuseTooLarge(request);
                return;
            }
            body.appendBuffer(chunk);
        });
        request.endHandler(end -> {
            if (!refused.get()) {
                whole.accept(body);
            }
        });
    }

    private static boolean tooLarge(String contentLength, int maxBytes) {
        try {
            return Long.parseLong(contentLength.trim()) > maxBytes;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static void refuseTooLarge(HttpServerRequest request) {
        request.response().setStatusCode(413).putHeader(HttpHeaders.CONNECTION, "close").end()
                .onComplete(sent -> request.connection().close());
    }
}
