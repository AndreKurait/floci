package io.floci.aws.services.s3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.IamActionRegistry;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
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
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Counts each request to a bucket for the request metrics configurations whose filter selects it, so that the
 * AWS/S3 request metrics ({@link S3RequestMetricsPublisher}) carry one sample per request, as S3 publishes them for a
 * bucket that has a metrics configuration. A request refused before it reaches the bucket, by IAM say, is counted as
 * answered. A bucket with no metrics configuration costs a lookup and nothing else.
 */
@Provider
@ApplicationScoped
// As S3AccessLogFilter: after AwsRequestIdFilter has run its response side, and before IAM, so a refused request
// still has its start time.
@Priority(Priorities.AUTHENTICATION - 1)
public class S3RequestMetricsFilter implements ContainerRequestFilter, ContainerResponseFilter {

    private static final Logger LOG = Logger.getLogger(S3RequestMetricsFilter.class);
    private static final String PENDING = S3RequestMetricsFilter.class.getName() + ".pending";
    private static final String TAGGING_HEADER = "x-amz-tagging";

    /** {@code targets} is null for a browser upload: its form names the account its bucket is in. */
    private record Pending(long nanos, List<S3RequestMetricsActivity.Target> targets, long uploadedBytes,
                           AtomicBoolean registered) {
    }

    private final S3Service s3Service;
    private final S3RequestMetricsActivity activity;
    private final CurrentVertxRequest currentVertxRequest;
    private final boolean enabled;
    private final ResourceInfo resourceInfo;

    @Inject
    public S3RequestMetricsFilter(S3Service s3Service, S3RequestMetricsActivity activity,
                                  CurrentVertxRequest currentVertxRequest, EmulatorConfig config,
                                  @Context ResourceInfo resourceInfo) {
        this.s3Service = s3Service;
        this.activity = activity;
        this.currentVertxRequest = currentVertxRequest;
        this.enabled = config.services().s3().cloudwatchMetricsEnabled()
                && config.services().cloudwatchmetrics().enabled();
        this.resourceInfo = resourceInfo;
    }

    @Override
    public void filter(ContainerRequestContext request) {
        // Through the helper a response filter reads it with: a request routing turned away can name no class.
        if (!enabled || !S3SignatureFilterScope.routedToS3(resourceInfo) || request.getProperty(PENDING) != null) {
            return;
        }
        try {
            List<S3RequestMetricsActivity.Target> targets =
                    S3AccessPointOperationFilter.browserUpload(request) ? null : selectedTargets(request);
            if (targets == null || !targets.isEmpty()) {
                request.setProperty(PENDING, new Pending(System.nanoTime(), targets, uploadedBytes(request),
                        new AtomicBoolean()));
            }
        } catch (RuntimeException unavailable) {
            LOG.debug("Could not capture an S3 request for its request metrics");
        }
    }

    @Override
    public void filter(ContainerRequestContext request, ContainerResponseContext response) {
        if (!(request.getProperty(PENDING) instanceof Pending pending)
                || !pending.registered().compareAndSet(false, true)) {
            return;
        }
        try {
            RoutingContext routing = currentVertxRequest.getCurrent();
            if (routing == null) {
                return;
            }
            double firstByteMillis = elapsedMillis(pending);
            // A browser upload's form is read by now, and the request runs in the account the form names.
            List<S3RequestMetricsActivity.Target> targets =
                    pending.targets() == null ? selectedTargets(request) : pending.targets();
            if (targets.isEmpty()) {
                return;
            }
            String metric = requestMetric(request.getMethod(),
                    IamActionRegistry.routeOperation("s3", request).orElse(null));
            boolean head = "HEAD".equals(request.getMethod());
            routing.addEndHandler(outcome -> {
                if (!outcome.succeeded()) {
                    return;
                }
                try {
                    S3RequestMetricsActivity.Request observed = new S3RequestMetricsActivity.Request(metric,
                            head ? 0 : routing.response().bytesWritten(), pending.uploadedBytes(),
                            routing.response().getStatusCode(), firstByteMillis, elapsedMillis(pending));
                    for (S3RequestMetricsActivity.Target target : targets) {
                        activity.record(target, observed);
                    }
                } catch (RuntimeException unavailable) {
                    LOG.debug("Could not complete an S3 request metrics sample");
                }
            });
        } catch (RuntimeException unavailable) {
            LOG.debug("Could not observe an S3 response for its request metrics");
        }
    }

    private List<S3RequestMetricsActivity.Target> selectedTargets(ContainerRequestContext request) {
        String bucket = request.getUriInfo().getPathParameters().getFirst("bucket");
        return bucket == null ? List.of() : s3Service.requestMetricsBucket(bucket)
                .map(metered -> selectedTargets(request, bucket, metered)).orElse(List.of());
    }

    private List<S3RequestMetricsActivity.Target> selectedTargets(ContainerRequestContext request, String bucket,
                                                                  S3Service.RequestMetricsBucket metered) {
        String key = request.getUriInfo().getPathParameters().getFirst("key");
        List<S3MetricsFilterSpec> specs = new ArrayList<>();
        for (String stored : metered.configurations().values()) {
            S3MetricsFilterSpec.parse(stored).ifPresent(specs::add);
        }
        Map<String, String> objectTags = Map.of();
        if (key != null && !key.isEmpty() && specs.stream().anyMatch(S3MetricsFilterSpec::needsObjectTags)) {
            objectTags = objectTags(request, bucket, key);
        }
        String accessPointArn = s3Service.accessPointMadeThrough();
        List<S3RequestMetricsActivity.Target> targets = new ArrayList<>();
        for (S3MetricsFilterSpec spec : specs) {
            if (spec.matches(key, objectTags, accessPointArn)) {
                targets.add(new S3RequestMetricsActivity.Target(metered.accountId(), metered.region(), bucket,
                        spec.id(), metered.arn(), metered.tags()));
            }
        }
        return targets;
    }

    // A write names the tags it gives the object; any other request reaches the object as it is stored.
    private Map<String, String> objectTags(ContainerRequestContext request, String bucket, String key) {
        String header = request.getHeaderString(TAGGING_HEADER);
        if (header != null) {
            return taggingHeader(header);
        }
        if ("PUT".equals(request.getMethod()) || "POST".equals(request.getMethod())) {
            return Map.of();
        }
        try {
            return s3Service.getObjectTagging(bucket, key);
        } catch (AwsException noObject) {
            return Map.of();
        }
    }

    /** The tags of an {@code x-amz-tagging} header, which is a URL-encoded query string. */
    static Map<String, String> taggingHeader(String header) {
        Map<String, String> tags = new HashMap<>();
        for (String pair : header.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int equals = pair.indexOf('=');
            String name = equals < 0 ? pair : pair.substring(0, equals);
            String value = equals < 0 ? "" : pair.substring(equals + 1);
            tags.put(URLDecoder.decode(name, StandardCharsets.UTF_8), URLDecoder.decode(value, StandardCharsets.UTF_8));
        }
        return tags;
    }

    /** The bytes the client sends: an {@code aws-chunked} body is measured without its chunk framing. */
    private static long uploadedBytes(ContainerRequestContext request) {
        String method = request.getMethod();
        if (!"PUT".equals(method) && !"POST".equals(method)) {
            return 0;
        }
        String decoded = request.getHeaderString("x-amz-decoded-content-length");
        String length = decoded != null ? decoded : request.getHeaderString("Content-Length");
        if (length == null) {
            return 0;
        }
        try {
            return Math.max(0, Long.parseLong(length.trim()));
        } catch (NumberFormatException malformed) {
            return 0;
        }
    }

    /**
     * The request-count metric a request adds to besides AllRequests: the listings and the select are named by
     * their operation, a batch delete counts as a delete as S3 documents it, and any other request by its HTTP method.
     */
    static String requestMetric(String method, String operation) {
        if (operation != null && operation.startsWith("List")) {
            return S3RequestMetricsActivity.LIST_REQUESTS;
        }
        if ("SelectObjectContent".equals(operation)) {
            return S3RequestMetricsActivity.SELECT_REQUESTS;
        }
        if ("DeleteObjects".equals(operation)) {
            return S3RequestMetricsActivity.DELETE_REQUESTS;
        }
        return switch (method == null ? "" : method) {
            case "GET" -> S3RequestMetricsActivity.GET_REQUESTS;
            case "PUT" -> S3RequestMetricsActivity.PUT_REQUESTS;
            case "DELETE" -> S3RequestMetricsActivity.DELETE_REQUESTS;
            case "HEAD" -> S3RequestMetricsActivity.HEAD_REQUESTS;
            default -> S3RequestMetricsActivity.POST_REQUESTS;
        };
    }

    private static double elapsedMillis(Pending pending) {
        return (System.nanoTime() - pending.nanos()) / 1_000_000.0;
    }
}
