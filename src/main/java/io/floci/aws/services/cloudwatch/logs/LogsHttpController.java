package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.IamRouteModel;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.ResteasyRequests;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.core.common.auth.BearerTokens;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamService;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;

import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.util.List;
import java.util.Set;
import java.util.zip.GZIPInputStream;

/**
 * The HTTP ingestion endpoints of CloudWatch Logs, which store the log events of a plain HTTP request in one log
 * stream: OpenTelemetry's logs, the HLC format, NDJSON and structured JSON.
 *
 * <p>The log group and log stream are named by the headers {@code x-aws-log-group} and {@code x-aws-log-stream} or,
 * "on all endpoints except OTLP", by the query parameters {@code logGroup} and {@code logStream}: "You cannot use both
 * query parameters and headers for the same parameter", and "Both log group and log stream are required". With IAM
 * enforcement on a request is authorized as {@code logs:PutLogEvents} on the log stream these name, read from the same
 * places by the route table's {@code logs-http} model ({@link IamRouteModel}), so a name is never read here from
 * anywhere else.
 *
 * <p>A request is signed or carries a CloudWatch Logs API key as its bearer token, for which "Bearer token
 * authentication must be enabled on the log group": a request with one on another log group is refused, whether or not
 * IAM enforcement is on. {@link LogsHttpResponseFilter} gives a refusal its status and form.
 */
@IamRouteModel("logs-http")
@Path("/")
public class LogsHttpController {

    static final String OTLP_PATH = "/v1/logs";
    static final String COLLECTOR_PATH = "/services/collector/event";
    static final String LINES_PATH = "/ingest/bulk";
    static final String STRUCTURED_PATH = "/ingest/json";
    static final MediaType PROTOBUF = new MediaType("application", "x-protobuf");

    private static final MediaType NDJSON = new MediaType("application", "x-ndjson");
    private static final int MEBIBYTE = 1024 * 1024;
    private static final int MAX_EVENT_BYTES = 256 * 1024;
    private static final int MAX_LARGE_REQUEST_BYTES = 20 * MEBIBYTE;
    /** The Regions whose OTLP endpoint takes a request of 20 MB, as the CloudWatch user guide lists them. */
    private static final Set<String> LARGE_REQUEST_REGIONS = Set.of(
            "us-east-1", "us-east-2", "us-west-2", "eu-central-1", "eu-west-1", // partition-literal: the guide's list
            "ap-northeast-1", "ap-south-1", "ap-southeast-1", "ap-southeast-2"); // partition-literal: the guide's list

    private final CloudWatchLogsService logs;
    private final LogGroupKeyAuthorizer keys;
    private final IamService iam;
    private final RequestContext requestContext;
    private final ServiceRegistry services;
    private final Clock clock;

    @Inject
    public LogsHttpController(CloudWatchLogsService logs, LogGroupKeyAuthorizer keys, IamService iam,
                              RequestContext requestContext, ServiceRegistry services, Clock clock) {
        this.logs = logs;
        this.keys = keys;
        this.iam = iam;
        this.requestContext = requestContext;
        this.services = services;
        this.clock = clock;
    }

    /** What adds the events of a request's body to its batch, for one sent at {@code now}. */
    @FunctionalInterface
    private interface Format {

        void read(byte[] body, long now, HttpLogBatch batch);
    }

    @POST
    @Path(OTLP_PATH)
    @Consumes(MediaType.WILDCARD)
    public Response openTelemetry(@Context HttpHeaders headers, @Context UriInfo uri, InputStream body) {
        boolean json = isOf(headers, MediaType.APPLICATION_JSON_TYPE);
        int maxBytes = LARGE_REQUEST_REGIONS.contains(requestContext.getRegion()) ? MAX_LARGE_REQUEST_BYTES : MEBIBYTE;
        // Large log objects, what of an event is over 1 MB, are not kept.
        store(headers, uri, false, body, maxBytes, new HttpLogBatch(MEBIBYTE, maxBytes),
                (bytes, now, batch) -> OtlpLogEvents.read(bytes, json, now, batch),
                List.of(MediaType.APPLICATION_JSON_TYPE, PROTOBUF));
        // An ExportLogsServiceResponse without a partial success, which has no bytes in protobuf.
        return json ? accepted() : Response.ok(new byte[0]).type(PROTOBUF).build();
    }

    @POST
    @Path(COLLECTOR_PATH)
    @Consumes(MediaType.WILDCARD)
    public Response collector(@Context HttpHeaders headers, @Context UriInfo uri, InputStream body) {
        store(headers, uri, body, JsonLogEvents::collector, List.of(MediaType.APPLICATION_JSON_TYPE));
        return accepted();
    }

    @POST
    @Path(LINES_PATH)
    @Consumes(MediaType.WILDCARD)
    public Response lines(@Context HttpHeaders headers, @Context UriInfo uri, InputStream body) {
        store(headers, uri, body, JsonLogEvents::lines, List.of(MediaType.APPLICATION_JSON_TYPE, NDJSON));
        return accepted();
    }

    @POST
    @Path(STRUCTURED_PATH)
    @Consumes(MediaType.WILDCARD)
    public Response structured(@Context HttpHeaders headers, @Context UriInfo uri, InputStream body) {
        store(headers, uri, body, JsonLogEvents::structured, List.of(MediaType.APPLICATION_JSON_TYPE));
        return accepted();
    }

    private static Response accepted() {
        return Response.ok("{}").type(MediaType.APPLICATION_JSON_TYPE).build();
    }

    private void store(HttpHeaders headers, UriInfo uri, InputStream body, Format format, List<MediaType> types) {
        store(headers, uri, true, body, MEBIBYTE, new HttpLogBatch(MAX_EVENT_BYTES, MEBIBYTE), format, types);
    }

    private void store(HttpHeaders headers, UriInfo uri, boolean query, InputStream body, int maxBytes,
                       HttpLogBatch batch, Format format, List<MediaType> types) {
        if (!services.isServiceEnabled("logs")) {
            throw new AwsException("ServiceUnavailableException", "Service logs is not enabled.", 404);
        }
        String group = named("x-aws-log-group", "logGroup", headers, uri, query);
        String stream = named("x-aws-log-stream", "logStream", headers, uri, query);
        String region = requestContext.getRegion();
        String authorization = IamEnforcementFilter.requestAuthorization(
                headers.getHeaderString(HttpHeaders.AUTHORIZATION), uri.getQueryParameters());
        boolean bearerToken = BearerTokens.isBearerToken(authorization);
        if (!logs.takesBearerTokens(group, region) && bearerToken) {
            throw new AwsException("AccessDeniedException",
                    "Bearer token authentication is not enabled for the specified log group.", 403);
        }
        logs.requireLogStream(group, stream, region);
        if (types.stream().noneMatch(type -> isOf(headers, type))) {
            throw HttpLogBatch.invalid("The Content-Type must be " + String.join(" or ",
                    types.stream().map(MediaType::toString).toList()) + ".");
        }
        format.read(read(headers, body, maxBytes), clock.millis(), batch);
        String key = logs.logGroupKey(group, region);
        keys.requireWritable(caller(authorization, bearerToken), key, logs.buildArn(group, region));
        if (!batch.events().isEmpty()) {
            logs.putLogEvents(group, stream, batch.events(), key, region);
        }
    }

    /**
     * Who the log group's key is used as: the signer, or the user an API key is of, whom the request names by the key's
     * ID and no header does. A bearer token that is no API key stands for nobody and is refused before with IAM
     * enforcement on; with it off nothing is checked.
     */
    private Caller caller(String authorization, boolean bearerToken) {
        String keyId = requestContext.getAccessKeyId();
        return bearerToken && keyId != null
                ? Caller.session(iam.resolveCallerContext(keyId), iam.resolveCallerArns(keyId).orElse(null))
                : Caller.signer(authorization);
    }

    /** The one name the request gives in the header or, where {@code query}, the query parameter; neither twice. */
    private static String named(String header, String parameter, HttpHeaders headers, UriInfo uri, boolean query) {
        List<String> inHeader = headers.getRequestHeaders().getOrDefault(header, List.of());
        List<String> inQuery = query ? uri.getQueryParameters().getOrDefault(parameter, List.of()) : List.of();
        if (inHeader.size() > 1 || inQuery.size() > 1) {
            throw HttpLogBatch.invalid((inHeader.size() > 1 ? "The header " + header
                    : "The query parameter " + parameter) + " is given more than once.");
        }
        String name = inHeader.isEmpty() ? "" : inHeader.getFirst();
        if (!name.isEmpty() && !inQuery.isEmpty()) {
            throw HttpLogBatch.invalid("Both the header " + header + " and the query parameter " + parameter
                    + " are given.");
        }
        String given = inQuery.isEmpty() ? name : inQuery.getFirst();
        if (given.isBlank()) {
            throw HttpLogBatch.invalid("The header " + header + (query ? " or the query parameter " + parameter : "")
                    + " is required.");
        }
        return given;
    }

    private static boolean isOf(HttpHeaders headers, MediaType type) {
        MediaType given = ResteasyRequests.mediaType(headers);
        return given != null && type.getType().equalsIgnoreCase(given.getType())
                && type.getSubtype().equalsIgnoreCase(given.getSubtype());
    }

    /** The body, unpacked where it is gzip's, up to the endpoint's limit. */
    private static byte[] read(HttpHeaders headers, InputStream body, int maxBytes) {
        String encoding = headers.getHeaderString(HttpHeaders.CONTENT_ENCODING);
        boolean gzip = "gzip".equalsIgnoreCase(encoding);
        if (!gzip && encoding != null && !encoding.isBlank() && !"identity".equalsIgnoreCase(encoding)) {
            throw HttpLogBatch.invalid("The Content-Encoding must be gzip or none.");
        }
        byte[] bytes;
        try {
            bytes = (gzip ? new GZIPInputStream(body) : body).readNBytes(maxBytes + 1);
        } catch (IOException e) {
            throw HttpLogBatch.invalid("The request body cannot be read.");
        }
        if (bytes.length > maxBytes) {
            throw HttpLogBatch.tooLarge(maxBytes);
        }
        return bytes;
    }
}
