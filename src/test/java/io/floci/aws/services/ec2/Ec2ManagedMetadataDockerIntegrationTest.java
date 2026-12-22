package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.BuildImageResultCallback;
import com.github.dockerjava.api.exception.DockerException;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * A managed guest's first process and its UserData read real IMDS: the link-local route is in place before the
 * image starts, and again after a stop/start and a reboot. The guest is built from the
 * {@code docker/ec2-metadata-probe} fixture, whose entrypoint records the instance id it read from IMDS in
 * {@code /tmp/boot-instance-id} before it starts the instance's own command. A prebuilt image named by
 * {@code -Dtest.ec2-metadata-guest-image} replaces the build.
 */
@QuarkusTest
@TestProfile(Ec2ManagedMetadataDockerIntegrationTest.ManagedGuest.class)
class Ec2ManagedMetadataDockerIntegrationTest {
    private static final String IMAGE_PROPERTY = "test.ec2-metadata-guest-image";

    @Inject DockerClient docker;
    @Inject Ec2Service service;
    @InjectMock AmiImageResolver images;

    public static class ManagedGuest implements QuarkusTestProfile {
        private static final String NAMESPACE = "ec2-managed-metadata-" + UUID.randomUUID();

        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.ec2.mock", "false", "floci.docker.resource-namespace", NAMESPACE);
        }
    }

    @Test
    void metadataIsReadyAtGuestStartupAndSurvivesStopStartAndReboot() throws Exception {
        Assumptions.assumeTrue(DockerAvailability.answers(docker), "Docker must be available");
        String prebuilt = System.getProperty(IMAGE_PROPERTY);
        String image = prebuilt != null ? prebuilt : buildProbeImage();
        try {
            when(images.resolveImage(anyString())).thenReturn(ResolvedAmiImage.minimal(image));
            exerciseGuest();
        } finally {
            if (prebuilt == null) {
                docker.removeImageCmd(image).withForce(true).exec();
            }
        }
    }

    private void exerciseGuest() {
        String userData = "#!/bin/sh\n" + tokenRead() + " > /tmp/userdata-instance-id\n";
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            String id = client.runInstances(b -> b.imageId("ami-amazonlinux2023")
                    .instanceType("t3.micro").minCount(1).maxCount(1)
                    .metadataOptions(m -> m.httpTokens("required"))
                    .userData(Base64.getEncoder().encodeToString(userData.getBytes(StandardCharsets.UTF_8))))
                    .instances().getFirst().instanceId();
            Instance instance = service.findInstanceForAccount("000000000000", "us-east-1", id).orElseThrow();
            try {
                await().atMost(Duration.ofSeconds(90)).ignoreExceptionsInstanceOf(DockerException.class)
                        .untilAsserted(() -> {
                    assertEquals("running", instance.getState().getName());
                    assertEquals(id, exec(instance, "cat /tmp/boot-instance-id").trim());
                    assertEquals(id, exec(instance, "cat /tmp/userdata-instance-id").trim());
                });
                assertEquals("401", exec(instance,
                        "curl -sS --max-time 3 -o /dev/null -w '%{http_code}' "
                                + "http://169.254.169.254/latest/meta-data/instance-id"));
                client.modifyInstanceMetadataOptions(b -> b.instanceId(id).httpEndpoint("disabled"));
                assertEquals("404", exec(instance,
                        "curl -sS --max-time 3 -o /dev/null -w '%{http_code}' -X PUT "
                                + "-H 'X-aws-ec2-metadata-token-ttl-seconds: 60' "
                                + "http://169.254.169.254/latest/api/token"));
                client.modifyInstanceMetadataOptions(b -> b.instanceId(id).httpEndpoint("enabled"));
                assertEquals(id, exec(instance, tokenRead()).trim());
                exec(instance, "rm /tmp/boot-instance-id");
                client.stopInstances(b -> b.instanceIds(id));
                await().atMost(Duration.ofSeconds(45)).untilAsserted(() ->
                        assertEquals("stopped", instance.getState().getName()));
                client.startInstances(b -> b.instanceIds(id));
                await().atMost(Duration.ofSeconds(60)).ignoreExceptionsInstanceOf(DockerException.class)
                        .untilAsserted(() -> {
                    assertEquals("running", instance.getState().getName());
                    assertEquals(id, exec(instance, "cat /tmp/boot-instance-id").trim());
                    assertEquals(id, exec(instance, tokenRead()).trim());
                });
                exec(instance, "rm /tmp/boot-instance-id");
                client.rebootInstances(b -> b.instanceIds(id));
                // The reboot restarts the container in the background while the instance stays running, so an exec
                // can land between Docker's stop and start and be refused with a 409 rather than fail an assertion.
                await().atMost(Duration.ofSeconds(60)).ignoreExceptionsInstanceOf(DockerException.class)
                        .untilAsserted(() -> {
                    assertEquals(id, exec(instance, "cat /tmp/boot-instance-id").trim());
                    assertEquals(id, exec(instance, tokenRead()).trim());
                });
            } finally {
                String container = instance.getDockerContainerId();
                client.terminateInstances(b -> b.instanceIds(id));
                await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
                    assertEquals("terminated", instance.getState().getName());
                    if (container != null) {
                        assertFalse(docker.listContainersCmd().withShowAll(true).exec().stream()
                                .anyMatch(c -> container.equals(c.getId())));
                    }
                });
            }
        }
    }

    private String buildProbeImage() throws Exception {
        Path context = Path.of(getClass().getResource("/docker/ec2-metadata-probe").toURI());
        try (BuildImageResultCallback build = new BuildImageResultCallback()) {
            return docker.buildImageCmd(context.toFile())
                    .withTags(Set.of("floci-ec2-metadata-probe:" + UUID.randomUUID().toString().replace("-", "")))
                    .exec(build).awaitImageId();
        }
    }

    private String exec(Instance instance, String command) {
        ContainerExec.Result result = ContainerExec.run(docker, instance.getDockerContainerId(),
                new String[]{"sh", "-ec", command}, 10);
        assertEquals(0, result.exitCode(), result.summary());
        return result.stdout();
    }

    private static String tokenRead() {
        return "token=$(curl -fsS --max-time 3 -X PUT "
                + "-H 'X-aws-ec2-metadata-token-ttl-seconds: 60' http://169.254.169.254/latest/api/token); "
                + "curl -fsS --max-time 3 -H \"X-aws-ec2-metadata-token: $token\" "
                + "http://169.254.169.254/latest/meta-data/instance-id";
    }
}
