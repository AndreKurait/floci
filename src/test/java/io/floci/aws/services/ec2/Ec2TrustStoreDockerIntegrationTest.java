package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.core.command.WaitContainerResultCallback;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.services.ec2.Ec2ContainerManager.TrustStore;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.TestImages;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the processes of a guest find in its system trust store, from the first one on. */
@QuarkusTest
class Ec2TrustStoreDockerIntegrationTest {

    @Inject
    Ec2ContainerManager manager;
    @Inject
    Ec2MetadataServer metadata;
    @Inject
    ContainerLifecycleManager lifecycle;
    @Inject
    ContainerBuilder builder;
    @Inject
    DockerClient docker;

    private final List<String> containers = new ArrayList<>();

    @BeforeEach
    void needsDocker() throws InterruptedException {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(), "Docker must be available");
    }

    @AfterEach
    void removeTheGuests() {
        containers.forEach(lifecycle::removeIfExistsStrict);
    }

    @ParameterizedTest
    @CsvSource({TestImages.AMAZON_LINUX_2 + ",RED_HAT,/etc/pki/tls/certs/ca-bundle.crt",
            TestImages.PYTHON_ALPINE + ",DEBIAN,/etc/ssl/certs/ca-certificates.crt"})
    void aGuestsFirstProcessTrustsFlociAndEveryCaOfItsImage(String image, TrustStore store, String bundle)
            throws InterruptedException {
        String count = "grep -c BEGIN " + bundle;
        int own = Integer.parseInt(run(create(image, count)).trim());
        String line = metadata.instanceConnect().orElseThrow().trustAnchorPem().lines().skip(1).findFirst().orElseThrow();
        String find = "grep -c -F '" + line + "' " + bundle;

        ContainerSpec first = create(image, count + "; " + find);
        assertEquals(Optional.of(store), manager.installTrustAnchors(containers.getLast(), "i-first"));
        assertEquals(own + 1 + "\n1\n", run(first));

        ContainerSpec running = create(image, "exec sleep 600");
        manager.installTrustAnchors(containers.getLast(), "i-running");
        lifecycle.startCreated(containers.getLast(), running);
        manager.refreshTrustStore(containers.getLast(), "i-running", store);
        ContainerExec.Result found = ContainerExec.run(docker, containers.getLast(), new String[]{"sh", "-c", find}, 30);
        assertEquals("1\n", found.stdout(), "the store's own command keeps it, once");
    }

    @Test
    void anImageWithoutATrustStoreIsLeftAlone() throws InterruptedException {
        ContainerSpec guest = create(TestImages.BUSYBOX, "ls /etc/pki /usr/local/share 2>/dev/null; echo started");
        assertEquals(Optional.empty(), manager.installTrustAnchors(containers.getLast(), "i-none"));
        assertEquals("started\n", run(guest));
    }

    private ContainerSpec create(String image, String command) {
        ContainerSpec spec = builder.newContainer(image).withEntrypoint(List.of("sh", "-c", command)).build();
        containers.add(lifecycle.create(spec));
        return spec;
    }

    /** Starts the newest container and returns what it printed until its end. */
    private String run(ContainerSpec spec) throws InterruptedException {
        String container = containers.getLast();
        lifecycle.startCreated(container, spec);
        docker.waitContainerCmd(container).exec(new WaitContainerResultCallback()).awaitStatusCode(60, TimeUnit.SECONDS);
        StringBuilder printed = new StringBuilder();
        assertTrue(docker.logContainerCmd(container).withStdOut(true).withStdErr(true)
                .exec(new ResultCallback.Adapter<Frame>() {
                    @Override
                    public void onNext(Frame frame) {
                        printed.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
                    }
                }).awaitCompletion(20, TimeUnit.SECONDS));
        return printed.toString();
    }
}
