package io.floci.aws.services.rds.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/**
 * The settings of a DB instance that ModifyDBInstance changes with no effect on its data, as the instance holds them:
 * a null member is one it does not have. A CloudFormation rollback leaves the instance with those it is given.
 */
@RegisterForReflection
public record DbInstanceStoredSettings(int backupRetentionPeriod,
                                       String preferredBackupWindow,
                                       String preferredMaintenanceWindow,
                                       boolean copyTagsToSnapshot,
                                       boolean autoMinorVersionUpgrade,
                                       boolean multiAz,
                                       int promotionTier,
                                       String networkType,
                                       boolean deletionProtection,
                                       boolean publiclyAccessible,
                                       int monitoringInterval,
                                       String monitoringRoleArn,
                                       String databaseInsightsMode,
                                       boolean performanceInsightsEnabled,
                                       int performanceInsightsRetentionPeriod,
                                       String performanceInsightsKmsKeyId,
                                       String engineLifecycleSupport,
                                       List<String> enabledCloudwatchLogsExports,
                                       String storageType,
                                       Integer iops,
                                       Integer storageThroughput,
                                       Integer maxAllocatedStorage,
                                       String licenseModel,
                                       String caCertificateIdentifier,
                                       String optionGroupName,
                                       String parameterGroupName,
                                       Integer requestedPort,
                                       DbInstanceEngineState engineState) {

    public static DbInstanceStoredSettings of(DbInstance instance) {
        List<String> exports = instance.getEnabledCloudwatchLogsExports();
        return new DbInstanceStoredSettings(instance.getBackupRetentionPeriod(), instance.getPreferredBackupWindow(),
                instance.getPreferredMaintenanceWindow(), instance.isCopyTagsToSnapshot(),
                instance.isAutoMinorVersionUpgrade(), instance.isMultiAz(), instance.getPromotionTier(),
                instance.getNetworkType(), instance.isDeletionProtection(), instance.isPubliclyAccessible(), instance.getMonitoringInterval(),
                instance.getMonitoringRoleArn(), instance.getDatabaseInsightsMode(),
                instance.isPerformanceInsightsEnabled(), instance.getPerformanceInsightsRetentionPeriod(),
                instance.getPerformanceInsightsKmsKeyId(), instance.getEngineLifecycleSupport(),
                exports == null ? List.of() : List.copyOf(exports), instance.getStorageType(), instance.getIops(),
                instance.getStorageThroughput(), instance.getMaxAllocatedStorage(), instance.getLicenseModel(),
                instance.getCaCertificateIdentifier(), instance.getOptionGroupName(),
                instance.getParameterGroupName(), instance.getRequestedPort(), instance.getEngineState());
    }

    public void restoreTo(DbInstance instance) {
        instance.setBackupRetentionPeriod(backupRetentionPeriod);
        instance.setPreferredBackupWindow(preferredBackupWindow);
        instance.setPreferredMaintenanceWindow(preferredMaintenanceWindow);
        instance.setCopyTagsToSnapshot(copyTagsToSnapshot);
        instance.setAutoMinorVersionUpgrade(autoMinorVersionUpgrade);
        instance.setMultiAz(multiAz);
        instance.setPromotionTier(promotionTier);
        instance.setNetworkType(networkType);
        instance.setDeletionProtection(deletionProtection);
        instance.setPubliclyAccessible(publiclyAccessible);
        instance.setMonitoringInterval(monitoringInterval);
        instance.setMonitoringRoleArn(monitoringRoleArn);
        instance.setDatabaseInsightsMode(databaseInsightsMode);
        instance.setPerformanceInsightsEnabled(performanceInsightsEnabled);
        instance.setPerformanceInsightsRetentionPeriod(performanceInsightsRetentionPeriod);
        instance.setPerformanceInsightsKmsKeyId(performanceInsightsKmsKeyId);
        instance.setEngineLifecycleSupport(engineLifecycleSupport);
        instance.setEnabledCloudwatchLogsExports(enabledCloudwatchLogsExports);
        instance.setStorageType(storageType);
        instance.setIops(iops);
        instance.setStorageThroughput(storageThroughput);
        instance.setMaxAllocatedStorage(maxAllocatedStorage);
        instance.setLicenseModel(licenseModel);
        instance.setCaCertificateIdentifier(caCertificateIdentifier);
        instance.setOptionGroupName(optionGroupName);
        instance.setParameterGroupName(parameterGroupName);
        instance.setRequestedPort(requestedPort);
        // Absent from what was written before the instance had one.
        if (engineState != null) {
            instance.setEngineState(engineState);
        }
    }
}
