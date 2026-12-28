package io.floci.aws.services.batch;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.UniqueNames;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.batch.BatchClient;
import software.amazon.awssdk.services.batch.model.CEState;
import software.amazon.awssdk.services.batch.model.CEType;
import software.amazon.awssdk.services.batch.model.ClientException;
import software.amazon.awssdk.services.batch.model.ContainerDetail;
import software.amazon.awssdk.services.batch.model.ContainerProperties;
import software.amazon.awssdk.services.batch.model.JQState;
import software.amazon.awssdk.services.batch.model.JobDefinition;
import software.amazon.awssdk.services.batch.model.JobDefinitionType;
import software.amazon.awssdk.services.batch.model.LogDriver;
import software.amazon.awssdk.services.batch.model.NodeRangeProperty;
import software.amazon.awssdk.services.batch.model.ResourceRequirement;
import software.amazon.awssdk.services.batch.model.ResourceType;
import software.amazon.awssdk.services.batch.model.Secret;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** What a job definition says about its container is what AWS SDKs get back for the definition and its jobs. */
@QuarkusTest
class BatchContainerPropertiesIntegrationTest {

    private static final String JOB_ROLE = "arn:aws:iam::000000000000:role/job";

    private final String name = "container-" + UniqueNames.Base36Nanos.suffix();
    private BatchClient batch;

    @BeforeEach
    void open() {
        batch = AwsTestClients.create(BatchClient.builder(), "000000000000", Region.US_EAST_1);
    }

    @AfterEach
    void close() {
        batch.close();
    }

    @Test
    void theDefinitionAndItsJobsHaveEveryMemberOfTheContainer() {
        ContainerProperties container = container();
        String definition = register(container);

        assertEquals(container, only(definition).containerProperties());

        ContainerDetail job = submitted(definition, null);
        assertEquals(container.volumes(), job.volumes());
        assertEquals(container.mountPoints(), job.mountPoints());
        assertEquals(container.ulimits(), job.ulimits());
        assertEquals(container.secrets(), job.secrets());
        assertEquals(container.linuxParameters(), job.linuxParameters());
        assertEquals(container.logConfiguration(), job.logConfiguration());
        assertEquals(container.repositoryCredentials(), job.repositoryCredentials());
        assertEquals(container.resourceRequirements(), job.resourceRequirements());
        assertEquals("1000:1000", job.user());
        assertEquals(true, job.privileged());
        assertEquals(true, job.readonlyRootFilesystem());
        assertEquals(true, job.enableExecuteCommand());
        assertEquals(JOB_ROLE, job.jobRoleArn());
        assertEquals(container.command(), job.command());
        assertEquals("busybox:stable", job.image());
        assertNull(job.memory());
    }

    @Test
    void aSecretWithoutANameOrASourceIsRefused() {
        for (Secret incomplete : List.of(Secret.builder().name("TOKEN").build(),
                Secret.builder().valueFrom("token").build())) {
            ContainerProperties container = container().toBuilder().secrets(incomplete).build();
            assertThrows(ClientException.class, () -> register(container));
        }
    }

    @Test
    void aJobReplacesTheRequirementsOfTheTypesItNames() {
        String definition = register(container());

        ContainerDetail job = submitted(definition, List.of(requirement(ResourceType.MEMORY, "4096")));

        assertEquals(List.of(requirement(ResourceType.VCPU, "1"), requirement(ResourceType.MEMORY, "4096")),
                job.resourceRequirements());
    }

    @Test
    void theDeprecatedMembersAreKeptAndOverriddenToo() {
        String definition = register(ContainerProperties.builder().image("busybox:stable").vcpus(2).memory(512)
                .build());
        assertEquals(2, only(definition).containerProperties().vcpus());
        assertEquals(512, only(definition).containerProperties().memory());

        String id = batch.submitJob(request -> request.jobName(name).jobQueue(queue()).jobDefinition(definition)
                .containerOverrides(overrides -> overrides.memory(1024))).jobId();
        ContainerDetail job = batch.describeJobs(request -> request.jobs(id)).jobs().getFirst().container();

        assertEquals(2, job.vcpus());
        assertEquals(1024, job.memory());
        assertEquals(512, only(definition).containerProperties().memory());
    }

    @Test
    void aFargateContainerKeepsItsPlatform() {
        ContainerProperties container = ContainerProperties.builder().image("busybox:stable")
                .executionRoleArn(JOB_ROLE)
                .resourceRequirements(requirement(ResourceType.VCPU, "0.25"), requirement(ResourceType.MEMORY, "512"))
                .fargatePlatformConfiguration(platform -> platform.platformVersion("1.4.0"))
                .runtimePlatform(platform -> platform.cpuArchitecture("ARM64").operatingSystemFamily("LINUX"))
                .networkConfiguration(network -> network.assignPublicIp("ENABLED"))
                .ephemeralStorage(storage -> storage.sizeInGiB(40)).build();

        assertEquals(container, only(register(container)).containerProperties());
    }

    @Test
    void theNodesOfAMultiNodeDefinitionKeepTheirContainersAndInstanceTypes() {
        NodeRangeProperty range = NodeRangeProperty.builder().targetNodes("0:").instanceTypes("p4d.24xlarge")
                .container(container().toBuilder().instanceType("p4d.24xlarge").build()).build();
        String definition = batch.registerJobDefinition(request -> request.jobDefinitionName(name)
                .type(JobDefinitionType.MULTINODE)
                .nodeProperties(nodes -> nodes.numNodes(2).mainNode(0).nodeRangeProperties(range)))
                .jobDefinitionArn();

        assertEquals(List.of(range), only(definition).nodeProperties().nodeRangeProperties());
    }

    private static ContainerProperties container() {
        return ContainerProperties.builder().image("busybox:stable").command("echo", "hello")
                .jobRoleArn(JOB_ROLE).executionRoleArn("arn:aws:iam::000000000000:role/execution")
                .environment(entry -> entry.name("MODE").value("test"))
                .resourceRequirements(requirement(ResourceType.VCPU, "1"), requirement(ResourceType.MEMORY, "2048"))
                .volumes(volume -> volume.name("data").host(host -> host.sourcePath("/srv/data")),
                        volume -> volume.name("shared").efsVolumeConfiguration(efs -> efs.fileSystemId("fs-12345678")
                                .rootDirectory("/jobs").transitEncryption("ENABLED")))
                .mountPoints(mount -> mount.sourceVolume("data").containerPath("/data").readOnly(true))
                .user("1000:1000").privileged(true).readonlyRootFilesystem(true).enableExecuteCommand(true)
                .ulimits(ulimit -> ulimit.name("nofile").softLimit(1024).hardLimit(4096))
                .linuxParameters(linux -> linux.initProcessEnabled(true).sharedMemorySize(64).maxSwap(0).swappiness(10)
                        .devices(device -> device.hostPath("/dev/fuse").permissionsWithStrings("READ", "WRITE"))
                        .tmpfs(tmpfs -> tmpfs.containerPath("/scratch").size(32).mountOptions("noexec")))
                .secrets(secret -> secret.name("TOKEN")
                        .valueFrom("arn:aws:secretsmanager:us-east-1:000000000000:secret:token-AbCdEf"))
                .logConfiguration(logs -> logs.logDriver(LogDriver.AWSLOGS)
                        .options(Map.of("awslogs-group", "jobs", "awslogs-stream-prefix", "nightly")))
                .repositoryCredentials(credentials -> credentials.credentialsParameter(
                        "arn:aws:secretsmanager:us-east-1:000000000000:secret:registry-AbCdEf"))
                .build();
    }

    private String register(ContainerProperties container) {
        return batch.registerJobDefinition(request -> request.jobDefinitionName(name)
                .type(JobDefinitionType.CONTAINER).containerProperties(container)).jobDefinitionArn();
    }

    private JobDefinition only(String definition) {
        return batch.describeJobDefinitions(request -> request.jobDefinitions(definition)).jobDefinitions().getFirst();
    }

    private ContainerDetail submitted(String definition, List<ResourceRequirement> requirements) {
        String id = batch.submitJob(request -> request.jobName(name).jobQueue(queue()).jobDefinition(definition)
                .containerOverrides(overrides -> overrides.resourceRequirements(requirements))).jobId();
        return batch.describeJobs(request -> request.jobs(id)).jobs().getFirst().container();
    }

    private String queue() {
        String environment = batch.createComputeEnvironment(request -> request.computeEnvironmentName(name)
                .type(CEType.UNMANAGED).state(CEState.ENABLED)).computeEnvironmentArn();
        return batch.createJobQueue(request -> request.jobQueueName(name).priority(1).state(JQState.ENABLED)
                .computeEnvironmentOrder(order -> order.order(1).computeEnvironment(environment))).jobQueueArn();
    }

    private static ResourceRequirement requirement(ResourceType type, String value) {
        return ResourceRequirement.builder().type(type).value(value).build();
    }
}
