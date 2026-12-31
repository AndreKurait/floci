package io.floci.aws.testing;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.PullImageResultCallback;
import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.services.ec2.AmiImageResolver;
import io.floci.aws.services.ec2.Ec2ImageCatalog;
import org.awaitility.core.ConditionTimeoutException;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceStateName;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The instances that checks of a Floci in its own container start, and why one of them does not run. */
public final class AlpineInstances {

    public static final String AMI = "ami-alpine";
    private static final int LOG_LINES = 200;

    private AlpineInstances() {
    }

    /** Pulls the image of {@link #AMI} where Docker does not have it yet, which Floci would do in a launch. */
    public static void pullImage(DockerClient docker) throws InterruptedException {
        String image = new AmiImageResolver(new Ec2ImageCatalog()).resolve(AMI);
        try {
            docker.inspectImageCmd(image).exec();
            return;
        } catch (NotFoundException missing) {
            // Not pulled yet.
        }
        assertTrue(docker.pullImageCmd(image).exec(new PullImageResultCallback())
                .awaitCompletion(2, TimeUnit.MINUTES), image);
    }

    /**
     * The instance once it runs. One that gets into any other state fails at once. Its state reason says no more than
     * that the launch failed, so the newest lines of Floci's log go with it.
     */
    public static Instance awaitRunning(Ec2Client ec2, String id, Supplier<String> flociLog) {
        AtomicReference<Instance> last = new AtomicReference<>();
        try {
            await("the instance to leave pending").atMost(Duration.ofMinutes(4)).pollInterval(Duration.ofSeconds(1))
                    .until(() -> {
                        last.set(ec2.describeInstances(r -> r.instanceIds(id)).reservations().getFirst().instances()
                                .getFirst());
                        return last.get().state().name() != InstanceStateName.PENDING;
                    });
        } catch (ConditionTimeoutException late) {
            throw new AssertionError(late.getMessage() + newest(flociLog.get()), late);
        }
        if (last.get().state().name() != InstanceStateName.RUNNING) {
            throw new AssertionError("the instance is " + last.get().state().nameAsString() + ": "
                    + last.get().stateReason() + newest(flociLog.get()));
        }
        return last.get();
    }

    /** The end of Floci's log, to go behind a failure's message. */
    public static String newest(String flociLog) {
        List<String> lines = flociLog.lines().toList();
        return "\nFloci's newest log lines:\n"
                + String.join("\n", lines.subList(Math.max(0, lines.size() - LOG_LINES), lines.size()));
    }
}
