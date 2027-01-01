package io.floci.aws.services.redshift.proxy;

import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.redshift.proxy.S3CopySimulator.S3TransferException;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;

import java.io.IOException;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Checkpoints and target rows are written on the same backend transaction. */
final class CopyJobRunner {
    private record FileRevision(String etag, String versionId) {
        boolean matches(S3Object object) {
            return Objects.equals(etag, object.getETag()) && Objects.equals(versionId, object.getVersionId());
        }
    }

    private CopyJobRunner() {
    }

    static long load(CopyBackendSession backend, String name, S3Service s3, IamService iam,
                     RedshiftRoleCaller caller) throws IOException {
        return load(backend, name, s3, iam, caller, null);
    }

    static long load(CopyBackendSession backend, String name, S3Service s3, IamService iam,
                     RedshiftRoleCaller caller, RedshiftParquetWriter parquetWriter) throws IOException {
        boolean firstInTransaction = "t".equals(backend.query(
                "SELECT pg_catalog.txid_current_if_assigned() IS NULL").getFirst().getFirst());
        backend.execute("SAVEPOINT floci_job_row");
        List<List<String>> jobs = backend.query("SELECT job_id, job_text, bucket, prefix, "
                + "extract(epoch FROM created_at), owner FROM floci_internal.copy_job_for_run("
                + PostgresWire.quoteLiteral(name) + ")");
        if (jobs.isEmpty()) {
            throw new S3TransferException("42704", "Copy job does not exist: " + name, null);
        }
        List<String> job = jobs.getFirst();
        // Loading runs what is defined on the target table, so it runs in no session but one that signed in as the
        // owner: from any other a function could go back to the user who signed in.
        if (!job.get(5).equals(caller.databaseUser())) {
            backend.execute("ROLLBACK TO SAVEPOINT floci_job_row");
            return loadAsOwner(backend, name, job.get(5), firstInTransaction);
        }
        CopyStatementParser.S3Statement parsed;
        try {
            parsed = CopyStatementParser.parseWithOptionErrors(job.get(1), null);
        } catch (CopyStatementParser.UnsupportedCopyOptions e) {
            throw new S3TransferException("0A000", "Copy job " + name + ": " + e.getMessage()
                    + ". Recreate the job without NULL AS.", e);
        }
        if (!(parsed instanceof CopyStatementParser.S3CopyFrom copy)) {
            throw new S3TransferException("0A000", "Unsupported COPY options in job " + name, null);
        }
        RedshiftRoleAccess.RoleSession session =
                RedshiftRoleAccess.resolveBackendRoleSession(copy.iamRoleArn(), iam, caller);
        try {
            RequestScopes.runAs(caller.accountId(), () -> RedshiftRoleAccess.authorizeRoleList(s3, iam, session,
                    copy.iamRoleArn(), copy.bucket(), copy.keyOrPrefix()));
            return loadFiles(backend, job, copy, s3, iam, caller, parquetWriter);
        } finally {
            RedshiftRoleAccess.releaseRoleSession(session, copy.iamRoleArn(), iam);
        }
    }

    /** Runs the job in a session of its owner, which must not wait for what this one's transaction holds. */
    private static long loadAsOwner(CopyBackendSession backend, String name, String owner,
                                    boolean firstInTransaction) throws IOException {
        if (backend.jobOwners() == null) {
            throw new S3TransferException("42501", "Copy job " + name + " is run by its owner, " + owner, null);
        }
        if (!backend.ownsTransaction() || !firstInTransaction) {
            throw new S3TransferException("25001",
                    "COPY JOB RUN of another user's job cannot run inside a transaction block", null);
        }
        try {
            return backend.jobOwners().run(owner, name);
        } catch (SQLException exception) {
            ServerErrorMessage server = exception instanceof PSQLException refused
                    ? refused.getServerErrorMessage() : null;
            throw new S3TransferException(Objects.requireNonNullElse(exception.getSQLState(), "XX000"),
                    server == null ? exception.getMessage() : server.getMessage(), exception);
        }
    }

    /** Runs a COPY job in a session that signs in as its owner, and answers the rows it loaded. */
    @FunctionalInterface
    interface JobOwners {
        long run(String owner, String job) throws SQLException;
    }

    private static long loadFiles(CopyBackendSession backend, List<String> job, CopyStatementParser.S3CopyFrom copy,
                                  S3Service s3, IamService iam, RedshiftRoleCaller caller,
                                  RedshiftParquetWriter parquetWriter) throws IOException {
        long id = Long.parseLong(job.get(0));
        // S3 stores lastModified at millisecond precision.
        Instant created = Instant.ofEpochMilli(new BigDecimal(job.get(4)).movePointRight(3).longValue());
        Set<String> checkpointed = new HashSet<>();
        Map<String, FileRevision> failedFiles = new HashMap<>();
        for (List<String> row : backend.query(
                "SELECT key, status, etag, version_id FROM floci_internal.copy_job_loaded_keys(" + id + ")")) {
            if (row.isEmpty() || row.getFirst() == null) {
                continue;
            }
            String status = row.size() > 1 && row.get(1) != null ? row.get(1) : "I";
            if ("E".equals(status)) {
                failedFiles.put(row.getFirst(), new FileRevision(
                        row.size() > 2 ? row.get(2) : null,
                        row.size() > 3 ? row.get(3) : null));
            } else {
                checkpointed.add(row.getFirst());
            }
        }
        long count = 0;
        S3CopySimulator.JobJsonPaths jsonPaths = new S3CopySimulator.JobJsonPaths();
        String token = null;
        do {
            String pageToken = token;
            S3Service.ListObjectsResult page = RequestScopes.callAs(caller.accountId(),
                    () -> s3.listObjectsWithPrefixes(job.get(2), job.get(3), null, 1000, pageToken, null));
            for (S3Object object : page.objects()) {
                if (object.getLastModified() != null && object.getLastModified().isBefore(created)) {
                    continue;
                }
                if (checkpointed.contains(object.getKey())) {
                    continue;
                }
                FileRevision previousFailure = failedFiles.get(object.getKey());
                if (previousFailure != null && previousFailure.matches(object)) {
                    continue;
                }
                String fileSavepoint = "floci_job_file_" + UUID.randomUUID().toString().replace("-", "");
                backend.execute("SAVEPOINT " + fileSavepoint);
                try {
                    String checkpoint = "SELECT floci_internal.reserve_copy_job_file("
                            + fileMetadataArgs(id, object) + ")";
                    if (!"t".equals(backend.query(checkpoint).getFirst().getFirst())) {
                        backend.execute("RELEASE SAVEPOINT " + fileSavepoint);
                        checkpointed.add(object.getKey());
                        continue;
                    }
                    count += CopyEtlLoader.executeObject(backend, forObject(copy, object.getKey()),
                            object.getETag(), object.getVersionId(), s3, iam, caller, parquetWriter, jsonPaths);
                    backend.execute("RELEASE SAVEPOINT " + fileSavepoint);
                    checkpointed.add(object.getKey());
                    failedFiles.remove(object.getKey());
                } catch (IOException | RuntimeException exception) {
                    rollbackFileSavepoint(backend, fileSavepoint, exception);
                    if (exception instanceof S3TransferException transfer
                            && (transfer instanceof JsonPaths.InvalidFileException
                                    || S3TransferException.isJobFailure(transfer.sqlState())
                                    || "53400".equals(transfer.sqlState()))) {
                        throw transfer;
                    }
                    backend.query("SELECT floci_internal.record_copy_job_file_error("
                            + fileMetadataArgs(id, object) + ")");
                    failedFiles.put(object.getKey(), new FileRevision(object.getETag(), object.getVersionId()));
                }
            }
            token = page.isTruncated() ? page.nextContinuationToken() : null;
        } while (token != null);
        return count;
    }

    private static String fileMetadataArgs(long id, S3Object object) {
        String modified = object.getLastModified() == null
                ? "NULL"
                : PostgresWire.quoteLiteral(object.getLastModified().toString()) + "::timestamptz";
        return id + ", " + PostgresWire.quoteLiteral(object.getKey()) + ", "
                + literal(object.getETag()) + ", " + literal(object.getVersionId()) + ", "
                + object.getSize() + ", " + modified;
    }

    private static void rollbackFileSavepoint(CopyBackendSession backend, String savepoint,
                                              Exception cause) throws IOException {
        try {
            backend.recover();
            backend.execute("ROLLBACK TO SAVEPOINT " + savepoint);
            backend.execute("RELEASE SAVEPOINT " + savepoint);
        } catch (IOException | RuntimeException recoveryFailure) {
            IOException failure = new IOException("Unable to recover failed COPY job file", recoveryFailure);
            failure.addSuppressed(cause);
            throw failure;
        }
    }

    static CopyStatementParser.S3CopyFrom forObject(CopyStatementParser.S3CopyFrom copy, String key) {
        return new CopyStatementParser.S3CopyFrom(copy.targetTable(), copy.columns(), copy.bucket(), key,
                copy.delimiter(), copy.headerLines(), copy.gzip(), copy.csv(), copy.nullAs(), copy.iamRoleArn(),
                copy.jsonAuto(), copy.jsonAutoIgnoreCase(), copy.manifest(), copy.transforms(),
                copy.defaultIamRoleRequested(), copy.accessKeys(), copy.parquet(), copy.jsonPaths());
    }

    private static String literal(String value) {
        return value == null ? "NULL" : PostgresWire.quoteLiteral(value);
    }
}
