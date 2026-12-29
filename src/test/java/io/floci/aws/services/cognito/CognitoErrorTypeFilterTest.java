package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsProtocolClaimFilter;
import io.floci.aws.core.common.ProtocolClaim;
import io.floci.aws.core.common.ServiceDescriptor;
import io.floci.aws.core.common.WireProtocol;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static io.floci.aws.testing.InlineMocks.inlineMock;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CognitoErrorTypeFilterTest {

    @ParameterizedTest
    @CsvSource({
            "cognito-idp, AWS_JSON_1_1, 400, NotAuthorizedException:",
            "cognito-identity, AWS_JSON_1_1, 400, NotAuthorizedException:",
            "cognito-idp, AWS_JSON_1_1, 200,",
            "cognito-idp, REST, 400,",
            "kms, AWS_JSON_1_1, 400,",
    })
    void onlyARefusalOfCognitosApisNamesItsErrorInTheHeader(String service, WireProtocol protocol, int status,
                                                            String expected) {
        ServiceDescriptor descriptor = inlineMock(ServiceDescriptor.class);
        when(descriptor.externalKey()).thenReturn(service);
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY))
                .thenReturn(new ProtocolClaim(protocol, descriptor, "InitiateAuth", null));
        MultivaluedMap<String, Object> headers = new MultivaluedHashMap<>();
        ContainerResponseContext response = mock(ContainerResponseContext.class);
        when(response.getStatus()).thenReturn(status);
        when(response.getHeaders()).thenReturn(headers);
        when(response.getEntity()).thenReturn(new AwsErrorResponse("NotAuthorizedException", "refused"));

        new CognitoErrorTypeFilter().filter(request, response);

        assertEquals(expected, headers.getFirst("X-Amzn-Errortype"));
    }
}
