package io.floci.aws.services.ssm;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.services.ec2.AmiImageResolver;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.ResolvedAmiImage;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.TestImages;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.GetCommandInvocationResponse;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

@QuarkusTest
@TestProfile(SsmExecutableScriptDockerIntegrationTest.Profile.class)
class SsmExecutableScriptDockerIntegrationTest {
    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.ssm.direct-command-execution-enabled", "true",
                    "floci.services.ec2.mock", "false",
                    "floci.services.ec2.privileged", "false",
                    "floci.services.ec2.volume-block-devices", "false",
                    "floci.services.ec2.vpc-networks.enabled", "false");
        }
    }

    @Inject
    DockerClient docker;

    @Inject
    Ec2Service ec2Service;

    @InjectMock
    AmiImageResolver images;

    @Test
    void directCompatibilityRunsTheGuestInterpreterAndPreservesFailures(@TempDir Path directory) throws Exception {
        try {
            docker.pingCmd().exec();
        } catch (RuntimeException unavailable) {
            Assumptions.abort("Docker daemon is unavailable: " + unavailable.getMessage());
        }
        Files.writeString(directory.resolve("Dockerfile"), """
                FROM %s
                ENTRYPOINT ["sh", "-c", "trap 'exit 0' TERM; sleep 2147483647 & wait"]
                """.formatted(TestImages.DEBIAN));
        String image = docker.buildImageCmd(directory.toFile()).start().awaitImageId();
        when(images.resolveImage("ami-ssm-script")).thenReturn(
                new ResolvedAmiImage(image, "image", false, null));
        StaticCredentialsProvider credentials = StaticCredentialsProvider.create(
                AwsBasicCredentials.create("test", "test"));
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1);
             SsmClient ssm = AwsTestClients.create(SsmClient.builder(), "test", Region.US_EAST_1)) {
            String instance = ec2.runInstances(request -> request.imageId("ami-ssm-script")
                    .instanceType("t3.micro").minCount(1).maxCount(1)).instances().getFirst().instanceId();
            try {
                // An instance is running before its guest has started.
                ec2Service.awaitContainerLaunch(ec2Service.getInstance(Region.US_EAST_1.id(), instance).orElseThrow());
                String script = "#!/bin/cat\nthis is input for cat, not a shell command";
                GetCommandInvocationResponse result = run(ssm, instance, script);
                assertEquals("Success", result.statusAsString());
                assertEquals(script + "\n", result.standardOutputContent());
                assertEquals(0, result.responseCode());

                result = run(ssm, instance, "#!/bin/sh -e\nfalse\nprintf 'must not run'");
                assertEquals("Failed", result.statusAsString());
                assertEquals(1, result.responseCode());
                assertEquals("", result.standardOutputContent());

                result = run(ssm, instance, "pwd\nprintf diagnostic >&2\nexit 7");
                assertEquals("Failed", result.statusAsString());
                assertEquals(7, result.responseCode());
                assertEquals("/tmp\n", result.standardOutputContent());
                assertEquals("diagnostic", result.standardErrorContent());

                result = run(ssm, instance, "find /tmp -type d -name 'floci-ssm.*'");
                assertEquals("Success", result.statusAsString());
                assertEquals(1, result.standardOutputContent().lines().count(),
                        "Only the current invocation's temporary directory may remain");
            } finally {
                ec2.terminateInstances(request -> request.instanceIds(instance));
                await().atMost(Duration.ofSeconds(30)).until(() -> docker.listContainersCmd()
                        .withShowAll(true).withAncestorFilter(List.of(image)).exec().isEmpty());
            }
        } finally {
            docker.removeImageCmd(image).exec();
        }
    }

    private GetCommandInvocationResponse run(SsmClient ssm, String instance, String script) {
        String command = ssm.sendCommand(request -> request.documentName("AWS-RunShellScript")
                .instanceIds(instance).parameters(Map.of(
                        "commands", List.of(script), "workingDirectory", List.of("/tmp"),
                        "executionTimeout", List.of("10")))).command().commandId();
        await().atMost(Duration.ofSeconds(20)).until(() -> {
            String status = ssm.getCommandInvocation(request -> request.commandId(command)
                    .instanceId(instance)).statusAsString();
            return !List.of("Pending", "InProgress", "Delayed").contains(status);
        });
        GetCommandInvocationResponse result = ssm.getCommandInvocation(request ->
                request.commandId(command).instanceId(instance));
        assertTrue(result.executionEndDateTime() != null);
        return result;
    }
}
