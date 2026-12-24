package io.floci.aws.services.codedeploy;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.codedeploy.model.Deployment;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.ecs.model.CreateTaskSetRequest;
import io.floci.aws.services.ecs.model.TaskSet;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.ScpProvider;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.ssm.SsmCommandService;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceRoles;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * An ECS blue/green deployment starts real tasks, so the deployment group's service role must be allowed to do what
 * AWS lets it do: create the replacement task set, pass the task definition's roles to ECS tasks, and make the later
 * calls of the deployment. The role is evaluated by the real {@link ServiceRoleCallAuthorizer} against real policies.
 */
class CodeDeployEcsRoleTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String ROLE_NAME = "CodeDeployRole";
    private static final String ROLE_ARN = "arn:aws:iam::" + ACCOUNT + ":role/" + ROLE_NAME;
    private static final String TASK_ROLE = "arn:aws:iam::" + ACCOUNT + ":role/web-task";
    private static final String EXECUTION_ROLE = "arn:aws:iam::" + ACCOUNT + ":role/web-execution";
    private static final String TASK_DEFINITION = "arn:aws:ecs:" + REGION + ":" + ACCOUNT + ":task-definition/web:2";
    private static final String CLUSTER_ARN = "arn:aws:ecs:" + REGION + ":" + ACCOUNT + ":cluster/main";
    private static final String SERVICE_ARN = "arn:aws:ecs:" + REGION + ":" + ACCOUNT + ":service/main/web";
    private static final String DEFAULT_CLUSTER_ARN = "arn:aws:ecs:" + REGION + ":" + ACCOUNT + ":cluster/default";
    private static final String DEFAULT_SERVICE_ARN = "arn:aws:ecs:" + REGION + ":" + ACCOUNT
            + ":service/default/web";
    private static final EcsService.ServiceTarget MAIN = new EcsService.ServiceTarget("main", CLUSTER_ARN, "web",
            SERVICE_ARN);
    private static final EcsService.ServiceTarget DEFAULT = new EcsService.ServiceTarget("default",
            DEFAULT_CLUSTER_ARN, "web", DEFAULT_SERVICE_ARN);
    private static final String BLUE_TASK_SET = "arn:aws:ecs:" + REGION + ":" + ACCOUNT + ":task-set/main/web/blue";
    private static final String GREEN_TASK_SET = "arn:aws:ecs:" + REGION + ":" + ACCOUNT + ":task-set/main/web/green";
    private static final String LISTENER = "arn:aws:elasticloadbalancing:" + REGION + ":" + ACCOUNT
            + ":listener/app/web/1/2";
    private static final String BLUE = "arn:aws:elasticloadbalancing:" + REGION + ":" + ACCOUNT
            + ":targetgroup/blue/1";
    private static final String GREEN = "arn:aws:elasticloadbalancing:" + REGION + ":" + ACCOUNT
            + ":targetgroup/green/2";
    private static final String TRUST = """
            {"Version":"2012-10-17","Statement":{"Effect":"Allow",
            "Principal":{"Service":"codedeploy.amazonaws.com"},"Action":"sts:AssumeRole"}}""";
    private static final String TRUSTS_ANOTHER_SERVICE = TRUST.replace("codedeploy", "events");
    private static final Map<String, Object> LOAD_BALANCER_INFO = Map.of("targetGroupPairInfoList", List.of(Map.of(
            "targetGroups", List.of(Map.of("name", "blue"), Map.of("name", "green")),
            "prodTrafficRoute", Map.of("listenerArns", List.of(LISTENER)))));
    private static final String ECS_TASKS = "ecs-tasks.amazonaws.com";

    private static final String DESCRIBE_SERVICES = "ecs:DescribeServices";
    private static final String CREATE_TASK_SET = "ecs:CreateTaskSet";
    private static final String UPDATE_PRIMARY = "ecs:UpdateServicePrimaryTaskSet";
    private static final String DELETE_TASK_SET = "ecs:DeleteTaskSet";
    private static final String MODIFY_LISTENER = "elasticloadbalancing:ModifyListener";
    private static final String INVOKE_FUNCTION = "lambda:InvokeFunction";
    private static final List<String> MANAGED_ACTIONS = List.of(DESCRIBE_SERVICES, CREATE_TASK_SET, UPDATE_PRIMARY,
            DELETE_TASK_SET, MODIFY_LISTENER, INVOKE_FUNCTION);
    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");

    private final Map<String, IamService.CallerArns> sessions = new HashMap<>();
    private EmulatorConfig.IamServiceConfig iamConfig;
    private IamService iam;
    private IamRole role;
    private LambdaService lambda;
    private EcsService ecs;
    private ElbV2Service elb;
    private IamConditionContextResolver conditions;
    private CodeDeployService service;
    private int groups;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        EmulatorConfig emulator = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        iamConfig = emulator.services().iam();
        when(iamConfig.enforcementEnabled()).thenReturn(true);
        iam = mock(IamService.class);
        role = new IamRole();
        role.setArn(ROLE_ARN);
        role.setRoleName(ROLE_NAME);
        role.setRoleId("AROAEXAMPLE");
        role.setAssumeRolePolicyDocument(TRUST);
        doAnswer(invocation -> {
            String key = invocation.getArgument(1);
            String arn = invocation.getArgument(4);
            String sessionName = invocation.getArgument(7);
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            sessions.put(key, new IamService.CallerArns(
                    AwsArnUtils.Arn.global(parsed.partition(), "sts", parsed.accountId(),
                            "assumed-role/" + ROLE_NAME + "/" + sessionName).toString(), arn,
                    IamService.CallerArns.TYPE_ASSUMED_ROLE, invocation.getArgument(8), null, false)
                    .withTokenIssueTime(NOW).withPrincipalTags(role.getTags()));
            return null;
        }).when(iam).registerSessionForAccount(anyString(), anyString(), anyString(), anyString(),
                anyString(), any(Instant.class), isNull(), anyString(), nullable(String.class));
        when(iam.resolveCallerArns(anyString()))
                .thenAnswer(invocation -> Optional.ofNullable(sessions.get(invocation.getArgument(0))));
        when(iam.resolveCallerContext(anyString(), any(Instant.class)))
                .thenAnswer(invocation -> iam.resolvePrincipalContext(ROLE_ARN));
        doAnswer(invocation -> {
            sessions.remove(invocation.getArgument(1));
            return null;
        }).when(iam).unregisterSession(anyString(), anyString());
        when(iam.findRole(ACCOUNT, ROLE_NAME)).thenReturn(Optional.of(role));
        grant(managedPolicy());

        ResourcePolicyProvider provider = mock(ResourcePolicyProvider.class, CALLS_REAL_METHODS);
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(invocation -> List.of(provider).iterator());
        Instance<ScpProvider> scpInstance = mock(Instance.class);
        when(scpInstance.isResolvable()).thenReturn(false);
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(NOW);
        conditions = mock(IamConditionContextResolver.class);
        when(conditions.withResourceContext(any(), anyString(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(0));
        ServiceRoleCallAuthorizer authorizer = new ServiceRoleCallAuthorizer(emulator, iam,
                new AssumeRolePolicyEvaluator(JacksonConfig.jsonMapper(), evaluator), evaluator, providers,
                scpInstance, conditions, clock);

        lambda = mock(LambdaService.class);
        ecs = mock(EcsService.class);
        elb = mock(ElbV2Service.class);
        TaskSet blue = taskSet("blue", BLUE_TASK_SET, "PRIMARY");
        TaskSet green = taskSet("green", GREEN_TASK_SET, "ACTIVE");
        resolvesTo("main", "web", MAIN);
        resolvesTo(CLUSTER_ARN, "web", MAIN);
        resolvesTo(CLUSTER_ARN, SERVICE_ARN, MAIN);
        resolvesTo(null, "web", DEFAULT);
        resolvesTo("", "web", DEFAULT);
        when(ecs.describeTaskSets("main", "web", null, REGION)).thenReturn(List.of(blue));
        when(ecs.taskDefinitionArn("web:2", REGION)).thenReturn(Optional.of(TASK_DEFINITION));
        when(ecs.taskDefinitionRoles(TASK_DEFINITION, REGION)).thenReturn(List.of(TASK_ROLE, EXECUTION_ROLE));
        when(ecs.createTaskSet(any(CreateTaskSetRequest.class), eq(REGION))).thenReturn(green);
        when(ecs.taskSetRunsItsTasks("main", "web", GREEN_TASK_SET, REGION)).thenReturn(true);
        when(elb.getTargetGroupByName(REGION, "blue")).thenReturn(targetGroup(BLUE));
        when(elb.getTargetGroupByName(REGION, "green")).thenReturn(targetGroup(GREEN));
        service = new CodeDeployService(lambda, ecs, elb, mock(SsmCommandService.class), mock(Ec2Service.class),
                JacksonConfig.jsonMapper(), new RegionResolver(REGION, ACCOUNT), null, Duration.ofSeconds(1),
                Clock.systemUTC(), null, authorizer, allowServiceRoles());
        service.initializeStorage();
        service.createApplication(REGION, "app", "ECS", null);
        createGroup("group", "main", "web");
    }

    @Test
    void aServiceRoleWithEveryPermissionRunsTheDeployment() {
        Deployment deployment = deploy(null);

        assertEquals("Succeeded", deployment.getStatus());
        ArgumentCaptor<CreateTaskSetRequest> created = ArgumentCaptor.forClass(CreateTaskSetRequest.class);
        verify(ecs).createTaskSet(created.capture(), eq(REGION));
        assertEquals(TASK_DEFINITION, created.getValue().getTaskDefinition());
        verify(ecs).startTaskSetTasks("main", "web", GREEN_TASK_SET, REGION);
        verify(elb).shiftListenerForward(REGION, LISTENER, BLUE, GREEN, 100);
        verify(ecs).updateServicePrimaryTaskSet("main", "web", GREEN_TASK_SET, REGION);
        verify(ecs).deleteTaskSet("main", "web", BLUE_TASK_SET, true, REGION);
    }

    @Test
    void withoutCreateTaskSetNoTaskIsStarted() {
        grant(managedPolicy(CREATE_TASK_SET));

        assertRefusedBeforeAnyTaskStarts(deploy(null), ROLE_ARN, "AmazonECS");
    }

    @Test
    void withoutPassRoleOfTheTaskRoleNoTaskIsStarted() {
        grant(allowActions(), allowPassRole(ECS_TASKS, EXECUTION_ROLE));

        assertRefusedBeforeAnyTaskStarts(deploy(null), ROLE_ARN, "AmazonECS");
    }

    @Test
    void withoutPassRoleOfTheExecutionRoleNoTaskIsStarted() {
        grant(allowActions(), allowPassRole(ECS_TASKS, TASK_ROLE));

        assertRefusedBeforeAnyTaskStarts(deploy(null), ROLE_ARN, "AmazonECS");
    }

    @Test
    void passRoleGrantedOnlyForAnotherServiceDoesNotCover() {
        grant(allowActions(), allowPassRole("ecs.amazonaws.com", TASK_ROLE, EXECUTION_ROLE));

        assertRefusedBeforeAnyTaskStarts(deploy(null), ROLE_ARN, "AmazonECS");
    }

    @Test
    void passRoleGrantedWithoutAServiceConditionCovers() {
        grant(allowActions(), "{\"Effect\":\"Allow\",\"Action\":\"iam:PassRole\",\"Resource\":\"*\"}");

        assertEquals("Succeeded", deploy(null).getStatus());
    }

    @Test
    void anExplicitDenyOfCreateTaskSetRefusesWhateverElseIsAllowed() {
        grant(managedPolicy(), denyAction(CREATE_TASK_SET));

        assertRefusedBeforeAnyTaskStarts(deploy(null), ROLE_ARN, "AmazonECS");
    }

    @Test
    void anExplicitDenyOfPassRoleRefusesWhateverElseIsAllowed() {
        grant(managedPolicy(), denyAction("iam:PassRole"));

        assertRefusedBeforeAnyTaskStarts(deploy(null), ROLE_ARN, "AmazonECS");
    }

    @Test
    void aServiceRoleThatDoesNotExistFailsTheDeploymentWithIamRoleMissing() {
        when(iam.findRole(ACCOUNT, ROLE_NAME)).thenReturn(Optional.empty());

        Deployment deployment = deploy(null);

        assertMissing(deployment, "The service role of the deployment group does not exist: " + ROLE_ARN);
        verify(ecs, never()).createTaskSet(any(CreateTaskSetRequest.class), anyString());
        verify(ecs, never()).startTaskSetTasks(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void aServiceRoleThatDoesNotTrustCodeDeployRefusesTheDeployment() {
        role.setAssumeRolePolicyDocument(TRUSTS_ANOTHER_SERVICE);

        assertRefusedBeforeAnyTaskStarts(deploy(null), ROLE_ARN, "AmazonECS");
    }

    @Test
    void withEnforcementOffTheServiceRoleIsNotRequired() {
        when(iamConfig.enforcementEnabled()).thenReturn(false);
        when(iam.findRole(ACCOUNT, ROLE_NAME)).thenReturn(Optional.empty());

        Deployment deployment = deploy(null);

        assertEquals("Succeeded", deployment.getStatus());
        verify(ecs).createTaskSet(any(CreateTaskSetRequest.class), eq(REGION));
        verify(ecs).startTaskSetTasks("main", "web", GREEN_TASK_SET, REGION);
    }

    @Test
    void aTaskDefinitionNamingItsRolesByShortNameIsCheckedAsTheirArns() {
        when(ecs.taskDefinitionRoles(TASK_DEFINITION, REGION)).thenReturn(List.of("web-task", "/web-execution"));
        grant(allowActions(), allowPassRole(ECS_TASKS, TASK_ROLE));

        assertRefusedBeforeAnyTaskStarts(deploy(null), ROLE_ARN, "AmazonECS");

        grant(allowActions(), allowPassRole(ECS_TASKS, TASK_ROLE, EXECUTION_ROLE));

        assertEquals("Succeeded", deploy(null).getStatus());
    }

    @Test
    void aTaskRoleNamedByItsShortNameIsCheckedAsTheArnIamHoldsItUnder() {
        String held = "arn:aws:iam::" + ACCOUNT + ":role/team/web-task";
        IamRole taskRole = new IamRole();
        taskRole.setArn(held);
        taskRole.setRoleName("web-task");
        taskRole.setPath("/team/");
        when(iam.findRole(ACCOUNT, "web-task")).thenReturn(Optional.of(taskRole));
        when(ecs.taskDefinitionRoles(TASK_DEFINITION, REGION)).thenReturn(List.of("web-task", "web-execution"));
        grant(managedPolicy(), denyResource("iam:PassRole", held));

        assertRefusedBeforeAnyTaskStarts(deploy(null), ROLE_ARN, "AmazonECS");

        grant(allowActions(), allowPassRole(ECS_TASKS, held, EXECUTION_ROLE));

        assertEquals("Succeeded", deploy(null).getStatus());
    }

    @Test
    void withoutDescribeServicesTheDeploymentFailsBeforeItReadsTheService() {
        grant(managedPolicy(DESCRIBE_SERVICES));

        Deployment deployment = deploy(null);

        assertRefused(deployment, ROLE_ARN, "AmazonECS");
        verify(ecs, never()).describeServices(anyString(), any(), anyString());
        verify(ecs, never()).createTaskSet(any(CreateTaskSetRequest.class), anyString());
    }

    /** Polled without a pause, since the status and the error were once set one after the other. */
    @Test
    void aFailedDeploymentHasItsErrorFromTheStart() {
        grant(managedPolicy(DESCRIBE_SERVICES));
        for (int i = 0; i < 100; i++) {
            Deployment deployment = service.getDeployment(REGION, start("group", null));
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (!"Failed".equals(deployment.getStatus()) && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }

            assertRefused(deployment, ROLE_ARN, "AmazonECS");
            assertNotNull(deployment.getCompleteTime());
        }
    }

    @Test
    void withoutInvokeFunctionAHookIsNotInvoked() {
        grant(managedPolicy(INVOKE_FUNCTION));

        Deployment deployment = deploy("{\"BeforeInstall\": \"validate\"}");

        assertRefused(deployment, ROLE_ARN, "AWSLambda");
        verify(lambda, never()).invoke(anyString(), anyString(), any(byte[].class), any(InvocationType.class));
        verify(ecs, never()).createTaskSet(any(CreateTaskSetRequest.class), anyString());
    }

    @Test
    void withoutModifyListenerTrafficIsNotShiftedAndTheReplacementTasksAreDiscarded() {
        grant(managedPolicy(MODIFY_LISTENER));

        Deployment deployment = deploy(null);

        assertRefused(deployment, ROLE_ARN, "AmazonElasticLoadBalancing");
        verify(elb, never()).shiftListenerForward(anyString(), anyString(), anyString(), anyString(), anyInt());
        verify(ecs, never()).updateServicePrimaryTaskSet(anyString(), anyString(), anyString(), anyString());
        verify(ecs, timeout(5000)).deleteTaskSet("main", "web", GREEN_TASK_SET, true, REGION);
    }

    @Test
    void withoutUpdateServicePrimaryTaskSetTheReplacementIsNotPromotedAndIsDiscarded() {
        grant(managedPolicy(UPDATE_PRIMARY));

        Deployment deployment = deploy(null);

        assertRefused(deployment, ROLE_ARN, "AmazonECS");
        verify(ecs, never()).updateServicePrimaryTaskSet(anyString(), anyString(), anyString(), anyString());
        verify(ecs, timeout(5000)).deleteTaskSet("main", "web", GREEN_TASK_SET, true, REGION);
        verify(elb, timeout(5000)).shiftListenerForward(REGION, LISTENER, GREEN, BLUE, 100);
    }

    @Test
    void withoutDeleteTaskSetTheBlueTaskSetIsNotDeletedAndTheDeploymentFails() {
        grant(managedPolicy(DELETE_TASK_SET));

        Deployment deployment = deploy(null);

        assertRefused(deployment, ROLE_ARN, "AmazonECS");
        verify(ecs, never()).deleteTaskSet(anyString(), anyString(), anyString(), anyBoolean(), anyString());
    }

    @Test
    void aDenyOnTheTaskSetsOfTheClusterHoldsForTheNameTheArnAndNoCluster() {
        grant(managedPolicy(), denyResource(CREATE_TASK_SET, taskSets("main")));
        assertRefusedBeforeAnyTaskStarts(deployToCluster("main", "web"), ROLE_ARN, "AmazonECS");
        assertRefusedBeforeAnyTaskStarts(deployToCluster(CLUSTER_ARN, "web"), ROLE_ARN, "AmazonECS");
        assertRefusedBeforeAnyTaskStarts(deployToCluster(CLUSTER_ARN, SERVICE_ARN), ROLE_ARN, "AmazonECS");

        grant(managedPolicy(), denyResource(CREATE_TASK_SET, taskSets("default")));
        assertRefusedBeforeAnyTaskStarts(deployToCluster("", "web"), ROLE_ARN, "AmazonECS");
        assertRefusedBeforeAnyTaskStarts(deployToCluster(null, "web"), ROLE_ARN, "AmazonECS");
    }

    @Test
    void aDenyOnTheClusterKeyHoldsForTheNameTheArnAndNoCluster() {
        grant(managedPolicy(), denyOnCluster(CREATE_TASK_SET, CLUSTER_ARN));
        assertRefusedBeforeAnyTaskStarts(deployToCluster("main", "web"), ROLE_ARN, "AmazonECS");
        assertRefusedBeforeAnyTaskStarts(deployToCluster(CLUSTER_ARN, "web"), ROLE_ARN, "AmazonECS");

        grant(managedPolicy(), denyOnCluster(CREATE_TASK_SET, DEFAULT_CLUSTER_ARN));
        assertRefusedBeforeAnyTaskStarts(deployToCluster("", "web"), ROLE_ARN, "AmazonECS");
        assertRefusedBeforeAnyTaskStarts(deployToCluster(null, "web"), ROLE_ARN, "AmazonECS");
    }

    @Test
    void aDenyOnTheClusterKeyOfDescribeServicesStopsTheDeploymentBeforeItReadsTheService() {
        grant(managedPolicy(), denyOnCluster(DESCRIBE_SERVICES, CLUSTER_ARN));

        assertRefused(deployToCluster(CLUSTER_ARN, "web"), ROLE_ARN, "AmazonECS");
        verify(ecs, never()).describeServices(anyString(), any(), anyString());
    }

    @Test
    void aDenyOnTheServiceKeyOfCreateTaskSetHolds() {
        grant(managedPolicy(), "{\"Effect\":\"Deny\",\"Action\":\"" + CREATE_TASK_SET + "\",\"Resource\":\"*\","
                + "\"Condition\":{\"ArnEquals\":{\"ecs:service\":\"" + SERVICE_ARN + "\"}}}");

        assertRefusedBeforeAnyTaskStarts(deployToCluster("main", "web"), ROLE_ARN, "AmazonECS");
    }

    @Test
    void aServiceThatEcsDoesNotFindFailsTheDeploymentBeforeAnyCall() {
        Deployment deployment = deployToCluster("main", "ghost");

        assertEquals("Failed", deployment.getStatus());
        assertEquals("DeploymentFailed", deployment.getErrorInformation().get("code"));
        verify(ecs, never()).describeServices(anyString(), any(), anyString());
        verify(ecs, never()).createTaskSet(any(CreateTaskSetRequest.class), anyString());
    }

    @Test
    void withEnforcementOffAServiceThatEcsDoesNotFindIsLeftToEcs() {
        when(iamConfig.enforcementEnabled()).thenReturn(false);

        deployToCluster("main", "ghost");

        ArgumentCaptor<CreateTaskSetRequest> created = ArgumentCaptor.forClass(CreateTaskSetRequest.class);
        verify(ecs, timeout(5000)).createTaskSet(created.capture(), eq(REGION));
        assertEquals("main", created.getValue().getCluster());
        assertEquals("ghost", created.getValue().getService());
    }

    @Test
    void theRecommendedTrustPolicyOfTheDeploymentGroupAllowsTheDeployment() {
        role.setAssumeRolePolicyDocument(trustedFromGroups("app/*", ACCOUNT));

        assertEquals("Succeeded", deploy(null).getStatus());
    }

    @Test
    void aTrustPolicyOfAnotherDeploymentGroupRefusesTheDeployment() {
        role.setAssumeRolePolicyDocument(trustedFromGroups("billing/*", ACCOUNT));

        assertRefusedBeforeAnyTaskStarts(deploy(null), ROLE_ARN, "AmazonECS");
    }

    @Test
    void aTrustPolicyOfAnotherAccountRefusesTheDeployment() {
        role.setAssumeRolePolicyDocument(trustedFromGroups("app/*", "111122223333"));

        assertRefusedBeforeAnyTaskStarts(deploy(null), ROLE_ARN, "AmazonECS");
    }

    @Test
    void theTagsOfTheTaskSetToDeleteAreEvaluated() {
        when(conditions.withResourceContext(any(), eq(DELETE_TASK_SET), eq(BLUE_TASK_SET)))
                .thenAnswer(invocation -> {
                    Map<String, List<String>> keys = new HashMap<>(invocation.<Map<String, List<String>>>getArgument(0));
                    keys.put("aws:ResourceTag/stage", List.of("prod"));
                    return keys;
                });
        grant(managedPolicy(), "{\"Effect\":\"Deny\",\"Action\":\"" + DELETE_TASK_SET + "\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/stage\":\"prod\"}}}");

        Deployment deployment = deploy(null);

        assertRefused(deployment, ROLE_ARN, "AmazonECS");
        verify(ecs, never()).deleteTaskSet("main", "web", BLUE_TASK_SET, true, REGION);
    }

    @Test
    void aTaskDefinitionThatDoesNotResolveIsRefusedNotSkipped() {
        when(ecs.taskDefinitionArn("web:2", REGION)).thenReturn(Optional.empty());

        assertRefusedBeforeAnyTaskStarts(deploy(null), ROLE_ARN, "AmazonECS");
    }

    @Test
    void withEnforcementOffATaskDefinitionThatDoesNotResolveIsLeftToEcs() {
        when(iamConfig.enforcementEnabled()).thenReturn(false);
        when(ecs.taskDefinitionArn("web:2", REGION)).thenReturn(Optional.empty());

        deploy(null);

        ArgumentCaptor<CreateTaskSetRequest> created = ArgumentCaptor.forClass(CreateTaskSetRequest.class);
        verify(ecs).createTaskSet(created.capture(), eq(REGION));
        assertEquals("web:2", created.getValue().getTaskDefinition());
    }

    @Test
    void aTaskDefinitionWithoutATaskRoleOrExecutionRoleNeedsNoPassRole() {
        when(ecs.taskDefinitionRoles(TASK_DEFINITION, REGION)).thenReturn(List.of("", " "));
        grant(allowActions());

        assertEquals("Succeeded", deploy(null).getStatus());
    }

    @Test
    void aBlankServiceRoleFailsTheDeploymentWithIamRoleMissingBeforeAnyEcsCall() {
        for (String blank : new String[] {"", " ", null}) {
            Deployment deployment = deploy(createGroup("group-" + groups++, blank, "main", "web"), null);

            assertMissing(deployment, "The deployment group has no service role.");
        }
        verify(ecs, never()).describeServices(anyString(), any(), anyString());
        verify(ecs, never()).createTaskSet(any(CreateTaskSetRequest.class), anyString());
    }

    @Test
    void withEnforcementOffAHookNameThatIsNotAFunctionIsLeftToTheInvocation() {
        when(iamConfig.enforcementEnabled()).thenReturn(false);

        Deployment deployment = deploy("{\"BeforeInstall\": \"arn:aws:lambda:eu-west-1:" + ACCOUNT
                + ":function:validate\"}");

        assertEquals("Failed", deployment.getStatus());
        assertEquals("HOOK_EXECUTION_FAILURE", deployment.getErrorInformation().get("code"));
        verify(lambda).invoke(eq(REGION), anyString(), any(byte[].class), any(InvocationType.class));
        verifyNoInteractions(conditions);
    }

    private Deployment deploy(String hook) {
        return deploy("group", hook);
    }

    private Deployment deployToCluster(String clusterReference, String serviceReference) {
        return deploy(createGroup("group-" + groups++, clusterReference, serviceReference), null);
    }

    /** A deployment group of the application that names the cluster by {@code clusterReference}, or by nothing. */
    private String createGroup(String name, String clusterReference, String serviceReference) {
        return createGroup(name, ROLE_ARN, clusterReference, serviceReference);
    }

    private String createGroup(String name, String roleArn, String clusterReference, String serviceReference) {
        Map<String, Object> ecsService = new HashMap<>();
        if (clusterReference != null) {
            ecsService.put("clusterName", clusterReference);
        }
        ecsService.put("serviceName", serviceReference);
        service.createDeploymentGroup(REGION, "app", name, "CodeDeployDefault.ECSAllAtOnce", roleArn,
                Map.of("ecsServices", List.of(ecsService), "loadBalancerInfo", LOAD_BALANCER_INFO));
        return name;
    }

    private void resolvesTo(String clusterReference, String serviceReference, EcsService.ServiceTarget target) {
        when(ecs.findServiceTarget(clusterReference, serviceReference, REGION)).thenReturn(Optional.of(target));
    }

    private Deployment deploy(String group, String hook) {
        String id = start(group, hook);
        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(25)).until(() ->
                List.of("Succeeded", "Failed", "Stopped").contains(service.getDeployment(REGION, id).getStatus()));
        return service.getDeployment(REGION, id);
    }

    private String start(String group, String hook) {
        String hooks = hook == null ? "" : ", \"Hooks\": [" + hook + "]";
        String appSpec = """
                {"version": 0.0, "Resources": [{"TargetService": {"Type": "AWS::ECS::Service",
                  "Properties": {"TaskDefinition": "web:2",
                    "LoadBalancerInfo": {"ContainerName": "web", "ContainerPort": 80}}}}]%s}
                """.formatted(hooks);
        return service.createDeployment(REGION, "app", group, null,
                Map.of("revisionType", "AppSpecContent", "appSpecContent", Map.of("content", appSpec)), "role");
    }

    private void assertRefusedBeforeAnyTaskStarts(Deployment deployment, String roleArn, String awsService) {
        assertRefused(deployment, roleArn, awsService);
        verify(ecs, never()).createTaskSet(any(CreateTaskSetRequest.class), anyString());
        verify(ecs, never()).startTaskSetTasks(anyString(), anyString(), anyString(), anyString());
    }

    /** AWS fails the deployment with {@code IAM_ROLE_PERMISSIONS} and the message of the CodeDeploy troubleshooting page. */
    private void assertRefused(Deployment deployment, String roleArn, String awsService) {
        assertEquals("Failed", deployment.getStatus());
        assertEquals("IAM_ROLE_PERMISSIONS", deployment.getErrorInformation().get("code"));
        assertEquals("The IAM role " + roleArn + " does not give you permission to perform operations in the following"
                + " AWS service: " + awsService + ". "
                + "Contact your AWS administrator if you need help. If you are an AWS administrator, you can grant "
                + "permissions to your users or groups by creating IAM policies.",
                deployment.getErrorInformation().get("message"));
    }

    /** AWS fails a deployment whose group names no existing service role with {@code IAM_ROLE_MISSING}. */
    private void assertMissing(Deployment deployment, String message) {
        assertEquals("Failed", deployment.getStatus());
        assertEquals("IAM_ROLE_MISSING", deployment.getErrorInformation().get("code"));
        assertEquals(message, deployment.getErrorInformation().get("message"));
    }

    private void grant(String... statements) {
        when(iam.resolvePrincipalContext(ROLE_ARN)).thenReturn(CallerContext.of(List.of(
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}")));
    }

    /** The service role's policy as AWSCodeDeployRoleForECS gives it, less the actions {@code withheld}. */
    private static String managedPolicy(String... withheld) {
        return allowActions(withheld) + "," + allowPassRole(ECS_TASKS, "*");
    }

    /** The managed policy's actions on every resource, less the ones {@code withheld}, and no {@code iam:PassRole}. */
    private static String allowActions(String... withheld) {
        List<String> omitted = List.of(withheld);
        List<String> actions = MANAGED_ACTIONS.stream().filter(action -> !omitted.contains(action)).toList();
        return "{\"Effect\":\"Allow\",\"Action\":" + quoted(actions) + ",\"Resource\":\"*\"}";
    }

    private static String allowPassRole(String passedToService, String... roles) {
        return "{\"Effect\":\"Allow\",\"Action\":\"iam:PassRole\",\"Resource\":" + quoted(List.of(roles))
                + ",\"Condition\":{\"StringLike\":{\"iam:PassedToService\":\"" + passedToService + "\"}}}";
    }

    private static String taskSets(String cluster) {
        return "arn:aws:ecs:" + REGION + ":" + ACCOUNT + ":task-set/" + cluster + "/web/*";
    }

    private static String denyResource(String action, String resource) {
        return "{\"Effect\":\"Deny\",\"Action\":\"" + action + "\",\"Resource\":\"" + resource + "\"}";
    }

    private static String denyOnCluster(String action, String clusterArn) {
        return "{\"Effect\":\"Deny\",\"Action\":\"" + action + "\",\"Resource\":\"*\","
                + "\"Condition\":{\"ArnEquals\":{\"ecs:cluster\":\"" + clusterArn + "\"}}}";
    }

    /** The trust policy AWS recommends against the confused deputy: CodeDeploy, for this account's matching groups. */
    private static String trustedFromGroups(String groupPattern, String sourceAccount) {
        return """
                {"Version":"2012-10-17","Statement":{"Effect":"Allow",
                "Principal":{"Service":"codedeploy.amazonaws.com"},"Action":"sts:AssumeRole",
                "Condition":{"StringEquals":{"aws:SourceAccount":"%s"},
                "StringLike":{"aws:SourceArn":"arn:aws:codedeploy:%s:%s:deploymentgroup:%s"}}}}"""
                .formatted(sourceAccount, REGION, ACCOUNT, groupPattern);
    }

    private static String denyAction(String action) {
        return "{\"Effect\":\"Deny\",\"Action\":\"" + action + "\",\"Resource\":\"*\"}";
    }

    private static String quoted(List<String> values) {
        return "[\"" + String.join("\",\"", values) + "\"]";
    }

    private static TaskSet taskSet(String id, String arn, String status) {
        TaskSet taskSet = new TaskSet();
        taskSet.setId(id);
        taskSet.setTaskSetArn(arn);
        taskSet.setStatus(status);
        return taskSet;
    }

    private static TargetGroup targetGroup(String arn) {
        TargetGroup group = new TargetGroup();
        group.setTargetGroupArn(arn);
        return group;
    }
}
