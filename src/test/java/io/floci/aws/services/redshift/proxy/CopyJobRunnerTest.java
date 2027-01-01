package io.floci.aws.services.redshift.proxy;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Timeout(10)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
@ResourceLock(value = ParallelLocks.REDSHIFT_COPY_LIMITS, mode = ResourceAccessMode.READ)
class CopyJobRunnerTest {
    private static final String ACCOUNT = "000000000000";
    private static final String ROLE = "arn:aws:iam::000000000000:role/Load";
    private static final RedshiftRoleCaller OWNER =
            new RedshiftRoleCaller(ACCOUNT, List.of(ROLE), null, "job_owner");
    private static final RedshiftRoleCaller SUPERUSER =
            new RedshiftRoleCaller(ACCOUNT, List.of(ROLE), null, "admin");
    private static final String COPY = "COPY t FROM 's3://bucket/prefix/' IAM_ROLE '" + ROLE + "' CSV";

    @Test
    void missingOrHiddenJobFailsBeforeReadingS3() throws Exception {
        S3Service s3 = mock(S3Service.class);
        withBackend(new ByteArrayOutputStream(), new ArrayList<>(), sql -> List.of(), backend -> {
            backend.begin(false);
            S3CopySimulator.S3TransferException error = assertThrows(S3CopySimulator.S3TransferException.class,
                    () -> CopyJobRunner.load(backend, "missing", s3, null, new RedshiftRoleCaller(ACCOUNT, List.of())));
            assertEquals("42704", error.sqlState());
        });
        verifyNoInteractions(s3);
    }

    @Test
    void tellsTheOwnerHowToFixAnExistingJsonJobWithNullAs() throws Exception {
        S3Service s3 = mock(S3Service.class);
        String savedCopy = COPY.replace(" CSV", " JSON 'auto' NULL AS 'N/A'");
        withBackend(new ByteArrayOutputStream(), new ArrayList<>(),
                sql -> List.of(List.of("1", savedCopy, "bucket", "prefix/", "0", "job_owner")), backend -> {
                    S3CopySimulator.S3TransferException error = assertThrows(S3CopySimulator.S3TransferException.class,
                            () -> runJob(backend, s3, jobIam()));
                    assertEquals("0A000", error.sqlState());
                    assertTrue(error.getMessage().contains("Recreate the job without NULL AS"));
                });
        verifyNoInteractions(s3);
    }

    @Test
    void aJobOfAnotherUserRunsInASessionOfItsOwnerOnceThisOneHoldsItNoMore() throws Exception {
        S3Service s3 = mock(S3Service.class);
        IamService iam = mock(IamService.class);
        List<String> statements = new ArrayList<>();
        withBackend(new ByteArrayOutputStream(), statements, sql -> jobRows(sql, List.of()), backend -> {
            backend.jobOwners((owner, job) -> {
                assertEquals("job_owner", owner);
                assertEquals("job", job);
                assertEquals("ROLLBACK TO SAVEPOINT floci_job_row", statements.getLast());
                return 7;
            });
            assertEquals(7, runJob(backend, s3, iam, SUPERUSER));
        });
        verifyNoInteractions(s3, iam);
    }

    @Test
    void aJobOfAnotherUserRunsInNoTransactionThatTheCallerBegan() throws Exception {
        withBackend(new ByteArrayOutputStream(), new ArrayList<>(), sql -> jobRows(sql, List.of()), backend -> {
            backend.jobOwners((owner, job) -> fail("ran"));
            backend.execute("BEGIN");
            assertRefused("25001", () -> CopyJobRunner.load(backend, "job", null, null, SUPERUSER));
        });
        withBackend(new ByteArrayOutputStream(), new ArrayList<>(), sql -> sql.contains("txid_current_if_assigned")
                ? List.of(List.of("f")) : jobRows(sql, List.of()), backend -> {
            backend.jobOwners((owner, job) -> fail("ran"));
            assertRefused("25001", () -> runJob(backend, null, null, SUPERUSER));
        });
    }

    @Test
    void aJobOfAnotherUserFailsAsItsOwnersSessionDoes() throws Exception {
        withBackend(new ByteArrayOutputStream(), new ArrayList<>(), sql -> jobRows(sql, List.of()), backend -> {
            assertRefused("42501", () -> runJob(backend, null, null, SUPERUSER));
            backend.jobOwners((owner, job) -> {
                throw new SQLException("role \"job_owner\" is not permitted to log in", "28000");
            });
            assertRefused("28000", () -> runJob(backend, null, null, SUPERUSER));
        });
    }

    private static void assertRefused(String sqlState, Executable run) {
        assertEquals(sqlState, assertThrows(S3CopySimulator.S3TransferException.class, run).sqlState());
    }

    @Test
    void skipsOldAndCheckpointedFilesAndLoadsOnlyTheUnseenObjectAcrossPagesInTheSessionOfItsOwner() throws Exception {
        S3Service s3 = mock(S3Service.class);
        IamService iam = jobIam();
        S3Object old = object("prefix/old", 10);
        S3Object seen = object("prefix/seen", 30);
        S3Object fresh = object("prefix/a'b", 40);
        when(s3.listObjectsWithPrefixes("bucket", "prefix/", null, 1000, null, null))
                .thenReturn(new S3Service.ListObjectsResult(List.of(old, seen), List.of(), true, "page2"));
        when(s3.listObjectsWithPrefixes("bucket", "prefix/", null, 1000, "page2", null))
                .thenReturn(new S3Service.ListObjectsResult(List.of(fresh), List.of(), false, null));
        when(s3.objectExists("bucket", "prefix/a'b")).thenReturn(true);
        when(s3.getObject("bucket", "prefix/a'b")).thenReturn(fresh);
        ByteArrayOutputStream copied = new ByteArrayOutputStream();
        List<String> statements = new ArrayList<>();
        withBackend(copied, statements, sql -> jobRows(sql, List.of(List.of("prefix/seen"))),
                backend -> assertEquals(1, runJob(backend, s3, iam)));
        assertEquals("1\n", copied.toString(StandardCharsets.UTF_8));
        assertEquals(1, statements.stream().filter(sql -> sql.contains("reserve_copy_job_file")).count());
        assertEquals(List.of(), statements.stream().filter(sql -> sql.contains(" ROLE ")).toList());
    }

    @Test
    void loadsMoreThanOneHundredFilesInOneRun() throws Exception {
        S3Service s3 = mock(S3Service.class);
        IamService iam = jobIam();
        List<S3Object> files = IntStream.range(0, 101).mapToObj(index -> object("prefix/" + index, 30)).toList();
        when(s3.listObjectsWithPrefixes("bucket", "prefix/", null, 1000, null, null))
                .thenReturn(new S3Service.ListObjectsResult(files.subList(0, 100), List.of(), true, "page2"));
        when(s3.listObjectsWithPrefixes("bucket", "prefix/", null, 1000, "page2", null))
                .thenReturn(new S3Service.ListObjectsResult(files.subList(100, 101), List.of(), false, null));
        for (S3Object file : files) {
            when(s3.getObject("bucket", file.getKey())).thenReturn(file);
        }
        ByteArrayOutputStream copied = new ByteArrayOutputStream();
        withBackend(copied, new ArrayList<>(), sql -> jobRows(sql, List.of()),
                backend -> assertEquals(101, runJob(backend, s3, iam)));
        assertEquals("1\n".repeat(101), copied.toString(StandardCharsets.UTF_8));
    }

    @Test
    void isolatesFailedOrOverwrittenObjectAndContinuesWithValidFiles() throws Exception {
        S3Service s3 = mock(S3Service.class);
        IamService iam = jobIam();
        S3Object overwritten = object("prefix/a", 30);
        overwritten.setETag("\"etag-listed\"");
        S3Object replaced = object("prefix/a", 31);
        replaced.setETag("\"etag-new\"");
        S3Object versioned = object("prefix/b", 35);
        versioned.setETag("\"etag-v1\"");
        versioned.setVersionId("v1");
        when(s3.listObjectsWithPrefixes("bucket", "prefix/", null, 1000, null, null))
                .thenReturn(new S3Service.ListObjectsResult(List.of(overwritten, versioned), List.of(), false, null));
        when(s3.getObject("bucket", "prefix/a")).thenReturn(replaced);
        when(s3.getObject("bucket", "prefix/b", "v1")).thenReturn(versioned);
        ByteArrayOutputStream copied = new ByteArrayOutputStream();
        List<String> statements = new ArrayList<>();
        withBackend(copied, statements, sql -> jobRows(sql, List.of()),
                backend -> assertEquals(1, runJob(backend, s3, iam)));
        assertEquals("1\n", copied.toString(StandardCharsets.UTF_8));
        assertTrue(statements.stream().anyMatch(sql -> sql.startsWith("ROLLBACK TO SAVEPOINT floci_job_file_")));
        assertTrue(statements.stream().anyMatch(sql -> sql.contains("record_copy_job_file_error")
                && sql.contains("'prefix/a'")));
        verify(s3).getObject("bucket", "prefix/b", "v1");
    }

    @Test
    void loadsParquetCopyJobThroughParquetWriter() throws Exception {
        S3Service s3 = mock(S3Service.class);
        IamService iam = jobIam();
        byte[] parquetBytes = "PAR1rowsPAR1".getBytes(StandardCharsets.UTF_8);
        S3Object file = new S3Object("bucket", "prefix/part-0.parquet", parquetBytes, "application/octet-stream");
        file.setLastModified(Instant.ofEpochSecond(40));
        when(s3.listObjectsWithPrefixes("bucket", "prefix/", null, 1000, null, null))
                .thenReturn(new S3Service.ListObjectsResult(List.of(file), List.of(), false, null));
        when(s3.getObject("bucket", "prefix/part-0.parquet")).thenReturn(file);
        RedshiftParquetWriter parquetWriter = mock(RedshiftParquetWriter.class);
        when(parquetWriter.readToCsv(eq(parquetBytes), eq(ACCOUNT), any()))
                .thenReturn(new RedshiftParquetWriter.StagedCsv("1\n".getBytes(StandardCharsets.UTF_8), 0));
        String parquetCopy = "COPY t FROM 's3://bucket/prefix/' IAM_ROLE '" + ROLE + "' FORMAT AS PARQUET";
        ByteArrayOutputStream copied = new ByteArrayOutputStream();
        withBackend(copied, new ArrayList<>(), sql -> {
            if (sql.contains("copy_job_for_run")) {
                return List.of(List.of("1", parquetCopy, "bucket", "prefix/", "20", "job_owner"));
            }
            return jobRows(sql, List.of());
        }, backend -> {
            backend.begin(false);
            long count = CopyJobRunner.load(backend, "job", s3, iam, OWNER, parquetWriter);
            backend.finish(false);
            assertEquals(1, count);
        });
        assertEquals("1\n", copied.toString(StandardCharsets.UTF_8));
        verify(parquetWriter).readToCsv(eq(parquetBytes), eq(ACCOUNT), any());
    }

    @Test
    void abortsWithoutCheckpointingFileErrorWhenMemoryBudgetIsExhausted() throws Exception {
        S3Service s3 = mock(S3Service.class);
        IamService iam = jobIam();
        byte[] parquetBytes = "PAR1rowsPAR1".getBytes(StandardCharsets.UTF_8);
        S3Object file = new S3Object("bucket", "prefix/part-0.parquet", parquetBytes, "application/octet-stream");
        file.setLastModified(Instant.ofEpochSecond(40));
        when(s3.listObjectsWithPrefixes("bucket", "prefix/", null, 1000, null, null))
                .thenReturn(new S3Service.ListObjectsResult(List.of(file), List.of(), false, null));
        when(s3.getObject("bucket", "prefix/part-0.parquet")).thenReturn(file);
        RedshiftParquetWriter parquetWriter = mock(RedshiftParquetWriter.class);
        when(parquetWriter.readToCsv(eq(parquetBytes), eq(ACCOUNT), any()))
                .thenThrow(new S3CopySimulator.S3TransferException("53400", "COPY memory budget exhausted; retry shortly", null));
        String parquetCopy = "COPY t FROM 's3://bucket/prefix/' IAM_ROLE '" + ROLE + "' FORMAT AS PARQUET";
        List<String> statements = new ArrayList<>();
        withBackend(new ByteArrayOutputStream(), statements, sql -> {
            if (sql.contains("copy_job_for_run")) {
                return List.of(List.of("1", parquetCopy, "bucket", "prefix/", "20", "job_owner"));
            }
            return jobRows(sql, List.of());
        }, backend -> {
            backend.begin(false);
            S3CopySimulator.S3TransferException error = assertThrows(S3CopySimulator.S3TransferException.class,
                    () -> CopyJobRunner.load(backend, "job", s3, iam, OWNER, parquetWriter));
            assertEquals("53400", error.sqlState());
            backend.finish(true);
        });
        assertFalse(statements.stream().anyMatch(sql -> sql.contains("record_copy_job_file_error")));
    }

    @Test
    void anUnusableJsonPathsFileStopsTheJobWithoutMarkingTheDataFileAsFailed() throws Exception {
        S3Service malformed = mock(S3Service.class);
        when(malformed.openObject("bucket", "paths.json", null)).thenReturn(jsonPathsFile("id"));
        assertJsonPathsFileStopsTheJob(malformed);
        S3Service unreadable = mock(S3Service.class);
        when(unreadable.openObject("bucket", "paths.json", null))
                .thenThrow(new UncheckedIOException("Failed to open S3 object file", new IOException("denied")));
        assertJsonPathsFileStopsTheJob(unreadable);
    }

    private static void assertJsonPathsFileStopsTheJob(S3Service s3) throws Exception {
        IamService iam = jobIam();
        S3Object file = object("prefix/a", 40);
        when(s3.listObjectsWithPrefixes("bucket", "prefix/", null, 1000, null, null))
                .thenReturn(new S3Service.ListObjectsResult(List.of(file), List.of(), false, null));
        when(s3.getObject("bucket", "prefix/a")).thenReturn(file);
        String jsonCopy = "COPY t (id) FROM 's3://bucket/prefix/' IAM_ROLE '" + ROLE + "' JSON 's3://bucket/paths.json'";
        List<String> statements = new ArrayList<>();
        withBackend(new ByteArrayOutputStream(), statements, sql -> sql.contains("copy_job_for_run")
                ? List.of(List.of("1", jsonCopy, "bucket", "prefix/", "20", "job_owner"))
                : jobRows(sql, List.of()), backend -> {
            backend.begin(false);
            assertEquals("XX000", assertThrows(S3CopySimulator.S3TransferException.class, () -> CopyJobRunner.load(
                    backend, "job", s3, iam, OWNER)).sqlState());
            backend.finish(true);
        });
        assertFalse(statements.stream().anyMatch(sql -> sql.contains("record_copy_job_file_error")));
    }

    @Test
    void everyFileOfOneRunIsLoadedWithTheSameJsonPaths() throws Exception {
        S3Service s3 = mock(S3Service.class);
        IamService iam = jobIam();
        List<S3Object> files = Stream.of("prefix/a", "prefix/b").map(key -> {
            S3Object file = new S3Object("bucket", key, "{\"x\": 1, \"y\": 2}\n".getBytes(StandardCharsets.UTF_8), "application/json");
            file.setLastModified(Instant.ofEpochSecond(40));
            when(s3.getObject("bucket", key)).thenReturn(file);
            return file;
        }).toList();
        when(s3.listObjectsWithPrefixes("bucket", "prefix/", null, 1000, null, null))
                .thenReturn(new S3Service.ListObjectsResult(files, List.of(), false, null));
        when(s3.openObject("bucket", "paths.json", null)).thenReturn(jsonPathsFile("$.x"), jsonPathsFile("$.y"));
        String jsonCopy = "COPY t (id) FROM 's3://bucket/prefix/' IAM_ROLE '" + ROLE + "' JSON 's3://bucket/paths.json'";
        ByteArrayOutputStream copied = new ByteArrayOutputStream();
        withBackend(copied, new ArrayList<>(), sql -> sql.contains("copy_job_for_run")
                ? List.of(List.of("1", jsonCopy, "bucket", "prefix/", "20", "job_owner"))
                : jobRows(sql, List.of()), backend -> assertEquals(2, runJob(backend, s3, iam)));
        assertEquals("1\n1\n", copied.toString(StandardCharsets.UTF_8));
    }

    static S3Service.ObjectRead jsonPathsFile(String expression) {
        return new S3Service.ObjectRead(null, new ByteArrayInputStream(
                ("{\"jsonpaths\": [\"" + expression + "\"]}").getBytes(StandardCharsets.UTF_8)));
    }

    private static long runJob(CopyBackendSession backend, S3Service s3, IamService iam) throws Exception {
        return runJob(backend, s3, iam, OWNER);
    }

    private static long runJob(CopyBackendSession backend, S3Service s3, IamService iam, RedshiftRoleCaller caller)
            throws Exception {
        backend.begin(false);
        long count = CopyJobRunner.load(backend, "job", s3, iam, caller);
        backend.finish(false);
        return count;
    }

    private static IamService jobIam() {
        IamService iam = mock(IamService.class);
        IamRole role = new IamRole();
        role.setArn(ROLE);
        role.setAssumeRolePolicyDocument("""
                {"Statement":[{"Effect":"Allow","Principal":{"Service":"redshift.amazonaws.com"},"Action":"sts:AssumeRole"}]}
                """);
        when(iam.findRole(ACCOUNT, "Load")).thenReturn(Optional.of(role));
        return iam;
    }

    private static List<List<String>> jobRows(String sql, List<List<String>> checkpoints) {
        if (sql.contains("copy_job_for_run")) {
            return List.of(List.of("1", COPY, "bucket", "prefix/", "20", "job_owner"));
        }
        if (sql.contains("copy_job_loaded_keys")) {
            return checkpoints;
        }
        if (sql.contains("reserve_copy_job_file")) {
            return List.of(List.of("t"));
        }
        if (sql.contains("record_copy_job_file_error")) {
            return List.of(List.of(""));
        }
        return List.of();
    }

    @FunctionalInterface
    interface BackendAction {
        void run(CopyBackendSession backend) throws Exception;
    }

    static void withBackend(ByteArrayOutputStream copied, List<String> statements,
                            Function<String, List<List<String>>> rows, BackendAction action) throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
                Socket socket = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
                Socket server = listener.accept()) {
            socket.setSoTimeout(3000);
            socket.setTcpNoDelay(true);
            server.setTcpNoDelay(true);
            CompletableFuture<Void> response = CompletableFuture.runAsync(() -> {
                try {
                    new FakeCopyBackend(server).serveUntilSync(copied, statements::add, sql -> {
                        List<List<String>> answer = rows.apply(sql);
                        return answer.isEmpty() && sql.contains("txid_current_if_assigned")
                                ? List.of(List.of("t")) : answer;
                    });
                } catch (Exception exception) {
                    throw new AssertionError(exception);
                }
            });
            CopyBackendSession backend = new CopyBackendSession(socket, frame -> { });
            action.run(backend);
            backend.synchronize();
            response.get(5, TimeUnit.SECONDS);
        }
    }

    private static S3Object object(String key, long modified) {
        S3Object object = new S3Object("bucket", key, "1\n".getBytes(StandardCharsets.UTF_8), "text/plain");
        object.setLastModified(Instant.ofEpochSecond(modified));
        return object;
    }
}
