package io.floci.aws.services.codebuild;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.AuthConfig;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.StateDirectories;
import io.floci.aws.services.codebuild.model.Build;
import io.floci.aws.services.codebuild.model.BuildPhase;
import io.floci.aws.services.codebuild.model.Project;
import io.floci.aws.services.codebuild.model.ProjectEnvironment;
import io.floci.aws.services.codebuild.model.ProjectSource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ecr.EcrService;
import io.floci.aws.services.ecr.model.Repository;
import io.floci.aws.services.ecr.registry.EcrRegistryAuthorization;
import io.floci.aws.services.ecr.registry.EcrWorkloadImagePull;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.NoResourceKeys;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.Closeable;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A build's container is created through the image pull authorization of its project and environment. */
class CodeBuildRunnerImagePullTest {
    private static final String PROJECT_ARN = "arn:aws:codebuild:us-east-1:000000000000:project/project";
    private static final String ROLE = "arn:aws:iam::000000000000:role/build";
    private static final ContainerSpec SPEC = new ContainerSpec("000000000000.dkr.ecr.us-east-1.amazonaws.com/b:1");

    @Test
    void theBuildContainerIsCreatedWithTheCredentialsOfTheImagePull() {
        AuthConfig credentials = new AuthConfig().withRegistryAddress("registry.example").withPassword("per-pull");
        Supplier<AuthConfig> source = () -> credentials;
        ContainerLifecycleManager lifecycle = lifecycle();
        when(lifecycle.createAndStartWithCredentials(SPEC, source)).thenReturn(started());
        CodeBuildImagePullService imagePulls = mock(CodeBuildImagePullService.class);
        Project project = project();
        when(imagePulls.pull(eq(project), any(), any(), eq(SPEC.image()), any())).thenAnswer(invocation -> {
            Function<Supplier<AuthConfig>, Object> create = invocation.getArgument(4);
            return create.apply(source);
        });
        Build build = build();

        run(runner(lifecycle, imagePulls), build, project);

        verify(lifecycle).createAndStartWithCredentials(SPEC, source);
        verify(lifecycle, never()).createAndStart(any());
    }

    @Test
    void anImageNeedingNoCredentialIsCreatedAsBefore() {
        ContainerLifecycleManager lifecycle = lifecycle();
        when(lifecycle.createAndStart(SPEC)).thenReturn(started());
        CodeBuildImagePullService imagePulls = mock(CodeBuildImagePullService.class);
        Project project = project();
        when(imagePulls.pull(eq(project), any(), any(), eq(SPEC.image()), any())).thenAnswer(invocation -> {
            Function<Supplier<AuthConfig>, Object> create = invocation.getArgument(4);
            return create.apply(null);
        });

        run(runner(lifecycle, imagePulls), build(), project);

        verify(lifecycle).createAndStart(SPEC);
        verify(lifecycle, never()).createAndStartWithCredentials(any(), any());
    }

    @Test
    void theBuildEnvironmentOfTheStartDecidesTheCredentialsNotTheProjectsLaterOne() {
        ContainerLifecycleManager lifecycle = lifecycle();
        when(lifecycle.createAndStart(SPEC)).thenReturn(started());
        CodeBuildImagePullService imagePulls = mock(CodeBuildImagePullService.class);
        Project project = project();
        Build build = build();
        ProjectEnvironment fixed = new ProjectEnvironment();
        fixed.setImage(SPEC.image());
        fixed.setImagePullCredentialsType("SERVICE_ROLE");
        build.setEnvironment(fixed);
        when(imagePulls.pull(any(), any(), any(), anyString(), any())).thenAnswer(invocation -> {
            Function<Supplier<AuthConfig>, Object> create = invocation.getArgument(4);
            return create.apply(null);
        });

        run(runner(lifecycle, imagePulls), build, project);

        verify(imagePulls).pull(eq(project), any(), eq(fixed), eq(SPEC.image()), any());
    }

    @Test
    void aDeniedImagePullFailsTheProvisioningPhaseAsAClientErrorAndCreatesNoContainer() {
        ContainerLifecycleManager lifecycle = lifecycle();
        CodeBuildImagePullService imagePulls = mock(CodeBuildImagePullService.class);
        when(imagePulls.pull(any(), any(), any(), anyString(), any())).thenThrow(new AwsException("AccessDeniedException",
                "Unable to pull build image: The project's service role is unavailable", 403));
        Build build = build();

        run(runner(lifecycle, imagePulls), build, project());

        assertEquals("FAILED", build.getBuildStatus());
        BuildPhase provisioning = build.getPhases().stream()
                .filter(phase -> "PROVISIONING".equals(phase.getPhaseType())).findFirst().orElseThrow();
        assertEquals("FAILED", provisioning.getPhaseStatus());
        assertEquals("CLIENT_ERROR", provisioning.getContexts().getFirst().get("statusCode"));
        assertTrue(provisioning.getContexts().getFirst().get("message").contains("service role is unavailable"),
                provisioning.getContexts().toString());
        verify(lifecycle, never()).createAndStart(any());
        verify(lifecycle, never()).createAndStartWithCredentials(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"DENIED", "UNAUTHORIZED", "NAME_UNKNOWN", "MANIFEST_UNKNOWN"})
    void aRegistryRefusalOrAMissingRepositoryOrImageFailsTheProvisioningPhaseAsAClientError(String code) {
        ContainerLifecycleManager lifecycle = lifecycle();
        CodeBuildImagePullService imagePulls = mock(CodeBuildImagePullService.class);
        when(imagePulls.pull(any(), any(), any(), anyString(), any()))
                .thenThrow(new AwsException(code, "registry says " + code, 403));
        Build build = build();

        run(runner(lifecycle, imagePulls), build, project());

        assertClientErrorInProvisioning(build, "registry says " + code);
        verify(lifecycle, never()).createAndStart(any());
        verify(lifecycle, never()).createAndStartWithCredentials(any(), any());
    }

    @Test
    void anUnrelatedFailureOfTheStartStillFaultsTheBuild() {
        CodeBuildImagePullService imagePulls = mock(CodeBuildImagePullService.class);
        when(imagePulls.pull(any(), any(), any(), anyString(), any()))
                .thenThrow(new AwsException("UNAVAILABLE", "Too many concurrent registry pulls", 503));
        Build build = build();

        run(runner(lifecycle(), imagePulls), build, project());

        assertEquals("FAULT", build.getBuildStatus());
    }

    @Test
    void theServiceRoleOfTheStartIsPulledWithNotTheProjectsLaterOne() {
        ContainerLifecycleManager lifecycle = lifecycle();
        when(lifecycle.createAndStart(SPEC)).thenReturn(started());
        CodeBuildImagePullService imagePulls = mock(CodeBuildImagePullService.class);
        Project project = project();
        Build build = build();
        project.setServiceRole("arn:aws:iam::000000000000:role/changed-later");
        when(imagePulls.pull(any(), any(), any(), anyString(), any())).thenAnswer(invocation -> {
            Function<Supplier<AuthConfig>, Object> create = invocation.getArgument(4);
            return create.apply(null);
        });

        run(runner(lifecycle, imagePulls), build, project);

        verify(imagePulls).pull(eq(project), eq(ROLE), any(), eq(SPEC.image()), any());
    }

    @Test
    void aRepositoryPolicyThatRefusesCodeBuildFailsTheBuildInProvisioningWithTheRegistrysDenial() {
        Repository repository = new Repository();
        repository.setRepositoryPolicyText("""
                {"Statement":{"Effect":"Allow","Principal":{"Service":"lambda.amazonaws.com"},
                "Action":["ecr:BatchGetImage","ecr:GetDownloadUrlForLayer","ecr:BatchCheckLayerAvailability"],
                "Resource":"*"}}
                """);
        ContainerLifecycleManager lifecycle = lifecycle();
        Build build = build();

        run(runner(lifecycle, realImagePulls(Optional.of(repository))), build, project());

        assertClientErrorInProvisioning(build, "Requested image pull is denied");
        verify(lifecycle, never()).createAndStart(any());
        verify(lifecycle, never()).createAndStartWithCredentials(any(), any());
    }

    @Test
    void aMissingRepositoryFailsTheBuildInProvisioningAsAClientError() {
        ContainerLifecycleManager lifecycle = lifecycle();
        Build build = build();

        run(runner(lifecycle, realImagePulls(Optional.empty())), build, project());

        assertClientErrorInProvisioning(build, "Repository does not exist");
        verify(lifecycle, never()).createAndStart(any());
    }

    @Test
    void aRepositoryPolicyThatAllowsCodeBuildStartsTheBuildContainerWithTheLeasedCredential() {
        Repository repository = new Repository();
        repository.setRepositoryPolicyText("""
                {"Statement":{"Effect":"Allow","Principal":{"Service":"codebuild.amazonaws.com"},
                "Action":["ecr:BatchGetImage","ecr:GetDownloadUrlForLayer","ecr:BatchCheckLayerAvailability"],
                "Resource":"*","Condition":{"ArnEquals":{"aws:SourceArn":"%s"}}}}
                """.formatted(PROJECT_ARN));
        ContainerLifecycleManager lifecycle = lifecycle();
        when(lifecycle.createAndStartWithCredentials(eq(SPEC), any())).thenReturn(started());
        Build build = build();

        run(runner(lifecycle, realImagePulls(Optional.of(repository))), build, project());

        verify(lifecycle).createAndStartWithCredentials(eq(SPEC), any());
        verify(lifecycle, never()).createAndStart(any());
    }

    /** The real pull service, grant and registry authorization, enforcing IAM, over one repository. */
    private static CodeBuildImagePullService realImagePulls(Optional<Repository> repository) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        EcrService ecr = mock(EcrService.class);
        when(ecr.registryRepository("b", "000000000000", "us-east-1")).thenReturn(repository);
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
        EcrRegistryAuthorization authorization = new EcrRegistryAuthorization(
                new InMemoryStorageFactory("000000000000"), mock(IamService.class), evaluator,
                mock(RequestContext.class), config);
        ServiceRoleAuthorizer roles = new ServiceRoleAuthorizer(config, mock(IamService.class), evaluator,
                new AssumeRolePolicyEvaluator(JacksonConfig.jsonMapper(), evaluator), NoResourceKeys.resolver());
        return new CodeBuildImagePullService(config, roles, new EcrWorkloadImagePull(ecr, authorization));
    }

    private static void assertClientErrorInProvisioning(Build build, String message) {
        assertEquals("FAILED", build.getBuildStatus());
        BuildPhase provisioning = build.getPhases().stream()
                .filter(phase -> "PROVISIONING".equals(phase.getPhaseType())).findFirst().orElseThrow();
        assertEquals("FAILED", provisioning.getPhaseStatus());
        assertEquals("CLIENT_ERROR", provisioning.getContexts().getFirst().get("statusCode"));
        assertTrue(provisioning.getContexts().getFirst().get("message").contains(message),
                provisioning.getContexts().toString());
    }

    private static void run(CodeBuildRunner runner, Build build, Project project) {
        runner.startBuild("us-east-1", build, project, null);
        await("build finished").atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(20))
                .until(() -> Boolean.TRUE.equals(build.getBuildComplete()));
    }

    private static ContainerLifecycleManager lifecycle() {
        return mock(ContainerLifecycleManager.class);
    }

    private static ContainerLifecycleManager.ContainerInfo started() {
        return new ContainerLifecycleManager.ContainerInfo("container", Map.of());
    }

    private static CodeBuildRunner runner(ContainerLifecycleManager lifecycle, CodeBuildImagePullService imagePulls) {
        DockerClient docker = mock(DockerClient.class);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        when(containerBuilder.resolveDockerNetwork(any())).thenReturn(Optional.empty());
        when(specBuilder.build()).thenReturn(SPEC);
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        when(logStreamer.attachForAccount(anyString(), eq("container"), anyString(), anyString(), anyString(),
                anyString())).thenReturn(mock(Closeable.class));
        EmulatorConfig config = StateDirectories.config();
        when(config.services().codebuild().dockerNetwork()).thenReturn(Optional.empty());
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn("000000000000");
        CodeBuildRoleCredentials roleCredentials = mock(CodeBuildRoleCredentials.class);
        when(roleCredentials.provision(any(), anyString(), anyString(), any(), anyString(), any()))
                .thenReturn(new CodeBuildRoleCredentials.BuildCredentials(Map.of(), null));
        CodeBuildRunner runner = spy(new CodeBuildRunner(docker, docker, containerBuilder, lifecycle, logStreamer,
                null, null, null, config, mock(ContainerDetector.class), regionResolver,
                mock(ContainerReachableEndpoint.class), mock(Ec2Service.class), roleCredentials, imagePulls,
                null));
        doReturn(CodeBuildRunner.PhaseResult.ofSuccess()).when(runner)
                .runPhase(anyString(), anyString(), anyList(), anyList(), anyInt(), any(AtomicBoolean.class), any());
        return runner;
    }

    private static Build build() {
        Build build = new Build();
        build.setId("project:7");
        build.setArn("arn:aws:codebuild:us-east-1:000000000000:build/project:7");
        build.setBuildNumber(7L);
        build.setPhases(new ArrayList<>());
        build.setServiceRole(ROLE);
        return build;
    }

    private static Project project() {
        Project project = new Project();
        project.setName("project");
        project.setArn(PROJECT_ARN);
        project.setServiceRole(ROLE);
        ProjectSource source = new ProjectSource();
        source.setType("NO_SOURCE");
        source.setBuildspec("version: 0.2\nphases:\n  build:\n    commands:\n      - echo built\n");
        project.setSource(source);
        ProjectEnvironment environment = new ProjectEnvironment();
        environment.setImage(SPEC.image());
        project.setEnvironment(environment);
        return project;
    }
}
