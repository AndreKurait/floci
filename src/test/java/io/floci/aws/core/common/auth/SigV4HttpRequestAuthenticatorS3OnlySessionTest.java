package io.floci.aws.core.common.auth;

import io.floci.aws.core.common.Digests;
import io.floci.aws.testutil.AwsRequestSigner;
import io.floci.aws.testutil.S3OnlySessions;
import io.floci.aws.testutil.S3OnlySessions.Credential;
import io.vertx.core.MultiMap;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The authenticator Neptune's IAM database authentication, Lambda's web endpoint and the OpenSearch front verify a
 * request with takes the signing key for the caller. A session Floci minted for its backends' S3 calls signs none of
 * their requests: it is refused, while an ordinary key and role session authenticate.
 */
class SigV4HttpRequestAuthenticatorS3OnlySessionTest {

    private static final URI REQUEST = URI.create("https://db.example.local:8182/status");

    @Test
    void aRequestSignedWithAnS3OnlySessionIsRefusedAndAnOrdinaryOneAuthenticated() throws Exception {
        S3OnlySessions.Fixture fixture = S3OnlySessions.create();
        SigV4HttpRequestAuthenticator authenticator = new SigV4HttpRequestAuthenticator(fixture.iam());
        for (Credential credential : fixture.restricted()) {
            assertNull(authenticator.authenticate(request(credential), "neptune-db", "us-east-1"), credential.name());
        }
        for (Credential credential : fixture.ordinary()) {
            assertEquals(credential.accessKeyId(),
                    authenticator.authenticate(request(credential), "neptune-db", "us-east-1"), credential.name());
        }
    }

    private static SigV4HttpRequestAuthenticator.Request request(Credential credential) throws Exception {
        AwsRequestSigner signer = AwsRequestSigner.signedAs(credential.accessKeyId(), credential.secretAccessKey(),
                "neptune-db");
        if (credential.sessionToken() != null) {
            signer = signer.withSessionToken(credential.sessionToken());
        }
        MultiMap headers = MultiMap.caseInsensitiveMultiMap();
        headers.add("Host", REQUEST.getAuthority());
        for (Map.Entry<String, String> header : signer.headersFor("GET", REQUEST, Map.of(), new byte[0]).entrySet()) {
            headers.add(header.getKey(), header.getValue());
        }
        return new SigV4HttpRequestAuthenticator.Request("GET", REQUEST.getRawPath(), null, headers,
                MultiMap.caseInsensitiveMultiMap(), Digests.sha256Hex(new byte[0]));
    }
}
