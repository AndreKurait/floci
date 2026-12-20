package io.floci.aws.services.sagemaker;

import com.github.dockerjava.api.model.AuthConfig;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.ecr.registry.EcrWorkloadImagePull;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SageMakerImagePullServiceTest {
    private static final String ACCOUNT = "111111111111";
    private static final String ROLE = "arn:aws:iam::111111111111:role/sagemaker";
    private static final String TRAINING_JOB = "arn:aws:sagemaker:us-east-1:111111111111:training-job/train";
    private static final String IMAGE = "111111111111.dkr.ecr.us-east-1.amazonaws.com/algo:latest";

    private EmulatorConfig config;
    private ServiceRoleAuthorizer roles;
    private EcrWorkloadImagePull credentials;
    private SageMakerImagePullService service;
    private Function<Supplier<AuthConfig>, String> operation;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        roles = mock(ServiceRoleAuthorizer.class);
        credentials = mock(EcrWorkloadImagePull.class);
        operation = mock(Function.class);
        when(roles.refusal(anyString(), anyString(), anyString(), anyString(), any())).thenReturn(Optional.empty());
        when(credentials.withAuthenticatedRolePull(anyString(), anyString(), anyString(), any()))
                .thenReturn("pulled");
        service = new SageMakerImagePullService(config, roles, credentials);
    }

    @Test
    void theExecutionRoleIsCheckedAsASageMakerPrincipalAndPullsWithTheResourcesArn() {
        assertEquals("pulled", service.pull(ACCOUNT, ROLE, TRAINING_JOB, IMAGE, operation));

        verify(roles).refusal(ROLE, ACCOUNT, ServicePrincipals.of("sagemaker"), TRAINING_JOB, List.of());
        verify(credentials).withAuthenticatedRolePull(IMAGE, ROLE, TRAINING_JOB, operation);
        verifyNoInteractions(operation);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"  "})
    void aResourceWithoutAnExecutionRoleIsRefusedBeforeAnyPull(String role) {
        AwsException refused = assertThrows(AwsException.class,
                () -> service.pull(ACCOUNT, role, TRAINING_JOB, IMAGE, operation));

        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("execution role"), refused.getMessage());
        verifyNoInteractions(credentials, operation);
    }

    @Test
    void aRoleSageMakerMayNotAssumeIsRefusedWithTheTrustReason() {
        when(roles.refusal(anyString(), anyString(), anyString(), anyString(), any()))
                .thenReturn(Optional.of("trust policy does not allow sagemaker"));

        AwsException refused = assertThrows(AwsException.class,
                () -> service.pull(ACCOUNT, ROLE, TRAINING_JOB, IMAGE, operation));

        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("trust policy"), refused.getMessage());
        verify(credentials, never()).withAuthenticatedRolePull(anyString(), anyString(), anyString(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:lambda:us-east-1:111111111111:function:f",
            "arn:aws:sagemaker:us-east-1:222222222222:training-job/train",
            "not-an-arn"})
    void aResourceWithoutASageMakerIdentityInTheRolesAccountIsRefused(String source) {
        assertThrows(AwsException.class, () -> service.pull(ACCOUNT, ROLE, source, IMAGE, operation));

        verifyNoInteractions(credentials, operation);
    }

    @Test
    void aPathStyleImageOnAHostFlociServesIsAuthorizedLikeAnAwsHostedOne() {
        when(config.hostname()).thenReturn(Optional.of("registry.floci.test"));
        when(config.port()).thenReturn(4566);
        String served = "registry.floci.test:4566/111111111111/us-east-1/algo:latest";

        assertEquals("pulled", service.pull(ACCOUNT, ROLE, TRAINING_JOB, served, operation));
        verify(credentials).withAuthenticatedRolePull(served, ROLE, TRAINING_JOB, operation);
        assertThrows(AwsException.class, () -> service.pull(ACCOUNT, null, TRAINING_JOB, served, operation));

        when(operation.apply(null)).thenReturn("original");
        assertEquals("original", service.pull(ACCOUNT, null, TRAINING_JOB,
                "other.example:4566/111111111111/us-east-1/algo:latest", operation));
    }

    @Test
    void withoutEnforcementOrForAnImageOutsideEcrNoCredentialIsIssued() {
        when(operation.apply(null)).thenReturn("original");
        assertEquals("original", service.pull(ACCOUNT, null, TRAINING_JOB, "public.example/algo:1", operation));
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        assertEquals("original", service.pull(ACCOUNT, null, null, IMAGE, operation));
        verifyNoInteractions(credentials, roles);
    }
}
