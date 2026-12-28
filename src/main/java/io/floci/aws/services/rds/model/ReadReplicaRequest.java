package io.floci.aws.services.rds.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;

/**
 * The CreateDBInstanceReadReplica request as the service consumes it. Every field but the replica's
 * identifier and one of the two sources, an instance or a Multi-AZ DB cluster, is optional; a null
 * means "inherit from the source", which is what AWS does for the instance class, storage, port,
 * parameter and option groups, subnet group and minor version upgrades.
 */
@RegisterForReflection
public record ReadReplicaRequest(String dbInstanceIdentifier,
                                 String sourceDbInstanceIdentifier,
                                 String dbInstanceClass,
                                 String availabilityZone,
                                 Boolean multiAz,
                                 Boolean autoMinorVersionUpgrade,
                                 String optionGroupName,
                                 String dbParameterGroupName,
                                 Boolean publiclyAccessible,
                                 String dbSubnetGroupName,
                                 List<String> vpcSecurityGroupIds,
                                 Boolean copyTagsToSnapshot,
                                 Boolean iamDatabaseAuthenticationEnabled,
                                 Integer allocatedStorage,
                                 String replicaMode,
                                 Map<String, String> tags,
                                 String storageType,
                                 String caCertificateIdentifier,
                                 Integer port,
                                 Integer iops,
                                 Integer storageThroughput,
                                 Boolean dedicatedLogVolume,
                                 String sourceDbClusterIdentifier) {

    /** The storage the request asks for. */
    public RequestedStorage storage() {
        return new RequestedStorage(allocatedStorage, storageType, iops, storageThroughput, dedicatedLogVolume);
    }

    public ReadReplicaRequest(String dbInstanceIdentifier,
            String sourceDbInstanceIdentifier,
            String dbInstanceClass,
            String availabilityZone,
            Boolean multiAz,
            Boolean autoMinorVersionUpgrade,
            String optionGroupName,
            String dbParameterGroupName,
            Boolean publiclyAccessible,
            String dbSubnetGroupName,
            List<String> vpcSecurityGroupIds,
            Boolean copyTagsToSnapshot,
            Boolean iamDatabaseAuthenticationEnabled,
            Integer allocatedStorage,
            String replicaMode,
            Map<String, String> tags,
            String storageType,
            String caCertificateIdentifier,
            Integer port) {
        this(dbInstanceIdentifier, sourceDbInstanceIdentifier, dbInstanceClass, availabilityZone, multiAz,
                autoMinorVersionUpgrade, optionGroupName, dbParameterGroupName, publiclyAccessible,
                dbSubnetGroupName, vpcSecurityGroupIds, copyTagsToSnapshot, iamDatabaseAuthenticationEnabled,
                allocatedStorage, replicaMode, tags, storageType, caCertificateIdentifier, port, null, null, null, null);
    }

    public ReadReplicaRequest(String dbInstanceIdentifier,
            String sourceDbInstanceIdentifier,
            String dbInstanceClass,
            String availabilityZone,
            Boolean multiAz,
            Boolean autoMinorVersionUpgrade,
            String optionGroupName,
            String dbParameterGroupName,
            Boolean publiclyAccessible,
            String dbSubnetGroupName,
            List<String> vpcSecurityGroupIds,
            Boolean copyTagsToSnapshot,
            Boolean iamDatabaseAuthenticationEnabled,
            Integer allocatedStorage,
            String replicaMode,
            Map<String, String> tags,
            String storageType,
            String caCertificateIdentifier) {
        this(dbInstanceIdentifier, sourceDbInstanceIdentifier, dbInstanceClass, availabilityZone, multiAz,
                autoMinorVersionUpgrade, optionGroupName, dbParameterGroupName, publiclyAccessible,
                dbSubnetGroupName, vpcSecurityGroupIds, copyTagsToSnapshot, iamDatabaseAuthenticationEnabled,
                allocatedStorage, replicaMode, tags, storageType, caCertificateIdentifier, null);
    }

    public ReadReplicaRequest(String dbInstanceIdentifier,
            String sourceDbInstanceIdentifier,
            String dbInstanceClass,
            String availabilityZone,
            Boolean multiAz,
            Boolean autoMinorVersionUpgrade,
            String optionGroupName,
            String dbParameterGroupName,
            Boolean publiclyAccessible,
            String dbSubnetGroupName,
            List<String> vpcSecurityGroupIds,
            Boolean copyTagsToSnapshot,
            Boolean iamDatabaseAuthenticationEnabled,
            Integer allocatedStorage,
            String replicaMode,
            Map<String, String> tags,
            String storageType) {
        this(dbInstanceIdentifier, sourceDbInstanceIdentifier, dbInstanceClass, availabilityZone, multiAz,
                autoMinorVersionUpgrade, optionGroupName, dbParameterGroupName, publiclyAccessible,
                dbSubnetGroupName, vpcSecurityGroupIds, copyTagsToSnapshot, iamDatabaseAuthenticationEnabled,
                allocatedStorage, replicaMode, tags, storageType, null);
    }

    public ReadReplicaRequest(String dbInstanceIdentifier,
            String sourceDbInstanceIdentifier,
            String dbInstanceClass,
            String availabilityZone,
            Boolean multiAz,
            Boolean autoMinorVersionUpgrade,
            String optionGroupName,
            String dbParameterGroupName,
            Boolean publiclyAccessible,
            String dbSubnetGroupName,
            List<String> vpcSecurityGroupIds,
            Boolean copyTagsToSnapshot,
            Boolean iamDatabaseAuthenticationEnabled,
            Integer allocatedStorage,
            String replicaMode,
            Map<String, String> tags) {
        this(dbInstanceIdentifier, sourceDbInstanceIdentifier, dbInstanceClass, availabilityZone, multiAz,
                autoMinorVersionUpgrade, optionGroupName, dbParameterGroupName, publiclyAccessible,
                dbSubnetGroupName, vpcSecurityGroupIds, copyTagsToSnapshot, iamDatabaseAuthenticationEnabled,
                allocatedStorage, replicaMode, tags, null, null);
    }
}
