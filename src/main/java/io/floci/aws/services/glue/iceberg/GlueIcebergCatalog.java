package io.floci.aws.services.glue.iceberg;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.glue.GlueCatalogService;
import io.floci.aws.services.glue.GlueResourceType;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Table;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.PutObjectOptions;
import io.floci.aws.services.s3tables.S3TablesResourceType;
import io.floci.aws.services.s3tables.S3TablesService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Iceberg REST catalog AWS Glue serves at {@code /iceberg}. The catalog a request names decides where its
 * namespaces and tables live ({@link IcebergCatalogStore}): the caller's default catalog ({@code :} or its account id)
 * is Floci's Glue Data Catalog, whose tables are Glue tables with {@code table_type} {@code ICEBERG}; a table bucket
 * federated from Amazon S3 Tables ({@code s3tablescatalog:<bucket>}, or {@code <account>:s3tablescatalog:<bucket>}, the
 * colons standing for the slashes of its Glue catalog id) keeps them in S3 Tables. A commit checks its requirements,
 * applies its updates, writes the next metadata file beside the last one, and has the store move the table's current
 * metadata file to it, refused when the table changed since the commit's base was read; so Spark's {@code GlueCatalog},
 * Athena and S3 Tables readers see each commit.
 *
 * <p>The operations are the twelve AWS lists for the endpoint; Glue supports single-level namespaces only. Amazon S3
 * Tables' own endpoint ({@link S3TablesIcebergCatalog}) serves a table bucket through the overloads taking a store.
 *
 * <p>The overloads taking a catalog, on a table bucket, first check that whom Athena asks for may have S3 Tables do
 * what the request does ({@link IcebergMetadataAccess#requireS3Tables}).
 */
@ApplicationScoped
public class GlueIcebergCatalog {

    private static final Logger LOG = Logger.getLogger(GlueIcebergCatalog.class);

    static final String DEFAULT_CATALOG = ":";
    private static final String GET_OBJECT = "s3:GetObject";
    private static final String PUT_OBJECT = "s3:PutObject";
    static final String SINGLE_LEVEL_NAMESPACES = "AWS Glue supports single-level namespaces only";
    private static final Pattern METADATA_VERSION = Pattern.compile("^(\\d+)-.*\\.metadata\\.json$");
    private static final Pattern ACCOUNT_QUALIFIER = Pattern.compile("^(\\d{12}):(.+)$");
    /**
     * The REST routes both this endpoint and Amazon S3 Tables' own ({@link S3TablesIcebergCatalog}) answer, as
     * {@code GetConfig}'s {@code endpoints} names them.
     */
    private static final List<String> SHARED_ENDPOINTS = List.of(
            "GET /v1/{prefix}/namespaces",
            "POST /v1/{prefix}/namespaces",
            "GET /v1/{prefix}/namespaces/{namespace}",
            "DELETE /v1/{prefix}/namespaces/{namespace}",
            "GET /v1/{prefix}/namespaces/{namespace}/tables",
            "POST /v1/{prefix}/namespaces/{namespace}/tables",
            "GET /v1/{prefix}/namespaces/{namespace}/tables/{table}",
            "HEAD /v1/{prefix}/namespaces/{namespace}/tables/{table}",
            "POST /v1/{prefix}/namespaces/{namespace}/tables/{table}",
            "DELETE /v1/{prefix}/namespaces/{namespace}/tables/{table}");
    private static final List<String> ENDPOINTS = endpoints("POST /v1/{prefix}/namespaces/{namespace}/properties");
    /** The operations of S3 Tables that more than one request here is. */
    private static final String GET_NAMESPACE = "GetNamespace";
    private static final String CREATE_TABLE = "CreateTable";

    private final GlueIcebergStore glueStore;
    private final GlueCatalogService catalogs;
    private final S3TablesService s3Tables;
    private final S3Service s3;
    private final RegionResolver regionResolver;
    private final ObjectMapper mapper;
    private final IcebergMetadataAccess metadataAccess;
    private final Clock clock;

    @Inject
    public GlueIcebergCatalog(GlueService glue, S3Service s3, RegionResolver regionResolver, ObjectMapper mapper,
                              GlueCatalogService catalogs, S3TablesService s3Tables,
                              IcebergMetadataAccess metadataAccess) {
        this(glue, s3, regionResolver, mapper, catalogs, s3Tables, metadataAccess, Clock.systemUTC());
    }

    GlueIcebergCatalog(GlueService glue, S3Service s3, RegionResolver regionResolver, ObjectMapper mapper,
                       GlueCatalogService catalogs, S3TablesService s3Tables, IcebergMetadataAccess metadataAccess,
                       Clock clock) {
        this.glueStore = new GlueIcebergStore(glue);
        this.catalogs = catalogs;
        this.s3Tables = s3Tables;
        this.s3 = s3;
        this.regionResolver = regionResolver;
        this.mapper = mapper;
        this.metadataAccess = metadataAccess;
        this.clock = clock;
    }

    // ─── GetConfig ────────────────────────────────────────────────────────────────

    /**
     * The catalog's configuration: the path prefix of the catalog {@code warehouse} names (the default catalog when it
     * names none, or a federated S3 Tables catalog such as {@code <account>:s3tablescatalog/<bucket>}), and the routes
     * served.
     */
    ObjectNode config(String warehouse) {
        String catalog = warehouse == null || warehouse.isBlank() ? DEFAULT_CATALOG : warehouse;
        String prefix;
        if (isDefault(catalog)) {
            prefix = catalog;
        } else {
            GlueCatalogService.FederatedBucket bucket = requireFederatedBucket(catalog);
            requireS3Tables(bucket, "GetTableBucket", null, null);
            prefix = bucket.catalogId().replace('/', ':');
        }
        ObjectNode config = mapper.createObjectNode();
        config.putObject("defaults");
        config.putObject("overrides").put("prefix", "catalogs/" + prefix);
        ArrayNode endpoints = config.putArray("endpoints");
        ENDPOINTS.forEach(endpoints::add);
        return config;
    }

    /** The routes both Iceberg endpoints answer, followed by an endpoint's {@code own}. */
    static List<String> endpoints(String... own) {
        List<String> endpoints = new ArrayList<>(SHARED_ENDPOINTS);
        endpoints.addAll(List.of(own));
        return List.copyOf(endpoints);
    }

    // ─── Namespaces ───────────────────────────────────────────────────────────────

    public ObjectNode listNamespaces(String catalog, String parent) {
        return listNamespaces(store(catalog, "ListNamespaces", null, null), SINGLE_LEVEL_NAMESPACES, parent);
    }

    /**
     * Lists the namespaces of {@code store}; {@code singleLevelOnly} is how the endpoint refuses a namespace of more
     * than one level, as each overload taking a store names it.
     */
    ObjectNode listNamespaces(IcebergCatalogStore store, String singleLevelOnly, String parent) {
        ObjectNode result = mapper.createObjectNode();
        ArrayNode namespaces = result.putArray("namespaces");
        if (parent != null && !parent.isBlank()) {
            // Namespaces have one level, so nothing sits beneath one.
            store.namespaceProperties(namespace(parent, singleLevelOnly));
            return result;
        }
        for (String namespace : store.namespaces()) {
            namespaces.addArray().add(namespace);
        }
        return result;
    }

    public ObjectNode createNamespace(String catalog, JsonNode request) {
        requireBody(request);
        return createNamespace(store(catalog, "CreateNamespace", JsonNodes.asText(request.path("namespace").path(0)),
                null), SINGLE_LEVEL_NAMESPACES, request);
    }

    ObjectNode createNamespace(IcebergCatalogStore store, String singleLevelOnly, JsonNode request) {
        requireBody(request);
        JsonNode levels = request.path("namespace");
        if (!levels.isArray() || levels.size() != 1) {
            throw IcebergRestException.badRequest(singleLevelOnly);
        }
        if (levels.get(0).isNull()) {
            // Iceberg's Namespace takes no null level.
            throw IcebergRestException.badRequest("Cannot create a namespace with a null level");
        }
        String namespace = namespace(JsonNodes.asText(levels.get(0)), singleLevelOnly);
        if (namespace.isEmpty()) {
            // The name of a Glue database and of an S3 Tables namespace has at least one character.
            throw IcebergRestException.badRequest("Cannot create a namespace with an empty level");
        }
        store.createNamespace(namespace, strings(request.path("properties")));
        ObjectNode result = mapper.createObjectNode();
        result.putArray("namespace").add(namespace);
        result.set("properties", mapper.valueToTree(store.namespaceProperties(namespace)));
        return result;
    }

    public ObjectNode loadNamespace(String catalog, String namespace) {
        return loadNamespace(store(catalog, GET_NAMESPACE, namespace, null), SINGLE_LEVEL_NAMESPACES, namespace);
    }

    ObjectNode loadNamespace(IcebergCatalogStore store, String singleLevelOnly, String namespace) {
        String name = namespace(namespace, singleLevelOnly);
        Map<String, String> properties = store.namespaceProperties(name);
        ObjectNode result = mapper.createObjectNode();
        result.putArray("namespace").add(name);
        result.set("properties", mapper.valueToTree(properties));
        return result;
    }

    /** Checks that {@code store} holds the namespace: {@code NoSuchNamespaceException} when it does not. */
    void namespaceExists(IcebergCatalogStore store, String singleLevelOnly, String namespace) {
        store.namespaceProperties(namespace(namespace, singleLevelOnly));
    }

    ObjectNode updateNamespaceProperties(String catalog, String namespace, JsonNode request) {
        requireBody(request);
        IcebergCatalogStore store = store(catalog, GET_NAMESPACE, namespace, null);
        List<String> removals = new ArrayList<>();
        request.path("removals").forEach(key -> removals.add(JsonNodes.asText(key)));
        IcebergCatalogStore.PropertyChanges changes = store.updateNamespaceProperties(
                namespace(namespace, SINGLE_LEVEL_NAMESPACES), removals, strings(request.path("updates")));
        ObjectNode result = mapper.createObjectNode();
        result.set("removed", mapper.valueToTree(changes.removed()));
        result.set("missing", mapper.valueToTree(changes.missing()));
        result.set("updated", mapper.valueToTree(changes.updated()));
        return result;
    }

    void dropNamespace(String catalog, String namespace) {
        dropNamespace(store(catalog, "DeleteNamespace", namespace, null), SINGLE_LEVEL_NAMESPACES, namespace);
    }

    void dropNamespace(IcebergCatalogStore store, String singleLevelOnly, String namespace) {
        store.dropNamespace(namespace(namespace, singleLevelOnly));
    }

    // ─── Tables ───────────────────────────────────────────────────────────────────

    public ObjectNode listTables(String catalog, String namespace) {
        return listTables(store(catalog, "ListTables", namespace, null), SINGLE_LEVEL_NAMESPACES, namespace);
    }

    ObjectNode listTables(IcebergCatalogStore store, String singleLevelOnly, String namespace) {
        String name = namespace(namespace, singleLevelOnly);
        ObjectNode result = mapper.createObjectNode();
        ArrayNode identifiers = result.putArray("identifiers");
        for (String table : store.tables(name)) {
            ObjectNode identifier = identifiers.addObject();
            identifier.putArray("namespace").add(name);
            identifier.put("name", table);
        }
        return result;
    }

    /**
     * Creates a table from a {@code CreateTableRequest}, or, with {@code stage-create}, answers the metadata it would
     * have without committing it: the commit that follows, required to find no table ({@code assert-create}), does. A
     * store that decides where tables live (S3 Tables) holds the table, empty, from here on.
     */
    public ObjectNode createTable(String catalog, String namespace, JsonNode request) {
        requireBody(request);
        return createTable(store(catalog, CREATE_TABLE, namespace, JsonNodes.asText(request.path("name"))),
                SINGLE_LEVEL_NAMESPACES, namespace, request);
    }

    ObjectNode createTable(IcebergCatalogStore store, String singleLevelOnly, String namespace, JsonNode request) {
        requireBody(request);
        String ns = namespace(namespace, singleLevelOnly);
        String name = JsonNodes.asText(request.path("name"));
        if (name.isBlank()) {
            throw IcebergRestException.badRequest("Table name is required");
        }
        // Iceberg validates a CreateTableRequest before the catalog looks at its namespace or tables.
        IcebergTableMetadata.validateCreate(request);
        store.namespaceProperties(ns);
        String requested = request.hasNonNull("location") ? JsonNodes.asText(request.get("location")) : null;
        Optional<IcebergCatalogStore.StoredTable> existing = store.table(ns, name);
        boolean reserved = existing.isPresent() && store.managesLocations()
                && existing.get().metadataLocation() == null;
        if (existing.isPresent() && !reserved) {
            throw IcebergRestException.alreadyExists("Table already exists: " + ns + "." + name);
        }
        if (reserved && requested != null) {
            throw IcebergRestException.badRequest("S3 Tables decides where a table lives: a create names no location");
        }
        // Checked before a store that decides locations creates the table, so a bad request leaves nothing behind.
        ObjectNode metadata = IcebergTableMetadata.forCreate(request, requested == null ? "s3://placeholder" : requested,
                clock.millis());
        boolean reservedHere = !reserved && store.managesLocations();
        String location = reserved ? existing.get().location() : store.locationForNewTable(ns, name, requested);
        metadata.put("location", location);
        ObjectNode result = mapper.createObjectNode();
        if (JsonNodes.asBoolean(request.path("stage-create"), false)) {
            result.set("metadata", metadata);
            result.putObject("config");
            return result;
        }
        String metadataLocation = null;
        try {
            metadataLocation = writeMetadata(store, metadata, 0);
            store.create(ns, name, metadata, metadataLocation, reserved ? existing.get() : null);
        } catch (RuntimeException e) {
            if (metadataLocation != null) {
                deleteMetadata(metadataLocation);
            }
            if (reservedHere) {
                dropEmptyReservation(store, ns, name);
            }
            throw e;
        }
        result.put("metadata-location", metadataLocation);
        result.set("metadata", metadata);
        result.putObject("config");
        return result;
    }

    public ObjectNode loadTable(String catalog, String namespace, String name, String snapshots) {
        return loadTable(store(catalog, "GetTableMetadataLocation", namespace, name), SINGLE_LEVEL_NAMESPACES,
                namespace, name, snapshots);
    }

    /**
     * Where the files of a table bucket's table are, empty for a table the catalog doesn't hold. It is asked of no
     * caller and told to none: Athena bounds what the query engine reaches in S3 with it, and S3 decides each request
     * the engine makes there.
     */
    public Optional<String> tableLocation(String catalog, String namespace, String name) {
        return federatedBucket(catalog).flatMap(bucket -> {
            try {
                return tableBucketStore(bucket).table(namespace, name).map(IcebergCatalogStore.StoredTable::location);
            } catch (IcebergRestException e) {
                LOG.debugv("No table {0}.{1} in {2}: {3}", namespace, name, bucket.bucketArn(), e.getMessage());
                return Optional.empty();
            }
        });
    }

    ObjectNode loadTable(IcebergCatalogStore store, String singleLevelOnly, String namespace, String name,
                         String snapshots) {
        String ns = namespace(namespace, singleLevelOnly);
        String metadataLocation = requireIcebergTable(store, ns, name).metadataLocation();
        ObjectNode metadata = readMetadata(store, metadataLocation);
        if ("refs".equals(snapshots)) {
            metadata.set("snapshots", referencedSnapshots(metadata));
        }
        ObjectNode result = mapper.createObjectNode();
        result.put("metadata-location", metadataLocation);
        result.set("metadata", metadata);
        result.putObject("config");
        return result;
    }

    void tableExists(String catalog, String namespace, String name) {
        tableExists(store(catalog, "GetTable", namespace, name), SINGLE_LEVEL_NAMESPACES, namespace, name);
    }

    void tableExists(IcebergCatalogStore store, String singleLevelOnly, String namespace, String name) {
        requireIcebergTable(store, namespace(namespace, singleLevelOnly), name);
    }

    /**
     * Applies a {@code CommitTableRequest}: checks its requirements against the table's current metadata, applies its
     * updates, writes the next metadata file and has the store make it current, refused
     * ({@code CommitFailedException}) when the table changed since. A commit requiring {@code assert-create} creates
     * the table.
     */
    public ObjectNode commitTable(String catalog, String namespace, String name, JsonNode request) {
        requireBody(request);
        IcebergCatalogStore store = store(catalog, "UpdateTableMetadataLocation", namespace, name);
        if (creates(request)) {
            store = store(catalog, CREATE_TABLE, namespace, name);
        }
        return commitTable(store, SINGLE_LEVEL_NAMESPACES, null, namespace, name, request);
    }

    /** Whether a commit creates its table: it requires that there is none. */
    private static boolean creates(JsonNode request) {
        for (JsonNode requirement : request.path("requirements")) {
            if ("assert-create".equals(JsonNodes.asText(requirement.path("type")))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Commits to a table of {@code store}; {@code createRefused}, when not null, is how the endpoint refuses a commit
     * that would create a table the store does not hold, so only a create makes one there.
     */
    ObjectNode commitTable(IcebergCatalogStore store, String singleLevelOnly, String createRefused, String namespace,
                           String name, JsonNode request) {
        requireBody(request);
        String ns = namespace(namespace, singleLevelOnly);
        store.namespaceProperties(ns);
        Optional<IcebergCatalogStore.StoredTable> existing = store.table(ns, name);
        boolean creating = creates(request);
        if (creating && existing.isEmpty() && createRefused != null) {
            throw IcebergRestException.badRequest(createRefused);
        }
        if (existing.isPresent() && !existing.get().iceberg()) {
            throw IcebergRestException.badRequest("Table " + ns + "." + name + " is not an Iceberg table");
        }
        IcebergCatalogStore.StoredTable current = existing.filter(table -> table.metadataLocation() != null)
                .orElse(null);
        if (current == null && !creating) {
            throw IcebergRestException.noSuchTable(ns, name);
        }
        ObjectNode base = current == null ? null : readMetadata(store, current.metadataLocation());
        IcebergTableMetadata.check(base, request.path("requirements"));
        long now = clock.millis();
        ObjectNode metadata = base == null ? IcebergTableMetadata.empty(now) : base.deepCopy();
        IcebergTableMetadata.apply(metadata, request.path("updates"), now);
        IcebergCatalogStore.StoredTable reserved = current == null ? existing.orElse(null) : null;
        boolean reservedHere = base == null && reserved == null && store.managesLocations();
        if (base == null) {
            reserved = placeNewTable(store, ns, name, metadata, reserved);
        } else if (store.managesLocations()) {
            // S3 Tables decided where the table lives; no commit moves it.
            requireManagedLocation(metadata, current.location(), ns, name);
        }
        if (base != null) {
            metadata.withArray("metadata-log").addObject()
                    .put("timestamp-ms", JsonNodes.asLong(base.path("last-updated-ms"), 0L))
                    .put("metadata-file", current.metadataLocation());
        }
        String metadataLocation = null;
        try {
            metadataLocation = writeMetadata(store, metadata,
                    base == null ? 0 : metadataVersion(current.metadataLocation()) + 1);
            if (base == null) {
                store.create(ns, name, metadata, metadataLocation, reserved);
            } else {
                store.commit(ns, name, current, metadata, metadataLocation);
            }
        } catch (RuntimeException e) {
            // The metadata file names a commit that did not happen.
            if (metadataLocation != null) {
                deleteMetadata(metadataLocation);
            }
            if (reservedHere) {
                dropEmptyReservation(store, ns, name);
            }
            if (e instanceof IcebergRestException rest && "AlreadyExistsException".equals(rest.type())) {
                throw new IcebergRestException(409, "CommitFailedException",
                        "Table " + ns + "." + name + " was created concurrently");
            }
            throw e;
        }
        LOG.debugv("Committed Iceberg table {0}.{1} at {2}", ns, name, metadataLocation);
        ObjectNode result = mapper.createObjectNode();
        result.put("metadata-location", metadataLocation);
        result.set("metadata", metadata);
        return result;
    }

    /**
     * Drops the table. A Glue table's metadata and data files stay where they are, as Glue's DeleteTable leaves a
     * table's storage alone whether or not the client asked for a purge; an S3 Tables table's warehouse, its data and
     * metadata, goes with it, as S3 Tables' DeleteTable deletes it.
     */
    public void dropTable(String catalog, String namespace, String name) {
        dropTable(store(catalog, "DeleteTable", namespace, name), SINGLE_LEVEL_NAMESPACES, namespace, name);
    }

    void dropTable(IcebergCatalogStore store, String singleLevelOnly, String namespace, String name) {
        String ns = namespace(namespace, singleLevelOnly);
        store.namespaceProperties(ns);
        IcebergCatalogStore.StoredTable table = store.table(ns, name)
                .orElseThrow(() -> IcebergRestException.noSuchTable(ns, name));
        if (!table.iceberg()) {
            throw IcebergRestException.noSuchTable(ns, name);
        }
        store.drop(ns, name);
    }

    // ─── Helpers ──────────────────────────────────────────────────────────────────

    /**
     * The store of the catalog a request's path names. A table bucket's is given only to a request whose
     * {@code operation}, as S3 Tables names it, on {@code namespace} and {@code name}, null for none, is allowed
     * ({@link #requireS3Tables}).
     */
    private IcebergCatalogStore store(String catalog, String operation, String namespace, String name) {
        if (isDefault(catalog)) {
            return glueStore;
        }
        GlueCatalogService.FederatedBucket bucket = requireFederatedBucket(catalog);
        requireS3Tables(bucket, operation, namespace, name);
        return tableBucketStore(bucket);
    }

    private S3TablesIcebergStore tableBucketStore(GlueCatalogService.FederatedBucket bucket) {
        return new S3TablesIcebergStore(s3Tables, bucket.bucketArn(), regionResolver.getRegion(), false);
    }

    /**
     * Refuses {@code operation} on {@code bucket} to a caller Athena asks it for who may not have S3 Tables and Glue do
     * it.
     */
    private void requireS3Tables(GlueCatalogService.FederatedBucket bucket, String operation, String namespace,
                                 String name) {
        metadataAccess.requireS3Tables(operation, namespace, name,
                type -> resourceArn(bucket, type, namespace, name));
    }

    /**
     * The ARN of what a request on {@code bucket} names, as {@code type}: S3 Tables' table bucket or table, or Glue's
     * database or table, whose names the catalog's path is a part of
     * ({@code table/s3tablescatalog/<bucket>/<namespace>/<table>}). A table the bucket doesn't hold is any of its
     * tables, as S3 Tables has not given it an ID yet.
     */
    private String resourceArn(GlueCatalogService.FederatedBucket bucket, String type, String namespace, String name) {
        String region = regionResolver.getRegion();
        String catalogPath = bucket.catalogId().split(":", 2)[1] + "/";
        return switch (type) {
            case "TableBucket" -> bucket.bucketArn();
            case "Table" -> s3Tables.tableArn(bucket.bucketArn(), namespace, name, region)
                    .orElse(bucket.bucketArn() + S3TablesResourceType.TABLE.prefix() + "*");
            case "database" -> regionResolver.buildArn("glue", region,
                    GlueResourceType.DATABASE.resource(catalogPath + GlueService.normalizeName(namespace)));
            case "table" -> regionResolver.buildArn("glue", region, GlueResourceType.TABLE.resource(catalogPath
                    + GlueService.normalizeName(namespace) + "/" + GlueService.normalizeName(name)));
            default -> throw new IllegalStateException("A request to an S3 Tables catalog names no " + type);
        };
    }

    private GlueCatalogService.FederatedBucket requireFederatedBucket(String catalog) {
        return federatedBucket(catalog).orElseThrow(() -> unsupported(catalog));
    }

    private boolean isDefault(String catalog) {
        return DEFAULT_CATALOG.equals(catalog) || regionResolver.getAccountId().equals(catalog);
    }

    /**
     * The table bucket a catalog names, as a request's path does ({@code [<account>:]s3tablescatalog:<bucket>}) or a
     * warehouse does ({@code [<account>:]s3tablescatalog/<bucket>}); empty for any other catalog.
     */
    private Optional<GlueCatalogService.FederatedBucket> federatedBucket(String catalog) {
        if (catalogs == null || catalog == null) {
            return Optional.empty();
        }
        Matcher qualified = ACCOUNT_QUALIFIER.matcher(catalog);
        String account = qualified.matches() ? qualified.group(1) + ":" : "";
        String path = (qualified.matches() ? qualified.group(2) : catalog).replace(':', '/');
        try {
            return catalogs.federatedTableBucket(account + path, regionResolver.getRegion());
        } catch (AwsException e) {
            // Another account's catalog is not found here; any other failure is the caller's to see.
            if ("EntityNotFoundException".equals(e.getErrorCode())) {
                return Optional.empty();
            }
            throw e;
        }
    }

    private static IcebergRestException unsupported(String catalog) {
        return IcebergRestException.badRequest("Catalog " + catalog + " is not supported: use the caller's default "
                + "catalog (':' or its account id) or a table bucket of its federated S3 Tables catalog "
                + "(s3tablescatalog:<bucket>)");
    }

    /**
     * Gives a table a commit creates its location: S3 Tables decides it, holding the table from here on if a staged
     * create has not already, and refuses another; elsewhere the commit's own location stands, or the namespace's
     * default. Answers the empty table S3 Tables holds, if any.
     */
    private IcebergCatalogStore.StoredTable placeNewTable(IcebergCatalogStore store, String ns, String name,
                                                          ObjectNode metadata, IcebergCatalogStore.StoredTable reserved) {
        if (!store.managesLocations()) {
            if (!metadata.hasNonNull("location")) {
                metadata.put("location", store.locationForNewTable(ns, name, null));
            }
            return reserved;
        }
        if (reserved != null) {
            requireManagedLocation(metadata, reserved.location(), ns, name);
            metadata.put("location", reserved.location());
            return reserved;
        }
        if (metadata.hasNonNull("location")) {
            // Checked before S3 Tables creates the table, so a refused commit leaves nothing behind.
            throw IcebergRestException.badRequest("S3 Tables decides where a table lives: a commit that creates "
                    + ns + "." + name + " names no location of its own; stage the create first");
        }
        metadata.put("location", store.locationForNewTable(ns, name, null));
        return store.table(ns, name).orElse(null);
    }

    /** Refuses metadata whose location is not the one S3 Tables gave the table. */
    private static void requireManagedLocation(ObjectNode metadata, String location, String ns, String name) {
        if (metadata.hasNonNull("location")
                && !IcebergGlueTables.stripTrailingSlash(JsonNodes.asText(metadata.get("location"))).equals(location)) {
            throw IcebergRestException.badRequest("S3 Tables decides where a table lives: " + ns + "." + name
                    + " lives at " + location);
        }
    }

    /**
     * Drops a table this request had S3 Tables create, once the request failed before anything was committed to it,
     * so it does not stay behind empty; a failure to is logged, since the request's error matters more.
     */
    private void dropEmptyReservation(IcebergCatalogStore store, String ns, String name) {
        try {
            if (store.table(ns, name).filter(table -> table.metadataLocation() == null).isPresent()) {
                store.drop(ns, name);
            }
        } catch (RuntimeException e) {
            LOG.warnv("Could not drop the empty table {0}.{1} a failed create left: {2}", ns, name, e.getMessage());
        }
    }

    /** Refuses a request that has no body, which binds as null. */
    static void requireBody(JsonNode request) {
        if (request == null) {
            throw IcebergRestException.badRequest("A request body is required");
        }
    }

    /**
     * The namespace a path segment or a request body names, refused with {@code singleLevelOnly} when it has more
     * than one level (a {@code 0x1F} separator).
     */
    static String namespace(String segment, String singleLevelOnly) {
        if (segment.indexOf('\u001f') >= 0) {
            throw IcebergRestException.badRequest(singleLevelOnly + ": " + segment);
        }
        return segment;
    }

    private static IcebergCatalogStore.StoredTable requireIcebergTable(IcebergCatalogStore store, String namespace,
                                                                       String name) {
        store.namespaceProperties(namespace);
        return store.table(namespace, name)
                .filter(table -> table.iceberg() && table.metadataLocation() != null)
                .orElseThrow(() -> IcebergRestException.noSuchTable(namespace, name));
    }

    private static Map<String, String> strings(JsonNode object) {
        Map<String, String> values = new LinkedHashMap<>();
        object.properties().iterator().forEachRemaining(entry -> values.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        return values;
    }

    /** The table's metadata file, read as the request's caller; S3 Tables reads the files of its own tables. */
    private ObjectNode readMetadata(IcebergCatalogStore store, String metadataLocation) {
        if (!store.managesLocations()) {
            IcebergGlueTables.S3Location location = s3Location(metadataLocation);
            metadataAccess.require(store.caller(), GET_OBJECT, location.bucket(), location.key());
        }
        try {
            return (ObjectNode) IcebergGlueTables.readMetadata(s3, mapper, metadataLocation, store.caller());
        } catch (IllegalArgumentException e) {
            throw IcebergRestException.badRequest(e.getMessage());
        } catch (AwsException e) {
            throw refused(e) ? IcebergRestException.refused(e)
                    : IcebergRestException.badRequest("Cannot read table metadata " + metadataLocation + ": "
                    + e.getMessage());
        } catch (IOException | ClassCastException | JacksonException e) {
            throw IcebergRestException.badRequest("Cannot read table metadata " + metadataLocation + ": "
                    + e.getMessage());
        }
    }

    /**
     * Writes the metadata as the table's {@code version}-th metadata file, as the request's caller, and answers its
     * location; S3 Tables writes the files of its own tables.
     */
    private String writeMetadata(IcebergCatalogStore store, ObjectNode metadata, int version) {
        String fileName = String.format("%05d-%s.metadata.json", version, UUID.randomUUID());
        String metadataLocation = JsonNodes.asText(metadata.path("location")) + "/metadata/" + fileName;
        IcebergGlueTables.S3Location location = s3Location(metadataLocation);
        if (!store.managesLocations()) {
            metadataAccess.require(store.caller(), PUT_OBJECT, location.bucket(), location.key());
        }
        try {
            s3.putObject(location.bucket(), location.key(),
                    mapper.writeValueAsString(metadata).getBytes(StandardCharsets.UTF_8), "application/json", null,
                    new PutObjectOptions().withCallerSession(store.caller()));
        } catch (AwsException e) {
            throw refused(e) ? IcebergRestException.refused(e)
                    : IcebergRestException.badRequest("Cannot write table metadata " + metadataLocation + ": "
                    + e.getMessage());
        } catch (JacksonException e) {
            throw new IcebergRestException(500, "ServiceFailureException", "Cannot serialize table metadata: "
                    + e.getMessage());
        }
        return metadataLocation;
    }

    /** Whether S3 refused the caller, as it does one who may not use an object's AWS KMS key. */
    private static boolean refused(AwsException e) {
        return e.getHttpStatus() == 403;
    }

    /** Removes a metadata file a failed commit wrote; a failure to is logged, since the commit's error matters more. */
    private void deleteMetadata(String metadataLocation) {
        IcebergGlueTables.S3Location location = s3Location(metadataLocation);
        try {
            s3.deleteObject(location.bucket(), location.key());
        } catch (RuntimeException e) {
            LOG.warnv("Could not remove metadata file {0} of a failed commit: {1}", metadataLocation, e.getMessage());
        }
    }

    /** The version a metadata file's name starts with ({@code 00003-<uuid>.metadata.json}); -1 for another name. */
    static int metadataVersion(String metadataLocation) {
        String fileName = metadataLocation.substring(metadataLocation.lastIndexOf('/') + 1);
        Matcher matcher = METADATA_VERSION.matcher(fileName);
        return matcher.matches() ? Integer.parseInt(matcher.group(1)) : -1;
    }

    private ArrayNode referencedSnapshots(ObjectNode metadata) {
        List<Long> referenced = new ArrayList<>();
        metadata.path("refs").forEach(ref -> referenced.add(JsonNodes.asLong(ref.path("snapshot-id"), 0L)));
        ArrayNode kept = mapper.createArrayNode();
        for (JsonNode snapshot : metadata.path("snapshots")) {
            if (referenced.contains(JsonNodes.asLong(snapshot.path("snapshot-id"), 0L))) {
                kept.add(snapshot);
            }
        }
        return kept;
    }

    private static IcebergGlueTables.S3Location s3Location(String location) {
        try {
            return IcebergGlueTables.s3Location(location);
        } catch (IllegalArgumentException e) {
            throw IcebergRestException.badRequest(e.getMessage());
        }
    }
}
