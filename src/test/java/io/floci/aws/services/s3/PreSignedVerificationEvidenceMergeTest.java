package io.floci.aws.services.s3;

import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.IamServiceTestHelper;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class PreSignedVerificationEvidenceMergeTest {
    @ParameterizedTest
    @ValueSource(strings = {"valid", "invalid-signature", "unsigned-header", "expired", "disabled",
            "missing-algorithm", "preflight", "unknown-key"})
    void onlySuccessfulCryptographicValidationPublishesEvidenceAndStaleEvidenceIsCleared(String mode) throws Exception {
        String accessKey = "AKIDOBSERVATION";
        String secret = "test-observation-secret";
        String date = "20261208";
        String amzDate = date + "T000000Z";
        String scope = date + "/us-east-1/s3/aws4_request";
        PreSignedUrlGenerator generator = mock(PreSignedUrlGenerator.class);
        S3Service s3 = mock(S3Service.class);
        IamService iam = IamServiceTestHelper.iamServiceWithAccessKey(accessKey, secret);
        ResourceInfo resource = mock(ResourceInfo.class);
        when(resource.getResourceClass()).thenAnswer(call -> S3Controller.class);
        when(s3.isAuthEnforced()).thenReturn(!"disabled".equals(mode));
        when(generator.isExpired(amzDate, 300)).thenReturn("expired".equals(mode));
        PreSignedUrlFilter filter = new PreSignedUrlFilter(generator, s3, iam, null, resource);
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        UriInfo uri = mock(UriInfo.class);
        MultivaluedHashMap<String, String> query = new MultivaluedHashMap<>();
        query.putSingle("X-Amz-Algorithm", "AWS4-HMAC-SHA256");
        query.putSingle("X-Amz-Credential", accessKey + "/" + scope);
        query.putSingle("X-Amz-Date", amzDate);
        query.putSingle("X-Amz-Expires", "300");
        query.putSingle("X-Amz-SignedHeaders", "host");
        String canonical = S3PresignedCanonicalRequest.build("GET", "/bucket/key",
                PreSignedUrlFilter.buildCanonicalQueryString(query), "host", header -> "localhost:4566",
                "UNSIGNED-PAYLOAD");
        String signature = SigV4RequestValidator.hexEncode(SigV4RequestValidator.hmacSha256(
                SigV4RequestValidator.deriveSigningKey(secret, date, "us-east-1", "s3"),
                S3PresignedCanonicalRequest.stringToSign(amzDate, scope, canonical)));
        query.putSingle("X-Amz-Signature", "invalid-signature".equals(mode) ? "invalid" : signature);
        if ("missing-algorithm".equals(mode)) {
            query.remove("X-Amz-Algorithm");
        }
        if ("unknown-key".equals(mode)) {
            query.putSingle("X-Amz-Credential", "AKIDUNKNOWN/" + scope);
        }
        MultivaluedHashMap<String, String> headers = new MultivaluedHashMap<>();
        headers.putSingle("host", "localhost:4566");
        if ("unsigned-header".equals(mode)) {
            headers.putSingle("x-amz-meta-unsigned", "value");
        }
        when(request.getHeaders()).thenReturn(headers);
        when(request.getHeaderString("Host")).thenReturn("localhost:4566");
        when(request.getMethod()).thenReturn("preflight".equals(mode) ? "OPTIONS" : "GET");
        if ("preflight".equals(mode)) {
            when(request.getHeaderString("Origin")).thenReturn("https://example.test");
            when(request.getHeaderString("Access-Control-Request-Method")).thenReturn("GET");
        }
        when(request.getUriInfo()).thenReturn(uri);
        when(uri.getQueryParameters()).thenReturn(query);
        when(uri.getRequestUri()).thenReturn(URI.create("http://localhost:4566/bucket/key"));
        Map<String, Object> properties = new HashMap<>();
        properties.put(PreSignedUrlFilter.VERIFIED_PRESIGNED_PROPERTY,
                new PreSignedUrlFilter.VerifiedPresigned("stale"));
        when(request.getProperty(anyString())).thenAnswer(call -> properties.get(call.getArgument(0)));
        doAnswer(call -> properties.remove(call.getArgument(0))).when(request).removeProperty(anyString());
        doAnswer(call -> properties.put(call.getArgument(0), call.getArgument(1)))
                .when(request).setProperty(anyString(), any());

        filter.filter(request);

        if ("valid".equals(mode)) {
            assertEquals(new PreSignedUrlFilter.VerifiedPresigned(accessKey),
                    properties.get(PreSignedUrlFilter.VERIFIED_PRESIGNED_PROPERTY));
        } else {
            assertFalse(properties.containsKey(PreSignedUrlFilter.VERIFIED_PRESIGNED_PROPERTY));
        }
        if ("valid".equals(mode) || "disabled".equals(mode) || "preflight".equals(mode)) {
            verify(request, never()).abortWith(any());
        } else {
            ArgumentCaptor<Response> error = ArgumentCaptor.forClass(Response.class);
            verify(request).abortWith(error.capture());
            assertEquals("missing-algorithm".equals(mode) ? 400 : 403, error.getValue().getStatus());
        }
    }
}
