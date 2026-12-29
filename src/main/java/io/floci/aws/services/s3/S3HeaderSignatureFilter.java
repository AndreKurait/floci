package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.ResteasyRequests;
import io.floci.aws.core.common.auth.CredentialScope;
import io.floci.aws.core.common.auth.SigV4AuthorizationHeader;
import io.floci.aws.core.common.auth.SigV4Canonicalization;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.core.common.auth.SigV4aSignature;
import io.floci.aws.services.iam.IamService;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.ext.web.RoutingContext;
import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Verifies the SigV4 signature carried in the {@code Authorization} header of an S3 request when
 * {@code floci.services.s3.enforce-auth} or {@code floci.auth.validate-signatures} is enabled.
 *
 * <p>The presigned placements are already verified elsewhere ({@link PreSignedUrlFilter} for the
 * query string, {@link S3PostPolicySigner} for a browser POST). This filter closes the remaining
 * placement, the one every AWS SDK uses for ordinary calls: the canonical request is rebuilt from
 * the request as it arrived (the wire path, canonical query string, the headers named in
 * {@code SignedHeaders}, and the {@code x-amz-content-sha256} value the client signed), the
 * signature is derived with the key's secret, and the two are compared in constant time. When the
 * declared content hash is a real digest rather than an {@code UNSIGNED-PAYLOAD} or
 * {@code STREAMING-*} sentinel, the body is hashed too, so a signed request cannot be replayed
 * with a different payload. A streaming payload whose chunks are signed is checked chunk by chunk as the
 * controller decodes it ({@link ChunkSignatures}).
 *
 * <p>A SigV4A ({@code AWS4-ECDSA-P256-SHA256}) header is verified over the same canonical request,
 * with the region-less scope {@code <date>/s3/aws4_request} and the signed {@code x-amz-region-set}
 * header, by checking its ECDSA signature against the key pair derived from the secret
 * ({@link SigV4aSignature}).
 *
 * <p>Error codes, statuses and ordering follow real S3: a structurally bad header is
 * {@code 400 AuthorizationHeaderMalformed}; a request with no date is {@code 403 AccessDenied};
 * a missing {@code x-amz-content-sha256} is {@code 400 InvalidRequest}; an unregistered key is
 * {@code 403 InvalidAccessKeyId}, and a session past its expiry, sent with its own token,
 * {@code 400 ExpiredToken}; a request more than fifteen minutes from server time is
 * {@code 403 RequestTimeTooSkewed}; a signature that does not verify is
 * {@code 403 SignatureDoesNotMatch}; an {@code x-amz-} header that the signature does not cover is
 * {@code 403 AccessDenied} with its name; and a body that does not match its declared hash is
 * {@code 400 XAmzContentSHA256Mismatch}.
 *
 * <h2>Deliberate deviations from real AWS</h2>
 * <ul>
 *   <li>The credential scope's region is not checked against the bucket's region here:
 *       {@link S3RegionRedirectFilter} answers a mismatch with {@code PermanentRedirect} before this
 *       filter runs, unless {@code floci.services.s3.region-redirect} is off. Whether the label is
 *       a region at all is checked upstream, in {@code AccountContextFilter}.</li>
 *   <li>The well-known local-dev {@code test}/{@code test} credential pair is honoured, mirroring
 *       {@link PreSignedUrlFilter} and {@link S3PostPolicySigner}.</li>
 * </ul>
 *
 * <p>Signature verification is authentication only. Whether the verified caller, or an anonymous
 * one, may perform the operation is authorization, which runs in {@link S3Service} under
 * {@code enforce-auth} alone. {@code validate-signatures} therefore rejects a forged or unknown
 * credential without evaluating bucket policies or ACLs, and lets unsigned requests through.
 *
 * <p>Nothing here runs with both flags off: the filter returns before reading a single header, so
 * the default configuration keeps accepting any well-formed {@code Authorization} header exactly
 * as before.
 */
@Provider
@Priority(Priorities.AUTHENTICATION)
public class S3HeaderSignatureFilter implements ContainerRequestFilter {

    static final String VERIFIED_SIGV4_PROPERTY = S3HeaderSignatureFilter.class.getName() + ".verifiedSigV4";

    /** Request-local evidence of successful HMAC header and declared-payload verification. */
    record VerifiedSigV4(String accessKeyId) { }

    private static final Logger LOG = Logger.getLogger(S3HeaderSignatureFilter.class);

    private static final String ALGORITHM = "AWS4-HMAC-SHA256";
    private static final String SIGNING_SERVICE = "s3";
    private static final String TERMINATOR = "aws4_request";
    static final String DATE_FAULT = "Date in Credential scope does not match YYYYMMDD from ISO-8601 version of "
            + "date from HTTP.";
    private static final String REGION_SET_HEADER = "x-amz-region-set";
    private static final Duration MAX_CLOCK_SKEW = Duration.ofMinutes(15);
    private static final DateTimeFormatter AMZ_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private final S3Service s3Service;
    private final PreSignedUrlGenerator presignGenerator;
    private final IamService iamService;
    private final CurrentVertxRequest currentVertxRequest;
    private final ResourceInfo resourceInfo;

    @Inject
    public S3HeaderSignatureFilter(S3Service s3Service,
                                   PreSignedUrlGenerator presignGenerator,
                                   IamService iamService,
                                   CurrentVertxRequest currentVertxRequest,
                                   @Context ResourceInfo resourceInfo) {
        this.s3Service = s3Service;
        this.presignGenerator = presignGenerator;
        this.iamService = iamService;
        this.currentVertxRequest = currentVertxRequest;
        this.resourceInfo = resourceInfo;
    }

    S3HeaderSignatureFilter(S3Service s3Service,
                            PreSignedUrlGenerator presignGenerator,
                            IamService iamService,
                            CurrentVertxRequest currentVertxRequest) {
        this(s3Service, presignGenerator, iamService, currentVertxRequest, null);
    }

    @Override
    public void filter(ContainerRequestContext ctx) throws IOException {
        ctx.removeProperty(VERIFIED_SIGV4_PROPERTY);
        if (!S3SignatureFilterScope.routedToS3(resourceInfo)
                || !S3SignatureFilterScope.verifiesSignatures(s3Service, presignGenerator)) {
            return;
        }
        String authorization = ctx.getHeaderString("Authorization");
        if (authorization == null || authorization.isBlank()) {
            return;
        }
        HeaderSignature signed;
        VerifiedPayload payload;
        try {
            signed = headerSignature(authorization);
            payload = verify(signed, new ReceivedRequest(ctx));
        } catch (AwsException e) {
            abort(ctx, e);
            return;
        }
        if (SigV4RequestValidator.isSha256Hex(payload.hash()) && !bodyMatches(ctx, payload.hash())) {
            abort(ctx, payloadMismatch());
            return;
        }
        ChunkSignatures.expect(ctx, payload.chunks());
        if (!signed.asymmetric()) {
            ctx.setProperty(VERIFIED_SIGV4_PROPERTY, new VerifiedSigV4(signed.accessKeyId()));
        }
    }

    /** The parts of a request to S3 that its signature covers, as S3 receives them. */
    public interface SignedRequest {

        String method();

        /** The header's value, several of one name joined by commas, or null when the request has none. */
        String header(String name);

        /** The names of the headers that whoever sent the request could sign. */
        Set<String> headerNames();

        /** The host the request is sent to, which names the bucket when it is virtual-hosted. */
        String host();

        /** The path as sent, neither decoded nor normalized. */
        String path();

        String canonicalQuery();
    }

    /** A request that reached this filter. */
    private final class ReceivedRequest implements SignedRequest {

        private final ContainerRequestContext ctx;

        private ReceivedRequest(ContainerRequestContext ctx) {
            this.ctx = ctx;
        }

        @Override
        public String method() {
            return ctx.getMethod();
        }

        @Override
        public String header(String name) {
            return ctx.getHeaderString(name);
        }

        @Override
        public Set<String> headerNames() {
            return ctx.getHeaders().keySet();
        }

        @Override
        public String host() {
            return S3VirtualHostFilter.resolveHost(ctx.getHeaderString("Host"),
                    ctx.getHeaderString("X-Forwarded-Host"), requestUri());
        }

        @Override
        public String path() {
            return signedPath(currentVertxRequest, requestUri());
        }

        @Override
        public String canonicalQuery() {
            return PreSignedUrlFilter.buildCanonicalQueryString(ResteasyRequests.queryParameters(ctx));
        }

        private URI requestUri() {
            return ctx.getProperty(S3VirtualHostFilter.ORIGINAL_REQUEST_URI_PROPERTY) instanceof URI uri
                    ? uri
                    : ctx.getUriInfo().getRequestUri();
        }
    }

    /**
     * Verifies the {@code Authorization} header of a GET or HEAD that another service passes on to S3 as its client
     * sent it, as {@link #filter} verifies the header of a request sent to S3 itself. Such a read carries no body and
     * reaches no filter of S3's, so that service asks here.
     *
     * @param read the read as the service sends it on
     * @throws AwsException the refusal S3 answers on its own endpoint
     */
    public void verifyPassedOn(String authorization, SignedRequest read) {
        String payloadHash = verify(headerSignature(authorization), read).hash();
        if (SigV4RequestValidator.isSha256Hex(payloadHash) && !hashMatches(new byte[0], payloadHash)) {
            throw payloadMismatch();
        }
    }

    /** The payload hash a verified signature covers, and what the body's chunks have to be signed as, if they are. */
    private record VerifiedPayload(String hash, ChunkSignatures chunks) { }

    /**
     * Verifies {@code signed} over {@code request}, all but the body.
     *
     * @throws AwsException when it does not verify
     */
    private VerifiedPayload verify(HeaderSignature signed, SignedRequest request) {
        String accessKeyId = signed.accessKeyId();
        if (signed.asymmetric() && (!SigV4RequestValidator.containsHeader(signed.signedHeaders(), REGION_SET_HEADER)
                || isBlank(request.header(REGION_SET_HEADER)))) {
            throw malformed("The authorization header is malformed; "
                    + "a " + SigV4aSignature.ALGORITHM + " request must sign the "
                    + REGION_SET_HEADER + " header.");
        }

        Instant requestTime = requestTime(request);
        if (requestTime == null) {
            throw new AwsException("AccessDenied", "AWS authentication requires a valid Date or x-amz-date header", 403);
        }
        String amzDate = AMZ_DATE.format(requestTime);
        if (!amzDate.startsWith(signed.scopeDate())) {
            throw malformed("The authorization header is malformed; " + DATE_FAULT);
        }

        String declaredHash = request.header("x-amz-content-sha256");
        if (declaredHash == null || declaredHash.isBlank()) {
            throw new AwsException("InvalidRequest",
                    "Missing required header for this request: x-amz-content-sha256", 400);
        }
        declaredHash = declaredHash.trim();

        String sessionToken = request.header("X-Amz-Security-Token");
        Optional<String> secretKey = S3PostPolicySigner.resolveSecretKey(iamService, accessKeyId, sessionToken);
        if (secretKey.isEmpty()) {
            if (S3PostPolicySigner.isExpiredSession(iamService, accessKeyId, sessionToken)) {
                throw new AwsException("ExpiredToken", S3PostPolicySigner.EXPIRED_TOKEN_MESSAGE, 400);
            }
            throw new AwsException("InvalidAccessKeyId",
                    "The AWS Access Key Id you provided does not exist in our records.", 403);
        }

        if (Duration.between(requestTime, Instant.now()).abs().compareTo(MAX_CLOCK_SKEW) > 0) {
            throw new AwsException("RequestTimeTooSkewed",
                    "The difference between the request time and the server's time is too large.", 403);
        }

        boolean matches;
        try {
            matches = SigV4RequestValidator.containsHeader(signed.signedHeaders(), "host")
                    && signatureMatches(signed, request, secretKey.get(), amzDate, declaredHash);
        } catch (Exception e) {
            LOG.debugv(e, "S3 header SigV4 verification failed to complete for accessKey={0}", accessKeyId);
            matches = false;
        }
        if (!matches) {
            throw ChunkSignatures.mismatch();
        }
        List<String> unsigned = PreSignedUrlFilter.unsignedAmzHeaders(request.headerNames(), signed.signedHeaders());
        if (!unsigned.isEmpty()) {
            throw PreSignedUrlFilter.headersNotSigned(unsigned);
        }
        return new VerifiedPayload(declaredHash, ChunkSignatures.following(declaredHash, signed.signature(),
                accessKeyId, secretKey.get(), amzDate, signed.region()));
    }

    /** The signature a header carries for S3; {@code region} is null for SigV4A, whose scope has no region segment. */
    private record HeaderSignature(boolean asymmetric, String accessKeyId, String scopeDate, String region,
                                   String signedHeaders, String signature) { }

    /**
     * Refuses an AWS signature that is not made for S3, as a request sent to S3 itself is refused, for a service that
     * passes a client's header on to S3 where S3 does not verify it ({@link #verifyPassedOn}). A header of another
     * scheme is left to S3's access check.
     *
     * @throws AwsException {@code AuthorizationHeaderMalformed}, for a signature that names another service or
     *         cannot be read
     */
    public static void refuseSignatureForAnotherService(String authorization) {
        if (authorization.regionMatches(true, 0, "AWS4-", 0, 5)) {
            headerSignature(authorization);
        }
    }

    private static HeaderSignature headerSignature(String authorization) {
        boolean asymmetric = authorization.startsWith(SigV4aSignature.ALGORITHM + " ");
        if (!asymmetric && !authorization.startsWith(ALGORITHM + " ")) {
            throw malformed("The authorization header you provided is invalid.");
        }

        Map<String, String> components = parseComponents(authorization);
        String credential = components != null ? components.get("Credential") : null;
        String signedHeaders = components != null ? components.get("SignedHeaders") : null;
        String signature = components != null ? components.get("Signature") : null;
        if (components == null || credential == null || signedHeaders == null || signature == null
                || !SigV4AuthorizationHeader.namesOnly(authorization, credential)) {
            throw malformed("The authorization header is malformed; "
                    + "the authorization header requires three components: "
                    + "Credential, SignedHeaders, and Signature.");
        }
        String fault = credentialFault(credential, asymmetric);
        if (fault != null) {
            throw malformed("The authorization header is malformed; " + fault);
        }
        String[] scope = credential.split("/");
        return new HeaderSignature(asymmetric, scope[0], scope[1], asymmetric ? null : scope[2],
                signedHeaders, signature);
    }

    /**
     * What S3 says of a credential, in a header or in a query string, that is not of the form it takes or names
     * another service, null for one it takes. A SigV4A scope names no region: the regions the signature is good for
     * travel in the signed region set instead.
     */
    static String credentialFault(String credential, boolean asymmetric) {
        if ((asymmetric ? CredentialScope.parseSigV4a(credential) : CredentialScope.parse(credential)) == null) {
            return "the Credential is mal-formed; expecting "
                    + (asymmetric ? "\"<YOUR-AKID>/YYYYMMDD/SERVICE/aws4_request\"."
                    : "\"<YOUR-AKID>/YYYYMMDD/REGION/SERVICE/aws4_request\".");
        }
        String[] scope = credential.split("/");
        String scopeService = scope[scope.length - 2];
        return SIGNING_SERVICE.equals(scopeService) ? null
                : "incorrect service \"" + scopeService + "\". This endpoint belongs to \"" + SIGNING_SERVICE + "\".";
    }

    private static AwsException malformed(String message) {
        return new AwsException("AuthorizationHeaderMalformed", message, 400);
    }

    private static AwsException payloadMismatch() {
        return new AwsException("XAmzContentSHA256Mismatch",
                "The provided 'x-amz-content-sha256' header does not match what was computed.", 400);
    }

    private static boolean signatureMatches(HeaderSignature signed, SignedRequest request, String secretKey,
                                            String amzDate, String payloadHash) throws Exception {
        for (String host : SigV4Canonicalization.hostCandidates(request.host())) {
            if (signatureMatches(signed, request, host, secretKey, amzDate, payloadHash)) {
                return true;
            }
        }
        return false;
    }

    private static boolean signatureMatches(HeaderSignature signed, SignedRequest request, String host,
                                            String secretKey, String amzDate, String payloadHash) throws Exception {
        String scopeDate = signed.scopeDate();
        String region = signed.region();
        StringBuilder canonicalHeaders = new StringBuilder();
        for (String name : signed.signedHeaders().split(";")) {
            String value = "host".equals(name) ? host : request.header(name);
            canonicalHeaders.append(name).append(':')
                    .append(PreSignedUrlFilter.canonicalizeHeaderValue(value)).append('\n');
        }

        String canonicalRequest = request.method() + "\n"
                + request.path() + "\n"
                + request.canonicalQuery() + "\n"
                + canonicalHeaders + "\n"
                + signed.signedHeaders() + "\n"
                + payloadHash;
        if (region == null) {
            String stringToSign = SigV4aSignature.ALGORITHM + "\n"
                    + amzDate + "\n"
                    + scopeDate + "/" + SIGNING_SERVICE + "/" + TERMINATOR + "\n"
                    + Digests.sha256Hex(canonicalRequest);
            return SigV4aSignature.verify(secretKey, signed.accessKeyId(), stringToSign, signed.signature());
        }
        String stringToSign = ALGORITHM + "\n"
                + amzDate + "\n"
                + scopeDate + "/" + region + "/" + SIGNING_SERVICE + "/" + TERMINATOR + "\n"
                + Digests.sha256Hex(canonicalRequest);
        byte[] signingKey = SigV4RequestValidator.deriveSigningKey(secretKey, scopeDate, region, SIGNING_SERVICE);
        String expected = SigV4RequestValidator.hexEncode(SigV4RequestValidator.hmacSha256(signingKey, stringToSign));
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                signed.signature().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * The path the client signed: the request line exactly as it arrived, before JAX-RS collapsed
     * consecutive slashes in {@code UriInfo}. S3 never normalizes the canonical URI, so a key with
     * a leading slash ({@code /email.txt}) is sent, and signed, as {@code /bucket//email.txt}
     * (or {@code //email.txt} virtual-hosted). Verifying against the normalized path would reject
     * every such request and, conversely, let a signature over {@code /bucket/email.txt} pass for
     * the other object. Falls back to {@code requestUri} when no Vert.x request is current.
     */
    static String signedPath(CurrentVertxRequest currentVertxRequest, URI requestUri) {
        RoutingContext routingContext = currentVertxRequest != null ? currentVertxRequest.getCurrent() : null;
        if (routingContext != null && routingContext.request() != null) {
            String path = routingContext.request().path();
            if (path != null && !path.isEmpty()) {
                return path;
            }
        }
        return requestUri.getRawPath();
    }

    /**
     * Hashes the entity and hands it back to the request untouched. The S3 controllers already
     * receive the body as a {@code byte[]}, so buffering it here costs nothing extra. The stream
     * is read directly rather than gated on {@code hasEntity()}: that flag is false for a request
     * without a {@code Content-Type}, and the AWS CLI sends most bucket configuration bodies
     * (and {@code put-object --body}) without one.
     */
    private static boolean bodyMatches(ContainerRequestContext ctx, String declaredHash) throws IOException {
        byte[] body = ctx.getEntityStream() != null ? ctx.getEntityStream().readAllBytes() : new byte[0];
        ctx.setEntityStream(new ByteArrayInputStream(body));
        return hashMatches(body, declaredHash);
    }

    private static boolean hashMatches(byte[] body, String declaredHash) {
        String actual = SigV4RequestValidator.hexEncode(Digests.sha256(body));
        return MessageDigest.isEqual(
                actual.getBytes(StandardCharsets.UTF_8),
                declaredHash.toLowerCase().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * The request timestamp the client signed: {@code x-amz-date} in ISO 8601 basic form, or the
     * HTTP {@code Date} header when the client signed that instead. Either header may carry the
     * timestamp in SigV4; {@code x-amz-date} wins when both are present.
     */
    private static Instant requestTime(SignedRequest request) {
        String amzDate = request.header("x-amz-date");
        try {
            if (amzDate != null && !amzDate.isBlank()) {
                return Instant.from(AMZ_DATE.parse(amzDate.trim()));
            }
            String httpDate = request.header("Date");
            if (httpDate != null && !httpDate.isBlank()) {
                return Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(httpDate.trim()));
            }
        } catch (DateTimeParseException e) {
            return null;
        }
        return null;
    }

    /** Parses the {@code Name=value} components of a SigV4 {@code Authorization} header. */
    private static Map<String, String> parseComponents(String authorization) {
        int space = authorization.indexOf(' ');
        if (space < 0) {
            return null;
        }
        String parameters = authorization.substring(space + 1).trim();
        Map<String, String> components = new LinkedHashMap<>();
        for (String part : parameters.split(",")) {
            String trimmed = part.trim();
            int eq = trimmed.indexOf('=');
            if (eq <= 0) {
                return null;
            }
            String name = trimmed.substring(0, eq).trim();
            String value = trimmed.substring(eq + 1).trim();
            if (value.isEmpty() || components.putIfAbsent(name, value) != null) {
                return null;
            }
        }
        return components;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static void abort(ContainerRequestContext ctx, AwsException refusal) {
        ctx.abortWith(PreSignedUrlFilter.errorResponse(refusal));
    }
}
