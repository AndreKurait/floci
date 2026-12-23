package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DbClusterMonitoringSettings;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/**
 * The DB cluster settings a template sets that {@link RdsService} stores through a setter of its own,
 * once the cluster exists: the backup retention period, copying tags to snapshots, the log types
 * exported to CloudWatch Logs, and the Performance Insights and Database Insights members. A null
 * member is one the template does not declare, which is left as it is; a log type list is the whole
 * set wanted, so an empty one clears it. The Enhanced Monitoring pair is not here: it names a role,
 * which this does not check the stack's caller may pass.
 */
record DbClusterApiSettings(Integer backupRetentionPeriod, Boolean copyTagsToSnapshot, List<String> logExports,
                            Boolean performanceInsightsEnabled, Integer performanceInsightsRetentionPeriod,
                            String databaseInsightsMode) {

    static final DbClusterApiSettings NONE = new DbClusterApiSettings(null, null, null, null, null, null);

    private static final String KEY = "settings";

    DbClusterMonitoringSettings monitoring() {
        return new DbClusterMonitoringSettings(null, null, performanceInsightsEnabled,
                performanceInsightsRetentionPeriod, databaseInsightsMode);
    }

    /**
     * Refuses what the API refuses, before anything is created or changed: a retention period outside
     * its range, and Performance Insights or Database Insights values that are invalid on their own or
     * with the ones the cluster has ({@code create}: a cluster with none).
     */
    void validate(RdsService rds, String region, String id, boolean create) {
        if (backupRetentionPeriod != null) {
            RdsService.validateBackupRetentionPeriod(backupRetentionPeriod);
        }
        DbClusterMonitoringSettings monitoring = monitoring();
        if (monitoring.isEmpty()) {
            return;
        }
        if (create) {
            RdsService.validateNewClusterMonitoringSettings(monitoring);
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
                node.has("databaseInsightsMode") ? JsonNodes.asText(node.get("databaseInsightsMode")) : null);
    }
}
