package io.floci.aws.services.firehose;

import io.floci.aws.services.firehose.model.DeliveryStreamDescription.S3Destination;
import io.floci.aws.services.firehose.model.HttpEndpointDestination;
import io.floci.aws.services.firehose.model.RedshiftDestination;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

/**
 * Reads and checks the Redshift and HTTP endpoint destinations of a {@code CreateDeliveryStream} or
 * {@code UpdateDestination} request, for the API and for a stack's delivery stream alike.
 */
public final class FirehoseDestinations {

    private static final List<String> NOT_IN_A_CONFIGURATION = List.of(
            "S3Update", "S3BackupUpdate", "S3DestinationDescription", "S3BackupDescription");
    private static final List<String> NOT_IN_AN_UPDATE = List.of(
            "S3Configuration", "S3BackupConfiguration", "S3DestinationDescription", "S3BackupDescription");

    private FirehoseDestinations() {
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
     * The class reads the S3 members of a configuration, an update and a description alike. One the request does not
     * define is dropped, as AWS drops it: whether the caller may pass its role is asked for the defined ones only.
     */
    private static RedshiftDestination redshift(ObjectMapper mapper, JsonNode node, List<String> undefined) {
        JsonNode defined = node;
        if (node.isObject()) {
            defined = ((ObjectNode) node.deepCopy()).remove(undefined);
        }
        RedshiftDestination redshift = mapper.treeToValue(defined, RedshiftDestination.class);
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
     * Clears {@code DataFormatConversionConfiguration},
     * {@code ProcessingConfiguration} and {@code DynamicPartitioningConfiguration} from a legacy {@code S3DestinationConfiguration}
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
     * Only these two are cleared. {@code FileExtension}, {@code CustomTimeZone} and
     * {@code S3BackupMode} are extended-only too and reach the legacy shapes the same
     * way, a deviation that predates this change and is recorded in
     * docs/services/firehose.md; widening the clearing would change behavior those
     * members already have.
     */
    static void dropExtendedOnlyMembers(S3Destination s3) {
        if (s3 != null) {
            s3.setDataFormatConversionConfiguration(null);
            s3.setProcessingConfiguration(null);
            s3.setDynamicPartitioningConfiguration(null);
        }
    }
}
