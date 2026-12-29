package io.floci.aws.core.common;

import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.ext.Provider;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Writes the message of an error in the member the service has it in on AWS, whoever refuses the request: the service
 * or a filter that answers for all of them. The callers inside Floci never come here and read {@code message}. An error
 * whose body is written before it leaves, as DynamoDB's for its checksum, gets the member where it is written.
 */
@Provider
public class ErrorMessageMemberFilter implements ContainerResponseFilter {

    private final ObjectMapper objectMapper;

    @Inject
    public ErrorMessageMemberFilter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public void filter(ContainerRequestContext request, ContainerResponseContext response) {
        if (response.getStatus() < 400
                || !(request.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim claim)
                || claim.protocol().legacy() != ServiceProtocol.JSON) {
            return;
        }
        ObjectNode named = ErrorMessageMembers.named(claim.target(), response.getEntity(), objectMapper);
        if (named != null) {
            response.setEntity(named);
        }
    }
}
