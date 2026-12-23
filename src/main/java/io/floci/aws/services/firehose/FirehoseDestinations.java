package io.floci.aws.services.firehose;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription.S3Destination;
import io.floci.aws.services.firehose.model.HttpEndpointDestination;
import io.floci.aws.services.firehose.model.RedshiftDestination;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/**
 * Reads and checks the destinations of a {@code CreateDeliveryStream} or {@code UpdateDestination} request, for the API
 * and for a stack's delivery stream alike.
 */
public final class FirehoseDestinations {

    private static final List<String> NOT_IN_A_CONFIGURATION = List.of(
            "S3Update", "S3BackupUpdate", "S3DestinationDescription", "S3BackupDescription");
    private static final List<String> NOT_IN_AN_UPDATE = List.of(
            "S3Configuration", "S3BackupConfiguration", "S3DestinationDescription", "S3BackupDescription");

    private FirehoseDestinations() {
    }

    static S3Destination extendedS3Configuration(ObjectMapper mapper, JsonNode configuration) {
        S3Destination s3 = mapper.treeToValue(defined(configuration, NOT_IN_A_CONFIGURATION), S3Destination.class);
        checkExtendedS3Configuration(s3);
        return s3;
    }

    static S3Destination extendedS3Update(ObjectMapper mapper, JsonNode update) {
        S3Destination s3 = mapper.treeToValue(defined(update, NOT_IN_AN_UPDATE), S3Destination.class);
        checkExtendedS3(s3, "extendedS3DestinationUpdate", "s3BackupUpdate", false);
        return s3;
    }

    /** Refuses a configuration the model does not allow, a backup location without its bucket and role among them. */
    public static void checkExtendedS3Configuration(S3Destination s3) {
        checkExtendedS3(s3, "extendedS3DestinationConfiguration", "s3BackupConfiguration", true);
    }

    private static void checkExtendedS3(S3Destination s3, String shape, String backupMember, boolean wholeBackup) {
        S3DestinationValidator.validateWireShape(s3, shape);
        if (s3 == null) {
            return;
        }
        List<String> violations = new ArrayList<>();
        RedshiftDestinationValidator.collectBackupModeViolations(s3.getS3BackupMode(), shape, violations);
        if (wholeBackup && s3.getS3Backup() != null) {
            RedshiftDestinationValidator.requireS3Locators(s3.getS3Backup(), shape, backupMember, violations);
        }
        RedshiftDestinationValidator.collectS3RoleViolations(s3.getS3Backup(), shape, backupMember, violations);
        RedshiftDestinationValidator.throwIfAny(violations);
        S3DestinationValidator.validateWireShape(s3.getS3Backup(), shape + "." + backupMember);
    }

    public static RedshiftDestination redshiftConfiguration(ObjectMapper mapper, JsonNode configuration) {
        RedshiftDestination redshift = redshift(mapper, configuration, NOT_IN_A_CONFIGURATION);
        RedshiftDestinationValidator.validateConfiguration(redshift, "redshiftDestinationConfiguration");
        return redshift;
    }

    public static RedshiftDestination redshiftUpdate(ObjectMapper mapper, JsonNode update) {
        RedshiftDestination redshift = redshift(mapper, update, NOT_IN_AN_UPDATE);
        RedshiftDestinationValidator.validateUpdate(redshift, "redshiftDestinationUpdate");
        return redshift;
    }

    /**
     * The classes read the S3 members of a configuration, an update and a description alike. One the request does not
     * define is dropped, as AWS drops it: whether the caller may pass its role is asked for the defined ones only.
     */
    private static JsonNode defined(JsonNode node, List<String> undefined) {
        return node.isObject() ? ((ObjectNode) node.deepCopy()).remove(undefined) : node;
    }

    private static RedshiftDestination redshift(ObjectMapper mapper, JsonNode node, List<String> undefined) {
        RedshiftDestination redshift = mapper.treeToValue(defined(node, undefined), RedshiftDestination.class);
        dropExtendedOnlyMembers(redshift.getS3());
        dropExtendedOnlyMembers(redshift.getS3Backup());
        return redshift;
    }

    public static HttpEndpointDestination httpEndpointConfiguration(ObjectMapper mapper, JsonNode configuration) {
        return httpEndpoint(mapper, FirehoseRequestShapes.httpEndpointConfiguration(configuration),
                "httpEndpointDestinationConfiguration", "s3Configuration");
    }

    public static HttpEndpointDestination httpEndpointUpdate(ObjectMapper mapper, JsonNode update) {
        return httpEndpoint(mapper, FirehoseRequestShapes.httpEndpointUpdate(update),
                "httpEndpointDestinationUpdate", "s3Update");
    }

    private static HttpEndpointDestination httpEndpoint(ObjectMapper mapper, JsonNode node, String shape,
                                                        String s3Member) {
        HttpEndpointDestination httpEndpoint = mapper.treeToValue(node, HttpEndpointDestination.class);
        dropExtendedOnlyMembers(httpEndpoint.getS3());
        FirehoseRequestShapes.checkSecrets(httpEndpoint, shape);
        S3DestinationValidator.validateWireShape(httpEndpoint.getS3(), shape + "." + s3Member);
        return httpEndpoint;
    }

    /**
     * "If the destination type is not the same, [...] all parameters must be specified": refuses an update to another type
     * that lacks a member a new stream needs.
     */
    static void requireWhole(DeliveryStreamDescription.Destination destination) {
        List<String> missing = new ArrayList<>();
        RedshiftDestination redshift = destination.getRedshiftDestinationDescription();
        HttpEndpointDestination http = destination.getHttpEndpointDestinationDescription();
        if (redshift != null) {
            addMissing(redshift.getRoleArn(), "RoleARN", missing);
            addMissing(redshift.getClusterJdbcUrl(), "ClusterJDBCURL", missing);
            addMissing(redshift.getCopyCommand(), "CopyCommand", missing);
            addMissingLocation(redshift.getS3(), "S3Update.", missing);
            if (redshift.getS3Backup() != null || "Enabled".equals(redshift.getS3BackupMode())) {
                addMissingLocation(redshift.getS3Backup(), "S3BackupUpdate.", missing);
            }
        } else if (http != null) {
            addMissing(http.getEndpointConfiguration(), "EndpointConfiguration", missing);
            addMissingLocation(http.getS3(), "S3Update.", missing);
        } else {
            S3Destination s3 = destination.getExtendedS3DestinationDescription();
            addMissingLocation(s3, "", missing);
            if (s3.getS3Backup() != null) {
                addMissingLocation(s3.getS3Backup(), "S3BackupUpdate.", missing);
            }
        }
        if (!missing.isEmpty()) {
            throw new AwsException("InvalidArgumentException",
                    "An update to another destination type needs all its parameters; missing: "
                            + String.join(", ", missing) + ".", 400);
        }
    }

    private static void addMissingLocation(S3Destination s3, String prefix, List<String> missing) {
        addMissing(s3 == null ? null : s3.getBucketArn(), prefix + "BucketARN", missing);
        addMissing(s3 == null ? null : s3.getRoleArn(), prefix + "RoleARN", missing);
    }

    private static void addMissing(Object value, String member, List<String> missing) {
        if (value == null) {
            missing.add(member);
        }
    }

    /**
     * Clears {@code DataFormatConversionConfiguration}, {@code ProcessingConfiguration},
     * {@code DynamicPartitioningConfiguration} and the backup from a legacy {@code S3DestinationConfiguration}
     * or {@code S3DestinationUpdate}, which AWS models only on the extended shapes. The
     * two share one class here, which would otherwise let a legacy request store members
     * its contract does not define.
     *
     * Dropped rather than rejected: AWS's JSON protocol ignores a member the shape does
     * not model, so a request carrying one succeeds with the member disregarded. The
     * SDKs cannot even send them, since both are absent from the legacy shape's model.
     * That was probed for the conversion member; the processing member is the same
     * mechanism on the same shape.
     *
     * {@code FileExtension} and {@code CustomTimeZone} are extended-only too and still
     * reach the legacy shapes; clearing them would change behavior they already have.
     */
    static void dropExtendedOnlyMembers(S3Destination s3) {
        if (s3 != null) {
            s3.setDataFormatConversionConfiguration(null);
            s3.setProcessingConfiguration(null);
            s3.setDynamicPartitioningConfiguration(null);
            s3.setS3BackupMode(null);
            s3.setS3Backup(null);
        }
    }
}
