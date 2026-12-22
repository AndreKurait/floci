package io.floci.aws.testing;

import com.github.dockerjava.api.DockerClient;
import org.junit.jupiter.api.Assumptions;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Probe that lets Docker-backed integration tests skip themselves when no daemon answers. */
public final class DockerAvailability {

    /**
     * Asks the daemon for its version only, not for {@code docker info}, which also counts every container, image
     * and volume and so is slow on a busy CI runner.
     */
    private static final List<String> PROBE = List.of("docker", "version", "--format", "{{.Server.Version}}");

    /**
     * How long a daemon that is there may take to answer. A missing CLI or a daemon that is not running answers at
     * once, so this only bounds a slow or wedged one: a 10 second limit skipped a whole class on a slow runner.
     */
    static final Duration PROBE_TIMEOUT = Duration.ofSeconds(30);

    /** Set once a probe succeeds, so later classes in the same JVM neither probe again nor risk a slow probe. */
    private static volatile boolean answered;

    private DockerAvailability() {
    }

    /** True when the Docker daemon answers the CLI within {@link #PROBE_TIMEOUT}, or has done so before. */
    public static boolean isAvailable() throws InterruptedException {
        if (!answered && probe(PROBE, PROBE_TIMEOUT)) {
            answered = true;
        }
        return answered;
    }

    /** True when {@code command} exits 0 within {@code limit}; false when it cannot start, fails or runs too long. */
    static boolean probe(List<String> command, Duration limit) throws InterruptedException {
        Process process;
        try {
            process = new ProcessBuilder(command)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
        } catch (IOException expected) {
            // The Docker CLI is optional on development machines.
            return false;
        }
        if (!process.waitFor(limit.toMillis(), TimeUnit.MILLISECONDS)) {
            process.destroyForcibly();
            return false;
        }
        return process.exitValue() == 0;
    }

    /** True when the daemon Floci itself talks to, through {@code dockerClient}, answers a ping. */
    public static boolean answers(DockerClient dockerClient) {
        try {
            dockerClient.pingCmd().exec();
            return true;
        } catch (Exception expected) {
            // An unreachable daemon only means the caller skips its test rather than failing it.
            return false;
        }
    }

    /**
     * Skips the calling test unless the daemon {@code dockerClient} talks to answers and runs Linux containers, as the
     * tests that set up network namespaces, nftables or tunnels in them need.
     */
    public static void assumeLinuxDocker(DockerClient dockerClient) {
        String osType = osType(dockerClient);
        Assumptions.assumeTrue("linux".equalsIgnoreCase(osType), "Docker runs " + osType + " containers, not Linux ones");
    }

    private static String osType(DockerClient dockerClient) {
        try {
            return dockerClient.infoCmd().exec().getOsType();
        } catch (RuntimeException unavailable) {
            return Assumptions.abort("Docker daemon is unavailable: " + unavailable.getMessage());
        }
    }
}
