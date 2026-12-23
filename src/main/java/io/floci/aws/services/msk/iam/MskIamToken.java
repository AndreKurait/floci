package io.floci.aws.services.msk.iam;

import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.auth.SigV4Canonicalization;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Reads what an IAM client signs in with, the message of one of MSK's two SASL mechanisms, as the presigned
 * {@code kafka-cluster:Connect} request it stands for. {@code AWS_MSK_IAM} sends its parameters as JSON and signs the
 * broker's name (https://github.com/aws/aws-msk-iam-auth#details). {@code OAUTHBEARER} sends the presigned URL of
 * {@code kafka.<region>.amazonaws.com} as a bearer token, as AWS's signers for the other languages make it.
 */
final class MskIamToken {

    static final String AWS_MSK_IAM = "AWS_MSK_IAM";
    static final String OAUTHBEARER = "OAUTHBEARER";
    static final List<String> MECHANISMS = List.of(AWS_MSK_IAM, OAUTHBEARER);
    static final String VERSION = "2020_10_22";
    static final String SERVICE = "kafka-cluster";

    private static final String ACTION = "kafka-cluster:Connect";
    /** What a client signs at most, and AWS's own signers do. */
    private static final Duration MAX_EXPIRY = Duration.ofMinutes(15);
    private static final String BEARER = "auth=Bearer ";
    private static final char OAUTH_SEPARATOR = '\u0001';
    /** The parameters the JSON message carries, by the names they are signed under. */
    private static final List<String> SIGNED_PARAMETERS = List.of("Action", "X-Amz-Algorithm", "X-Amz-Credential",
            "X-Amz-Date", "X-Amz-Security-Token", "X-Amz-SignedHeaders", "X-Amz-Expires", "X-Amz-Signature");

    /** A presigned request: its raw query string, and the host it is signed for. */
    record Presigned(String rawQuery, String host) {
    }

    private MskIamToken() {
    }

    /**
     * The presigned request {@code message} stands for, or empty when it is not a message of {@code mechanism}, or
     * signed for a host other than the ones that stand for the cluster.
     *
     * @param brokerNames the names of the cluster's brokers, in lower case
     * @param region      the cluster's
     */
    static Optional<Presigned> read(String mechanism, ByteBuffer message, Set<String> brokerNames, String region,
                                    ObjectMapper mapper) {
        byte[] bytes = new byte[message.remaining()];
        message.get(bytes);
        return switch (mechanism) {
            case AWS_MSK_IAM -> readJson(bytes, mapper)
                    .filter(presigned -> brokerNames.contains(presigned.host().toLowerCase(Locale.ROOT)));
            case OAUTHBEARER -> readBearer(new String(bytes, StandardCharsets.UTF_8))
                    .filter(presigned -> regionHosts(region).contains(presigned.host()));
            default -> Optional.empty();
        };
    }

    /** What the presigned request has to be, for the signature check. */
    static SigV4RequestValidator.PresignedRequest expected(String host) {
        return new SigV4RequestValidator.PresignedRequest("GET", host, ACTION, SERVICE, MAX_EXPIRY);
    }

    private static Optional<Presigned> readJson(byte[] message, ObjectMapper mapper) {
        JsonNode document;
        try {
            document = mapper.readTree(message);
        } catch (JacksonException e) {
            return Optional.empty();
        }
        if (document == null || !document.isObject() || !VERSION.equals(value(document, "version"))) {
            return Optional.empty();
        }
        String host = value(document, "host");
        List<String> query = new ArrayList<>();
        for (String name : SIGNED_PARAMETERS) {
            String value = value(document, name.toLowerCase(Locale.ROOT));
            if (value != null) {
                query.add(name + "=" + SigV4Canonicalization.uriEncode(value));
            }
        }
        return host == null ? Optional.empty() : Optional.of(new Presigned(String.join("&", query), host));
    }

    private static String value(JsonNode document, String name) {
        JsonNode value = document.get(name);
        return value != null && value.isString() ? value.stringValue() : null;
    }

    /** RFC 7628's client message: a GS2 header, then {@code key=value} pairs, each ended by a 0x01. */
    private static Optional<Presigned> readBearer(String message) {
        String token = Arrays.stream(message.split(String.valueOf(OAUTH_SEPARATOR))).skip(1)
                .filter(pair -> pair.startsWith(BEARER)).map(pair -> pair.substring(BEARER.length()).strip())
                .findFirst().orElse(null);
        if (token == null) {
            return Optional.empty();
        }
        URI url;
        try {
            url = new URI(new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8));
        } catch (IllegalArgumentException | URISyntaxException e) {
            return Optional.empty();
        }
        if (url.getRawAuthority() == null || url.getRawQuery() == null) {
            return Optional.empty();
        }
        // The signers add the client's User-Agent once the URL is signed.
        String signed = Arrays.stream(url.getRawQuery().split("&"))
                .filter(parameter -> !parameter.startsWith("User-Agent=")).collect(Collectors.joining("&"));
        return Optional.of(new Presigned(signed, url.getRawAuthority()));
    }

    /** The host the signers sign for in {@code region}: with the commercial suffix in every partition. */
    private static Set<String> regionHosts(String region) {
        String host = "kafka." + region + ".";
        return Arrays.stream(new String[] {AwsRegions.dnsSuffixFor(region), AwsPartitions.commercial().dnsSuffix()})
                .map(host::concat).collect(Collectors.toSet());
    }
}
