package io.floci.aws.services.msk.iam;

import java.io.ByteArrayOutputStream;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The fields of a Kafka request or response, in the order they are on the wire, for the versions that use Kafka's
 * first encoding: big-endian numbers, and lengths of 2 bytes for strings and 4 for bytes and arrays. A definition
 * names the fields as Kafka's own message files do: {@code Name:type}, {@code Name:type[]} for an array of single
 * values and {@code Name[ fields ]} for one of structures. {@code @2+} or {@code @1-3} after a name limits the field
 * to those versions, and {@code ?} after a type, or before the bracket, lets it be null.
 *
 * <p>Reading is strict: a length that does not fit, a null where none may be, text that is not UTF-8 and bytes left
 * over are refused, so a message read here holds nothing that was not understood.
 */
final class KafkaSchema {

    /** A message that is not what its definition says. */
    static final class MalformedMessageException extends RuntimeException {
        MalformedMessageException(String message) {
            super(message);
        }
    }

    private enum Kind {
        BOOL, INT8, INT16, INT32, INT64, STRING, BYTES
    }

    /** How many more entries the arrays of a message being read may have, all of them together. */
    private static final class Allowance {
        private int left;

        Allowance(int entries) {
            this.left = entries;
        }

        void take(int entries) {
            if (entries > left) {
                throw new MalformedMessageException("The message lists more entries than are taken");
            }
            left -= entries;
        }
    }

    /**
     * One field, of the versions {@code since} to {@code until}: a single {@code kind}, or an array of it, or an array
     * of structures of {@code fields}, where that is not null.
     */
    private record Field(String name, int since, int until, Kind kind, boolean array, List<Field> fields,
                         boolean nullable) {
        boolean in(int version) {
            return version >= since && version <= until;
        }
    }

    private final List<Field> fields;

    private KafkaSchema(List<Field> fields) {
        this.fields = fields;
    }

    static KafkaSchema of(String definition) {
        String spaced = definition.replaceAll("\\[(?!])", "[ ").replaceAll("(?<!\\[)]", " ]").strip();
        Iterator<String> tokens = spaced.isEmpty() ? List.<String>of().iterator()
                : List.of(spaced.split("\\s+")).iterator();
        return new KafkaSchema(fields(tokens));
    }

    private static List<Field> fields(Iterator<String> tokens) {
        List<Field> fields = new ArrayList<>();
        while (tokens.hasNext()) {
            String token = tokens.next();
            if (token.equals("]")) {
                break;
            }
            fields.add(field(token, tokens));
        }
        return List.copyOf(fields);
    }

    private static Field field(String token, Iterator<String> tokens) {
        boolean structures = token.endsWith("[");
        int colon = token.indexOf(':');
        String type = structures ? "" : token.substring(colon + 1);
        String name = structures ? token.substring(0, token.length() - 1) : token.substring(0, colon);
        boolean nullable = (structures ? name : type).endsWith("?");
        name = name.replace("?", "");
        type = type.replace("?", "");
        int since = 0;
        int until = Integer.MAX_VALUE;
        int at = name.indexOf('@');
        if (at >= 0) {
            String versions = name.substring(at + 1);
            name = name.substring(0, at);
            if (versions.endsWith("+")) {
                since = Integer.parseInt(versions.substring(0, versions.length() - 1));
            } else {
                String[] range = versions.split("-");
                since = Integer.parseInt(range[0]);
                until = Integer.parseInt(range[1]);
            }
        }
        if (structures) {
            return new Field(name, since, until, null, true, fields(tokens), nullable);
        }
        boolean array = type.endsWith("[]");
        Kind kind = Kind.valueOf((array ? type.substring(0, type.length() - 2) : type).toUpperCase(Locale.ROOT));
        return new Field(name, since, until, kind, array, null, nullable);
    }

    /**
     * The message {@code in} holds from its position to its limit, by field name: numbers as the type of their size,
     * text as {@link String}, bytes as {@link ByteBuffer}, arrays as {@link List}.
     */
    Map<String, Object> read(ByteBuffer in, int version) {
        return read(in, version, Integer.MAX_VALUE);
    }

    /**
     * As {@link #read(ByteBuffer, int)}, for a message whose arrays have at most {@code maxEntries} entries between
     * them: an entry of a few bytes takes many times that once it is read.
     */
    Map<String, Object> read(ByteBuffer in, int version, int maxEntries) {
        Map<String, Object> message;
        try {
            message = readStructure(fields, in, version, new Allowance(maxEntries));
        } catch (BufferUnderflowException e) {
            throw new MalformedMessageException("The message ends inside a field");
        }
        if (in.hasRemaining()) {
            throw new MalformedMessageException(in.remaining() + " bytes are left over after the last field");
        }
        return message;
    }

    private static Map<String, Object> readStructure(List<Field> fields, ByteBuffer in, int version,
                                                     Allowance allowance) {
        Map<String, Object> structure = new LinkedHashMap<>();
        for (Field field : fields) {
            if (field.in(version)) {
                structure.put(field.name(), readField(field, in, version, allowance));
            }
        }
        return structure;
    }

    private static Object readField(Field field, ByteBuffer in, int version, Allowance allowance) {
        if (!field.array()) {
            return readValue(field, in);
        }
        int count = in.getInt();
        if (count == -1 && field.nullable()) {
            return null;
        }
        // Every entry takes a byte at least, so a count past what is left is refused before anything is made for it.
        if (count < 0 || count > in.remaining()) {
            throw new MalformedMessageException("An array of " + count + " entries does not fit: " + field.name());
        }
        allowance.take(count);
        List<Object> entries = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            entries.add(field.fields() != null ? readStructure(field.fields(), in, version, allowance)
                    : readValue(field, in));
        }
        return entries;
    }

    private static Object readValue(Field field, ByteBuffer in) {
        boolean nullable = field.nullable() && !field.array();
        return switch (field.kind()) {
            case BOOL -> in.get() != 0;
            case INT8 -> in.get();
            case INT16 -> in.getShort();
            case INT32 -> in.getInt();
            case INT64 -> in.getLong();
            case STRING -> readText(slice(in, in.getShort(), nullable, field));
            case BYTES -> slice(in, in.getInt(), nullable, field);
        };
    }

    private static ByteBuffer slice(ByteBuffer in, int length, boolean nullable, Field field) {
        if (length == -1 && nullable) {
            return null;
        }
        if (length < 0 || length > in.remaining()) {
            throw new MalformedMessageException("A length of " + length + " does not fit: " + field.name());
        }
        ByteBuffer slice = in.slice(in.position(), length);
        in.position(in.position() + length);
        return slice;
    }

    private static String readText(ByteBuffer bytes) {
        if (bytes == null) {
            return null;
        }
        try {
            // A decoder of its own reports what is not UTF-8, where a String would replace it.
            return StandardCharsets.UTF_8.newDecoder().decode(bytes).toString();
        } catch (CharacterCodingException e) {
            throw new MalformedMessageException("A string is not UTF-8");
        }
    }

    /**
     * Writes {@code message} as {@code version} has it. A field it does not have is written as null where it may be,
     * and otherwise as zero, false or empty.
     */
    void write(Map<String, Object> message, int version, ByteArrayOutputStream out) {
        writeStructure(fields, message, version, out);
    }

    private static void writeStructure(List<Field> fields, Map<?, ?> structure, int version,
                                       ByteArrayOutputStream out) {
        for (Field field : fields) {
            if (field.in(version)) {
                writeField(field, structure.get(field.name()), version, out);
            }
        }
    }

    private static void writeField(Field field, Object value, int version, ByteArrayOutputStream out) {
        if (!field.array()) {
            writeValue(field, value, out);
            return;
        }
        if (value == null) {
            writeNumber(field.nullable() ? -1 : 0, 4, out);
            return;
        }
        List<?> entries = (List<?>) value;
        writeNumber(entries.size(), 4, out);
        for (Object entry : entries) {
            if (field.fields() != null) {
                writeStructure(field.fields(), (Map<?, ?>) entry, version, out);
            } else {
                writeValue(field, entry, out);
            }
        }
    }

    private static void writeValue(Field field, Object value, ByteArrayOutputStream out) {
        switch (field.kind()) {
            case BOOL -> out.write(Boolean.TRUE.equals(value) ? 1 : 0);
            case INT8 -> writeNumber(number(value), 1, out);
            case INT16 -> writeNumber(number(value), 2, out);
            case INT32 -> writeNumber(number(value), 4, out);
            case INT64 -> writeNumber(number(value), 8, out);
            case STRING -> writeText((String) value, field.nullable() && !field.array(), out);
            case BYTES -> {
                ByteBuffer bytes = value == null ? null : ((ByteBuffer) value).duplicate();
                writeNumber(bytes != null ? bytes.remaining() : field.nullable() ? -1 : 0, 4, out);
                if (bytes != null) {
                    writeBytes(bytes, out);
                }
            }
        }
    }

    private static long number(Object value) {
        return value == null ? 0 : ((Number) value).longValue();
    }

    static void writeText(String value, boolean nullable, ByteArrayOutputStream out) {
        if (value == null) {
            writeNumber(nullable ? -1 : 0, 2, out);
            return;
        }
        byte[] text = value.getBytes(StandardCharsets.UTF_8);
        if (text.length > Short.MAX_VALUE) {
            throw new MalformedMessageException("A string is longer than Kafka carries");
        }
        writeNumber(text.length, 2, out);
        out.writeBytes(text);
    }

    private static void writeBytes(ByteBuffer bytes, ByteArrayOutputStream out) {
        if (bytes.hasArray()) {
            out.write(bytes.array(), bytes.arrayOffset() + bytes.position(), bytes.remaining());
        } else {
            byte[] copy = new byte[bytes.remaining()];
            bytes.get(copy);
            out.writeBytes(copy);
        }
    }

    static void writeNumber(long value, int size, ByteArrayOutputStream out) {
        for (int shift = (size - 1) * 8; shift >= 0; shift -= 8) {
            out.write((int) (value >>> shift));
        }
    }
}
