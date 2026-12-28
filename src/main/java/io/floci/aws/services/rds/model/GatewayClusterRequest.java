package io.floci.aws.services.rds.model;

import java.util.List;
import java.util.Map;

/**
 * A CreateDBCluster request for a DB cluster without VPC networking, as the service consumes it. Its master user signs
 * in with IAM, so it has no password to give, and it is in no VPC, global cluster or replication.
 */
public record GatewayClusterRequest(String dbClusterIdentifier,
                                    String engine,
                                    String engineVersion,
                                    String masterUsername,
                                    String databaseName,
                                    String dbClusterParameterGroupName,
                                    List<String> availabilityZones,
                                    Double serverlessV2MinCapacity,
                                    Double serverlessV2MaxCapacity,
                                    Integer serverlessV2SecondsUntilAutoPause,
                                    String engineMode,
                                    boolean storageEncrypted,
                                    Integer port,
                                    boolean deletionProtection,
                                    Map<String, String> tags) {
}
