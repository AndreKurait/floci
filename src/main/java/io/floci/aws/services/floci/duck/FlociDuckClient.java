package io.floci.aws.services.floci.duck;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.services.s3.S3Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * HTTP client for the floci-duck sidecar.
 *
 * Wraps the two duck endpoints used across services:
 * - /execute — fire-and-forget SQL, writes results to S3 (used by Athena)
 * - /query   — SQL that returns rows as JSON maps (used by S3 Select)
 *
 * <p>floci-duck runs a request's setup SQL first and then locks its database down: the statement itself must be one
 * statement of a type the request allows ({@code SELECT} when it names none), and it reads files and URLs only under
 * {@code s3://} and the request's {@link #READ_PREFIXES}. A caller whose statement is not a {@code SELECT} passes its
 * DuckDB statement type ({@code INSERT}, {@code COPY}, {@code MERGE_INTO}, ...). A statement in Athena mode, with an
 * output path, runs inside the sidecar's own {@code COPY} and needs no type.
 */
@ApplicationScoped
public class FlociDuckClient {

    /** A bucket an {@code s3://} path in the SQL, the setup or the output path names. */
    private static final Pattern S3_BUCKET = Pattern.compile("s3://([a-z0-9][a-z0-9.-]{1,62})");

    /**
     * The paths besides {@code s3://} a statement may read once floci-duck has locked its database: Hadoop's
     * {@code s3a://} and {@code s3n://}, which name the same buckets (see {@link io.floci.aws.core.common.S3Uri}) and
     * which a Glue table's location or an Iceberg table's metadata, written by Spark on EMR, often uses. DuckDB reads
     * them through the same S3 settings and endpoint as {@code s3://}.
     */
    static final List<String> READ_PREFIXES = List.of("s3a://", "s3n://");

    /** An S3 path an {@code s3://}, {@code s3a://} or {@code s3n://} literal names, up to the quote that ends it. */
    private static final Pattern S3_PATH = Pattern.compile("s3[an]?://([a-z0-9][a-z0-9.-]{1,62})(/[^'\"\\s]*)?");

    /** The statement types of a {@code COPY ... TO}, which floci-duck admits only when a request names them. */
    public static final List<String> COPY_STATEMENT = List.of("COPY");

    private final FlociDuckManager duckManager;
    private final ContainerReachableEndpoint containerEndpoint;
    private final ObjectMapper mapper;
    private final HttpClient httpClient;
    private final Supplier<String> callerRegion;
    private final Function<String, Optional<String>> bucketRegions;

    @Inject
    public FlociDuckClient(FlociDuckManager duckManager,
                           RegionResolver regionResolver,
                           ContainerReachableEndpoint containerEndpoint,
                           ObjectMapper mapper,
                           Instance<S3Service> s3Service) {
        // Looked up per call: S3 Select, a part of S3, uses this client.
        this(duckManager, regionResolver::getRegion, containerEndpoint, mapper,
                bucket -> s3Service.get().findBucketRegion(bucket));
    }

    FlociDuckClient(FlociDuckManager duckManager,
                    EmulatorConfig config,
                    ContainerReachableEndpoint containerEndpoint,
                    ObjectMapper mapper) {
        this(duckManager, config::defaultRegion, containerEndpoint, mapper, bucket -> Optional.empty());
    }

    FlociDuckClient(FlociDuckManager duckManager,
                    Supplier<String> callerRegion,
                    ContainerReachableEndpoint containerEndpoint,
                    ObjectMapper mapper,
                    Function<String, Optional<String>> bucketRegions) {
        this.duckManager = duckManager;
        this.callerRegion = callerRegion;
        this.containerEndpoint = containerEndpoint;
        this.mapper = mapper;
        this.httpClient = HttpClient.newHttpClient();
        this.bucketRegions = bucketRegions;
    }

    /**
     * Returns true if floci-duck is currently reachable without starting it.
     */
    public boolean isAvailable() {
        return duckManager.isAvailable();
    }

    /**
     * Executes SQL via floci-duck and writes the result as a CSV to {@code outputS3Path}.
     * Used by Athena query execution.
     *
     * @param sql         the SQL to run (FROM clauses reference s3:// paths)
     * @param setupDdl    optional DDL to run before the query (e.g. CREATE VIEW)
     * @param outputS3Path the S3 path where the result CSV will be written,
     *                     or {@code null} to execute without exporting results
     */
    public void execute(String sql, String setupDdl, String outputS3Path) {
        execute(sql, setupDdl, outputS3Path, null);
    }

    /**
     * Variant of {@link #execute(String, String, String)} that authenticates
     * the DuckDB-side S3 client as a specific Floci account. Pass a 12-digit
     * AWS account ID as {@code accessKeyId} so that {@link
     * io.floci.aws.core.common.AccountResolver} routes the
     * subsequent reads/writes to that account's S3 partition rather than the
     * default account.
     */
    public void execute(String sql, String setupDdl, String outputS3Path, String accessKeyId) {
        execute(sql, setupDdl, outputS3Path, accessKeyId, null, null);
    }

    /**
     * Variant of {@link #execute(String, String, String, String)} for a statement of one of {@code statementTypes},
     * DuckDB's names for statement types ({@code INSERT}, {@code MERGE_INTO}, ...); empty allows only {@code SELECT}.
     */
    public void execute(String sql, String setupDdl, String outputS3Path, String accessKeyId,
                        List<String> statementTypes) {
        execute(sql, setupDdl, outputS3Path, accessKeyId, null, null, statementTypes);
    }

    /**
     * Variant of {@link #execute(String, String, String, String)} that passes
     * explicit credentials (including session token for SigV4 authentication).
     */
    public void execute(String sql, String setupDdl, String outputS3Path,
                        String accessKeyId, String secretAccessKey, String sessionToken) {
        execute(sql, setupDdl, outputS3Path, accessKeyId, secretAccessKey, sessionToken, List.of());
    }

    /**
     * Variant of {@link #execute(String, String, String, String, String, String)} for a statement of one of
     * {@code statementTypes}; see {@link #execute(String, String, String, String, List)}.
     */
    public void execute(String sql, String setupDdl, String outputS3Path,
                        String accessKeyId, String secretAccessKey, String sessionToken,
                        List<String> statementTypes) {
        String duckUrl = duckManager.ensureReady();

        String effectiveSetup = withBucketRegions(injectSessionToken(setupDdl, sessionToken),
                accessKeyId, secretAccessKey, sessionToken, sql, setupDdl, outputS3Path);
        Map<String, Object> body = buildBaseBody(sql, effectiveSetup, accessKeyId, secretAccessKey, statementTypes);
        if (outputS3Path != null) {
            body.put("output_s3_path", outputS3Path);
        }

        post(duckUrl + "/execute", body, "execute", secretAccessKey, sessionToken);
    }

    /** The keys a request signs its S3 calls with. */
    public record S3Credentials(String accessKeyId, String secretAccessKey, String sessionToken) {

        // Do not print secret and token to logs via the default toString
        @Override
        public String toString() {
            return "S3Credentials[accessKeyId=" + accessKeyId + "]";
        }
    }

    /**
     * Variant of {@link #execute(String, String, String, String, String, String)} that reads as {@code reader} and
     * writes the result as {@code writer}, for an output bucket the reader may have no access to. {@code sql} must not
     * read from the output bucket, as every request to it is signed as {@code writer}.
     */
    public void executeAs(String sql, String setupDdl, String outputS3Path, S3Credentials reader, S3Credentials writer) {
        String duckUrl = duckManager.ensureReady();

        String readerSetup = withBucketRegions(injectSessionToken(setupDdl, reader.sessionToken()),
                reader.accessKeyId(), reader.secretAccessKey(), reader.sessionToken(), sql, setupDdl);
        Map<String, Object> body = buildBaseBody(sql, withOutputSecret(readerSetup, outputS3Path, writer),
                reader.accessKeyId(), reader.secretAccessKey(), List.of());
        body.put("output_s3_path", outputS3Path);

        post(duckUrl + "/execute", body, "execute", reader.secretAccessKey(), reader.sessionToken(),
                writer.secretAccessKey(), writer.sessionToken());
    }

    /**
     * Executes SQL via floci-duck and returns the result rows as a list of column→value maps.
     * Used by S3 Select for the queries DuckDB runs.
     *
     * @param sql      the SQL to run (FROM clauses reference s3:// paths)
     * @param setupDdl optional DDL to run before the query
     * @return result rows; empty list if the query matched no rows
     */
    public List<Map<String, Object>> query(String sql, String setupDdl) {
        return query(sql, setupDdl, null);
    }

    /**
     * Variant of {@link #query(String, String)} that authenticates the
     * DuckDB-side S3 client as a specific Floci account. See
     * {@link #execute(String, String, String, String)} for details.
     */
    public List<Map<String, Object>> query(String sql, String setupDdl, String accessKeyId) {
        return query(sql, setupDdl, accessKeyId, null, null);
    }

    /**
     * Variant of {@link #query(String, String, String)} that passes
     * explicit credentials (including session token for SigV4 authentication).
     */
    public List<Map<String, Object>> query(String sql, String setupDdl,
                                           String accessKeyId, String secretAccessKey, String sessionToken) {
        return query(sql, setupDdl, accessKeyId, secretAccessKey, sessionToken, List.of());
    }

    /**
     * Variant of {@link #query(String, String, String)} for a statement of one of {@code statementTypes}; see
     * {@link #execute(String, String, String, String, List)}.
     */
    public List<Map<String, Object>> query(String sql, String setupDdl, String accessKeyId,
                                           List<String> statementTypes) {
        return query(sql, setupDdl, accessKeyId, null, null, statementTypes);
    }

    /**
     * Variant of {@link #query(String, String, String, String, String)} for a statement of one of
     * {@code statementTypes}; see {@link #execute(String, String, String, String, List)}.
     */
    public List<Map<String, Object>> query(String sql, String setupDdl,
                                           String accessKeyId, String secretAccessKey, String sessionToken,
                                           List<String> statementTypes) {
        String duckUrl = duckManager.ensureReady();

        String effectiveSetup = withBucketRegions(injectSessionToken(setupDdl, sessionToken),
                accessKeyId, secretAccessKey, sessionToken, sql, setupDdl, null);
        Map<String, Object> body = buildBaseBody(sql, effectiveSetup, accessKeyId, secretAccessKey, statementTypes);

        String responseBody = post(duckUrl + "/query", body, "query", secretAccessKey, sessionToken);
        return parseQueryRows(responseBody, secretAccessKey, sessionToken);
    }

    static String injectSessionToken(String setupDdl, String sessionToken) {
        if (sessionToken == null || sessionToken.isBlank()) {
            return setupDdl;
        }
        return prepend("SET s3_session_token = " + literal(sessionToken) + ";\n", setupDdl);
    }

    private static String prepend(String statements, String setupDdl) {
        return setupDdl == null || setupDdl.isBlank() ? statements : statements + setupDdl;
    }

    /**
     * Every S3 path {@code texts} name, the SQL, setup and output path a request sends floci-duck, as
     * {@code bucket/key-prefix}: the key up to its last slash before a glob character, as a glob reads every key under
     * that prefix, or the whole key without one. A path into an Iceberg table's {@code metadata/} folder gives the
     * table's location, the part before that folder, as the table's data files lie beside it.
     */
    public static List<String> s3Paths(String... texts) {
        Set<String> paths = new LinkedHashSet<>();
        for (String text : texts) {
            if (text == null || text.isEmpty()) {
                continue;
            }
            Matcher matcher = S3_PATH.matcher(text);
            while (matcher.find()) {
                String key = matcher.group(2) == null ? "" : matcher.group(2).substring(1);
                int glob = firstGlob(key);
                if (glob >= 0) {
                    key = key.substring(0, key.lastIndexOf('/', glob) + 1);
                }
                int metadata = key.startsWith("metadata/") ? 0 : key.indexOf("/metadata/") + 1;
                if (metadata > 0 || key.startsWith("metadata/")) {
                    key = key.substring(0, metadata);
                }
                paths.add(matcher.group(1) + "/" + key);
            }
        }
        return List.copyOf(paths);
    }

    private static int firstGlob(String key) {
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c == '*' || c == '?' || c == '[' || c == '{') {
                return i;
            }
        }
        return -1;
    }

    /**
     * S3 answers a bucket only in its own Region, and DuckDB signs every request for its one {@code s3_region}: it
     * re-signs a read that gets 301 PermanentRedirect but not a write. {@code s3_region} is the caller's Region, the
     * one an S3 Tables table's bucket is in, which DuckDB learns from the catalog and no statement names. Each bucket
     * the statement does name in another Region gets a secret scoped to it and signed for its Region, with the
     * request's credentials; DuckDB picks the secret whose scope matches a path and the {@code s3_*} settings for the
     * rest.
     * The secrets are temporary, and floci-duck runs every request in a DuckDB instance of its own, so no other
     * request, of this account or another, can see or use them, even one running at the same time
     * ({@code FlociDuckBucketRegionSidecarIntegrationTest} holds the pinned image to that).
     */
    String withBucketRegions(String setupDdl, String accessKeyId, String secretAccessKey, String sessionToken,
                             String... statements) {
        Set<String> buckets = new LinkedHashSet<>();
        for (String text : Stream.of(statements).filter(t -> t != null && !t.isEmpty()).toList()) {
            Matcher matcher = S3_BUCKET.matcher(text);
            while (matcher.find()) {
                buckets.add(matcher.group(1));
            }
        }
        StringBuilder secrets = new StringBuilder();
        String signingRegion = callerRegion.get();
        int index = 0;
        for (String bucket : buckets) {
            Optional<String> region = bucketRegions.apply(bucket);
            if (region.isEmpty() || region.get().equals(signingRegion)) {
                continue;
            }
            secrets.append(bucketSecret("floci_bucket_" + index++, bucket, region.get(),
                    new S3Credentials(accessKeyId, secretAccessKey, sessionToken)));
        }
        return secrets.isEmpty() ? setupDdl : prepend(secrets.toString(), setupDdl);
    }

    /** {@code setupDdl} after a secret that signs every request to {@code outputS3Path}'s bucket as {@code writer}. */
    private String withOutputSecret(String setupDdl, String outputS3Path, S3Credentials writer) {
        Matcher matcher = S3_BUCKET.matcher(outputS3Path);
        if (!matcher.lookingAt()) {
            throw new IllegalArgumentException("Not an S3 output path: " + outputS3Path);
        }
        String bucket = matcher.group(1);
        String region = bucketRegions.apply(bucket).orElseGet(callerRegion);
        return prepend(bucketSecret("floci_output", bucket, region, writer), setupDdl);
    }

    /** A temporary DuckDB secret that signs every request to {@code bucket} for {@code region}. */
    private String bucketSecret(String name, String bucket, String region, S3Credentials credentials) {
        URI endpoint = URI.create(containerEndpoint.baseUrl());
        String accessKeyId = credentials.accessKeyId();
        String sessionToken = credentials.sessionToken();
        StringBuilder secret = new StringBuilder("CREATE OR REPLACE TEMPORARY SECRET ").append(name).append(" (TYPE s3")
                .append(", KEY_ID ").append(literal(signingKey(accessKeyId)))
                .append(", SECRET ").append(literal(signingSecret(accessKeyId, credentials.secretAccessKey())));
        if (sessionToken != null && !sessionToken.isBlank()) {
            secret.append(", SESSION_TOKEN ").append(literal(sessionToken));
        }
        return secret.append(", REGION ").append(literal(region))
                .append(", ENDPOINT ").append(literal(endpoint.getAuthority()))
                .append(", URL_STYLE 'path', USE_SSL ").append("https".equals(endpoint.getScheme()))
                .append(", SCOPE ").append(literal("s3://" + bucket + "/")).append(");\n").toString();
    }

    /**
     * The access key a request signs its S3 calls with: the one it names, or none. floci-duck holds no S3 credential of
     * its own for Floci; an empty key makes its S3 calls unsigned rather than falling back to one.
     */
    private static String signingKey(String accessKeyId) {
        return accessKeyId == null ? "" : accessKeyId;
    }

    /**
     * The secret a request's key signs with: its own; {@code test} for a key named without one, such as an account's
     * 12-digit id, which any client of an account signs with when IAM is off; and none for no key.
     */
    private static String signingSecret(String accessKeyId, String secretAccessKey) {
        if (accessKeyId == null || accessKeyId.isEmpty()) {
            return "";
        }
        return secretAccessKey == null || secretAccessKey.isEmpty() ? "test" : secretAccessKey;
    }

    /**
     * {@code value} as a DuckDB string literal. This and {@link #escapeLiteral} are the one place a value Floci writes
     * into floci-duck's SQL as a string is escaped; a location goes through {@link DuckLocations} first.
     */
    public static String literal(String value) {
        return "'" + escapeLiteral(value) + "'";
    }

    /** {@code value} as it is written between the quotes of a DuckDB string literal: each single quote doubled. */
    public static String escapeLiteral(String value) {
        return value.replace("'", "''");
    }

    // ── internals ─────────────────────────────────────────────────────────────

    private Map<String, Object> buildBaseBody(String sql, String setupDdl, String accessKeyId, String secretAccessKey,
                                              List<String> statementTypes) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sql", sql);
        if (setupDdl != null && !setupDdl.isBlank()) {
            body.put("setup_sql", setupDdl);
        }
        body.put("s3_endpoint", containerEndpoint.baseUrl());
        body.put("s3_region", callerRegion.get());
        // A 12-digit access key flows through AccountResolver and selects the
        // matching account partition for any S3 read/write the SQL performs. A
        // request naming no key sends empty ones, so its S3 calls are unsigned.
        body.put("s3_access_key", signingKey(accessKeyId));
        body.put("s3_secret_key", signingSecret(accessKeyId, secretAccessKey));
        body.put("s3_url_style", "path");
        if (statementTypes != null && !statementTypes.isEmpty()) {
            body.put("allowed_statement_types", statementTypes);
        }
        body.put("allowed_prefixes", READ_PREFIXES);
        return body;
    }

    /**
     * Sends {@code body} to floci-duck. Neither the body, which carries the request's S3 credentials, nor the bearer
     * token is ever logged or put in an error. floci-duck's own error can quote the setup SQL, whose temporary secrets
     * name the credentials, so {@code secrets} are taken out of it before it becomes this error's message.
     */
    private String post(String url, Map<String, Object> body, String operation, String... secrets) {
        try {
            String json = mapper.writeValueAsString(body);
            HttpRequest.Builder request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json));
            duckManager.token().ifPresent(token -> request.header("Authorization", "Bearer " + token));
            HttpResponse<String> response = httpClient.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new RuntimeException("floci-duck " + operation + " returned HTTP "
                        + response.statusCode() + ": " + redacted(response.body(), secrets));
            }
            return response.body();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Failed to call floci-duck " + operation + ": " + e.getMessage(), e);
        }
    }

    /** {@code text} with each of {@code secrets} that is set replaced, as it is and as a SQL literal holds it. */
    static String redacted(String text, String... secrets) {
        String result = text == null ? "" : text;
        for (String secret : secrets) {
            if (secret != null && !secret.isBlank() && !"test".equals(secret)) {
                result = result.replace(secret.replace("'", "''"), "[redacted]").replace(secret, "[redacted]");
            }
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> parseQueryRows(String responseBody, String... secrets) {
        try {
            JsonNode root = mapper.readTree(responseBody);
            if (!"success".equals(JsonNodes.asText(root.path("status")))) {
                throw new RuntimeException("floci-duck query error: "
                        + redacted(JsonNodes.asText(root.path("message")), secrets));
            }
            JsonNode rowsNode = root.path("rows");
            if (rowsNode.isMissingNode() || rowsNode.isNull()) {
                return List.of();
            }
            List<Map<String, Object>> rows = new ArrayList<>();
            for (JsonNode row : rowsNode) {
                rows.add((Map<String, Object>) mapper.treeToValue(row, Map.class));
            }
            return rows;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse floci-duck query response: " + e.getMessage(), e);
        }
    }
}
