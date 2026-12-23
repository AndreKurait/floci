package io.floci.aws.services.neptune.proxy;

import software.amazon.awssdk.http.SdkHttpFullRequest;
import software.amazon.awssdk.http.SdkHttpMethod;
import software.amazon.awssdk.http.SdkHttpRequest;
import software.amazon.awssdk.http.auth.aws.signer.AwsV4HttpSigner;
import software.amazon.awssdk.http.auth.spi.signer.HttpSigner;
import software.amazon.awssdk.identity.spi.AwsCredentialsIdentity;
import software.amazon.awssdk.identity.spi.AwsSessionCredentialsIdentity;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Signs a request to a Neptune cluster with the AWS SDK's SigV4 signer, as a Neptune client does. */
public final class NeptuneTestSigner {

    private String accessKeyId = "test";
    private String secretKey = "test";
    private String sessionToken;
    private String region = "us-east-1";
    private String service = "neptune-db";
    private Instant signedAt = Instant.now();

    public NeptuneTestSigner credentials(String accessKeyId, String secretKey, String sessionToken) {
        this.accessKeyId = accessKeyId;
        this.secretKey = secretKey;
        this.sessionToken = sessionToken;
        return this;
    }

    public NeptuneTestSigner region(String region) {
        this.region = region;
        return this;
    }

    public NeptuneTestSigner service(String service) {
        this.service = service;
        return this;
    }

    public NeptuneTestSigner signedAt(Instant signedAt) {
        this.signedAt = signedAt;
        return this;
    }

    /**
     * The headers to send a request to {@code host} with, {@code Host} first, signed over {@code body} (empty for
     * none) and every other header the signer adds.
     */
    public Map<String, String> sign(String method, String host, String pathAndQuery, byte[] body) {
        SdkHttpFullRequest.Builder builder = SdkHttpFullRequest.builder()
                .method(SdkHttpMethod.fromValue(method))
                .uri(URI.create("http://" + host + pathAndQuery));
        if (body != null && body.length > 0) {
            builder.contentStreamProvider(() -> new ByteArrayInputStream(body));
        }
        AwsCredentialsIdentity identity = sessionToken == null
                ? AwsCredentialsIdentity.create(accessKeyId, secretKey)
                : AwsSessionCredentialsIdentity.create(accessKeyId, secretKey, sessionToken);
        SdkHttpRequest signed = AwsV4HttpSigner.create().sign(request -> request
                .identity(identity)
                .request(builder.build())
                .payload(body == null || body.length == 0 ? null : () -> new ByteArrayInputStream(body))
                .putProperty(AwsV4HttpSigner.SERVICE_SIGNING_NAME, service)
                .putProperty(AwsV4HttpSigner.REGION_NAME, region)
                .putProperty(AwsV4HttpSigner.PAYLOAD_SIGNING_ENABLED, true)
                .putProperty(HttpSigner.SIGNING_CLOCK, Clock.fixed(signedAt, ZoneOffset.UTC))).request();
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Host", host);
        signed.headers().forEach((name, values) -> {
            if (!"Host".equalsIgnoreCase(name)) {
                headers.put(name, String.join(",", values));
            }
        });
        return headers;
    }

    /** {@link #sign}'s headers as HTTP header lines. */
    public static List<String> lines(Map<String, String> headers) {
        List<String> lines = new ArrayList<>();
        headers.forEach((name, value) -> lines.add(name + ": " + value));
        return lines;
    }
}
