package io.floci.aws.services.ecs.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.LaunchImage;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.FirelensConfiguration;
import io.floci.aws.services.ecs.model.LogConfiguration;
import io.floci.aws.services.ecs.model.Secret;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.services.ecs.model.TaskOverride;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.s3.S3Service;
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

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static io.floci.aws.testing.RoleSecretFixture.OTHER_ACCOUNT;
import static io.floci.aws.testing.RoleSecretFixture.REGION;
import static io.floci.aws.testing.RoleSecretFixture.principalStatement;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * With IAM enforcement on, a container's {@code secrets} and its log driver's {@code secretOptions} are read as the
 * task execution role, which needs {@code secretsmanager:GetSecretValue} and {@code ssm:GetParameters}. A task whose
 * role may not read one does not start, and stops with the ResourceInitializationError the agent reports.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EcsTaskSecretsIntegrationTest {

    private static final String ECS_TASKS = "ecs-tasks.amazonaws.com";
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
    S3Service s3;

    @Inject
    EcsTaskSecrets taskSecrets;

    @Inject
    EcsRoleTrust roleTrust;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private RoleSecretFixture fixture;
    private EmulatorConfig config;
    private ContainerBuilder.Builder builder;
    private ContainerLifecycleManager lifecycleManager;
    private EcsContainerManager manager;

    @BeforeEach
    void setUp() {
        fixture = new RoleSecretFixture(cleanup, iam, secretsManager, ssm);
        builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(containerBuilder.resolveImage(anyString())).thenAnswer(call -> call.getArgument(0));
        lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.resolveImageForLaunch(any(), any(), any()))
                .thenAnswer(call -> new LaunchImage(call.getArgument(0), null));
        when(lifecycleManager.createAndStartEphemeral(any(), any()))
                .thenReturn(new ContainerInfo("docker-id", Map.of()));
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        LaunchedContainerAwsEnv awsEnv = mock(LaunchedContainerAwsEnv.class);
        when(awsEnv.sdkBaselineEnv(any(), any(), any())).thenReturn(List.of());
        EcrRegistryManager registry = mock(EcrRegistryManager.class);
        when(registry.rewriteImageUri(anyString())).thenAnswer(call -> call.getArgument(0));
        manager = new EcsContainerManager(containerBuilder, lifecycleManager, mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class), config, mock(RegionResolver.class), awsEnv, ssm, secretsManager,
                mock(S3Service.class), registry, mock(HostVolumePolicy.class), null, null, null, null, null, null,
                null, null, null, taskSecrets);
        // Whether a role is trusted at all is asked in its own tests, so that the others stay about the reads.
        manager.useRoleTrust(mock(EcsRoleTrust.class));
    }

    @Test
    void aSecretTheExecutionRoleMayReadReachesTheContainer() {
        String secret = fixture.secret(ACCOUNT, "{\"token\":\"from-secret\"}");
        String role = fixture.role(ECS_TASKS, statement("Allow", GET_SECRET_VALUE, secret));

        assertTrue(launch(role, secret + ":token::").contains("VALUE=from-secret"));
    }

    @Test
    void aSecretTheExecutionRoleMayNotReadStopsTheTaskBeforeAContainerIsCreated() {
        String secret = fixture.secret(ACCOUNT, "v");

        assertRefused(fixture.role(ECS_TASKS), secret, GET_SECRET_VALUE);
        assertRefused(fixture.role(ECS_TASKS, statement("Allow", GET_SECRET_VALUE, secret + "-other")), secret,
                GET_SECRET_VALUE);
    }

    @Test
    void anExplicitDenyOverridesTheAllowWhereverItIs() {
        String secret = fixture.secret(ACCOUNT, "v");
        String allow = statement("Allow", GET_SECRET_VALUE, "*");
        assertRefused(fixture.role(ECS_TASKS, allow, statement("Deny", GET_SECRET_VALUE, secret)), secret,
                GET_SECRET_VALUE);

        String role = fixture.role(ECS_TASKS, allow);
        assertTrue(launch(role, secret).contains("VALUE=v"));
        fixture.secretPolicy(ACCOUNT, secret, principalStatement("Deny", role, GET_SECRET_VALUE));
        assertRefused(role, secret, GET_SECRET_VALUE);
    }

    @Test
    void aSecretOfAnotherAccountNeedsItsOwnPolicyAndTheRolesPolicy() {
        String decrypt = statement("Allow", "kms:Decrypt", "*");
        String role = fixture.role(ECS_TASKS, statement("Allow", GET_SECRET_VALUE, "*"), decrypt);
        String secret = fixture.secret(OTHER_ACCOUNT, "shared", RoleSecretFixture.sharedKey(kms, role));
        assertRefused(role, secret, GET_SECRET_VALUE);

        fixture.secretPolicy(OTHER_ACCOUNT, secret, principalStatement("Allow", role, GET_SECRET_VALUE));
        assertTrue(launch(role, secret).contains("VALUE=shared"));

        String withoutAPolicy = fixture.role(ECS_TASKS, decrypt);
        fixture.secretPolicy(OTHER_ACCOUNT, secret, principalStatement("Allow", withoutAPolicy, GET_SECRET_VALUE));
        assertRefused(withoutAPolicy, secret, GET_SECRET_VALUE);
    }

    @Test
    void aParameterTheExecutionRoleMayReadReachesTheContainerByNameAndByArn() {
        String name = "/" + uniqueName("app-") + "/token";
        String arn = fixture.parameter(ACCOUNT, name, "from-parameter");
        String role = fixture.role(ECS_TASKS, statement("Allow", GET_PARAMETERS, arn));

        assertTrue(launch(role, name).contains("VALUE=from-parameter"));
        assertTrue(launch(role, arn).contains("VALUE=from-parameter"));
    }

    @Test
    void aParameterTheExecutionRoleMayNotReadStopsTheTask() {
        String name = "/" + uniqueName("app-") + "/token";
        String arn = fixture.parameter(ACCOUNT, name, "v");

        assertRefused(fixture.role(ECS_TASKS), name, GET_PARAMETERS);
        // The page names ssm:GetParameters; a grant of the singular action is another permission.
        assertRefused(fixture.role(ECS_TASKS, statement("Allow", "ssm:GetParameter", arn)), arn, GET_PARAMETERS);
        assertRefused(fixture.role(ECS_TASKS, statement("Allow", GET_PARAMETERS, "*"),
                statement("Deny", GET_PARAMETERS, arn)), name, GET_PARAMETERS);
    }

    @Test
    void aMissingParameterIsReportedAsMissingOnlyToARoleThatMayReadIt() {
        String missing = "/" + uniqueName("missing-");

        assertRefused(fixture.role(ECS_TASKS), missing, GET_PARAMETERS);
        AwsException error = assertThrows(AwsException.class,
                () -> launch(fixture.role(ECS_TASKS, statement("Allow", GET_PARAMETERS, "*")), missing));
        assertTrue(error.getMessage().contains("not found"), error.getMessage());
    }

    @Test
    void aParameterOfAnotherAccountIsReadThereOnceItsOwnPolicyAllowsTheRole() {
        String name = "/" + uniqueName("shared-");
        String shared = fixture.parameter(OTHER_ACCOUNT, name, "theirs");
        fixture.parameter(ACCOUNT, name, "ours");
        String role = fixture.role(ECS_TASKS, statement("Allow", GET_PARAMETERS, "*"));
        assertRefused(role, shared, GET_PARAMETERS);

        fixture.parameterPolicy(OTHER_ACCOUNT, shared,
                principalStatement("Allow", role, GET_PARAMETERS, "ssm:GetParameter"));
        assertTrue(launch(role, shared).contains("VALUE=theirs"));
    }

    @Test
    void aParameterThatReferencesASecretNeedsBothPermissions() {
        String secret = fixture.secret(ACCOUNT, "referenced");
        String secretName = secret.substring(secret.indexOf(":secret:") + 8, secret.length() - 7);
        String reference = "/aws/reference/secretsmanager/" + secretName;
        String parameters = statement("Allow", GET_PARAMETERS, "*");
        String read = statement("Allow", GET_SECRET_VALUE, secret);

        assertTrue(launch(fixture.role(ECS_TASKS, parameters, read), reference).contains("VALUE=referenced"));
        assertRefused(fixture.role(ECS_TASKS, read), reference, GET_PARAMETERS);
        AwsException error = refused(fixture.role(ECS_TASKS, parameters), reference);
        assertTrue(error.getMessage().contains("AWS dependency service"), error.getMessage());
    }

    @Test
    void aSecretUnderACustomerManagedKeyNeedsThePermissionToDecryptWithIt() {
        String key = RequestScopes.callAs(ACCOUNT, REGION, () -> kms.createKey("task secret", REGION).getArn());
        String secret = fixture.secret(ACCOUNT, "encrypted", key);
        String reference = "/aws/reference/secretsmanager/"
                + secret.substring(secret.indexOf(":secret:") + 8, secret.length() - 7);
        String parameters = statement("Allow", GET_PARAMETERS, "*");
        String read = statement("Allow", GET_SECRET_VALUE, secret);

        String withoutTheKey = fixture.role(ECS_TASKS, parameters, read);
        assertRefused(withoutTheKey, secret, "kms:Decrypt");
        AwsException error = refused(withoutTheKey, reference);
        assertTrue(error.getMessage().contains("AWS dependency service"), error.getMessage());

        String withTheKey = fixture.role(ECS_TASKS, parameters, read, statement("Allow", "kms:Decrypt", key));
        assertTrue(launch(withTheKey, secret).contains("VALUE=encrypted"));
        assertTrue(launch(withTheKey, reference).contains("VALUE=encrypted"));
    }

    @Test
    void aSecureStringUnderACustomerManagedKeyNeedsThePermissionToDecryptWithIt() {
        String key = RequestScopes.callAs(ACCOUNT, REGION, () -> kms.createKey("task parameter", REGION).getArn());
        String name = "/" + uniqueName("secure-");
        String parameter = fixture.secureParameter(ACCOUNT, name, "encrypted", key);
        String read = statement("Allow", GET_PARAMETERS, parameter);
        String decrypt = statement("Allow", "kms:Decrypt", key);

        assertRefused(fixture.role(ECS_TASKS, read), name, "kms:Decrypt on resource: " + key);
        assertRefused(fixture.role(ECS_TASKS, read, statement("Allow", "kms:*", "*"),
                statement("Deny", "kms:Decrypt", key)), name, "kms:Decrypt");
        assertRefused(fixture.role(ECS_TASKS, decrypt), name, GET_PARAMETERS);
        assertTrue(launch(fixture.role(ECS_TASKS, read, decrypt), name).contains("VALUE=encrypted"));
    }

    /** "kms:Decrypt: Required only if your secret uses a customer managed key and not the default key." */
    @Test
    void aSecureStringUnderTheAwsManagedKeyNeedsNoPermissionOnIt() {
        String name = "/" + uniqueName("secure-");
        String parameter = fixture.secureParameter(ACCOUNT, name, "encrypted", "alias/aws/ssm");
        String read = statement("Allow", GET_PARAMETERS, parameter);

        assertTrue(launch(fixture.role(ECS_TASKS, read), name).contains("VALUE=encrypted"));
        assertRefused(fixture.role(ECS_TASKS, read, statement("Deny", "kms:Decrypt", "*")), name, "kms:Decrypt");
    }

    @Test
    void aSecureStringOfAnotherAccountNeedsItsKeysPolicyToAllowTheRole() {
        String role = fixture.role(ECS_TASKS, statement("Allow", GET_PARAMETERS, "*"),
                statement("Allow", "kms:Decrypt", "*"));
        String share = principalStatement("Allow", role, GET_PARAMETERS, "ssm:GetParameter");
        String otherKey = RequestScopes.callAs(OTHER_ACCOUNT, REGION, () -> kms.createKey("own", REGION).getArn());
        String unshared = fixture.secureParameter(OTHER_ACCOUNT, "/" + uniqueName("unshared-"), "theirs", otherKey);
        fixture.parameterPolicy(OTHER_ACCOUNT, unshared, share);
        assertRefused(role, unshared, "kms:Decrypt");

        String shared = fixture.secureParameter(OTHER_ACCOUNT, "/" + uniqueName("shared-"), "theirs",
                RoleSecretFixture.sharedKey(kms, role));
        fixture.parameterPolicy(OTHER_ACCOUNT, shared, share);
        assertTrue(launch(role, shared).contains("VALUE=theirs"));
    }

    @Test
    void aRoleThatCannotBeAssumedReadsNothing() {
        String secret = fixture.secret(ACCOUNT, "v");
        String allow = statement("Allow", GET_SECRET_VALUE, "*");

        refused(null, secret);
        refused("arn:aws:iam::" + ACCOUNT + ":role/" + uniqueName("missing-"), secret);
        refused("not-an-arn", secret);
        refused(fixture.role("lambda.amazonaws.com", allow), secret);
        // A role of the account the task runs in only.
        String foreignTask = "arn:aws:ecs:" + REGION + ":" + OTHER_ACCOUNT + ":task/c/abc123";
        String role = fixture.role(ECS_TASKS, allow);
        EcsTask task = new EcsTask();
        task.setTaskArn(foreignTask);
        assertThrows(AwsException.class, () -> manager.startTask(task, definition(role, secret), List.of(), REGION));
        verifyNothingStarted();
    }

    @Test
    void anExecutionRoleThatDoesNotTrustEcsTasksStopsATaskThatReadsNoSecrets() {
        manager.useRoleTrust(roleTrust);
        String untrusting = fixture.role("lambda.amazonaws.com");
        TaskDefinition plain = new TaskDefinition();
        plain.setFamily("family");
        plain.setExecutionRoleArn(untrusting);
        plain.setContainerDefinitions(List.of(container("app")));

        AwsException error = assertThrows(AwsException.class,
                () -> manager.startTask(task(), plain, List.of(), REGION));

        assertEquals("ResourceInitializationError", error.getErrorCode());
        assertTrue(error.getMessage().contains("task execution role cannot be assumed"), error.getMessage());
        assertTrue(error.getMessage().contains("IAM trust relationship has been misconfigured or changed"),
                error.getMessage());
        verifyNothingStarted();

        plain.setExecutionRoleArn(fixture.role(ECS_TASKS));
        manager.startTask(task(), plain, List.of(), REGION);
        verify(lifecycleManager).createAndStartEphemeral(any(), any());
    }

    @Test
    void theExecutionRoleOfRunTasksOverridesDecides() {
        String secret = fixture.secret(ACCOUNT, "v");
        String allowed = fixture.role(ECS_TASKS, statement("Allow", GET_SECRET_VALUE, secret));
        String refused = fixture.role(ECS_TASKS);

        EcsTask overridden = task();
        overridden.setOverrides(executionRole(refused));
        assertThrows(AwsException.class,
                () -> manager.startTask(overridden, definition(allowed, secret), List.of(), REGION));
        verifyNothingStarted();

        EcsTask permitted = task();
        permitted.setOverrides(executionRole(allowed));
        manager.startTask(permitted, definition(refused, secret), List.of(), REGION);
        assertTrue(environment().contains("VALUE=v"));
    }

    @Test
    void aLogDriversSecretOptionIsReadAsTheExecutionRole() {
        String name = "/" + uniqueName("logs-");
        fixture.parameter(ACCOUNT, name, "api-key");
        ContainerDefinition router = container("router");
        router.setFirelensConfiguration(new FirelensConfiguration("fluentbit", Map.of()));
        ContainerDefinition app = container("app");
        app.setLogConfiguration(new LogConfiguration("awsfirelens", Map.of("Name", "datadog"),
                List.of(new Secret("apikey", name))));
        TaskDefinition definition = new TaskDefinition();
        definition.setFamily("family");
        definition.setExecutionRoleArn(fixture.role(ECS_TASKS));
        definition.setContainerDefinitions(List.of(app, router));

        AwsException error = assertThrows(AwsException.class,
                () -> manager.startTask(task(), definition, List.of(), REGION));

        assertEquals("ResourceInitializationError", error.getErrorCode());
        assertTrue(error.getMessage().contains(name + ": AccessDeniedException: "), error.getMessage());
        assertFalse(error.getMessage().contains("api-key"), error.getMessage());
        verifyNothingStarted();
    }

    @Test
    void aLogRoutersConfigInS3IsReadAsTheExecutionRole() {
        String bucket = uniqueName("firelens-").toLowerCase(Locale.ROOT);
        RequestScopes.runAs(ACCOUNT, REGION, () -> {
            s3.createBucket(bucket, REGION);
            s3.putObject(bucket, "extra.conf", "[OUTPUT]".getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());
        });
        cleanup.register(() -> RequestScopes.runAs(ACCOUNT, REGION, () -> {
            s3.deleteObject(bucket, "extra.conf");
            s3.deleteBucket(bucket);
        }));
        String object = "arn:aws:s3:::" + bucket + "/extra.conf";
        ContainerDefinition router = container("router");
        router.setFirelensConfiguration(new FirelensConfiguration("fluentbit",
                Map.of("config-file-type", "s3", "config-file-value", object)));
        TaskDefinition definition = new TaskDefinition();
        definition.setFamily("family");
        definition.setContainerDefinitions(List.of(router));

        definition.setExecutionRoleArn(fixture.role(ECS_TASKS, statement("Allow", "s3:GetObject", object + "-other")));
        AwsException error = assertThrows(AwsException.class,
                () -> manager.startTask(task(), definition, List.of(), REGION));
        assertEquals("ResourceInitializationError", error.getErrorCode());
        assertTrue(error.getMessage().startsWith("Unable to download firelens s3 config file: unable to download s3 "
                + "config extra.conf from bucket " + bucket + ": "), error.getMessage());
        assertTrue(error.getMessage().contains("s3:GetObject"), error.getMessage());
        verifyNothingStarted();

        String read = statement("Allow", "s3:GetObject", object);
        definition.setExecutionRoleArn(fixture.role("lambda.amazonaws.com", read));
        assertThrows(AwsException.class, () -> taskSecrets.routerConfig(task(), definition, bucket, "extra.conf"));

        definition.setExecutionRoleArn(fixture.role(ECS_TASKS, read));
        assertEquals("[OUTPUT]", new String(taskSecrets.routerConfig(task(), definition, bucket, "extra.conf")
                .getData(), StandardCharsets.UTF_8));
    }

    @Test
    void withEnforcementOffNoRoleIsNeeded() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        String name = "/" + uniqueName("app-");
        fixture.parameter(ACCOUNT, name, "from-parameter");
        String secret = fixture.secret(ACCOUNT, "from-secret");

        RequestScopes.runAs(ACCOUNT, REGION, () -> {
            assertTrue(launch(null, secret).contains("VALUE=from-secret"));
            assertTrue(launch(null, name).contains("VALUE=from-parameter"));
        });
    }

    private List<String> launch(String role, String valueFrom) {
        manager.startTask(task(), definition(role, valueFrom), List.of(), REGION);
        return environment();
    }

    private void assertRefused(String role, String valueFrom, String action) {
        AwsException error = refused(role, valueFrom);
        assertTrue(error.getMessage().startsWith("ResourceInitializationError: unable to pull secrets or registry auth: "
                + valueFrom + ": AccessDeniedException: "), error.getMessage());
        assertTrue(error.getMessage().contains(action), error.getMessage());
    }

    private AwsException refused(String role, String valueFrom) {
        clearInvocations(lifecycleManager, builder);
        AwsException error = assertThrows(AwsException.class, () -> launch(role, valueFrom));
        // EcsService reports this code's message as the task's stopped reason, unchanged.
        assertEquals("ResourceInitializationError", error.getErrorCode());
        verifyNothingStarted();
        return error;
    }

    private void verifyNothingStarted() {
        verify(lifecycleManager, never()).createAndStartEphemeral(any(), any());
        verify(lifecycleManager, never()).create(any(), any());
    }

    @SuppressWarnings("unchecked")
    private List<String> environment() {
        ArgumentCaptor<List<String>> env = ArgumentCaptor.forClass(List.class);
        verify(builder, atLeastOnce()).withEnv(env.capture());
        return env.getValue();
    }

    private static TaskDefinition definition(String role, String valueFrom) {
        ContainerDefinition app = container("app");
        app.setSecrets(List.of(new Secret("VALUE", valueFrom)));
        TaskDefinition definition = new TaskDefinition();
        definition.setFamily("family");
        definition.setExecutionRoleArn(role);
        definition.setContainerDefinitions(List.of(app));
        return definition;
    }

    private static ContainerDefinition container(String name) {
        ContainerDefinition definition = new ContainerDefinition();
        definition.setName(name);
        definition.setImage(name + ":latest");
        return definition;
    }

    private static TaskOverride executionRole(String role) {
        TaskOverride override = new TaskOverride();
        override.setExecutionRoleArn(role);
        return override;
    }

    private static EcsTask task() {
        EcsTask task = new EcsTask();
        task.setTaskArn("arn:aws:ecs:" + REGION + ":" + ACCOUNT + ":task/cluster/abc123");
        return task;
    }
}
