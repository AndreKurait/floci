package io.floci.aws.services.rds.container;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

/**
 * The text a snapshot stores of a {@code pg_dumpall}. A dump that is not all UTF-8 has a replacement character for
 * what is not, and a comment on a first line of its own that lists the bytes each of them stands for. That comment is
 * all a restore that does not know it sees besides, so it restores the text with the replacement characters.
 */
final class PostgresDumpText {

    private static final String BYTES_COMMENT = "-- Floci: the bytes of each replacement character: ";
    private static final char REPLACEMENT = '\uFFFD';

    private PostgresDumpText() {
    }

    static String of(byte[] dump) {
        String text = new String(dump, StandardCharsets.UTF_8);
        if (text.indexOf(REPLACEMENT) < 0) {
            return text;
        }
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder();
        ByteBuffer bytes = ByteBuffer.wrap(dump);
        CharBuffer characters = CharBuffer.allocate(dump.length);
        StringBuilder comment = new StringBuilder(BYTES_COMMENT);
        boolean allUtf8 = true;
        while (true) {
            int from = characters.position();
            CoderResult result = decoder.decode(bytes, characters, true);
            for (int i = from; i < characters.position(); i++) {
                if (characters.get(i) == REPLACEMENT) {
                    comment.append("efbfbd ");
                }
            }
            if (result.isUnderflow()) {
                break;
            }
            allUtf8 = false;
            comment.append(HexFormat.of().formatHex(dump, bytes.position(), bytes.position() + result.length()))
                    .append(' ');
            bytes.position(bytes.position() + result.length());
            characters.put(REPLACEMENT);
        }
        return allUtf8 ? text : comment.append('\n').append(characters.flip()).toString();
    }

    static byte[] bytes(String text) {
        if (!text.startsWith(BYTES_COMMENT)) {
            return text.getBytes(StandardCharsets.UTF_8);
        }
        int commentEnd = text.indexOf('\n');
        ByteArrayOutputStream dump = new ByteArrayOutputStream(text.length());
        int from = commentEnd + 1;
        for (String replaced : text.substring(BYTES_COMMENT.length(), commentEnd).split(" ")) {
            int replacement = text.indexOf(REPLACEMENT, from);
            dump.writeBytes(text.substring(from, replacement).getBytes(StandardCharsets.UTF_8));
            dump.writeBytes(HexFormat.of().parseHex(replaced));
            from = replacement + 1;
        }
        dump.writeBytes(text.substring(from).getBytes(StandardCharsets.UTF_8));
        return dump.toByteArray();
    }
}
