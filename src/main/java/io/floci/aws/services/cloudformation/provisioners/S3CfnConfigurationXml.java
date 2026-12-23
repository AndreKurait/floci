package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.XmlBuilder;
import tools.jackson.databind.JsonNode;

import java.util.List;

/**
 * The bodies S3's own calls take for the {@code AWS::S3::Bucket} configurations whose members CloudFormation names
 * differently from S3. Only the names are translated: the values, and what is missing, are for the S3 call to refuse.
 */
final class S3CfnConfigurationXml {

    private S3CfnConfigurationXml() {
    }

    /** The body of a {@code PutBucketAnalyticsConfiguration}. */
    static String analytics(JsonNode configuration) {
        XmlBuilder xml = new XmlBuilder().start("AnalyticsConfiguration", AwsNamespaces.S3);
        elem(xml, "Id", configuration, "Id");
        filter(xml, configuration);
        xml.start("StorageClassAnalysis");
        JsonNode export = configuration.path("StorageClassAnalysis").path("DataExport");
        if (export.isObject()) {
            xml.start("DataExport");
            elem(xml, "OutputSchemaVersion", export, "OutputSchemaVersion");
            destination(xml, export.path("Destination"), "BucketAccountId");
            xml.end("DataExport");
        }
        return xml.end("StorageClassAnalysis").end("AnalyticsConfiguration").build();
    }

    /** The body of a {@code PutBucketIntelligentTieringConfiguration}. */
    static String intelligentTiering(JsonNode configuration) {
        XmlBuilder xml = new XmlBuilder().start("IntelligentTieringConfiguration", AwsNamespaces.S3);
        elem(xml, "Id", configuration, "Id");
        filter(xml, configuration);
        elem(xml, "Status", configuration, "Status");
        for (JsonNode tiering : configuration.path("Tierings")) {
            xml.start("Tiering");
            elem(xml, "Days", tiering, "Days");
            elem(xml, "AccessTier", tiering, "AccessTier");
            xml.end("Tiering");
        }
        return xml.end("IntelligentTieringConfiguration").build();
    }

    /** The body of a {@code PutBucketInventoryConfiguration}. */
    static String inventory(JsonNode configuration) {
        XmlBuilder xml = new XmlBuilder().start("InventoryConfiguration", AwsNamespaces.S3);
        destination(xml, configuration.path("Destination"), "AccountId");
        elem(xml, "IsEnabled", configuration, "Enabled");
        if (configuration.hasNonNull("Prefix")) {
            xml.start("Filter");
            elem(xml, "Prefix", configuration, "Prefix");
            xml.end("Filter");
        }
        elem(xml, "Id", configuration, "Id");
        elem(xml, "IncludedObjectVersions", configuration, "IncludedObjectVersions");
        if (!configuration.path("OptionalFields").isEmpty()) {
            xml.start("OptionalFields");
            configuration.path("OptionalFields").forEach(field -> xml.elem("Field", JsonNodes.asText(field)));
            xml.end("OptionalFields");
        }
        xml.start("Schedule");
        elem(xml, "Frequency", configuration, "ScheduleFrequency");
        return xml.end("Schedule").end("InventoryConfiguration").build();
    }

    /** The body of a {@code PutBucketReplication}. */
    static String replication(JsonNode configuration) {
        XmlBuilder xml = new XmlBuilder().start("ReplicationConfiguration", AwsNamespaces.S3);
        elem(xml, "Role", configuration, "Role");
        for (JsonNode rule : configuration.path("Rules")) {
            xml.start("Rule");
            elem(xml, "ID", rule, "Id");
            elem(xml, "Priority", rule, "Priority");
            elem(xml, "Prefix", rule, "Prefix");
            JsonNode filter = rule.path("Filter");
            if (filter.isObject()) {
                xml.start("Filter");
                elem(xml, "Prefix", filter, "Prefix");
                if (filter.path("TagFilter").isObject()) {
                    tag(xml, filter.path("TagFilter"));
                }
                if (filter.path("And").isObject()) {
                    xml.start("And");
                    elem(xml, "Prefix", filter.path("And"), "Prefix");
                    filter.path("And").path("TagFilters").forEach(tag -> tag(xml, tag));
                    xml.end("And");
                }
                xml.end("Filter");
            }
            elem(xml, "Status", rule, "Status");
            JsonNode criteria = rule.path("SourceSelectionCriteria");
            if (criteria.isObject()) {
                xml.start("SourceSelectionCriteria");
                object(xml, criteria, "SseKmsEncryptedObjects", "Status");
                object(xml, criteria, "ReplicaModifications", "Status");
                xml.end("SourceSelectionCriteria");
            }
            replicationDestination(xml, rule.path("Destination"));
            object(xml, rule, "DeleteMarkerReplication", "Status");
            xml.end("Rule");
        }
        return xml.end("ReplicationConfiguration").build();
    }

    private static void replicationDestination(XmlBuilder xml, JsonNode destination) {
        xml.start("Destination");
        for (String member : List.of("Bucket", "Account", "StorageClass")) {
            elem(xml, member, destination, member);
        }
        object(xml, destination, "AccessControlTranslation", "Owner");
        object(xml, destination, "EncryptionConfiguration", "ReplicaKmsKeyID");
        minutes(xml, destination.path("ReplicationTime"), "ReplicationTime", "Time");
        minutes(xml, destination.path("Metrics"), "Metrics", "EventThreshold");
        xml.end("Destination");
    }

    private static void minutes(XmlBuilder xml, JsonNode value, String name, String member) {
        if (value.isObject()) {
            xml.start(name);
            elem(xml, "Status", value, "Status");
            object(xml, value, member, "Minutes");
            xml.end(name);
        }
    }

    /** A Destination for a report; S3 calls the account of its bucket {@code account}. */
    private static void destination(XmlBuilder xml, JsonNode destination, String account) {
        xml.start("Destination").start("S3BucketDestination");
        elem(xml, "Format", destination, "Format");
        elem(xml, account, destination, "BucketAccountId");
        elem(xml, "Bucket", destination, "BucketArn");
        elem(xml, "Prefix", destination, "Prefix");
        xml.end("S3BucketDestination").end("Destination");
    }

    /** {@code Prefix} and {@code TagFilters}: one predicate stands alone, several are an {@code And}. */
    private static void filter(XmlBuilder xml, JsonNode configuration) {
        int predicates = (configuration.hasNonNull("Prefix") ? 1 : 0) + configuration.path("TagFilters").size();
        if (predicates == 0) {
            return;
        }
        xml.start("Filter");
        if (predicates > 1) {
            xml.start("And");
        }
        elem(xml, "Prefix", configuration, "Prefix");
        configuration.path("TagFilters").forEach(tag -> tag(xml, tag));
        if (predicates > 1) {
            xml.end("And");
        }
        xml.end("Filter");
    }

    private static void tag(XmlBuilder xml, JsonNode tag) {
        xml.start("Tag");
        elem(xml, "Key", tag, "Key");
        elem(xml, "Value", tag, "Value");
        xml.end("Tag");
    }

    /** The one-member object {@code name} of {@code parent}, when it has it. */
    private static void object(XmlBuilder xml, JsonNode parent, String name, String member) {
        if (parent.path(name).isObject()) {
            xml.start(name);
            elem(xml, member, parent.path(name), member);
            xml.end(name);
        }
    }

    private static void elem(XmlBuilder xml, String name, JsonNode parent, String member) {
        JsonNode value = parent.path(member);
        if (value.isContainer()) {
            throw new AwsException("InvalidRequest", "Model validation failed (#: " + member
                    + ": expected type: String, found: " + (value.isArray() ? "JSONArray" : "JSONObject") + ")", 400);
        }
        if (!value.isMissingNode() && !value.isNull()) {
            xml.elem(name, JsonNodes.asText(value));
        }
    }
}
