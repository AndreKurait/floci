package io.floci.aws.services.ssm;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CallerCallAuthorizer;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testutil.AwsRequestSigner;
import io.floci.aws.testutil.S3OnlySessions;
import io.floci.aws.testutil.S3OnlySessions.Credential;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * The SSM agent's control channel verifies a request's signature with the key's secret and takes the key for the
 * agent's identity. A session Floci minted for its backends' S3 calls opens no channel: it is refused as a signing
 * credential IAM does not know, while an ordinary key and role session verify.
 */
class SsmChannelAuthenticationS3OnlySessionTest {

    private static final URI CHANNEL = URI.create(
            "https://ssmmessages.us-east-1.amazonaws.com/v1/control-channel/i-0123456789abcdef0");
    private static final byte[] BODY = "{\"MessageSchemaVersion\":\"1.0\"}".getBytes(StandardCharsets.UTF_8);

    @Test
    void aChannelSignedWithAnS3OnlySessionIsRefusedAndAnOrdinaryOneVerifies() throws Exception {
        S3OnlySessions.Fixture fixture = S3OnlySessions.create();
        SsmChannelAuthentication authentication = new SsmChannelAuthentication(fixture.iam(),
                mock(RegionResolver.class), mock(CallerCallAuthorizer.class), Clock.systemUTC(),
                mock(Ec2Service.class));
        for (Credential credential : fixture.restricted()) {
            Map<String, String> headers = signed(credential);
            assertThrows(AwsException.class, () -> authentication.verify("POST", CHANNEL, headers::get,
                    name -> null, BODY, "192.0.2.1", true), credential.name());
        }
        for (Credential credential : fixture.ordinary()) {
            Map<String, String> headers = signed(credential);
            assertEquals(S3OnlySessions.ACCOUNT, authentication.verify("POST", CHANNEL, headers::get, name -> null,
                    BODY, "192.0.2.1", true).account(), credential.name());
        }
    }

    private static Map<String, String> signed(Credential credential) throws Exception {
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.put("Content-Type", "application/json");
        headers.put("Content-Length", Integer.toString(BODY.length));
        AwsRequestSigner signer = AwsRequestSigner.signedAs(credential.accessKeyId(), credential.secretAccessKey(),
                "ssmmessages");
        if (credential.sessionToken() != null) {
            signer = signer.withSessionToken(credential.sessionToken());
        }
        headers.putAll(signer.headersFor("POST", CHANNEL, Map.of("content-type", "application/json",
                "content-length", Integer.toString(BODY.length)), BODY));
        return headers;
    }
}
