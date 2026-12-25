package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.s3tables.S3TablesService;
import io.floci.aws.services.s3tables.model.TableBucket;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * CloudFormation provisioning for {@code AWS::S3Tables::TableBucket} and
 * {@code AWS::S3Tables::Namespace}, backed by {@link S3TablesService}.
 *
 * <p>A table bucket's {@code Ref} and {@code Fn::GetAtt TableBucketARN} are its ARN. A namespace has
 * no attribute, and its {@code Ref} is the schema's composite primary identifier, the bucket ARN and
 * the namespace name joined by {@code |}. Both types are createOnly in every property that names
 * them, so a changed name is refused as a replacement. A table bucket's tags, encryption
 * configuration, storage class, metrics configuration and unreferenced file removal update in place and
 * are restored when the update rolls back. A StorageClassConfiguration that an update removes leaves the
 * class as it was, as the API has no call that clears it; a MetricsConfiguration that an update removes,
 * or whose Status is Disabled, deletes the bucket's metrics configuration.
 *
 * <p>UnreferencedFileRemoval is the bucket's {@code icebergUnreferencedFileRemoval} maintenance
 * configuration. An update that removes it leaves the configuration as it was, and a rolled back update
 * that first configured it leaves that configuration, as the API has no call that removes one.
 *
 * <p>ReplicationConfiguration and LoggingConfiguration are accepted without effect: the API has
 * counterparts for some of them, but the provisioner does not wire them through yet.
 */
@ApplicationScoped
public class S3TablesCfnProvisioner implements CfnResourceProvisioner {

    private static final String BUCKET_TYPE = "AWS::S3Tables::TableBucket";
    private static final String NAMESPACE_TYPE = "AWS::S3Tables::Namespace";
    private static final String NOT_FOUND = "NotFoundException";
    private static final char NAMESPACE_SEPARATOR = '|';
    private static final String UNREFERENCED_FILE_REMOVAL = "icebergUnreferencedFileRemoval";
    private static final String PUT_MAINTENANCE = "s3tables:PutTableBucketMaintenanceConfiguration";
    static final String SNAPSHOT_ATTR = "__FlociS3TablesBucketUpdateSnapshot";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final TypeReference<Map<String, Object>> MEMBERS = new TypeReference<>() {
    };

    private final S3TablesService service;

    @Inject
    public S3TablesCfnProvisioner(S3TablesService service) {
        this.service = service;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(BUCKET_TYPE, NAMESPACE_TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(SNAPSHOT_ATTR);
        switch (r.getResourceType()) {
            case BUCKET_TYPE -> provisionBucket(r, props, ctx);
            case NAMESPACE_TYPE -> provisionNamespace(r, props, ctx);
            default -> throw new IllegalStateException("S3TablesCfnProvisioner cannot handle " + r.getResourceType());
        }
    }

    private void provisionBucket(StackResource r, JsonNode props, ProvisionContext ctx) {
        String name = required(ctx.resolveOptional(props, "TableBucketName"), "TableBucketName", BUCKET_TYPE);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        Map<String, String> encryption = encryption(props, ctx);
        Map<String, String> storageClass = storageClass(props, ctx);
        boolean metrics = metricsEnabled(props, ctx);
        Map<String, Object> removal = unreferencedFileRemoval(props, ctx);

        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        if (ctx.isUpdate() && !stub) {
            updateBucketInPlace(r, props, ctx, name, tags, encryption, storageClass, metrics, removal);
            return;
        }
        ObjectNode request = MAPPER.createObjectNode().put("name", name);
        if (encryption != null) {
            request.set("encryptionConfiguration", MAPPER.valueToTree(encryption));
        }
        if (storageClass != null) {
            request.set("storageClassConfiguration", MAPPER.valueToTree(storageClass));
        }
        if (!tags.isEmpty()) {
            request.set("tags", MAPPER.valueToTree(tags));
        }
        ctx.requireCall(r, "s3tables:CreateTableBucket", request);
        String arn = service.bucketArn(ctx.region(), name);
        if (removal != null) {
            ctx.requireCall(r, PUT_MAINTENANCE, removing(arn, removal));
        }
        if (metrics) {
            ctx.requireCall(r, "s3tables:PutTableBucketMetricsConfiguration",
                    MAPPER.createObjectNode().put("tableBucketARN", arn));
        }
        TableBucket created = service.createTableBucket(name, encryption, storageClass, tags, ctx.region());
        recordBucket(r, created);
        if (stub) {
            recordCreatedFromStub(r, ctx);
        }
        if (removal != null) {
            service.putTableBucketMaintenance(created.getArn(), UNREFERENCED_FILE_REMOVAL, removal, ctx.region());
        }
        if (metrics) {
            service.putTableBucketMetricsConfiguration(created.getArn(), ctx.region());
        }
    }

    /**
     * Updates the bucket's encryption, tags, storage class, metrics and unreferenced file removal, having
     * snapshotted them so that a failure here or in a later resource puts them back. A bucket removed
     * outside the stack fails the update. A property that the update leaves as it was, or that neither
     * template declares, is not written.
     */
    private void updateBucketInPlace(StackResource r, JsonNode props, ProvisionContext ctx, String name,
                                     Map<String, String> tags, Map<String, String> encryption,
                                     Map<String, String> storageClass, boolean metrics,
                                     Map<String, Object> removal) {
        TableBucket bucket = service.getTableBucket(ctx.priorPhysicalId(), ctx.region());
        if (!bucket.getName().equals(name)) {
            throw replacementNotSupported("TableBucketName");
        }
        Map<String, String> heldClass = storageClass == null ? null
                : service.getTableBucketStorageClass(bucket.getArn(), ctx.region());
        boolean reclasses = storageClass != null && !ctx.leaves(BUCKET_TYPE, props, "StorageClassConfiguration")
                && !storageClass.equals(heldClass);
        boolean remeters = (props.has("MetricsConfiguration") || ctx.previouslyDeclared("MetricsConfiguration"))
                && !ctx.leaves(BUCKET_TYPE, props, "MetricsConfiguration")
                && bucket.isMetricsConfigurationEnabled() != metrics;
        boolean encrypts = (encryption != null || ctx.previouslyDeclared("EncryptionConfiguration"))
                && !ctx.leaves(BUCKET_TYPE, props, "EncryptionConfiguration");
        boolean retags = (props.has("Tags") || ctx.previouslyDeclared("Tags"))
                && !ctx.leaves(BUCKET_TYPE, props, "Tags");
        boolean cleans = removal != null && !ctx.leaves(BUCKET_TYPE, props, "UnreferencedFileRemoval")
                && !removal.equals(bucket.getMaintenanceConfigurations().get(UNREFERENCED_FILE_REMOVAL));
        if (encrypts) {
            requireEncryption(r, bucket, encryption, ctx);
        }
        if (retags) {
            requireTags(r, bucket.getArn(), tagsOf(bucket), tags, ctx);
        }
        if (reclasses) {
            String operation = "s3tables:PutTableBucketStorageClass";
            ctx.requireUpdateCall(r, operation, reclassing(bucket, storageClass));
            ctx.undoneBy(r, operation, reclassing(bucket, heldClass));
        }
        if (remeters) {
            String on = "s3tables:PutTableBucketMetricsConfiguration";
            String off = "s3tables:DeleteTableBucketMetricsConfiguration";
            ObjectNode request = MAPPER.createObjectNode().put("tableBucketARN", bucket.getArn());
            ctx.requireUpdateCall(r, metrics ? on : off, request);
            ctx.undoneBy(r, metrics ? off : on, request);
        }
        if (cleans) {
            ctx.requireUpdateCall(r, PUT_MAINTENANCE, removing(bucket.getArn(), removal));
            Object before = bucket.getMaintenanceConfigurations().get(UNREFERENCED_FILE_REMOVAL);
            if (before != null) {
                ctx.undoneBy(r, PUT_MAINTENANCE, removing(bucket.getArn(), before));
            }
        }
        recordBucket(r, bucket);
        ObjectNode snapshot = snapshot(bucket, ctx.region(), cleans);
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restore(snapshot), () -> {
            if (encrypts) {
                reconcileEncryption(bucket.getArn(), encryption, ctx.region());
            }
            if (retags) {
                reconcileTags(bucket.getArn(), tags, ctx.region());
            }
            if (reclasses) {
                service.putTableBucketStorageClass(bucket.getArn(), storageClass, ctx.region());
            }
            if (remeters) {
                reconcileMetrics(bucket.getArn(), metrics, ctx.region());
            }
            if (cleans) {
                reconcileRemoval(bucket.getArn(), removal, ctx.region());
            }
        });
    }

    /**
     * The API's {@code storageClassConfiguration} for the template's {@code StorageClassConfiguration},
     * or null when the template has none or names no StorageClass. The service validates the class.
     */
    private static Map<String, String> storageClass(JsonNode props, ProvisionContext ctx) {
        if (!props.has("StorageClassConfiguration")) {
            return null;
        }
        JsonNode config = ctx.engine().resolveNode(props.get("StorageClassConfiguration"));
        if (!config.isObject()) {
            return null;
        }
        String storageClass = ctx.resolveOptional(config, "StorageClass");
        if (storageClass == null || storageClass.isEmpty()) {
            return null;
        }
        return new LinkedHashMap<>(Map.of("storageClass", storageClass));
    }

    /**
     * Whether the template's {@code MetricsConfiguration} turns the bucket's metrics on: its Status is
     * Enabled. A template without the property, or with Status Disabled or no Status, has them off. Any
     * other Status is refused, as AWS lists Enabled and Disabled only.
     */
    private static boolean metricsEnabled(JsonNode props, ProvisionContext ctx) {
        if (!props.has("MetricsConfiguration")) {
            return false;
        }
        JsonNode config = ctx.engine().resolveNode(props.get("MetricsConfiguration"));
        if (!config.isObject()) {
            return false;
        }
        String status = ctx.resolveOptional(config, "Status");
        if (status == null || status.isEmpty() || "Disabled".equals(status)) {
            return false;
        }
        if (!"Enabled".equals(status)) {
            throw new AwsException("ValidationError",
                    "MetricsConfiguration Status must be Enabled or Disabled, but was " + status + ".", 400);
        }
        return true;
    }

    private void reconcileMetrics(String arn, boolean desired, String region) {
        if (service.getTableBucket(arn, region).isMetricsConfigurationEnabled() == desired) {
            return;
        }
        if (desired) {
            service.putTableBucketMetricsConfiguration(arn, region);
        } else {
            service.deleteTableBucketMetricsConfiguration(arn, region);
        }
    }

    private void reconcileStorageClass(String arn, Map<String, String> desired, String region) {
        if (desired == null || desired.equals(service.getTableBucketStorageClass(arn, region))) {
            return;
        }
        service.putTableBucketStorageClass(arn, desired, region);
    }

    private static ObjectNode reclassing(TableBucket bucket, Map<String, String> storageClass) {
        return MAPPER.createObjectNode().put("tableBucketARN", bucket.getArn())
                .set("storageClassConfiguration", MAPPER.valueToTree(storageClass));
    }

    /** Asks for the request {@link #reconcileEncryption} then makes. */
    private static void requireEncryption(StackResource r, TableBucket bucket, Map<String, String> desired,
                                          ProvisionContext ctx) {
        Object current = bucket.getEncryptionConfiguration();
        if (Objects.equals(current, desired)) {
            return;
        }
        ctx.requireUpdateCall(r, encryptionOperation(desired), encrypting(bucket, desired));
        ctx.undoneBy(r, encryptionOperation(current), encrypting(bucket, current));
    }

    private static String encryptionOperation(Object encryption) {
        return encryption == null ? "s3tables:DeleteTableBucketEncryption" : "s3tables:PutTableBucketEncryption";
    }

    private static ObjectNode encrypting(TableBucket bucket, Object encryption) {
        ObjectNode request = MAPPER.createObjectNode().put("tableBucketARN", bucket.getArn());
        if (encryption != null) {
            request.set("encryptionConfiguration", MAPPER.valueToTree(encryption));
        }
        return request;
    }

    /** Asks for the requests that take the tags of a bucket or table from {@code current} to {@code desired}. */
    static void requireTags(StackResource r, String arn, Map<String, String> current, Map<String, String> desired,
                            ProvisionContext ctx) {
        tagging(arn, current, desired, (operation, request) -> ctx.requireUpdateCall(r, operation, request));
        tagging(arn, desired, current, (operation, request) -> ctx.undoneBy(r, operation, request));
    }

    private static void tagging(String arn, Map<String, String> current, Map<String, String> desired,
                                BiConsumer<String, JsonNode> requests) {
        CfnRollback.reconcileTags(current, current.keySet(), desired,
                dropped -> requests.accept("s3tables:UntagResource", MAPPER.createObjectNode()
                        .put("resourceArn", arn).set("tagKeys", MAPPER.valueToTree(dropped))),
                changed -> requests.accept("s3tables:TagResource", MAPPER.createObjectNode()
                        .put("resourceArn", arn).set("tags", MAPPER.valueToTree(changed))));
    }

    private static ObjectNode removing(String arn, Object removal) {
        return MAPPER.createObjectNode().put("tableBucketARN", arn).put("type", UNREFERENCED_FILE_REMOVAL)
                .set("value", MAPPER.valueToTree(removal));
    }

    private void provisionNamespace(StackResource r, JsonNode props, ProvisionContext ctx) {
        String bucketArn = required(ctx.resolveOptional(props, "TableBucketARN"), "TableBucketARN", NAMESPACE_TYPE);
        String namespace = required(ctx.resolveOptional(props, "Namespace"), "Namespace", NAMESPACE_TYPE);
        String id = bucketArn + NAMESPACE_SEPARATOR + namespace;

        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        if (ctx.isUpdate() && !stub) {
            if (!ctx.reusesPriorEntity(id)) {
                throw replacementNotSupported("Namespace and TableBucketARN");
            }
            service.getNamespace(bucketArn, namespace, ctx.region());
        } else {
            service.createNamespace(bucketArn, List.of(namespace), ctx.region());
        }
        r.setPhysicalId(id);
        if (stub) {
            recordCreatedFromStub(r, ctx);
        }
    }

    /**
     * The API's {@code encryptionConfiguration} for the template's {@code EncryptionConfiguration},
     * or null when the template has none. The service validates the algorithm and the key.
     */
    private static Map<String, String> encryption(JsonNode props, ProvisionContext ctx) {
        if (!props.has("EncryptionConfiguration")) {
            return null;
        }
        JsonNode config = ctx.engine().resolveNode(props.get("EncryptionConfiguration"));
        if (!config.isObject()) {
            return null;
        }
        Map<String, String> encryption = new LinkedHashMap<>();
        String algorithm = ctx.resolveOptional(config, "SSEAlgorithm");
        String keyArn = ctx.resolveOptional(config, "KMSKeyArn");
        if (algorithm != null && !algorithm.isEmpty()) {
            encryption.put("sseAlgorithm", algorithm);
        }
        if (keyArn != null && !keyArn.isEmpty()) {
            encryption.put("kmsKeyArn", keyArn);
        }
        return encryption;
    }

    /**
     * The API's maintenance configuration for the template's {@code UnreferencedFileRemoval}: its Status
     * as {@code enabled} or {@code disabled} and its two day counts under {@code settings}. Null when the
     * template has none or it names nothing. A Status other than Enabled or Disabled, or a day count below
     * one, is refused, as the schema allows no other.
     */
    private static Map<String, Object> unreferencedFileRemoval(JsonNode props, ProvisionContext ctx) {
        if (!props.has("UnreferencedFileRemoval")) {
            return null;
        }
        JsonNode config = ctx.engine().resolveNode(props.get("UnreferencedFileRemoval"));
        if (!config.isObject()) {
            return null;
        }
        ObjectNode value = MAPPER.createObjectNode();
        String status = ctx.resolveOptional(config, "Status");
        if (status != null && !status.isEmpty()) {
            if (!"Enabled".equals(status) && !"Disabled".equals(status)) {
                throw new AwsException("ValidationError",
                        "UnreferencedFileRemoval Status must be Enabled or Disabled, but was " + status + ".", 400);
            }
            value.put("status", status.toLowerCase(Locale.ROOT));
        }
        ObjectNode days = MAPPER.createObjectNode();
        putDays(days, "unreferencedDays", config, "UnreferencedDays", ctx);
        putDays(days, "noncurrentDays", config, "NoncurrentDays", ctx);
        if (!days.isEmpty()) {
            value.putObject("settings").set(UNREFERENCED_FILE_REMOVAL, days);
        }
        return value.isEmpty() ? null : members(value);
    }

    private static void putDays(ObjectNode days, String member, JsonNode config, String property,
                                ProvisionContext ctx) {
        Integer count = ctx.resolveOptionalInt(config, property);
        if (count == null) {
            return;
        }
        if (count < 1) {
            throw new AwsException("ValidationError",
                    "UnreferencedFileRemoval " + property + " must be at least 1, but was " + count + ".", 400);
        }
        days.put(member, count);
    }

    private void reconcileRemoval(String arn, Map<String, Object> desired, String region) {
        Object current = service.getTableBucket(arn, region).getMaintenanceConfigurations()
                .get(UNREFERENCED_FILE_REMOVAL);
        if (!desired.equals(current)) {
            service.putTableBucketMaintenance(arn, UNREFERENCED_FILE_REMOVAL, desired, region);
        }
    }

    private static Map<String, Object> members(JsonNode structure) {
        return structure.isObject() ? MAPPER.convertValue(structure, MEMBERS) : null;
    }

    private void reconcileEncryption(String arn, Map<String, String> desired, String region) {
        Object current = service.getTableBucket(arn, region).getEncryptionConfiguration();
        if (Objects.equals(current, desired)) {
            return;
        }
        if (desired == null) {
            service.deleteTableBucketEncryption(arn, region);
        } else {
            service.putTableBucketEncryption(arn, desired, region);
        }
    }

    /**
     * Drives the bucket's tags to {@code desired}. TagResource only adds, so a key that is to go has to
     * be untagged explicitly.
     */
    private void reconcileTags(String arn, Map<String, String> desired, String region) {
        Map<String, String> current = tagsOf(service.getTableBucket(arn, region));
        CfnRollback.reconcileTags(current, current.keySet(), desired,
                dropped -> service.untagResource(arn, dropped, region),
                changed -> service.tagResource(arn, changed, region));
    }

    /**
     * The dispatcher drops the stub's {@code Arn} once this provision returns, so the snapshot keeps it:
     * a rolled back resource has to read as a stub again.
     */
    private static void recordCreatedFromStub(StackResource r, ProvisionContext ctx) {
        CfnRollback.recordCreatedByUpdate(r, ctx, SNAPSHOT_ATTR);
        ObjectNode snapshot = (ObjectNode) CfnRollback.updateSnapshot(r, SNAPSHOT_ATTR);
        snapshot.put("stubArn", r.getAttributes().get("Arn"));
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
    }

    private static Map<String, String> tagsOf(TableBucket bucket) {
        return bucket.getTags() == null ? Map.of() : new LinkedHashMap<>(bucket.getTags());
    }

    /**
     * The settings an update puts back. The unreferenced file removal is kept only when the update
     * changes it and the bucket had one, as there is no call that removes one.
     */
    private ObjectNode snapshot(TableBucket bucket, String region, boolean cleans) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("arn", bucket.getArn());
        snapshot.put("region", region);
        snapshot.set("tags", MAPPER.valueToTree(tagsOf(bucket)));
        snapshot.set("encryption", MAPPER.valueToTree(bucket.getEncryptionConfiguration()));
        snapshot.set("storageClass", MAPPER.valueToTree(service.getTableBucketStorageClass(bucket.getArn(), region)));
        snapshot.put("metrics", bucket.isMetricsConfigurationEnabled());
        Object removal = bucket.getMaintenanceConfigurations().get(UNREFERENCED_FILE_REMOVAL);
        if (cleans && removal != null) {
            snapshot.set("unreferencedFileRemoval", MAPPER.valueToTree(removal));
        }
        return snapshot;
    }

    private void restore(JsonNode snapshot) {
        String arn = JsonNodes.asText(snapshot.path("arn"));
        String region = JsonNodes.asText(snapshot.path("region"));
        reconcileEncryption(arn, stringMap(snapshot.path("encryption")), region);
        Map<String, String> tags = stringMap(snapshot.path("tags"));
        reconcileTags(arn, tags == null ? Map.of() : tags, region);
        reconcileStorageClass(arn, stringMap(snapshot.path("storageClass")), region);
        if (snapshot.has("metrics")) {
            reconcileMetrics(arn, snapshot.path("metrics").asBoolean(false), region);
        }
        Map<String, Object> removal = members(snapshot.path("unreferencedFileRemoval"));
        if (removal != null) {
            reconcileRemoval(arn, removal, region);
        }
    }

    private static Map<String, String> stringMap(JsonNode node) {
        if (!node.isObject()) {
            return null;
        }
        Map<String, String> map = new LinkedHashMap<>();
        node.properties().forEach(entry -> map.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        return map;
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT_ATTR);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /**
     * Puts back the bucket settings the update started from, or deletes what an update from a stub
     * created. Nothing is written without a snapshot, so without one there is nothing to undo. The
     * snapshot is spent only once the undo succeeded.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return true;
        }
        if (CfnRollback.undoCreatedByUpdate(resource, snapshot, SNAPSHOT_ATTR, null,
                (createdId, region) -> delete(resource.getResourceType(), createdId, region))) {
            resource.getAttributes().remove("TableBucketARN");
            resource.getAttributes().put("Arn", CfnRollback.snapshotText(snapshot, "stubArn"));
            return true;
        }
        restore(snapshot);
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return true;
    }

    private static void recordBucket(StackResource r, TableBucket bucket) {
        r.setPhysicalId(bucket.getArn());
        r.getAttributes().put("TableBucketARN", bucket.getArn());
    }

    private static String required(String value, String property, String type) {
        if (value == null || value.isBlank()) {
            throw new AwsException("ValidationError", property + " is required for " + type + ".", 400);
        }
        return value;
    }

    private static AwsException replacementNotSupported(String property) {
        return new AwsException("ValidationError",
                "Updating " + property + " requires resource replacement, which is not supported.", 400);
    }

    /**
     * Without this the bucket or namespace outlives its stack. A bucket that still holds a namespace,
     * or a namespace that still holds a table, refuses to go as on AWS, and that failure is left to
     * surface on the stack delete.
     */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        if (BUCKET_TYPE.equals(resourceType)) {
            CfnDeletes.safeDelete("S3 Tables table bucket", physicalId,
                    () -> service.deleteTableBucket(physicalId, region), NOT_FOUND);
            return;
        }
        int separator = physicalId.indexOf(NAMESPACE_SEPARATOR);
        if (separator < 0) {
            return;
        }
        String bucketArn = physicalId.substring(0, separator);
        String namespace = physicalId.substring(separator + 1);
        CfnDeletes.safeDelete("S3 Tables namespace", physicalId,
                () -> service.deleteNamespace(bucketArn, namespace, region), NOT_FOUND);
    }
}
