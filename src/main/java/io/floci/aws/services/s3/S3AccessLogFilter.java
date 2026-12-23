package io.floci.aws.services.s3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsCanonicalUserId;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestSourceAddress;
import io.floci.aws.core.common.RequestTransport;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.core.common.XmlParser.XmlElement;
import io.floci.aws.core.common.auth.SigV4Canonicalization;
import io.floci.aws.services.iam.IamActionRegistry;
import io.floci.aws.services.iam.IamService;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.HttpVersion;
import io.vertx.ext.web.RoutingContext;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.floci.aws.core.common.auth.SigV4RequestValidator.LEGACY_ACCESS_KEY_ID;

/**
 * Records each request to a bucket that logs in that bucket's server access log ({@link S3AccessLogs}), under the
 * name S3 records its operation under ({@link S3AccessLogOperations}). A copy is also recorded in the log of the
 * bucket it read from, and a {@code DeleteObjects} request once for each object it deleted, as the S3 User Guide
 * describes. A request refused before it reaches the bucket, by IAM say, is recorded as answered.
 */
@Provider
@ApplicationScoped
// After AwsRequestIdFilter, at the default priority, has set the request IDs this reads: response filters run from the
// highest priority down. As a request filter it runs before IAM, so a refused request still has its start time.
@Priority(Priorities.AUTHENTICATION - 1)
public class S3AccessLogFilter implements ContainerRequestFilter, ContainerResponseFilter {

    private static final String CAPTURE = S3AccessLogFilter.class.getName() + ".capture";
    private static final Set<String> QUERY_AUTH = Set.of("x-amz-algorithm", "x-amz-credential",
            "x-amz-signature", "x-amz-security-token", "x-amz-signedheaders",
            "awsaccesskeyid", "signature", "securitytoken");
    private static final Set<String> LIST_PARAMETERS = Set.of("list-type", "prefix", "delimiter",
            "max-keys", "marker", "continuation-token", "start-after", "encoding-type", "fetch-owner");
    private static final Set<String> OBJECT_PARAMETERS = Set.of("versionid", "response-content-type",
            "response-content-language", "response-expires", "response-cache-control",
            "response-content-disposition", "response-content-encoding");

    private static final Logger LOG = Logger.getLogger(S3AccessLogFilter.class);
    private static final String STARTED = S3AccessLogFilter.class.getName() + ".started";
    private static final String DELETED = S3AccessLogFilter.class.getName() + ".deleted";

    private record Started(long nanos, Instant time, S3AccessLogs.Log log, S3AccessLogs.Log copyLog,
                           S3Controller.CopySourceRef copy, AtomicBoolean registered) {
    }

    private final S3AccessLogDelivery delivery;
    private final Clock clock;
    private final S3Service s3Service;
    private final S3AccessLogs logs;
    private final RegionResolver regionResolver;
    private final IamService iamService;
    private final CurrentVertxRequest currentVertxRequest;
    private final EmulatorConfig config;
    private final ResourceInfo resourceInfo;

    public S3AccessLogFilter(S3Service s3Service, S3AccessLogs logs, RegionResolver regionResolver,
                             AccountResolver accountResolver, IamService iamService,
                             CurrentVertxRequest currentVertxRequest, EmulatorConfig config,
                             ResourceInfo resourceInfo) {
        this(s3Service, null, logs, regionResolver, accountResolver, iamService, currentVertxRequest,
                config, Clock.systemUTC(), resourceInfo);
    }

    public S3AccessLogFilter(S3Service s3Service, S3AccessLogDelivery delivery, CurrentVertxRequest current,
                             Clock clock, ResourceInfo resourceInfo) {
        this(s3Service, delivery, null, null, null, null, current, null, clock, resourceInfo);
    }

    @Inject
    public S3AccessLogFilter(S3Service s3Service, S3AccessLogDelivery delivery, S3AccessLogs logs,
                             RegionResolver regionResolver, AccountResolver accountResolver, IamService iamService,
                             CurrentVertxRequest currentVertxRequest, EmulatorConfig config, Clock clock,
                             @Context ResourceInfo resourceInfo) {
        this.s3Service = s3Service;
        this.delivery = delivery;
        this.logs = logs;
        this.regionResolver = regionResolver;
        this.iamService = iamService;
        this.currentVertxRequest = currentVertxRequest;
        this.config = config;
        this.clock = clock;
        this.resourceInfo = resourceInfo;
    }

    @Override
    public void filter(ContainerRequestContext request) {
        if (logs == null) {
            captureLegacyRequest(request);
            return;
        }
        if (!servesBuckets() || !config.services().s3().serverAccessLogsEnabled()) {
            return;
        }
        try {
            HttpServerRequest wire = vertxRequest();
            String host = request.getHeaderString("Host");
            String forwardedHost = request.getHeaderString("X-Forwarded-Host");
            if (wire == null || !wire.uri().startsWith("/")
                    || host != null && (host.contains("s3-website") || host.contains("@"))
                    || forwardedHost != null && forwardedHost.contains("s3-website")
                    || request.getProperty(STARTED) != null) {
                return;
            }
            String bucket = request.getUriInfo().getPathParameters().getFirst("bucket");
            S3AccessLogs.Log log = bucket == null ? null : s3Service.accessLog(bucket).orElse(null);
            if (log == null) {
                return;
            }
            S3Controller.CopySourceRef copy = null;
            S3AccessLogs.Log copyLog = null;
            String copyHeader = request.getHeaderString("x-amz-copy-source");
            if (copyHeader != null && !copyHeader.isBlank()) {
                try {
                    copy = S3Controller.parseCopySource(copyHeader);
                    copyLog = s3Service.accessLog(copy.bucket()).orElse(null);
                } catch (AwsException invalidCopySource) {
                    // A rejected copy still has a destination request record.
                }
            }
            request.setProperty(STARTED, new Started(System.nanoTime(), clock.instant(), log, copyLog,
                    copy, new AtomicBoolean()));
        } catch (RuntimeException unavailable) {
            LOG.debug("Could not capture an S3 server access log request");
        }
    }

    @Override
    public void filter(ContainerRequestContext request, ContainerResponseContext response) {
        if (logs == null) {
            deliverLegacyResponse(request, response);
            return;
        }
        if (!(request.getProperty(STARTED) instanceof Started started)
                || !started.registered().compareAndSet(false, true)) {
            return;
        }
        try {
            RoutingContext routing = currentVertxRequest.getCurrent();
            if (routing == null) {
                return;
            }
            String operation = IamActionRegistry.routeOperation("s3", request).orElse(null);
            String name = S3AccessLogOperations.forOperation(operation).orElse(null);
            if (name == null) {
                return;
            }
            S3AccessLogRecord captured = record(request, response, started.log(), operation, name);
            List<S3Service.DeleteResult> deleted = new ArrayList<>();
            if (routing.get(DELETED) instanceof List<?> entries) {
                for (Object entry : entries) {
                    if (entry instanceof S3Service.DeleteResult result) {
                        deleted.add(result);
                    }
                }
            }
            String method = request.getMethod();
            routing.addEndHandler(outcome -> {
                if (!outcome.succeeded()) {
                    return;
                }
                try {
                    HttpServerResponse sent = routing.response();
                    Long objectSize = captured.objectSize();
                    if ("GetObject".equals(operation) || "HeadObject".equals(operation)) {
                        objectSize = completedObjectSize(sent);
                    }
                    S3AccessLogRecord completed = captured.completed(sent.getStatusCode(),
                            sent.headers().get("x-amz-request-id"), sent.headers().get("x-amz-id-2"),
                            "HEAD".equals(method) ? null : sent.bytesWritten(), objectSize,
                            (System.nanoTime() - started.nanos()) / 1_000_000);
                    if (S3AccessLogOperations.DELETE_OBJECTS.equals(operation)) {
                        for (S3Service.DeleteResult result : deleted) {
                            logs.record(started.log(), completed.forObject(S3AccessLogOperations.BATCH_DELETE_OBJECT,
                                    encodedKey(result.key()), result.versionId()));
                        }
                    } else {
                        logs.record(started.log(), completed);
                        if (S3AccessLogOperations.COPY_OBJECT.equals(operation) && sent.getStatusCode() < 300
                                && started.copyLog() != null && started.copy() != null) {
                            logs.record(started.copyLog(), completed.inBucket(
                                    AwsCanonicalUserId.forAccount(started.copyLog().accountId()),
                                    started.copy().bucket(), S3AccessLogOperations.COPY_OBJECT_GET,
                                    encodedKey(started.copy().objectKey()), started.copy().versionId()));
                        }
                    }
                } catch (RuntimeException unavailable) {
                    LOG.debug("Could not complete an S3 server access log record");
                }
            });
        } catch (RuntimeException unavailable) {
            LOG.debug("Could not observe an S3 server access log response");
        }
    }

    private static Long completedObjectSize(HttpServerResponse response) {
        if (response.getStatusCode() < 200 || response.getStatusCode() >= 300) {
            return null;
        }
        String size = response.headers().get("Content-Length");
        String range = response.headers().get("Content-Range");
        if (range != null && range.contains("/")) {
            size = range.substring(range.lastIndexOf('/') + 1);
        }
        Long value = contentLength(size);
        return value != null && value >= 0 ? value : null;
    }

    // Through the helper a response filter reads it with: a request routing turned away can name no class.
    private boolean servesBuckets() {
        return S3SignatureFilterScope.routedToS3(resourceInfo);
    }

    /**
     * Hands the filters the objects a {@code DeleteObjects} request deleted, which a quiet answer does not list: one
     * record each goes to the bucket's log, and one {@code DeleteObject} event each to CloudTrail.
     */
    static void deletedObjects(CurrentVertxRequest currentVertxRequest, List<S3Service.DeleteResult> deleted) {
        RoutingContext current = currentVertxRequest == null ? null : currentVertxRequest.getCurrent();
        if (current != null) {
            current.put(DELETED, List.copyOf(deleted));
        }
    }

    private S3AccessLogRecord record(ContainerRequestContext request, ContainerResponseContext response,
                                     S3AccessLogs.Log log, String operation, String name) {
        Started started = request.getProperty(STARTED) instanceof Started value ? value : null;
        HttpServerRequest vertxRequest = vertxRequest();
        MultivaluedMap<String, String> query = request.getUriInfo().getQueryParameters();
        S3HeaderSignatureFilter.VerifiedSigV4 header = request.getProperty(
                S3HeaderSignatureFilter.VERIFIED_SIGV4_PROPERTY) instanceof S3HeaderSignatureFilter.VerifiedSigV4 proof
                ? proof : null;
        PreSignedUrlFilter.VerifiedPresigned presigned = request.getProperty(
                PreSignedUrlFilter.VERIFIED_PRESIGNED_PROPERTY) instanceof PreSignedUrlFilter.VerifiedPresigned proof
                ? proof : null;
        String authorization = header == null ? null : request.getHeaderString("Authorization");
        boolean headerSigned = header != null;
        boolean querySigned = !headerSigned && presigned != null;
        String verifiedKey = header != null ? header.accessKeyId()
                : presigned != null ? presigned.accessKeyId() : null;
        int status = response.getStatus();
        return new S3AccessLogRecord(
                AwsCanonicalUserId.forAccount(log.accountId()),
                log.sourceBucket(),
                started != null ? started.time() : Instant.now(),
                vertxRequest != null ? RequestSourceAddress.of(vertxRequest) : null,
                requesterForVerifiedKey(verifiedKey),
                response.getHeaderString("x-amz-request-id"),
                name,
                wireObjectKey(request, vertxRequest),
                requestLine(request, vertxRequest),
                status,
                bufferedErrorCode(response),
                null,
                objectSize(request, response, operation),
                started != null ? (System.nanoTime() - started.nanos()) / 1_000_000 : null,
                sensitiveReferer(request.getHeaderString("Referer")) ? null : request.getHeaderString("Referer"),
                request.getHeaderString("User-Agent"),
                query.getFirst("versionId"),
                response.getHeaderString("x-amz-id-2"),
                signatureVersion(headerSigned ? authorization : null, querySigned, query),
                headerSigned ? "AuthHeader" : querySigned ? "QueryString" : null,
                request.getHeaderString("Host"),
                vertxRequest != null && vertxRequest.sslSession() != null && RequestTransport.isSecure(vertxRequest)
                        ? vertxRequest.sslSession().getProtocol() : null);
    }

    private static String wireObjectKey(ContainerRequestContext request, HttpServerRequest wire) {
        String bucket = request.getUriInfo().getPathParameters().getFirst("bucket");
        if (wire != null && wire.path() != null && bucket != null) {
            boolean virtualHost = request.getProperty(S3VirtualHostFilter.ORIGINAL_REQUEST_URI_PROPERTY) instanceof URI;
            return rawKey(wire.path(), bucket, virtualHost);
        }
        return encodedKey(request.getUriInfo().getPathParameters().getFirst("key"));
    }

    // The source of a copy, read from x-amz-copy-source as CopyObject reads it.
    private void recordCopySource(ContainerRequestContext request, S3AccessLogRecord record) {
        String header = request.getHeaderString("x-amz-copy-source");
        if (header == null || header.isBlank()) {
            return;
        }
        S3Controller.CopySourceRef source;
        try {
            source = S3Controller.parseCopySource(header);
        } catch (AwsException e) {
            LOG.debugv("No copy source in the server access log for header {0}: {1}", header, e.getMessage());
            return;
        }
        s3Service.accessLog(source.bucket()).ifPresent(log -> logs.record(log,
                record.inBucket(AwsCanonicalUserId.forAccount(log.accountId()), source.bucket(),
                        S3AccessLogOperations.COPY_OBJECT_GET, encodedKey(source.objectKey()), source.versionId())));
    }

    /** The objects the current {@code DeleteObjects} request deleted, as the controller handed them over. */
    static List<S3Service.DeleteResult> deletedObjects(CurrentVertxRequest currentVertxRequest) {
        RoutingContext current = currentVertxRequest == null ? null : currentVertxRequest.getCurrent();
        if (current == null || !(current.get(DELETED) instanceof List<?> deleted)) {
            return List.of();
        }
        List<S3Service.DeleteResult> results = new ArrayList<>();
        for (Object object : deleted) {
            if (object instanceof S3Service.DeleteResult result) {
                results.add(result);
            }
        }
        return results;
    }

    // One record for each object the request deleted.
    private void recordDeletedObjects(S3AccessLogs.Log log, S3AccessLogRecord record) {
        for (S3Service.DeleteResult result : deletedObjects(currentVertxRequest)) {
            logs.record(log, record.forObject(S3AccessLogOperations.BATCH_DELETE_OBJECT,
                    encodedKey(result.key()), result.versionId()));
        }
    }

    // A key as a request path carries it: URL-encoded, its slashes kept.
    private static String encodedKey(String key) {
        return key == null ? null : SigV4Canonicalization.uriEncode(key).replace("%2F", "/");
    }

    /**
     * The caller's ARN, or the canonical user ID of an account's root, which the S3 User Guide names the requester:
     * root credentials, an account ID used as the access key, as Floci takes it, and Floci's local {@code test} key,
     * the request's own account. Null for an unsigned request.
     */
    private String requesterForVerifiedKey(String accessKeyId) {
        if (accessKeyId == null) {
            return null;
        }
        if (AccountResolver.isAccountId(accessKeyId)) {
            return AwsCanonicalUserId.forAccount(accessKeyId);
        }
        if (LEGACY_ACCESS_KEY_ID.equals(accessKeyId)) {
            return AwsCanonicalUserId.forAccount(regionResolver.getAccountId());
        }
        return iamService.resolveCallerArns(accessKeyId)
                .map(IamService.CallerArns::callerArn)
                .map(arn -> arn.endsWith(":" + IamResourceType.ROOT.prefix()) ? AwsCanonicalUserId.forAccount(AwsArnUtils.parse(arn).accountId())
                        : arn)
                .orElse(null);
    }

    private static String signatureVersion(String authorization, boolean querySigned,
                                           MultivaluedMap<String, String> query) {
        if (authorization != null) {
            return authorization.startsWith("AWS4-") ? "SigV4" : authorization.startsWith("AWS ") ? "SigV2" : null;
        }
        if (querySigned) {
            return query.containsKey("X-Amz-Credential") ? "SigV4" : "SigV2";
        }
        return null;
    }

    // The request line as sent: a virtual-hosted request keeps its own path, not the one Floci routes it by.
    private static String requestLine(ContainerRequestContext request, HttpServerRequest vertxRequest) {
        if (vertxRequest == null) {
            return request.getMethod() + " " + request.getUriInfo().getRequestUri().getRawPath() + " HTTP/1.1";
        }
        String version = switch (vertxRequest.version()) {
            case HTTP_1_0 -> "HTTP/1.0";
            case HTTP_2 -> "HTTP/2.0";
            default -> "HTTP/1.1";
        };
        return vertxRequest.method().name() + " " + safeRequestUri(vertxRequest.uri()) + " " + version;
    }

    private static String safeRequestUri(String uri) {
        int question = uri.indexOf('?');
        return question >= 0 && hasQueryAuthentication(uri.substring(question + 1))
                ? uri.substring(0, question) : uri;
    }

    // The size of the object a request reads or writes: the whole object, for a ranged read.
    private static Long objectSize(ContainerRequestContext request, ContainerResponseContext response,
                                   String operation) {
        return switch (operation) {
            case "PutObject", "UploadPart" -> sentSize(request);
            case "GetObject", "HeadObject" -> response.getStatus() >= 300 ? null : servedObjectSize(response);
            default -> null;
        };
    }

    // An aws-chunked body declares the size of the data it carries apart from its own.
    private static Long sentSize(ContainerRequestContext request) {
        Long decoded = contentLength(request.getHeaderString("x-amz-decoded-content-length"));
        return decoded != null ? decoded : contentLength(request.getHeaderString("Content-Length"));
    }

    private static Long servedObjectSize(ContainerResponseContext response) {
        String range = response.getHeaderString("Content-Range");
        if (range != null && range.contains("/") && !range.endsWith("/*")) {
            return contentLength(range.substring(range.lastIndexOf('/') + 1));
        }
        return contentLength(response.getHeaderString("Content-Length"));
    }

    private static Long contentLength(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private HttpServerRequest vertxRequest() {
        try {
            RoutingContext current = currentVertxRequest.getCurrent();
            return current != null ? current.request() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }
    private void captureLegacyRequest(ContainerRequestContext request) {
        if (!S3SignatureFilterScope.routedToS3(resourceInfo)) {
            return;
        }
        try {
            RoutingContext routing = currentVertxRequest.getCurrent();
            if (routing == null || request.getProperty(CAPTURE) != null) {
                return;
            }
            HttpServerRequest wire = routing.request();
            if (wire.version() != HttpVersion.HTTP_1_0 && wire.version() != HttpVersion.HTTP_1_1) {
                return;
            }
            String bucket = request.getUriInfo().getPathParameters().getFirst("bucket");
            String host = wire.getHeader("Host");
            String forwardedHost = request.getHeaderString("X-Forwarded-Host");
            if (bucket == null || host != null && host.contains("s3-website")
                    || host != null && host.contains("@")
                    || forwardedHost != null && forwardedHost.contains("s3-website")
                    || !wire.uri().startsWith("/")
                    || request.getHeaderString("x-amz-copy-source") != null
                    || hasQueryAuthentication(wire.query())
                    || sensitiveReferer(wire.getHeader("Referer"))) {
                return;
            }
            boolean virtualHost = request.getProperty(S3VirtualHostFilter.ORIGINAL_REQUEST_URI_PROPERTY) instanceof URI;
            String rawKey = rawKey(wire.path(), bucket, virtualHost);
            if (rawKey == null && request.getUriInfo().getPathParameters().containsKey("key")) {
                return;
            }
            String operation = operation(request.getMethod(), rawKey, wire.query());
            if (operation == null) {
                return;
            }
            S3Service.AccessLogTarget target = s3Service.accessLogTarget(bucket);
            if (target == null) {
                return;
            }
            String versionId = rawKey == null || "PUT".equals(request.getMethod()) ? null
                    : request.getUriInfo().getQueryParameters().getFirst("versionId");
            String protocol = wire.version() == HttpVersion.HTTP_1_0 ? "HTTP/1.0" : "HTTP/1.1";
            Capture capture = new Capture(target, clock.instant(),
                    wire.remoteAddress() == null ? null : wire.remoteAddress().host(), operation,
                    rawKey, request.getMethod() + " " + wire.uri() + " " + protocol,
                    wire.getHeader("Referer"), wire.getHeader("User-Agent"), versionId, host,
                    wire.getHeader("Range") != null);
            request.setProperty(CAPTURE, capture);
        } catch (RuntimeException ignored) {
            // Logging must not change request admission.
        }
    }

    private void deliverLegacyResponse(ContainerRequestContext request, ContainerResponseContext response) {
        if (!(request.getProperty(CAPTURE) instanceof Capture capture)) {
            return;
        }
        try {
            RoutingContext routing = currentVertxRequest.getCurrent();
            if (routing == null || !capture.registered.compareAndSet(false, true)) {
                return;
            }
            String error = errorCode(response);
            S3HeaderSignatureFilter.VerifiedSigV4 verified =
                    request.getProperty(S3HeaderSignatureFilter.VERIFIED_SIGV4_PROPERTY)
                            instanceof S3HeaderSignatureFilter.VerifiedSigV4 identity ? identity : null;
            String requester = verified == null ? null : s3Service.accessLogRequester(verified.accessKeyId());
            routing.addEndHandler(outcome -> {
                if (!outcome.succeeded()) {
                    return;
                }
                try {
                    HttpServerResponse sent = routing.response();
                    Long size = objectSize(capture, sent);
                    delivery.submit(capture.target, new S3AccessLogRecord(capture.received,
                            capture.remoteIp, requester, capture.operation, capture.key,
                            capture.requestLine, capture.referer, capture.userAgent, capture.versionId,
                            capture.host, verified != null, sent.getStatusCode(), error,
                            sent.headers().get("x-amz-request-id"), sent.headers().get("x-amz-id-2"),
                            sent.bytesWritten(), size));
                } catch (RuntimeException ignored) {
                    // Disposal reports server-side body accounting, not client receipt.
                }
            });
        } catch (RuntimeException ignored) {
            // A response that cannot be observed is left untouched.
        }
    }

    static boolean hasQueryAuthentication(String query) {
        if (query == null) {
            return false;
        }
        try {
            for (String part : query.split("&", -1)) {
                String name = part.split("=", 2)[0];
                if (QUERY_AUTH.contains(URLDecoder.decode(name, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT))) {
                    return true;
                }
            }
            return false;
        } catch (IllegalArgumentException malformed) {
            return true;
        }
    }

    private static String queryOf(String uri) {
        if (uri == null) {
            return null;
        }
        int question = uri.indexOf('?');
        return question < 0 ? null : uri.substring(question + 1);
    }

    static boolean sensitiveReferer(String referer) {
        if (referer == null) {
            return false;
        }
        if (hasQueryAuthentication(queryOf(referer))) {
            return true;
        }
        // Inspect the authority without normalizing the header's path or raw quotes.
        int scheme = referer.indexOf("://");
        int start = scheme >= 0 ? scheme + 3 : referer.startsWith("//") ? 2 : -1;
        if (start < 0) {
            return false;
        }
        int end = referer.length();
        for (char delimiter : new char[]{'/', '?', '#'}) {
            int position = referer.indexOf(delimiter, start);
            if (position >= 0) {
                end = Math.min(end, position);
            }
        }
        return referer.substring(start, end).contains("@");
    }

    static String rawKey(String rawPath, String bucket, boolean virtualHost) {
        String key;
        if (virtualHost) {
            key = rawPath.startsWith("/") ? rawPath.substring(1) : null;
        } else {
            String prefix = "/" + bucket + "/";
            int index = rawPath.indexOf(prefix);
            key = index < 0 ? null : rawPath.substring(index + prefix.length());
        }
        if (key == null || key.isEmpty()) {
            return null;
        }
        try {
            S3ObjectKeys.decodePath(key);
            return key;
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    static String operation(String method, String key, String query) {
        if (key == null && !Set.of("GET", "HEAD").contains(method)
                || key != null && !Set.of("PUT", "GET", "HEAD", "DELETE").contains(method)) {
            return null;
        }
        if (query != null) {
            for (String part : query.split("&", -1)) {
                String name = URLDecoder.decode(part.split("=", 2)[0], StandardCharsets.UTF_8)
                        .toLowerCase(Locale.ROOT);
                Set<String> parameters = key == null
                        ? "GET".equals(method) ? LIST_PARAMETERS : Set.of()
                        : "PUT".equals(method) ? Set.of() : OBJECT_PARAMETERS;
                if (!name.isEmpty() && !name.startsWith("x-") && !parameters.contains(name)) {
                    return null;
                }
            }
        }
        return "REST." + method + (key == null ? ".BUCKET" : ".OBJECT");
    }

    private static String bufferedErrorCode(ContainerResponseContext response) {
        if (response.getStatus() < 300) {
            return null;
        }
        Object entity = response.getEntity();
        if (entity instanceof byte[] bytes && bytes.length <= 16_384) {
            return parsedErrorCode(new String(bytes, StandardCharsets.UTF_8));
        }
        return entity instanceof String xml && xml.length() <= 16_384 ? parsedErrorCode(xml) : null;
    }

    private static String errorCode(ContainerResponseContext response) {
        if (response.getStatus() < 400 || !(response.getEntity() instanceof String xml) || xml.length() > 16_384) {
            return null;
        }
        return parsedErrorCode(xml);
    }

    private static String parsedErrorCode(String xml) {
        XmlElement root = XmlParser.parseDocumentElementTree(xml);
        XmlElement code = root == null || !"Error".equals(root.name()) ? null : root.child("Code");
        return code != null && code.children().isEmpty() && code.text().matches("[A-Za-z0-9]{1,128}")
                ? code.text() : null;
    }

    private static Long objectSize(Capture capture, HttpServerResponse response) {
        if (capture.key == null || response.getStatusCode() < 200 || response.getStatusCode() >= 300
                || !Set.of("REST.GET.OBJECT", "REST.HEAD.OBJECT").contains(capture.operation)) {
            return null;
        }
        String size = response.headers().get("Content-Length");
        if (capture.range || response.getStatusCode() == 206) {
            String range = response.headers().get("Content-Range");
            size = range == null || !range.contains("/") ? null : range.substring(range.lastIndexOf('/') + 1);
        }
        try {
            long value = size == null ? -1 : Long.parseLong(size);
            return value < 0 ? null : value;
        } catch (NumberFormatException unavailable) {
            return null;
        }
    }

    private record Capture(S3Service.AccessLogTarget target, Instant received, String remoteIp,
                           String operation, String key, String requestLine,
                           String referer, String userAgent, String versionId, String host,
                           boolean range, AtomicBoolean registered) {
        Capture(S3Service.AccessLogTarget target, Instant received, String remoteIp,
                String operation, String key, String requestLine,
                String referer, String userAgent, String versionId, String host,
                boolean range) {
            this(target, received, remoteIp, operation, key, requestLine,
                    referer, userAgent, versionId, host, range, new AtomicBoolean());
        }
    }
}
