package io.floci.aws.services.codebuild;

import com.github.dockerjava.api.model.AuthConfig;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.codebuild.model.Project;
import io.floci.aws.services.codebuild.model.ProjectEnvironment;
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
class CodeBuildImagePullServiceTest {
    private static final String ACCOUNT = "111111111111";
    private static final String PROJECT = "arn:aws:codebuild:us-east-1:111111111111:project/builder";
    private static final String ROLE = "arn:aws:iam::111111111111:role/build";
    private static final String IMAGE = "111111111111.dkr.ecr.us-east-1.amazonaws.com/builder:latest";

    private EmulatorConfig config;
    private ServiceRoleAuthorizer roles;
    private EcrWorkloadImagePull credentials;
    private CodeBuildImagePullService service;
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
                .thenReturn("service-role");
        when(credentials.withCodeBuildPull(anyString(), anyString(), any())).thenReturn("codebuild");
        service = new CodeBuildImagePullService(config, roles, credentials);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"CODEBUILD"})
    void theDefaultCredentialsPullAsCodeBuildItselfAgainstTheRepositoryPolicy(String type) {
        ProjectEnvironment environment = environment(type == null || type.isEmpty() ? null : type);

        assertEquals("codebuild", service.pull(project(ROLE), ROLE, environment, IMAGE, operation));

        verify(credentials).withCodeBuildPull(IMAGE, PROJECT, operation);
        verifyNoInteractions(roles, operation);
    }

    @Test
    void serviceRoleCredentialsPullWithTheProjectsRoleCheckedAsACodeBuildPrincipal() {
        assertEquals("service-role", service.pull(project(ROLE), ROLE, environment("SERVICE_ROLE"), IMAGE, operation));

        verify(roles).refusal(ROLE, ACCOUNT, ServicePrincipals.of("codebuild"), PROJECT, List.of());
        verify(credentials).withAuthenticatedRolePull(IMAGE, ROLE, PROJECT, operation);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"  "})
    void serviceRoleCredentialsWithoutAServiceRoleAreRefusedBeforeAnyPull(String role) {
        AwsException refused = assertThrows(AwsException.class,
                () -> service.pull(project(role), role, environment("SERVICE_ROLE"), IMAGE, operation));

        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("serviceRole"), refused.getMessage());
        verifyNoInteractions(credentials, operation);
    }

    @Test
    void aServiceRoleCodeBuildMayNotAssumeIsRefusedWithTheTrustReason() {
        when(roles.refusal(anyString(), anyString(), anyString(), anyString(), any()))
                .thenReturn(Optional.of("trust policy does not allow codebuild"));

        AwsException refused = assertThrows(AwsException.class,
                () -> service.pull(project(ROLE), ROLE, environment("SERVICE_ROLE"), IMAGE, operation));

        assertTrue(refused.getMessage().contains("trust policy"), refused.getMessage());
        verify(credentials, never()).withAuthenticatedRolePull(anyString(), anyString(), anyString(), any());
    }

    @Test
    void aPathStyleImageOnAHostFlociServesIsAuthorizedLikeAnAwsHostedOne() {
        when(config.hostname()).thenReturn(Optional.of("registry.floci.test"));
        when(config.port()).thenReturn(4566);
        String served = "registry.floci.test:4566/111111111111/us-east-1/builder:latest";

        assertEquals("codebuild", service.pull(project(ROLE), ROLE, environment(null), served, operation));
        verify(credentials).withCodeBuildPull(served, PROJECT, operation);
        assertEquals("service-role", service.pull(project(ROLE), ROLE, environment("SERVICE_ROLE"), served, operation));
        verify(credentials).withAuthenticatedRolePull(served, ROLE, PROJECT, operation);
        assertThrows(AwsException.class,
                () -> service.pull(project(null), null, environment("SERVICE_ROLE"), served, operation));

        String other = "other.example:4566/111111111111/us-east-1/builder:latest";
        when(operation.apply(null)).thenReturn("original");
        assertEquals("original", service.pull(project(null), null, environment("SERVICE_ROLE"), other, operation));
    }

    @Test
    void anUnknownCredentialsTypeOrAProjectWithoutACodeBuildIdentityIsRefused() {
        assertThrows(AwsException.class,
                () -> service.pull(project(ROLE), ROLE, environment("OTHER"), IMAGE, operation));
        Project foreign = project(ROLE);
        foreign.setArn("arn:aws:lambda:us-east-1:111111111111:function:f");
        assertThrows(AwsException.class, () -> service.pull(foreign, ROLE, environment(null), IMAGE, operation));
        foreign.setArn("arn:aws:codebuild:us-east-1:111111111111:build/builder:1");
        assertThrows(AwsException.class, () -> service.pull(foreign, ROLE, environment(null), IMAGE, operation));
        verifyNoInteractions(credentials, operation);
    }

    @Test
    void withoutEnforcementOrForAnImageOutsideEcrNoCredentialIsIssued() {
        when(operation.apply(null)).thenReturn("original");
        assertEquals("original", service.pull(project(ROLE), ROLE, environment(null), "public.example/b:1", operation));
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        assertEquals("original", service.pull(project(null), null, null, IMAGE, operation));
        verifyNoInteractions(credentials, roles);
    }

    private static Project project(String serviceRole) {
        Project project = new Project();
        project.setName("builder");
        project.setArn(PROJECT);
        project.setServiceRole(serviceRole);
        return project;
    }

    private static ProjectEnvironment environment(String credentialsType) {
        ProjectEnvironment environment = new ProjectEnvironment();
        environment.setImage(IMAGE);
        environment.setImagePullCredentialsType(credentialsType);
        return environment;
    }
}
