package io.floci.aws.services.rds;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.docdb.DocDbService;
import io.floci.aws.services.neptune.NeptuneService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * The identifiers of clusters and instances, which RDS, DocumentDB and Neptune share as they share the {@code rds} ARNs
 * made of them: one "must be unique for all clusters (across Amazon RDS, Amazon Neptune, and Amazon DocumentDB) per AWS
 * account, per Region" (DocumentDB developer guide). A create asks here before its own service, on the API and from a
 * template.
 */
@ApplicationScoped
public class RdsFamilyIdentifiers {

    private final RdsService rds;
    private final DocDbService docDb;
    private final NeptuneService neptune;

    @Inject
    public RdsFamilyIdentifiers(RdsService rds, DocDbService docDb, NeptuneService neptune) {
        this.rds = rds;
        this.docDb = docDb;
        this.neptune = neptune;
    }

    /** Refuses the identifier of a new cluster that one of the three services holds in {@code region}. */
    public void requireFreeCluster(String id, String region) {
        if (rds.hasClusterOrInstance(id, null, region) || docDb.hasCluster(id, region) || neptune.hasCluster(id)) {
            throw new AwsException("DBClusterAlreadyExistsFault", "DB Cluster already exists", 400);
        }
    }

    /** Refuses the identifier of a new instance that one of the three services holds in {@code region}. */
    public void requireFreeInstance(String id, String region) {
        if (rds.hasClusterOrInstance(null, id, region) || docDb.hasInstance(id, region) || neptune.hasInstance(id)) {
            throw new AwsException("DBInstanceAlreadyExists", "DB instance already exists", 400);
        }
    }
}
