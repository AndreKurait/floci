package io.floci.aws.core.common;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/** The body of what GitHub or GitLab delivers to a webhook. It is read before its sender is known. */
public final class WebhookBody {

    /** "Payloads are capped at 25 MB" (GitHub), and GitLab.com has the same limit. */
    public static final int MAX_BYTES = 25 * 1024 * 1024;

    private WebhookBody() {
    }

    /** The text of {@code body}, or empty when it is larger than a provider delivers. No body is an empty text. */
    public static Optional<String> read(InputStream body) {
        try {
            byte[] bytes = body == null ? new byte[0] : body.readNBytes(MAX_BYTES + 1);
            return bytes.length > MAX_BYTES ? Optional.empty() : Optional.of(new String(bytes, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
