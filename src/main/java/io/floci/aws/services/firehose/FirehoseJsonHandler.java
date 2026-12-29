package io.floci.aws.services.firehose;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription.DeliveryStreamEncryptionConfiguration;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription.KinesisStreamSource;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription.S3Destination;
import io.floci.aws.services.firehose.model.HttpEndpointDestination;
import io.floci.aws.services.firehose.model.Record;
import io.floci.aws.services.firehose.model.RedshiftDestination;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@ApplicationScoped
public class FirehoseJsonHandler {

    private final FirehoseService firehoseService;
    private final FirehoseKeyAuthorizer keys;
    private final ObjectMapper mapper;

    @Inject
    public FirehoseJsonHandler(FirehoseService firehoseService, FirehoseKeyAuthorizer keys, ObjectMapper mapper) {
        this.firehoseService = firehoseService;
        this.keys = keys;
        this.mapper = mapper;
    }

    private String getDeliveryStreamName(JsonNode request) {
        if (request == null || !request.has("DeliveryStreamName") || request.get("DeliveryStreamName").isNull()) {
            throw new AwsException("InvalidArgumentException", "Delivery stream name must not be null or empty.", 400);
        }
        String name = JsonNodes.asText(request.get("DeliveryStreamName"));
        if (name.isEmpty() || name.length() > 64 || !name.matches("[a-zA-Z0-9_.-]+")) {
            throw new AwsException("InvalidArgumentException",
                    "Delivery stream name must be between 1 and 64 characters and contain only letters, numbers, underscores, hyphens, or periods.", 400);
        }
        return name;
    }

    /** Answers {@code action} for {@code caller}, whose use of a stream's customer managed KMS key is checked. */
    public Response handle(String action, JsonNode request, String region, Caller caller) throws Exception {
        return switch (action) {
            case "CreateDeliveryStream" -> {
                String name = getDeliveryStreamName(request);
                S3Destination s3 = null;
                if (request.hasNonNull("S3DestinationConfiguration")) {
                    s3 = mapper.treeToValue(request.get("S3DestinationConfiguration"), S3Destination.class);
                    FirehoseDestinations.dropExtendedOnlyMembers(s3);
                    S3DestinationValidator.validateWireShape(s3, "s3DestinationConfiguration");
                } else if (request.hasNonNull("ExtendedS3DestinationConfiguration")) {
                    s3 = FirehoseDestinations.extendedS3Configuration(mapper,
                            request.get("ExtendedS3DestinationConfiguration"));
                }
                RedshiftDestination redshift = null;
                if (request.hasNonNull("RedshiftDestinationConfiguration")) {
                    if (s3 != null) {
                        throw new AwsException("InvalidArgumentException",
                                "Only one destination configuration may be specified.", 400);
                    }
                    redshift = FirehoseDestinations.redshiftConfiguration(mapper,
                            request.get("RedshiftDestinationConfiguration"));
                }
                HttpEndpointDestination httpEndpoint = null;
                if (request.hasNonNull("HttpEndpointDestinationConfiguration")) {
                    if (s3 != null || redshift != null) {
                        throw new AwsException("InvalidArgumentException",
                                "Only one destination configuration may be specified.", 400);
                    }
                    httpEndpoint = FirehoseDestinations.httpEndpointConfiguration(mapper,
                            request.get("HttpEndpointDestinationConfiguration"));
                }
                List<DeliveryStreamDescription.Tag> tags = new ArrayList<>();
                if (request.hasNonNull("Tags")) {
                    requireListSize(request.get("Tags"), "Tags", 1, 50);
                    for (JsonNode tNode : request.get("Tags")) {
                        tags.add(mapper.treeToValue(tNode, DeliveryStreamDescription.Tag.class));
                    }
                }
                String deliveryStreamType = request.hasNonNull("DeliveryStreamType")
                        ? JsonNodes.asText(request.get("DeliveryStreamType")) : null;
                if (deliveryStreamType != null && !DELIVERY_STREAM_TYPES.contains(deliveryStreamType)) {
                    throw new AwsException("InvalidArgumentException",
                            "DeliveryStreamType must be one of " + DELIVERY_STREAM_TYPES + ".", 400);
                }
                KinesisStreamSource source = request.hasNonNull("KinesisStreamSourceConfiguration")
                        ? mapper.treeToValue(request.get("KinesisStreamSourceConfiguration"), KinesisStreamSource.class)
                        : null;
                if (source != null) {
                    KinesisSourceValidator.validateConfiguration(source);
                }
                DeliveryStreamEncryptionConfiguration encryption = StreamEncryption.requested(
                        request.get(StreamEncryption.INPUT)).orElse(null);
                keys.requireGrant(caller, action, encryption, firehoseService.streamArn(region, name));
                String arn = httpEndpoint != null
                        ? firehoseService.createHttpEndpointDeliveryStream(
                                region, name, httpEndpoint, tags, deliveryStreamType, source, encryption)
                        : firehoseService.createDeliveryStream(
                                region, name, s3, redshift, tags, deliveryStreamType, source, encryption);
                yield Response.ok(Map.of("DeliveryStreamARN", arn)).build();
            }
            case "UpdateDestination" -> {
                String name = getDeliveryStreamName(request);
                String currentVersionId = request.hasNonNull("CurrentDeliveryStreamVersionId") ? JsonNodes.asText(request.get("CurrentDeliveryStreamVersionId")) : "";
                String destinationId = request.hasNonNull("DestinationId") ? JsonNodes.asText(request.get("DestinationId")) : "";
                S3Destination update = null;
                if (request.hasNonNull("ExtendedS3DestinationUpdate")) {
                    update = FirehoseDestinations.extendedS3Update(mapper, request.get("ExtendedS3DestinationUpdate"));
                } else if (request.hasNonNull("S3DestinationUpdate")) {
                    update = mapper.treeToValue(request.get("S3DestinationUpdate"), S3Destination.class);
                    FirehoseDestinations.dropExtendedOnlyMembers(update);
                    S3DestinationValidator.validateWireShape(update, "s3DestinationUpdate");
                }
                if (request.hasNonNull("HttpEndpointDestinationUpdate")) {
                    if (update != null || request.hasNonNull("RedshiftDestinationUpdate")) {
                        throw new AwsException("InvalidArgumentException",
                                "Only one destination update may be specified.", 400);
                    }
                    HttpEndpointDestination httpUpdate = FirehoseDestinations.httpEndpointUpdate(mapper,
                            request.get("HttpEndpointDestinationUpdate"));
                    firehoseService.updateHttpEndpointDestination(name, currentVersionId, destinationId, httpUpdate);
                } else if (request.hasNonNull("RedshiftDestinationUpdate")) {
                    if (update != null) {
                        throw new AwsException("InvalidArgumentException",
                                "Only one destination update may be specified.", 400);
                    }
                    RedshiftDestination redshiftUpdate = FirehoseDestinations.redshiftUpdate(mapper,
                            request.get("RedshiftDestinationUpdate"));
                    firehoseService.updateRedshiftDestination(name, currentVersionId, destinationId, redshiftUpdate);
                } else {
                    firehoseService.updateDestination(name, currentVersionId, destinationId, update);
                }
                yield Response.ok(Map.of()).build();
            }
            case "StartDeliveryStreamEncryption" -> {
                String name = getDeliveryStreamName(request);
                // DeliveryStreamEncryptionConfigurationInput is optional (Required: No):
                // omitting it is the documented way to enable SSE with the service-owned
                // key (KeyType defaults to AWS_OWNED_CMK). KeyType is only required when
                // the input object itself is present.
                String arn = firehoseService.describeDeliveryStream(name).getDeliveryStreamARN();
                DeliveryStreamEncryptionConfiguration encryption = StreamEncryption.requested(
                        request.get(StreamEncryption.INPUT)).orElseGet(StreamEncryption::byDefault);
                keys.requireGrant(caller, action, encryption, arn);
                firehoseService.startDeliveryStreamEncryption(name, encryption);
                yield Response.ok(Map.of()).build();
            }
            case "StopDeliveryStreamEncryption" -> {
                firehoseService.stopDeliveryStreamEncryption(getDeliveryStreamName(request));
                yield Response.ok(Map.of()).build();
            }
            case "DescribeDeliveryStream" -> {
                String name = getDeliveryStreamName(request);
                DeliveryStreamDescription desc = firehoseService.describeDeliveryStream(name);
                yield Response.ok(Map.of("DeliveryStreamDescription", withoutSecrets(desc))).build();
            }
            case "ListDeliveryStreams" -> {
                Integer requestedLimit = optionalLimit(request, 10000);
                int limit = requestedLimit == null ? 10 : requestedLimit;
                JsonNode startNode = request.get("ExclusiveStartDeliveryStreamName");
                String startName = startNode == null || startNode.isNull() ? null : JsonNodes.asText(startNode);
                if (startNode != null && !startNode.isNull()
                        && (!startNode.isString() || startName.length() < 1 || startName.length() > 64
                        || !startName.matches("[a-zA-Z0-9_.-]+"))) {
                    throw new AwsException("ValidationException",
                            "ExclusiveStartDeliveryStreamName must be a valid delivery stream name.", 400);
                }
                JsonNode typeNode = request.get("DeliveryStreamType");
                String typeFilter = typeNode == null || typeNode.isNull() ? null : JsonNodes.asText(typeNode);
                if (typeFilter != null && (!typeNode.isString() || !DELIVERY_STREAM_TYPES.contains(typeFilter))) {
                    throw SmithyValidationErrors.validationException(SmithyValidationErrors.notInEnum(
                            typeFilter, "deliveryStreamType", DELIVERY_STREAM_TYPES));
                }
                FirehoseService.DeliveryStreamPage page =
                        firehoseService.listDeliveryStreams(limit, startName, typeFilter);
                yield Response.ok(Map.of(
                        "DeliveryStreamNames", page.names(),
                        "HasMoreDeliveryStreams", page.hasMore())).build();
            }
            case "DeleteDeliveryStream" -> {
                String name = getDeliveryStreamName(request);
                firehoseService.deleteDeliveryStream(name);
                yield Response.ok(Map.of()).build();
            }
            case "PutRecord" -> {
                String name = getDeliveryStreamName(request);
                Record record = mapper.treeToValue(request.get("Record"), Record.class);
                keys.requirePut(caller, action, firehoseService.streamArn(region, name));
                firehoseService.putRecord(name, record);
                yield Response.ok(Map.of("RecordId", UUID.randomUUID().toString(), "Encrypted", encrypts(name)))
                        .build();
            }
            case "PutRecordBatch" -> {
                String name = getDeliveryStreamName(request);
                List<Record> records = new ArrayList<>();
                requireListSize(request.get("Records"), "Records", 1, 500);
                for (JsonNode recordNode : request.get("Records")) {
                    records.add(mapper.treeToValue(recordNode, Record.class));
                }
                keys.requirePut(caller, action, firehoseService.streamArn(region, name));
                firehoseService.putRecordBatch(name, records);
                List<Map<String, String>> responses = records.stream()
                        .map(r -> Map.of("RecordId", UUID.randomUUID().toString()))
                        .toList();
                yield Response.ok(Map.of("FailedPutCount", 0, "RequestResponses", responses,
                        "Encrypted", encrypts(name))).build();
            }
            case "TagDeliveryStream" -> {
                String name = getDeliveryStreamName(request);
                List<DeliveryStreamDescription.Tag> tags = new ArrayList<>();
                requireListSize(request.get("Tags"), "Tags", 1, 50);
                for (JsonNode tNode : request.get("Tags")) {
                    tags.add(mapper.treeToValue(tNode, DeliveryStreamDescription.Tag.class));
                }
                firehoseService.tagDeliveryStream(name, tags);
                yield Response.ok(Map.of()).build();
            }
            case "UntagDeliveryStream" -> {
                String name = getDeliveryStreamName(request);
                List<String> keys = new ArrayList<>();
                requireListSize(request.get("TagKeys"), "TagKeys", 1, 50);
                for (JsonNode kNode : request.get("TagKeys")) {
                    keys.add(JsonNodes.asText(kNode));
                }
                firehoseService.untagDeliveryStream(name, keys);
                yield Response.ok(Map.of()).build();
            }
            case "ListTagsForDeliveryStream" -> {
                String name = getDeliveryStreamName(request);
                String exclusiveStartTagKey = request.hasNonNull("ExclusiveStartTagKey") ? JsonNodes.asText(request.get("ExclusiveStartTagKey")) : null;
                Integer limit = optionalLimit(request, 50);

                List<DeliveryStreamDescription.Tag> tags = firehoseService.listTagsForDeliveryStream(name, exclusiveStartTagKey, limit);
                boolean hasMore = false;
                List<DeliveryStreamDescription.Tag> allTags = firehoseService.describeDeliveryStream(name).getTags();
                if (!tags.isEmpty() && !allTags.isEmpty()) {
                    String lastKey = tags.get(tags.size() - 1).getKey();
                    int idx = -1;
                    for (int i = 0; i < allTags.size(); i++) {
                        if (allTags.get(i).getKey().equals(lastKey)) {
                            idx = i;
                            break;
                        }
                    }
                    if (idx >= 0 && idx < allTags.size() - 1) {
                        hasMore = true;
                    }
                }
                yield Response.ok(Map.of(
                        "Tags", tags,
                        "HasMoreTags", hasMore
                )).build();
            }
            default -> throw new AwsException("InvalidAction", "Action " + action + " is not supported", 400);
        };
    }

    private boolean encrypts(String name) {
        return StreamEncryption.encrypts(firehoseService.describeDeliveryStream(name));
    }

    /**
     * Returns the description with every Redshift password and HTTP endpoint access key removed. The stored object
     * is never touched: in memory mode it is the live instance the delivery path reads the password from.
     */
    private DeliveryStreamDescription withoutSecrets(DeliveryStreamDescription desc) {
        boolean hasSecrets = desc.getDestinations() != null && desc.getDestinations().stream()
                .anyMatch(d -> d.getRedshiftDestinationDescription() != null
                        || d.getHttpEndpointDestinationDescription() != null);
        if (!hasSecrets) {
            return desc;
        }
        DeliveryStreamDescription copy = mapper.convertValue(desc, DeliveryStreamDescription.class);
        for (DeliveryStreamDescription.Destination destination : copy.getDestinations()) {
            if (destination.getRedshiftDestinationDescription() != null) {
                destination.setRedshiftDestinationDescription(
                        destination.getRedshiftDestinationDescription().copyWithoutPassword());
            }
            if (destination.getHttpEndpointDestinationDescription() != null) {
                destination.setHttpEndpointDestinationDescription(
                        destination.getHttpEndpointDestinationDescription().copyWithoutAccessKey());
            }
        }
        return copy;
    }

    private static Integer optionalLimit(JsonNode request, int max) {
        JsonNode limitNode = request.get("Limit");
        if (limitNode == null || limitNode.isNull()) {
            return null;
        }
        if (!limitNode.isIntegralNumber() || !JsonNodes.canConvertToLong(limitNode)) {
            throw new AwsException("ValidationException", "Limit must be between 1 and " + max + ".", 400);
        }
        String violation = SmithyValidationErrors.Violations.WITHOUT_VALUES
                .outOfRange("limit", JsonNodes.longValue(limitNode), 1, max);
        if (violation != null) {
            throw SmithyValidationErrors.validationException(violation);
        }
        return limitNode.asInt();
    }

    /** DeliveryStreamType values the 2015-08-04 model enumerates. */
    private static final List<String> DELIVERY_STREAM_TYPES = List.of(
            "DirectPut", "KinesisStreamAsSource", "MSKAsSource", "DatabaseAsSource");

    /**
     * Enforces a modeled list min/max. A missing member on the tag operations is
     * treated as the modeled min-1 violation, matching real Firehose, which
     * requires the list on TagDeliveryStream/UntagDeliveryStream/PutRecordBatch.
     */
    private static void requireListSize(JsonNode list, String member, int min, int max) {
        int size = list == null || list.isNull() || !list.isArray() ? 0 : list.size();
        if (size < min || size > max) {
            throw new AwsException("InvalidArgumentException",
                    member + " must contain between " + min + " and " + max + " entries.", 400);
        }
    }
}
