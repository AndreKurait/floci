package io.floci.aws.testing;

import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.http.ExecutableHttpRequest;
import software.amazon.awssdk.http.HttpExecuteRequest;
import software.amazon.awssdk.http.HttpExecuteResponse;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * An SDK transport that records every exchange it carries, below the SDK's unmarshalling, so a test
 * can read JSON fields the SDK model discards and save the whole tape beside its results. Each call
 * keeps the request line, target, headers and body and the response status, headers and body, both
 * bodies also Base64-encoded. Requests go over URLConnection with a 3 s connect and 10 s read timeout.
 */
public final class TapeHttpClient implements SdkHttpClient {

    /** One recorded exchange. */
    public record WireCall(String method, String path, String query, String operation,
                           Map<String, List<String>> requestHeaders, String requestBody, String requestBodyBase64,
                           int status, Map<String, List<String>> responseHeaders, String responseBody,
                           String responseBodyBase64) {}

    private final SdkHttpClient delegate = UrlConnectionHttpClient.builder()
            .connectionTimeout(Duration.ofSeconds(3)).socketTimeout(Duration.ofSeconds(10)).build();
    private final List<WireCall> calls = new ArrayList<>();

    public List<WireCall> calls() {
        return calls;
    }

    @Override
    public ExecutableHttpRequest prepareRequest(HttpExecuteRequest request) {
        ExecutableHttpRequest prepared = delegate.prepareRequest(request);
        return new ExecutableHttpRequest() {
            @Override
            public HttpExecuteResponse call() throws IOException {
                byte[] requestBytes = new byte[0];
                if (request.contentStreamProvider().isPresent()) {
                    try (InputStream body = request.contentStreamProvider().orElseThrow().newStream()) {
                        requestBytes = body.readAllBytes();
                    }
                }
                HttpExecuteResponse received = prepared.call();
                byte[] bytes = new byte[0];
                if (received.responseBody().isPresent()) {
                    try (AbortableInputStream body = received.responseBody().orElseThrow()) {
                        bytes = body.readAllBytes();
                    }
                }
                calls.add(new WireCall(request.httpRequest().method().name(), request.httpRequest().encodedPath(),
                        request.httpRequest().encodedQueryParameters().orElse(""),
                        request.httpRequest().firstMatchingHeader("X-Amz-Target").orElse(""),
                        request.httpRequest().headers(), new String(requestBytes, StandardCharsets.UTF_8),
                        Base64.getEncoder().encodeToString(requestBytes), received.httpResponse().statusCode(),
                        received.httpResponse().headers(), new String(bytes, StandardCharsets.UTF_8),
                        Base64.getEncoder().encodeToString(bytes)));
                return HttpExecuteResponse.builder().response(received.httpResponse())
                        .responseBody(AbortableInputStream.create(new ByteArrayInputStream(bytes))).build();
            }

            @Override
            public void abort() {
                prepared.abort();
            }
        };
    }

    @Override
    public void close() {
        delegate.close();
    }
}
