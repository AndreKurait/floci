package io.floci.aws.services.cloudwatch.logs;

import com.google.protobuf.ByteString;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.DescriptorValidationException;
import com.google.protobuf.Descriptors.EnumValueDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.util.JsonFormat;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.OtlpProtos;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads the log events of an OpenTelemetry logs request, one for each log record. AWS documents no form an event is
 * stored in: it is a JSON object with the record's fields and the {@code resource} and {@code scope} it came under,
 * each by its name in OTLP's JSON encoding and only where the request sets it, attributes as an object by their key,
 * trace and span ID in hexadecimal. An event is of the record's {@code timeUnixNano}, the {@code observedTimeUnixNano}
 * of one without, or of {@code now}.
 */
final class OtlpLogEvents {

    /** "Each unique resource and corresponding scope should not exceed 16 KB of size." */
    private static final int MAX_RESOURCE_BYTES = 16 * 1024;
    private static final long NANOSECONDS = 1_000_000;
    private static final Set<String> IDENTIFIERS = Set.of("traceId", "spanId");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private static final Descriptor REQUEST;
    private static final FieldDescriptor RESOURCE_LOGS;
    private static final FieldDescriptor RESOURCE;
    private static final FieldDescriptor SCOPE_LOGS;
    private static final FieldDescriptor SCOPE;
    private static final FieldDescriptor RECORDS;
    private static final FieldDescriptor TIME;
    private static final FieldDescriptor OBSERVED_TIME;
    private static final Descriptor ANY_VALUE;
    private static final Descriptor KEY_VALUE;
    private static final Descriptor KEY_VALUES;
    private static final Descriptor ARRAY;

    static {
        try {
            FileDescriptor common = OtlpProtos.file("opentelemetry/proto/common/v1/common.proto");
            FileDescriptor resource = OtlpProtos.file("opentelemetry/proto/resource/v1/resource.proto", common);
            FileDescriptor logs = OtlpProtos.file("opentelemetry/proto/logs/v1/logs.proto", common, resource);
            FileDescriptor service = OtlpProtos.file("opentelemetry/proto/collector/logs/v1/logs_service.proto", common,
                    resource, logs);
            REQUEST = service.findMessageTypeByName("ExportLogsServiceRequest");
            RESOURCE_LOGS = REQUEST.findFieldByName("resource_logs");
            RESOURCE = RESOURCE_LOGS.getMessageType().findFieldByName("resource");
            SCOPE_LOGS = RESOURCE_LOGS.getMessageType().findFieldByName("scope_logs");
            SCOPE = SCOPE_LOGS.getMessageType().findFieldByName("scope");
            RECORDS = SCOPE_LOGS.getMessageType().findFieldByName("log_records");
            TIME = RECORDS.getMessageType().findFieldByName("time_unix_nano");
            OBSERVED_TIME = RECORDS.getMessageType().findFieldByName("observed_time_unix_nano");
            ANY_VALUE = common.findMessageTypeByName("AnyValue");
            KEY_VALUE = common.findMessageTypeByName("KeyValue");
            KEY_VALUES = common.findMessageTypeByName("KeyValueList");
            ARRAY = common.findMessageTypeByName("ArrayValue");
        } catch (DescriptorValidationException | IOException e) {
            throw new IllegalStateException("Failed to load OTLP proto descriptors", e);
        }
    }

    private OtlpLogEvents() {
    }

    /** Adds the events of {@code body}, an {@code ExportLogsServiceRequest} in OTLP's JSON or protobuf encoding. */
    static void read(byte[] body, boolean json, long now, HttpLogBatch batch) {
        DynamicMessage request;
        try {
            request = json ? decodeJson(body) : DynamicMessage.parseFrom(REQUEST, body);
        } catch (InvalidProtocolBufferException | JacksonException | IllegalArgumentException e) {
            throw HttpLogBatch.invalid("The request body is no OpenTelemetry logs request.");
        }
        for (DynamicMessage resourceLogs : messages(request, RESOURCE_LOGS)) {
            for (DynamicMessage scopeLogs : messages(resourceLogs, SCOPE_LOGS)) {
                ObjectNode source = NODES.objectNode();
                put(source, RESOURCE, resourceLogs);
                put(source, SCOPE, scopeLogs);
                if (MAPPER.writeValueAsString(source).getBytes(StandardCharsets.UTF_8).length > MAX_RESOURCE_BYTES) {
                    throw HttpLogBatch.invalid("A resource and its scope exceed the maximum size of "
                            + MAX_RESOURCE_BYTES + " bytes.");
                }
                for (DynamicMessage record : messages(scopeLogs, RECORDS)) {
                    batch.add(milliseconds(record, now),
                            MAPPER.writeValueAsString(source.deepCopy().setAll(object(record))));
                }
            }
        }
    }

    /** OTLP's JSON encoding is protobuf's, but for trace and span ID, which are hexadecimal in it. */
    private static DynamicMessage decodeJson(byte[] body) throws InvalidProtocolBufferException {
        JsonNode root = MAPPER.readTree(body);
        if (root == null || !root.isObject()) {
            throw new InvalidProtocolBufferException("No JSON object");
        }
        for (JsonNode resourceLogs : root.path("resourceLogs")) {
            for (JsonNode scopeLogs : resourceLogs.path("scopeLogs")) {
                for (JsonNode record : scopeLogs.path("logRecords")) {
                    if (record instanceof ObjectNode fields) {
                        IDENTIFIERS.stream().filter(name -> fields.path(name).isString())
                                .forEach(name -> fields.put(name, Base64.getEncoder().encodeToString(
                                        HexFormat.of().parseHex(fields.path(name).stringValue("")))));
                    }
                }
            }
        }
        DynamicMessage.Builder request = DynamicMessage.newBuilder(REQUEST);
        JsonFormat.parser().ignoringUnknownFields().merge(MAPPER.writeValueAsString(root), request);
        return request.build();
    }

    private static long milliseconds(DynamicMessage record, long now) {
        long time = (Long) record.getField(TIME);
        long nanoseconds = time != 0 ? time : (Long) record.getField(OBSERVED_TIME);
        return nanoseconds == 0 ? now : Long.divideUnsigned(nanoseconds, NANOSECONDS);
    }

    private static void put(ObjectNode node, FieldDescriptor field, DynamicMessage message) {
        if (message.hasField(field)) {
            node.set(field.getJsonName(), object((DynamicMessage) message.getField(field)));
        }
    }

    /** The fields {@code message} sets, by their name in protobuf's JSON encoding. */
    private static ObjectNode object(DynamicMessage message) {
        ObjectNode object = NODES.objectNode();
        for (Map.Entry<FieldDescriptor, Object> set : message.getAllFields().entrySet()) {
            FieldDescriptor field = set.getKey();
            object.set(field.getJsonName(), !field.isRepeated() ? value(field, set.getValue())
                    : field.getJavaType() == FieldDescriptor.JavaType.MESSAGE
                            && KEY_VALUE.equals(field.getMessageType()) ? attributes(message, field)
                    : array(message, field));
        }
        return object;
    }

    private static JsonNode value(FieldDescriptor field, Object value) {
        return switch (value) {
            case DynamicMessage message when ANY_VALUE.equals(message.getDescriptorForType()) -> anyValue(message);
            case DynamicMessage message -> object(message);
            case EnumValueDescriptor constant -> NODES.numberNode(constant.getNumber());
            case ByteString bytes -> NODES.stringNode(IDENTIFIERS.contains(field.getJsonName())
                    ? HexFormat.of().formatHex(bytes.toByteArray())
                    : Base64.getEncoder().encodeToString(bytes.toByteArray()));
            case String text -> NODES.stringNode(text);
            case Boolean flag -> NODES.booleanNode(flag);
            case Double number -> Double.isFinite(number) ? NODES.numberNode(number)
                    : NODES.stringNode(number.toString());
            case Long number -> NODES.numberNode(number);
            case Integer number -> NODES.numberNode(Integer.toUnsignedLong(number));
            default -> throw new IllegalStateException("No JSON for " + field.getFullName());
        };
    }

    /** The one value an {@code AnyValue} gives, null for one that gives none. */
    private static JsonNode anyValue(DynamicMessage message) {
        for (Map.Entry<FieldDescriptor, Object> set : message.getAllFields().entrySet()) {
            FieldDescriptor field = set.getKey();
            if (set.getValue() instanceof DynamicMessage held) {
                return KEY_VALUES.equals(held.getDescriptorForType())
                        ? attributes(held, KEY_VALUES.findFieldByName("values"))
                        : array(held, ARRAY.findFieldByName("values"));
            }
            return value(field, set.getValue());
        }
        return NODES.nullNode();
    }

    private static ObjectNode attributes(DynamicMessage message, FieldDescriptor pairs) {
        ObjectNode attributes = NODES.objectNode();
        for (DynamicMessage pair : messages(message, pairs)) {
            attributes.set((String) pair.getField(KEY_VALUE.findFieldByName("key")),
                    anyValue((DynamicMessage) pair.getField(KEY_VALUE.findFieldByName("value"))));
        }
        return attributes;
    }

    private static ArrayNode array(DynamicMessage message, FieldDescriptor field) {
        ArrayNode array = NODES.arrayNode();
        ((List<?>) message.getField(field)).forEach(element -> array.add(value(field, element)));
        return array;
    }

    private static List<DynamicMessage> messages(DynamicMessage message, FieldDescriptor field) {
        return ((List<?>) message.getField(field)).stream().map(DynamicMessage.class::cast).toList();
    }
}
