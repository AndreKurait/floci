package io.floci.aws.services.kinesis;

import io.floci.aws.core.common.Base64Url;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The stream a cursor of Kinesis Data Streams reads, which a request carrying only the cursor names no other way: a
 * {@code GetRecords} gives its {@code ShardIterator} and a {@code ListShards} that pages on gives its {@code NextToken}
 * and no stream. IAM judges such a request on that stream, the one the service then serves, and not on a stream the
 * request does not name.
 *
 * <p>Both cursors are read as the service reads them, from the stream name that opens them, and are not checked for
 * more than that: a cursor that is no longer valid, or names a stream the caller's account does not hold, is refused
 * by the call itself.
 */
public final class KinesisCursors {

    private static final Pattern SEPARATOR = Pattern.compile(Pattern.quote("|"));

    private KinesisCursors() {
    }

    /**
     * The name of the stream the shard iterator {@code shardIterator} reads, as {@link KinesisService} encodes it
     * ({@code name|shardId|type|sequenceNumber|index[|timestamp]}); empty when it is not an iterator.
     */
    public static Optional<String> streamOfShardIterator(String shardIterator) {
        if (shardIterator == null) {
            return Optional.empty();
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(shardIterator);
        } catch (IllegalArgumentException notAnIterator) {
            return Optional.empty();
        }
        String[] parts = SEPARATOR.split(new String(decoded, StandardCharsets.UTF_8), -1);
        if (parts.length < 5 || parts[0].isBlank()) {
            return Optional.empty();
        }
        return Optional.of(parts[0]);
    }

    /**
     * The name of the stream the {@code ListShards} continuation {@code nextToken} pages on, as
     * {@link KinesisJsonHandler#encodeNextToken} encodes it ({@code scope|cursor|issuedAt}, whose scope names the
     * stream); empty when it is not one, or one of {@code ListStreams}, whose scope names no stream.
     */
    public static Optional<String> streamOfShardsToken(String nextToken) {
        if (nextToken == null) {
            return Optional.empty();
        }
        String decoded;
        try {
            decoded = Base64Url.decode(nextToken);
        } catch (IllegalArgumentException notAToken) {
            return Optional.empty();
        }
        int timestampSeparator = decoded.lastIndexOf('|');
        int cursorSeparator = decoded.lastIndexOf('|', timestampSeparator - 1);
        if (cursorSeparator < 1) {
            return Optional.empty();
        }
        String scope = decoded.substring(0, cursorSeparator);
        return scope.contains("|") ? Optional.empty() : Optional.of(scope);
    }
}
