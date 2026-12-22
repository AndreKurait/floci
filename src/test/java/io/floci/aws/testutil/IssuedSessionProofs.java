package io.floci.aws.testutil;

import io.floci.aws.core.common.auth.SigV4RequestValidator;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Map;

/** What a service that received a SigV4 request posts to {@code /_floci/iam/issued-sessions/verify} about its signer. */
public final class IssuedSessionProofs {

    private static final DateTimeFormatter AMZ_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private IssuedSessionProofs() {
    }

    /** The proof of a request {@code credentials} signed now. */
    public static Map<String, String> signedBy(AwsSessionCredentials credentials, String correlationId) throws Exception {
        String time = AMZ_DATE.format(Instant.now());
        String date = time.substring(0, 8);
        String stringToSign = "AWS4-HMAC-SHA256\n" + time + "\n" + date
                + "/us-east-1/ExampleService/aws4_request\n" + "a".repeat(64);
        String signature = SigV4RequestValidator.hexEncode(SigV4RequestValidator.hmacSha256(
                SigV4RequestValidator.deriveSigningKey(credentials.secretAccessKey(), date,
                        "us-east-1", "ExampleService"), stringToSign));
        return Map.of("correlationId", correlationId, "accessKeyId", credentials.accessKeyId(),
                "sessionToken", credentials.sessionToken(), "stringToSign", stringToSign, "signature", signature);
    }
}
