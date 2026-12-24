package io.floci.aws.services.rds;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.docdb.DocDbService;
import io.floci.aws.services.neptune.NeptuneService;
import io.floci.aws.services.rds.integration.RdsIntegrationService;
import io.floci.aws.services.rds.model.DbInstance;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The identifiers of clusters and instances, which RDS, DocumentDB and Neptune share as they share the {@code rds} ARNs
 * made of them: one "must be unique for all clusters (across Amazon RDS, Amazon Neptune, and Amazon DocumentDB) per AWS
 * account, per Region" (DocumentDB developer guide). A create asks here before its own service, on the API and from a
 * template, and so does a request that renames one.
 */
@ApplicationScoped
public class RdsFamilyIdentifiers {

    private static final int MAX_LENGTH = 63;
    private static final Pattern IDENTIFIER = Pattern.compile("[a-zA-Z](-?[a-zA-Z0-9])*");

    private final RdsService rds;
    private final DocDbService docDb;
    private final NeptuneService neptune;
    private final RdsIntegrationService integrations;

    @Inject
    public RdsFamilyIdentifiers(RdsService rds, DocDbService docDb, NeptuneService neptune,
                                RdsIntegrationService integrations) {
        this.rds = rds;
        this.docDb = docDb;
        this.neptune = neptune;
        this.integrations = integrations;
    }

    /** Refuses the identifier of a new cluster that one of the three services holds in {@code region}. */
    public void requireFreeCluster(String id, String region) {
        if (holdsCluster(id, region)) {
            throw new AwsException("DBClusterAlreadyExistsFault", "DB Cluster already exists", 400);
        }
    }

    /** Refuses the identifier of a new instance that one of the three services holds in {@code region}. */
    public void requireFreeInstance(String id, String region) {
        if (holdsInstance(id, region)) {
            throw instanceExists();
        }
    }

    /**
     * Refuses a request that gives the cluster {@code id} the new identifier {@code newId}, before any of the request
     * is carried out, when the cluster cannot take it: a malformed one, one that another cluster of the three services
     * holds, and any while the cluster is not available or has a zero-ETL integration. With no new identifier, with
     * the one the cluster has, or with no such cluster there is nothing to refuse.
     */
    public void requireClusterRename(String id, String newId, String region) {
        if (newId == null || !holdsCluster(id, region)) {
            return;
        }
        requireValid(newId, "NewDBClusterIdentifier", "Invalid database cluster identifier:  ");
        String name = newId.toLowerCase(Locale.ROOT);
        if (name.equals(id)) {
            return;
        }
        if (holdsCluster(name, region)) {
            throw clusterExists(name);
        }
        if (neptune.hasCluster(id)) {
            neptune.requireRenamableCluster(id);
        } else if (docDb.hasCluster(id, region)) {
            docDb.requireRenamableCluster(id);
        } else {
            rds.requireRenamableCluster(id, region);
            if (integrations.hasIntegrationOf(rds.getDbCluster(id, region).getDbClusterArn())) {
                throw new AwsException("InvalidDBClusterStateFault",
                        "DB cluster " + id + " has a zero-ETL integration and cannot be renamed.", 400);
            }
        }
    }

    /** As {@link #requireClusterRename} for an instance, whose cluster may not have a zero-ETL integration either. */
    public void requireInstanceRename(String id, String newId, String region) {
        if (newId == null || !holdsInstance(id, region)) {
            return;
        }
        requireValid(newId, "NewDBInstanceIdentifier", "Invalid database identifier:  ");
        String name = newId.toLowerCase(Locale.ROOT);
        if (name.equals(id)) {
            return;
        }
        if (holdsInstance(name, region)) {
            throw instanceExists();
        }
        if (neptune.hasInstance(id)) {
            neptune.requireRenamableInstance(id);
        } else if (docDb.hasInstance(id, region)) {
            docDb.requireRenamableInstance(id);
        } else {
            rds.requireRenamableInstance(id, region);
            if (hasIntegration(rds.getDbInstance(id, region), region)) {
                throw new AwsException("InvalidDBInstanceState",
                        "DB instance " + id + " has a zero-ETL integration and cannot be renamed.", 400);
            }
        }
    }

    private boolean hasIntegration(DbInstance instance, String region) {
        String clusterId = instance.getDbClusterIdentifier();
        return integrations.hasIntegrationOf(instance.getDbInstanceArn())
                || rds.hasClusterOrInstance(clusterId, null, region)
                && integrations.hasIntegrationOf(rds.getDbCluster(clusterId, region).getDbClusterArn());
    }

    private boolean holdsCluster(String id, String region) {
        return rds.hasClusterOrInstance(id, null, region) || docDb.hasCluster(id, region) || neptune.hasCluster(id);
    }

    private boolean holdsInstance(String id, String region) {
        return rds.hasClusterOrInstance(null, id, region) || docDb.hasInstance(id, region) || neptune.hasInstance(id);
    }

    /** RDS's answer to a rename onto the identifier of another cluster. */
    public static AwsException clusterExists(String id) {
        return new AwsException("DBClusterAlreadyExistsFault", "DB Cluster with identifier " + id
                + " already exists, please pick another identifier.", 400);
    }

    public static AwsException instanceExists() {
        return new AwsException("DBInstanceAlreadyExists", "DB instance already exists", 400);
    }

    private static void requireValid(String id, String parameter, String invalid) {
        if (id.isEmpty() || !Character.isLetter(id.charAt(0)) || id.length() > MAX_LENGTH) {
            throw new AwsException("InvalidParameterValue", invalid + id, 400);
        }
        if (!IDENTIFIER.matcher(id).matches()) {
            throw new AwsException("InvalidParameterValue", "The parameter " + parameter + " is not a valid identifier."
                    + " Identifiers must begin with a letter; must contain only ASCII letters, digits, and hyphens; and"
                    + " must not end with a hyphen or contain two consecutive hyphens.", 400);
        }
    }
}
