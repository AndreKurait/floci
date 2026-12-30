package io.floci.aws.services.kinesisanalytics;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Container;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.dsql.ExternalPostgresServer;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PackagedFloci;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.SeededRunEnd;
import io.floci.aws.testutil.FreePorts;
import io.floci.core.docker.ContainerExec;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kinesisanalyticsv2.KinesisAnalyticsV2Client;
import software.amazon.awssdk.services.kinesisanalyticsv2.model.ApplicationDetail;
import software.amazon.awssdk.services.kinesisanalyticsv2.model.ApplicationStatus;
import software.amazon.awssdk.services.kinesisanalyticsv2.model.CodeContentType;
import software.amazon.awssdk.services.kinesisanalyticsv2.model.RunConfiguration;
import software.amazon.awssdk.services.kinesisanalyticsv2.model.SnapshotDetails;
import software.amazon.awssdk.services.kinesisanalyticsv2.model.SnapshotStatus;
import software.amazon.awssdk.services.s3.S3Client;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A run in memory that starts from seed files leaves a Managed Service for Apache Flink application of theirs the
 * savepoint of its snapshot: the next Floci on the state directory lists the snapshot and has its files.
 */
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
// The cluster starts up to three times in a case. Each wait has a bound of its own and says what it waited for.
@Timeout(value = 10, unit = TimeUnit.MINUTES)
@ResourceLock(ParallelLocks.PORTS)
class KinesisAnalyticsSeededMemoryRunDockerNightlyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final Region REGION = Region.US_EAST_1;
    private static final String APPLICATION = "seeded-application";
    private static final String SNAPSHOT = "seeded-snapshot";
    private static final String BUCKET = "seeded-code";
    private static final String RUNTIME = "FLINK-1_20";
    /** A job of the Flink distribution that makes its own events, for ever, and keeps state. */
    private static final String JOB = "/opt/flink/examples/streaming/StateMachineExample.jar";
    private static final Duration START = Duration.ofMinutes(2);
    /**
     * S3 on the persistent run's directory. In memory it has the names of the objects but not their content, and an
     * application without its code goes back to READY instead of having its cluster brought back.
     */
    private static final String CODE_THERE = "-Dfloci.storage.services.s3.mode=persistent";
    /** A run that is not in memory keeps the volume of what it deletes, unless it is told to remove it. */
    private static final String VOLUMES_GO = "-Dfloci.storage.prune-volumes-on-delete=true";

    @TempDir
    Path directory;

    private PackagedFloci floci;
    private KinesisAnalyticsV2Client flink;
    private S3Client s3;

    @BeforeEach
    void prepare() throws IOException, InterruptedException {
        floci = new PackagedFloci(directory, "flink-seeds", FreePorts.anyInterfacePorts(1)[0]);
        flink = AwsTestClients.create(KinesisAnalyticsV2Client.builder(), ACCOUNT, REGION, floci.endpoint());
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT, REGION, floci.endpoint());
    }

    @AfterEach
    void cleanUp() throws IOException, InterruptedException {
        if (floci != null) {
            floci.close();
        }
        if (flink != null) {
            flink.close();
        }
        if (s3 != null) {
            s3.close();
        }
    }

    // Catches: a run in memory that removes the savepoints volume of an application it read from a seed file, or the
    // savepoint in it.
    @ParameterizedTest
    @EnumSource(SeededRunEnd.class)
    void aSeededSnapshotKeepsItsSavepoint(SeededRunEnd end) throws Throwable {
        byte[] job = exampleJob();
        floci.start("persistent", List.of());
        s3.createBucket(r -> r.bucket(BUCKET));
        flink.createApplication(r -> r.applicationName(APPLICATION).runtimeEnvironment(RUNTIME)
                .serviceExecutionRole("arn:aws:iam::" + ACCOUNT + ":role/x")
                .applicationConfiguration(c -> c
                        .applicationSnapshotConfiguration(snapshots -> snapshots.snapshotsEnabled(true))
                        .applicationCodeConfiguration(code -> code.codeContentType(CodeContentType.ZIPFILE)
                                .codeContent(content -> content.s3ContentLocation(location -> location
                                        .bucketARN("arn:aws:s3:::" + BUCKET).fileKey("job.jar"))))));
        run(job);
        createSnapshot(SNAPSHOT);
        String savepoint = savepoints();
        assertEquals(1, savepoint.lines().count(), savepoint);
        floci.stop();

        // A reset removes the objects of S3 on the disk too, and the last run needs the code, so this one has S3 in
        // memory.
        boolean brought = end != SeededRunEnd.RESET;
        floci.startSeededInMemory(brought ? List.of(CODE_THERE) : List.of());
        if (brought) {
            awaitSavepoint(savepoint);
        } else {
            floci.awaitOrLog("the application's restore to end", START, () -> status() == ApplicationStatus.READY);
        }
        assertEquals(List.of(SNAPSHOT), snapshots().stream().map(SnapshotDetails::snapshotName).toList());
        end.of(floci, () -> {
            assertEquals(savepoint, savepoints());
            flink.deleteApplicationSnapshot(r -> r.applicationName(APPLICATION).snapshotName(SNAPSHOT)
                    .snapshotCreationTimestamp(snapshots().getFirst().snapshotCreationTimestamp()));
            assertEquals(List.of(), snapshots());
            assertEquals(savepoint, savepoints());
            deleteApplication();
        });
        assertEquals(1, volumes(), "the savepoints volume is kept");

        floci.start("persistent", List.of(VOLUMES_GO));
        awaitSavepoint(savepoint);
        assertEquals(SnapshotStatus.READY, snapshots().getFirst().snapshotStatus());
        // Floci's own to remove again, so that nothing above passes for want of a removal that works: first the
        // snapshot's files, and not those of the one beside it, then the application's volume.
        createSnapshot("beside");
        List<String> beside = savepoints().lines().filter(line -> !line.equals(savepoint.strip())).toList();
        assertEquals(1, beside.size(), () -> "savepoints: " + beside);
        flink.deleteApplicationSnapshot(r -> r.applicationName(APPLICATION).snapshotName(SNAPSHOT)
                .snapshotCreationTimestamp(snapshot(SNAPSHOT).snapshotCreationTimestamp()));
        floci.awaitOrLog("the savepoint to go with its snapshot", Duration.ofSeconds(30),
                () -> !savepoints().contains(savepoint.strip()));
        assertEquals(beside, savepoints().lines().toList());
        deleteApplication();
        floci.awaitOrLog("the savepoints volume to go with the application", Duration.ofSeconds(30),
                () -> volumes() == 0);
    }

    /** Runs {@code job}, put where the application's code is, in the application. */
    private void run(byte[] job) {
        s3.putObject(r -> r.bucket(BUCKET).key("job.jar"), RequestBody.fromBytes(job));
        flink.startApplication(r -> r.applicationName(APPLICATION)
                .runConfiguration(RunConfiguration.builder().build()));
        awaitRunning();
    }

    /** Waits for the application to run, and for its JobManager to show {@code expected}. */
    private void awaitSavepoint(String expected) {
        awaitRunning();
        floci.awaitOrLog("the savepoint to be on the volume", START, () -> expected.equals(savepoints()));
    }

    private void awaitRunning() {
        floci.awaitOrLog("the application to run", START, () -> status() == ApplicationStatus.RUNNING);
    }

    private ApplicationStatus status() {
        return application().applicationStatus();
    }

    private ApplicationDetail application() {
        return flink.describeApplication(r -> r.applicationName(APPLICATION)).applicationDetail();
    }

    private void createSnapshot(String name) {
        flink.createApplicationSnapshot(r -> r.applicationName(APPLICATION).snapshotName(name));
        floci.awaitOrLog("the snapshot to be ready", Duration.ofMinutes(1),
                () -> snapshot(name).snapshotStatus() == SnapshotStatus.READY);
    }

    private SnapshotDetails snapshot(String name) {
        return snapshots().stream().filter(found -> found.snapshotName().equals(name)).findFirst().orElseThrow();
    }

    private List<SnapshotDetails> snapshots() {
        return flink.listApplicationSnapshots(r -> r.applicationName(APPLICATION)).snapshotSummaries();
    }

    private void deleteApplication() {
        flink.stopApplication(r -> r.applicationName(APPLICATION));
        floci.awaitOrLog("the application to stop", Duration.ofMinutes(1), () -> status() == ApplicationStatus.READY);
        flink.deleteApplication(r -> r.applicationName(APPLICATION)
                .createTimestamp(application().createTimestamp()));
    }

    /** The savepoints that are whole, as the application's JobManager sees them. */
    private String savepoints() {
        List<Container> jobManagers = floci.docker().listContainersCmd()
                .withNameFilter(List.of(floci.namespace()))
                .withLabelFilter(ContainerStorageHelper.resourceIdentityLabels("kinesisanalytics", APPLICATION,
                        ACCOUNT, REGION.id()))
                .exec().stream().filter(found -> !found.getNames()[0].endsWith("-tm")).toList();
        assertEquals(1, jobManagers.size(), () -> "JobManagers: " + jobManagers);
        return ContainerExec.runMerged(floci.docker(), jobManagers.getFirst().getId(),
                new String[]{"find", "/opt/flink/savepoints", "-name", "_metadata"}, 15).stdout();
    }

    private long volumes() {
        return floci.docker().listVolumesCmd().exec().getVolumes().stream()
                .filter(volume -> volume.getName().contains(floci.namespace())).count();
    }

    /** {@link #JOB} from the image the application runs on. */
    private byte[] exampleJob() throws IOException, InterruptedException {
        DockerClient docker = floci.docker();
        String image = KinesisAnalyticsRuntimes.imageFor(RUNTIME);
        ExternalPostgresServer.ensureImageCached(docker, image);
        String container = docker.createContainerCmd(image).withName(floci.namespace() + "-example").exec().getId();
        try (TarArchiveInputStream files = new TarArchiveInputStream(
                docker.copyArchiveFromContainerCmd(container, JOB).exec())) {
            assertTrue(files.getNextEntry().isFile());
            return files.readAllBytes();
        } finally {
            docker.removeContainerCmd(container).withForce(true).withRemoveVolumes(true).exec();
        }
    }
}
