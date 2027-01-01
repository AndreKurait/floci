package io.floci.aws.services.s3tables;

import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.common.SystemTags;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.StoredPolicyPrincipals;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.s3tables.model.Namespace;
import io.floci.aws.services.s3tables.model.S3Table;
import io.floci.aws.services.s3tables.model.TableBucket;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

@ApplicationScoped
public class S3TablesService implements Resettable, AccountPurgeable {
    private static final Logger LOG = Logger.getLogger(S3TablesService.class);
    private static final String BUCKET_PREFIX = S3TablesResourceType.BUCKET.prefix();
    private static final String TABLE_INFIX = S3TablesResourceType.TABLE.prefix();
    /** What a table's {@code warehouseLocation} puts before the name of the S3 bucket it is. */
    private static final String WAREHOUSE_SCHEME = "s3://";
    private static final String NAMESPACE_INFIX = S3TablesResourceType.NAMESPACE.prefix();
    private static final int LIST_PAGE_SIZE = 1000;
    private static final int MAX_LIST_PAGE_SIZE = 1000;
    private static final int MAX_CONTINUATION_TOKEN_LENGTH = 2048;
    private static final String SSE_AES256 = "AES256";
    /** What S3 Tables answers any other name of a key with (recorded by AWS's evaluation suite). */
    private static final String KEY_ARN_ONLY = "The specified KMS key ARN is invalid. Only key ARN format "
            + "'arn:<partition>:kms:<region>:<account-id>:key/<key-id>' is supported.";
    private static final int MAX_TAGS = 50;
    private static final int TAG_KEY_MAX = 128;
    private static final int TAG_VALUE_MAX = 256;
    private static final String RESERVED_TAG_PREFIX = "aws:";
    private static final List<String> TAG_KEY_RULES = SmithyValidationErrors.constraintSet(1, TAG_KEY_MAX, null, null);
    private static final List<String> TAG_VALUE_RULES = SmithyValidationErrors.constraintSet(0, TAG_VALUE_MAX, null, null);
    private static final Pattern TAG_KEY_CHARS = Pattern.compile("[\\p{L}\\p{N}\\p{Z}_.:/=+@-]*");
    private static final String TAGGED_BUCKET_NOT_FOUND = "The specified bucket does not exist.";
    private static final String TAGGED_TABLE_NOT_FOUND = "The specified table does not exist.";

    private final AccountAwareStorageBackend<TableBucket> store;
    private final RegionResolver regionResolver;
    private final S3Service s3Service;
    private final IcebergTableMetadataWriter icebergMetadata;
    private final S3TablesKeys keys;
    private StoredPolicyPrincipals policyPrincipals = StoredPolicyPrincipals.NONE;
    /**
     * The table whose data a warehouse holds, by the bucket's name. S3 asks for it while it holds a lock of the bucket,
     * which this service takes while it holds its own monitor, so it is read without that monitor.
     */
    private final Map<String, StoredResourceArns.DataHolder> tablesByWarehouse = new ConcurrentHashMap<>();

    @Inject
    void policyPrincipals(StoredPolicyPrincipals policyPrincipals) {
        this.policyPrincipals = policyPrincipals;
    }

    @Inject
    public S3TablesService(StorageFactory factory, RegionResolver regionResolver, S3Service s3Service,
                           IcebergTableMetadataWriter icebergMetadata, S3TablesKeys keys) {
        this.store = factory.create("s3tables", "s3tables.json", new TypeReference<Map<String, TableBucket>>() {});
        this.regionResolver = regionResolver;
        this.s3Service = s3Service;
        this.icebergMetadata = icebergMetadata;
        this.keys = keys;
        for (TableBucket bucket : AccountAwareStorageBackend.valuesInEveryAccount(store, key -> true)) {
            bucket.getNamespaces().values().stream().flatMap(namespace -> namespace.getTables().values().stream())
                    .forEach(table -> indexWarehouse(bucket, table));
        }
    }

    /** A reset clears the stored tables itself. */
    @Override
    public void clear() {
        tablesByWarehouse.clear();
    }

    @Override
    public void purgeAccount(String accountId) {
        tablesByWarehouse.values().removeIf(table -> accountId.equals(AwsArnUtils.parse(table.arn()).accountId()));
    }

    /** As the method below for nobody, whom IAM enforcement lets name no KMS key. */
    public TableBucket createTableBucket(String name, Object encryptionConfiguration,
                                         Object storageClassConfiguration, Map<String, String> tags, String region) {
        return createTableBucket(name, encryptionConfiguration, storageClassConfiguration, tags, region, null);
    }

    /** Creates a table bucket, {@code caller} using the KMS key its {@code encryptionConfiguration} names. */
    public synchronized TableBucket createTableBucket(String name, Object encryptionConfiguration,
                                         Object storageClassConfiguration, Map<String, String> tags, String region,
                                         Caller caller) {
        validateBucketName(name);
        if (encryptionConfiguration != null) {
            validateEncryption(encryptionConfiguration);
        }
        validateCreateTags(tags);
        String key = storageKey(region, name);
        String arn = bucketArn(region, name);
        if (findTableBucket(key, arn).isPresent()) {
            throw conflict("The table bucket " + name + " already exists.");
        }
        S3TablesKeys.keyOf(encryptionConfiguration)
                .ifPresent(kmsKey -> keys.requireDescribable("CreateTableBucket", caller, kmsKey, arn));
        TableBucket bucket = new TableBucket(name, arn, now(), regionResolver.getAccountId(),
                encryptionConfiguration, storageClassConfiguration(storageClassConfiguration), tags);
        bucket.setTableBucketId(newId());
        store.put(key, bucket);
        LOG.infov("Created S3 Tables bucket {0} in region {1}", name, region);
        return bucket;
    }

    public synchronized TableBucket getTableBucket(String tableBucketArn, String region) {
        String name = resourceName(tableBucketArn, BUCKET_PREFIX);
        String key = storageKey(region, name);
        TableBucket bucket = findTableBucket(key, tableBucketArn)
                .orElseThrow(() -> notFound("The table bucket does not exist."));
        if (!bucket.getArn().equals(tableBucketArn)) {
            throw notFound("The table bucket does not exist.");
        }
        return withIds(bucket);
    }

    public synchronized Object getTableBucketEncryption(String tableBucketArn, String region) {
        return bucketEncryption(getTableBucket(tableBucketArn, region));
    }

    /** As the method below for nobody, whom IAM enforcement lets name no KMS key. */
    public void putTableBucketEncryption(String tableBucketArn, Object encryptionConfiguration, String region) {
        putTableBucketEncryption(tableBucketArn, encryptionConfiguration, region, null);
    }

    /** Changes a table bucket's encryption, {@code caller} using the KMS key it names. */
    public synchronized void putTableBucketEncryption(String tableBucketArn, Object encryptionConfiguration,
                                                      String region, Caller caller) {
        validateEncryption(encryptionConfiguration);
        TableBucket bucket = getTableBucket(tableBucketArn, region);
        S3TablesKeys.keyOf(encryptionConfiguration).ifPresent(kmsKey ->
                keys.requireDescribable("PutTableBucketEncryption", caller, kmsKey, bucket.getArn()));
        setBucketEncryption(bucket, encryptionConfiguration, region);
    }

    /** Gives a table bucket the encryption back it had before a change is undone, null for none, asking for no key. */
    public synchronized void restoreTableBucketEncryption(String tableBucketArn, Object encryptionConfiguration,
                                                          String region) {
        setBucketEncryption(getTableBucket(tableBucketArn, region), encryptionConfiguration, region);
    }

    public synchronized void deleteTableBucketEncryption(String tableBucketArn, String region) {
        setBucketEncryption(getTableBucket(tableBucketArn, region), null, region);
    }

    private void validateEncryption(Object encryptionConfiguration) {
        if (!(encryptionConfiguration instanceof Map<?, ?> configuration)) {
            throw badRequest("encryptionConfiguration is required.");
        }
        Object algorithm = configuration.get("sseAlgorithm");
        if (!SSE_AES256.equals(algorithm) && !S3TablesKeys.SSE_KMS.equals(algorithm)) {
            throw badRequest("sseAlgorithm must be AES256 or aws:kms.");
        }
        if (S3TablesKeys.SSE_KMS.equals(algorithm) && !(configuration.get("kmsKeyArn") instanceof String keyArn
                && AwsArnUtils.isArnFor(keyArn, "kms", "key"))) {
            throw badRequest(KEY_ARN_ONLY);
        }
    }

    /**
     * Changes a bucket's default for new tables, first pinning the default its existing tables were created under,
     * and leaves the bucket as it was when the change cannot be saved.
     */
    private void setBucketEncryption(TableBucket bucket, Object encryptionConfiguration, String region) {
        Object previous = bucket.getEncryptionConfiguration();
        Object inherited = bucketEncryption(bucket);
        List<S3Table> pinned = new ArrayList<>();
        for (Namespace namespace : bucket.getNamespaces().values()) {
            for (S3Table table : namespace.getTables().values()) {
                if (table.getEncryptionConfiguration() == null) {
                    table.setEncryptionConfiguration(inherited);
                    pinned.add(table);
                }
            }
        }
        bucket.setEncryptionConfiguration(encryptionConfiguration);
        try {
            persist(bucket, region);
        } catch (RuntimeException e) {
            bucket.setEncryptionConfiguration(previous);
            for (S3Table table : pinned) {
                table.setEncryptionConfiguration(null);
            }
            throw e;
        }
    }

    private static Object bucketEncryption(TableBucket bucket) {
        Object configuration = bucket.getEncryptionConfiguration();
        return configuration == null ? Map.of("sseAlgorithm", SSE_AES256) : configuration;
    }

    /** A table's own encryption, or the default of the table bucket it was created in when it set none. */
    public synchronized Object getTableEncryption(String tableBucketArn, String namespaceName, String name,
                                                  String region) {
        TableBucket bucket = getTableBucket(tableBucketArn, region);
        return tableEncryption(bucket, getTable(bucket, namespaceName, name));
    }

    private static Object tableEncryption(TableBucket bucket, S3Table table) {
        Object configuration = table.getEncryptionConfiguration();
        return configuration == null ? bucketEncryption(bucket) : configuration;
    }

    public synchronized List<TableBucket> listTableBuckets(String prefix, String region) {
        return store.scan(key -> key.startsWith(region + "::")).stream()
                .filter(bucket -> prefix == null || bucket.getName().startsWith(prefix))
                .sorted(Comparator.comparing(TableBucket::getName))
                .map(this::withIds)
                .toList();
    }

    /** The {@code maxBuckets} table buckets after {@code continuationToken}, listed in name order. */
    public synchronized PaginatedResult<TableBucket> listTableBuckets(String prefix, Integer maxBuckets,
                                                                     String continuationToken, String region) {
        return paginateListing("maxBuckets", maxBuckets, () -> listTableBuckets(prefix, region),
                TableBucket::getName, continuationToken, listingScope("ListTableBuckets", region, null, prefix));
    }

    public synchronized void deleteTableBucket(String tableBucketArn, String region) {
        TableBucket bucket = getTableBucket(tableBucketArn, region);
        if (!bucket.getNamespaces().isEmpty()) {
            throw conflict("The table bucket is not empty.");
        }
        store.delete(storageKey(region, bucket.getName()));
        policyPrincipals.keep(bucket.getArn(), null);
    }

    public synchronized Map<String, String> getTableBucketStorageClass(String tableBucketArn, String region) {
        return storageClassConfiguration(getTableBucket(tableBucketArn, region).getStorageClassConfiguration());
    }

    public synchronized void putTableBucketMetricsConfiguration(String tableBucketArn, String region) {
        setTableBucketMetricsConfiguration(tableBucketArn, region, true);
    }

    public synchronized Map<String, String> getTableBucketMetricsConfiguration(String tableBucketArn, String region) {
        TableBucket bucket = getMetricsTableBucket(tableBucketArn, region);
        if (!bucket.isMetricsConfigurationEnabled()) {
            throw notFound("No such metric configuration exists");
        }
        return Map.of("tableBucketARN", bucket.getArn(), "id", "EntireBucket");
    }

    public synchronized void deleteTableBucketMetricsConfiguration(String tableBucketArn, String region) {
        setTableBucketMetricsConfiguration(tableBucketArn, region, false);
    }

    private void setTableBucketMetricsConfiguration(String tableBucketArn, String region, boolean enabled) {
        TableBucket bucket = getMetricsTableBucket(tableBucketArn, region);
        if (bucket.isMetricsConfigurationEnabled() == enabled) {
            return;
        }
        TableBucket replacement = bucket.withMetricsConfigurationEnabled(enabled);
        store.putAllAtomically(Map.of(storageKey(region, bucket.getName()), replacement));
    }

    public synchronized void putTableBucketStorageClass(String tableBucketArn, Object configuration, String region) {
        if (configuration == null) {
            throw badRequest("storageClassConfiguration is required.");
        }
        Map<String, String> replacement = storageClassConfiguration(configuration);
        TableBucket bucket = getTableBucket(tableBucketArn, region);
        Map<String, String> previousDefault = storageClassConfiguration(bucket.getStorageClassConfiguration());
        // Older snapshots did not settle a table's inherited class at creation.
        // Preserve that effective class before replacing the bucket's default.
        bucket.getNamespaces().values().forEach(namespace -> namespace.getTables().values().forEach(table -> {
            if (table.getStorageClassConfiguration() == null) {
                table.setStorageClassConfiguration(previousDefault);
            }
        }));
        bucket.setStorageClassConfiguration(replacement);
        persist(bucket, region);
    }

    public synchronized Namespace createNamespace(String tableBucketArn, List<String> namespace, String region) {
        String namespaceName = namespaceName(namespace);
        TableBucket bucket = getTableBucket(tableBucketArn, region);
        if (bucket.getNamespaces().containsKey(namespaceName)) {
            throw conflict("The namespace already exists.");
        }
        Namespace value = new Namespace(namespaceName, now());
        value.setNamespaceId(newId());
        value.setTableBucketId(bucket.getTableBucketId());
        value.setOwnerAccountId(regionResolver.getAccountId());
        bucket.getNamespaces().put(namespaceName, value);
        persist(bucket, region);
        return value;
    }

    /**
     * Keeps {@code principalArn} as who created the namespace, or its table {@code name} where that isn't null, through
     * the Data Catalog under Lake Formation's access control.
     */
    public synchronized void recordCatalogCreator(String tableBucketArn, String namespaceName, String name,
                                                  String principalArn, String region) {
        TableBucket bucket = getTableBucket(tableBucketArn, region);
        if (name == null) {
            getNamespace(bucket, namespaceName).setCatalogCreator(principalArn);
        } else {
            getTable(bucket, namespaceName, name).setCatalogCreator(principalArn);
        }
        persist(bucket, region);
    }

    /**
     * Whether {@link #recordCatalogCreator} keeps {@code principalArn} for the namespace, or for its table {@code name}
     * where that isn't null; false for one that isn't there.
     */
    public synchronized boolean isCatalogCreator(String tableBucketArn, String namespaceName, String name,
                                                 String principalArn, String region) {
        Namespace namespace = getTableBucket(tableBucketArn, region).getNamespaces().get(namespaceName);
        if (namespace == null) {
            return false;
        }
        S3Table table = name == null ? null : namespace.getTables().get(name);
        return principalArn.equals(name == null ? namespace.getCatalogCreator()
                : table == null ? null : table.getCatalogCreator());
    }

    /** Whether {@link #isCatalogCreator} holds for a table of the namespace; false for a namespace that isn't there. */
    public synchronized boolean isCatalogCreatorWithin(String tableBucketArn, String namespaceName,
                                                       String principalArn, String region) {
        Namespace namespace = getTableBucket(tableBucketArn, region).getNamespaces().get(namespaceName);
        return namespace != null && namespace.getTables().values().stream()
                .anyMatch(table -> principalArn.equals(table.getCatalogCreator()));
    }

    public synchronized Namespace getNamespace(String tableBucketArn, String namespaceName, String region) {
        return getNamespace(getTableBucket(tableBucketArn, region), namespaceName);
    }

    public synchronized List<Namespace> listNamespaces(String tableBucketArn, String prefix, String region) {
        return getTableBucket(tableBucketArn, region).getNamespaces().values().stream()
                .filter(namespace -> prefix == null || namespace.getName().startsWith(prefix))
                .sorted(Comparator.comparing(Namespace::getName))
                .toList();
    }

    /** The {@code maxNamespaces} namespaces of a table bucket after {@code continuationToken}, in name order. */
    public synchronized PaginatedResult<Namespace> listNamespaces(String tableBucketArn, String prefix,
                                                                 Integer maxNamespaces, String continuationToken,
                                                                 String region) {
        return paginateListing("maxNamespaces", maxNamespaces, () -> listNamespaces(tableBucketArn, prefix, region),
                Namespace::getName, continuationToken, listingScope("ListNamespaces", region, tableBucketArn, prefix));
    }

    public synchronized void deleteNamespace(String tableBucketArn, String namespaceName, String region) {
        TableBucket bucket = getTableBucket(tableBucketArn, region);
        Namespace namespace = getNamespace(bucket, namespaceName);
        if (!namespace.getTables().isEmpty()) {
            throw conflict("The namespace is not empty.");
        }
        bucket.getNamespaces().remove(namespaceName);
        persist(bucket, region);
    }

    public synchronized S3Table createTable(String tableBucketArn, String namespaceName, String name, String format,
                               Object metadata, Object encryptionConfiguration, Object storageClassConfiguration,
                               Map<String, String> tags, String region) {
        requireName(name, "Table name is required.");
        if (!"ICEBERG".equals(format)) {
            throw badRequest("format must be ICEBERG.");
        }
        if (encryptionConfiguration != null) {
            validateEncryption(encryptionConfiguration);
        }
        validateCreateTags(tags);
        TableBucket bucket = getTableBucket(tableBucketArn, region);
        Namespace namespace = getNamespace(bucket, namespaceName);
        if (namespace.getTables().containsKey(name)) {
            throw conflict("The table already exists.");
        }
        // AWS ends a table's ARN in an id it mints, not the table's name, so tables of one name in two namespaces
        // differ, and a rename keeps it.
        S3Table table = new S3Table(name, bucket.getArn() + TABLE_INFIX + UUID.randomUUID(), namespaceName, format,
                versionToken(), metadataLocation(metadata), now(), regionResolver.getAccountId(), metadata,
                encryptionConfiguration, storageClassConfiguration(storageClassConfiguration == null
                        ? bucket.getStorageClassConfiguration() : storageClassConfiguration), tags);
        table.setNamespaceId(namespace.getNamespaceId());
        table.setTableBucketId(bucket.getTableBucketId());
        S3TablesKeys.keyOf(tableEncryption(bucket, table))
                .ifPresent(key -> keys.requireMaintainable(key, table.getArn()));
        createWarehouse(bucket, table, region);
        try {
            Map<?, ?> iceberg = icebergToWrite(metadata);
            if (iceberg != null) {
                table.setMetadataLocation(icebergMetadata.writeInitialMetadata(S3TablesKeys.maintenanceOf(table),
                        table.getWarehouseLocation(), iceberg));
            }
            namespace.getTables().put(name, table);
            persist(bucket, region);
        } catch (RuntimeException e) {
            namespace.getTables().remove(name);
            deleteWarehouse(table.getWarehouseLocation());
            throw e;
        }
        return table;
    }

    /**
     * {@code metadata.iceberg} when it gives a schema, or properties without a {@code schemaV2}, from which S3 Tables
     * writes the table's first metadata file (properties without any schema being refused); null otherwise, a
     * {@code schemaV2} leaving the table without metadata until a client commits some.
     */
    private static Map<?, ?> icebergToWrite(Object metadata) {
        if (metadata instanceof Map<?, ?> tableMetadata && tableMetadata.get("iceberg") instanceof Map<?, ?> iceberg
                && (iceberg.containsKey("schema")
                        || iceberg.containsKey("properties") && !iceberg.containsKey("schemaV2"))) {
            return iceberg;
        }
        return null;
    }

    public synchronized S3Table getTable(String tableBucketArn, String namespaceName, String name, String region) {
        TableBucket bucket = getTableBucket(tableBucketArn, region);
        S3Table table = getTable(bucket, namespaceName, name);
        withWarehouses(bucket, List.of(table), region);
        return table;
    }

    /**
     * The table {@code tableArn} names, as {@code GetTable} reads it when given one: in the table bucket the ARN's
     * resource starts with, whichever namespace holds it. A table persisted before ARNs ended in a minted id keeps
     * the name-based ARN it was stored with, and is found by it.
     */
    public synchronized S3Table getTableByArn(String tableArn, String region) {
        TableBucket bucket = getTableBucket(tableBucketArn(tableArn), region);
        S3Table table = tableByArn(bucket, tableArn).orElseThrow(() -> notFound("The table does not exist."));
        withWarehouses(bucket, List.of(table), region);
        return table;
    }

    /** The ARN of the table bucket that holds the table {@code tableArn} names. */
    public static String tableBucketArn(String tableArn) {
        int infix = tableArn == null ? -1 : tableArn.lastIndexOf(TABLE_INFIX);
        if (infix < 0) {
            throw notFound("The table does not exist.");
        }
        return tableArn.substring(0, infix);
    }

    /** Gives the table {@code tableArn} names the namespace, the name and the maintenance configurations it had. */
    public synchronized void restoreTable(String tableArn, String namespaceName, String name,
                                          Map<String, Object> maintenanceConfigurations, String region) {
        String bucketArn = tableBucketArn(tableArn);
        S3Table table = getTableByArn(tableArn, region);
        if (!table.getNamespace().equals(namespaceName) || !table.getName().equals(name)) {
            renameTable(bucketArn, table.getNamespace(), table.getName(), namespaceName, name, null, region);
        }
        TableBucket bucket = getTableBucket(bucketArn, region);
        getTable(bucket, namespaceName, name).setMaintenanceConfigurations(maintenanceConfigurations);
        persist(bucket, region);
    }

    /** The tags of the table bucket or the table {@code resourceArn} names, as {@code ListTagsForResource} reads them. */
    public synchronized Map<String, String> listTagsForResource(String resourceArn, String region) {
        return new LinkedHashMap<>(resourceTags(taggedBucket(resourceArn, region), resourceArn));
    }

    /**
     * Adds {@code tags} to the table bucket or the table {@code resourceArn} names, replacing the value of a key it
     * already has. A table keeps its version token: tagging does not change the table's metadata.
     */
    public synchronized void tagResource(String resourceArn, Map<String, String> tags, String region) {
        if (tags == null) {
            throw SmithyValidationErrors.badRequest(SmithyValidationErrors.Violations.WITHOUT_VALUES.notNull("tags"));
        }
        validateTags(tags);
        TableBucket bucket = taggedBucket(resourceArn, region);
        Map<String, String> current = resourceTags(bucket, resourceArn);
        Map<String, String> merged = new LinkedHashMap<>(current);
        merged.putAll(tags);
        requireTagCount(merged);
        replaceTags(bucket, current, merged, region);
    }

    /** Removes the {@code tagKeys} the table bucket or the table {@code resourceArn} names has; others are ignored. */
    public synchronized void untagResource(String resourceArn, List<String> tagKeys, String region) {
        if (tagKeys == null || tagKeys.isEmpty()) {
            throw SmithyValidationErrors.badRequest(
                    SmithyValidationErrors.Violations.WITHOUT_VALUES.notNull("tagKeys"));
        }
        if (tagKeys.stream().anyMatch(key -> !tagKeyLengthValid(key))) {
            throw SmithyValidationErrors.badRequest(SmithyValidationErrors.Violations.WITHOUT_VALUES.constraint(
                    "tagKeys", null, "Member must satisfy constraint: " + TAG_KEY_RULES));
        }
        TableBucket bucket = taggedBucket(resourceArn, region);
        Map<String, String> current = resourceTags(bucket, resourceArn);
        Map<String, String> remaining = new LinkedHashMap<>(current);
        tagKeys.forEach(remaining::remove);
        replaceTags(bucket, current, remaining, region);
    }

    /**
     * The ARN of the table a request names by its table bucket's ARN, its namespace and its name, as IAM asks for it
     * before the handler runs; empty when there is no such table. Saves nothing: a table without a warehouse yet
     * keeps it so, and ids a bucket stored before ids existed lacks are filled in memory only.
     */
    public synchronized Optional<String> tableArn(String tableBucketArn, String namespaceName, String name,
                                                  String region) {
        try {
            return Optional.of(getTable(getTableBucket(tableBucketArn, region), namespaceName, name).getArn());
        } catch (AwsException e) {
            if (!"NotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            return Optional.empty();
        }
    }

    /**
     * The tags of the table bucket or the table stored under {@code arn}, in the account and Region the ARN names, by
     * key, which IAM gives a resource-tag condition; empty when there is none. Reads that one bucket's entry, a
     * pre-multi-account one of the default account in place, and matches the bucket, or a table of it, on the whole
     * ARN, leaving both as they are.
     */
    public synchronized Map<String, String> storedTags(String arn) {
        TableBucket bucket = storedBucketOf(arn).orElse(null);
        if (bucket == null) {
            return Map.of();
        }
        if (arn.equals(bucket.getArn())) {
            return Map.copyOf(bucket.getTags());
        }
        return storedTableOf(bucket, arn).<Map<String, String>>map(table -> Map.copyOf(table.getTags()))
                .orElse(Map.of());
    }

    /**
     * The policies S3 Tables holds on what {@code arn} names, found as {@link #storedTags} finds it, in the account and
     * Region the ARN names, whichever account asks: a table bucket's own, and for a table of it the bucket's and the
     * table's, which both govern it. A table of the bucket it holds none of yet (the one a create makes, its id open)
     * is governed by the bucket's alone. Empty for another ARN, one naming no stored bucket, or nothing with a policy.
     */
    public synchronized List<String> storedPolicies(String arn) {
        TableBucket bucket = storedBucketOf(arn).orElse(null);
        if (bucket == null) {
            return List.of();
        }
        String tablePolicy = arn.equals(bucket.getArn()) ? null
                : storedTableOf(bucket, arn).map(this::policyOf).orElse(null);
        return Stream.of(policyOf(bucket), tablePolicy).filter(Objects::nonNull).toList();
    }

    /**
     * The table whose data the S3 bucket {@code name} holds, in whichever account it is, with the condition keys its
     * namespace and its name give and the KMS key of its encryption, which no request changes once the table is there;
     * empty for a bucket that is no table's warehouse, whatever its name ends in.
     */
    public Optional<StoredResourceArns.DataHolder> tableOfWarehouse(String name) {
        return Optional.ofNullable(tablesByWarehouse.get(name));
    }

    /** Has {@link #tableOfWarehouse} answer {@code table}, by the names it has now, for its warehouse if it has one. */
    private void indexWarehouse(TableBucket bucket, S3Table table) {
        String location = table.getWarehouseLocation();
        if (location != null && location.startsWith(WAREHOUSE_SCHEME)) {
            tablesByWarehouse.put(location.substring(WAREHOUSE_SCHEME.length()), new StoredResourceArns.DataHolder(
                    table.getArn(), Map.of("s3tables:namespace", table.getNamespace(),
                            "s3tables:tableName", table.getName()),
                    S3TablesKeys.keyOf(tableEncryption(bucket, table)).orElse(null)));
        }
    }

    /** The table bucket {@code arn} names, or the bucket of the table it names, in the account and Region it names. */
    private Optional<TableBucket> storedBucketOf(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "s3tables")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!parsed.resource().startsWith(BUCKET_PREFIX)) {
            return Optional.empty();
        }
        String rest = parsed.resource().substring(BUCKET_PREFIX.length());
        String bucketName = rest.contains("/") ? rest.substring(0, rest.indexOf('/')) : rest;
        return stored(parsed.accountId(), storageKey(parsed.region(), bucketName));
    }

    /** The table of {@code bucket} stored under {@code arn}, matched on the whole ARN. */
    private static Optional<S3Table> storedTableOf(TableBucket bucket, String arn) {
        if (!arn.startsWith(bucket.getArn() + TABLE_INFIX)) {
            return Optional.empty();
        }
        return bucket.getNamespaces().values().stream()
                .flatMap(namespace -> namespace.getTables().values().stream())
                .filter(table -> arn.equals(table.getArn()))
                .findFirst();
    }

    public synchronized Map<String, String> getTableStorageClass(String tableBucketArn, String namespaceName,
                                                                String name, String region) {
        TableBucket bucket = getTableBucket(tableBucketArn, region);
        S3Table table = getTable(bucket, namespaceName, name);
        return storageClassConfiguration(table.getStorageClassConfiguration() == null
                ? bucket.getStorageClassConfiguration() : table.getStorageClassConfiguration());
    }

    public synchronized List<S3Table> listTables(String tableBucketArn, String namespaceName, String prefix, String region) {
        TableBucket bucket = getTableBucket(tableBucketArn, region);
        List<S3Table> tables = new ArrayList<>();
        if (namespaceName == null) {
            bucket.getNamespaces().values().forEach(namespace -> tables.addAll(namespace.getTables().values()));
        } else {
            tables.addAll(getNamespace(bucket, namespaceName).getTables().values());
        }
        List<S3Table> listed = tables.stream().filter(table -> prefix == null || table.getName().startsWith(prefix))
                .sorted(Comparator.comparing(S3Table::getName)).toList();
        withWarehouses(bucket, listed, region);
        return listed;
    }

    /**
     * The {@code maxTables} tables after {@code continuationToken}. Synchronized like the listing it
     * wraps: {@link #renameTable} moves a name and a namespace inside the same {@link S3Table}, so a
     * rename that lands between the read and the cursor cut the page from names no longer stored.
     */
    public synchronized PaginatedResult<S3Table> listTables(String tableBucketArn, String namespaceName,
                                                            String prefix, Integer maxTables,
                                                            String continuationToken, String region) {
        // Retain the existing ListTables token scope and cursor for compatibility.
        return paginateListing("maxTables", maxTables, () -> listTables(tableBucketArn, namespaceName, prefix, region),
                S3TablesService::cursorOf, continuationToken,
                "tables:" + region + ":" + tableBucketArn + ":" + namespaceName + ":" + prefix);
    }

    /**
     * One page of a listing, as the three paged lists cut it. The page size is checked before the listing
     * is read, so a bad size answers the same whether or not the bucket exists. The cursor names one entry
     * of one filtered listing, and the scope in the token names that listing, so another prefix or bucket
     * cannot resume it.
     */
    private <T> PaginatedResult<T> paginateListing(String field, Integer pageSize, Supplier<List<T>> listing,
                                                   Function<T, String> cursorOf, String continuationToken, String scope) {
        if (pageSize != null) {
            String violation = SmithyValidationErrors.Violations.WITHOUT_VALUES.outOfRange(
                    field, pageSize, 1, MAX_LIST_PAGE_SIZE);
            if (violation != null) {
                throw SmithyValidationErrors.badRequest(violation);
            }
        }
        if (continuationToken != null) {
            String violation = SmithyValidationErrors.Violations.WITHOUT_VALUES.lengthOutOfRange(
                    "continuationToken", continuationToken, 1, MAX_CONTINUATION_TOKEN_LENGTH);
            if (violation != null) {
                throw SmithyValidationErrors.badRequest(violation);
            }
        }
        return Pagination.paginate(listing.get(), cursorOf, pageSize == null ? Integer.MAX_VALUE : pageSize,
                continuationToken, scope, token -> badRequest("Invalid continuationToken."));
    }

    /** Length-prefixed scope parts distinguish absent filters from a prefix with the same spelling. */
    private String listingScope(String operation, String region, String tableBucketArn, String prefix) {
        return Pagination.lengthPrefixedScope("s3tables:" + operation, ":",
                regionResolver.getAccountId(), region, tableBucketArn, prefix);
    }

    /**
     * The {@code ListTables} cursor: the name, then the namespace under the lowest character a
     * {@code String} holds. A bucket-wide listing can carry one name in two namespaces, and a cursor
     * that names only the table resumes past both of them, dropping a table at the page boundary.
     * Nothing sorts below the separator, so the name keeps its plain ordering against every other name
     * however it is spelled, which a printable separator could not promise for names holding
     * characters below it.
     */
    private static String cursorOf(S3Table table) {
        return table.getName() + '\u0000' + table.getNamespace();
    }

    public synchronized void deleteTable(String tableBucketArn, String namespaceName, String name, String region) {
        TableBucket bucket = getTableBucket(tableBucketArn, region);
        Namespace namespace = getNamespace(bucket, namespaceName);
        S3Table table = getTable(bucket, namespaceName, name);
        // The warehouse goes first: if emptying it fails, the table is still there to delete again.
        deleteWarehouse(table.getWarehouseLocation());
        namespace.getTables().remove(name);
        persist(bucket, region);
        policyPrincipals.keep(table.getArn(), null);
    }

    /**
     * Gives a table bucket, and each namespace and table in it, persisted before they had ids the ids they would
     * keep: derived from the bucket's ARN and the namespace's name rather than minted, so every read gives the same
     * one, after a restart too, whether or not a later save stores it. Such a namespace takes its bucket's owner as
     * its own. A background flush can save a bucket while this fills it, so every read walks the whole bucket, even
     * one that has its id, and fills only what is missing.
     */
    private TableBucket withIds(TableBucket bucket) {
        if (bucket.getTableBucketId() == null) {
            bucket.setTableBucketId(derivedId(bucket.getArn()));
        }
        for (Namespace namespace : bucket.getNamespaces().values()) {
            if (namespace.getNamespaceId() == null) {
                namespace.setNamespaceId(derivedId(bucket.getArn() + NAMESPACE_INFIX + namespace.getName()));
            }
            if (namespace.getTableBucketId() == null) {
                namespace.setTableBucketId(bucket.getTableBucketId());
            }
            if (namespace.getOwnerAccountId() == null) {
                namespace.setOwnerAccountId(bucket.getOwnerAccountId());
            }
            for (S3Table table : namespace.getTables().values()) {
                if (table.getNamespaceId() == null) {
                    table.setNamespaceId(namespace.getNamespaceId());
                }
                if (table.getTableBucketId() == null) {
                    table.setTableBucketId(bucket.getTableBucketId());
                }
            }
        }
        return bucket;
    }

    /**
     * Gives each table persisted before tables had a warehouse one of its own, so every response
     * that reports {@code warehouseLocation} has one. A save that fails takes the new warehouses
     * back out.
     */
    private void withWarehouses(TableBucket bucket, List<S3Table> tables, String region) {
        List<S3Table> backfilled = new ArrayList<>();
        for (S3Table table : tables) {
            if (table.getWarehouseLocation() == null) {
                createWarehouse(bucket, table, region);
                backfilled.add(table);
            }
        }
        if (backfilled.isEmpty()) {
            return;
        }
        try {
            persist(bucket, region);
        } catch (RuntimeException e) {
            for (S3Table table : backfilled) {
                deleteWarehouse(table.getWarehouseLocation());
                table.setWarehouseLocation(null);
            }
            throw e;
        }
    }

    /**
     * Creates the bucket that holds a table's data and metadata files and gives the table its location, as
     * S3 Tables gives every table a warehouse of its own: an Iceberg client such as Spark's
     * {@code S3TablesCatalog} writes there and commits with {@code UpdateTableMetadataLocation}. The bucket is known as
     * the table's before it is there.
     */
    private void createWarehouse(TableBucket bucket, S3Table table, String region) {
        String name = UUID.randomUUID() + S3Service.TABLE_WAREHOUSE_BUCKET_SUFFIX;
        table.setWarehouseLocation(WAREHOUSE_SCHEME + name);
        indexWarehouse(bucket, table);
        try {
            s3Service.createBucket(name, region);
        } catch (RuntimeException e) {
            tablesByWarehouse.remove(name);
            table.setWarehouseLocation(null);
            throw e;
        }
    }

    /** Deletes a table's warehouse with everything in it, as deleting an S3 Tables table deletes its data. */
    private void deleteWarehouse(String warehouseLocation) {
        if (warehouseLocation == null || !warehouseLocation.startsWith(WAREHOUSE_SCHEME)) {
            return;
        }
        String name = warehouseLocation.substring(WAREHOUSE_SCHEME.length());
        try {
            String keyMarker = null;
            String versionIdMarker = null;
            do {
                S3Service.ListVersionsResult versions = s3Service.listObjectVersions(name, null, null, LIST_PAGE_SIZE,
                        keyMarker, versionIdMarker);
                for (S3Object version : versions.versions()) {
                    s3Service.deleteObject(name, version.getKey(), version.getVersionId());
                }
                keyMarker = versions.isTruncated() ? versions.nextKeyMarker() : null;
                versionIdMarker = versions.isTruncated() ? versions.nextVersionIdMarker() : null;
            } while (keyMarker != null);
            String continuation = null;
            do {
                S3Service.ListObjectsResult page = s3Service.listObjectsWithPrefixes(name, null, null, LIST_PAGE_SIZE,
                        continuation, null);
                for (S3Object object : page.objects()) {
                    s3Service.deleteObject(name, object.getKey());
                }
                continuation = page.isTruncated() ? page.nextContinuationToken() : null;
            } while (continuation != null);
            s3Service.deleteBucket(name);
        } catch (AwsException e) {
            if (!"NoSuchBucket".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("Warehouse bucket {0} was already gone", name);
        }
        tablesByWarehouse.remove(name);
    }

    public synchronized S3Table renameTable(String tableBucketArn, String namespaceName, String name, String newNamespaceName,
                               String newName, String versionToken, String region) {
        TableBucket bucket = getTableBucket(tableBucketArn, region);
        S3Table table = getTable(bucket, namespaceName, name);
        assertCurrentToken(table, versionToken);
        String targetNamespaceName = newNamespaceName == null ? namespaceName : newNamespaceName;
        String targetName = newName == null ? name : newName;
        requireName(targetName, "newName is required.");
        Namespace sourceNamespace = getNamespace(bucket, namespaceName);
        Namespace targetNamespace = getNamespace(bucket, targetNamespaceName);
        if ((!namespaceName.equals(targetNamespaceName) || !name.equals(targetName))
                && targetNamespace.getTables().containsKey(targetName)) {
            throw conflict("The target table already exists.");
        }
        sourceNamespace.getTables().remove(name);
        table.setNamespace(targetNamespaceName);
        table.setNamespaceId(targetNamespace.getNamespaceId());
        table.setName(targetName);
        indexWarehouse(bucket, table);
        touch(table);
        targetNamespace.getTables().put(targetName, table);
        persist(bucket, region);
        return table;
    }

    public synchronized S3Table updateTableMetadataLocation(String tableBucketArn, String namespaceName, String name,
                                               String metadataLocation, String versionToken, String region) {
        if (metadataLocation == null || metadataLocation.isBlank() || versionToken == null || versionToken.isBlank()) {
            throw badRequest("metadataLocation and versionToken are required.");
        }
        TableBucket bucket = getTableBucket(tableBucketArn, region);
        S3Table table = getTable(bucket, namespaceName, name);
        assertCurrentToken(table, versionToken);
        table.setMetadataLocation(metadataLocation);
        touch(table);
        persist(bucket, region);
        withWarehouses(bucket, List.of(table), region);
        return table;
    }

    public synchronized void putTableBucketPolicy(String tableBucketArn, String resourcePolicy, String region) {
        if (resourcePolicy == null) {
            throw badRequest("resourcePolicy is required.");
        }
        TableBucket bucket = getTableBucket(tableBucketArn, region);
        bucket.setResourcePolicy(resourcePolicy);
        persist(bucket, region);
        policyPrincipals.keep(bucket.getArn(), resourcePolicy);
    }

    /** As {@link #putTableBucketPolicy}, for a table bucket that has no policy yet. */
    public synchronized void createTableBucketPolicy(String tableBucketArn, String resourcePolicy, String region) {
        if (getTableBucket(tableBucketArn, region).getResourcePolicy() != null) {
            throw conflict("The table bucket already has a policy.");
        }
        putTableBucketPolicy(tableBucketArn, resourcePolicy, region);
    }

    private TableBucket getMetricsTableBucket(String tableBucketArn, String region) {
        if (!AwsArnUtils.isArnFor(tableBucketArn, "s3tables")) {
            throw notFound("The table bucket does not exist.");
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(tableBucketArn);
        String accountId = regionResolver.getAccountId();
        if (!accountId.equals(arn.accountId()) || !region.equals(arn.region())
                || !regionResolver.partitionForRegion(region).equals(arn.partition())
                || !arn.resource().startsWith(BUCKET_PREFIX)) {
            throw notFound("The table bucket does not exist.");
        }
        String name = arn.resource().substring(BUCKET_PREFIX.length());
        Predicate<TableBucket> ownedBucket = bucket -> tableBucketArn.equals(bucket.getArn())
                && accountId.equals(bucket.getOwnerAccountId()) && name.equals(bucket.getName());
        return store.getForAccountMigratingLegacy(accountId, storageKey(region, name), ownedBucket)
                .filter(ownedBucket)
                .orElseThrow(() -> notFound("The table bucket does not exist."));
    }

    public synchronized String getTableBucketPolicy(String tableBucketArn, String region) {
        String policy = policyOf(getTableBucket(tableBucketArn, region));
        if (policy == null) {
            throw notFound("The table bucket policy does not exist.");
        }
        return policy;
    }

    public synchronized void deleteTableBucketPolicy(String tableBucketArn, String region) {
        TableBucket bucket = getTableBucket(tableBucketArn, region);
        if (bucket.getResourcePolicy() == null) {
            throw notFound("The table bucket policy does not exist.");
        }
        bucket.setResourcePolicy(null);
        persist(bucket, region);
        policyPrincipals.keep(bucket.getArn(), null);
    }

    public synchronized void putTableBucketMaintenance(String tableBucketArn, String type, Object value, String region) {
        requireName(type, "Maintenance configuration type is required.");
        TableBucket bucket = getTableBucket(tableBucketArn, region);
        bucket.getMaintenanceConfigurations().put(type, value);
        persist(bucket, region);
    }

    public synchronized Object getTableBucketMaintenance(String tableBucketArn, String type, String region) {
        Object value = getTableBucket(tableBucketArn, region).getMaintenanceConfigurations().get(type);
        if (value == null) {
            throw notFound("The table bucket maintenance configuration does not exist.");
        }
        return value;
    }

    public synchronized Map<String, Object> getTableBucketMaintenanceConfigurations(String tableBucketArn, String region) {
        return new LinkedHashMap<>(getTableBucket(tableBucketArn, region).getMaintenanceConfigurations());
    }

    public synchronized void putTablePolicy(String tableBucketArn, String namespaceName, String name, String resourcePolicy, String region) {
        if (resourcePolicy == null) {
            throw badRequest("resourcePolicy is required.");
        }
        TableBucket bucket = getTableBucket(tableBucketArn, region);
        S3Table table = getTable(bucket, namespaceName, name);
        table.setResourcePolicy(resourcePolicy);
        persist(bucket, region);
        policyPrincipals.keep(table.getArn(), resourcePolicy);
    }

    /** As {@link #putTablePolicy}, for a table that has no policy yet. */
    public synchronized void createTablePolicy(String tableArn, String resourcePolicy, String region) {
        S3Table table = getTableByArn(tableArn, region);
        if (table.getResourcePolicy() != null) {
            throw conflict("The table already has a policy.");
        }
        putTablePolicy(tableBucketArn(tableArn), table.getNamespace(), table.getName(), resourcePolicy, region);
    }

    public synchronized String getTablePolicy(String tableBucketArn, String namespaceName, String name, String region) {
        String policy = policyOf(getTable(tableBucketArn, namespaceName, name, region));
        if (policy == null) {
            throw notFound("The table policy does not exist.");
        }
        return policy;
    }

    public synchronized void deleteTablePolicy(String tableBucketArn, String namespaceName, String name, String region) {
        TableBucket bucket = getTableBucket(tableBucketArn, region);
        S3Table table = getTable(bucket, namespaceName, name);
        if (table.getResourcePolicy() == null) {
            throw notFound("The table policy does not exist.");
        }
        table.setResourcePolicy(null);
        persist(bucket, region);
        policyPrincipals.keep(table.getArn(), null);
    }

    private String policyOf(TableBucket bucket) {
        return policyPrincipals.shown(bucket.getArn(), bucket.getResourcePolicy());
    }

    private String policyOf(S3Table table) {
        return policyPrincipals.shown(table.getArn(), table.getResourcePolicy());
    }

    public synchronized void putTableMaintenance(String tableBucketArn, String namespaceName, String name, String type,
                                    Object value, String region) {
        requireName(type, "Maintenance configuration type is required.");
        TableBucket bucket = getTableBucket(tableBucketArn, region);
        S3Table table = getTable(bucket, namespaceName, name);
        table.getMaintenanceConfigurations().put(type, value);
        persist(bucket, region);
    }

    public synchronized Object getTableMaintenance(String tableBucketArn, String namespaceName, String name, String type, String region) {
        Object value = getTable(tableBucketArn, namespaceName, name, region).getMaintenanceConfigurations().get(type);
        if (value == null) {
            throw notFound("The table maintenance configuration does not exist.");
        }
        return value;
    }

    public synchronized Map<String, Object> getTableMaintenanceConfigurations(String tableBucketArn, String namespaceName,
                                                                   String name, String region) {
        return new LinkedHashMap<>(getTable(tableBucketArn, namespaceName, name, region).getMaintenanceConfigurations());
    }

    private Namespace getNamespace(TableBucket bucket, String name) {
        Namespace namespace = bucket.getNamespaces().get(name);
        if (namespace == null) {
            throw notFound("The namespace does not exist.");
        }
        return namespace;
    }

    private Map<String, String> storageClassConfiguration(Object configuration) {
        if (configuration == null) {
            return Map.of("storageClass", "STANDARD");
        }
        if (!(configuration instanceof Map<?, ?> map) || !(map.get("storageClass") instanceof String storageClass)
                || (!"STANDARD".equals(storageClass) && !"INTELLIGENT_TIERING".equals(storageClass))) {
            throw badRequest("storageClassConfiguration.storageClass must be STANDARD or INTELLIGENT_TIERING.");
        }
        return Map.of("storageClass", storageClass);
    }

    private S3Table getTable(TableBucket bucket, String namespaceName, String name) {
        S3Table table = getNamespace(bucket, namespaceName).getTables().get(name);
        if (table == null) {
            throw notFound("The table does not exist.");
        }
        return table;
    }

    private Optional<S3Table> tableByArn(TableBucket bucket, String tableArn) {
        return bucket.getNamespaces().values().stream()
                .flatMap(namespace -> namespace.getTables().values().stream())
                .filter(candidate -> tableArn.equals(candidate.getArn()))
                .findFirst();
    }

    /**
     * The table bucket that holds the resource {@code resourceArn} names: that bucket, or the bucket of that table. A
     * table ARN whose bucket is missing is a missing table, as AWS answers it.
     */
    private TableBucket taggedBucket(String resourceArn, String region) {
        int infix = resourceArn == null ? -1 : resourceArn.lastIndexOf(TABLE_INFIX);
        try {
            return getTableBucket(infix < 0 ? resourceArn : resourceArn.substring(0, infix), region);
        } catch (AwsException e) {
            if (!"NotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            throw notFound(infix < 0 ? TAGGED_BUCKET_NOT_FOUND : TAGGED_TABLE_NOT_FOUND);
        }
    }

    /** The stored, mutable tags of {@code bucket} or of its table {@code resourceArn} names. */
    private Map<String, String> resourceTags(TableBucket bucket, String resourceArn) {
        if (resourceArn.equals(bucket.getArn())) {
            return bucket.getTags();
        }
        return tableByArn(bucket, resourceArn).orElseThrow(() -> notFound(TAGGED_TABLE_NOT_FOUND)).getTags();
    }

    /**
     * Gives {@code current} the {@code replacement} tags and saves the bucket, putting the old tags back if the save
     * fails, so a caller told the change failed never reads it.
     */
    private void replaceTags(TableBucket bucket, Map<String, String> current, Map<String, String> replacement,
                             String region) {
        Map<String, String> previous = new LinkedHashMap<>(current);
        current.clear();
        current.putAll(replacement);
        try {
            persist(bucket, region);
        } catch (RuntimeException e) {
            current.clear();
            current.putAll(previous);
            throw e;
        }
    }

    private void validateCreateTags(Map<String, String> tags) {
        if (tags != null) {
            validateTags(tags);
            requireTagCount(tags);
        }
    }

    private void validateTags(Map<String, String> tags) {
        List<String> violations = new ArrayList<>();
        if (tags.keySet().stream().anyMatch(key -> !tagKeyLengthValid(key))) {
            violations.add(SmithyValidationErrors.Violations.WITHOUT_VALUES.mapKeys("tags", null, TAG_KEY_RULES));
        }
        if (tags.values().stream().anyMatch(value -> value == null || value.length() > TAG_VALUE_MAX)) {
            violations.add(SmithyValidationErrors.Violations.WITHOUT_VALUES.mapValues("tags", null, TAG_VALUE_RULES));
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.badRequest(violations);
        }
        for (String key : tags.keySet()) {
            if (!TAG_KEY_CHARS.matcher(key).matches()) {
                throw badRequest("The provided tags are invalid. Tag key can only contain alphanumeric characters, "
                        + "spaces, and _.:/=+@-");
            }
            if (key.startsWith(RESERVED_TAG_PREFIX) && !SystemTags.given(key)) {
                throw badRequest("Tags beginning with '" + RESERVED_TAG_PREFIX + "' are reserved for system use.");
            }
        }
    }

    private boolean tagKeyLengthValid(String key) {
        return key != null && !key.isEmpty() && key.length() <= TAG_KEY_MAX;
    }

    private void requireTagCount(Map<String, String> tags) {
        if (SystemTags.counted(tags) > MAX_TAGS) {
            throw badRequest("The provided tags are invalid. Number of user tags must not exceed " + MAX_TAGS);
        }
    }

    /** The ARN a table bucket of this name has, or would have, in the region. */
    public String bucketArn(String region, String name) {
        return AwsArnUtils.Arn.of("s3tables", region, regionResolver.getAccountId(), BUCKET_PREFIX + name).toString();
    }

    private String storageKey(String region, String name) {
        return region + "::" + name;
    }

    private Optional<TableBucket> findTableBucket(String key, String tableBucketArn) {
        if (store instanceof AccountAwareStorageBackend<TableBucket> aware) {
            String accountId = regionResolver.getAccountId();
            return aware.getForAccountMigratingLegacy(accountId, key,
                    legacy -> accountId.equals(aware.defaultAccountId()) && tableBucketArn.equals(legacy.getArn()));
        }
        return store.get(key);
    }

    /** The bucket stored under {@code key} in the account, or the default account's legacy one, read only. */
    private Optional<TableBucket> stored(String accountId, String key) {
        return store instanceof AccountAwareStorageBackend<TableBucket> aware
                ? aware.getForAccount(accountId, key).or(() -> aware.getLegacyForAccount(accountId, key))
                : store.get(key);
    }

    private String resourceName(String arn, String prefix) {
        // Guard and cut must use the same needle. Checking for ":" + prefix but cutting on prefix
        // alone means a name that itself contains the prefix is cut at the wrong place.
        String needle = ":" + prefix;
        if (!AwsArnUtils.looksLikeArn(arn) || !arn.contains(needle)) {
            throw notFound("The table bucket does not exist.");
        }
        return arn.substring(arn.indexOf(needle) + needle.length());
    }

    private void persist(TableBucket bucket, String region) {
        store.put(storageKey(region, bucket.getName()), bucket);
    }

    private String namespaceName(List<String> namespace) {
        if (namespace == null || namespace.size() != 1) {
            throw badRequest("namespace must contain exactly one name.");
        }
        requireName(namespace.getFirst(), "Namespace name is required.");
        return namespace.getFirst();
    }

    private void validateBucketName(String name) {
        if (name == null || !name.matches("[a-z0-9][a-z0-9-]{1,61}[a-z0-9]")) {
            throw badRequest("Table bucket names must be 3-63 lowercase letters, numbers, or hyphens.");
        }
    }

    private void requireName(String value, String message) {
        if (value == null || value.isBlank()) {
            throw badRequest(message);
        }
    }

    @SuppressWarnings("unchecked")
    private String metadataLocation(Object metadata) {
        if (metadata instanceof Map<?, ?> map) {
            Object direct = map.get("metadataLocation");
            if (direct instanceof String value) {
                return value;
            }
            for (Object value : map.values()) {
                String nested = metadataLocation(value);
                if (nested != null) {
                    return nested;
                }
            }
        }
        return null;
    }

    private void assertCurrentToken(S3Table table, String suppliedToken) {
        if (suppliedToken != null && !suppliedToken.equals(table.getVersionToken())) {
            throw conflict("The supplied version token is stale.");
        }
    }

    private void touch(S3Table table) {
        table.setVersionToken(versionToken());
        table.setModifiedAt(now());
    }

    private String now() { return Instant.now().toString(); }
    private String versionToken() { return UUID.randomUUID().toString(); }
    private String newId() { return UUID.randomUUID().toString(); }
    private String derivedId(String seed) { return UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8)).toString(); }
    private AwsException badRequest(String message) { return new AwsException("BadRequestException", message, 400); }
    private AwsException conflict(String message) { return new AwsException("ConflictException", message, 409); }
    private static AwsException notFound(String message) { return new AwsException("NotFoundException", message, 404); }
}
