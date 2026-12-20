package io.floci.aws.services.lambda.launcher;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Capability;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.ScopedServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A function's container runs without raw sockets, as on AWS Lambda: Docker is asked to drop the capability, and the
 * runtime's process holds it in neither its bounding nor its effective set.
 */
@QuarkusTest
@TestProfile(ScopedServiceSettingsProfile.class)
class LambdaRawSocketDockerIntegrationTest {

    /** CAP_NET_RAW's bit in a process's capability sets. */
    private static final int CAP_NET_RAW = 13;

    @Inject
    DockerClient docker;
    @Inject
    ContainerLauncher launcher;
    @TempDir
    Path code;

    @BeforeEach
    void requireDocker() throws InterruptedException {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(),
                "Docker daemon must be available for the Lambda raw socket test");
    }

    @Test
    void aFunctionsContainerHasNoRawSockets() throws Exception {
        Files.writeString(code.resolve("index.js"), "exports.handler = async () => 'ok';");
        LambdaFunction function = new LambdaFunction();
        function.setFunctionName("raw-socket-" + UUID.randomUUID());
        function.setFunctionArn("arn:aws:lambda:us-east-1:000000000000:function:" + function.getFunctionName());
        function.setAccountId("000000000000");
        function.setRuntime("nodejs20.x");
        function.setHandler("index.handler");
        function.setCodeLocalPath(code.toString());

        ContainerHandle runtime = launcher.launch(function);
        try {
            Capability[] dropped = docker.inspectContainerCmd(runtime.getContainerId()).exec()
                    .getHostConfig().getCapDrop();
            assertTrue(dropped != null && Arrays.asList(dropped).contains(Capability.NET_RAW),
                    "Docker was not asked to drop NET_RAW: " + Arrays.toString(dropped));

            ContainerExec.Result status = ContainerExec.run(docker, runtime.getContainerId(),
                    new String[] {"cat", "/proc/1/status"}, 20);
            assertEquals(0, status.exitCode(), status.summary());
            for (String set : new String[] {"CapBnd:", "CapEff:"}) {
                String line = status.stdout().lines().filter(entry -> entry.startsWith(set)).findFirst()
                        .orElseThrow(() -> new AssertionError("no " + set + " in " + status.stdout()));
                long capabilities = Long.parseUnsignedLong(line.substring(set.length()).strip(), 16);
                assertEquals(0, capabilities & (1L << CAP_NET_RAW), set + " still holds NET_RAW: " + line);
            }
        } finally {
            launcher.stop(runtime);
        }
    }
}
