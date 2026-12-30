package io.floci.aws.services.rds;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.docdb.DocDbService;
import io.floci.aws.services.docdb.model.DocDbInstance;
import io.floci.aws.services.neptune.NeptuneService;
import io.floci.aws.services.neptune.model.NeptuneInstance;
import io.floci.aws.services.rds.export.RdsExportTaskService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
     * As {@link #find}, and the DB instance a request names by its resource ID, the one member the table finds a DB
     * instance by (a point-in-time restore's {@code SourceDbiResourceId}, read where the request leaves its identifier
     * out), as RDS holds it for the caller; none for a resource ID it holds no instance of.
     */
    @Override
    public Optional<String> findByMembers(String type, List<String> members, List<String> names, String region) {
        if (DB_INSTANCE.equals(type)) {
            return names.size() == 1 ? rds.storedInstanceArnByResourceId(names.getFirst(), region) : Optional.empty();
        }
        return find(type, names, region);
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

    /** The engine, class and IOPS of the snapshot, DB instance or automated backup a request restores or copies. */
    @Override
    public Optional<String> ofSource(String source, String value, String member, String region) {
        return rds.instanceSource(source, value, region).map(from -> switch (member) {
            case "Engine" -> from.engine();
            case "DBInstanceClass" -> from.instanceClass();
            // As the reference has rds:Piops: "To indicate a DB instance that does not have PIOPS enabled, specify 0".
            case "Iops" -> Objects.requireNonNullElse(from.iops(), "0");
            default -> null;
        }).filter(held -> !held.isBlank());
    }

    /** A restore makes an instance of its source's engine, also for a request that asks for another. */
    @Override
    public boolean sourceDecides(String member) {
        return "Engine".equals(member);
    }

    @Override
    public Map<String, List<String>> recordedValues(String arn, Collection<String> members) {
        // The DB instances a cluster holds, as DeleteDBCluster's response describes it.
        List<String> held = members.contains(CLUSTER_MEMBERS) ? rds.storedClusterMembers(arn) : List.of();
        if (!held.isEmpty()) {
            return Map.of(CLUSTER_MEMBERS, held);
        }
        Map<String, List<String>> recorded = new LinkedHashMap<>();
        // The databases of a blue/green deployment, as DescribeBlueGreenDeployments names them.
        Map<String, String> reported = rds.storedBlueGreenDeployment(arn)
                .map(deployment -> Map.of(SOURCE, deployment.getSource(), TARGET, deployment.getTarget()))
                .orElseGet(() -> instanceMembers(arn));
        reported.forEach((member, value) -> {
            if (members.contains(member) && value != null && !value.isBlank()) {
                recorded.put(member, List.of(value));
            }
        });
        return recorded;
    }

    /** What DescribeDBInstances reports of the stored DB instance {@code arn} names, by member; empty for none. */
    private Map<String, String> instanceMembers(String arn) {
        Map<String, String> members = new LinkedHashMap<>();
        if (!AwsArnUtils.isArnFor(arn, "rds", "db")) {
            return members;
        }
        Optional<NeptuneInstance> graph = neptune.storedInstance(arn);
        if (graph.isPresent()) {
            return clusterInstanceMembers(graph.get().getDbInstanceClass(), GRAPH_ENGINE,
                    neptune.storageEncrypted(graph.get()));
        }
        Optional<DocDbInstance> document = documentDb.storedInstance(arn);
        if (document.isPresent()) {
            return clusterInstanceMembers(document.get().getDbInstanceClass(), DOCUMENT_ENGINE,
                    documentDb.storageEncrypted(document.get()));
        }
        rds.storedInstance(arn).ifPresent(instance -> {
            members.put("DBInstanceClass", instance.getDbInstanceClass());
            members.put("Engine", RdsQueryHandler.instanceEngine(instance));
            members.put("DBName", instance.getDbName());
            members.put("MultiAZ", String.valueOf(instance.isMultiAz()));
            members.put("Iops", RdsQueryHandler.iops(instance));
            members.put("StorageEncrypted", String.valueOf(instance.isStorageEncrypted()));
            members.put("AllocatedStorage", String.valueOf(instance.getAllocatedStorage()));
        });
        return members;
    }

    /** What Neptune or DocumentDB reports of an instance, whose storage is its cluster's and in no other zone. */
    private static Map<String, String> clusterInstanceMembers(String instanceClass, String engine, boolean encrypted) {
        Map<String, String> members = new LinkedHashMap<>();
        members.put("DBInstanceClass", instanceClass);
        members.put("Engine", engine);
        members.put("MultiAZ", "false");
        members.put("StorageEncrypted", String.valueOf(encrypted));
        return members;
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
