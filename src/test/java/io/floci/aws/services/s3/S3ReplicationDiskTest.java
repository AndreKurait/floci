package io.floci.aws.services.s3;

import io.floci.aws.services.s3.model.S3Object;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** Replication with object bodies on disk, where a replica's body is a file of its own that is moved into place. */
class S3ReplicationDiskTest {

    private static final String KEY = "docs/a.txt";

    @TempDir
    Path tempDir;

    private S3Service s3;
    private S3Replication replication;
    private S3OwnedBucket source;
    private S3OwnedBucket target;

    @BeforeEach
    void setUp() {
        s3 = new S3Service(new InMemoryStorage<>(), new InMemoryStorage<>(), tempDir.resolve("s3"), false);
        for (String bucket : List.of("source", "target")) {
            s3.createBucket(bucket, "us-east-1");
            s3.putBucketVersioning(bucket, "Enabled");
        }
        s3.putBucketReplication("source", """
                <ReplicationConfiguration><Role>arn:aws:iam::000000000000:role/replication</Role><Rule><ID>all</ID>
                <Status>Enabled</Status><Prefix></Prefix><Destination><Bucket>arn:aws:s3:::target</Bucket></Destination>
                </Rule></ReplicationConfiguration>""");
        source = owned("source");
        target = owned("target");
        replication = replication();
    }

    @AfterEach
    void stop() {
        replication.onShutdown();
    }

    @Test
    void versionsKeepTheirOrderWhateverOrderTheyArriveIn() throws IOException {
        S3Object first = put("first");
        S3Object second = put("second");

        replicate(second);
        replicate(first);
        replicate(second);

        assertEquals("second", text("target", null));
        assertEquals("first", text("target", first.getVersionId()));
        assertEquals("second", text("target", second.getVersionId()));
        assertEquals(List.of(second.getVersionId(), first.getVersionId()),
                s3.listObjectVersions("target", "", 1000, null).versions().stream().map(S3Object::getVersionId).toList());

        s3.deleteObject("target", KEY, second.getVersionId());
        assertEquals("first", text("target", null));
        assertNoTemporaryFiles();
    }

    @Test
    void aReencryptedBodyIsStoredInPlaceOfTheSources() throws IOException {
        S3Object version = put("body");
        S3Object replica = new S3Object(version);
        replica.setBucketName("target");
        replica.setSize(6);

        s3.storeReplica(source, version, target, replica, body -> new SequenceInputStream(
                new ByteArrayInputStream("> ".getBytes(StandardCharsets.UTF_8)), body));

        assertEquals("> body", text("target", null));
        assertEquals("body", text("source", null));
        assertNoTemporaryFiles();
    }

    @Test
    void whatIsPendingAtAStopIsReplicatedByTheNextStart() throws IOException {
        S3Object version = put("body");
        replication.onShutdown();
        replication.replicate(source, version);
        assertEquals("PENDING", status(version));

        replication = replication();
        replication.onStartup();

        await(() -> "COMPLETED".equals(status(version)));
        assertEquals("body", text("target", version.getVersionId()));
    }

    private S3Replication replication() {
        return new S3Replication(s3, new S3ReplicationRole(s3, null, null), null);
    }

    private S3OwnedBucket owned(String bucket) {
        return s3.replicationDestination(new S3OwnedBucket("000000000000", "us-east-1", null),
                new S3ReplicationConfiguration.Destination("arn:aws:s3:::" + bucket, null, null, false, null, false))
                .orElseThrow();
    }

    private S3Object put(String body) {
        S3Object version = s3.putObject("source", KEY, body.getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());
        assertEquals("PENDING", version.getReplicationStatus());
        return version;
    }

    private void replicate(S3Object version) {
        s3.setReplicationStatus(source, KEY, version.getVersionId(), S3Replication.PENDING);
        replication.replicate(source, version);
        await(() -> "COMPLETED".equals(status(version)));
    }

    private String status(S3Object version) {
        return s3.storedVersion(source, KEY, version.getVersionId()).orElseThrow().getReplicationStatus();
    }

    private static void await(BooleanSupplier done) {
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            while (!done.getAsBoolean()) {
                Thread.sleep(10);
            }
        });
    }

    private String text(String bucket, String versionId) throws IOException {
        try (InputStream body = s3.openObjectStream(bucket, KEY, versionId)) {
            return new String(body.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private void assertNoTemporaryFiles() throws IOException {
        try (Stream<Path> files = Files.walk(tempDir)) {
            assertFalse(files.filter(Files::isRegularFile)
                    .anyMatch(file -> !file.getFileName().toString().endsWith(".s3data")), "temporary files are left");
        }
    }
}
