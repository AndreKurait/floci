package io.floci.aws.services.cur;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.S3DestinationValidation;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.UsageLine;
import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.Bucket;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Writes a Parquet artifact for a CUR/BCM run.
 * <p>
 * Pipeline:
 * <ol>
 *   <li>{@link FocusRowProjector} converts {@link UsageLine}s to {@link FocusRow}s.</li>
 *   <li>Rows are serialized as newline-delimited JSON and uploaded to a CUR
 *       staging bucket via {@link S3Service}; this avoids any hand-rolled SQL
 *       escaping for tags, descriptions, and resource IDs.</li>
 *   <li>{@link FlociDuckClient#execute} runs a {@code COPY (SELECT * FROM
 *       read_json_auto('s3://staging/...')) TO 's3://dest/...' (FORMAT
 *       PARQUET)}; DuckDB reads the staging object through Floci's S3 service
 *       and writes the Parquet artifact straight back to Floci S3.</li>
 *   <li>The staging object is removed in a best-effort {@code finally} block
 *       so concurrent emissions don't accumulate noise.</li>
 * </ol>
 *
 * <p>Each emission carries a fresh {@code runId} (UUID), reflected in both
 * staging and destination keys, so two emissions cannot clobber each other
 * even when started in parallel.
 *
 * <p>The {@code /execute} endpoint always writes a CSV result to
 * {@code output_s3_path} for compatibility with the Athena code path, so we
 * pass a harmless staging key for that throwaway side effect — the real
 * artifact is the Parquet object produced by the {@code COPY} statement.
 */
@ApplicationScoped
public class ParquetEmitter {

    private static final Logger LOG = Logger.getLogger(ParquetEmitter.class);

    private final FocusRowProjector projector;
    private final FlociDuckClient duckClient;
    private final S3Service s3Service;
    private final ObjectMapper objectMapper;
    private final String stagingBucket;
    private final String defaultRegion;
    private final IamEnforcementFilter enforcement;
    private final ServiceCallAuthorizer serviceCalls;
    private final RegionResolver regionResolver;

    /** How long the session floci-duck writes one report with lives at most. */
    static final Duration DELIVERY_SESSION_LIFETIME = Duration.ofMinutes(15);

    /**
     * The service that delivers a report and the resource it delivers for, which a destination bucket's policy grants
     * the delivery to: the Cost and Usage Reports service for a report definition, BCM Data Exports for an export.
     */
    public record Delivery(String service, String sourceArn) {

        /**
         * The delivery of a Cost and Usage Report to a bucket of {@code region}, by {@code
         * billingreports.amazonaws.com}. The policy the user guide gives the bucket compares {@code aws:SourceArn} by
         * StringEquals with {@code definition/*}, so the value stands for all the account's reports and not for one.
         * Its Region is the one the partition has the service in, whatever the bucket's.
         */
        public static Delivery report(String region, String accountId) {
            return new Delivery("billingreports", AwsArnUtils.Arn.of("cur", AwsRegions.globalRegionFor(region),
                    accountId, "definition/*").toString());
        }

        /** A BCM Data Export's delivery, by {@code bcm-data-exports.amazonaws.com} for the export. */
        public static Delivery export(String exportArn) {
            return new Delivery("bcm-data-exports", exportArn);
        }
    }

    @Inject
    public ParquetEmitter(FocusRowProjector projector,
                          FlociDuckClient duckClient,
                          S3Service s3Service,
                          ObjectMapper objectMapper,
                          EmulatorConfig config,
                          IamEnforcementFilter enforcement,
                          ServiceCallAuthorizer serviceCalls,
                          RegionResolver regionResolver) {
        this(projector, duckClient, s3Service, objectMapper,
                config.services().cur().stagingBucket(),
                config.defaultRegion(), enforcement, serviceCalls, regionResolver);
    }

    ParquetEmitter(FocusRowProjector projector, FlociDuckClient duckClient,
                   S3Service s3Service, ObjectMapper objectMapper,
                   String stagingBucket, String defaultRegion, IamEnforcementFilter enforcement,
                   ServiceCallAuthorizer serviceCalls, RegionResolver regionResolver) {
        this.projector = projector;
        this.duckClient = duckClient;
        this.s3Service = s3Service;
        this.objectMapper = objectMapper;
        this.stagingBucket = stagingBucket;
        this.defaultRegion = defaultRegion;
        this.enforcement = Objects.requireNonNull(enforcement);
        this.serviceCalls = serviceCalls;
        this.regionResolver = regionResolver;
    }

    /**
     * Emits a Parquet object for {@code lines} into
     * {@code s3://<destBucket>/<destPrefix>/<reportName>/<runId>.parquet}.
     *
     * @return the resulting {@link Result} record (S3 path + row count + run id)
     * @throws AwsException when DuckDB or S3 fails; staging cleanup still runs
     */
    public Result emit(String reportName, String destBucket, String destPrefix,
                       List<UsageLine> lines) {
        return emit(reportName, destBucket, destPrefix, lines, null);
    }

    /**
     * Variant of {@link #emit(String, String, String, List)} that authenticates
     * the DuckDB-side S3 client as {@code ownerAccountId} so the read of the
     * staging NDJSON object and the write of the final Parquet artifact both
     * happen under that account's S3 partition. Pass {@code null} to use the
     * default account (matches the previous behavior).
     */
    public Result emit(String reportName, String destBucket, String destPrefix,
                       List<UsageLine> lines, String ownerAccountId) {
        return emit(reportName, destBucket, destPrefix, lines, ownerAccountId, null);
    }

    /**
     * As {@link #emit(String, String, String, List, String)}, delivered by {@code delivery}. Under IAM enforcement the
     * report is written only where the destination bucket's policy lets the delivering service put it, as AWS
     * delivers a report "as" its service principal, with {@code aws:SourceArn} and {@code aws:SourceAccount} naming
     * the report and its account; and floci-duck writes it with a session that reaches only this run's staging
     * object and the report's own key, never with the account's id.
     */
    public Result emit(String reportName, String destBucket, String destPrefix,
                       List<UsageLine> lines, String ownerAccountId, Delivery delivery) {
        if (reportName == null || reportName.isEmpty()) {
            throw new AwsException("ValidationException", "reportName is required.", 400);
        }
        if (destBucket == null || destBucket.isEmpty()) {
            throw new AwsException("ValidationException", "destBucket is required.", 400);
        }
        if (lines == null) {
            throw new AwsException("ValidationException", "lines is required.", 400);
        }
        // Reject anything that doesn't look like an S3 bucket / object-key
        // segment up front. The emitter interpolates these into DuckDB SQL, so
        // unconstrained input would let a quote in S3Prefix terminate the SQL
        // literal and inject additional statements via setup_sql.
        validateBucketName(destBucket);
        S3DestinationValidation.requireSafeKeySegment(reportName, "reportName");
        if (destPrefix != null && !destPrefix.isEmpty()) {
            S3DestinationValidation.requireSafeKeySegment(destPrefix, "destPrefix");
        }

        String runId = UUID.randomUUID().toString();
        String stagingKey = "cur-staging/" + reportName + "/" + runId + ".ndjson";
        String destKey = objectKey(destPrefix, reportName, runId);
        String destS3Path = "s3://" + destBucket + "/" + destKey;
        String stagingS3Path = "s3://" + stagingBucket + "/" + stagingKey;

        ensureStagingBucket();

        boolean stagingWritten = false;
        try {
            List<FocusRow> rows = projector.project(lines);
            byte[] payload = serializeNdjson(rows);
            s3Service.putObject(stagingBucket, stagingKey, payload,
                    "application/x-ndjson", new HashMap<>());
            stagingWritten = true;

            // floci-duck's /execute wraps the main `sql` field in a CSV-emitting
            // COPY for Athena compatibility. We need raw DDL/COPY semantics, so the
            // Parquet write goes in `setup_sql` (which is executed verbatim before
            // the wrap), and the wrapped `sql` is a trivial SELECT whose CSV
            // output is treated as throwaway.
            String resultKey = "cur-staging/" + reportName + "/" + runId + ".result.csv";
            String resultS3Path = "s3://" + stagingBucket + "/" + resultKey;

            // Escape every interpolated path even though requireSafeKeySegment
            // already rejects quotes: defense in depth.
            String setupSql = "COPY (SELECT * FROM read_json_auto('"
                    + escapeSqlLiteral(stagingS3Path)
                    + "', format='newline_delimited')) TO '"
                    + escapeSqlLiteral(destS3Path)
                    + "' (FORMAT PARQUET);";
            String sql = "SELECT 1 AS ok";

            if (!enforcement.enforces()) {
                duckClient.execute(sql, setupSql, resultS3Path, ownerAccountId);
            } else {
                deliverAsService(delivery, ownerAccountId, destBucket, destKey, stagingKey, resultKey,
                        credentials -> duckClient.execute(sql, setupSql, resultS3Path, credentials.accessKeyId(),
                                credentials.secretAccessKey(), credentials.sessionToken()));
            }

            // Clean the side-effect CSV up too; never load-bearing.
            safeDelete(stagingBucket, resultKey);

            LOG.infov("CUR emit ok: report={0} runId={1} rows={2} parquet={3}",
                    reportName, runId, rows.size(), destS3Path);
            return new Result(runId, destBucket, destKey, destS3Path, rows.size());
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("InternalServerException",
                    "Parquet emission failed: " + e.getMessage(), 500);
        } finally {
            if (stagingWritten) {
                safeDelete(stagingBucket, stagingKey);
            }
        }
    }

    /**
     * Runs {@code write} once the destination bucket's policy lets {@code delivery}'s service put the report at
     * {@code destKey}, judged as AWS judges a service principal's call ({@link ServiceCallAuthorizer}), with a session
     * floci-duck signs with that reaches this run's staging object and the report's key alone, and ends with it.
     */
    private void deliverAsService(Delivery delivery, String ownerAccountId, String destBucket, String destKey,
                                  String stagingKey, String resultKey,
                                  Consumer<IamService.ForwardAccessCredentials> write) {
        if (delivery == null) {
            throw new AwsException("AccessDenied", "The report has no delivering service to write it as.", 403);
        }
        String account = ownerAccountId != null ? ownerAccountId : regionResolver.getAccountId();
        String destArn = S3ResourceArns.object(s3Service.bucketPartition(destBucket), destBucket, destKey);
        // An S3 ARN names no Region, so the policy's aws:RequestedRegion is the bucket's, where the call is made.
        if (serviceCalls.authorize(delivery.service(), "s3:PutObject", destArn, delivery.sourceArn(), account,
                IamConditionContextResolver.regionCalledContext(s3Service.findBucketRegion(destBucket).orElse(null)))
                != IamPolicyEvaluator.Decision.ALLOW) {
            throw new AwsException("AccessDenied", ServicePrincipals.of(delivery.service())
                    + " is not authorized to perform: s3:PutObject on resource: " + destArn, 403);
        }
        IamService.ForwardAccessCredentials credentials = enforcement.forwardAccessSession(account, account,
                ServicePrincipals.of(delivery.service()), List.of(stagingBucket + "/" + stagingKey),
                List.of(destBucket + "/" + destKey, stagingBucket + "/" + resultKey), DELIVERY_SESSION_LIFETIME);
        try {
            write.accept(credentials);
        } finally {
            enforcement.endForwardAccessSession(account, credentials.accessKeyId());
        }
    }

    /** The key of the artifact that the run {@code runId} of {@code reportName} writes under {@code destPrefix}. */
    static String objectKey(String destPrefix, String reportName, String runId) {
        String prefix = destPrefix == null || destPrefix.isEmpty() ? "" : trimSlashes(destPrefix) + "/";
        return prefix + reportName + "/" + runId + ".parquet";
    }

    /** Surfaces emission outputs without forcing callers to parse the SQL response. */
    public record Result(String runId, String bucket, String key, String s3Uri, int rowCount) {
    }

    private void ensureStagingBucket() {
        for (Bucket b : s3Service.listBuckets()) {
            if (stagingBucket.equals(b.getName())) {
                return;
            }
        }
        try {
            s3Service.createInternalBucket(stagingBucket, defaultRegion);
        } catch (AwsException e) {
            // BucketAlreadyOwnedByYou under race; safe to ignore.
            if (!"BucketAlreadyOwnedByYou".equals(e.getErrorCode())) {
                throw e;
            }
        }
    }

    private byte[] serializeNdjson(List<FocusRow> rows) {
        StringBuilder sb = new StringBuilder(rows.size() * 256);
        for (FocusRow row : rows) {
            try {
                sb.append(objectMapper.writeValueAsString(row));
            } catch (Exception e) {
                throw new AwsException("InternalServerException",
                        "Failed to serialize FocusRow: " + e.getMessage(), 500);
            }
            sb.append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private void safeDelete(String bucket, String key) {
        try {
            s3Service.deleteObject(bucket, key);
        } catch (Exception e) {
            // Best-effort cleanup; swallow to avoid masking the primary outcome.
            LOG.debugv(e, "Staging cleanup failed for s3://{0}/{1}", bucket, key);
        }
    }

    private static String trimSlashes(String prefix) {
        int start = 0;
        int end = prefix.length();
        while (start < end && prefix.charAt(start) == '/') {
            start++;
        }
        while (end > start && prefix.charAt(end - 1) == '/') {
            end--;
        }
        return prefix.substring(start, end);
    }

    /** Escapes a value for embedding inside a DuckDB single-quoted SQL literal. */
    static String escapeSqlLiteral(String raw) {
        return raw.replace("'", "''");
    }

    /**
     * Rejects bucket names that don't satisfy the AWS S3 bucket-naming rules
     * (3-63 chars, lowercase alphanumerics, hyphens, dots; no two adjacent dots;
     * no IP-address shape). This is an extra safety net on top of
     * {@link #escapeSqlLiteral}; bucket names that pass S3 validation cannot
     * contain SQL-significant characters in the first place.
     */
    private static void validateBucketName(String bucket) {
        if (bucket.length() < 3 || bucket.length() > 63) {
            throw new AwsException("ValidationException",
                    "S3 bucket name must be between 3 and 63 characters.", 400);
        }
        for (int i = 0; i < bucket.length(); i++) {
            char c = bucket.charAt(i);
            boolean valid = (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '-' || c == '.';
            if (!valid) {
                throw new AwsException("ValidationException",
                        "S3 bucket name contains invalid characters.", 400);
            }
        }
        if (bucket.startsWith("-") || bucket.endsWith("-")
                || bucket.startsWith(".") || bucket.endsWith(".")) {
            throw new AwsException("ValidationException",
                    "S3 bucket name cannot start or end with a hyphen or period.", 400);
        }
        if (bucket.contains("..")) {
            throw new AwsException("ValidationException",
                    "S3 bucket name cannot contain two adjacent periods.", 400);
        }
    }

}
