package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.FlowLogSettings;
import io.floci.aws.services.ec2.model.FlowLogTagFieldSpecification;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * What AWS refuses of a flow log's settings. First the form of each member, which AWS checks before it looks at the
 * resources, then what does not go together. The codes and texts are those AWS's evaluation suite records for
 * CreateFlowLogs, but for the number and the types of the tag fields, which the reference of
 * TagFieldSpecificationRequest gives without a text.
 */
final class FlowLogRules {

    private static final String CLOUD_WATCH_LOGS = "cloud-watch-logs";
    private static final String S3 = "s3";
    private static final String FIREHOSE = "kinesis-data-firehose";
    private static final Set<String> DESTINATION_TYPES = Set.of(CLOUD_WATCH_LOGS, S3, FIREHOSE);
    private static final Set<String> TRAFFIC_TYPES = Set.of("ACCEPT", "REJECT", "ALL");
    private static final Set<String> RESOURCE_TYPES = Set.of("VPC", "Subnet", "NetworkInterface", "TransitGateway",
            "TransitGatewayAttachment", "RegionalNatGateway", "CoreNetwork", "CoreNetworkEdge",
            "CoreNetworkAttachment");
    private static final Set<String> FILE_FORMATS = Set.of("plain-text", "parquet");
    private static final Set<Integer> AGGREGATION_INTERVALS = Set.of(60, 600);
    private static final Set<String> TAG_FIELD_RESOURCE_TYPES =
            Set.of("network-interface", "instance", "auto-scaling-group");
    /** A default VPC or subnet kept from before their ids were the account's has a name, as in {@link Ec2IdTypes}. */
    private static final Pattern RESOURCE_ID = Pattern.compile(
            "(vpc|subnet|eni|tgw|tgw-attach|nat)-([0-9a-f]+|default(-[a-z0-9-]+)?)");

    private FlowLogRules() {
    }

    /** Whether the resource is one of Cloud WAN, whose ids and record fields are of their own and not checked. */
    private static boolean isOfCloudWan(String resourceType) {
        return resourceType != null && resourceType.startsWith("CoreNetwork");
    }

    /** Refuses a malformed id. */
    static void requireResourceIds(String resourceType, List<String> resourceIds) {
        if (!isOfCloudWan(resourceType) && !resourceIds.stream().allMatch(id -> RESOURCE_ID.matcher(id).matches())) {
            throw invalidFormat(resourceIds, "resourceId");
        }
    }

    /** Refuses a member that is not of its form. */
    static void requireForm(String resourceType, FlowLogSettings settings) {
        requireOneOf(RESOURCE_TYPES, resourceType, "resourceType");
        requireOneOf(TRAFFIC_TYPES, settings.trafficType(), "trafficType");
        requireOneOf(DESTINATION_TYPES, settings.logDestinationType(), "logDestinationType");
        requireOneOf(FILE_FORMATS, settings.fileFormat(), "destinationOptions.fileFormat");
        if (isGiven(settings.logDestination()) && !AwsArnUtils.isArn(settings.logDestination())) {
            throw invalidFormat(settings.logDestination(), "logDestination");
        }
        if (isGiven(settings.logFormat()) && !FlowLogFields.isFormat(settings.logFormat())) {
            throw invalidFormat(settings.logFormat(), "logFormat");
        }
        requireTagFields(settings.extras().tagFieldSpecifications());
    }

    /** Refuses settings that do not go together, for a flow log of a resource of {@code region}. */
    static void requireConsistent(String region, String resourceType, FlowLogSettings settings) {
        if (!AGGREGATION_INTERVALS.contains(settings.maxAggregationInterval())) {
            throw refused("Invalid Flow Log Max Aggregation Interval.");
        }
        String destination = settings.logDestination();
        boolean namesGroup = isGiven(settings.logGroupName());
        if (namesGroup && isGiven(destination)) {
            throw refused("Please only provide LogGroupName or only provide LogDestination.");
        }
        if (!namesGroup && !isGiven(destination)) {
            throw refused("LogDestination can't be empty if LogGroupName is not provided.");
        }
        String type = FlowLogService.effectiveLogDestinationType(settings.logDestinationType(), destination,
                settings.logGroupName());
        if (namesGroup && !CLOUD_WATCH_LOGS.equals(type)) {
            throw refused("LogDestination type must be cloud-watch-logs if LogGroupName is provided.");
        }
        if (settings.hasDestinationOptions() && !S3.equals(type)) {
            throw refused("DestinationOptions is not supported when LogDestinationType is " + type);
        }
        switch (type) {
            case CLOUD_WATCH_LOGS -> requireLogGroup(settings, namesGroup);
            case FIREHOSE -> requireDeliveryStream(region, settings);
            default -> {
                if (isGiven(settings.deliverLogsPermissionArn())) {
                    throw refused("DeliverLogsPermissionArn is not applicable for s3 delivery");
                }
            }
        }
        List<String> unknown = isGiven(settings.logFormat()) && !isOfCloudWan(resourceType)
                ? FlowLogFields.unknown(FlowLogFields.named(settings.logFormat())) : List.of();
        if (!unknown.isEmpty()) {
            throw refused("Unknown fields provided: "
                    + unknown.stream().map(field -> "'" + field + "'").collect(Collectors.joining(", ")));
        }
    }

    private static void requireLogGroup(FlowLogSettings settings, boolean namesGroup) {
        if (!isGiven(settings.deliverLogsPermissionArn())) {
            throw refused("DeliverLogsPermissionArn can't be empty if LogDestinationType is cloud-watch-logs.");
        }
        if (!namesGroup && FlowLogService.logGroupFromArn(settings.logDestination()) == null) {
            throw refused("Invalid cloud-watch-logs destination: " + settings.logDestination());
        }
    }

    private static void requireDeliveryStream(String region, FlowLogSettings settings) {
        String destination = settings.logDestination();
        if (!AwsArnUtils.isArnFor(destination, "firehose")) {
            throw refused("Invalid Kinesis Data Firehose LogDestination: " + destination);
        }
        if (!region.equals(AwsArnUtils.parse(destination).region())) {
            throw refused("Invalid Kinesis Data Firehose LogDestination " + destination
                    + ". Cross-region delivery not supported.");
        }
        if (isGiven(settings.deliverLogsPermissionArn()) != isGiven(settings.extras().deliverCrossAccountRole())) {
            throw refused("When providing a role for cross-account delivery, both the DeliverLogsPermissionArn and "
                    + "DeliverCrossAccountRole fields must be set.");
        }
    }

    private static void requireTagFields(List<FlowLogTagFieldSpecification> specifications) {
        if (specifications.size() > 3) {
            throw new AwsException("InvalidParameterValue", "TagFieldSpecification accepts at most 3 entries, but "
                    + specifications.size() + " were given.", 400);
        }
        for (int i = 0; i < specifications.size(); i++) {
            FlowLogTagFieldSpecification specification = specifications.get(i);
            if (specification.getResourceType() == null
                    || !TAG_FIELD_RESOURCE_TYPES.contains(specification.getResourceType())) {
                throw new AwsException("InvalidParameterValue", "Value (" + specification.getResourceType()
                        + ") for parameter TagFieldSpecification.ResourceType is invalid.", 400);
            }
            List<String> keys = specification.getTagKeys();
            if (keys.isEmpty() || keys.stream().anyMatch(key -> key == null || key.isEmpty() || key.length() > 128)) {
                throw invalidFormat(keys, "tagFieldSpecifications." + (i + 1) + ".member.tagKeys");
            }
            if (keys.size() > 2) {
                throw new AwsException("InvalidParameterValue",
                        "TagFieldSpecification.TagKey accepts 1 or 2 keys for each resource type.", 400);
            }
        }
    }

    private static void requireOneOf(Set<String> values, String value, String member) {
        if (isGiven(value) && !values.contains(value)) {
            throw invalidFormat(value, member);
        }
    }

    static AwsException invalidFormat(Object value, String member) {
        return new AwsException("InvalidParameterValue", "1 validation error detected: Value '" + value + "' at '"
                + member + "' has an invalid format", 400);
    }

    private static AwsException refused(String message) {
        return new AwsException("InvalidParameter", message, 400);
    }

    private static boolean isGiven(String value) {
        return value != null && !value.isBlank();
    }
}
