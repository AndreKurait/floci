package io.floci.aws.core.common;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.ext.Provider;

/**
 * Gives every answer to a request of the AWS JSON protocols their media type, as AWS does: a success without a body
 * too, and a refusal by a filter that answers for all protocols. An answer in a type of its own, such as an event
 * stream, keeps it, and a request sent as plain {@code application/json} is answered as such.
 */
@Provider
public class AwsJsonContentTypeFilter implements ContainerResponseFilter {

    @Override
    public void filter(ContainerRequestContext request, ContainerResponseContext response) {
        String protocolType = protocolType(request);
        if (protocolType != null && isPlainJson(response.getMediaType(), true)) {
            response.getHeaders().putSingle(HttpHeaders.CONTENT_TYPE, protocolType);
        }
    }

    /** The media type of the AWS JSON protocol the request was sent in, null for one sent in no such type. */
    private static String protocolType(ContainerRequestContext request) {
        if (!(request.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim claim)
                || isPlainJson(ResteasyRequests.mediaType(request), false)) {
            return null;
        }
        return switch (claim.protocol()) {
            case AWS_JSON_1_0 -> AwsJsonController.CONTENT_TYPE_AWS_JSON_1_0;
            case AWS_JSON_1_1 -> AwsJson11Controller.CONTENT_TYPE_AWS_JSON_1_1;
            default -> null;
        };
    }

    private static boolean isPlainJson(MediaType type, boolean whenAbsent) {
        return type == null ? whenAbsent : MediaType.APPLICATION_JSON_TYPE.isCompatible(type);
    }
}
