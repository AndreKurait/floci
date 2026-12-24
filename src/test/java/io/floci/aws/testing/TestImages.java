package io.floci.aws.testing;

/**
 * Images the Docker-backed tests start, one constant per image so a tag lives in one place.
 * {@code .github/ci/prefetch-images.sh} reads the values from this file, the way it reads the
 * sidecar pins from {@code application.yml}, so the prefetch cannot drift from the tests.
 * <p>
 * Every image that Docker Hub also carries is named the Docker Hub way. ECR Public meters
 * anonymous pulls by runner IP and by bytes, and GitHub-hosted runners share those IPs, so a job
 * can arrive with the quota already spent or spend it itself: on CI the mirror at
 * {@code public.ecr.aws/docker/library} failed on the first pull of a job, and the Firelens
 * router failed right after the same job had pulled two Lambda runtimes from ECR Public, both
 * with {@code toomanyrequests: Data limit exceeded}. GitHub-hosted runners pull Docker Hub
 * without a limit. The Lambda runtimes stay on ECR Public: their Docker Hub copies lag by more
 * than a year and some tags are missing there.
 */
public final class TestImages {

    public static final String BUSYBOX = "busybox:stable";

    public static final String UBUNTU_NOBLE =
            "ubuntu:24.04@sha256:fe81560990fae86dc4743202b2cb4d3df98d0bcf949173cecef15ce1127ef852";

    /**
     * For the one test that pulls the other architecture. A foreign-platform pull replaces what
     * the local tag points at on a daemon without the containerd image store, so it must not share
     * a tag with the tests that run or build from {@link #BUSYBOX} on the host architecture.
     */
    public static final String BUSYBOX_FOREIGN_PLATFORM = "busybox:1.36";

    public static final String PYTHON_ALPINE = "python:3.12-alpine";

    /** Corretto 8, the JVM of Lambda's oldest Java runtime, as a JDK so a test compiles its probe in the container. */
    public static final String CORRETTO_8 = "amazoncorretto:8-alpine-jdk";

    public static final String PGBOUNCER = "edoburu/pgbouncer:v1.24.0-p1";

    /** The same image AWS publishes at {@code public.ecr.aws/aws-observability/aws-for-fluent-bit:3}. */
    public static final String FLUENT_BIT = "amazon/aws-for-fluent-bit:3";

    /**
     * The image {@code floci.services.ecr.registry-image} ships with, tag and digest, so a test that
     * starts the backing registry itself runs what Floci starts and the prefetch pulls one image for both.
     * {@code ImageDefaultsPinnedTest} keeps the two equal. The declaration stays on one line:
     * {@code prefetch-images.sh} reads it with grep.
     */
    public static final String REGISTRY = "registry:2@sha256:a3d8aaa63ed8681a604f1dea0aa03f100d5895b6a58ace528858a7b332415373";

    /** What EC2 guests of the volume tests run: it has the mount and file system tools they check with. */
    public static final String DEBIAN = "debian:bookworm-slim@sha256:99c0b25c46d0214d5a2091092e7908907dcaecd6a962cde0ac700acee222b6f3";

    /** A guest whose file system tools, e2fsprogs 1.42.9, are ten years older than those of Floci's volume helper. */
    public static final String AMAZON_LINUX_2 = "amazonlinux:2";

    private TestImages() {
    }
}
