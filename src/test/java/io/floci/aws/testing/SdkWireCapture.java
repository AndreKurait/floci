package io.floci.aws.testing;

import io.floci.aws.core.common.JacksonConfig;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Keeps the operation and the response body of each call of an SDK client, for a test that compares the JSON as it
 * was sent. The SDK reads the same body afterwards.
 */
public final class SdkWireCapture implements ExecutionInterceptor {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final List<Call> calls = new ArrayList<>();

    private record Call(String operation, byte[] response) {
    }

    /** The operations answered so far, in order. */
    public List<String> operations() {
        return calls.stream().map(Call::operation).toList();
    }

    @Override
    public Optional<InputStream> modifyHttpResponseContent(
            Context.ModifyHttpResponse context, ExecutionAttributes attributes) {
        try (InputStream input = context.responseBody().orElseGet(InputStream::nullInputStream)) {
            byte[] body = input.readAllBytes();
            calls.add(new Call(context.request().getClass().getSimpleName().replaceFirst("Request$", ""), body));
            return Optional.of(new ByteArrayInputStream(body));
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    /** The JSON body of the last response. */
    public JsonNode lastResponse() {
        return MAPPER.readTree(calls.getLast().response());
    }

    /** The JSON body of the last response of {@code operation}. */
    public JsonNode lastResponse(String operation) {
        return MAPPER.readTree(calls.reversed().stream().filter(call -> operation.equals(call.operation()))
                .findFirst().orElseThrow(() -> new AssertionError("No call of " + operation)).response());
    }
}
