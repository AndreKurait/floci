package io.floci.aws.services.batch;

import com.github.dockerjava.api.model.AuthConfig;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.docker.ContainerLogSink;
import io.floci.aws.services.batch.model.BatchJob;
import io.floci.aws.services.ecr.registry.EcrWorkloadImagePull;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.InstanceProfile;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class BatchImagePullServiceTest {
    private static final String ACCOUNT = "111111111111";
    private static final String JOB = "arn:aws:batch:us-east-1:111111111111:job/job-1";
    private static final String TASK = "arn:aws:ecs:us-east-1:111111111111:task/job-1";
    private static final String EXECUTION_ROLE = "arn:aws:iam::111111111111:role/execution";
    private static final String NODE_ROLE = "arn:aws:iam::111111111111:role/node";
    private static final String INSTANCE_ROLE = "arn:aws:iam::111111111111:role/ecsInstanceRole";
    private static final String PROFILE_ARN = "arn:aws:iam::111111111111:instance-profile/ecsInstanceRole";
    private static final String IMAGE = "111111111111.dkr.ecr.us-east-1.amazonaws.com/image:latest";

    private EmulatorConfig config;
    private IamService iam;
    private ServiceRoleAuthorizer roles;
    private EcrWorkloadImagePull credentials;
    private BatchImagePullService service;
    private Function<Supplier<AuthConfig>, String> operation;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        iam = mock(IamService.class);
        roles = mock(ServiceRoleAuthorizer.class);
        credentials = mock(EcrWorkloadImagePull.class);
        operation = mock(Function.class);
        when(roles.refusal(anyString(), anyString(), anyString(), anyString(), any())).thenReturn(Optional.empty());
        when(credentials.withAuthenticatedRolePull(anyString(), anyString(), anyString(), any()))
                .thenReturn("pulled");
        service = new BatchImagePullService(config, iam, roles, credentials);
        InstanceProfile profile = new InstanceProfile("AIPA1", "ecsInstanceRole", "/", PROFILE_ARN);
        profile.setRoleNames(List.of("ecsInstanceRole"));
        when(iam.findInstanceProfile(ACCOUNT, "ecsInstanceRole")).thenReturn(Optional.of(profile));
        when(iam.findRole(ACCOUNT, "ecsInstanceRole")).thenReturn(Optional.of(
                new IamRole("AROAINSTANCE", "ecsInstanceRole", "/", INSTANCE_ROLE, "{}")));
    }

    @Test
    void aFargateJobPullsWithItsExecutionRoleAsTheEcsTasksPrincipalNamingTheJobsTask() {
        assertEquals("pulled", service.pull(fargateJob(), null, IMAGE, operation));

        verify(roles).refusal(EXECUTION_ROLE, ACCOUNT, ServicePrincipals.of("ecs-tasks"), TASK, List.of());
        verify(credentials).withAuthenticatedRolePull(IMAGE, EXECUTION_ROLE, TASK, operation);
        verifyNoInteractions(iam, operation);
    }

    @Test
    void aMultiNodeNodePullsWithItsOwnExecutionRole() {
        assertEquals("pulled", service.pull(fargateJob(), NODE_ROLE, IMAGE, operation));

        verify(roles).refusal(NODE_ROLE, ACCOUNT, ServicePrincipals.of("ecs-tasks"), TASK, List.of());
        verify(credentials).withAuthenticatedRolePull(IMAGE, NODE_ROLE, TASK, operation);
    }

    @Test
    void aFargateJobWithoutAnExecutionRoleIsRefusedBeforeAnyPull() {
        BatchJob job = fargateJob();
        job.setExecutionRoleArn(null);

        AwsException refused = assertThrows(AwsException.class, () -> service.pull(job, null, IMAGE, operation));

        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("executionRoleArn"), refused.getMessage());
        verifyNoInteractions(credentials, operation);
    }

    @ParameterizedTest
    @ValueSource(strings = {PROFILE_ARN, "ecsInstanceRole"})
    void anEc2JobPullsWithTheSingleRoleOfItsComputeEnvironmentsInstanceProfile(String profile) {
        assertEquals("pulled", service.pull(ec2Job(profile), null, IMAGE, operation));

        verify(roles).refusal(INSTANCE_ROLE, ACCOUNT, ServicePrincipals.of("ec2"), JOB, List.of());
        verify(credentials).withAuthenticatedRolePull(IMAGE, INSTANCE_ROLE, JOB, operation);
    }

    @Test
    void anEc2JobIgnoresAnExecutionRoleAndNeedsTheInstanceRole() {
        BatchJob job = ec2Job(null);
        job.setExecutionRoleArn(EXECUTION_ROLE);

        AwsException refused = assertThrows(AwsException.class, () -> service.pull(job, EXECUTION_ROLE, IMAGE, operation));

        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("instanceRole"), refused.getMessage());
        verifyNoInteractions(credentials, operation);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:iam::222222222222:instance-profile/ecsInstanceRole",
            "arn:aws-cn:iam::111111111111:instance-profile/ecsInstanceRole",
            "arn:aws:iam::111111111111:role/ecsInstanceRole",
            "other:profile",
            "missing"})
    void anEc2JobWhoseInstanceProfileIsForeignMalformedOrUnknownIsRefused(String profile) {
        assertThrows(AwsException.class, () -> service.pull(ec2Job(profile), null, IMAGE, operation));

        verifyNoInteractions(credentials, operation);
    }

    @Test
    void anInstanceProfileWithNoOrSeveralRolesIsRefused() {
        InstanceProfile profile = new InstanceProfile("AIPA1", "ecsInstanceRole", "/", PROFILE_ARN);
        when(iam.findInstanceProfile(ACCOUNT, "ecsInstanceRole")).thenReturn(Optional.of(profile));
        assertThrows(AwsException.class, () -> service.pull(ec2Job(PROFILE_ARN), null, IMAGE, operation));

        profile.setRoleNames(List.of("a", "b"));
        assertThrows(AwsException.class, () -> service.pull(ec2Job(PROFILE_ARN), null, IMAGE, operation));

        profile.setRoleNames(List.of("gone"));
        when(iam.findRole(ACCOUNT, "gone")).thenReturn(Optional.empty());
        assertThrows(AwsException.class, () -> service.pull(ec2Job(PROFILE_ARN), null, IMAGE, operation));
        verifyNoInteractions(credentials, operation);
    }

    @Test
    void aRoleTheServiceMayNotAssumeIsRefusedWithTheTrustReason() {
        when(roles.refusal(eq(EXECUTION_ROLE), anyString(), anyString(), anyString(), any()))
                .thenReturn(Optional.of("trust policy does not allow ecs-tasks"));

        AwsException refused = assertThrows(AwsException.class, () -> service.pull(fargateJob(), null, IMAGE, operation));

        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("trust policy"), refused.getMessage());
        verify(credentials, never()).withAuthenticatedRolePull(anyString(), anyString(), anyString(), any());
    }

    @Test
    void aJobWithoutABatchIdentityIsRefused() {
        BatchJob job = fargateJob();
        job.setJobArn("arn:aws:lambda:us-east-1:111111111111:function:f");
        assertThrows(AwsException.class, () -> service.pull(job, null, IMAGE, operation));
        job.setJobArn(null);
        assertThrows(AwsException.class, () -> service.pull(job, null, IMAGE, operation));
        verifyNoInteractions(credentials, operation);
    }

    @Test
    void aPathStyleImageOnAHostFlociServesIsAuthorizedLikeAnAwsHostedOne() {
        when(config.hostname()).thenReturn(Optional.of("registry.floci.test"));
        when(config.port()).thenReturn(4566);
        String served = "registry.floci.test:4566/111111111111/us-east-1/image:latest";

        assertEquals("pulled", service.pull(fargateJob(), null, served, operation));
        verify(credentials).withAuthenticatedRolePull(served, EXECUTION_ROLE, TASK, operation);
        BatchJob unroled = fargateJob();
        unroled.setExecutionRoleArn(null);
        assertThrows(AwsException.class, () -> service.pull(unroled, null, served, operation));

        when(operation.apply(null)).thenReturn("original");
        assertEquals("original", service.pull(unroled, null,
                "other.example:4566/111111111111/us-east-1/image:latest", operation));
    }

    @Test
    void withoutEnforcementOrForAnImageOutsideEcrNoCredentialIsIssued() {
        when(operation.apply(null)).thenReturn("original");
        assertEquals("original", service.pull(fargateJob(), null, "public.example/image:1", operation));
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        assertEquals("original", service.pull(fargateJob(), null, IMAGE, operation));
        BatchJob unidentified = new BatchJob();
        assertEquals("original", service.pull(unidentified, null, IMAGE, operation));
        assertNull(unidentified.getJobArn());
        verifyNoInteractions(credentials, roles, iam);
    }

    @Test
    void anExecutionRoleWritesTheLogsOfEveryJobThatHasOne() {
        BatchJob ec2 = ec2Job(PROFILE_ARN);
        ec2.setExecutionRoleArn(EXECUTION_ROLE);

        for (BatchJob job : List.of(fargateJob(), ec2)) {
            assertEquals(new ContainerLogSink.Writer(ACCOUNT, EXECUTION_ROLE, "ecs-tasks.amazonaws.com", TASK),
                    service.logWriter(job, null));
            assertEquals(NODE_ROLE, service.logWriter(job, NODE_ROLE).roleArn());
        }
    }

    @Test
    void theInstanceRoleWritesTheLogsOfAnEc2JobWithoutAnExecutionRole() {
        assertEquals(new ContainerLogSink.Writer(ACCOUNT, INSTANCE_ROLE, "ec2.amazonaws.com", JOB),
                service.logWriter(ec2Job(PROFILE_ARN), null));

        AwsException refused = assertThrows(AwsException.class, () -> service.logWriter(ec2Job(null), null));
        assertEquals("ResourceInitializationError", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("needs a compute environment with an instanceRole"),
                refused.getMessage());

        BatchJob fargate = fargateJob();
        fargate.setExecutionRoleArn(null);
        assertNull(service.logWriter(fargate, null).roleArn());
    }

    private static BatchJob fargateJob() {
        BatchJob job = new BatchJob();
        job.setJobId("job-1");
        job.setJobArn(JOB);
        job.setAccountId(ACCOUNT);
        job.setPullPlatform("FARGATE");
        job.setExecutionRoleArn(EXECUTION_ROLE);
        return job;
    }

    private static BatchJob ec2Job(String instanceProfile) {
        BatchJob job = new BatchJob();
        job.setJobId("job-1");
        job.setJobArn(JOB);
        job.setAccountId(ACCOUNT);
        job.setPullPlatform("EC2");
        job.setInstanceProfile(instanceProfile);
        return job;
    }
}
