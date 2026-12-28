package io.floci.aws.core.common;

import io.floci.aws.services.docdb.DocDbResourceType;
import io.floci.aws.services.neptune.NeptuneResourceType;
import io.floci.aws.services.rds.RdsResourceType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.util.Collection;
import java.util.regex.Pattern;

/**
 * Query-protocol operations that RDS, DocumentDB, and Neptune answer identically, since
 * DocumentDB and Neptune both accept the RDS-family wire protocol and claim compatibility for
 * these operations. Real SDKs sign DocumentDB and Neptune requests with the "rds" scope and can
 * land on any of the three handlers, so a correction here reaches all of them at once.
 */
public final class RdsFamilyQuerySupport {

    private static final int MAX_SNAPSHOT_IDENTIFIER_LENGTH = 255;
    private static final Pattern SNAPSHOT_IDENTIFIER = Pattern.compile("[a-zA-Z](-?[a-zA-Z0-9])*");

    private RdsFamilyQuerySupport() {
    }

    /**
     * The identifier of the snapshot that a delete of a DB instance or DB cluster takes first, or null when the
     * request skips it. "If SkipFinalSnapshot is disabled, you must specify a value for the FinalDBSnapshotIdentifier
     * parameter", and giving both "results in an error"
     * (https://docs.aws.amazon.com/AmazonRDS/latest/APIReference/API_DeleteDBCluster.html).
     */
    public static String finalSnapshot(MultivaluedMap<String, String> params) {
        String identifier = params.getFirst("FinalDBSnapshotIdentifier");
        boolean named = identifier != null && !identifier.isBlank();
        if (skipsFinalSnapshot(params)) {
            if (named) {
                throw new AwsException("InvalidParameterCombination",
                        "FinalDBSnapshotIdentifier cannot be specified when SkipFinalSnapshot is enabled.", 400);
            }
            return null;
        }
        if (!named) {
            throw new AwsException("InvalidParameterCombination",
                    "FinalDBSnapshotIdentifier is required unless SkipFinalSnapshot is specified.", 400);
        }
        if (identifier.length() > MAX_SNAPSHOT_IDENTIFIER_LENGTH
                || !SNAPSHOT_IDENTIFIER.matcher(identifier).matches()) {
            throw new AwsException("InvalidParameterValue", "The parameter FinalDBSnapshotIdentifier is not a valid"
                    + " identifier. Identifiers must begin with a letter; must contain only ASCII letters, digits, and"
                    + " hyphens; and must not end with a hyphen or contain two consecutive hyphens.", 400);
        }
        return identifier;
    }

    /** Whether a delete's {@code SkipFinalSnapshot} is enabled; one that is neither true nor false is refused. */
    public static boolean skipsFinalSnapshot(MultivaluedMap<String, String> params) {
        String skip = params.getFirst("SkipFinalSnapshot");
        if (skip == null || "false".equalsIgnoreCase(skip)) {
            return false;
        }
        if ("true".equalsIgnoreCase(skip)) {
            return true;
        }
        throw new AwsException("InvalidParameterValue", "SkipFinalSnapshot must be true or false.", 400);
    }

    /**
     * Whether an instance belongs to one of the clusters a {@code db-cluster-id} filter names, the way
     * DescribeDBInstances applies it: a value is a cluster identifier (matched without regard to case) or the ARN
     * of a cluster of any of the three services, which counts only when it names the region and account of the
     * instance's own ARN, as an ARN of another scope names another cluster. An empty filter matches every
     * instance; an instance outside any cluster matches only that.
     */
    public static boolean inCluster(String instanceClusterId, String instanceArn, Collection<String> clusterFilter) {
        if (clusterFilter == null || clusterFilter.isEmpty()) {
            return true;
        }
        if (instanceClusterId == null || instanceClusterId.isBlank()) {
            return false;
        }
        for (String wanted : clusterFilter) {
            if (instanceClusterId.equalsIgnoreCase(clusterIdentifier(wanted, instanceArn))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Refuses a create that names no {@code Engine}, which CreateDBInstance and CreateDBCluster require of all three
     * services: {@code rds:DatabaseEngine} compares the one the request gives, so none is chosen for it.
     */
    public static void requireEngine(String engine) {
        if (engine == null || engine.isBlank()) {
            throw new AwsException("MissingParameter", "The request must contain the parameter Engine.", 400);
        }
    }

    /** As {@link #requireEngine(String)}, for a service of the one engine {@code own}, in any letter case. */
    public static void requireEngine(String engine, String own) {
        requireEngine(engine);
        if (!own.equalsIgnoreCase(engine)) {
            throw new AwsException("InvalidParameterValue", "Engine must be " + own + ".", 400);
        }
    }

    /** The identifier a filter value names: the value itself, or the identifier of a cluster ARN in the instance's scope. */
    private static String clusterIdentifier(String wanted, String instanceArn) {
        if (!AwsArnUtils.isArn(wanted)) {
            return wanted;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(wanted);
        boolean clusterArn = switch (arn.service()) {
            case "rds" -> RdsResourceType.DB_CLUSTER.stem().equals(arn.resourceType());
            case "docdb" -> DocDbResourceType.CLUSTER.stem().equals(arn.resourceType());
            case "neptune" -> NeptuneResourceType.CLUSTER.stem().equals(arn.resourceType());
            default -> false;
        };
        boolean sameScope = !AwsArnUtils.isArn(instanceArn)
                || (arn.region().equals(AwsArnUtils.parse(instanceArn).region())
                && arn.accountId().equals(AwsArnUtils.parse(instanceArn).accountId()));
        return clusterArn && sameScope ? arn.resourceAfterType() : wanted;
    }

    /**
     * Answers DescribeGlobalClusters the same way for all three services: global clusters are
     * not modeled, so the response is always an empty list, once MaxRecords,
     * GlobalClusterIdentifier, and Marker have been validated the way a live account would.
     *
     * <p>MaxRecords is rejected before the identifier is looked up, and a marker after it, the
     * order a live account applies them in. Naming a specific identifier is a different question
     * from listing none, and AWS errors on it. Filters are accepted without validation, since the
     * answer is empty for every name AWS accepts, and a partial list of accepted names would
     * reject filters a live account allows.
     */
    public static Response handleDescribeGlobalClusters(Logger log, MultivaluedMap<String, String> params) {
        String maxRecords = params.getFirst("MaxRecords");
        if (maxRecords != null && !maxRecords.isBlank()) {
            int max = -1;
            try {
                max = Integer.parseInt(maxRecords.trim());
            } catch (NumberFormatException e) {
                log.debugv("Non-numeric MaxRecords {0} on DescribeGlobalClusters", maxRecords);
            }
            if (max < 20 || max > 100) {
                throw new AwsException("InvalidParameterValue",
                        "Invalid value " + maxRecords + " for MaxRecords. Must be between 20 and 100", 400);
            }
        }
        String identifier = params.getFirst("GlobalClusterIdentifier");
        if (identifier != null && !identifier.isBlank()) {
            throw new AwsException("GlobalClusterNotFoundFault",
                    "Global cluster '" + identifier + "' not found", 404);
        }
        String marker = params.getFirst("Marker");
        if (marker != null && !marker.isBlank()) {
            throw new AwsException("InvalidParameterValue", "The request token is invalid.", 400);
        }
        String xml = new XmlBuilder().start("GlobalClusters").end("GlobalClusters").build();
        return Response.ok(AwsQueryResponse.envelope("DescribeGlobalClusters", AwsNamespaces.RDS, xml)).build();
    }
}
