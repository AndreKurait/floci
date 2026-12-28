package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.ResteasyRequests;
import io.floci.aws.services.cloudwatch.metrics.OtlpMetricsResponses;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;

import java.util.Map;
import java.util.Set;

/**
 * Gives a request the HTTP ingestion endpoints of CloudWatch Logs refuse the status their pages list, whether the
 * endpoint refused it or a filter did before: 401 for a credential that is missing or not good, 403 for missing
 * permissions, 404 for a log group or stream there is none of. The OTLP endpoint answers with the {@code Status}
 * message its protocol has for an error, in the encoding of the request.
 */
@Provider
@Priority(Priorities.AUTHENTICATION)
@ApplicationScoped
public class LogsHttpResponseFilter implements ContainerResponseFilter {

    private static final Set<String> PATHS = Set.of(LogsHttpController.OTLP_PATH, LogsHttpController.COLLECTOR_PATH,
            LogsHttpController.LINES_PATH, LogsHttpController.STRUCTURED_PATH);
    private static final Set<String> UNAUTHENTICATED = Set.of("MissingAuthenticationTokenException",
            "IncompleteSignatureException", "InvalidSignatureException", "UnrecognizedClientException",
            "ExpiredTokenException");

    @Override
    public void filter(ContainerRequestContext request, ContainerResponseContext response) {
        String path = HttpMethod.POST.equalsIgnoreCase(request.getMethod()) ? path(request) : "";
        AwsErrorResponse error = PATHS.contains(path) ? error(response) : null;
        if (error == null) {
            return;
        }
        int status = UNAUTHENTICATED.contains(error.type()) ? 401 : switch (error.type()) {
            case "AccessDeniedException" -> 403;
            case "ResourceNotFoundException" -> 404;
            default -> response.getStatus();
        };
        response.setStatus(status);
        if (LogsHttpController.OTLP_PATH.equals(path)) {
            MediaType type = ResteasyRequests.mediaType(request);
            Response translated = OtlpMetricsResponses.error(type, status, code(status), error.message());
            response.setEntity(translated.getEntity());
            response.getHeaders().putSingle(HttpHeaders.CONTENT_TYPE, translated.getMediaType().toString());
        }
    }

    /** The error of a refusal, which gives its code in the body or, as for an unsigned request, in a header alone. */
    private static AwsErrorResponse error(ContainerResponseContext response) {
        return switch (response.getEntity()) {
            case AwsErrorResponse error -> error;
            case Map<?, ?> body when response.getHeaderString("x-amzn-ErrorType") != null ->
                    new AwsErrorResponse(response.getHeaderString("x-amzn-ErrorType"),
                            String.valueOf(body.get("message")));
            case null, default -> null;
        };
    }

    private static String path(ContainerRequestContext request) {
        String path = request.getUriInfo() == null ? "" : request.getUriInfo().getPath();
        String rooted = path.startsWith("/") ? path : "/" + path;
        return rooted.endsWith("/") ? rooted.substring(0, rooted.length() - 1) : rooted;
    }

    /** The gRPC status code of an HTTP one, as {@code google.rpc.Code} pairs them. */
    private static int code(int status) {
        return switch (status) {
            case 400, 413 -> 3;
            case 401 -> 16;
            case 403 -> 7;
            case 404 -> 5;
            case 429 -> 8;
            case 503 -> 14;
            default -> 13;
        };
    }
}
