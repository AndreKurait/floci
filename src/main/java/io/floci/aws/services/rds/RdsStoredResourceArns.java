package io.floci.aws.services.rds;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.docdb.DocDbService;
import io.floci.aws.services.docdb.model.DocDbInstance;
import io.floci.aws.services.neptune.NeptuneService;
import io.floci.aws.services.neptune.model.NeptuneInstance;
import io.floci.aws.services.rds.export.RdsExportTaskService;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbClusterSnapshot;
import io.floci.aws.services.rds.model.DbInstance;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** The RDS ARN namespace is shared by RDS, DocumentDB and Neptune. */
@ApplicationScoped
public class RdsStoredResourceArns implements StoredResourceArns {
    private static final String DOCUMENT_ENGINE = "docdb";
    private static final String GRAPH_ENGINE = "neptune";
    private static final String CLUSTER_MEMBERS = "DBClusterMembers.DBInstanceIdentifier";
    private static final String SOURCE = "Source";
    private static final String TARGET = "Target";

    private static final Map<String, String> NAMED_ALIKE = Map.of(
            "TargetDBParameterGroupIdentifier", "DBParameterGroupName",
            "TargetDBClusterParameterGroupIdentifier", "DBClusterParameterGroupName",
            "TargetDBSnapshotIdentifier", "DBSnapshotIdentifier",
            "TargetDBClusterSnapshotIdentifier", "DBClusterSnapshotIdentifier",
            "TargetDbClusterIdentifier", "DBClusterIdentifier",
            "DbClusterIdentifier", "DBClusterIdentifier",
            "StaticMembers", "DBInstanceIdentifier",
            "ExcludedMembers", "DBInstanceIdentifier");
    private static final String DB_INSTANCE = "db";
    private static final String DB_CLUSTER = "cluster";

    private final RdsService rds;
    private final DocDbService documentDb;
    private final NeptuneService neptune;
    private final RdsExportTaskService exports;
    private final RegionResolver regionResolver;

    @Inject
    public RdsStoredResourceArns(RdsService rds, DocDbService documentDb, NeptuneService neptune,
                                 RdsExportTaskService exports, RegionResolver regionResolver) {
        this.rds = rds;
        this.documentDb = documentDb;
        this.neptune = neptune;
        this.exports = exports;
        this.regionResolver = regionResolver;
    }

    @Override
    public String namespace() {
        return "rds";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return rds.findStoredArn(type, names, region);
    }

    /**
     * As {@link #find}, and the DB instance or the DB cluster a request names by its resource ID, the one member the
     * table finds either by (a point-in-time restore's {@code SourceDbiResourceId} or
     * {@code SourceDbClusterResourceId}, read where the request leaves its identifier out), as RDS holds it for the
     * caller; none for a resource ID it holds none of.
     */
    @Override
    public Optional<String> findByMembers(String type, List<String> members, List<String> names, String region) {
        if (DB_INSTANCE.equals(type)) {
            return names.size() == 1 ? rds.storedInstanceArnByResourceId(names.getFirst(), region) : Optional.empty();
        }
        if (DB_CLUSTER.equals(type)) {
            return names.size() == 1 ? rds.storedClusterByResourceId(names.getFirst(), region)
                    .map(DbCluster::getDbClusterArn) : Optional.empty();
        }
        return find(type, names, region);
    }

    /**
     * As {@link #recordedValues}, and for the DB instance or the DB cluster found by its resource ID, what the one RDS
     * holds of that ID recorded: the live one's description, or what the automated backup kept of it in the Region
     * holds, the one retained after its deletion even where a live one of the same name holds its ARN now.
     */
    @Override
    public Map<String, List<String>> foundRecordedValues(String arn, String type, List<String> members,
                                                         List<String> names, String region,
                                                         Collection<String> recorded) {
        if (DB_INSTANCE.equals(type)) {
            return names.size() == 1 ? rds.storedInstanceByResourceId(names.getFirst(), region)
                    .map(instance -> only(instanceMembers(instance), recorded)).orElse(Map.of()) : Map.of();
        }
        if (DB_CLUSTER.equals(type)) {
            return names.size() == 1 ? rds.storedClusterByResourceId(names.getFirst(), region)
                    .map(cluster -> only(multiAzClusterMembers(cluster), recorded)).orElse(Map.of()) : Map.of();
        }
        return recordedValues(arn, recorded);
    }

    /** What Neptune or DocumentDB restores a cluster from is its own, as the request goes to the one that has it. */
    @Override
    public List<String> sourceArns(String operation, String member, String source, String region,
                                   List<String> named) {
        if ("SnapshotIdentifier".equals(member)) {
            if (neptune.hasClusterSnapshot(source)) {
                return List.of(neptune.getDbClusterSnapshot(source).dbClusterSnapshotArn());
            }
            if (documentDb.hasClusterSnapshot(source, region)) {
                return List.of(documentDb.getDbClusterSnapshot(source).getDbClusterSnapshotArn());
            }
        }
        if ("rds:RestoreDBClusterToPointInTime".equals(operation) && documentDb.hasCluster(source, region)) {
            return List.of(regionResolver.buildArn("rds", region, RdsResourceType.DB_CLUSTER.resource(source)));
        }
        return rds.sourceArns(operation, member, source, region, named);
    }

    @Override
    public Map<String, String> namedAlike() {
        return NAMED_ALIKE;
    }

    @Override
    public List<String> through(String member, String value, String region) {
        return switch (member) {
            case "ExportTaskIdentifier" -> exports.storedSourceArn(value, region).stream().toList();
            case "DbiResourceId" -> rds.instanceBackupArnOf(region, value).stream().toList();
            case "DbClusterResourceId" -> rds.clusterBackupArnOf(region, value).stream().toList();
            default -> List.of();
        };
    }

    @Override
    public Map<String, List<String>> recordedValues(String arn, Collection<String> members) {
        // The DB instances a cluster holds, as DeleteDBCluster's response describes it.
        List<String> held = members.contains(CLUSTER_MEMBERS) ? rds.storedClusterMembers(arn) : List.of();
        if (!held.isEmpty()) {
            return Map.of(CLUSTER_MEMBERS, held);
        }
        // The databases of a blue/green deployment, as DescribeBlueGreenDeployments names them.
        return rds.storedBlueGreenDeployment(arn)
                .map(deployment -> {
                    Map<String, List<String>> databases = new LinkedHashMap<>();
                    put(databases, SOURCE, deployment.getSource());
                    put(databases, TARGET, deployment.getTarget());
                    return only(databases, members);
                })
                .orElseGet(() -> only(recordMembers(arn).orElse(Map.of()), members));
    }

    private static Map<String, List<String>> only(Map<String, List<String>> recorded, Collection<String> members) {
        Map<String, List<String>> asked = new LinkedHashMap<>(recorded);
        asked.keySet().retainAll(members);
        return asked;
    }

    @Override
    public boolean held(String arn) {
        return recordMembers(arn).isPresent();
    }

    /**
     * What DescribeDBInstances reports of the stored DB instance {@code arn} names, by member; or, of those members,
     * what a DB instance or a DB cluster made from the snapshot, the cluster or the automated backup it names takes from
     * it: what a DB snapshot holds of the instance it was taken from, the class, the storage and the IOPS of a Multi-AZ
     * DB cluster, the class, the engine and the storage its snapshot reports, and the instance an automated backup is
     * of, as a restore from it reads it ({@link RdsService#storedBackupInstance}). A DB snapshot or a DB cluster on io1
     * or io2 from before its IOPS were kept, and a DB cluster snapshot on one of them, which reports none, record Iops
     * with no value: what it held is not known. What Neptune or DocumentDB holds under an ARN of the namespace is
     * recorded as that service describes it, whose clusters have no storage size and no IOPS. Empty for none held.
     */
    private Optional<Map<String, List<String>>> recordMembers(String arn) {
        if (AwsArnUtils.isArnFor(arn, "rds", "snapshot")) {
            return rds.storedSnapshot(arn).map(snapshot -> {
                Map<String, List<String>> members = new LinkedHashMap<>();
                put(members, "DBInstanceClass", snapshot.getDbInstanceClass());
                put(members, "Engine", RdsQueryHandler.snapshotEngine(snapshot));
                putIops(members, snapshot.getStorageType(), RdsQueryHandler.iops(snapshot));
                put(members, "AllocatedStorage", String.valueOf(snapshot.getAllocatedStorage()));
                put(members, "DBName", snapshot.getDbName());
                return members;
            });
        }
        if (AwsArnUtils.isArnFor(arn, "rds", "cluster-snapshot")) {
            return neptune.storedClusterSnapshot(arn).map(snapshot -> clusterMembers(GRAPH_ENGINE,
                            Boolean.TRUE.equals(snapshot.settings().storageEncrypted())))
                    .or(() -> documentDb.storedClusterSnapshot(arn)
                            .map(snapshot -> clusterMembers(DOCUMENT_ENGINE, snapshot.isStorageEncrypted())))
                    .or(() -> rds.storedClusterSnapshot(arn).map(RdsStoredResourceArns::clusterSnapshotMembers));
        }
        if (AwsArnUtils.isArnFor(arn, "rds", "cluster")) {
            return neptune.storedCluster(arn)
                    .map(cluster -> clusterMembers(GRAPH_ENGINE, cluster.isStorageEncrypted()))
                    .or(() -> documentDb.storedCluster(arn)
                            .map(cluster -> clusterMembers(DOCUMENT_ENGINE, cluster.isStorageEncrypted())))
                    .or(() -> rds.storedCluster(arn).map(RdsStoredResourceArns::multiAzClusterMembers));
        }
        if (AwsArnUtils.isArnFor(arn, "rds", "auto-backup")) {
            return rds.storedBackupInstance(arn).map(RdsStoredResourceArns::instanceMembers);
        }
        if (!AwsArnUtils.isArnFor(arn, "rds", "db")) {
            return Optional.empty();
        }
        Optional<NeptuneInstance> graph = neptune.storedInstance(arn);
        if (graph.isPresent()) {
            return Optional.of(clusterInstanceMembers(graph.get().getDbInstanceClass(), GRAPH_ENGINE,
                    neptune.storageEncrypted(graph.get())));
        }
        Optional<DocDbInstance> document = documentDb.storedInstance(arn);
        if (document.isPresent()) {
            return Optional.of(clusterInstanceMembers(document.get().getDbInstanceClass(), DOCUMENT_ENGINE,
                    documentDb.storageEncrypted(document.get())));
        }
        return rds.storedInstance(arn).map(RdsStoredResourceArns::instanceMembers);
    }

    /** What Neptune or DocumentDB describes of a cluster or a cluster snapshot of its own. */
    private static Map<String, List<String>> clusterMembers(String engine, boolean encrypted) {
        Map<String, List<String>> members = new LinkedHashMap<>();
        put(members, "Engine", engine);
        put(members, "StorageEncrypted", String.valueOf(encrypted));
        return members;
    }

    /** What a read replica of a Multi-AZ DB cluster, or a cluster restored to a point in its time, takes from it. */
    private static Map<String, List<String>> multiAzClusterMembers(DbCluster cluster) {
        Map<String, List<String>> members = new LinkedHashMap<>();
        putClusterClass(members, cluster.getDbClusterInstanceClass());
        put(members, "AllocatedStorage", text(cluster.getAllocatedStorage()));
        putIops(members, cluster.getStorageType(), text(cluster.getIops()));
        return members;
    }

    /** What a DB instance or a DB cluster restored from a DB cluster snapshot takes from it. */
    private static Map<String, List<String>> clusterSnapshotMembers(DbClusterSnapshot snapshot) {
        Map<String, List<String>> members = new LinkedHashMap<>();
        putClusterClass(members, snapshot.getDbClusterInstanceClass());
        put(members, "Engine", snapshot.getEngineIdentifier());
        putIops(members, snapshot.getStorageType(), null);
        put(members, "AllocatedStorage", String.valueOf(snapshot.getAllocatedStorage()));
        put(members, "DBName", snapshot.getDatabaseName());
        return members;
    }

    /** Puts the class of a Multi-AZ DB cluster's instances as an instance made from it has it, and as a cluster has. */
    private static void putClusterClass(Map<String, List<String>> members, String instanceClass) {
        put(members, "DBInstanceClass", instanceClass);
        put(members, "DBClusterInstanceClass", instanceClass);
    }

    /** What DescribeDBInstances reports of {@code instance}, by member. */
    private static Map<String, List<String>> instanceMembers(DbInstance instance) {
        Map<String, List<String>> members = new LinkedHashMap<>();
        put(members, "DBInstanceClass", instance.getDbInstanceClass());
        put(members, "Engine", RdsQueryHandler.instanceEngine(instance));
        put(members, "DBName", instance.getDbName());
        put(members, "MultiAZ", String.valueOf(instance.isMultiAz()));
        put(members, "Iops", RdsQueryHandler.iops(instance));
        put(members, "StorageEncrypted", String.valueOf(instance.isStorageEncrypted()));
        put(members, "AllocatedStorage", String.valueOf(instance.getAllocatedStorage()));
        return members;
    }

    /** What Neptune or DocumentDB reports of an instance, whose storage is its cluster's and in no other zone. */
    private static Map<String, List<String>> clusterInstanceMembers(String instanceClass, String engine,
                                                                    boolean encrypted) {
        Map<String, List<String>> members = new LinkedHashMap<>();
        put(members, "DBInstanceClass", instanceClass);
        put(members, "Engine", engine);
        put(members, "MultiAZ", "false");
        put(members, "StorageEncrypted", String.valueOf(encrypted));
        return members;
    }

    /** {@code value} as text, none for none. */
    private static String text(Integer value) {
        return value == null ? null : String.valueOf(value);
    }

    /** Puts {@code value} in {@code members} as what {@code member} records, unless it is none or blank. */
    private static void put(Map<String, List<String>> members, String member, String value) {
        if (value != null && !value.isBlank()) {
            members.put(member, List.of(value));
        }
    }

    /** Puts what a snapshot reports as its IOPS, which it holds without a value where it is on io1 or io2 with none. */
    private static void putIops(Map<String, List<String>> members, String storageType, String reported) {
        put(members, "Iops", reported);
        if (reported == null && ("io1".equals(storageType) || "io2".equals(storageType))) {
            members.put("Iops", List.of());
        }
    }

    /** Whether RDS, DocumentDB or Neptune holds the resource; unknown for an ARN none finds anything under. */
    @Override
    public Optional<Boolean> holds(String arn) {
        return neptune.storedTags(arn).isPresent() || documentDb.storedResourceTags(arn).isPresent() || rds.holds(arn)
                ? Optional.of(true) : Optional.empty();
    }

    /**
     * The DB instance or cluster a describe finds by a name in another letter case than it is stored in: RDS's, as the
     * request goes to Neptune only for the exact name. Any other call acts on the resource of exactly the name, or
     * makes one under it.
     */
    @Override
    public Optional<String> resolveNamedForOperation(String operation, String type, String name, String region) {
        RdsResourceType named = RdsResourceType.forKind(type);
        if (!operation.startsWith("rds:Describe")
                || named != RdsResourceType.DB_INSTANCE && named != RdsResourceType.DB_CLUSTER) {
            return Optional.empty();
        }
        String arn = regionResolver.buildArn("rds", region, named.resource(name));
        return holds(arn).isPresent() ? Optional.empty() : rds.describedArn(arn).or(() -> neptune.describedArn(arn));
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        // Match Query dispatch precedence, including an owner's empty tag set after untagging.
        return neptune.storedTags(arn).or(() -> documentDb.storedResourceTags(arn))
                .orElseGet(() -> rds.storedTags(arn));
    }
}
