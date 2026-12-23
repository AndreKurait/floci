package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.codebuild.CodeBuildRoleCredentials;
import io.floci.aws.services.codebuild.model.Project;
import io.floci.aws.services.ecs.container.ContainerCredentialsEndpoint;
import io.floci.aws.services.ecs.container.EcsCredentialsProxy;
import io.floci.aws.services.ecs.container.EcsTaskLinkLocalAddresses;
import io.floci.aws.services.ecs.container.EcsTaskRoleCredentials;
import io.floci.aws.services.ecs.container.EcsTaskRoleCredentialsServer;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.testing.NoResourceKeys;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A build's session against a real {@link IamService}, as {@code EcsTaskRoleCredentialsTest} reads
 * a task's: the caller STS answers for it, and what its end leaves.
 */
class CodeBuildRoleCredentialsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String BUILD_ARN = "arn:aws:codebuild:us-east-1:" + ACCOUNT + ":build/project:7";
    private static final String PROJECT_ARN = "arn:aws:codebuild:us-east-1:" + ACCOUNT + ":project/project";
    private static final String RELATIVE_URI = "AWS_CONTAINER_CREDENTIALS_RELATIVE_URI";

    private EmulatorConfig config;
    private IamService iamService;
    private EcsTaskRoleCredentials sessions;
    private EcsCredentialsProxy proxy;
    private CodeBuildRoleCredentials credentials;
    private String roleArn;
    private Project project;

    @BeforeEach
    void setUp() {
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(Instant.now());
        iamService = new IamService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new RegionResolver("us-east-1", ACCOUNT), false, clock);
        roleArn = iamService.createRole("build-role", "/service-role/", trustPolicy("codebuild.amazonaws.com", ""),
                null, 3600, null).getArn();
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ecs().taskRoleCredentials().ttlSeconds()).thenReturn(21600L);
        sessions = spy(new EcsTaskRoleCredentials(iamService, config));
        EcsTaskRoleCredentialsServer server = mock(EcsTaskRoleCredentialsServer.class);
        when(server.start()).thenReturn(CompletableFuture.completedFuture(null));
        proxy = mock(EcsCredentialsProxy.class);
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(mapper);
        ServiceRoleAuthorizer roles = new ServiceRoleAuthorizer(config, iamService, evaluator,
                new AssumeRolePolicyEvaluator(mapper, evaluator), NoResourceKeys.resolver());
        credentials = new CodeBuildRoleCredentials(sessions,
                new ContainerCredentialsEndpoint(server, proxy, new EcsTaskLinkLocalAddresses()), roles, config);
        project = project(PROJECT_ARN);
    }

    @Test
    void theBuildsCallerIsItsRolesCodeBuildSession() {
        CodeBuildRoleCredentials.BuildCredentials handed =
                credentials.provision(project, BUILD_ARN, "project:7", roleArn, ACCOUNT, Optional.of("builds"));

        String path = handed.env().get(RELATIVE_URI);
        String accessKeyId = sessions.resolveByPath(path, Instant.now()).orElseThrow().getAccessKeyId();
        assertEquals(Optional.of("arn:aws:sts::" + ACCOUNT + ":assumed-role/build-role/AWSCodeBuild-7"),
                iamService.resolveCallerArn(accessKeyId));
        assertTrue(handed.linkLocalAddress().startsWith("169.254."), handed.linkLocalAddress());
        verify(proxy).ensureProxyOn("builds");
    }

    @Test
    void theBuildsEndRevokesItsSession() {
        CodeBuildRoleCredentials.BuildCredentials handed =
                credentials.provision(project, BUILD_ARN, "project:7", roleArn, ACCOUNT, Optional.of("builds"));
        String path = handed.env().get(RELATIVE_URI);
        String accessKeyId = sessions.resolveByPath(path, Instant.now()).orElseThrow().getAccessKeyId();

        credentials.revoke(BUILD_ARN);

        assertTrue(sessions.resolveByPath(path, Instant.now()).isEmpty());
        assertTrue(iamService.resolveCallerArn(accessKeyId).isEmpty());
    }

    @Test
    void onTheDefaultBridgeTheSessionIsHandedAsKeysAndNoEndpointIsReadied() {
        CodeBuildRoleCredentials.BuildCredentials handed =
                credentials.provision(project, BUILD_ARN, "project:7", roleArn, ACCOUNT, Optional.of("bridge"));

        assertEquals(Optional.of("arn:aws:sts::" + ACCOUNT + ":assumed-role/build-role/AWSCodeBuild-7"),
                iamService.resolveCallerArn(handed.env().get("AWS_ACCESS_KEY_ID")));
        assertEquals(null, handed.linkLocalAddress());
        verify(proxy, never()).ensureProxyOn("bridge");
    }

    @Test
    void aRoleNotFoundMintsNothing() {
        String missing = "arn:aws:iam::" + ACCOUNT + ":role/missing";

        CodeBuildRoleCredentials.RoleNotFoundException refused = assertThrows(
                CodeBuildRoleCredentials.RoleNotFoundException.class,
                () -> credentials.provision(project, BUILD_ARN, "project:7", missing, ACCOUNT, Optional.of("builds")));

        assertEquals("CodeBuild is not authorized to perform: sts:AssumeRole on " + missing, refused.getMessage());
        verify(proxy, never()).ensureProxyOn("builds");
    }

    @Test
    void anEndpointThatCannotBeServedOnTheNetworkHandsTheSessionAsKeys() {
        doThrow(new IllegalStateException("the runtime does not honour link-local addresses"))
                .when(proxy).ensureProxyOn("builds");

        CodeBuildRoleCredentials.BuildCredentials handed =
                credentials.provision(project, BUILD_ARN, "project:7", roleArn, ACCOUNT, Optional.of("builds"));

        assertEquals(Optional.of("arn:aws:sts::" + ACCOUNT + ":assumed-role/build-role/AWSCodeBuild-7"),
                iamService.resolveCallerArn(handed.env().get("AWS_ACCESS_KEY_ID")));
        assertNull(handed.env().get(RELATIVE_URI));
        assertNull(handed.linkLocalAddress());
    }

    @Test
    void underEnforcementARoleThatTrustsCodeBuildIsHandedItsSession() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);

        CodeBuildRoleCredentials.BuildCredentials handed =
                credentials.provision(project, BUILD_ARN, "project:7", roleArn, ACCOUNT, Optional.of("builds"));

        assertTrue(handed.env().containsKey(RELATIVE_URI), handed.env().toString());
    }

    // Catches: a role that does not trust CodeBuild handing a build its session, as an ECS task's role is handed.
    @Test
    void underEnforcementARoleThatDoesNotTrustCodeBuildMintsNothingAndIsRefusedAsAMissingRoleIs() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        String tasksOnly = iamService.createRole("tasks-only", "/", trustPolicy("ecs-tasks.amazonaws.com", ""), null,
                3600, null).getArn();

        CodeBuildRoleCredentials.RoleNotFoundException refused = assertThrows(
                CodeBuildRoleCredentials.RoleNotFoundException.class,
                () -> credentials.provision(project, BUILD_ARN, "project:7", tasksOnly, ACCOUNT,
                        Optional.of("builds")));

        assertEquals("CodeBuild is not authorized to perform: sts:AssumeRole on " + tasksOnly, refused.getMessage());
        verify(sessions, never()).issue(anyString(), anyString(), anyString(), anyString(), any());
        verify(proxy, never()).ensureProxyOn("builds");
    }

    // Catches: a trust policy that names another project as the source of the assumption being met by this one's build.
    @Test
    void underEnforcementARoleIsAssumedForTheProjectItsTrustPolicyNames() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        String otherProject = "arn:aws:codebuild:us-east-1:" + ACCOUNT + ":project/other";
        String forOther = iamService.createRole("for-other", "/", trustPolicy("codebuild.amazonaws.com", """
                ,"Condition":{"ArnEquals":{"aws:SourceArn":"%s"}}""".formatted(otherProject)), null, 3600, null)
                .getArn();

        assertThrows(CodeBuildRoleCredentials.RoleNotFoundException.class,
                () -> credentials.provision(project, BUILD_ARN, "project:7", forOther, ACCOUNT,
                        Optional.of("builds")));
        verify(sessions, never()).issue(anyString(), anyString(), anyString(), anyString(), any());

        CodeBuildRoleCredentials.BuildCredentials handed = credentials.provision(project(otherProject),
                "arn:aws:codebuild:us-east-1:" + ACCOUNT + ":build/other:1", "other:1", forOther, ACCOUNT,
                Optional.of("builds"));
        assertTrue(handed.env().containsKey(RELATIVE_URI), handed.env().toString());
    }

    // Catches: a project whose identity is not a CodeBuild project's being given the role's session, the source
    // of its assumption unknown.
    @Test
    void underEnforcementAProjectWithoutACodeBuildIdentityIsNotHandedASession() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        Project unnamed = project("not-an-arn");

        assertThrows(CodeBuildRoleCredentials.RoleNotFoundException.class,
                () -> credentials.provision(unnamed, BUILD_ARN, "project:7", roleArn, ACCOUNT,
                        Optional.of("builds")));
        verify(sessions, never()).issue(anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void withEnforcementOffTheTrustPolicyIsNotEvaluated() {
        String tasksOnly = iamService.createRole("tasks-only", "/", trustPolicy("ecs-tasks.amazonaws.com", ""), null,
                3600, null).getArn();

        CodeBuildRoleCredentials.BuildCredentials handed =
                credentials.provision(project("not-an-arn"), BUILD_ARN, "project:7", tasksOnly, ACCOUNT,
                        Optional.of("builds"));

        assertTrue(handed.env().containsKey(RELATIVE_URI), handed.env().toString());
    }

    // Catches: a role whose trust was removed after the build started still minting the build's next session.
    @Test
    void underEnforcementARoleThatStopsTrustingCodeBuildGetsNoNewSessionWhenTheBuildsCredentialsRenew() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        CodeBuildRoleCredentials.BuildCredentials handed =
                credentials.provision(project, BUILD_ARN, "project:7", roleArn, ACCOUNT, Optional.of("builds"));
        String path = handed.env().get(RELATIVE_URI);
        Instant provisioned = Instant.now();
        SessionCredential first = sessions.resolveByPath(path, provisioned).orElseThrow();
        iamService.updateAssumeRolePolicy("build-role", trustPolicy("ecs-tasks.amazonaws.com", ""));

        SessionCredential kept = sessions.resolveByPath(path, provisioned.plusSeconds(21500)).orElseThrow();

        assertEquals(first.getAccessKeyId(), kept.getAccessKeyId());
        assertTrue(sessions.resolveByPath(path, provisioned.plusSeconds(21601)).isEmpty());
    }

    // Guard, passes without the renewal check too: a role that still trusts CodeBuild renews.
    @Test
    void underEnforcementARoleThatStillTrustsCodeBuildRenewsTheBuildsSession() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        CodeBuildRoleCredentials.BuildCredentials handed =
                credentials.provision(project, BUILD_ARN, "project:7", roleArn, ACCOUNT, Optional.of("builds"));
        String path = handed.env().get(RELATIVE_URI);
        Instant provisioned = Instant.now();
        SessionCredential first = sessions.resolveByPath(path, provisioned).orElseThrow();

        SessionCredential renewed = sessions.resolveByPath(path, provisioned.plusSeconds(21500)).orElseThrow();

        assertNotEquals(first.getAccessKeyId(), renewed.getAccessKeyId());
    }

    // Guard, passes without the renewal check too: with enforcement off the trust is not asked at renewal either.
    @Test
    void withEnforcementOffARenewalDoesNotAskTheTrustPolicy() {
        CodeBuildRoleCredentials.BuildCredentials handed =
                credentials.provision(project, BUILD_ARN, "project:7", roleArn, ACCOUNT, Optional.of("builds"));
        String path = handed.env().get(RELATIVE_URI);
        Instant provisioned = Instant.now();
        SessionCredential first = sessions.resolveByPath(path, provisioned).orElseThrow();
        iamService.updateAssumeRolePolicy("build-role", trustPolicy("ecs-tasks.amazonaws.com", ""));

        SessionCredential renewed = sessions.resolveByPath(path, provisioned.plusSeconds(21500)).orElseThrow();

        assertNotEquals(first.getAccessKeyId(), renewed.getAccessKeyId());
    }

    /** A trust policy that lets {@code principal} assume the role, with {@code condition}, a JSON member or empty. */
    private static String trustPolicy(String principal, String condition) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"Service":"%s"},"Action":"sts:AssumeRole"%s}]}
                """.formatted(principal, condition);
    }

    private static Project project(String arn) {
        Project project = new Project();
        project.setName("project");
        project.setArn(arn);
        return project;
    }
}
