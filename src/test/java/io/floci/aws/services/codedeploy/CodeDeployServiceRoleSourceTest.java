package io.floci.aws.services.codedeploy;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.autoscaling.AutoScalingService;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.codedeploy.model.Deployment;
import io.floci.aws.services.codedeploy.model.DeploymentGroup;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.elb.ElbClassicHealthChecker;
import io.floci.aws.services.elb.ElbClassicService;
import io.floci.aws.services.elb.model.ClassicLoadBalancer;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.ScpProvider;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.ssm.SsmCommandService;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceRoles;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The deployment group is the {@code aws:SourceArn}, and its account the {@code aws:SourceAccount}, of every call the
 * service role makes for a Lambda deployment, a Classic load balancer traffic change and a launch hook, as it is for
 * an ECS deployment. A role that does not exist fails the deployment as {@code IAM_ROLE_MISSING}. The role is
 * evaluated by the real {@link ServiceRoleCallAuthorizer} against real trust policies.
 */
class CodeDeployServiceRoleSourceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String OTHER = "111122223333";
    private static final String ROLE_NAME = "CodeDeployRole";
    private static final String ROLE_ARN = "arn:aws:iam::" + ACCOUNT + ":role/" + ROLE_NAME;
    private static final String APP = "orders";
    private static final String GROUP = "blue";
    private static final String GROUP_ARN = "arn:aws:codedeploy:" + REGION + ":" + ACCOUNT + ":deploymentgroup:"
            + APP + "/" + GROUP;
    private static final String ALIAS_ARN = "arn:aws:lambda:" + REGION + ":" + ACCOUNT + ":function:myFunc:live";
    private static final String TRUST = """
            {"Version":"2012-10-17","Statement":{"Effect":"Allow",
            "Principal":{"Service":"codedeploy.amazonaws.com"},"Action":"sts:AssumeRole"}}""";
    private static final String ALLOW_ALL = "{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}";
    private static final String INSTANCE = "i-0123456789abcdef0";
    private static final String BALANCER = "frontend";
    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");

    private final Map<String, IamService.CallerArns> sessions = new HashMap<>();
    private IamService iam;
    private IamRole role;
    private IamConditionContextResolver conditions;
    private ServiceRoleCallAuthorizer authorizer;
    private LambdaService lambda;
    private CodeDeployService service;
    private ElbClassicService loadBalancers;
    private AutoScalingService scaling;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        EmulatorConfig emulator = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(emulator.services().iam().enforcementEnabled()).thenReturn(true);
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
        grant(ALLOW_ALL);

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
        authorizer = new ServiceRoleCallAuthorizer(emulator, iam,
                new AssumeRolePolicyEvaluator(JacksonConfig.jsonMapper(), evaluator), evaluator, providers,
                scpInstance, conditions, clock);

        lambda = mock(LambdaService.class);
        service = new CodeDeployService(lambda, mock(EcsService.class), mock(ElbV2Service.class),
                mock(SsmCommandService.class), mock(Ec2Service.class), JacksonConfig.jsonMapper(),
                new RegionResolver(REGION, ACCOUNT), null, Duration.ofSeconds(1), Clock.systemUTC(), null,
                authorizer, allowServiceRoles());
        service.initializeStorage();
        loadBalancers = mock(ElbClassicService.class);
        scaling = mock(AutoScalingService.class);
    }

    // ---- Lambda -----------------------------------------------------------------------------------------

    @Test
    void aLambdaDeploymentRunsWhenTheTrustPolicyNamesItsGroupAndAccount() {
        role.setAssumeRolePolicyDocument(trustedFromGroups(APP + "/*", ACCOUNT));

        Deployment deployment = deployLambda();

        assertEquals("Succeeded", deployment.getStatus());
        verify(lambda).updateAlias(REGION, "myFunc", "live", "2", null, Map.of());
    }

    @Test
    void aLambdaDeploymentIsRefusedWhenTheTrustPolicyNamesAnotherGroup() {
        role.setAssumeRolePolicyDocument(trustedFromGroups("billing/*", ACCOUNT));

        Deployment deployment = deployLambda();

        assertLambdaRefused(deployment);
        verify(lambda, never()).getAlias(anyString(), anyString(), anyString());
        verify(lambda, never()).updateAlias(anyString(), anyString(), anyString(), anyString(), any(), any());
    }

    @Test
    void aLambdaDeploymentIsRefusedWhenTheTrustPolicyNamesAnotherAccount() {
        role.setAssumeRolePolicyDocument(trustedFromGroups(APP + "/*", OTHER));

        Deployment deployment = deployLambda();

        assertLambdaRefused(deployment);
        verify(lambda, never()).updateAlias(anyString(), anyString(), anyString(), anyString(), any(), any());
    }

    @Test
    void theTagsOfTheLambdaFunctionAreEvaluatedForALambdaDeployment() {
        grant(ALLOW_ALL, """
                {"Effect":"Deny","Action":"lambda:GetAlias","Resource":"*",
                "Condition":{"StringEquals":{"aws:ResourceTag/stage":"prod"}}}""");
        when(conditions.withResourceContext(any(), eq("lambda:GetAlias"), eq(ALIAS_ARN)))
                .thenReturn(Map.of("aws:ResourceTag/stage", List.of("prod")));

        Deployment deployment = deployLambda();

        assertLambdaRefused(deployment);
        verify(lambda, never()).getAlias(anyString(), anyString(), anyString());
    }

    @Test
    void aLambdaDeploymentWhoseServiceRoleDoesNotExistFailsWithIamRoleMissing() {
        when(iam.findRole(ACCOUNT, ROLE_NAME)).thenReturn(Optional.empty());

        Deployment deployment = deployLambda();

        assertMissing(deployment);
        verify(lambda, never()).updateAlias(anyString(), anyString(), anyString(), anyString(), any(), any());
    }

    @Test
    void aLambdaDeploymentNamingARoleOfAnotherAccountFailsWithIamRolePermissionsWithoutLookingItUp() {
        String otherRole = "arn:aws:iam::" + OTHER + ":role/" + ROLE_NAME;
        when(iam.findRole(OTHER, ROLE_NAME)).thenReturn(Optional.of(role));

        Deployment deployment = deployLambda(otherRole);

        assertEquals("Failed", deployment.getStatus());
        assertEquals("IAM_ROLE_PERMISSIONS", deployment.getErrorInformation().get("code"));
        verify(iam, never()).findRole(eq(OTHER), anyString());
        verify(lambda, never()).updateAlias(anyString(), anyString(), anyString(), anyString(), any(), any());
    }

    @Test
    void aLambdaDeploymentNamingAMissingRoleOfAnotherAccountFailsWithTheSameError() {
        Deployment deployment = deployLambda("arn:aws:iam::" + OTHER + ":role/gone");

        assertEquals("Failed", deployment.getStatus());
        assertEquals("IAM_ROLE_PERMISSIONS", deployment.getErrorInformation().get("code"));
        verify(iam, never()).findRole(eq(OTHER), anyString());
    }

    @Test
    void aLambdaDeploymentWhoseRoleTrustsAnotherServiceFailsWithIamRolePermissionsNotMissing() {
        role.setAssumeRolePolicyDocument(TRUST.replace("codedeploy", "events"));

        assertLambdaRefused(deployLambda());
    }

    // ---- Classic load balancer traffic --------------------------------------------------------------------

    @Test
    void aTrafficChangeRunsWhenTheTrustPolicyNamesTheGroupAndAccount() throws Exception {
        role.setAssumeRolePolicyDocument(trustedFromGroups(APP + "/*", ACCOUNT));
        List<String> registered = balancer();

        traffic().change(plan(), INSTANCE, false, Duration.ofSeconds(5), () -> false);

        assertEquals(List.of(), registered);
        verify(loadBalancers).deregisterInstances(REGION, BALANCER, List.of(INSTANCE));
    }

    @Test
    void aTrafficChangeIsRefusedWhenTheTrustPolicyNamesAnotherGroup() {
        role.setAssumeRolePolicyDocument(trustedFromGroups("billing/*", ACCOUNT));
        balancer();

        AwsException refused = assertThrows(AwsException.class,
                () -> traffic().change(plan(), INSTANCE, false, Duration.ofSeconds(5), () -> false));

        assertEquals("IAM_ROLE_PERMISSIONS", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("DeregisterInstancesFromLoadBalancer"), refused.getMessage());
        verify(loadBalancers, never()).deregisterInstances(anyString(), anyString(), any());
    }

    @Test
    void aTrafficChangeIsRefusedWhenTheTrustPolicyNamesAnotherAccount() {
        role.setAssumeRolePolicyDocument(trustedFromGroups(APP + "/*", OTHER));
        balancer();

        AwsException refused = assertThrows(AwsException.class,
                () -> traffic().change(plan(), INSTANCE, true, Duration.ofSeconds(5), () -> false));

        assertEquals("IAM_ROLE_PERMISSIONS", refused.getErrorCode());
        verify(loadBalancers, never()).registerInstances(anyString(), anyString(), any());
    }

    @Test
    void aTrafficChangeWhoseServiceRoleDoesNotExistFailsWithIamRoleMissing() {
        when(iam.findRole(ACCOUNT, ROLE_NAME)).thenReturn(Optional.empty());
        balancer();

        AwsException missing = assertThrows(AwsException.class,
                () -> traffic().change(plan(), INSTANCE, false, Duration.ofSeconds(5), () -> false));

        assertEquals("IAM_ROLE_MISSING", missing.getErrorCode());
        assertEquals("The service role of the deployment group does not exist: " + ROLE_ARN, missing.getMessage());
        verify(loadBalancers, never()).deregisterInstances(anyString(), anyString(), any());
    }

    @Test
    void aTrafficChangeWhoseServiceRoleIsOfAnotherAccountFailsWithIamRolePermissionsWithoutLookingItUp() {
        String otherRole = "arn:aws:iam::" + OTHER + ":role/" + ROLE_NAME;
        when(iam.findRole(OTHER, ROLE_NAME)).thenReturn(Optional.of(role));
        balancer();
        CodeDeployClassicTraffic.Plan plan = new CodeDeployClassicTraffic.Plan(ACCOUNT, REGION, otherRole, GROUP_ARN,
                List.of(BALANCER));

        AwsException refused = assertThrows(AwsException.class,
                () -> traffic().change(plan, INSTANCE, false, Duration.ofSeconds(5), () -> false));

        assertEquals("IAM_ROLE_PERMISSIONS", refused.getErrorCode());
        verify(iam, never()).findRole(eq(OTHER), anyString());
        verify(loadBalancers, never()).deregisterInstances(anyString(), anyString(), any());
    }

    @Test
    void aTrafficChangeThatCannotReadInstanceHealthIsRefusedAfterItsWrite() {
        grant(ALLOW_ALL, """
                {"Effect":"Deny","Action":"elasticloadbalancing:DescribeInstanceHealth","Resource":"*"}""");
        balancer();

        AwsException refused = assertThrows(AwsException.class,
                () -> traffic().change(plan(), INSTANCE, false, Duration.ofSeconds(5), () -> false));

        assertEquals("IAM_ROLE_PERMISSIONS", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("DescribeInstanceHealth"), refused.getMessage());
    }

    // ---- Launch hooks -------------------------------------------------------------------------------------

    @Test
    void aLaunchHookCallRunsWhenTheTrustPolicyNamesTheGroupAndAccount() {
        role.setAssumeRolePolicyDocument(trustedFromGroups(APP + "/*", ACCOUNT));
        CodeDeployLaunchHooks hooks = launchHooks();

        hooks.heartbeat(REGION, deploymentGroup(), "web", INSTANCE, "token");
        hooks.complete(REGION, deploymentGroup(), "web", INSTANCE, "token", "CONTINUE");

        verify(scaling).recordLifecycleActionHeartbeat(REGION, "web", CodeDeployLaunchHooks.hookName(deploymentGroup()),
                INSTANCE, "token");
        verify(scaling).completeLifecycleAction(REGION, "web", CodeDeployLaunchHooks.hookName(deploymentGroup()),
                INSTANCE, "CONTINUE", "token");
    }

    @Test
    void aLaunchHookCallIsRefusedWhenTheTrustPolicyNamesAnotherGroup() {
        role.setAssumeRolePolicyDocument(trustedFromGroups("billing/*", ACCOUNT));
        CodeDeployLaunchHooks hooks = launchHooks();

        AwsException heartbeat = assertThrows(AwsException.class,
                () -> hooks.heartbeat(REGION, deploymentGroup(), "web", INSTANCE, "token"));
        AwsException complete = assertThrows(AwsException.class,
                () -> hooks.complete(REGION, deploymentGroup(), "web", INSTANCE, "token", "CONTINUE"));

        assertEquals("InvalidRoleException", heartbeat.getErrorCode());
        assertEquals("InvalidRoleException", complete.getErrorCode());
        verify(scaling, never()).recordLifecycleActionHeartbeat(anyString(), anyString(), anyString(), anyString(),
                anyString());
        verify(scaling, never()).completeLifecycleAction(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString());
    }

    @Test
    void aLaunchHookCallIsRefusedWhenTheTrustPolicyNamesAnotherAccount() {
        role.setAssumeRolePolicyDocument(trustedFromGroups(APP + "/*", OTHER));
        CodeDeployLaunchHooks hooks = launchHooks();

        AwsException refused = assertThrows(AwsException.class,
                () -> hooks.heartbeat(REGION, deploymentGroup(), "web", INSTANCE, "token"));

        assertEquals("InvalidRoleException", refused.getErrorCode());
        verify(scaling, never()).recordLifecycleActionHeartbeat(anyString(), anyString(), anyString(), anyString(),
                anyString());
    }

    @Test
    void theTagsOfTheAutoScalingGroupAreEvaluatedForALaunchHookCall() {
        grant(ALLOW_ALL, """
                {"Effect":"Deny","Action":"autoscaling:RecordLifecycleActionHeartbeat","Resource":"*",
                "Condition":{"StringEquals":{"aws:ResourceTag/stage":"prod"}}}""");
        CodeDeployLaunchHooks hooks = launchHooks();

        AwsException refused = assertThrows(AwsException.class,
                () -> hooks.heartbeat(REGION, deploymentGroup(), "web", INSTANCE, "token"));

        assertEquals("InvalidRoleException", refused.getErrorCode());
        verify(scaling, never()).recordLifecycleActionHeartbeat(anyString(), anyString(), anyString(), anyString(),
                anyString());
    }

    // ---- Helpers ------------------------------------------------------------------------------------------

    private Deployment deployLambda() {
        return deployLambda(ROLE_ARN);
    }

    private Deployment deployLambda(String roleArn) {
        service.createApplication(REGION, APP, "Lambda", null);
        service.createDeploymentGroup(REGION, APP, GROUP, "CodeDeployDefault.LambdaAllAtOnce", roleArn, null, null);
        String content = """
                {"version": "0.0", "Resources": [{"myFunc": {"Type": "AWS::Lambda::Function", "Properties": {
                  "Name": "myFunc", "Alias": "live", "CurrentVersion": "1", "TargetVersion": "2"}}}]}""";
        String id = service.createDeployment(REGION, APP, GROUP, null,
                Map.of("revisionType", "AppSpecContent", "appSpecContent", Map.of("content", content)), null);
        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(25)).until(() ->
                List.of("Succeeded", "Failed", "Stopped").contains(service.getDeployment(REGION, id).getStatus()));
        return service.getDeployment(REGION, id);
    }

    private void assertLambdaRefused(Deployment deployment) {
        assertEquals("Failed", deployment.getStatus());
        assertEquals("IAM_ROLE_PERMISSIONS", deployment.getErrorInformation().get("code"));
        assertEquals("The IAM role " + ROLE_ARN + " does not give you permission to perform operations in the"
                + " following AWS service: AWSLambda. "
                + "Contact your AWS administrator if you need help. If you are an AWS administrator, you can grant "
                + "permissions to your users or groups by creating IAM policies.",
                deployment.getErrorInformation().get("message"));
    }

    private void assertMissing(Deployment deployment) {
        assertEquals("Failed", deployment.getStatus());
        assertEquals("IAM_ROLE_MISSING", deployment.getErrorInformation().get("code"));
        assertEquals("The service role of the deployment group does not exist: " + ROLE_ARN,
                deployment.getErrorInformation().get("message"));
    }

    private CodeDeployClassicTraffic traffic() {
        return new CodeDeployClassicTraffic(loadBalancers, authorizer, JacksonConfig.jsonMapper());
    }

    private CodeDeployClassicTraffic.Plan plan() {
        return new CodeDeployClassicTraffic.Plan(ACCOUNT, REGION, ROLE_ARN, GROUP_ARN, List.of(BALANCER));
    }

    /** A Classic load balancer that has the instance registered, healthy and not draining. Returns its instances. */
    private List<String> balancer() {
        List<String> registered = new ArrayList<>(List.of(INSTANCE));
        ClassicLoadBalancer loadBalancer = new ClassicLoadBalancer();
        loadBalancer.setLoadBalancerName(BALANCER);
        loadBalancer.setAccountId(ACCOUNT);
        loadBalancer.setRegion(REGION);
        loadBalancer.setTags(Map.of());
        loadBalancer.setInstanceIds(registered);
        when(loadBalancers.requireLoadBalancer(REGION, BALANCER)).thenReturn(loadBalancer);
        when(loadBalancers.deregisterInstances(REGION, BALANCER, List.of(INSTANCE))).thenAnswer(call -> {
            registered.clear();
            return List.of();
        });
        when(loadBalancers.registerInstances(REGION, BALANCER, List.of(INSTANCE))).thenAnswer(call -> {
            registered.add(INSTANCE);
            return List.of(INSTANCE);
        });
        when(loadBalancers.deregisteringInstances(REGION, BALANCER)).thenReturn(Set.of());
        when(loadBalancers.describeInstanceHealth(REGION, BALANCER, List.of(INSTANCE))).thenReturn(
                Map.of(INSTANCE, new ElbClassicHealthChecker.InstanceHealth("InService", "N/A", "")));
        return registered;
    }

    private CodeDeployLaunchHooks launchHooks() {
        AutoScalingGroup group = new AutoScalingGroup();
        group.setAutoScalingGroupName("web");
        group.setAutoScalingGroupArn("arn:aws:autoscaling:" + REGION + ":" + ACCOUNT
                + ":autoScalingGroup:6d3f:autoScalingGroupName/web");
        group.setTags(Map.of("stage", "prod"));
        when(scaling.describeAutoScalingGroups(REGION, List.of("web"))).thenReturn(List.of(group));
        return new CodeDeployLaunchHooks(scaling, authorizer, new RegionResolver(REGION, ACCOUNT));
    }

    private static DeploymentGroup deploymentGroup() {
        DeploymentGroup group = new DeploymentGroup();
        group.setApplicationName(APP);
        group.setDeploymentGroupName(GROUP);
        group.setDeploymentGroupId("d-0001");
        group.setServiceRoleArn(ROLE_ARN);
        group.setComputePlatform("Server");
        return group;
    }

    private void grant(String... statements) {
        when(iam.resolvePrincipalContext(ROLE_ARN)).thenReturn(CallerContext.of(List.of(
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}")));
    }

    /** The trust policy AWS recommends against the confused deputy: CodeDeploy, for the matching groups. */
    private static String trustedFromGroups(String groupPattern, String sourceAccount) {
        return """
                {"Version":"2012-10-17","Statement":{"Effect":"Allow",
                "Principal":{"Service":"codedeploy.amazonaws.com"},"Action":"sts:AssumeRole",
                "Condition":{"StringEquals":{"aws:SourceAccount":"%s"},
                "StringLike":{"aws:SourceArn":"arn:aws:codedeploy:%s:%s:deploymentgroup:%s"}}}}"""
                .formatted(sourceAccount, REGION, ACCOUNT, groupPattern);
    }
}
