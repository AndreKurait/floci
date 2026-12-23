package io.floci.aws.services.xray;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.XRayTraceIds;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Records the segments a traced service writes to X-Ray: a REST API stage with tracing on, a state machine
 * with tracing on, and a Lambda function whose tracing mode is {@code Active}. They go into the same store
 * {@code PutTraceSegments} fills, so {@code BatchGetTraces}, {@code GetTraceSummaries} and the service graph
 * return them.
 *
 * <p>A traced stage names itself the current trace of its thread while it runs, so a Lambda function it
 * invokes on that thread continues the trace instead of starting one: the function's segments take the
 * stage's segment as their parent, and the trace header the runtime sees carries the same {@code Root}.
 * A traced execution does the same from any thread by handing the header to the functions its tasks invoke.
 * A request whose {@code X-Amzn-Trace-Id} says {@code Sampled=0} is not recorded, as in AWS.
 */
@ApplicationScoped
public class XraySegmentRecorder {

    public static final String API_GATEWAY_ORIGIN = "AWS::ApiGateway::Stage";
    public static final String STATE_MACHINE_ORIGIN = "AWS::StepFunctions::StateMachine";
    public static final String LAMBDA_ORIGIN = "AWS::Lambda";
    public static final String LAMBDA_FUNCTION_ORIGIN = "AWS::Lambda::Function";

    private static final Logger LOG = Logger.getLogger(XraySegmentRecorder.class);
    private static final int FIRST_CLIENT_ERROR = 400;
    private static final int FIRST_SERVER_ERROR = 500;
    private static final int TOO_MANY_REQUESTS = 429;

    private final XrayService xrayService;
    private final EmulatorConfig config;
    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();
    private final ThreadLocal<Trace> current = new ThreadLocal<>();

    @Inject
    public XraySegmentRecorder(XrayService xrayService, EmulatorConfig config) {
        this.xrayService = xrayService;
        this.config = config;
    }

    /**
     * One service's segment in a trace: the trace it belongs to, the segment that called it (null when
     * the request carried none), its own id and when it started, in epoch seconds.
     */
    public record Trace(String accountId, String region, String traceId, String upstreamParentId,
                        String segmentId, double startTime) {

        /** The header a downstream service is sent: this segment is its parent. */
        public String header() {
            return XRayTraceIds.format(traceId, segmentId, "1");
        }
    }

    /** A Lambda invocation in flight: its service segment, and the id its function segment will carry. */
    public record LambdaInvocation(Trace trace, String functionSegmentId) {

        /** The header the function's runtime sees: the function segment is the parent of what it calls. */
        public String header() {
            return XRayTraceIds.format(trace.traceId(), functionSegmentId, "1");
        }
    }

    /** What a REST API stage reports about a request it served. */
    public record StageRequest(String apiName, String apiId, String stageName, String resourceArn,
                               String requestId, String method, String url, String userAgent,
                               String clientIp, int status) {
    }

    /**
     * Starts this service's segment of the trace {@code receivedHeader} names, or of a new trace when it names none.
     * Empty when X-Ray is off or the caller's header says the request is not sampled.
     */
    public Optional<Trace> begin(String accountId, String region, String receivedHeader) {
        if (!config.services().xray().enabled()) {
            return Optional.empty();
        }
        XRayTraceIds.Header received = XRayTraceIds.parse(receivedHeader);
        if ("0".equals(received.sampled())) {
            return Optional.empty();
        }
        Instant now = Instant.now();
        String traceId = received.root() != null
                ? received.root().toLowerCase(Locale.ROOT) : XRayTraceIds.traceId(now.getEpochSecond());
        String upstream = received.parent() != null ? received.parent().toLowerCase(Locale.ROOT) : null;
        return Optional.of(new Trace(accountId, region, traceId, upstream, XRayTraceIds.segmentId(), epochSeconds(now)));
    }

    /** Makes {@code trace} the one a service called on this thread continues, until {@link #takeCurrent()}. */
    public void makeCurrent(Trace trace) {
        current.set(trace);
    }

    /** Ends the current trace of this thread, returning it for the caller to record. */
    public Optional<Trace> takeCurrent() {
        Trace trace = current.get();
        current.remove();
        return Optional.ofNullable(trace);
    }

    /** Records the segment of a traced REST API stage once it has answered. */
    public void recordStage(Trace trace, StageRequest request) {
        Map<String, Object> segment = segment(trace, trace.segmentId(), trace.upstreamParentId(),
                request.apiName() + "/" + request.stageName(), API_GATEWAY_ORIGIN, epochSeconds(Instant.now()));
        if (request.resourceArn() != null) {
            segment.put("resource_arn", request.resourceArn());
        }
        Map<String, Object> gateway = new LinkedHashMap<>();
        gateway.put("account_id", trace.accountId());
        gateway.put("rest_api_id", request.apiId());
        gateway.put("stage", request.stageName());
        gateway.put("request_id", request.requestId());
        segment.put("aws", Map.of("api_gateway", gateway));
        Map<String, Object> http = new LinkedHashMap<>();
        Map<String, Object> httpRequest = new LinkedHashMap<>();
        httpRequest.put("method", request.method());
        httpRequest.put("url", request.url());
        if (request.userAgent() != null) {
            httpRequest.put("user_agent", request.userAgent());
        }
        if (request.clientIp() != null) {
            httpRequest.put("client_ip", request.clientIp());
        }
        http.put("request", httpRequest);
        http.put("response", Map.of("status", request.status()));
        segment.put("http", http);
        flagStatus(segment, request.status());
        put(trace, List.of(segment));
    }

    /**
     * Records the segment of a traced execution of a state machine once it has ended. {@code failed} marks an
     * execution that ended FAILED or TIMED_OUT as a fault and {@code stopped} one that was stopped as an error,
     * the way a stage marks a 5xx and a 4xx.
     */
    public void recordStateMachine(Trace trace, String stateMachineName, String stateMachineArn, boolean failed,
                                   boolean stopped) {
        Map<String, Object> segment = segment(trace, trace.segmentId(), trace.upstreamParentId(), stateMachineName,
                STATE_MACHINE_ORIGIN, epochSeconds(Instant.now()));
        segment.put("resource_arn", stateMachineArn);
        segment.put("aws", Map.of("account_id", trace.accountId()));
        if (failed) {
            segment.put("fault", true);
        } else if (stopped) {
            segment.put("error", true);
        }
        put(trace, List.of(segment));
    }

    /** The header of the trace this thread is in, or null when it is in none. */
    public String currentHeader() {
        Trace trace = current.get();
        return trace != null ? trace.header() : null;
    }

    /**
     * Starts the segments of an invocation of an {@code Active} function. The trace it continues is the one
     * {@code receivedHeader} names, else the one the calling thread is in, else a new one.
     */
    public Optional<LambdaInvocation> beginLambda(String accountId, String region, String receivedHeader) {
        String received = receivedHeader != null ? receivedHeader : currentHeader();
        return begin(accountId, region, received)
                .map(trace -> new LambdaInvocation(trace, XRayTraceIds.segmentId()));
    }

    /** Records the two segments Lambda writes for an invocation: the service's and the function's. */
    public void recordLambda(LambdaInvocation invocation, String functionName, String functionArn,
                             String requestId, boolean fault) {
        Trace trace = invocation.trace();
        double end = epochSeconds(Instant.now());
        Map<String, Object> service = segment(trace, trace.segmentId(), trace.upstreamParentId(), functionName,
                LAMBDA_ORIGIN, end);
        service.put("resource_arn", functionArn);
        service.put("aws", Map.of("account_id", trace.accountId()));
        Map<String, Object> function = segment(trace, invocation.functionSegmentId(), trace.segmentId(), functionName,
                LAMBDA_FUNCTION_ORIGIN, end);
        function.put("resource_arn", functionArn);
        Map<String, Object> aws = new LinkedHashMap<>();
        aws.put("account_id", trace.accountId());
        aws.put("request_id", requestId);
        function.put("aws", aws);
        if (fault) {
            service.put("fault", true);
            function.put("fault", true);
        }
        put(trace, List.of(service, function));
    }

    private static Map<String, Object> segment(Trace trace, String id, String parentId, String name, String origin,
                                               double endTime) {
        Map<String, Object> segment = new LinkedHashMap<>();
        segment.put("trace_id", trace.traceId());
        segment.put("id", id);
        if (parentId != null) {
            segment.put("parent_id", parentId);
        }
        segment.put("name", name);
        segment.put("origin", origin);
        segment.put("start_time", trace.startTime());
        segment.put("end_time", Math.max(endTime, trace.startTime()));
        return segment;
    }

    private static void flagStatus(Map<String, Object> segment, int status) {
        if (status >= FIRST_SERVER_ERROR) {
            segment.put("fault", true);
        } else if (status >= FIRST_CLIENT_ERROR) {
            segment.put("error", true);
            if (status == TOO_MANY_REQUESTS) {
                segment.put("throttle", true);
            }
        }
    }

    private static double epochSeconds(Instant instant) {
        return instant.getEpochSecond() + instant.getNano() / 1_000_000_000.0;
    }

    /**
     * Stores the documents in the account and Region of the traced service. A refused document is logged and
     * dropped: a trace must never fail the request it describes.
     */
    private void put(Trace trace, List<Map<String, Object>> segments) {
        try {
            List<String> documents = new ArrayList<>();
            for (Map<String, Object> segment : segments) {
                documents.add(objectMapper.writeValueAsString(segment));
            }
            List<XrayService.UnprocessedSegment> refused = RequestScopes.callAs(trace.accountId(), trace.region(),
                    () -> xrayService.putTraceSegments(documents, trace.region()));
            for (XrayService.UnprocessedSegment segment : refused) {
                LOG.warnv("X-Ray refused segment {0} of trace {1}: {2}", segment.id(), trace.traceId(),
                        segment.message());
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not record the X-Ray segments of trace {0}", trace.traceId());
        }
    }
}
