package io.floci.aws.services.codebuild;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerCommands;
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
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RoleSecretFixture;
import io.floci.core.docker.ContainerDetector;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockito.ArgumentCaptor;

import java.io.Closeable;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static io.floci.aws.testing.RoleSecretFixture.OTHER_ACCOUNT;
import static io.floci.aws.testing.RoleSecretFixture.REGION;
import static io.floci.aws.testing.RoleSecretFixture.principalStatement;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * With IAM enforcement on, the variables a buildspec takes from Parameter Store and Secrets Manager are read as the
 * build's service role, which needs {@code ssm:GetParameters} and {@code secretsmanager:GetSecretValue}. A build whose
 * role may not read one fails in {@code DOWNLOAD_SOURCE}, before its container is created.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CodeBuildSecretVariablesIntegrationTest {

    private static final String CODEBUILD = "codebuild.amazonaws.com";
    private static final String GET_SECRET_VALUE = "secretsmanager:GetSecretValue";
    private static final String GET_PARAMETERS = "ssm:GetParameters";

    @Inject
    IamService iam;

    @Inject
    SecretsManagerService secretsManager;

    @Inject
    SsmService ssm;

    @Inject
    KmsService kms;

    @Inject
    CodeBuildSecretVariables secretVariables;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private RoleSecretFixture fixture;
    private EmulatorConfig config;
    private ContainerBuilder.Builder specBuilder;
    private ContainerLifecycleManager lifecycle;
    private CodeBuildRunner runner;

    @BeforeEach
    void setUp() {
        fixture = new RoleSecretFixture(cleanup, iam, secretsManager, ssm);
        DockerClient docker = mock(DockerClient.class);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        when(containerBuilder.resolveDockerNetwork(any())).thenReturn(Optional.empty());
        when(specBuilder.build()).thenReturn(new ContainerSpec("alpine:latest"));
        lifecycle = mock(ContainerLifecycleManager.class);
        when(lifecycle.createAndStart(any()))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("container", Map.of()));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class, RETURNS_SELF);
        when(logStreamer.attachForAccount(anyString(), eq("container"), anyString(), anyString(), anyString(),
                anyString())).thenReturn(mock(Closeable.class));
        config = StateDirectories.config();
        when(config.services().codebuild().dockerNetwork()).thenReturn(Optional.empty());
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        CodeBuildRoleCredentials roleCredentials = mock(CodeBuildRoleCredentials.class);
        when(roleCredentials.provision(any(), anyString(), anyString(), any(), anyString(), any()))
                .thenReturn(new CodeBuildRoleCredentials.BuildCredentials(Map.of(), null));
        CodeBuildImagePullService imagePulls = mock(CodeBuildImagePullService.class);
        when(imagePulls.pull(any(), any(), any(), any(), any()))
                .thenAnswer(call -> lifecycle.createAndStart(new ContainerSpec("alpine:latest")));
        runner = spy(new CodeBuildRunner(docker, docker, containerBuilder, lifecycle, logStreamer, null, ssm,
                secretsManager, config, mock(ContainerDetector.class), mock(RegionResolver.class),
                mock(ContainerReachableEndpoint.class), mock(Ec2Service.class), roleCredentials, imagePulls,
                secretVariables));
        doReturn(ContainerCommands.Result.ofSuccess()).when(runner)
                .runPhase(anyString(), anyString(), anyList(), anyList(), anyInt(), any(AtomicBoolean.class), any());
    }

    @Test
    void variablesTheServiceRoleMayReadReachTheBuild() {
        String name = "/" + uniqueName("build-") + "/token";
        String parameter = fixture.parameter(ACCOUNT, name, "from-parameter");
        String secret = fixture.secret(ACCOUNT, "{\"key\":\"from-secret\"}");
        String role = fixture.role(CODEBUILD, statement("Allow", GET_PARAMETERS, parameter),
                statement("Allow", GET_SECRET_VALUE, secret));

        assertTrue(environment(role, parameterStore(name)).contains("VALUE=from-parameter"));
        assertTrue(environment(role, parameterStore(parameter)).contains("VALUE=from-parameter"));
        String secretName = secret.substring(secret.indexOf(":secret:") + 8, secret.length() - 7);
        assertTrue(environment(role, secretsManager(secretName)).contains("VALUE={\"key\":\"from-secret\"}"));
        assertTrue(environment(role, secretsManager(secretName + ":key")).contains("VALUE=from-secret"));
        assertTrue(environment(role, secretsManager(secret + ":key:AWSCURRENT")).contains("VALUE=from-secret"));
    }

    @Test
    void aParameterTheServiceRoleMayNotReadFailsTheBuildInDownloadSource() {
        String name = "/" + uniqueName("build-") + "/token";
        String parameter = fixture.parameter(ACCOUNT, name, "hidden");

        assertRefused(fixture.role(CODEBUILD), parameterStore(name),
                "Parameter does not exist: " + name + ": AccessDeniedException: ");
        assertRefused(fixture.role(CODEBUILD, statement("Allow", "ssm:GetParameter", parameter)),
                parameterStore(name), GET_PARAMETERS);
        assertRefused(fixture.role(CODEBUILD, statement("Allow", GET_PARAMETERS, "*"),
                statement("Deny", GET_PARAMETERS, parameter)), parameterStore(name), GET_PARAMETERS);
    }

    @Test
    void aSecretTheServiceRoleMayNotReadFailsTheBuildInDownloadSource() {
        String secret = fixture.secret(ACCOUNT, "{\"key\":\"hidden\"}");
        String allow = statement("Allow", GET_SECRET_VALUE, "*");

        assertRefused(fixture.role(CODEBUILD), secretsManager(secret + ":key"), GET_SECRET_VALUE);
        assertRefused(fixture.role(CODEBUILD, allow, statement("Deny", GET_SECRET_VALUE, secret)),
                secretsManager(secret), GET_SECRET_VALUE);
        String role = fixture.role(CODEBUILD, allow);
        fixture.secretPolicy(ACCOUNT, secret, principalStatement("Deny", role, GET_SECRET_VALUE));
        assertRefused(role, secretsManager(secret), GET_SECRET_VALUE);
    }

    @Test
    void aParameterThatReferencesASecretNeedsBothPermissions() {
        String secret = fixture.secret(ACCOUNT, "hidden");
        String secretName = secret.substring(secret.indexOf(":secret:") + 8, secret.length() - 7);
        String reference = "/aws/reference/secretsmanager/" + secretName;
        String parameters = statement("Allow", GET_PARAMETERS, "*");
        String read = statement("Allow", GET_SECRET_VALUE, secret);

        assertTrue(environment(fixture.role(CODEBUILD, parameters, read), parameterStore(reference))
                .contains("VALUE=hidden"));
        assertRefused(fixture.role(CODEBUILD, read), parameterStore(reference), GET_PARAMETERS);
        assertRefused(fixture.role(CODEBUILD, parameters), parameterStore(reference), "AWS dependency service");
    }

    @Test
    void aSecureStringUnderACustomerManagedKeyNeedsThePermissionToDecryptWithIt() {
        String key = RequestScopes.callAs(ACCOUNT, REGION, () -> kms.createKey("build parameter", REGION).getArn());
        String name = "/" + uniqueName("secure-");
        String parameter = fixture.secureParameter(ACCOUNT, name, "hidden", key);
        String read = statement("Allow", GET_PARAMETERS, parameter);

        assertRefused(fixture.role(CODEBUILD, read), parameterStore(name), "kms:Decrypt on resource: " + key);
        assertRefused(fixture.role(CODEBUILD, read, statement("Allow", "kms:*", "*"),
                statement("Deny", "kms:Decrypt", key)), parameterStore(name), "kms:Decrypt");
        assertTrue(environment(fixture.role(CODEBUILD, read, statement("Allow", "kms:Decrypt", key)),
                parameterStore(name)).contains("VALUE=hidden"));
    }

    @Test
    void aSecureStringUnderTheAwsManagedKeyNeedsNoPermissionOnIt() {
        String name = "/" + uniqueName("secure-");
        String parameter = fixture.secureParameter(ACCOUNT, name, "hidden", "alias/aws/ssm");
        String read = statement("Allow", GET_PARAMETERS, parameter);

        assertTrue(environment(fixture.role(CODEBUILD, read), parameterStore(name)).contains("VALUE=hidden"));
        assertRefused(fixture.role(CODEBUILD, read, statement("Deny", "kms:Decrypt", "*")), parameterStore(name),
                "kms:Decrypt");
    }

    @Test
    void whatAnotherAccountSharesIsReadOnceItsPolicyAllowsTheServiceRole() {
        String name = "/" + uniqueName("shared-");
        String parameter = fixture.parameter(OTHER_ACCOUNT, name, "shared-parameter");
        String role = fixture.role(CODEBUILD, statement("Allow", GET_SECRET_VALUE, "*"),
                statement("Allow", GET_PARAMETERS, "*"), statement("Allow", "kms:Decrypt", "*"));
        String secret = fixture.secret(OTHER_ACCOUNT, "shared-secret", RoleSecretFixture.sharedKey(kms, role));
        assertRefused(role, secretsManager(secret), GET_SECRET_VALUE);
        assertRefused(role, parameterStore(parameter), GET_PARAMETERS);

        fixture.secretPolicy(OTHER_ACCOUNT, secret, principalStatement("Allow", role, GET_SECRET_VALUE));
        fixture.parameterPolicy(OTHER_ACCOUNT, parameter,
                principalStatement("Allow", role, GET_PARAMETERS, "ssm:GetParameter"));
        assertTrue(environment(role, secretsManager(secret)).contains("VALUE=shared-secret"));
        assertTrue(environment(role, parameterStore(parameter)).contains("VALUE=shared-parameter"));
    }

    @Test
    void aServiceRoleThatCannotBeAssumedReadsNothing() {
        String secret = fixture.secret(ACCOUNT, "hidden");
        String allow = statement("Allow", GET_SECRET_VALUE, "*");

        assertRefused(null, secretsManager(secret), secret);
        assertRefused("arn:aws:iam::" + ACCOUNT + ":role/" + uniqueName("missing-"), secretsManager(secret), secret);
        assertRefused(fixture.role("ec2.amazonaws.com", allow), secretsManager(secret), secret);
    }

    @Test
    void aMissingParameterFailsTheBuildAsADeniedOneDoes() {
        String name = "/" + uniqueName("missing-");

        assertRefused(fixture.role(CODEBUILD, statement("Allow", GET_PARAMETERS, "*")), parameterStore(name),
                "Parameter does not exist: " + name);
    }

    @Test
    void withEnforcementOffNoRoleIsNeededAndAMissingVariableIsLeftOut() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        String name = "/" + uniqueName("default-");
        for (String account : List.of(ACCOUNT, OTHER_ACCOUNT, "000000000000")) {
            RequestScopes.runAs(account, REGION, () -> {
                ssm.putParameter(name, "from-" + account, "String", null, false, REGION);
                cleanup.register(() -> RequestScopes.runAs(account, REGION, () -> ssm.deleteParameter(name, REGION)));
            });
        }

        assertTrue(environment(null, parameterStore(name)).contains("VALUE=from-" + ACCOUNT));
        assertTrue(environment(null, parameterStore(name + "-missing")).stream()
                .noneMatch(entry -> entry.startsWith("VALUE=")));
    }

    private static String parameterStore(String name) {
        return "  parameter-store:\n    VALUE: \"" + name + "\"\n";
    }

    private static String secretsManager(String reference) {
        return "  secrets-manager:\n    VALUE: \"" + reference + "\"\n";
    }

    @SuppressWarnings("unchecked")
    private List<String> environment(String role, String variables) {
        clearInvocations(specBuilder);
        Build build = run(role, variables);
        assertEquals("SUCCEEDED", build.getBuildStatus(), () -> phases(build));
        ArgumentCaptor<List<String>> env = ArgumentCaptor.forClass(List.class);
        verify(specBuilder).withEnv(env.capture());
        return env.getValue();
    }

    private void assertRefused(String role, String variables, String message) {
        clearInvocations(lifecycle);
        Build build = run(role, variables);
        assertEquals("FAILED", build.getBuildStatus(), () -> phases(build));
        BuildPhase source = build.getPhases().stream()
                .filter(phase -> "DOWNLOAD_SOURCE".equals(phase.getPhaseType())).findFirst().orElseThrow();
        assertEquals("FAILED", source.getPhaseStatus());
        assertEquals("CLIENT_ERROR", source.getContexts().getFirst().get("statusCode"));
        String reported = source.getContexts().getFirst().get("message");
        assertTrue(reported.contains(message), reported);
        assertFalse(reported.contains("hidden"), reported);
        verify(lifecycle, never()).createAndStart(any());
    }

    private Build run(String role, String variables) {
        Build build = new Build();
        build.setId("project:7");
        build.setArn("arn:aws:codebuild:" + REGION + ":" + ACCOUNT + ":build/project:7");
        build.setBuildNumber(7L);
        build.setPhases(new ArrayList<>());
        build.setServiceRole(role);
        Project project = new Project();
        project.setName("project");
        project.setArn("arn:aws:codebuild:" + REGION + ":" + ACCOUNT + ":project/project");
        ProjectSource source = new ProjectSource();
        source.setType("NO_SOURCE");
        source.setBuildspec("version: 0.2\nenv:\n" + variables + "phases:\n  build:\n    commands:\n      - echo built\n");
        project.setSource(source);
        ProjectEnvironment environment = new ProjectEnvironment();
        environment.setImage("alpine:latest");
        project.setEnvironment(environment);
        runner.startBuild(REGION, build, project, null);
        await("build finished").atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(20))
                .until(() -> Boolean.TRUE.equals(build.getBuildComplete()));
        return build;
    }

    private static String phases(Build build) {
        return build.getPhases().stream()
                .map(phase -> phase.getPhaseType() + "=" + phase.getPhaseStatus() + " " + phase.getContexts())
                .toList().toString();
    }
}
