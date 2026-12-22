package io.floci.aws.testing;

import io.floci.aws.core.common.JacksonConfig;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.SdkPojo;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttribute;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Records every exchange an SDK client sends to the Floci instance under test, as the receipt a
 * qualification test saves beside its results: for each request its operation, method, URI,
 * headers (without credentials), modeled input and Base64 body, and for its response the status,
 * headers, Base64 body and modeled output or error, with the wall-clock instants the request left
 * and its response arrived. Each request must go over plain HTTP to an accepted host, and each
 * body must fit the byte limit. The response body is read once and handed back to the SDK unchanged.
 *
 * <p>{@link #save} writes the receipt and then fails when nothing was sent or when an attempted
 * exchange never received its response, so a lost reply cannot pass as a completed one.
 */
public final class SdkWireCapture implements ExecutionInterceptor {

    private static final ExecutionAttribute<Integer> ID = new ExecutionAttribute<>("floci-sdk-wire-capture-id");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final List<Map<String, Object>> calls = new ArrayList<>();
    private final int byteLimit;
    private Predicate<URI> accepted = uri -> "localhost".equals(uri.getHost());
    private Runnable budget = () -> { };
    private Supplier<?> instant;

    /** A capture that fails a request or response whose body exceeds {@code byteLimit} bytes. */
    public SdkWireCapture(int byteLimit) {
        this.byteLimit = byteLimit;
    }

    /** Accepts requests to any of {@code allowed} instead of {@code localhost} only. */
    public SdkWireCapture hosts(String... allowed) {
        Set<String> hosts = Set.of(allowed);
        return accepts(uri -> hosts.contains(uri.getHost()));
    }

    /** Accepts requests whose URI satisfies {@code target} instead of those to {@code localhost} only. */
    public SdkWireCapture accepts(Predicate<URI> target) {
        accepted = target;
        return this;
    }

    /** Runs {@code check} before each request is recorded, to bound how many a test may send. */
    public SdkWireCapture budget(Runnable check) {
        budget = check;
        return this;
    }

    /** Fails the request that would make the capture hold {@code maxCalls} exchanges. */
    public SdkWireCapture limit(int maxCalls) {
        return budget(() -> assertTrue(calls.size() < maxCalls));
    }

    /** Stamps each request with {@code clock}'s reading, as {@code manualInstant}. */
    public SdkWireCapture instant(Supplier<?> clock) {
        instant = clock;
        return this;
    }

    public List<Map<String, Object>> calls() {
        return calls;
    }

    @Override
    public void beforeTransmission(Context.BeforeTransmission context, ExecutionAttributes attributes) {
        URI uri = context.httpRequest().getUri();
        assertTrue(accepted.test(uri), "Captured request must target the Floci instance under test: " + uri);
        assertEquals("http", uri.getScheme());
        budget.run();
        int id = calls.size();
        attributes.putAttribute(ID, id);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("index", id);
        row.put("requestAt", Instant.now().toString());
        if (instant != null) {
            row.put("manualInstant", instant.get().toString());
        }
        row.put("operation", context.request().getClass().getSimpleName().replaceFirst("Request$", ""));
        row.put("method", context.httpRequest().method().name());
        row.put("uri", uri.toString());
        row.put("requestModel", model(context.request()));
        Map<String, List<String>> headers = new LinkedHashMap<>(context.httpRequest().headers());
        headers.keySet().removeIf(name -> name.equalsIgnoreCase("authorization")
                || name.equalsIgnoreCase("x-amz-security-token"));
        row.put("requestHeaders", headers);
        row.put("requestBodyAvailable", context.requestBody().isPresent());
        try (InputStream input = context.requestBody().isPresent()
                ? context.requestBody().orElseThrow().contentStreamProvider().newStream() : InputStream.nullInputStream()) {
            row.put("requestBase64", encode(input));
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
        calls.add(row);
    }

    @Override
    public Optional<InputStream> modifyHttpResponseContent(
            Context.ModifyHttpResponse context, ExecutionAttributes attributes) {
        Map<String, Object> row = calls.get(attributes.getAttribute(ID));
        row.put("responseAt", Instant.now().toString());
        row.put("status", context.httpResponse().statusCode());
        row.put("responseHeaders", context.httpResponse().headers());
        try (InputStream input = context.responseBody().orElseGet(InputStream::nullInputStream)) {
            String encoded = encode(input);
            row.put("responseBase64", encoded);
            return Optional.of(new ByteArrayInputStream(Base64.getDecoder().decode(encoded)));
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    @Override
    public void afterExecution(Context.AfterExecution context, ExecutionAttributes attributes) {
        calls.get(attributes.getAttribute(ID)).put("responseModel", model(context.response()));
    }

    @Override
    public void onExecutionFailure(Context.FailedExecution context, ExecutionAttributes attributes) {
        Integer id = attributes.getAttribute(ID);
        if (id == null) {
            return;
        }
        Map<String, Object> row = calls.get(id);
        row.put("exceptionType", context.exception().getClass().getName());
        if (context.exception() instanceof AwsServiceException failure) {
            row.put("errorCode", failure.awsErrorDetails().errorCode());
            row.put("errorMessage", failure.awsErrorDetails().errorMessage());
            row.put("errorStatus", failure.statusCode());
        }
    }

    /** The JSON body of the last response captured. */
    public JsonNode lastResponse() {
        return MAPPER.readTree(Base64.getDecoder().decode((String) calls.getLast().get("responseBase64")));
    }

    /** The JSON body of the last response captured for {@code operation}. */
    public JsonNode lastResponse(String operation) {
        for (int index = calls.size() - 1; index >= 0; index--) {
            Map<String, Object> call = calls.get(index);
            if (operation.equals(call.get("operation"))) {
                return MAPPER.readTree(Base64.getDecoder().decode((String) call.get("responseBase64")));
            }
        }
        throw new AssertionError("No captured operation " + operation);
    }

    /**
     * Writes {@code document} with the captured {@code calls} to {@code file}, then fails unless at
     * least one exchange was sent and every one of them received its response.
     */
    public void save(Path file, Map<String, Object> document) {
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Map<String, Object> receipt = new LinkedHashMap<>(document);
            receipt.put("calls", calls);
            MAPPER.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), receipt);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
        assertFalse(calls.isEmpty());
        assertTrue(calls.stream().allMatch(row -> row.containsKey("responseBase64")),
                "Every attempted exchange must retain its response or fail qualification");
    }

    private String encode(InputStream stream) throws IOException {
        byte[] bytes = stream.readNBytes(byteLimit + 1);
        assertTrue(bytes.length <= byteLimit, "Wire capture byte limit");
        return Base64.getEncoder().encodeToString(bytes);
    }

    /** {@code value} as plain maps, lists and scalars: SDK models by member name, bytes as Base64. */
    public static Object model(Object value) {
        if (value instanceof SdkPojo pojo) {
            Map<String, Object> fields = new LinkedHashMap<>();
            pojo.sdkFields().forEach(field -> {
                Object member = field.getValueOrDefault(pojo);
                if (member != null) {
                    fields.put(field.memberName(), model(member));
                }
            });
            return fields;
        }
        if (value instanceof List<?> list) {
            return list.stream().map(SdkWireCapture::model).toList();
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> fields = new LinkedHashMap<>();
            map.forEach((key, member) -> fields.put(key.toString(), model(member)));
            return fields;
        }
        if (value instanceof SdkBytes bytes) {
            return Base64.getEncoder().encodeToString(bytes.asByteArray());
        }
        if (value instanceof String || value instanceof Number || value instanceof Boolean) {
            return value;
        }
        return value.toString();
    }
}
