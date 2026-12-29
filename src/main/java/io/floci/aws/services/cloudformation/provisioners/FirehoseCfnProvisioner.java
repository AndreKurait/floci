package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.firehose.FirehoseDestinations;
import io.floci.aws.services.firehose.FirehoseKeyAuthorizer;
import io.floci.aws.services.firehose.FirehoseService;
import io.floci.aws.services.firehose.S3DestinationValidator;
import io.floci.aws.services.firehose.StreamEncryption;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription.DeliveryStreamEncryptionConfiguration;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription.KinesisStreamSource;
import io.floci.aws.services.firehose.model.HttpEndpointDestination;
import io.floci.aws.services.firehose.model.RedshiftDestination;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.BooleanNode;
import tools.jackson.databind.node.IntNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

/** Provisions {@code AWS::KinesisFirehose::DeliveryStream}. */
@ApplicationScoped
public class FirehoseCfnProvisioner extends UntaggedCfnLifecycle {

    private static final String TYPE = "AWS::KinesisFirehose::DeliveryStream";
    private static final String ENCRYPTION = "DeliveryStreamEncryptionConfigurationInput";
    private static final int DELIVERY_STREAM_NAME_MAX_LENGTH = 64;
    private static final int DEFAULT_BUFFER_SIZE_MB = 5;
    private static final int DEFAULT_BUFFER_INTERVAL_SECONDS = 300;
    private static final String PASSWORDS = "passwords";
    /** Where a stream has what its destination asks for, by the name of the member. */
    private static final Map<String, String> SECRETS = Map.of(
            "Password", "/Destinations/0/RedshiftDestinationDescription",
            "AccessKey", "/Destinations/0/HttpEndpointDestinationDescription/EndpointConfiguration");
    private static final Set<String> NUMBER_MEMBERS = Set.of("SizeInMBs", "IntervalInSeconds", "DurationInSeconds");

    private final FirehoseService firehoseService;
    private final FirehoseKeyAuthorizer keys;
    private final CfnOperationCaller operationCaller;

    @Inject
    public FirehoseCfnProvisioner(FirehoseService firehoseService, FirehoseKeyAuthorizer keys,
                                  CfnOperationCaller operationCaller) {
        this.firehoseService = firehoseService;
        this.keys = keys;
        this.operationCaller = operationCaller;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return properties.identifying(id -> firehoseService.describeDeliveryStream(id.getFirst()) != null);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        begin(r, ctx);
        NamedChange change = ctx.changes(TYPE, props, ctx.resolveOptional(props, "DeliveryStreamName"),
                r.getLogicalId(), DELIVERY_STREAM_NAME_MAX_LENGTH, false, UnaryOperator.identity());
        String name = change.name();
        boolean update = ctx.isUpdate() && !change.replaces();

        DeliveryStreamDescription.S3Destination s3 = null;
        boolean extended = props != null && props.has("ExtendedS3DestinationConfiguration");
        JsonNode s3Node = extended
                ? props.get("ExtendedS3DestinationConfiguration")
                : (props != null ? props.get("S3DestinationConfiguration") : null);
        if (s3Node != null && !s3Node.isNull()) {
            s3 = new DeliveryStreamDescription.S3Destination();

            s3.setCompressionFormat(
                blankToNull(ctx.engine().resolve(s3Node.path("CompressionFormat")))
            );
            s3.setBucketArn(blankToNull(ctx.engine().resolve(s3Node.path("BucketARN"))));
            s3.setPrefix(blankToNull(ctx.engine().resolve(s3Node.path("Prefix"))));
            s3.setRoleArn(blankToNull(ctx.engine().resolve(s3Node.path("RoleARN"))));
            s3.setErrorOutputPrefix(blankToNull(ctx.engine().resolve(s3Node.path("ErrorOutputPrefix"))));
            s3.setCloudWatchLoggingOptions(structured(s3Node, "CloudWatchLoggingOptions",
                    DeliveryStreamDescription.CloudWatchLoggingOptions.class, ctx));
            s3.setEncryptionConfiguration(structured(s3Node, "EncryptionConfiguration",
                    DeliveryStreamDescription.EncryptionConfiguration.class, ctx));
            // Only the extended shape models these, so the legacy one carries none, as on the API path.
            if (extended) {
                s3.setProcessingConfiguration(structured(s3Node, "ProcessingConfiguration",
                        DeliveryStreamDescription.ProcessingConfiguration.class, ctx));
                s3.setFileExtension(clearableText(s3Node, "FileExtension", ctx));
                s3.setCustomTimeZone(clearableText(s3Node, "CustomTimeZone", ctx));
                s3.setDynamicPartitioningConfiguration(structured(s3Node, "DynamicPartitioningConfiguration",
                        DeliveryStreamDescription.DynamicPartitioningConfiguration.class, ctx));
                s3.setDataFormatConversionConfiguration(structured(s3Node, "DataFormatConversionConfiguration",
                        DeliveryStreamDescription.DataFormatConversionConfiguration.class, ctx));
                s3.setS3BackupMode(blankToNull(ctx.engine().resolve(s3Node.path("S3BackupMode"))));
                s3.setS3Backup(structured(s3Node, "S3BackupConfiguration",
                        DeliveryStreamDescription.S3Destination.class, ctx));
            }
            if (s3Node.has("BufferingHints")) {
                JsonNode hints = s3Node.get("BufferingHints");
                DeliveryStreamDescription.BufferingHints bufferingHints = new DeliveryStreamDescription.BufferingHints();
                bufferingHints.setSizeInMBs(parseIntProp(hints, "SizeInMBs", ctx, DEFAULT_BUFFER_SIZE_MB));
                bufferingHints.setIntervalInSeconds(
                        parseIntProp(hints, "IntervalInSeconds", ctx, DEFAULT_BUFFER_INTERVAL_SECONDS));
                s3.setBufferingHints(bufferingHints);
            }
            if (extended) {
                FirehoseDestinations.checkExtendedS3Configuration(s3);
            } else {
                S3DestinationValidator.validateWireShape(s3, "s3DestinationConfiguration");
            }
        }
        RedshiftDestination redshift = redshift(props, ctx, update);
        HttpEndpointDestination http = httpEndpoint(props, ctx, update);
        if (Stream.of(s3, redshift, http).filter(Objects::nonNull).count() > 1) {
            throw new AwsException("InvalidArgumentException",
                    "Only one destination configuration may be specified.", 400);
        }

        List<DeliveryStreamDescription.Tag> tags = new ArrayList<>();
        JsonNode tagsNode = props != null ? ctx.engine().resolveNode(props.get("Tags")) : null;
        if (tagsNode != null && tagsNode.isArray()) {
            for (JsonNode tag : tagsNode) {
                String key = ctx.engine().resolve(tag.path("Key"));
                if (!key.isEmpty()) {
                    tags.add(new DeliveryStreamDescription.Tag(key, ctx.engine().resolve(tag.path("Value"))));
                }
            }
        }

        KinesisStreamSource source = update ? null : kinesisSource(props, ctx);

        // provision is also the update path: createDeliveryStream refuses an existing name, so an update that keeps
        // the stream reconciles it.
        String arn;
        if (update) {
            DeliveryStreamDescription existing = firehoseService.describeDeliveryStream(name);
            arn = existing.getDeliveryStreamARN();
            // The encryption and the tags have actions of their own, so each is written only where it changes.
            DeliveryStreamDescription.S3Destination bucket = s3;
            change(r, ctx, () -> {
                if (!ctx.leavesAllBut(TYPE, props, ENCRYPTION, "Tags")) {
                    updateDestination(name, existing, bucket, redshift, http);
                }
                if (!ctx.leaves(TYPE, props, ENCRYPTION)) {
                    reconcileEncryption(name, props, ctx);
                }
                // UpdateDestination carries no tags.
            }, () -> MovedTags.move(r, props, ctx, name, this::tagCalls));
        } else {
            ctx.requireCreate(r, props);
            arn = create(name, s3, redshift, http, source, tags, props, ctx);
        }
        // Ref returns the delivery stream name; Fn::GetAtt Arn returns the stream ARN.
        r.setPhysicalId(name);
        r.getAttributes().put("Arn", arn);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        firehoseService.deleteDeliveryStream(physicalId);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        ObjectNode stream = MAPPER.valueToTree(firehoseService.describeDeliveryStream(physicalId));
        Map<String, String> passwords = new LinkedHashMap<>();
        SECRETS.forEach((name, path) -> {
            if (stream.at(path) instanceof ObjectNode holder && holder.hasNonNull(name)) {
                passwords.put(name, JsonNodes.asText(holder.remove(name)));
            }
        });
        ObjectNode held = MAPPER.createObjectNode();
        held.set("stream", stream);
        if (!passwords.isEmpty()) {
            held.set(PASSWORDS, HeldPasswords.hold(passwords));
        }
        return held;
    }

    @Override
    void release(JsonNode held) {
        HeldPasswords.release(held.path(PASSWORDS));
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        JsonNode now = MAPPER.valueToTree(firehoseService.describeDeliveryStream(physicalId));
        Map<String, String> passwords = HeldPasswords.of(held.path(PASSWORDS),
                name -> text(now.at(SECRETS.get(name)), name), physicalId);
        ObjectNode stream = structure(held, "stream");
        passwords.forEach((name, password) -> ((ObjectNode) stream.at(SECRETS.get(name))).put(name, password));
        firehoseService.restoreDeliveryStream(MAPPER.convertValue(stream, DeliveryStreamDescription.class));
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        boolean undone = undoUpdate(resource);
        MovedTags.restore(resource, this::tagCalls);
        return undone;
    }

    private String create(String name, DeliveryStreamDescription.S3Destination s3, RedshiftDestination redshift,
                         HttpEndpointDestination http, KinesisStreamSource source,
                         List<DeliveryStreamDescription.Tag> tags, JsonNode props, ProvisionContext ctx) {
        String type = blankToNull(ctx.resolveOptional(props, "DeliveryStreamType"));
        DeliveryStreamEncryptionConfiguration encryption =
                StreamEncryption.requested(resolved(props, ENCRYPTION, ctx)).orElse(null);
        keys.requireGrant(operationCaller.caller(ctx.region()), "CreateDeliveryStream", encryption,
                firehoseService.streamArn(ctx.region(), name));
        return http != null
                ? firehoseService.createHttpEndpointDeliveryStream(ctx.region(), name, http, tags, type, source,
                        encryption)
                : firehoseService.createDeliveryStream(ctx.region(), name, s3, redshift, tags, type, source,
                        encryption);
    }

    /** A template that declares no destination Floci has leaves the stored one alone. */
    private void updateDestination(String name, DeliveryStreamDescription existing,
                                   DeliveryStreamDescription.S3Destination s3, RedshiftDestination redshift,
                                   HttpEndpointDestination http) {
        String destinationId = existing.getDestinations() != null && !existing.getDestinations().isEmpty()
                ? existing.getDestinations().getFirst().getDestinationId() : null;
        if (http != null) {
            firehoseService.updateHttpEndpointDestination(name, existing.getVersionId(), destinationId, http);
        } else if (redshift != null) {
            firehoseService.updateRedshiftDestination(name, existing.getVersionId(), destinationId, redshift);
        } else if (s3 != null) {
            firehoseService.updateDestination(name, existing.getVersionId(), destinationId, s3);
        }
    }

    /**
     * Starts the server-side encryption the template declares. One the template drops is stopped: the registry
     * schema's update handler declares StopDeliveryStreamEncryption.
     */
    private void reconcileEncryption(String name, JsonNode props, ProvisionContext ctx) {
        Optional<DeliveryStreamEncryptionConfiguration> encryption =
                StreamEncryption.requested(resolved(props, ENCRYPTION, ctx));
        if (encryption.isPresent()) {
            keys.requireGrant(operationCaller.caller(ctx.region()), "StartDeliveryStreamEncryption", encryption.get(),
                    firehoseService.streamArn(ctx.region(), name));
            firehoseService.startDeliveryStreamEncryption(name, encryption.get());
        } else if (ctx.previouslyDeclared(ENCRYPTION)) {
            firehoseService.stopDeliveryStreamEncryption(name);
        }
    }

    private static KinesisStreamSource kinesisSource(JsonNode props, ProvisionContext ctx) {
        KinesisStreamSource source = props == null ? null
                : structured(props, "KinesisStreamSourceConfiguration", KinesisStreamSource.class, ctx);
        if (source != null && (blankToNull(source.getKinesisStreamArn()) == null
                || blankToNull(source.getRoleArn()) == null)) {
            throw new AwsException("ValidationError",
                    "KinesisStreamSourceConfiguration requires KinesisStreamARN and RoleARN.", 400);
        }
        return source;
    }

    private static RedshiftDestination redshift(JsonNode props, ProvisionContext ctx, boolean update) {
        JsonNode node = resolved(props, "RedshiftDestinationConfiguration", ctx);
        if (node == null) {
            return null;
        }
        return update ? FirehoseDestinations.redshiftUpdate(MAPPER, asUpdate(node))
                : FirehoseDestinations.redshiftConfiguration(MAPPER, node);
    }

    private static HttpEndpointDestination httpEndpoint(JsonNode props, ProvisionContext ctx, boolean update) {
        JsonNode node = resolved(props, "HttpEndpointDestinationConfiguration", ctx);
        if (node == null) {
            return null;
        }
        return update ? FirehoseDestinations.httpEndpointUpdate(MAPPER, asUpdate(node))
                : FirehoseDestinations.httpEndpointConfiguration(MAPPER, node);
    }

    /** A template names the S3 members as {@code CreateDeliveryStream} does, {@code UpdateDestination} has its own names. */
    private static ObjectNode asUpdate(JsonNode configuration) {
        ObjectNode update = (ObjectNode) configuration;
        renameOver(update, "S3Configuration", "S3Update");
        renameOver(update, "S3BackupConfiguration", "S3BackupUpdate");
        return update;
    }

    private static void renameOver(ObjectNode node, String from, String to) {
        node.remove(to);
        rename(node, from, to);
    }

    /** The object a template declares, with its numbers and booleans typed, or null when it declares none. */
    private static JsonNode resolved(JsonNode props, String name, ProvisionContext ctx) {
        JsonNode value = props == null || !props.has(name) ? null
                : ctx.engine().resolveNodeOmittingNoValue(props.get(name));
        if (value == null || value.isNull() || value.isMissingNode()) {
            return null;
        }
        if (!value.isObject()) {
            throw new AwsException("ValidationError", TYPE + " has an invalid " + name + ": expected an object", 400);
        }
        return typed("", value);
    }

    /**
     * CloudFormation takes a number or a boolean as text, as a parameter gives it, and text as a number; the request
     * model does not. Every member of these objects that is not named here is text.
     */
    private static JsonNode typed(String name, JsonNode value) {
        if (value.isObject()) {
            ObjectNode typed = MAPPER.createObjectNode();
            value.properties().forEach(member -> typed.set(member.getKey(), typed(member.getKey(), member.getValue())));
            return typed;
        }
        if (value.isArray()) {
            ArrayNode typed = MAPPER.createArrayNode();
            value.forEach(item -> typed.add(typed("", item)));
            return typed;
        }
        String text = JsonNodes.asText(value);
        if (NUMBER_MEMBERS.contains(name)) {
            return text.matches("\\d{1,9}") ? IntNode.valueOf(Integer.parseInt(text)) : value;
        }
        if ("Enabled".equals(name)) {
            return text.matches("(?i)true|false") ? BooleanNode.valueOf(Boolean.parseBoolean(text)) : value;
        }
        return value.isNull() ? value : StringNode.valueOf(text);
    }

    private MovedTags.Calls tagCalls(String name, String region) {
        return new MovedTags.Calls(() -> tags(firehoseService.describeDeliveryStream(name)),
                keys -> firehoseService.untagDeliveryStream(name, keys),
                tags -> firehoseService.tagDeliveryStream(name, tags.entrySet().stream()
                        .map(tag -> new DeliveryStreamDescription.Tag(tag.getKey(), tag.getValue())).toList()));
    }

    private static Map<String, String> tags(DeliveryStreamDescription stream) {
        Map<String, String> tags = new LinkedHashMap<>();
        stream.getTags().forEach(tag -> tags.put(tag.getKey(), tag.getValue()));
        return tags;
    }

    /**
     * A structured destination member with its intrinsics resolved, read into the type
     * CreateDeliveryStream reads it into. Null when the template leaves it out or AWS::NoValue
     * drops it, which on an update keeps the stored value, as UpdateDestination does. A member
     * present as anything but an object fails the resource, as CloudFormation rejects it.
     */
    private static <T> T structured(JsonNode destination, String name, Class<T> type, ProvisionContext ctx) {
        JsonNode resolved = ctx.engine().resolveNodeOmittingNoValue(destination.get(name));
        if (resolved == null || resolved.isMissingNode()) {
            return null;
        }
        try {
            return MAPPER.treeToValue(resolved, type);
        } catch (JacksonException e) {
            throw new AwsException("ValidationError",
                    "AWS::KinesisFirehose::DeliveryStream has an invalid " + name + ": " + e.getOriginalMessage(), 400);
        }
    }

    /**
     * A string member an update can clear: {@code ""} is kept, as it brings back the compression
     * extension or UTC, while a member the template omits or drops with {@code AWS::NoValue} is null
     * and so keeps the stored value, as {@link #structured} does.
     */
    private static String clearableText(JsonNode destination, String name, ProvisionContext ctx) {
        JsonNode resolved = ctx.engine().resolveNodeOmittingNoValue(destination.get(name));
        return resolved == null || resolved.isMissingNode() ? null : JsonNodes.asText(resolved);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private int parseIntProp(JsonNode props, String name, ProvisionContext ctx, int fallback) {
        String value = ctx.resolveOptional(props, name);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
