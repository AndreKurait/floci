package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog.CatalogInstanceType;
import io.floci.aws.testing.DockerAvailability;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What an instance reads in the kernel's files on the whole machine, once files of its own lie over them. */
@QuarkusTest
class Ec2OwnUsageDockerIntegrationTest {

    private static final String BUSY = "while :; do :; done";
    private static final String IDLE = "exec sleep 600";

    @Inject
    Ec2OwnUsage usage;
    @Inject
    ContainerLifecycleManager lifecycle;
    @Inject
    ContainerBuilder builder;
    @Inject
    DockerClient docker;
    @Inject
    EmulatorConfig config;

    private final List<Guest> guests = new ArrayList<>();

    private record Guest(String instance, String container, ContainerSpec spec) {}

    @BeforeEach
    void needsDockerOnCgroupV2() throws InterruptedException {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(), "Docker must be available");
        Assumptions.assumeTrue(Files.exists(Path.of("/sys/fs/cgroup/cgroup.controllers")), "needs cgroup v2");
    }

    @AfterEach
    void removeTheGuests() {
        guests.forEach(guest -> {
            lifecycle.removeIfExistsStrict(guest.container());
            usage.forget(guest.instance());
        });
        usage.stopManagedContainers();
    }

    @Test
    void eachInstanceSeesItsOwnUseOfItsOwnSize() throws InterruptedException {
        String busy = start(create("i-" + UUID.randomUUID(), BUSY));
        String idle = start(create("i-" + UUID.randomUUID(), IDLE));
        Thread.sleep(1_000);
        long[] busyBefore = cpuTicks(busy);
        long[] idleBefore = cpuTicks(idle);
        Thread.sleep(6_000);

        // One of its two CPUs, whatever the other guest does.
        assertEquals(50, percentUsed(busyBefore, cpuTicks(busy)), 20);
        assertEquals(0, percentUsed(idleBefore, cpuTicks(idle)), 10);
        for (String guest : List.of(busy, idle)) {
            assertEquals(List.of("cpu", "cpu0", "cpu1"), read(guest, "/proc/stat").lines()
                    .map(line -> line.split(" ")[0]).filter(name -> name.startsWith("cpu")).toList());
            assertTrue(read(guest, "/proc/meminfo").startsWith("MemTotal:         262144 kB\nMemFree: "));
            // The root volume alone, which counts nothing, and not one of the Docker host's other disks.
            String disks = read(guest, "/proc/diskstats");
            assertTrue(disks.matches(" *[0-9]+ +[0-9]+ [^ ]+( 0){17}\n"), disks);
            String root = disks.trim().split(" +")[2];
            assertEquals(root + "\n" + "0 ".repeat(16) + "0\n",
                    output(guest, "ls /sys/block && cat /sys/block/" + root + "/stat"));
        }
        double busyLoad = Double.parseDouble(read(busy, "/proc/loadavg").split(" ")[0]);
        assertTrue(busyLoad > 0 && busyLoad <= 2, "load " + busyLoad);
        assertEquals("0.00", read(idle, "/proc/loadavg").split(" ")[0]);

        // The same files serve a container that starts again, and a helper that had to be replaced.
        docker.restartContainerCmd(idle).withTimeout(0).exec();
        String helper = docker.listContainersCmd().withLabelFilter(Map.of("io.floci.service", "ec2-usage")).exec()
                .getFirst().getId();
        docker.killContainerCmd(helper).exec();
        usage.resume();
        Thread.sleep(1_000);
        idleBefore = cpuTicks(idle);
        Thread.sleep(3_000);
        assertEquals(0, percentUsed(idleBefore, cpuTicks(idle)), 10);
    }

    /** As when Docker sets an instance's limits after the first look at it: without them it has all CPUs of the machine. */
    @Test
    void whatGetsShorterLeavesNoEmptyLine() throws InterruptedException {
        String guest = start(create("i-" + UUID.randomUUID(), IDLE, false, 0));
        Thread.sleep(1_000);
        long before = read(guest, "/proc/stat").lines().filter(line -> line.startsWith("cpu")).count();
        Assumptions.assumeTrue(before > 3, "needs a machine with more than two CPUs");
        docker.updateContainerCmd(guest).withCpuPeriod(100_000L).withCpuQuota(200_000L).exec();
        Thread.sleep(1_500);

        assertEquals(3, read(guest, "/proc/stat").lines().filter(line -> line.startsWith("cpu")).count());
        for (String file : List.of("/proc/stat", "/proc/loadavg", "/proc/meminfo", "/proc/swaps")) {
            String text = read(guest, file);
            assertTrue(text.endsWith("\n") && text.lines().noneMatch(String::isBlank), file + ": " + text);
        }
    }

    /** Whatever swap space the Docker host has. */
    @Test
    void onlyAnInstanceWithASwapVolumeHasASwapSpace() throws InterruptedException {
        String header = "Filename\t\t\t\tType\t\tSize\t\tUsed\t\tPriority\n";
        String space = "/dev/sdc" + " ".repeat(32) + "partition\t2097148\t\t0\t\t-2\n";
        String without = start(create("i-" + UUID.randomUUID(), IDLE));
        String with = start(create("i-" + UUID.randomUUID(), IDLE, true, 2));
        // From the first moment on, and as the helper writes them.
        for (int look = 0; look < 2; look++) {
            assertEquals(header, read(without, "/proc/swaps"));
            assertEquals(header + space, read(with, "/proc/swaps"));
            Thread.sleep(2_000);
        }
        assertEquals(List.of("SwapTotal: 0 kB", "SwapFree: 0 kB"), swapInMeminfo(without));
        assertEquals(List.of("SwapTotal: 2097148 kB", "SwapFree: 2097148 kB"), swapInMeminfo(with));
    }

    /** As when a root volume is replaced after the swap volume was detached. */
    @Test
    void anotherContainerWithoutTheSwapVolumeHasNoSwapSpace() throws InterruptedException {
        String instance = "i-" + UUID.randomUUID();
        String with = start(create(instance, IDLE, true, 2));
        Thread.sleep(2_000);
        assertEquals(2, read(with, "/proc/swaps").lines().count());

        Guest replacement = create(instance, IDLE);
        docker.stopContainerCmd(with).withTimeout(0).exec();
        String without = start(replacement);
        Thread.sleep(2_000);
        assertEquals(1, read(without, "/proc/swaps").lines().count());
        assertEquals(List.of("SwapTotal: 0 kB", "SwapFree: 0 kB"), swapInMeminfo(without));
    }

    private List<String> swapInMeminfo(String guest) {
        return read(guest, "/proc/meminfo").lines()
                .filter(line -> line.startsWith("SwapTotal") || line.startsWith("SwapFree"))
                .map(line -> line.replaceAll(" +", " ").trim()).toList();
    }

    /** As when a root volume is replaced: the new container is made while the old one still runs, with new files. */
    @Test
    void anotherContainerOfTheSameInstanceIsFollowedInstead() throws InterruptedException {
        String instance = "i-" + UUID.randomUUID();
        String old = start(create(instance, IDLE));
        Guest replacement = create(instance, BUSY);
        Thread.sleep(1_000);
        docker.stopContainerCmd(old).withTimeout(0).exec();
        String busy = start(replacement);
        Thread.sleep(1_000);
        long[] before = cpuTicks(busy);
        Thread.sleep(3_000);
        assertEquals(50, percentUsed(before, cpuTicks(busy)), 20);
    }

    /** As a guest under {@code systemd-v1}: its processes count from its own start, so its boot time does, too. */
    @Test
    void anInstanceWithAClockOfItsOwnHasBootedWhenItStarted() throws InterruptedException {
        Guest guest = create("i-" + UUID.randomUUID(), IDLE);
        usage.follow(guest.instance(), guest.container(), true);
        long started = Instant.now().getEpochSecond();
        lifecycle.startCreated(guest.container(), guest.spec());
        Thread.sleep(2_000);

        long boot = read(guest.container(), "/proc/stat").lines().filter(line -> line.startsWith("btime "))
                .mapToLong(line -> Long.parseLong(line.substring("btime ".length()))).findFirst().orElseThrow();
        assertEquals(started, boot, 3);
        assertTrue(cpuTicks(guest.container())[3] < 2 * 100 * 60, "idle since its own start, not since the host's");
    }

    private Guest create(String instance, String command) {
        return create(instance, command, true, 0);
    }

    /** As {@link Ec2ContainerManager} makes one, or one whose limits are still to come. */
    private Guest create(String instance, String command, boolean limited, int swapGib) {
        CatalogInstanceType type = new CatalogInstanceType();
        type.vcpu = 2;
        type.memoryMib = 256;
        ContainerBuilder.Builder container = builder.newContainer(config.services().ec2().metadataHelperImage())
                .withName("floci-own-usage-" + UUID.randomUUID()).withDockerNetwork(Optional.empty())
                .withNetworkMode("none").withEntrypoint(List.of("/bin/sh", "-c")).withCmd(List.of(command));
        if (limited) {
            container.withCpuUnits(type.vcpu * 1024).withMemoryMb(type.memoryMib);
        }
        if (swapGib > 0) {
            container.withMemorySwapBytes((type.memoryMib + swapGib * 1024L) * 1024 * 1024);
        }
        Map<String, String> files = usage.files(instance, type, "/dev/sdc", swapGib, List.of());
        assertEquals(6, files.size());
        files.forEach(container::withReadOnlyBind);
        ContainerSpec spec = container.build();
        guests.add(new Guest(instance, lifecycle.create(spec), spec));
        return guests.getLast();
    }

    private String start(Guest guest) {
        usage.follow(guest.instance(), guest.container(), false);
        lifecycle.startCreated(guest.container(), guest.spec());
        return guest.container();
    }

    private String read(String guest, String file) {
        return output(guest, "cat " + file);
    }

    private String output(String guest, String command) {
        ContainerExec.Result result = ContainerExec.run(docker, guest, new String[] {"sh", "-c", command}, 10);
        assertEquals(0, result.exitCode(), result.summary());
        return result.stdout();
    }

    /** The numbers of the first line: user, nice, system and idle come first. */
    private long[] cpuTicks(String guest) {
        return Arrays.stream(read(guest, "/proc/stat").lines().findFirst().orElseThrow().split(" +")).skip(1)
                .mapToLong(Long::parseLong).toArray();
    }

    private static double percentUsed(long[] before, long[] after) {
        long idle = after[3] - before[3];
        return 100.0 * (1 - (double) idle / (Arrays.stream(after).sum() - Arrays.stream(before).sum()));
    }
}
