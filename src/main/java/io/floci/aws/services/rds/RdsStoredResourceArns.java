package io.floci.aws.services.rds;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.docdb.DocDbService;
import io.floci.aws.services.neptune.NeptuneService;
import io.floci.aws.services.rds.export.RdsExportTaskService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** The RDS ARN namespace is shared by RDS, DocumentDB and Neptune. */
@ApplicationScoped
public class RdsStoredResourceArns implements StoredResourceArns {
    private static final String CLUSTER_MEMBERS = "DBClusterMembers.DBInstanceIdentifier";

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
        if (RdsResourceType.DB_SNAPSHOT.stem().equals(type) && names.size() == 1) {
            return documentDb.findStoredSnapshotArn(names.getFirst(), region)
                    .or(() -> rds.findStoredArn(type, names, region));
        }
        return rds.findStoredArn(type, names, region);
    }

    /** A name that fills a DB snapshot's ARN is a DB snapshot's; {@link #find} looks for a cluster's snapshot too. */
    @Override
    public Optional<String> findByVariables(String type, Map<String, String> variables, String region) {
        return RdsResourceType.DB_SNAPSHOT.stem().equals(type) ? Optional.empty()
                : StoredResourceArns.super.findByVariables(type, variables, region);
    }

    @Override
    public List<String> through(String member, String value, String region) {
        return "ExportTaskIdentifier".equals(member)
                ? exports.storedSourceArn(value, region).stream().toList() : List.of();
    }

    @Override
    public Map<String, List<String>> recordedValues(String arn, Collection<String> members) {
        // The DB instances a cluster holds, as DeleteDBCluster's response describes it.
        List<String> held = members.contains(CLUSTER_MEMBERS) ? rds.storedClusterMembers(arn) : List.of();
        return held.isEmpty() ? Map.of() : Map.of(CLUSTER_MEMBERS, held);
    }

    /** Whether RDS or DocumentDB holds the resource; unknown for any other ARN, which may name a Neptune record. */
    @Override
    public Optional<Boolean> holds(String arn) {
        return documentDb.storedResourceTags(arn).isPresent() || rds.holds(arn) ? Optional.of(true) : Optional.empty();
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
        return holds(arn).isPresent() || heldByNeptune(arn) ? Optional.empty() : rds.describedArn(arn);
    }

    private boolean heldByNeptune(String arn) {
        String resource = AwsArnUtils.resourceIfArnFor(arn, "rds").orElse("");
        String cluster = RdsResourceType.DB_CLUSTER.prefix();
        String instance = RdsResourceType.DB_INSTANCE.prefix();
        return resource.startsWith(cluster) && neptune.hasCluster(resource.substring(cluster.length()))
                || resource.startsWith(instance) && neptune.hasInstance(resource.substring(instance.length()));
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        // Match Query dispatch precedence, including an owner's empty tag set after untagging.
        return neptune.storedTags(arn).or(() -> documentDb.storedResourceTags(arn))
                .orElseGet(() -> rds.storedTags(arn));
    }
}
