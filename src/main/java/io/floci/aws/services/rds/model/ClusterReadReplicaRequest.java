package io.floci.aws.services.rds.model;

import java.util.Map;

/**
 * A CreateDBCluster request that names a {@code ReplicationSourceIdentifier}, as the service consumes it. The master
 * user, its password and the database are the source's, so a request that names one of them is refused, and so is one
 * that names a global cluster. A null {@code engineVersion} is the engine's default version.
 */
public record ClusterReadReplicaRequest(String dbClusterIdentifier,
                                        String sourceArn,
                                        String engine,
                                        String engineVersion,
                                        String masterUsername,
                                        String masterUserPassword,
                                        String databaseName,
                                        String globalClusterIdentifier,
                                        boolean iamDatabaseAuthenticationEnabled,
                                        String dbClusterParameterGroupName,
                                        String dbSubnetGroupName,
                                        String availabilityZone,
                                        boolean multiAz,
                                        Double serverlessV2MinCapacity,
                                        Double serverlessV2MaxCapacity,
                                        Integer serverlessV2SecondsUntilAutoPause,
                                        boolean manageMasterUserPassword,
                                        String masterUserSecretKmsKeyId,
                                        String engineMode,
                                        boolean storageEncrypted,
                                        String kmsKeyId,
                                        Integer port,
                                        boolean deletionProtection,
                                        Map<String, String> tags) {
}
