package io.floci.aws.core.common;

import io.floci.aws.services.cloudwatch.metrics.OtlpMetricsResponses;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;

/**
 * Reformats the error responses of the filters an OTLP metrics request passes before its endpoint.
 * They produce standard JSON errors; this filter translates a refused caller's, and a body's that can't be read,
 * to the OTLP {@code Status} envelope the OTLP spec requires, as the endpoint answers them.
 */
@Provider
@Priority(Priorities.AUTHENTICATION)
@ApplicationScoped
public class OtlpMetricsAuthResponseFilter implements ContainerResponseFilter {

    @Override
    public void filter(ContainerRequestContext request, ContainerResponseContext response) {
        if (!OtlpMetricsResponses.isRequest(request)) {
            return;
        }
        int status = response.getStatus();
        String type = response.getEntity() instanceof AwsErrorResponse error ? error.type() : null;
        boolean refusedCaller = status == 401 || status == 403
                || status == 400 && "IncompleteSignatureException".equals(type);
        boolean unreadableBody = type != null && (status == 400 || status == 413);
        if (!refusedCaller && !unreadableBody) {
            return;
        }
        int httpStatus = refusedCaller ? 403 : status;
        int code = refusedCaller ? 7 : status == 413 ? 8 : 3;
        Response otlpError = OtlpMetricsResponses.error(ResteasyRequests.mediaType(request), httpStatus, code,
                extractMessage(response));
        response.setStatus(httpStatus);
        response.setEntity(otlpError.getEntity());
        String contentType = otlpError.getMediaType() != null
                ? otlpError.getMediaType().toString() : "application/json";
        response.getHeaders().putSingle("Content-Type", contentType);
    }

    private static String extractMessage(ContainerResponseContext response) {
        Object entity = response.getEntity();
        if (entity instanceof AwsErrorResponse err) {
            return err.message();
        }
        return "Authentication failed.";
    }
}
