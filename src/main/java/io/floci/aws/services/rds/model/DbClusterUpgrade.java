package io.floci.aws.services.rds.model;

/**
 * What a request to modify a DB cluster says of its engine version.
 *
 * @param engineVersion the version to upgrade to, null or blank where the request names none
 * @param allowMajorVersionUpgrade whether that may be another major version
 * @param clusterParameterGroup the DB cluster parameter group the cluster has with the new version, or null
 * @param instanceParameterGroup the DB parameter group its instances have after a major version upgrade, or null
 */
public record DbClusterUpgrade(String engineVersion, boolean allowMajorVersionUpgrade, String clusterParameterGroup,
                               String instanceParameterGroup) {
}
