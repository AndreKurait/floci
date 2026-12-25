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

/**
 * The DB cluster settings a template sets that {@link RdsService} stores through a setter of its own,
 * once the cluster exists: the backup retention period, copying tags to snapshots, the log types
 * exported to CloudWatch Logs, the Performance Insights and Database Insights members, and the
 * storage, network, lifecycle and backtrack members of {@link DbClusterEngineSettings}, and the
 * Enhanced Monitoring pair, and the key that encrypts the Performance Insights data. A null member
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
                            String performanceInsightsKmsKeyId) {

    static final DbClusterApiSettings NONE = new DbClusterApiSettings(
            null, null, null, null, null, null, DbClusterEngineSettings.NONE, null, null, null);

    /** Not {@code settings}: an instance's rollback record keeps its stored settings under that name. */
    private static final String KEY = "clusterSettings";

    /**
     * What {@code cluster} has of the settings that a rollback changes back although the previous template does not
     * declare them, as far as an update with these settings changes them. AWS's handler sends the default retention
     * period then, which a cluster has unless it was changed outside the stack, and turns off the log types that only
     * the failed update declared. For every other setting it sends nothing, so the update's value stays:
     * https://github.com/aws-cloudformation/aws-cloudformation-resource-providers-rds/blob/5a410e843efb90076c1c4d322707bc989e5a058b/aws-rds-dbcluster/src/main/java/software/amazon/rds/dbcluster/Translator.java#L306-L420
     */
    DbClusterApiSettings undeclaredBefore(DbCluster cluster) {
        return new DbClusterApiSettings(backupRetentionPeriod == null ? null : cluster.getBackupRetentionPeriod(),
                null, logExports == null ? null : List.copyOf(cluster.getEnabledCloudwatchLogsExports()),
                null, null, null, DbClusterEngineSettings.NONE, null, null, null);
    }

    /** These settings, with the retention period and log types of {@code other} where these declare none. */
    DbClusterApiSettings orElse(DbClusterApiSettings other) {
        return new DbClusterApiSettings(
                backupRetentionPeriod != null ? backupRetentionPeriod : other.backupRetentionPeriod(),
                copyTagsToSnapshot, logExports != null ? logExports : other.logExports(), performanceInsightsEnabled,
                performanceInsightsRetentionPeriod, databaseInsightsMode, engineSettings, monitoringInterval,
                monitoringRoleArn, performanceInsightsKmsKeyId);
    }

    DbClusterMonitoringSettings monitoring() {
        return new DbClusterMonitoringSettings(monitoringInterval, monitoringRoleArn, performanceInsightsEnabled,
                performanceInsightsRetentionPeriod, databaseInsightsMode, performanceInsightsKmsKeyId);
    }

    /**
     * Refuses what the API refuses, before anything is created or changed: a retention period outside
     * its range, and Performance Insights or Database Insights values that are invalid on their own or
     * with the ones the cluster has ({@code create}: a cluster with none), and engine settings the
     * database {@code engine} does not take, and an insights key the account cannot use.
     */
    void validate(RdsService rds, String region, String id, boolean create, String engine) {
        if (backupRetentionPeriod != null) {
            RdsService.validateBackupRetentionPeriod(backupRetentionPeriod);
        }
        engineSettings.validate(engine);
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
        if (monitoringInterval != null) {
            node.put("monitoringInterval", monitoringInterval);
        }
        putText(node, "monitoringRoleArn", monitoringRoleArn);
        putText(node, "performanceInsightsKmsKeyId", performanceInsightsKmsKeyId);
    }

    private static void putText(ObjectNode node, String name, String value) {
        if (value != null) {
            node.put(name, value);
        }
    }

    private static String text(JsonNode node, String name) {
        return node.has(name) ? JsonNodes.asText(node.get(name)) : null;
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
                        text(node, "dbClusterInstanceClass")),
                node.has("monitoringInterval") ? JsonNodes.intValue(node.get("monitoringInterval")) : null,
                text(node, "monitoringRoleArn"),
                text(node, "performanceInsightsKmsKeyId"));
    }
}
