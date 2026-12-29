package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbClusterEngineSettings;
import io.floci.aws.services.rds.model.DbClusterMonitoringSettings;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The DB cluster settings a template sets that {@link RdsService} stores through a setter of its own,
 * once the cluster exists: the backup retention period, copying tags to snapshots, the log types
 * exported to CloudWatch Logs, the Performance Insights and Database Insights members, and the
 * storage, network, lifecycle, backtrack and write forwarding members of {@link DbClusterEngineSettings}, and the
 * Enhanced Monitoring pair, the key that encrypts the Performance Insights data, and how the master
 * user signs in, which a cluster that is created without a source has from the start. A null member
 * is one the template does not declare, which is left as it is; a log type list is the whole set
 * wanted, so an empty one clears it. The monitoring role is stored here without a check of who may
 * pass it: the provisioner makes that check before it sends the role, and does not make it for a
 * role a rollback puts back. The insights key is judged by the service, which refuses one it
 * cannot use, as the cluster API does.
 */
record DbClusterApiSettings(Integer backupRetentionPeriod, Boolean copyTagsToSnapshot, List<String> logExports,
                            Boolean performanceInsightsEnabled, Integer performanceInsightsRetentionPeriod,
                            String databaseInsightsMode, DbClusterEngineSettings engineSettings,
                            Integer monitoringInterval, String monitoringRoleArn,
                            String performanceInsightsKmsKeyId, String masterUserAuthenticationType) {

    static final DbClusterApiSettings NONE = new DbClusterApiSettings(
            null, null, null, null, null, null, DbClusterEngineSettings.NONE, null, null, null, null);

    private static final int DEFAULT_BACKUP_RETENTION_PERIOD = 1;

    /** Not {@code settings}: an instance's rollback record keeps its stored settings under that name. */
    private static final String KEY = "clusterSettings";

    /**
     * What the rollback of an update with these settings changes on {@code cluster} although the previous template does
     * not declare it. AWS's handler sends the default retention period whenever a template leaves it out, and turns off
     * the log types and the local write forwarding that only the failed update declared. For every other setting it
     * sends nothing, so the update's value stays:
     * https://github.com/aws-cloudformation/aws-cloudformation-resource-providers-rds/blob/5a410e843efb90076c1c4d322707bc989e5a058b/aws-rds-dbcluster/src/main/java/software/amazon/rds/dbcluster/Translator.java#L306-L420
     */
    DbClusterApiSettings undeclaredBefore(DbCluster cluster) {
        return defaults(logExports == null ? null : List.copyOf(cluster.getEnabledCloudwatchLogsExports()));
    }

    /**
     * What an update sends for settings its template leaves out, these being the ones of the previous template, by the
     * same source: the default retention period, {@code cluster}'s log types without the ones that the previous
     * template named, and no local write forwarding where that turned it on. The other settings are not sent, so the
     * cluster keeps them.
     */
    DbClusterApiSettings leftOut(DbCluster cluster) {
        List<String> others = null;
        if (logExports != null) {
            others = new ArrayList<>(cluster.getEnabledCloudwatchLogsExports());
            others.removeAll(logExports);
        }
        return defaults(others);
    }

    /**
     * What {@code cluster} has of the settings that these change, for a rollback that cannot read them in the previous
     * template any more.
     */
    DbClusterApiSettings heldBy(DbCluster cluster) {
        DbClusterEngineSettings engine = engineSettings;
        return new DbClusterApiSettings(
                heldIf(backupRetentionPeriod, cluster.getBackupRetentionPeriod()),
                heldIf(copyTagsToSnapshot, cluster.isCopyTagsToSnapshot()),
                heldIf(logExports, List.copyOf(cluster.getEnabledCloudwatchLogsExports())),
                heldIf(performanceInsightsEnabled, cluster.isPerformanceInsightsEnabled()),
                // an update that turns Performance Insights off ends the period without naming it
                heldIf(performanceInsightsRetentionPeriod != null
                        ? performanceInsightsRetentionPeriod : performanceInsightsEnabled,
                        cluster.getPerformanceInsightsRetentionPeriod()),
                heldIf(databaseInsightsMode, cluster.getDatabaseInsightsMode()),
                new DbClusterEngineSettings(
                        heldIf(engine.storageType(), cluster.getStorageType()),
                        heldIf(engine.networkType(), cluster.getNetworkType()),
                        heldIf(engine.engineLifecycleSupport(), cluster.getEngineLifecycleSupport()),
                        heldIf(engine.autoMinorVersionUpgrade(), cluster.getAutoMinorVersionUpgrade()),
                        heldIf(engine.backtrackWindow(), cluster.getBacktrackWindow()),
                        heldIf(engine.allocatedStorage(), cluster.getAllocatedStorage()),
                        heldIf(engine.iops(), cluster.getIops()),
                        heldIf(engine.dbClusterInstanceClass(), cluster.getDbClusterInstanceClass()),
                        heldIf(engine.localWriteForwarding(),
                                Boolean.TRUE.equals(cluster.getLocalWriteForwarding())),
                        heldIf(engine.globalWriteForwarding(),
                                Boolean.TRUE.equals(cluster.getGlobalWriteForwarding()))),
                heldIf(monitoringInterval, cluster.getMonitoringInterval()),
                heldIf(monitoringRoleArn, cluster.getMonitoringRoleArn()),
                heldIf(performanceInsightsKmsKeyId, cluster.getPerformanceInsightsKmsKeyId()),
                heldIf(masterUserAuthenticationType, cluster.getMasterUserAuthenticationType()));
    }

    private static <T> T heldIf(Object change, T held) {
        return change == null ? null : held;
    }

    private DbClusterApiSettings defaults(List<String> logTypes) {
        return new DbClusterApiSettings(DEFAULT_BACKUP_RETENTION_PERIOD, null, logTypes, null, null, null,
                DbClusterEngineSettings.NONE.withLocalWriteForwarding(
                        Boolean.TRUE.equals(engineSettings.localWriteForwarding()) ? false : null),
                null, null, null, null);
    }

    /** These settings, with what {@link #leftOut} gives in {@code other} where these declare none. */
    DbClusterApiSettings orElse(DbClusterApiSettings other) {
        DbClusterEngineSettings engine = engineSettings.localWriteForwarding() != null ? engineSettings
                : engineSettings.withLocalWriteForwarding(other.engineSettings().localWriteForwarding());
        return new DbClusterApiSettings(
                backupRetentionPeriod != null ? backupRetentionPeriod : other.backupRetentionPeriod(),
                copyTagsToSnapshot, logExports != null ? logExports : other.logExports(), performanceInsightsEnabled,
                performanceInsightsRetentionPeriod, databaseInsightsMode, engine, monitoringInterval,
                monitoringRoleArn, performanceInsightsKmsKeyId, masterUserAuthenticationType);
    }

    /**
     * These settings without the ones that {@code unsent} names, of the three that AWS's handler compares with the
     * previous template: the log types, how the master user signs in and the local forwarding of writes.
     */
    DbClusterApiSettings without(Set<String> unsent) {
        return new DbClusterApiSettings(backupRetentionPeriod, copyTagsToSnapshot,
                unsent.contains("EnableCloudwatchLogsExports") ? null : logExports,
                performanceInsightsEnabled, performanceInsightsRetentionPeriod, databaseInsightsMode,
                unsent.contains("EnableLocalWriteForwarding") ? engineSettings.withLocalWriteForwarding(null)
                        : engineSettings,
                monitoringInterval, monitoringRoleArn, performanceInsightsKmsKeyId,
                unsent.contains("MasterUserAuthenticationType") ? null : masterUserAuthenticationType);
    }

    DbClusterApiSettings withoutNetworkType() {
        return new DbClusterApiSettings(backupRetentionPeriod, copyTagsToSnapshot, logExports,
                performanceInsightsEnabled, performanceInsightsRetentionPeriod, databaseInsightsMode,
                engineSettings.withoutNetworkType(), monitoringInterval, monitoringRoleArn,
                performanceInsightsKmsKeyId, masterUserAuthenticationType);
    }

    DbClusterMonitoringSettings monitoring() {
        return new DbClusterMonitoringSettings(monitoringInterval, monitoringRoleArn, performanceInsightsEnabled,
                performanceInsightsRetentionPeriod, databaseInsightsMode, performanceInsightsKmsKeyId);
    }

    /**
     * Refuses what the API refuses, before anything is created or changed: a retention period outside
     * its range, and Performance Insights or Database Insights values that are invalid on their own or
     * with the ones the cluster has ({@code create}: a cluster with none), and engine settings the
     * database {@code engine} does not take, or only takes for a cluster {@code inGlobalCluster}, and
     * an insights key the account cannot use.
     */
    void validate(RdsService rds, String region, String id, boolean create, String engine,
                  boolean inGlobalCluster) {
        if (backupRetentionPeriod != null) {
            RdsService.validateBackupRetentionPeriod(backupRetentionPeriod);
        }
        RdsService.requireClusterEngineSettings(engine, inGlobalCluster, engineSettings);
        if (masterUserAuthenticationType != null) {
            if (create) {
                RdsService.validateMasterAuthentication(masterUserAuthenticationType, engine);
            } else {
                rds.requireClusterMasterAuthentication(region, id, masterUserAuthenticationType);
            }
        }
        DbClusterMonitoringSettings monitoring = monitoring();
        if (monitoring.isEmpty()) {
            return;
        }
        if (create) {
            RdsService.validateNewClusterMonitoringSettings(monitoring);
            rds.requireClusterInsightsKey(region, monitoring);
        } else {
            rds.validateClusterMonitoringSettings(region, id, monitoring);
        }
    }

    /** Stores the declared members on cluster {@code id}. */
    void apply(RdsService rds, String region, String id, boolean create) {
        if (masterUserAuthenticationType != null) {
            rds.setClusterMasterAuthentication(region, id, masterUserAuthenticationType);
        }
        if (backupRetentionPeriod != null) {
            rds.setBackupRetentionPeriod(region, id, backupRetentionPeriod);
        }
        if (copyTagsToSnapshot != null || logExports != null) {
            rds.setClusterSnapshotAndLogSettings(region, id, copyTagsToSnapshot, logExports, null);
        }
        DbClusterMonitoringSettings monitoring = monitoring();
        if (!monitoring.isEmpty()) {
            rds.setClusterMonitoringSettings(region, id, monitoring, create);
        }
        if (!engineSettings.isEmpty()) {
            rds.setClusterEngineSettings(region, id, engineSettings);
        }
    }

    /** Adds these settings to {@code record}, with the declared members only. */
    void writeTo(ObjectNode record) {
        ObjectNode node = record.putObject(KEY);
        if (backupRetentionPeriod != null) {
            node.put("backupRetentionPeriod", backupRetentionPeriod);
        }
        if (copyTagsToSnapshot != null) {
            node.put("copyTagsToSnapshot", copyTagsToSnapshot);
        }
        if (logExports != null) {
            ArrayNode exports = node.putArray("logExports");
            logExports.forEach(exports::add);
        }
        if (performanceInsightsEnabled != null) {
            node.put("performanceInsightsEnabled", performanceInsightsEnabled);
        }
        if (performanceInsightsRetentionPeriod != null) {
            node.put("performanceInsightsRetentionPeriod", performanceInsightsRetentionPeriod);
        }
        if (databaseInsightsMode != null) {
            node.put("databaseInsightsMode", databaseInsightsMode);
        }
        putText(node, "storageType", engineSettings.storageType());
        putText(node, "networkType", engineSettings.networkType());
        putText(node, "engineLifecycleSupport", engineSettings.engineLifecycleSupport());
        if (engineSettings.autoMinorVersionUpgrade() != null) {
            node.put("autoMinorVersionUpgrade", engineSettings.autoMinorVersionUpgrade());
        }
        if (engineSettings.backtrackWindow() != null) {
            node.put("backtrackWindow", engineSettings.backtrackWindow());
        }
        if (engineSettings.allocatedStorage() != null) {
            node.put("allocatedStorage", engineSettings.allocatedStorage());
        }
        if (engineSettings.iops() != null) {
            node.put("iops", engineSettings.iops());
        }
        putText(node, "dbClusterInstanceClass", engineSettings.dbClusterInstanceClass());
        if (engineSettings.localWriteForwarding() != null) {
            node.put("localWriteForwarding", engineSettings.localWriteForwarding());
        }
        if (engineSettings.globalWriteForwarding() != null) {
            node.put("globalWriteForwarding", engineSettings.globalWriteForwarding());
        }
        if (monitoringInterval != null) {
            node.put("monitoringInterval", monitoringInterval);
        }
        putText(node, "monitoringRoleArn", monitoringRoleArn);
        putText(node, "performanceInsightsKmsKeyId", performanceInsightsKmsKeyId);
        putText(node, "masterUserAuthenticationType", masterUserAuthenticationType);
    }

    private static void putText(ObjectNode node, String name, String value) {
        if (value != null) {
            node.put(name, value);
        }
    }

    private static String text(JsonNode node, String name) {
        return node.has(name) ? JsonNodes.asText(node.get(name)) : null;
    }

    private static Boolean bool(JsonNode node, String name) {
        return node.has(name) ? JsonNodes.asBoolean(node.get(name), false) : null;
    }

    /** The settings {@link #writeTo} added to {@code record}; none for a record from before they were kept. */
    static DbClusterApiSettings readFrom(JsonNode record) {
        JsonNode node = record.path(KEY);
        List<String> exports = null;
        if (node.path("logExports").isArray()) {
            exports = new ArrayList<>();
            for (JsonNode type : node.path("logExports")) {
                exports.add(JsonNodes.asText(type));
            }
        }
        return new DbClusterApiSettings(
                node.has("backupRetentionPeriod") ? JsonNodes.intValue(node.get("backupRetentionPeriod")) : null,
                node.has("copyTagsToSnapshot") ? JsonNodes.asBoolean(node.get("copyTagsToSnapshot"), false) : null,
                exports,
                node.has("performanceInsightsEnabled")
                        ? JsonNodes.asBoolean(node.get("performanceInsightsEnabled"), false) : null,
                node.has("performanceInsightsRetentionPeriod")
                        ? JsonNodes.intValue(node.get("performanceInsightsRetentionPeriod")) : null,
                node.has("databaseInsightsMode") ? JsonNodes.asText(node.get("databaseInsightsMode")) : null,
                new DbClusterEngineSettings(
                        text(node, "storageType"),
                        text(node, "networkType"),
                        text(node, "engineLifecycleSupport"),
                        node.has("autoMinorVersionUpgrade")
                                ? JsonNodes.asBoolean(node.get("autoMinorVersionUpgrade"), false) : null,
                        node.has("backtrackWindow") ? JsonNodes.longValue(node.get("backtrackWindow")) : null,
                        node.has("allocatedStorage") ? JsonNodes.intValue(node.get("allocatedStorage")) : null,
                        node.has("iops") ? JsonNodes.intValue(node.get("iops")) : null,
                        text(node, "dbClusterInstanceClass"),
                        bool(node, "localWriteForwarding"),
                        bool(node, "globalWriteForwarding")),
                node.has("monitoringInterval") ? JsonNodes.intValue(node.get("monitoringInterval")) : null,
                text(node, "monitoringRoleArn"),
                text(node, "performanceInsightsKmsKeyId"),
                text(node, "masterUserAuthenticationType"));
    }
}
