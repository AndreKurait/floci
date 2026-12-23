package io.floci.aws.services.ecs;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.AmiImageResolver;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.ResolvedAmiImage;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.TestImages;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.InstanceStateName;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.Compatibility;
import software.amazon.awssdk.services.ecs.model.ContainerInstance;
import software.amazon.awssdk.services.ecs.model.LaunchType;
import software.amazon.awssdk.services.ecs.model.NetworkMode;
import software.amazon.awssdk.services.ecs.model.Task;
import software.amazon.awssdk.services.iam.IamClient;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * An EC2 instance whose user data names a cluster is a container instance of it. A task with the network mode
 * {@code host} then runs on the instance's network: the instance reaches it on localhost, it reads the instance's
 * metadata and its own role's credentials at the addresses AWS gives them, and mounts the instance's directories.
 */
@QuarkusTest
@TestProfile(EcsEc2ContainerInstanceDockerIntegrationTest.RealInstancesAndTasks.class)
class EcsEc2ContainerInstanceDockerIntegrationTest {

    private static final Duration LIMIT = Duration.ofMinutes(2);
    private static final String TASK_TRUST = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Principal\":{\"Service\":\"ecs-tasks.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}";
    /** Answers on its port with what it found when it started. */
    private static final String APP = """
            import http.server, json, os, urllib.request
            def read(url, method="GET", **headers):
                request = urllib.request.Request(url, method=method, headers=headers)
                return urllib.request.urlopen(request, timeout=10).read().decode()
            token = read("http://169.254.169.254/latest/api/token", "PUT", **{"X-aws-ec2-metadata-token-ttl-seconds": "60"})
            found = {
                "instance": read("http://169.254.169.254/latest/meta-data/instance-id", **{"X-aws-ec2-metadata-token": token}),
                "role": json.loads(read("http://169.254.170.2" + os.environ["AWS_CONTAINER_CREDENTIALS_RELATIVE_URI"]))["RoleArn"],
                "agent": open("/host/ecs/ecs.config").read(),
                "shared": sorted(os.listdir("/host/shared")),
                "approved": os.listdir("/host/approved"),
                "outside": os.listdir("/host/outside"),
            }
            open("/host/shared/" + os.environ["PORT"], "w").close()
            class Answer(http.server.BaseHTTPRequestHandler):
                def do_GET(self):
                    self.send_response(200)
                    self.end_headers()
                    self.wfile.write(json.dumps(found).encode())
            http.server.HTTPServer(("0.0.0.0", int(os.environ["PORT"])), Answer).serve_forever()
            """;

    public static class RealInstancesAndTasks implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.ec2.mock", "false", "floci.services.ecs.mock", "false",
                    "floci.services.ecs.task-role-credentials.enabled", "true",
                    "floci.services.ecs.task-role-credentials.port", freePort(),
                    "floci.services.ecs.host-volume-roots",
                    Path.of(System.getProperty("java.io.tmpdir"), "ecs-host-volumes-" + UUID.randomUUID()).toString(),
                    "floci.docker.resource-namespace", "ecs-ec2-host-" + UUID.randomUUID());
        }

        private static String freePort() {
            try {
                return String.valueOf(FreePorts.anyInterfacePort());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    @Inject
    DockerClient docker;

    @Inject
    Ec2Service ec2Service;

    @Inject
    EmulatorConfig config;

    @InjectMock
    AmiImageResolver images;

    /** The directory of the Docker host that the settings approve for tasks. */
    private Path approved;

    /** Another directory of the Docker host. A task on an instance that names it gets the instance's, which has none there. */
    @TempDir
    Path outside;

    @BeforeEach
    void prepare() throws IOException {
        DockerAvailability.assumeLinuxDocker(docker);
        approved = Files.createDirectory(Path.of(config.services().ecs().hostVolumeRoots().orElseThrow().getFirst()));
        Files.writeString(approved.resolve("shown"), "of the Docker host");
        Files.writeString(outside.resolve("secret"), "of the Docker host");
        when(images.resolveImage(anyString())).thenReturn(ResolvedAmiImage.minimal(TestImages.PYTHON_ALPINE));
    }

    @AfterEach
    void cleanUp() throws IOException {
        if (approved != null) {
            Files.deleteIfExists(approved.resolve("shown"));
            Files.deleteIfExists(approved);
        }
    }

    /** RegisterContainerInstance can name any instance, so its tasks run as on none: on the Docker host's terms. */
    @Test
    void aTaskOnAnInstanceRegisteredByHandGetsNothingOfIt() {
        String cluster = "by-hand-" + UUID.randomUUID().toString().substring(0, 8);
        try (EcsClient ecs = AwsTestClients.create(EcsClient.builder(), "test", "test", Region.US_EAST_1);
             Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            ecs.createCluster(b -> b.clusterName(cluster));
            String instanceId = ec2.runInstances(b -> b.imageId("ami-alpine").instanceType("t3.micro").minCount(1).maxCount(1))
                    .instances().getFirst().instanceId();
            try {
                await().atMost(LIMIT).until(() -> ec2.describeInstances(b -> b.instanceIds(instanceId)).reservations().getFirst()
                        .instances().getFirst().state().name() == InstanceStateName.RUNNING);
                ecs.registerContainerInstance(b -> b.cluster(cluster)
                        .instanceIdentityDocument("{\"instanceId\":\"" + instanceId + "\"}"));
                ecs.registerTaskDefinition(b -> b.family(cluster).networkMode(NetworkMode.HOST)
                        .requiresCompatibilities(Compatibility.EC2)
                        .volumes(v -> v.name("approved").host(h -> h.sourcePath(approved.toString())))
                        .containerDefinitions(c -> c.name("app").image(TestImages.PYTHON_ALPINE).memory(128).essential(true)
                                .entryPoint("sh", "-c").command("cat /host/approved/shown && sleep 300")
                                .mountPoints(m -> m.sourceVolume("approved").containerPath("/host/approved").readOnly(true))));

                Task task = run(ecs, cluster);

                InspectContainerResponse container = docker.inspectContainerCmd(task.containers().getFirst().runtimeId()).exec();
                assertFalse(container.getHostConfig().getNetworkMode().startsWith("container:"), "a network of its own");
                assertEquals(List.of(approved.toString()), container.getMounts().stream()
                        .map(InspectContainerResponse.Mount::getSource).toList());
                ecs.stopTask(b -> b.cluster(cluster).task(task.taskArn()));
            } finally {
                ec2.terminateInstances(b -> b.instanceIds(instanceId));
            }
        }
    }

    @Test
    void aHostTaskUsesTheNetworkAndDirectoriesOfTheInstanceItIsPlacedOn() throws Exception {
        String cluster = "hosts-" + UUID.randomUUID().toString().substring(0, 8);
        String userData = "#!/bin/sh\necho ECS_CLUSTER=" + cluster + " >> /etc/ecs/ecs.config\n"
                + "sleep 3\nmkdir /opt/shared\ntouch /opt/shared/of-user-data\n";
        try (EcsClient ecs = AwsTestClients.create(EcsClient.builder(), "test", "test", Region.US_EAST_1);
             Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1);
             IamClient iam = AwsTestClients.create(IamClient.builder(), "test", "test", Region.AWS_GLOBAL)) {
            String role = iam.createRole(b -> b.roleName(cluster + "-task").assumeRolePolicyDocument(TASK_TRUST)).role().arn();
            // Before there is an instance, whose directory the definition could name. As on AWS, nobody asks yet.
            register(ecs, cluster, role, 8081);
            // Launched first: the agent goes on trying until its cluster exists.
            String instanceId = ec2.runInstances(b -> b.imageId("ami-alpine").instanceType("t3.micro").minCount(1).maxCount(1)
                    .userData(Base64.getEncoder().encodeToString(userData.getBytes(StandardCharsets.UTF_8))))
                    .instances().getFirst().instanceId();
            try {
                ecs.createCluster(b -> b.clusterName(cluster));
                String hostArn = await().atMost(LIMIT).until(() -> ecs.listContainerInstances(b -> b.cluster(cluster))
                        .containerInstanceArns(), arns -> arns.size() == 1).getFirst();
                ContainerInstance host = host(ecs, cluster, hostArn);
                assertEquals(instanceId, host.ec2InstanceId());
                assertTrue(host.agentConnected());

                Task first = run(ecs, cluster, role, 8081);
                assertEquals(host.containerInstanceArn(), first.containerInstanceArn());
                assertEquals(8081, first.containers().getFirst().networkBindings().getFirst().hostPort());
                JsonNode found = ask(instanceId, 8081);
                assertEquals(instanceId, found.path("instance").asText());
                assertEquals(role, found.path("role").asText());
                assertEquals("ECS_CLUSTER=" + cluster + "\n", found.path("agent").asText());
                assertEquals("[\"of-user-data\"]", found.path("shared").toString(), "no task comes before the user data is done");
                assertEquals("[\"shown\"]", found.path("approved").toString(), "of the Docker host what the operator approved");
                assertEquals("[]", found.path("outside").toString(), "and nothing else");

                run(ecs, cluster, role, 8082);
                assertEquals("[\"8081\",\"of-user-data\"]", ask(instanceId, 8082).path("shared").toString(),
                        "the tasks of an instance share its directories");
                assertFalse(instanceVolumes().isEmpty());

                ec2.terminateInstances(b -> b.instanceIds(instanceId));
                Task ended = await().atMost(LIMIT).until(() -> ecs.describeTasks(b -> b.cluster(cluster).tasks(first.taskArn()))
                        .tasks().getFirst(), task -> "STOPPED".equals(task.lastStatus()));
                assertEquals("Host EC2 (instance " + instanceId + ") terminated.", ended.stoppedReason());
                assertEquals("INACTIVE", host(ecs, cluster, hostArn).status());
                await().atMost(LIMIT).until(() -> instanceVolumes().isEmpty());
            } finally {
                ec2.terminateInstances(b -> b.instanceIds(instanceId));
            }
        }
    }

    private static ContainerInstance host(EcsClient ecs, String cluster, String arn) {
        return ecs.describeContainerInstances(b -> b.cluster(cluster).containerInstances(arn)).containerInstances().getFirst();
    }

    private void register(EcsClient ecs, String cluster, String role, int port) {
        ecs.registerTaskDefinition(b -> b.family(cluster).networkMode(NetworkMode.HOST)
                .requiresCompatibilities(Compatibility.EC2).taskRoleArn(role)
                .volumes(v -> v.name("agent").host(h -> h.sourcePath("/etc/ecs/")),
                        v -> v.name("shared").host(h -> h.sourcePath("/opt/shared")),
                        v -> v.name("approved").host(h -> h.sourcePath(approved.toString())),
                        v -> v.name("outside").host(h -> h.sourcePath(outside.toString())))
                .containerDefinitions(c -> c.name("app").image(TestImages.PYTHON_ALPINE).memory(128).essential(true)
                        .entryPoint("python3", "-u", "-c").command(APP)
                        .environment(e -> e.name("PORT").value(String.valueOf(port)))
                        .portMappings(p -> p.containerPort(port))
                        .mountPoints(m -> m.sourceVolume("agent").containerPath("/host/ecs").readOnly(true),
                                m -> m.sourceVolume("shared").containerPath("/host/shared"),
                                m -> m.sourceVolume("approved").containerPath("/host/approved").readOnly(true),
                                m -> m.sourceVolume("outside").containerPath("/host/outside"))));
    }

    private Task run(EcsClient ecs, String cluster, String role, int port) {
        register(ecs, cluster, role, port);
        return run(ecs, cluster);
    }

    /** A task of the family that has the cluster's name, once it runs. */
    private static Task run(EcsClient ecs, String cluster) {
        String arn = ecs.runTask(b -> b.cluster(cluster).taskDefinition(cluster).launchType(LaunchType.EC2))
                .tasks().getFirst().taskArn();
        Task task = await().atMost(LIMIT).until(() -> ecs.describeTasks(b -> b.cluster(cluster).tasks(arn)).tasks().getFirst(),
                described -> List.of("RUNNING", "STOPPED").contains(described.lastStatus()));
        assertEquals("RUNNING", task.lastStatus(), task.stoppedReason());
        return task;
    }

    /** What the task on {@code port} answers a process of the instance that asks its own localhost. */
    private JsonNode ask(String instanceId, int port) throws IOException {
        String guest = ec2Service.findInstanceForAccount("000000000000", "us-east-1", instanceId).orElseThrow()
                .getDockerContainerId();
        String answer = await().atMost(LIMIT).until(() -> ContainerExec.run(docker, guest,
                new String[]{"wget", "-qO-", "http://127.0.0.1:" + port + "/"}, 15).stdout(), said -> !said.isBlank());
        return new ObjectMapper().readTree(answer);
    }

    private List<InspectVolumeResponse> instanceVolumes() {
        return docker.listVolumesCmd().withFilter("name", List.of(ContainerStorageHelper.dockerName(config, "ecs-instance-volume")))
                .exec().getVolumes();
    }
}
