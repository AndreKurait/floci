package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.AwsRequestSigner;
import io.floci.aws.testutil.S3OnlySessions;
import io.floci.aws.testutil.S3OnlySessions.Credential;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.net.URI;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An AWS_IAM method of API Gateway verifies a request's signature with the key's secret and takes the key for the
 * caller. A session Floci minted for its backends' S3 calls invokes no API: it is refused, while an ordinary key and
 * role session are authorized.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ExecuteApiSigV4AuthorizerS3OnlySessionTest {

    private static final URI REQUEST = URI.create("http://localhost:4566/execute-api/api1/test/iam");

    @Test
    void aRequestSignedWithAnS3OnlySessionIsRefusedAndAnOrdinaryOneAuthorized() throws Exception {
        S3OnlySessions.Fixture fixture = S3OnlySessions.create();
        RegionResolver regions = mock(RegionResolver.class);
        when(regions.getAccountId()).thenReturn(S3OnlySessions.ACCOUNT);
        ExecuteApiSigV4Authorizer authorizer = new ExecuteApiSigV4Authorizer(fixture.iam(), regions);
        for (Credential credential : fixture.restricted()) {
            assertFalse(authorizer.authorize("us-east-1", "GET", request(signed(credential)), new byte[0]).authorized(),
                    credential.name());
        }
        for (Credential credential : fixture.ordinary()) {
            assertTrue(authorizer.authorize("us-east-1", "GET", request(signed(credential)), new byte[0]).authorized(),
                    credential.name());
        }
    }

    /** The request as the authorizer reads it: its headers, no query, its path and the host it was signed for. */
    private static ExecuteApiSigV4Authorizer.Request request(Map<String, String> headers) {
        return new ExecuteApiSigV4Authorizer.Request(headers::get, name -> null, REQUEST.getRawQuery(),
                REQUEST.getRawPath(), headers.get("Host"));
    }

    private static Map<String, String> signed(Credential credential) throws Exception {
        AwsRequestSigner signer = AwsRequestSigner.signedAs(credential.accessKeyId(), credential.secretAccessKey(),
                "execute-api");
        if (credential.sessionToken() != null) {
            signer = signer.withSessionToken(credential.sessionToken());
        }
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.put("Host", REQUEST.getAuthority());
        headers.putAll(signer.headersFor("GET", REQUEST, Map.of(), new byte[0]));
        return headers;
    }
}
