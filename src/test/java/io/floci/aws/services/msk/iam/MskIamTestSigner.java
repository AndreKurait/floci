package io.floci.aws.services.msk.iam;

import software.amazon.awssdk.http.SdkHttpFullRequest;
import software.amazon.awssdk.http.SdkHttpMethod;
import software.amazon.awssdk.http.SdkHttpRequest;
import software.amazon.awssdk.http.auth.aws.signer.AwsV4FamilyHttpSigner;
import software.amazon.awssdk.http.auth.aws.signer.AwsV4HttpSigner;
import software.amazon.awssdk.http.auth.spi.signer.HttpSigner;
import software.amazon.awssdk.identity.spi.AwsCredentialsIdentity;
import software.amazon.awssdk.identity.spi.AwsSessionCredentialsIdentity;
import tools.jackson.databind.ObjectMapper;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** Makes what a client of an MSK cluster signs in with, signed by the AWS SDK as MSK's own client libraries do. */
public final class MskIamTestSigner {

    private String accessKeyId = "test";
    private String secretKey = "test";
    private String sessionToken;
    private String region = "us-east-1";
    private String service = "kafka-cluster";
    private String action = "kafka-cluster:Connect";
    private Duration expiry = Duration.ofMinutes(15);
    private Instant signedAt = Instant.now();

    public MskIamTestSigner credentials(String accessKeyId, String secretKey, String sessionToken) {
        this.accessKeyId = accessKeyId;
        this.secretKey = secretKey;
        this.sessionToken = sessionToken;
        return this;
    }

    String accessKeyId() {
        return accessKeyId;
    }

    MskIamTestSigner region(String region) {
        this.region = region;
        return this;
    }

    MskIamTestSigner service(String service) {
        this.service = service;
        return this;
    }

    MskIamTestSigner action(String action) {
        this.action = action;
        return this;
    }

    MskIamTestSigner expiry(Duration expiry) {
        this.expiry = expiry;
        return this;
    }

    MskIamTestSigner signedAt(Instant signedAt) {
        this.signedAt = signedAt;
        return this;
    }

    /** The message of the mechanism AWS_MSK_IAM, signed for the broker {@code host}. */
    ByteBuffer awsMskIam(String host) {
        Map<String, String> document = new TreeMap<>(Map.of("version", "2020_10_22", "host", host, "user-agent",
                "a client/1.0"));
        for (Map.Entry<String, List<String>> parameter : presign(host).rawQueryParameters().entrySet()) {
            document.put(parameter.getKey().toLowerCase(Locale.ROOT), parameter.getValue().getFirst());
        }
        return bytes(new ObjectMapper().writeValueAsString(document));
    }

    /** The message of the mechanism OAUTHBEARER, with a token signed for the Region's {@code kafka} endpoint. */
    ByteBuffer oauthBearer() {
        return bearer(token());
    }

    static ByteBuffer bearer(String token) {
        return bytes("n,,\u0001auth=Bearer " + token + "\u0001\u0001");
    }

    /** The token an OAUTHBEARER client is given by AWS's signers, which add their name once the URL is signed. */
    public String token() {
        return token("kafka." + region + ".amazonaws.com");
    }

    String token(String host) {
        String url = presign(host).getUri() + "&User-Agent=" + "aws-msk-iam-sasl-signer-python%2F1.0.2";
        return Base64.getUrlEncoder().withoutPadding().encodeToString(url.getBytes(StandardCharsets.UTF_8));
    }

    private SdkHttpRequest presign(String host) {
        SdkHttpFullRequest request = SdkHttpFullRequest.builder().method(SdkHttpMethod.GET).protocol("https")
                .host(host).encodedPath("/").putRawQueryParameter("Action", action).build();
        AwsCredentialsIdentity identity = sessionToken == null
                ? AwsCredentialsIdentity.create(accessKeyId, secretKey)
                : AwsSessionCredentialsIdentity.create(accessKeyId, secretKey, sessionToken);
        return AwsV4HttpSigner.create().sign(sign -> sign
                .identity(identity)
                .request(request)
                .putProperty(AwsV4HttpSigner.SERVICE_SIGNING_NAME, service)
                .putProperty(AwsV4HttpSigner.REGION_NAME, region)
                .putProperty(AwsV4HttpSigner.AUTH_LOCATION, AwsV4FamilyHttpSigner.AuthLocation.QUERY_STRING)
                .putProperty(AwsV4HttpSigner.EXPIRATION_DURATION, expiry)
                .putProperty(HttpSigner.SIGNING_CLOCK, Clock.fixed(signedAt, ZoneOffset.UTC))).request();
    }

    private static ByteBuffer bytes(String text) {
        return ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
    }
}
