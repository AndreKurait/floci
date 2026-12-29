package io.floci.aws.services.athena;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.services.floci.duck.DuckLocations;
import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.GlueTableResolver;
import io.floci.aws.services.glue.S3TablesCatalogAccess;
import io.floci.aws.services.glue.iceberg.GlueIcebergCatalog;
import io.floci.aws.services.glue.iceberg.GlueIcebergTokens;
import io.floci.aws.services.glue.iceberg.IcebergRestException;
import io.floci.aws.services.glue.iceberg.IcebergSchemas;
import io.floci.aws.services.glue.model.Table;
import io.floci.aws.services.s3.S3Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Athena's statements on Iceberg tables, run against AWS Glue's Iceberg REST catalog the way Athena manages Iceberg
 * tables: {@code CREATE TABLE ... TBLPROPERTIES ('table_type'='ICEBERG')} creates one, {@code INSERT INTO},
 * {@code UPDATE}, {@code DELETE FROM} and {@code MERGE INTO} write one through the query engine attached to that
 * catalog, and {@code VACUUM} expires its old snapshots and removes the files nothing references any more.
 */
@ApplicationScoped
public class AthenaIcebergStatements {

    private static final Logger LOG = Logger.getLogger(AthenaIcebergStatements.class);

    /** The name the query engine attaches Glue's Iceberg REST catalog under. */
    static final String CATALOG_ALIAS = "glue_iceberg";

    /** The table properties Athena allows on an Iceberg table, {@code table_type} aside. */
    private static final Set<String> TABLE_PROPERTIES = Set.of("format", "write_compression",
            "optimize_rewrite_data_file_threshold", "optimize_rewrite_delete_file_threshold",
            "vacuum_min_snapshots_to_keep", "vacuum_max_snapshot_age_seconds", "vacuum_max_metadata_files_to_keep",
            "write_data_path_enabled");
    private static final String MIN_SNAPSHOTS_TO_KEEP = "vacuum_min_snapshots_to_keep";
    private static final String MAX_SNAPSHOT_AGE_SECONDS = "vacuum_max_snapshot_age_seconds";
    private static final String MAX_METADATA_FILES_TO_KEEP = "vacuum_max_metadata_files_to_keep";
    private static final long DEFAULT_MIN_SNAPSHOTS_TO_KEEP = 1;
    private static final long DEFAULT_MAX_SNAPSHOT_AGE_SECONDS = 432_000;
    private static final long DEFAULT_MAX_METADATA_FILES_TO_KEEP = 100;
    /** Athena creates Iceberg v2 tables. */
    private static final String FORMAT_VERSION = "2";
    private static final String DEFAULT_CATALOG = ":";
    private static final String DEFAULT_DATA_CATALOG = "awsdatacatalog";
    /** How long the query engine's catalog token lives at most; it is revoked as soon as the statement ends. */
    private static final Duration TOKEN_LIFETIME = Duration.ofHours(1);
    private static final Pattern DML = Pattern.compile("^(?:INSERT\\s+INTO|MERGE\\s+INTO|DELETE\\s+FROM|UPDATE)\\s+",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern S3_URI = Pattern.compile("^s3[an]?://([^/]+)/(.*)$");
    private static final String S3_TABLES_CATALOG_NAME = "s3tablescatalog";
    private static final Pattern S3_TABLES_CATALOG = Pattern.compile("(?i)^s3tablescatalog/([a-z0-9][a-z0-9-]*)$");

    private final GlueIcebergCatalog catalog;
    private final GlueService glue;
    private final S3Service s3;
    private final GlueIcebergTokens tokens;
    private final ContainerReachableEndpoint containerEndpoint;
    private final FlociDuckClient duck;
    private final RegionResolver regionResolver;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final Map<String, ReentrantReadWriteLock> tableLocks = new ConcurrentHashMap<>();

    @Inject
    public AthenaIcebergStatements(GlueIcebergCatalog catalog, GlueService glue, S3Service s3,
                                   GlueIcebergTokens tokens, ContainerReachableEndpoint containerEndpoint,
                                   FlociDuckClient duck, RegionResolver regionResolver, ObjectMapper mapper) {
        this(catalog, glue, s3, tokens, containerEndpoint, duck, regionResolver, mapper, Clock.systemUTC());
    }

    AthenaIcebergStatements(GlueIcebergCatalog catalog, GlueService glue, S3Service s3, GlueIcebergTokens tokens,
                            ContainerReachableEndpoint containerEndpoint, FlociDuckClient duck,
                            RegionResolver regionResolver, ObjectMapper mapper, Clock clock) {
        this.catalog = catalog;
        this.glue = glue;
        this.s3 = s3;
        this.tokens = tokens;
        this.containerEndpoint = containerEndpoint;
        this.duck = duck;
        this.regionResolver = regionResolver;
        this.mapper = mapper;
        this.clock = clock;
    }

    // ─── CREATE TABLE ─────────────────────────────────────────────────────────────

    /**
     * Creates the Iceberg table {@code create} describes in {@code database} of the default catalog, with no data,
     * writing its metadata file with {@code access}.
     */
    void createTable(String database, AthenaHiveDdl.CreateIcebergTable create, CallerAccess access) {
        asCaller(access, () -> {
            createTable(DEFAULT_CATALOG, database, create);
            return null;
        });
    }

    /** What {@code call} answers, asked of the catalog as {@code access}'s caller, or as the account without one. */
    private static <T> T asCaller(CallerAccess access, Supplier<T> call) {
        return access == null ? call.get() : access.asCaller(call);
    }

    /**
     * Creates the Iceberg table {@code create} describes in {@code database} of {@code restCatalog}, the catalog as
     * Glue's Iceberg REST endpoint names it: the default catalog, or a table bucket of the federated S3 Tables catalog
     * ({@code s3tablescatalog:<bucket>}), where S3 Tables decides the table's location.
     */
    void createTable(String restCatalog, String database, AthenaHiveDdl.CreateIcebergTable create) {
        if (!DEFAULT_CATALOG.equals(restCatalog) && create.location() != null) {
            throw invalid("S3 Tables manage their own storage locations: a CREATE TABLE in an S3 Tables catalog names "
                    + "no LOCATION");
        }
        String table = create.ref().table();
        if (DEFAULT_CATALOG.equals(restCatalog) && create.ifNotExists() && findTable(database, table) != null) {
            return;
        }
        Map<String, String> properties = new HashMap<>();
        create.properties().forEach((key, value) -> {
            String name = key.toLowerCase(Locale.ROOT);
            if (!TABLE_PROPERTIES.contains(name)) {
                throw invalid("Unsupported table property key: " + key + ". Athena allows only a predefined list "
                        + "of table properties on an Iceberg table");
            }
            properties.put(name, value);
        });
        String format = properties.get("format");
        if (format != null && !format.equalsIgnoreCase("parquet")) {
            throw invalid("Floci writes Iceberg data files as Parquet only, not " + format);
        }
        properties.put("format-version", FORMAT_VERSION);
        ObjectNode request;
        try {
            request = IcebergSchemas.createTableRequest(table, create.columns(), create.partitioning(),
                    create.location(), properties);
        } catch (IllegalArgumentException e) {
            throw invalid(e.getMessage());
        }
        try {
            catalog.createTable(restCatalog, database, request);
        } catch (IcebergRestException e) {
            if (create.ifNotExists() && "AlreadyExistsException".equals(e.type())) {
                return;
            }
            throw invalid(e.getMessage());
        }
    }

    // ─── DROP TABLE ───────────────────────────────────────────────────────────────

    /**
     * Deletes a dropped Iceberg table's files, everything under its location, as Athena does for a table it treats
     * as managed; only from a bucket of the calling account.
     */
    void purge(Table table) {
        purge(table, null);
    }

    /**
     * As {@link #purge(Table)}, reaching the files with {@code access}: under IAM enforcement a caller who may not list
     * the table's folder has nothing deleted, and a file the caller may not delete stays.
     */
    void purge(Table table, CallerAccess access) {
        TableLocation location = TableLocation.of(table.getStorageDescriptor() != null
                ? table.getStorageDescriptor().getLocation() : null);
        if (location != null && location.ownedBy(s3, regionResolver.getAccountId())
                && (access == null || access.mayList(location.bucket(), location.prefix()))) {
            location.forEachObject(s3, object -> {
                if (access == null || access.mayDelete(location.bucket(), object.getKey())) {
                    s3.deleteObject(location.bucket(), object.getKey());
                }
            });
        }
    }

    // ─── S3 Tables catalogs ───────────────────────────────────────────────────────

    /**
     * The table bucket an Athena catalog name ({@code s3tablescatalog/<bucket>}) names, or null for any other catalog:
     * Athena queries a table bucket integrated with the Glue Data Catalog under that name.
     */
    static String s3TablesBucket(String catalogName) {
        if (catalogName == null) {
            return null;
        }
        Matcher matcher = S3_TABLES_CATALOG.matcher(catalogName);
        return matcher.matches() ? matcher.group(1).toLowerCase(Locale.ROOT) : null;
    }

    /** The catalog Glue's Iceberg REST endpoint answers for a table bucket of the caller's federated S3 Tables catalog. */
    static String restCatalog(String bucket) {
        return S3_TABLES_CATALOG_NAME + ":" + bucket;
    }

    /** {@code CREATE DATABASE} in an S3 Tables catalog: a namespace of its table bucket, made as {@code access}'s caller. */
    void createNamespace(String bucket, String name, boolean ifNotExists, CallerAccess access) {
        try {
            asCaller(access, () -> catalog.createNamespace(restCatalog(bucket), mapper.createObjectNode()
                    .set("namespace", mapper.createArrayNode().add(name))));
        } catch (IcebergRestException e) {
            if (ifNotExists && "AlreadyExistsException".equals(e.type())) {
                return;
            }
            throw invalid(e.getMessage());
        }
    }

    /**
     * {@code CREATE TABLE} in an S3 Tables catalog, as {@code access}'s caller: an Iceberg table of the table bucket's
     * namespace {@code namespace}.
     */
    void createS3Table(String bucket, String namespace, AthenaHiveDdl.CreateIcebergTable create,
                       CallerAccess access) {
        asCaller(access, () -> {
            createTable(restCatalog(bucket), namespace, create);
            return null;
        });
    }

    /** {@code DROP TABLE} in an S3 Tables catalog, as {@code access}'s caller: S3 Tables deletes the table, data and all. */
    void dropS3Table(String bucket, String namespace, String table, boolean ifExists, CallerAccess access) {
        try {
            asCaller(access, () -> {
                catalog.dropTable(restCatalog(bucket), namespace, table);
                return null;
            });
        } catch (IcebergRestException e) {
            if (ifExists && ("NoSuchTableException".equals(e.type()) || "NoSuchNamespaceException".equals(e.type()))) {
                return;
            }
            throw invalid(e.getMessage());
        }
    }

    /**
     * The query engine's attachments of the S3 Tables catalogs a query reads or writes: its context catalog, when that
     * is one, and every {@code "s3tablescatalog/<bucket>"} it names. Each is attached under its own name, through Glue's
     * Iceberg REST endpoint with the warehouse {@code <account>:s3tablescatalog/<bucket>}, so the query runs as written;
     * with a context catalog whose namespace exists, the search path resolves unqualified names in it. A query that
     * reads {@code information_schema.columns} also describes every table of those catalogs first: the engine knows
     * the columns of an Iceberg table only once a statement has bound it, and lists a placeholder column until then.
     * The token goes once the query ends. {@code locations} are where the files of the tables the query may name in
     * those catalogs are, but of one whose data Lake Formation grants the caller nothing on, {@code vended} those of
     * them the registered role reads for the caller, with its ARN, and {@code written} where those of the one it
     * changes are, null when it changes none there; all are for the caller's session, so there are none with IAM
     * enforcement off.
     */
    record S3TablesAttachment(String attachSql, String searchPathSql, String token, List<String> locations,
                              Map<String, String> vended, String written) {
    }

    /** A table of a table bucket's namespace. */
    private record S3TableName(String bucket, String namespace, String table) {
    }

    /**
     * The attachments {@code query} needs, or null when it names no S3 Tables catalog, for the caller whose access key
     * is {@code callerKey}, null with IAM enforcement off. What the catalog is asked here, and by the engine with the
     * token, is asked as that caller.
     */
    S3TablesAttachment s3TablesAttachment(String query, String contextCatalog, String contextDatabase,
                                          String callerKey) {
        Set<String> buckets = new LinkedHashSet<>();
        String contextBucket = s3TablesBucket(contextCatalog);
        if (contextBucket != null) {
            buckets.add(contextBucket);
        }
        // A catalog only a comment or a string literal holds is no reference.
        List<List<String>> references = GlueViewDdlBuilder.references(query);
        for (List<String> name : references) {
            String bucket = name.size() > 1 ? s3TablesBucket(name.getFirst()) : null;
            if (bucket != null) {
                buckets.add(bucket);
            }
        }
        if (buckets.isEmpty()) {
            return null;
        }
        String accountId = regionResolver.getAccountId();
        // Asked first, so that a catalog that refuses the caller leaves no token behind.
        StringBuilder describes = new StringBuilder();
        if (listsColumns(references)) {
            for (String bucket : buckets) {
                describes.append(asCaller(callerKey, () -> describeTables(bucket)));
            }
        }
        String searchPath = contextBucket == null
                || !asCaller(callerKey, () -> hasNamespace(contextBucket, contextDatabase)) ? ""
                : "SET search_path = " + literal(GlueViewDdlBuilder.quote(S3_TABLES_CATALOG_NAME + "/" + contextBucket)
                + "." + GlueViewDdlBuilder.quote(contextDatabase) + ",memory.main") + ";\n";
        Set<String> locations = new LinkedHashSet<>();
        Map<String, String> vended = new HashMap<>();
        String written = null;
        if (callerKey != null) {
            WrittenName target = writtenName(query);
            List<S3TableName> targets = target == null ? List.of()
                    : s3Tables(target.parts(), contextBucket, contextDatabase);
            written = targets.isEmpty() ? null : location(targets.getLast()).orElse(null);
            for (List<String> name : references) {
                for (S3TableName table : s3Tables(name, contextBucket, contextDatabase)) {
                    String location = location(table).orElse(null);
                    if (location == null) {
                        continue;
                    }
                    // The files of the table a statement changes are its caller's to read and write.
                    S3TablesCatalogAccess.Reader reader = location.equals(written) ? S3TablesCatalogAccess.Reader.CALLER
                            : asCaller(callerKey, () -> catalog.tableReader(restCatalog(table.bucket()),
                                    table.namespace(), table.table()));
                    if (reader.allowed()) {
                        locations.add(location);
                    }
                    if (reader.roleArn() != null) {
                        vended.put(location, reader.roleArn());
                    }
                }
            }
        }
        String token = tokens.mint(accountId, regionResolver.getRegion(), TOKEN_LIFETIME, callerKey);
        StringBuilder attachSql = new StringBuilder("INSTALL iceberg; LOAD iceberg;\n");
        for (String bucket : buckets) {
            attachSql.append(attach(accountId + ":" + S3_TABLES_CATALOG_NAME + "/" + bucket,
                    GlueViewDdlBuilder.quote(S3_TABLES_CATALOG_NAME + "/" + bucket), token));
        }
        return new S3TablesAttachment(attachSql.append(describes).toString(), searchPath, token,
                List.copyOf(locations), Map.copyOf(vended), written);
    }

    /** What {@code call} answers, asked of the catalog as the caller of {@code callerKey}, or as the account without one. */
    private <T> T asCaller(String callerKey, Supplier<T> call) {
        return callerKey == null ? call.get() : RequestScopes.callForwarded(regionResolver.getAccountId(),
                regionResolver.getRegion(), callerKey, AthenaService.ATHENA_PRINCIPAL, call);
    }

    /**
     * The tables of S3 Tables catalogs that {@code name} may stand for, a name's parts in lower case: one that names
     * the catalog its own table, and any other, in a context catalog, its first part as a table of the context's
     * namespace and, last, its first two as a namespace and its table. A column's name follows its table's, and a
     * metadata table's ({@code "t$files"}) starts with it.
     */
    private static List<S3TableName> s3Tables(List<String> name, String contextBucket, String contextDatabase) {
        String bucket = name.size() > 2 ? s3TablesBucket(name.getFirst()) : null;
        if (bucket != null) {
            return List.of(s3Table(bucket, name.get(1), name.get(2)));
        }
        if (contextBucket == null || name.size() > 2 && DEFAULT_DATA_CATALOG.equals(name.getFirst())) {
            return List.of();
        }
        S3TableName inContext = s3Table(contextBucket, contextDatabase, name.getFirst());
        return name.size() == 1 ? List.of(inContext)
                : List.of(inContext, s3Table(contextBucket, name.getFirst(), name.get(1)));
    }

    private static S3TableName s3Table(String bucket, String namespace, String table) {
        int metadata = table.indexOf('$');
        return new S3TableName(bucket, namespace, metadata < 0 ? table : table.substring(0, metadata));
    }

    private Optional<String> location(S3TableName table) {
        return catalog.tableLocation(restCatalog(table.bucket()), table.namespace(), table.table());
    }

    /** Whether a query reads {@code information_schema.columns}, of the context catalog or of one it names. */
    private static boolean listsColumns(List<List<String>> references) {
        for (List<String> name : references) {
            int schema = name.indexOf("information_schema");
            if (schema >= 0 && schema + 1 < name.size() && name.get(schema + 1).equals("columns")) {
                return true;
            }
        }
        return false;
    }

    /**
     * A {@code DESCRIBE} of every table of the table bucket, which has the engine load each table's columns. The
     * engine stops at the first statement that fails, so only a table the catalog loads here is described: a bucket
     * or namespace the catalog cannot list, or a table whose metadata it cannot read, gets none, and the engine
     * answers for it as it does any other query.
     */
    private String describeTables(String bucket) {
        String restCatalog = restCatalog(bucket);
        StringBuilder describes = new StringBuilder();
        for (String namespace : listed(bucket, () -> catalog.listNamespaces(restCatalog, null).path("namespaces"))) {
            for (String table : listed(bucket, () -> catalog.listTables(restCatalog, namespace).path("identifiers"))) {
                try {
                    catalog.loadTable(restCatalog, namespace, table, null);
                } catch (IcebergRestException e) {
                    LOG.debugv("Not describing table {0}.{1} of table bucket {2}: {3}", namespace, table, bucket,
                            e.getMessage());
                    continue;
                }
                describes.append("DESCRIBE ")
                        .append(GlueViewDdlBuilder.quote(S3_TABLES_CATALOG_NAME + "/" + bucket)).append('.')
                        .append(GlueViewDdlBuilder.quote(namespace)).append('.')
                        .append(GlueViewDdlBuilder.quote(table)).append(";\n");
            }
        }
        return describes.toString();
    }

    /** The names of a catalog listing, namespaces or table identifiers, or none when the catalog refuses it. */
    private static List<String> listed(String bucket, Supplier<JsonNode> listing) {
        List<String> names = new ArrayList<>();
        try {
            for (JsonNode entry : listing.get()) {
                names.add(JsonNodes.asText(entry.isArray() ? entry.path(0) : entry.path("name")));
            }
        } catch (IcebergRestException e) {
            LOG.debugv("Not describing tables of table bucket {0}: {1}", bucket, e.getMessage());
        }
        return names;
    }

    /**
     * Whether the table bucket has the namespace: the engine refuses a search path naming one it does not, and a query
     * whose context database is the {@code default} Athena gives one naming none still runs on the names it qualifies.
     */
    private boolean hasNamespace(String bucket, String namespace) {
        try {
            catalog.loadNamespace(restCatalog(bucket), namespace);
            return true;
        } catch (IcebergRestException e) {
            if ("NoSuchNamespaceException".equals(e.type())) {
                return false;
            }
            throw e;
        }
    }

    /**
     * The query engine's attachment of Glue's Iceberg REST endpoint, as {@code alias}, for the catalog
     * {@code warehouse} names, with a catalog token, its S3 reads and writes going through the engine's own credentials.
     */
    private String attach(String warehouse, String alias, String token) {
        return "ATTACH " + literal(warehouse) + " AS " + alias + " (TYPE iceberg, ENDPOINT "
                + literal(containerEndpoint.baseUrl() + "/iceberg") + ", AUTHORIZATION_TYPE 'oauth2', TOKEN "
                + literal(token) + ", ACCESS_DELEGATION_MODE 'none');\n";
    }

    /** Gives up the catalog token of an S3 Tables attachment once its query has ended. */
    void finished(S3TablesAttachment attachment) {
        tokens.revoke(attachment.token());
    }

    // ─── INSERT / UPDATE / DELETE / MERGE ─────────────────────────────────────────

    /**
     * A data-changing statement whose target is an Iceberg table, rewritten to write that table through the query
     * engine's attachment of Glue's Iceberg REST catalog: the setup SQL that attaches it with a catalog token for the
     * calling account and Region, and the table's write lock it holds, both given up once the statement ends.
     * {@code location} is where the table's files are written: its location, or its metadata's when it has none.
     */
    record IcebergWrite(String query, String setupSql, String token, Lock lock, String location) {
    }

    /**
     * {@code query} rewritten to write its Iceberg target through the attached catalog, or null when it is not an
     * {@code INSERT INTO}, {@code UPDATE}, {@code DELETE FROM} or {@code MERGE INTO} of an Iceberg table of the
     * default catalog; a target named without a database is in {@code contextDatabase}.
     */
    IcebergWrite write(String query, String contextDatabase) {
        return write(query, AthenaService.DEFAULT_CATALOG, contextDatabase, null);
    }

    /**
     * As {@link #write(String, String)}, in the context catalog {@code contextCatalog}: in an S3 Tables catalog, only a
     * target naming the default catalog ({@code awsdatacatalog.db.t}) is one, a name giving none being the context's.
     * The catalog reads and writes the table's metadata files as the caller whose access key is {@code callerKey},
     * null with IAM enforcement off.
     */
    IcebergWrite write(String query, String contextCatalog, String contextDatabase, String callerKey) {
        Target target = target(query);
        if (target == null || s3TablesBucket(contextCatalog) != null && !target.catalogNamed()) {
            return null;
        }
        String database = target.database() != null ? target.database() : contextDatabase;
        Table table = findTable(database, target.table());
        if (!GlueTableResolver.isIcebergTable(table)) {
            return null;
        }
        String accountId = regionResolver.getAccountId();
        // Held, shared with other writes, until the statement ends, so VACUUM leaves the files it stages alone.
        Lock lock = tableLock(database, target.table()).readLock();
        lock.lock();
        String token = tokens.mint(accountId, regionResolver.getRegion(), TOKEN_LIFETIME, callerKey);
        String setup = "INSTALL iceberg; LOAD iceberg;\n" + attach(accountId, CATALOG_ALIAS, token);
        String rewritten = query.substring(0, target.start()) + CATALOG_ALIAS + "."
                + GlueViewDdlBuilder.quote(database) + "." + GlueViewDdlBuilder.quote(target.table())
                + query.substring(target.end());
        String location = table.getStorageDescriptor() != null && table.getStorageDescriptor().getLocation() != null
                ? table.getStorageDescriptor().getLocation() : GlueTableResolver.icebergMetadataLocation(table);
        return new IcebergWrite(rewritten, setup, token, lock, location);
    }

    /** Gives up the catalog token and the table lock of a write once its statement has ended, on its thread. */
    void finished(IcebergWrite write) {
        try {
            tokens.revoke(write.token());
        } finally {
            write.lock().unlock();
        }
    }

    /**
     * The lock between Floci's own writes to a table, which share it, and {@code VACUUM}'s file sweep, which takes
     * it alone: a file a running write staged is not yet referenced by any snapshot, and a short
     * {@code vacuum_max_snapshot_age_seconds} would otherwise let the sweep delete it.
     */
    private ReentrantReadWriteLock tableLock(String database, String table) {
        return tableLocks.computeIfAbsent(regionResolver.getAccountId() + "/" + regionResolver.getRegion() + "/"
                + database + "/" + table, key -> new ReentrantReadWriteLock());
    }

    /** The table a statement writes, whether its name gives its catalog, and where its name sits in the statement. */
    record Target(String database, String table, boolean catalogNamed, int start, int end) {
    }

    /**
     * The table an {@code INSERT INTO}, {@code UPDATE}, {@code DELETE FROM} or {@code MERGE INTO} writes:
     * {@code t}, {@code db.t} or {@code awsdatacatalog.db.t}, each part bare or double-quoted. Null for any other
     * statement, or one writing another catalog's table.
     */
    static Target target(String query) {
        WrittenName name = writtenName(query);
        if (name == null) {
            return null;
        }
        List<String> parts = name.parts();
        return switch (parts.size()) {
            case 1 -> new Target(null, parts.get(0), false, name.start(), name.end());
            case 2 -> new Target(parts.get(0), parts.get(1), false, name.start(), name.end());
            case 3 -> DEFAULT_DATA_CATALOG.equals(parts.get(0))
                    ? new Target(parts.get(1), parts.get(2), true, name.start(), name.end()) : null;
            default -> null;
        };
    }

    /** The name of the table a statement changes, its parts in lower case, and where it sits in the statement. */
    private record WrittenName(List<String> parts, int start, int end) {
    }

    /** The name in an {@code INSERT INTO}, {@code UPDATE}, {@code DELETE FROM} or {@code MERGE INTO}, or null. */
    private static WrittenName writtenName(String query) {
        int start = TrinoSqlCompatibility.skipSpaceAndComments(query, 0);
        Matcher dml = DML.matcher(query).region(start, query.length());
        if (!dml.lookingAt()) {
            return null;
        }
        List<String> parts = new ArrayList<>();
        int i = dml.end();
        int nameStart = i;
        int nameEnd;
        while (true) {
            int partEnd = TrinoSqlCompatibility.identifierEnd(query, i);
            if (partEnd == i) {
                return null;
            }
            String part = query.charAt(i) == '"'
                    ? query.substring(i + 1, partEnd - 1).replace("\"\"", "\"")
                    : query.substring(i, partEnd);
            parts.add(part.toLowerCase(Locale.ROOT));
            nameEnd = partEnd;
            int next = skipSpaces(query, partEnd);
            if (next < query.length() && query.charAt(next) == '.') {
                i = skipSpaces(query, next + 1);
            } else {
                break;
            }
        }
        return new WrittenName(List.copyOf(parts), nameStart, nameEnd);
    }

    private static int skipSpaces(String query, int i) {
        while (i < query.length() && Character.isWhitespace(query.charAt(i))) {
            i++;
        }
        return i;
    }

    // ─── VACUUM ───────────────────────────────────────────────────────────────────

    /**
     * Runs {@code VACUUM} on the Iceberg table {@code ref} names, a table without a database being in
     * {@code contextDatabase}: expires the snapshots older than {@code vacuum_max_snapshot_age_seconds} beyond the
     * newest {@code vacuum_min_snapshots_to_keep} of each branch, then removes the table's metadata files beyond the
     * newest {@code vacuum_max_metadata_files_to_keep}, and every file under its location that no snapshot left
     * references and that is older than that age, orphans included. Files are deleted only from a bucket of the
     * calling account; elsewhere they stay, as Athena's VACUUM succeeds without deleting files it may not delete.
     * While one of Floci's own writes to the table runs, the files stay for the next {@code VACUUM}.
     */
    /**
     * How a statement Floci runs itself reaches a table's files in S3: the catalog's read and write of an Iceberg
     * table's metadata file, for its {@code CREATE TABLE} and {@code VACUUM}, the query engine's read of that metadata,
     * the listing of the table's location, and the deletes of its files, for {@code VACUUM}, {@code DROP
     * TABLE} of an Iceberg table and {@code MSCK REPAIR TABLE}. Null for the account, whose reads nothing checks and
     * whose listings and deletes all go ahead; under IAM enforcement, its caller's, as {@code AthenaService} builds it.
     */
    interface CallerAccess {
        /** What {@code call} answers, asked of Glue's Iceberg catalog as the caller. */
        <T> T asCaller(Supplier<T> call);

        /** The query engine's rows for {@code sql} after {@code setup}, reading the table at {@code location}. */
        List<Map<String, Object>> query(String sql, String setup, String location);

        /** Whether the caller may list the table's folder at {@code prefix} of {@code bucket}. */
        boolean mayList(String bucket, String prefix);

        /** Whether the caller may delete {@code key} of {@code bucket}. */
        boolean mayDelete(String bucket, String key);
    }

    void vacuum(AthenaHiveDdl.TableRef ref, String contextDatabase) {
        vacuum(ref, contextDatabase, null);
    }

    /**
     * As {@link #vacuum(AthenaHiveDdl.TableRef, String)}, reaching the table's files with {@code access}: a file the
     * caller may not delete stays, as Athena's VACUUM leaves what it may not delete.
     */
    void vacuum(AthenaHiveDdl.TableRef ref, String contextDatabase, CallerAccess access) {
        String database = ref.database() != null ? ref.database() : contextDatabase;
        Table table = findTable(database, ref.table());
        if (table == null) {
            throw new AwsException("InvalidRequestException", "Table " + database + "." + ref.table()
                    + " does not exist", 400);
        }
        if (!GlueTableResolver.isIcebergTable(table)) {
            throw invalid("VACUUM is supported only for Apache Iceberg tables");
        }
        ObjectNode loaded = asCaller(access, () -> loadTable(database, ref.table()));
        JsonNode metadata = loaded.path("metadata");
        JsonNode properties = metadata.path("properties");
        long now = clock.millis();
        long cutoff = now - Duration.ofSeconds(longProperty(properties, MAX_SNAPSHOT_AGE_SECONDS,
                DEFAULT_MAX_SNAPSHOT_AGE_SECONDS)).toMillis();
        long minSnapshots = longProperty(properties, MIN_SNAPSHOTS_TO_KEEP, DEFAULT_MIN_SNAPSHOTS_TO_KEEP);
        long metadataFilesToKeep = longProperty(properties, MAX_METADATA_FILES_TO_KEEP,
                DEFAULT_MAX_METADATA_FILES_TO_KEEP);

        Set<Long> retained = retainedSnapshots(metadata, cutoff, minSnapshots);
        List<Long> expired = new ArrayList<>();
        for (JsonNode snapshot : metadata.path("snapshots")) {
            long id = JsonNodes.asLong(snapshot.path("snapshot-id"), 0L);
            if (!retained.contains(id)) {
                expired.add(id);
            }
        }
        if (!expired.isEmpty()) {
            JsonNode current = metadata;
            loaded = asCaller(access, () -> commitExpiry(database, ref.table(), current, expired));
            metadata = loaded.path("metadata");
        }
        Lock sweep = tableLock(database, ref.table()).writeLock();
        if (!sweep.tryLock()) {
            // A write to the table is running; its staged files stay, and the next VACUUM sweeps.
            return;
        }
        try {
            removeUnreferencedFiles(JsonNodes.asText(loaded.path("metadata-location")), metadata, cutoff,
                    metadataFilesToKeep, access);
        } finally {
            sweep.unlock();
        }
    }

    /**
     * The snapshots {@code VACUUM} keeps, as Iceberg's snapshot expiration keeps them: each tag's snapshot; on each
     * branch, the ancestors of its head while they are among its newest {@code minSnapshots} or newer than
     * {@code cutoff}; and any other snapshot newer than {@code cutoff}.
     */
    static Set<Long> retainedSnapshots(JsonNode metadata, long cutoff, long minSnapshots) {
        Map<Long, JsonNode> snapshots = new HashMap<>();
        for (JsonNode snapshot : metadata.path("snapshots")) {
            snapshots.put(JsonNodes.asLong(snapshot.path("snapshot-id"), 0L), snapshot);
        }
        Map<String, JsonNode> refs = new HashMap<>();
        metadata.path("refs").properties().forEach(entry -> refs.put(entry.getKey(), entry.getValue()));
        if (refs.isEmpty() && metadata.hasNonNull("current-snapshot-id")
                && JsonNodes.asLong(metadata.path("current-snapshot-id"), 0L) != -1) {
            refs.put("main", JsonNodeFactory.instance.objectNode()
                    .put("snapshot-id", JsonNodes.asLong(metadata.path("current-snapshot-id"), 0L)).put("type", "branch"));
        }
        Set<Long> retained = new HashSet<>();
        for (JsonNode ref : refs.values()) {
            long head = JsonNodes.asLong(ref.path("snapshot-id"), 0L);
            if ("tag".equals(JsonNodes.asText(ref.path("type")))) {
                retained.add(head);
                continue;
            }
            JsonNode snapshot = snapshots.get(head);
            for (long kept = 0; snapshot != null; kept++) {
                if (kept >= minSnapshots && JsonNodes.asLong(snapshot.path("timestamp-ms"), 0L) < cutoff) {
                    break;
                }
                retained.add(JsonNodes.asLong(snapshot.path("snapshot-id"), 0L));
                snapshot = snapshot.hasNonNull("parent-snapshot-id")
                        ? snapshots.get(JsonNodes.asLong(snapshot.path("parent-snapshot-id"), 0L)) : null;
            }
        }
        snapshots.forEach((id, snapshot) -> {
            if (JsonNodes.asLong(snapshot.path("timestamp-ms"), 0L) >= cutoff) {
                retained.add(id);
            }
        });
        return retained;
    }

    private ObjectNode commitExpiry(String database, String table, JsonNode metadata, List<Long> expired) {
        ObjectNode commit = mapper.createObjectNode();
        ArrayNode requirements = commit.putArray("requirements");
        requirements.addObject().put("type", "assert-table-uuid").put("uuid", JsonNodes.asText(metadata.path("table-uuid")));
        ObjectNode main = requirements.addObject().put("type", "assert-ref-snapshot-id").put("ref", "main");
        JsonNode mainRef = metadata.path("refs").path("main");
        if (mainRef.hasNonNull("snapshot-id")) {
            main.put("snapshot-id", JsonNodes.asLong(mainRef.path("snapshot-id"), 0L));
        } else {
            main.putNull("snapshot-id");
        }
        ArrayNode ids = commit.putArray("updates").addObject().put("action", "remove-snapshots")
                .putArray("snapshot-ids");
        expired.forEach(ids::add);
        try {
            return catalog.commitTable(DEFAULT_CATALOG, database, table, commit);
        } catch (IcebergRestException e) {
            throw invalid(e.getMessage());
        }
    }

    /**
     * Deletes the files under the table's location nothing references any more: metadata files beyond the newest
     * {@code metadataFilesToKeep} before the current one, and any other file neither the metadata (its manifest
     * lists and statistics files) nor a retained snapshot reaches, once it is older than {@code cutoff}, which spares
     * the files of another engine's write still in flight, as on Athena; Floci's own writes hold the table's lock.
     */
    private void removeUnreferencedFiles(String metadataLocation, JsonNode metadata, long cutoff,
                                         long metadataFilesToKeep, CallerAccess access) {
        TableLocation location = TableLocation.of(JsonNodes.asText(metadata.path("location")));
        if (location == null || location.prefix().isEmpty() || !location.ownedBy(s3, regionResolver.getAccountId())
                || access != null && !access.mayList(location.bucket(), location.prefix())) {
            // Athena's VACUUM expects a table in a folder, not at a bucket's root, and deletes as the caller.
            return;
        }
        Set<String> referenced = new HashSet<>();
        addS3Uri(referenced, metadataLocation);
        List<String> previousMetadata = new ArrayList<>();
        metadata.path("metadata-log").forEach(entry -> previousMetadata.add(JsonNodes.asText(entry.path("metadata-file"))));
        Set<String> expiredMetadata = new HashSet<>();
        for (int i = 0; i < previousMetadata.size(); i++) {
            addS3Uri(i >= previousMetadata.size() - metadataFilesToKeep ? referenced : expiredMetadata,
                    previousMetadata.get(i));
        }
        List<Long> snapshotIds = new ArrayList<>();
        for (JsonNode snapshot : metadata.path("snapshots")) {
            snapshotIds.add(JsonNodes.asLong(snapshot.path("snapshot-id"), 0L));
            addS3Uri(referenced, JsonNodes.asText(snapshot.path("manifest-list"), null));
        }
        // Table and partition statistics files (Puffin and the like) the metadata still lists.
        for (String statistics : List.of("statistics", "partition-statistics")) {
            metadata.path(statistics).forEach(file -> addS3Uri(referenced, JsonNodes.asText(file.path("statistics-path"), null)));
        }
        referenced.addAll(filesOf(metadataLocation, snapshotIds, JsonNodes.asText(metadata.path("location")), access));
        Instant before = Instant.ofEpochMilli(cutoff);
        location.forEachObject(s3, object -> {
            String uri = "s3://" + location.bucket() + "/" + object.getKey();
            boolean expiredVersion = expiredMetadata.contains(uri);
            boolean old = object.getLastModified() != null && object.getLastModified().isBefore(before);
            if (!referenced.contains(uri) && (expiredVersion || old)
                    && (access == null || access.mayDelete(location.bucket(), object.getKey()))) {
                s3.deleteObject(location.bucket(), object.getKey());
            }
        });
    }

    /** The manifests and data and delete files each snapshot reaches, read by the query engine. */
    private Set<String> filesOf(String metadataLocation, List<Long> snapshotIds, String tableLocation,
                                CallerAccess access) {
        Set<String> files = new HashSet<>();
        if (snapshotIds.isEmpty()) {
            return files;
        }
        StringBuilder sql = new StringBuilder();
        for (Long id : snapshotIds) {
            if (!sql.isEmpty()) {
                sql.append("\nUNION\n");
            }
            sql.append("SELECT manifest_path, file_path FROM iceberg_metadata(")
                    .append(DuckLocations.literal(metadataLocation, "", "The Iceberg table's metadata_location"))
                    .append(", snapshot_from_id => ").append(id).append(")");
        }
        String setup = "INSTALL iceberg; LOAD iceberg;\n";
        List<Map<String, Object>> rows = access == null
                ? duck.query(sql.toString(), setup, regionResolver.getAccountId())
                : access.query(sql.toString(), setup, tableLocation);
        for (Map<String, Object> row : rows) {
            addS3Uri(files, row.get("manifest_path"));
            addS3Uri(files, row.get("file_path"));
        }
        return files;
    }

    private static void addS3Uri(Set<String> files, Object path) {
        if (path == null) {
            return;
        }
        Matcher uri = S3_URI.matcher(path.toString());
        // s3a:// and s3n:// name the same object as s3://.
        files.add(uri.matches() ? "s3://" + uri.group(1) + "/" + uri.group(2) : path.toString());
    }

    // ─── Helpers ──────────────────────────────────────────────────────────────────

    private ObjectNode loadTable(String database, String table) {
        try {
            return catalog.loadTable(DEFAULT_CATALOG, database, table, null);
        } catch (IcebergRestException e) {
            throw invalid(e.getMessage());
        }
    }

    private Table findTable(String database, String table) {
        try {
            return glue.getTable(database, table);
        } catch (AwsException e) {
            if ("EntityNotFoundException".equals(e.getErrorCode())) {
                return null;
            }
            throw e;
        }
    }

    private static long longProperty(JsonNode properties, String name, long fallback) {
        JsonNode value = properties.get(name);
        if (value == null || JsonNodes.asText(value).isBlank()) {
            return fallback;
        }
        try {
            long parsed = Long.parseLong(JsonNodes.asText(value).trim());
            if (parsed <= 0) {
                throw invalid("Table property " + name + " must be a positive number: " + JsonNodes.asText(value));
            }
            return parsed;
        } catch (NumberFormatException e) {
            throw invalid("Table property " + name + " must be a positive number: " + JsonNodes.asText(value));
        }
    }

    private static String literal(String value) {
        return FlociDuckClient.literal(value);
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidRequestException", message, 400);
    }
}
