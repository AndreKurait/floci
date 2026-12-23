package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.aps.model.LoggingConfiguration;
import io.floci.aws.services.aps.model.RequestReceipt;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InOrder;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * A caller who makes, changes or removes a workspace's logging or query logging configuration sets up, changes or
 * removes a CloudWatch Logs delivery, so with IAM enforcement on it must be allowed that as well, on every resource:
 * {@code logs:CreateLogDelivery}, {@code logs:UpdateLogDelivery} or {@code logs:DeleteLogDelivery}. It is asked
 * before the request is read, so a refused request stores nothing; a describe asks nothing.
 */
class ApsLoggingDeliveryPermissionTest {

    private static final String WORKSPACE = "ws-00000000-0000-4000-8000-000000000000";
    private static final String GROUP_ARN = "arn:aws:logs:us-east-1:000000000000:log-group:/aws/vendedlogs/amp:*";
    private static final String CALLER = "AWS4-HMAC-SHA256 Credential=AKIACALLER/20261220/us-east-1/aps/aws4_request, "
            + "SignedHeaders=host, Signature=abc";

    /** Each call that changes a delivery, with the action it needs and a request the controller refuses once read. */
    private enum Change {
        CREATE_LOGGING("logs:CreateLogDelivery") {
            @Override
            void call(ApsController controller, HttpHeaders headers, UriInfo uri) {
                controller.createLoggingConfiguration(headers, uri, WORKSPACE, Map.of("notAMember", "x"));
            }
        },
        UPDATE_LOGGING("logs:UpdateLogDelivery") {
            @Override
            void call(ApsController controller, HttpHeaders headers, UriInfo uri) {
                controller.updateLoggingConfiguration(headers, uri, WORKSPACE, Map.of("notAMember", "x"));
            }
        },
        DELETE_LOGGING("logs:DeleteLogDelivery") {
            @Override
            void call(ApsController controller, HttpHeaders headers, UriInfo uri) {
                controller.deleteLoggingConfiguration(headers, uri, WORKSPACE, "not a token");
            }
        },
        CREATE_QUERY_LOGGING("logs:CreateLogDelivery") {
            @Override
            void call(ApsController controller, HttpHeaders headers, UriInfo uri) {
                controller.createQueryLoggingConfiguration(headers, uri, WORKSPACE, Map.of("notAMember", "x"));
            }
        },
        UPDATE_QUERY_LOGGING("logs:UpdateLogDelivery") {
            @Override
            void call(ApsController controller, HttpHeaders headers, UriInfo uri) {
                controller.updateQueryLoggingConfiguration(headers, uri, WORKSPACE, Map.of("notAMember", "x"));
            }
        },
        DELETE_QUERY_LOGGING("logs:DeleteLogDelivery") {
            @Override
            void call(ApsController controller, HttpHeaders headers, UriInfo uri) {
                controller.deleteQueryLoggingConfiguration(headers, uri, WORKSPACE, "not a token");
            }
        };

        private final String action;

        Change(String action) {
            this.action = action;
        }

        abstract void call(ApsController controller, HttpHeaders headers, UriInfo uri);
    }

    private final ApsService service = mock(ApsService.class);
    private final IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
    private final HttpHeaders headers = mock(HttpHeaders.class);
    private final UriInfo uri = mock(UriInfo.class);
    private final RegionResolver regions = new RegionResolver("us-east-1", "000000000000");
    private ApsController controller;

    @BeforeEach
    void aSignedCaller() {
        when(headers.getHeaderString(HttpHeaders.AUTHORIZATION)).thenReturn(CALLER);
        when(uri.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        controller = new ApsController(service, regions, JacksonConfig.jsonMapper(), enforcement,
                mock(ApsWorkspaceKeys.class));
    }

    @ParameterizedTest
    @EnumSource(Change.class)
    void aCallerRefusedTheDeliveryActionIsRefusedBeforeTheRequestIsRead(Change change) {
        doThrow(new AwsException("AccessDenied", "User: x is not authorized to perform: " + change.action, 403))
                .when(enforcement).authorizeAdditionalResource(CALLER, change.action, "*");

        AwsException refused = assertThrows(AwsException.class, () -> change.call(controller, headers, uri));

        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertEquals(403, refused.getHttpStatus());
        assertEquals("User: x is not authorized to perform: " + change.action, refused.getMessage());
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @EnumSource(Change.class)
    void aCallerAllowedTheDeliveryActionGoesOnToTheRequestsOwnChecks(Change change) {
        // Allowed, the request is read, and refused as the request it is: not one of the workspace's operation.
        AwsException invalid = assertThrows(AwsException.class, () -> change.call(controller, headers, uri));

        assertEquals(400, invalid.getHttpStatus());
        verify(enforcement).authorizeAdditionalResource(CALLER, change.action, "*");
        verifyNoMoreInteractions(enforcement);
        verifyNoInteractions(service);
    }

    @Test
    void theDeliveryIsAuthorizedBeforeTheConfigurationIsStored() {
        LoggingConfiguration stored = new LoggingConfiguration();
        stored.setStatus("ACTIVE");
        when(service.createLoggingConfiguration("us-east-1", WORKSPACE, GROUP_ARN, null)).thenReturn(stored);
        when(service.updateLoggingConfiguration("us-east-1", WORKSPACE, GROUP_ARN, null))
                .thenReturn(mock(RequestReceipt.class));

        assertEquals(202, controller.createLoggingConfiguration(headers, uri, WORKSPACE,
                Map.of("logGroupArn", GROUP_ARN)).getStatus());
        assertEquals(202, controller.updateLoggingConfiguration(headers, uri, WORKSPACE,
                Map.of("logGroupArn", GROUP_ARN)).getStatus());
        assertEquals(202, controller.deleteLoggingConfiguration(headers, uri, WORKSPACE, null).getStatus());

        InOrder order = inOrder(enforcement, service);
        order.verify(enforcement).authorizeAdditionalResource(CALLER, "logs:CreateLogDelivery", "*");
        order.verify(service).createLoggingConfiguration("us-east-1", WORKSPACE, GROUP_ARN, null);
        order.verify(enforcement).authorizeAdditionalResource(CALLER, "logs:UpdateLogDelivery", "*");
        order.verify(service).updateLoggingConfiguration("us-east-1", WORKSPACE, GROUP_ARN, null);
        order.verify(enforcement).authorizeAdditionalResource(CALLER, "logs:DeleteLogDelivery", "*");
        order.verify(service).deleteLoggingConfiguration("us-east-1", WORKSPACE, null);
    }

    @Test
    void aRefusalThatIsNotOfThePermissionIsAnsweredAsItIs() {
        AwsException expired = new AwsException("ExpiredToken", "The security token included in the request is"
                + " expired", 403);
        doThrow(expired).when(enforcement).authorizeAdditionalResource(anyString(), anyString(), anyString());

        assertSame(expired, assertThrows(AwsException.class,
                () -> Change.CREATE_LOGGING.call(controller, headers, uri)));
        verifyNoInteractions(service);
    }

    @Test
    void aDescribeAsksNoDeliveryAction() {
        AwsException none = new AwsException("ResourceNotFoundException", "no configuration", 404);
        when(service.describeLoggingConfiguration(any(), any())).thenThrow(none);
        when(service.describeQueryLoggingConfiguration(any(), any())).thenThrow(none);

        assertSame(none, assertThrows(AwsException.class,
                () -> controller.describeLoggingConfiguration(WORKSPACE)));
        assertSame(none, assertThrows(AwsException.class,
                () -> controller.describeQueryLoggingConfiguration(WORKSPACE)));

        verifyNoInteractions(enforcement);
    }

    @ParameterizedTest
    @EnumSource(Change.class)
    void aControllerWithNoRequestFilterChangesNoDelivery(Change change) {
        ApsController unfiltered = new ApsController(service, regions, JacksonConfig.jsonMapper(),
                mock(ApsWorkspaceKeys.class));

        assertThrows(IllegalStateException.class, () -> change.call(unfiltered, headers, uri));

        verifyNoInteractions(service);
    }
}
