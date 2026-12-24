package io.floci.aws.services.mwaa;

import io.floci.aws.core.common.AuthorizedValues;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.mwaa.model.InvokeRestApiRequest;
import io.floci.aws.services.mwaa.proxy.AirflowUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Whom the caller of a web login or a REST API call is in Airflow, by what IAM enforcement decided of them. */
class MwaaControllerTest {

    private static final InvokeRestApiRequest DAGS = new InvokeRestApiRequest("/dags", "GET", null, null);

    private final MwaaService service = mock(MwaaService.class);
    private final IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
    private final RequestContext request = new RequestContext();
    private final MwaaController controller = new MwaaController(service, new ObjectMapper(), mock(IamService.class),
            new RegionResolver("us-east-1", "000000000000"), request, mock(MwaaEnvironmentKeys.class), enforcement);

    @BeforeEach
    void answers() {
        when(service.createWebLoginToken(any(), any(), any())).thenReturn(Map.of());
        when(service.invokeRestApi(any(), any(), any())).thenReturn(Map.of());
    }

    /** Catches: a caller whose roles enforcement did not decide becoming the environment's admin. */
    @Test
    void aCallerWhoseRolesEnforcementDidNotDecideIsRefused() {
        when(enforcement.enforces()).thenReturn(true);
        request.setAccessKeyId("ASIAUNMAPPED");

        AwsException login = assertThrows(AwsException.class, () -> controller.createWebLoginToken("etl"));
        AwsException call = assertThrows(AwsException.class, () -> controller.invokeRestApi("etl", DAGS));

        assertEquals("AccessDeniedException", login.getErrorCode());
        assertEquals(403, login.getHttpStatus());
        assertEquals("User is not authorized to perform: airflow:CreateWebLoginToken", login.getMessage());
        assertEquals("User is not authorized to perform: airflow:InvokeRestApi", call.getMessage());
        verifyNoInteractions(service);
    }

    @Test
    void theRootKeyEnforcementLetsThroughAndAnyCallerWithoutItAreTheAdmin() {
        when(enforcement.enforces()).thenReturn(true);
        request.setAccessKeyId(SigV4RequestValidator.LEGACY_ACCESS_KEY_ID);
        assertEquals(AirflowUser.ADMIN, signedIn());

        when(enforcement.enforces()).thenReturn(false);
        request.setAccessKeyId("ASIAUNMAPPED");
        assertEquals(AirflowUser.ADMIN, signedIn());
    }

    @Test
    void aCallerHasTheRolesEnforcementAllowedThem() {
        when(enforcement.enforces()).thenReturn(true);
        request.setAccessKeyId("AKIAANA");
        request.setAuthorizedValues(new AuthorizedValues(List.of("Viewer"), List.of("Admin", "Viewer")));

        assertEquals(List.of("Viewer"), signedIn().roles());
    }

    private AirflowUser signedIn() {
        controller.invokeRestApi("etl", DAGS);
        ArgumentCaptor<AirflowUser> user = ArgumentCaptor.forClass(AirflowUser.class);
        verify(service, atLeastOnce()).invokeRestApi(eq("etl"), eq(DAGS), user.capture());
        return user.getValue();
    }
}
