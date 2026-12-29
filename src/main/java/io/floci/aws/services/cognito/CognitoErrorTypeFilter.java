package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsProtocolClaimFilter;
import io.floci.aws.core.common.AwsRestJsonErrorHeaderFilter;
import io.floci.aws.core.common.ProtocolClaim;
import io.floci.aws.core.common.WireProtocol;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.ext.Provider;

import java.util.Set;

/**
 * Names a refusal's error in {@code x-amzn-ErrorType} too, as user pools and identity pools do on AWS beside the
 * body's {@code __type}, with the colon AWS puts after it. Other services of the JSON protocol send the body alone.
 */
@Provider
public class CognitoErrorTypeFilter implements ContainerResponseFilter {

    private static final Set<String> SERVICES = Set.of("cognito-idp", "cognito-identity");

    @Override
    public void filter(ContainerRequestContext request, ContainerResponseContext response) {
        if (response.getStatus() < 400
                || response.getHeaderString(AwsRestJsonErrorHeaderFilter.ERROR_TYPE_HEADER) != null
                || !(request.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim claim)
                || claim.protocol() != WireProtocol.AWS_JSON_1_1 || claim.service() == null
                || !SERVICES.contains(claim.service().externalKey())) {
            return;
        }
        AwsRestJsonErrorHeaderFilter.errorType(response.getEntity()).ifPresent(type ->
                response.getHeaders().putSingle(AwsRestJsonErrorHeaderFilter.ERROR_TYPE_HEADER, type + ":"));
    }
}
