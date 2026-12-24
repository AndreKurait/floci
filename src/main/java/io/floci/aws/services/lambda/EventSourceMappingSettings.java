package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.amazonmq.AmazonMqResourceType;
import io.floci.aws.services.dynamodb.DynamoDbResourceType;
import io.floci.aws.services.lambda.model.ProvisionedPollerConfig;
import io.floci.aws.services.lambda.model.ScalingConfig;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Reads the settings of an event source mapping that depend on its kind of source out of a create or update request,
 * with the limits the Lambda API reference gives them. A mapping without an {@code EventSourceArn} is one to a
 * self-managed Apache Kafka cluster.
 */
final class EventSourceMappingSettings {

    private static final Pattern DYNAMODB_STREAM = Pattern.compile(
            DynamoDbResourceType.TABLE.resource("[^/]+" + DynamoDbResourceType.STREAM.nestedPrefix() + "[^/]+"));
    private static final Pattern BROKER = Pattern.compile(AmazonMqResourceType.BROKER.resource("[^:]+:[^:]+"));
    private static final int UUID_LENGTH = 36;
    private static final int DEFAULT_MAXIMUM_POLLERS = 200;
    private static final int MAX_MINIMUM_POLLERS = 200;
    private static final int MAX_POLLER_GROUP_NAME_LENGTH = 128;
    private static final Pattern POLLER_GROUP_NAME = Pattern.compile("[a-zA-Z0-9-_]*");
    private static final String DOCUMENT_DB = "DocumentDBEventSourceConfig";
    private static final int MAX_DATABASE_NAME_LENGTH = 63;
    private static final Pattern DATABASE_NAME = Pattern.compile("[^ /\\.$\\x22]*");
    private static final int MAX_COLLECTION_NAME_LENGTH = 57;
    private static final Pattern COLLECTION_NAME =
            Pattern.compile("(^(?!(system\\x2e)))(^[_a-zA-Z0-9])([^$]*)");
    private static final int MAX_QUEUE_NAME_LENGTH = 1000;
    private static final List<String> FULL_DOCUMENTS = List.of("UpdateLookup", "Default");
    private static final Set<String> SYSTEM_LOG_LEVELS = Set.of("DEBUG", "INFO", "WARN");

    private EventSourceMappingSettings() {
    }

    /** Refuses a path that cannot hold a mapping's UUID, before the mapping is looked up. */
    static void requireUuid(String uuid) {
        // The recorded texts name the bound that is broken, though both are the same.
        String violation = uuid.length() < UUID_LENGTH
                ? SmithyValidationErrors.lengthTooShort("uUID", uuid, UUID_LENGTH)
                : SmithyValidationErrors.lengthOutOfRange("uUID", uuid, 0, UUID_LENGTH);
        if (violation != null) {
            throw SmithyValidationErrors.validationException(violation);
        }
    }

    /**
     * Refuses an ARN that is not of a queue, stream or cluster Floci takes a mapping for, with the text AWS's
     * evaluation suite records for a bucket, a DynamoDB table or a broker without its ID
     * (https://github.com/aws/aws-emulator-evaluation-suite).
     */
    static void requireKnownSource(String eventSourceArn) {
        AwsArnUtils.Arn source = AwsArnUtils.parse(eventSourceArn);
        if (AwsArnUtils.isArnFor(eventSourceArn, "dynamodb")
                && !DYNAMODB_STREAM.matcher(source.resource()).matches()) {
            throw unexpectedFormat(source, DynamoDbResourceType.TABLE.resource(
                    "TableName" + DynamoDbResourceType.STREAM.nestedPrefix() + "StreamId"));
        }
        if (isBroker(eventSourceArn) && !BROKER.matcher(source.resource()).matches()) {
            throw unexpectedFormat(source, AmazonMqResourceType.BROKER.resource("brokerName:brokerId"));
        }
        if (!AwsArnUtils.isArnFor(eventSourceArn, "sqs") && !LambdaService.isStreamSource(eventSourceArn)
                && !AwsArnUtils.isArnFor(eventSourceArn, "kafka", "cluster")
                && !AwsArnUtils.isArnFor(eventSourceArn, "kafka", "vpc-connection")
                && !isDocumentDb(eventSourceArn) && !isBroker(eventSourceArn)) {
            throw invalid("Unrecognized event source. Unsupported source arn : " + eventSourceArn);
        }
    }

    private static AwsException unexpectedFormat(AwsArnUtils.Arn source, String resource) {
        return invalid("Unrecognized event source. Expected arn of format " + new AwsArnUtils.Arn(
                source.partition(), source.service(), source.region(), "123456789012", resource));
    }

    /** A DocumentDB cluster has the ARN of an Amazon RDS one. */
    static boolean isDocumentDb(String eventSourceArn) {
        return AwsArnUtils.isArnFor(eventSourceArn, "rds", "cluster");
    }

    static boolean isBroker(String eventSourceArn) {
        return AwsArnUtils.isArnFor(eventSourceArn, "mq", "broker");
    }

    /** Whether Lambda signs in to the source with credentials of its own, which a mapping then names. */
    static boolean takesSourceAccess(String eventSourceArn) {
        return isKafkaSource(eventSourceArn) || isDocumentDb(eventSourceArn) || isBroker(eventSourceArn);
    }

    static boolean isKafkaSource(String eventSourceArn) {
        return eventSourceArn == null || AwsArnUtils.isArnFor(eventSourceArn, "kafka");
    }

    /**
     * Provisioned mode, with the default of a number that is left out: 2 to 200 pollers for SQS and 1 to 200 for
     * Kafka. An empty {@code ProvisionedPollerConfig} is none, which is how an update switches the mode off.
     */
    static ProvisionedPollerConfig provisionedPollers(Map<String, Object> request, String eventSourceArn) {
        Map<String, Object> config = LambdaService.structureMember(request, "ProvisionedPollerConfig");
        if (config == null) {
            return null;
        }
        boolean sqs = AwsArnUtils.isArnFor(eventSourceArn, "sqs");
        if (!sqs && !isKafkaSource(eventSourceArn)) {
            throw invalid("ProvisionedPollerConfig is only supported for Amazon SQS, Amazon MSK, and self-managed "
                    + "Apache Kafka event source mappings");
        }
        if (config.values().stream().allMatch(Objects::isNull)) {
            return null;
        }
        int least = sqs ? 2 : 1;
        Integer minimum = LambdaService.boundedInteger(config.get("MinimumPollers"),
                "ProvisionedPollerConfig.MinimumPollers", least, MAX_MINIMUM_POLLERS);
        Integer maximum = LambdaService.boundedInteger(config.get("MaximumPollers"),
                "ProvisionedPollerConfig.MaximumPollers", least, sqs ? 10_000 : 2_000);
        int pollers = minimum == null ? least : minimum;
        int most = maximum == null ? DEFAULT_MAXIMUM_POLLERS : maximum;
        if (most < pollers) {
            throw invalid("ProvisionedPollerConfig.MaximumPollers must be greater than or equal to MinimumPollers");
        }
        return new ProvisionedPollerConfig(pollers, most, pollerGroupName(config, sqs));
    }

    private static String pollerGroupName(Map<String, Object> config, boolean sqs) {
        String name = text(config, "PollerGroupName", "ProvisionedPollerConfig.PollerGroupName");
        if (name == null) {
            return null;
        }
        if (sqs) {
            throw invalid("ProvisionedPollerConfig.PollerGroupName is only supported for Amazon MSK and self-managed "
                    + "Apache Kafka event source mappings");
        }
        if (name.length() > MAX_POLLER_GROUP_NAME_LENGTH || !POLLER_GROUP_NAME.matcher(name).matches()) {
            throw invalid("ProvisionedPollerConfig.PollerGroupName must have at most " + MAX_POLLER_GROUP_NAME_LENGTH
                    + " characters and match " + POLLER_GROUP_NAME.pattern());
        }
        return name.isEmpty() ? null : name;
    }

    /** "You cannot use the maximum concurrency setting and provisioned mode at the same time." */
    static void requireOneWayToScale(ScalingConfig scaling, ProvisionedPollerConfig provisioned) {
        if (scaling != null && scaling.getMaximumConcurrency() != null && provisioned != null) {
            throw invalid("ScalingConfig and ProvisionedPollerConfig cannot be used at the same time");
        }
    }

    /** The {@code SystemLogLevel} of a Kafka mapping's {@code LoggingConfig}, or {@code null} when it is empty. */
    static String systemLogLevel(Map<String, Object> request, String eventSourceArn) {
        Map<String, Object> config = LambdaService.structureMember(request, "LoggingConfig");
        if (config == null) {
            return null;
        }
        if (!isKafkaSource(eventSourceArn)) {
            throw invalid("LoggingConfig is only supported for Amazon MSK and self-managed Apache Kafka event source "
                    + "mappings");
        }
        String level = text(config, "SystemLogLevel", "LoggingConfig.SystemLogLevel");
        if (level != null && !SYSTEM_LOG_LEVELS.contains(level)) {
            throw invalid("LoggingConfig.SystemLogLevel must be DEBUG, INFO or WARN");
        }
        return level;
    }

    /**
     * The database and collection whose changes a DocumentDB mapping reads, or {@code null} when the request does not
     * say. {@code FullDocument} is {@code Default} when it is left out.
     */
    static Map<String, String> documentDb(Map<String, Object> request, String eventSourceArn) {
        Map<String, Object> config = LambdaService.structureMember(request, DOCUMENT_DB);
        if (config == null) {
            return null;
        }
        if (!isDocumentDb(eventSourceArn)) {
            throw invalid(DOCUMENT_DB + " is only supported for Amazon DocumentDB event source mappings");
        }
        Map<String, String> documentDb = new LinkedHashMap<>();
        putName(documentDb, config, "DatabaseName", "databaseName", MAX_DATABASE_NAME_LENGTH, DATABASE_NAME);
        putName(documentDb, config, "CollectionName", "collectionName", MAX_COLLECTION_NAME_LENGTH, COLLECTION_NAME);
        String fullDocument = text(config, "FullDocument", DOCUMENT_DB + ".FullDocument");
        LambdaService.validateEnum(fullDocument, "documentDBEventSourceConfig.fullDocument", FULL_DOCUMENTS);
        documentDb.put("FullDocument", fullDocument == null ? "Default" : fullDocument);
        return documentDb;
    }

    /** {@link #documentDb} of a create request, which has to name the database of a DocumentDB mapping. */
    static Map<String, String> createdDocumentDb(Map<String, Object> request, String eventSourceArn) {
        Map<String, String> documentDb = documentDb(request, eventSourceArn);
        if (isDocumentDb(eventSourceArn) && (documentDb == null || !documentDb.containsKey("DatabaseName"))) {
            throw invalid("Invalid parameters: documentDBEventSourceConfig, databaseName");
        }
        return documentDb;
    }

    private static void putName(Map<String, String> documentDb, Map<String, Object> config, String member,
                                String field, int maxLength, Pattern pattern) {
        String name = text(config, member, DOCUMENT_DB + "." + member);
        if (name != null) {
            String path = "documentDBEventSourceConfig." + field;
            LambdaService.validateNonEmpty(name, path, false);
            LambdaService.validateMaxLength(name, path, maxLength);
            LambdaService.validatePattern(name, path, pattern);
            documentDb.put(member, name);
        }
    }

    /**
     * The {@code Queues} of a request, at most one, or {@code null} when it has none. AWS's evaluation suite records
     * the refusal of two before the function is looked up (https://github.com/aws/aws-emulator-evaluation-suite).
     */
    static List<String> requestedQueues(Map<String, Object> request) {
        Object requested = request.get("Queues");
        if (requested == null) {
            return null;
        }
        if (!(requested instanceof List<?> list) || !list.stream().allMatch(String.class::isInstance)) {
            throw new AwsException("SerializationException", "Queues must be a list of strings or null", 400);
        }
        if (list.size() > 1) {
            throw SmithyValidationErrors.validationException("Value '" + list + "' at 'queues' failed to satisfy "
                    + "constraint: Member must have length less than or equal to 1");
        }
        return list.stream().map(String.class::cast).toList();
    }

    /** The one queue of {@link #requestedQueues} an Amazon MQ mapping consumes, or {@code null} for none. */
    static List<String> queues(List<String> requested, String eventSourceArn) {
        if (requested == null) {
            return null;
        }
        if (!isBroker(eventSourceArn)) {
            throw invalid("Queues is only supported for Amazon MQ event source mappings");
        }
        if (requested.isEmpty()) {
            throw invalid("Queues must hold exactly one queue");
        }
        String queue = requested.getFirst();
        LambdaService.validateNonEmpty(queue, "queues.member", false);
        LambdaService.validateMaxLength(queue, "queues.member", MAX_QUEUE_NAME_LENGTH);
        return requested;
    }

    static String text(Map<String, Object> structure, String member, String path) {
        Object value = structure.get(member);
        if (value != null && !(value instanceof String)) {
            throw new AwsException("SerializationException", path + " must be a string or null", 400);
        }
        return (String) value;
    }

    static AwsException invalid(String message) {
        return new AwsException("InvalidParameterValueException", message, 400);
    }
}
