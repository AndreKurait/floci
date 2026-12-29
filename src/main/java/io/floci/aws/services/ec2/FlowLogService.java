package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AvailabilityZoneIds;
import io.floci.aws.core.common.AvailabilityZones;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Gzip;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsResourceType;
import io.floci.aws.services.ec2.model.FlowLog;
import io.floci.aws.services.ec2.model.FlowLogExtras;
import io.floci.aws.services.ec2.model.FlowLogTagFieldSpecification;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceNetworkInterface;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.Reservation;
import io.floci.aws.services.ec2.model.VpcEndpoint;
import io.floci.core.storage.StorageBackend;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.floci.aws.services.ec2.Ec2Ids.randomHex;

/**
 * Manages VPC Flow Logs (a floci addition — absent upstream) and a background
 * generator that synthesizes realistic VPC flow-log records and delivers them
 * to the configured S3 bucket.
 *
 * <p>Records use the AWS VPC Flow Logs <b>default format</b> (version 5, the
 * full 29-field space-delimited layout with a header line) and are written
 * under the exact AWS S3 key prefix
 * {@code AWSLogs/{account}/vpcflowlogs/{region}/{yyyy}/{MM}/{dd}/...log.gz}, or the one the flow
 * log's Hive-compatible and per-hour partitions give.
 * This is the exact layout AWS uses, so any tool that lists and parses VPC flow
 * logs can ingest the emulated traffic with no real cloud spend.</p>
 *
 * <p>Records are correlated to the real EC2 inventory: source/destination
 * addresses, ENI ids, instance ids, subnet ids and vpc ids are taken from the
 * instances/ENIs that actually exist in {@link Ec2Service} for the flow log's
 * resource, so the synthesized flows reference resources that genuinely exist.</p>
 */
@ApplicationScoped
public class FlowLogService {

    private static final Logger LOG = Logger.getLogger(FlowLogService.class);

    public static final String CREATE_LOG_DELIVERY = "logs:CreateLogDelivery";
    public static final String DELETE_LOG_DELIVERY = "logs:DeleteLogDelivery";

    /**
     * The format a flow log is created with when CreateFlowLogs omits LogFormat, which
     * DescribeFlowLogs reports for it thereafter. Version 2 fields in the order AWS documents.
     */
    public static final String DEFAULT_LOG_FORMAT =
            "${version} ${account-id} ${interface-id} ${srcaddr} ${dstaddr} ${srcport} "
            + "${dstport} ${protocol} ${packets} ${bytes} ${start} ${end} ${action} ${log-status}";

    /**
     * Every field a flow log record can carry, against the format version that introduced it.
     *
     * <p>The version a record reports is the highest of the versions its selected fields belong
     * to, which is how AWS numbers a format. A record of version 2 fields alone reports 2, and one
     * naming any version 5 field reports 5.
     */
    private static final Map<String, Integer> FIELD_VERSIONS = Map.ofEntries(
            Map.entry("version", 2), Map.entry("account-id", 2), Map.entry("interface-id", 2),
            Map.entry("srcaddr", 2), Map.entry("dstaddr", 2), Map.entry("srcport", 2),
            Map.entry("dstport", 2), Map.entry("protocol", 2), Map.entry("packets", 2),
            Map.entry("bytes", 2), Map.entry("start", 2), Map.entry("end", 2),
            Map.entry("action", 2), Map.entry("log-status", 2),
            Map.entry("vpc-id", 3), Map.entry("subnet-id", 3), Map.entry("instance-id", 3),
            Map.entry("tcp-flags", 3), Map.entry("type", 3), Map.entry("pkt-srcaddr", 3),
            Map.entry("pkt-dstaddr", 3),
            Map.entry("region", 4), Map.entry("az-id", 4), Map.entry("sublocation-type", 4),
            Map.entry("sublocation-id", 4),
            Map.entry("pkt-src-aws-service", 5), Map.entry("pkt-dst-aws-service", 5),
            Map.entry("flow-direction", 5), Map.entry("traffic-path", 5));

    private static final Pattern FLOW_LOG_ID = Pattern.compile("fl-[0-9a-f]+");

    /**
     * One ${field-name} token of a LogFormat.
     *
     * <p>Deliberately not restricted to the fields below. A token this emulator does not recognise
     * still names a column the caller asked for, and matching it keeps that column in place.
     */
    private static final Pattern FIELD_TOKEN = Pattern.compile("\\$\\{([^}\\s]+)\\}");

    /**
     * The fields a flow log created without a LogFormat delivers, read from the same constant the
     * describe reports rather than repeated, so the two cannot drift apart.
     */
    static final List<String> DEFAULT_FIELDS = tokensOf(DEFAULT_LOG_FORMAT);

    private static final DateTimeFormatter DAY_FMT =
            DateTimeFormatter.ofPattern("yyyy/MM/dd/").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter HOUR_FMT =
            DateTimeFormatter.ofPattern("HH/").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter HIVE_DAY_FMT =
            DateTimeFormatter.ofPattern("'year='yyyy'/month='MM'/day='dd/").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter HIVE_HOUR_FMT =
            DateTimeFormatter.ofPattern("'hour='HH/").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter FILE_TS_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmm'Z'").withZone(ZoneOffset.UTC);

    // flowLogId -> FlowLog (persisted via StorageFactory so flow logs survive a
    // restart in persistent/hybrid/wal modes and generation resumes)
    private final StorageBackend<String, FlowLog> flowLogs;

    private final Ec2Service ec2Service;
    private final FlowLogBucketAccess bucketAccess;
    private ScheduledExecutorService scheduler;

    @Inject
    public FlowLogService(Ec2Service ec2Service, FlowLogBucketAccess bucketAccess, StorageFactory storageFactory) {
        this(ec2Service, bucketAccess,
                storageFactory.create("ec2", "ec2-flow-logs.json", new TypeReference<Map<String, FlowLog>>() {}));
    }

    // Package-private for hermetic tests (pass an in-memory StorageBackend directly).
    FlowLogService(Ec2Service ec2Service, FlowLogBucketAccess bucketAccess,
                   StorageBackend<String, FlowLog> flowLogs) {
        this.ec2Service = ec2Service;
        this.bucketAccess = bucketAccess;
        this.flowLogs = flowLogs;
    }

    void onStart(@Observes StartupEvent ev) {
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "floci-flowlog-generator");
            t.setDaemon(true);
            return t;
        });
        // Periodically deliver a fresh batch for every active flow log so the
        // emulated environment shows continuous traffic. Interval kept short
        // (60s) so consumers see flows quickly; AWS real interval is 60/600s.
        scheduler.scheduleAtFixedRate(this::generateForAll, 60, 60, TimeUnit.SECONDS);
        LOG.info("FlowLog generator scheduled (every 60s)");
    }

    void onStop(@Observes ShutdownEvent ev) {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    // ─── CRUD ───────────────────────────────────────────────────────────────

    public FlowLog createFlowLog(String region, String resourceId, String resourceType,
                                 String trafficType, String logDestinationType,
                                 String logDestination, String deliverLogsPermissionArn,
                                 String logFormat, int maxAggregationInterval) {
        return createFlowLog(region, resourceId, resourceType, trafficType, logDestinationType,
                logDestination, null, deliverLogsPermissionArn, logFormat, maxAggregationInterval,
                null, null, null);
    }

    public FlowLog createFlowLog(String region, String resourceId, String resourceType,
                                 String trafficType, String logDestinationType,
                                 String logDestination, String logGroupName,
                                 String deliverLogsPermissionArn,
                                 String logFormat, int maxAggregationInterval) {
        return createFlowLog(region, resourceId, resourceType, trafficType, logDestinationType,
                logDestination, logGroupName, deliverLogsPermissionArn, logFormat, maxAggregationInterval,
                null, null, null);
    }

    /** The file format a flow log reports when none was sent. */
    public static String effectiveFileFormat(String fileFormat) {
        return fileFormat != null && !fileFormat.isBlank() ? fileFormat : "plain-text";
    }

    private static void validateTagFieldSpecifications(List<FlowLogTagFieldSpecification> specifications) {
        if (specifications.isEmpty()) {
            return;
        }
        if (specifications.size() > 3) {
            throw new AwsException("InvalidParameterValue",
                    "TagFieldSpecification accepts at most 3 entries, but " + specifications.size() + " were given.", 400);
        }
        for (FlowLogTagFieldSpecification specification : specifications) {
            if (specification.getResourceType() == null
                    || !TAG_FIELD_RESOURCE_TYPES.contains(specification.getResourceType())) {
                throw new AwsException("InvalidParameterValue", "Value (" + specification.getResourceType()
                        + ") for parameter TagFieldSpecification.ResourceType is invalid.", 400);
            }
            if (specification.getTagKeys().isEmpty() || specification.getTagKeys().size() > 2) {
                throw new AwsException("InvalidParameterValue",
                        "TagFieldSpecification.TagKey accepts 1 or 2 keys for each resource type.", 400);
            }
            for (String tagKey : specification.getTagKeys()) {
                if (tagKey == null || tagKey.isEmpty() || tagKey.length() > 128) {
                    throw new AwsException("InvalidParameterValue",
                            "Value (" + tagKey + ") for parameter TagFieldSpecification.TagKey is invalid.", 400);
                }
            }
        }
    }

    private static List<FlowLogTagFieldSpecification> copyOf(List<FlowLogTagFieldSpecification> specifications) {
        List<FlowLogTagFieldSpecification> copy = new ArrayList<>();
        for (FlowLogTagFieldSpecification specification : specifications) {
            copy.add(new FlowLogTagFieldSpecification(specification.getResourceType(), specification.getTagKeys()));
        }
        return copy;
    }

    public FlowLog createFlowLog(String region, String resourceId, String resourceType,
                                 String trafficType, String logDestinationType,
                                 String logDestination, String logGroupName,
                                 String deliverLogsPermissionArn,
                                 String logFormat, int maxAggregationInterval,
                                 String fileFormat, Boolean hiveCompatiblePartitions,
                                 Boolean perHourPartition) {
        return createFlowLog(region, resourceId, resourceType, trafficType, logDestinationType,
                logDestination, logGroupName, deliverLogsPermissionArn, logFormat, maxAggregationInterval,
                fileFormat, hiveCompatiblePartitions, perHourPartition, FlowLogExtras.NONE);
    }

    private static final Set<String> TAG_FIELD_RESOURCE_TYPES = Set.of("network-interface", "instance", "auto-scaling-group");

    /**
     * As above, with the members a flow log keeps only to report them back. The tag field specifications are
     * checked against the limits the TagFieldSpecification reference lists: one to three of them, each naming a
     * resource type the list allows and one or two keys of 1 to 128 characters. Made by the caller of the request
     * being served.
     */
    public FlowLog createFlowLog(String region, String resourceId, String resourceType,
                                 String trafficType, String logDestinationType,
                                 String logDestination, String logGroupName,
                                 String deliverLogsPermissionArn,
                                 String logFormat, int maxAggregationInterval,
                                 String fileFormat, Boolean hiveCompatiblePartitions,
                                 Boolean perHourPartition, FlowLogExtras extras) {
        return createFlowLog(region, resourceId, resourceType, trafficType, logDestinationType, logDestination,
                logGroupName, deliverLogsPermissionArn, logFormat, maxAggregationInterval, fileFormat,
                hiveCompatiblePartitions, perHourPartition, extras, bucketAccess::requireOfCaller);
    }

    /**
     * As above, made by {@code creator}, who may have the policy of its bucket let the files in.
     *
     * @throws FlowLogBucketAccess.LogDestinationException when the bucket does not take the flow log's files
     */
    public FlowLog createFlowLog(String region, String resourceId, String resourceType,
                                 String trafficType, String logDestinationType,
                                 String logDestination, String logGroupName,
                                 String deliverLogsPermissionArn,
                                 String logFormat, int maxAggregationInterval,
                                 String fileFormat, Boolean hiveCompatiblePartitions,
                                 Boolean perHourPartition, FlowLogExtras extras,
                                 FlowLogBucketAccess.Creator creator) {
        validateTagFieldSpecifications(extras.tagFieldSpecifications());
        FlowLog fl = configured(trafficType, logDestinationType, logDestination, logGroupName,
                deliverLogsPermissionArn, logFormat, maxAggregationInterval, fileFormat, hiveCompatiblePartitions,
                perHourPartition, extras);
        fl.setFlowLogId("fl-" + randomHex(17));
        fl.setResourceId(resourceId);
        fl.setResourceType(resourceType != null ? resourceType : "VPC");
        fl.setRegion(region);
        fl.setAccountId(ec2Service.callerAccountId());
        boolean deliversToS3 = "s3".equals(fl.getLogDestinationType()) && fl.getBucketName() != null;
        if (deliversToS3) {
            bucketAccess.requireDeliverable(fl, creator);
        }
        flowLogs.put(fl.getFlowLogId(), fl);
        LOG.infov("Created flow log {0} for {1} {2} -> {3}",
                fl.getFlowLogId(), fl.getResourceType(), resourceId, fl.getBucketName());

        // Deliver an initial batch right away so flows are visible without
        // waiting for the first scheduled tick.
        if (deliversToS3) {
            try {
                generateAndDeliver(fl);
            } catch (Exception e) {
                LOG.warnv("Initial flow-log delivery failed for {0}: {1}", fl.getFlowLogId(), e.getMessage());
            }
        }
        return fl;
    }

    /** A flow log of these settings, of no resource yet. */
    private static FlowLog configured(String trafficType, String logDestinationType, String logDestination,
                                      String logGroupName, String deliverLogsPermissionArn, String logFormat,
                                      int maxAggregationInterval, String fileFormat,
                                      Boolean hiveCompatiblePartitions, Boolean perHourPartition,
                                      FlowLogExtras extras) {
        FlowLog fl = new FlowLog();
        fl.setTrafficType(trafficType != null ? trafficType : "ALL");
        fl.setLogDestinationType(effectiveLogDestinationType(logDestinationType, logDestination, logGroupName));
        fl.setLogGroupName(effectiveLogGroupName(logDestination, logGroupName));
        fl.setLogDestination(logDestination);
        fl.setDeliverLogsPermissionArn(deliverLogsPermissionArn);
        fl.setBucketName(bucketFromArn(logDestination));
        fl.setLogFormat(logFormat);
        fl.setMaxAggregationInterval(maxAggregationInterval);
        fl.setDeliverCrossAccountRole(extras.deliverCrossAccountRole());
        fl.setTagFieldSpecifications(copyOf(extras.tagFieldSpecifications()));
        // AWS reports options only for an s3 destination, with plain-text/false/false when none were sent.
        boolean s3 = "s3".equals(fl.getLogDestinationType());
        if (s3 || fileFormat != null || hiveCompatiblePartitions != null || perHourPartition != null) {
            fl.setDestinationFileFormat(effectiveFileFormat(fileFormat));
            fl.setHiveCompatiblePartitions(Boolean.TRUE.equals(hiveCompatiblePartitions));
            fl.setPerHourPartition(Boolean.TRUE.equals(perHourPartition));
        }
        return fl;
    }

    /**
     * Refuses a request for flow logs of which one is there already: on the same resource, with the same settings and
     * the same destination. AWS refuses the request whole then.
     */
    public void requireNew(String region, List<String> resourceIds, String trafficType, String logDestinationType,
                           String logDestination, String logGroupName, String deliverLogsPermissionArn,
                           String logFormat, int maxAggregationInterval, String fileFormat,
                           Boolean hiveCompatiblePartitions, Boolean perHourPartition, FlowLogExtras extras) {
        List<Object> settings = settings(configured(trafficType, logDestinationType, logDestination, logGroupName,
                deliverLogsPermissionArn, logFormat, maxAggregationInterval, fileFormat, hiveCompatiblePartitions,
                perHourPartition, extras));
        boolean there = flowLogs.scan(k -> true).stream()
                .anyMatch(held -> region.equals(held.getRegion()) && resourceIds.contains(held.getResourceId())
                        && settings.equals(settings(held)));
        if (there) {
            throw new AwsException("FlowLogAlreadyExists", "Error. There is an existing Flow Log with the same "
                    + "configuration and log destination.", 400);
        }
    }

    private static List<Object> settings(FlowLog fl) {
        return Arrays.asList(fl.getTrafficType(), fl.getLogDestinationType(), fl.getLogDestination(),
                fl.getLogGroupName(), fl.getDeliverLogsPermissionArn(), fl.getLogFormat(),
                fl.getMaxAggregationInterval(), fl.getDestinationFileFormat(), fl.getHiveCompatiblePartitions(),
                fl.getPerHourPartition(), fl.getDeliverCrossAccountRole(), fl.getTagFieldSpecifications().stream()
                        .map(tags -> Arrays.asList(tags.getResourceType(), tags.getTagKeys())).toList());
    }

    public List<FlowLog> describeFlowLogs(String region, List<String> flowLogIds) {
        return describeFlowLogs(region, flowLogIds, List.of());
    }

    /**
     * The names of the Filter.N list in the API reference for DescribeFlowLogs. Any other name is refused, as AWS
     * refuses it, rather than left out of the match.
     */
    static final Set<String> DESCRIBE_FLOW_LOGS_FILTER_NAMES = Set.of(
            "deliver-log-status",
            "flow-log-id",
            "log-destination-type",
            "log-group-name",
            "resource-id",
            "tag-key",
            "traffic-type");

    List<FlowLog> describeFlowLogs(String region, List<String> flowLogIds,
                                   List<Map.Entry<String, List<String>>> filters) {
        Ec2Service.requireSupportedFilters(filters.stream().map(Map.Entry::getKey).toList(),
                DESCRIBE_FLOW_LOGS_FILTER_NAMES);
        List<FlowLog> result = new ArrayList<>();
        for (FlowLog fl : flowLogs.scan(k -> true)) {
            if (region != null && fl.getRegion() != null && !region.equals(fl.getRegion())) {
                continue;
            }
            if (flowLogIds != null && !flowLogIds.isEmpty() && !flowLogIds.contains(fl.getFlowLogId())) {
                continue;
            }
            if (filters.stream().allMatch(filter -> matchesFilter(fl, region, filter.getKey(), filter.getValue()))) {
                result.add(fl);
            }
        }
        return result;
    }

    private boolean matchesFilter(FlowLog fl, String region, String name, List<String> values) {
        if (name.startsWith("tag:") || "tag-key".equals(name)) {
            return Ec2Service.matchesTagFilter(ec2Service.resourceTags(region, fl.getFlowLogId()), name, values,
                    FlowLogService::admits);
        }
        return switch (name) {
            case "deliver-log-status" -> admits(values, fl.getDeliverLogsStatus());
            case "flow-log-id" -> admits(values, fl.getFlowLogId());
            case "log-destination-type" -> admits(values, fl.getLogDestinationType());
            case "log-group-name" -> admits(values, fl.getLogGroupName());
            case "resource-id" -> admits(values, fl.getResourceId());
            case "traffic-type" -> admits(values, fl.getTrafficType());
            default -> false;
        };
    }

    /** Whether {@code value} is one of {@code patterns}, wildcards honoured; a filter without values admits none. */
    private static boolean admits(List<String> patterns, String value) {
        return value != null && patterns.stream().anyMatch(pattern -> Ec2Service.wildcardMatches(pattern, value));
    }

    /**
     * Whether a flow log that goes to {@code logDestinationType} is carried by the log delivery of CloudWatch Logs,
     * which who creates it needs {@link #CREATE_LOG_DELIVERY} for and who deletes it {@link #DELETE_LOG_DELIVERY}: "The
     * IAM principal that creates the flow log must be using an IAM role that has the following permissions" (Amazon VPC
     * user guide, "Create a flow log that publishes to Amazon S3", and the same for Amazon Data Firehose). One that
     * goes to CloudWatch Logs is delivered by its role.
     */
    public static boolean isLogDelivery(String logDestinationType) {
        return !"cloud-watch-logs".equals(logDestinationType);
    }

    /** Refuses the caller of the request being served when they may not have a flow log's files delivered. */
    void requireMayDeliver(String logDestinationType, String logDestination, String logGroupName) {
        if (isLogDelivery(effectiveLogDestinationType(logDestinationType, logDestination, logGroupName))) {
            bucketAccess.requireLogDelivery(CREATE_LOG_DELIVERY);
        }
    }

    /** Refuses the caller of the request being served when they may not end the delivery of one of the flow logs. */
    void requireMayDelete(String region, List<String> flowLogIds) {
        if (flowLogIds.stream().map(id -> flowLogOf(region, id)).flatMap(Optional::stream)
                .anyMatch(log -> isLogDelivery(log.getLogDestinationType()))) {
            bucketAccess.requireLogDelivery(DELETE_LOG_DELIVERY);
        }
    }

    /**
     * DeleteFlowLogs as a caller asks for it: every id has to name a flow log of the Region, else none is deleted.
     * AWS's evaluation suite records both refusals, and the flow log named beside an absent one kept.
     */
    void deleteNamedFlowLogs(String region, List<String> flowLogIds) {
        if (!flowLogIds.stream().allMatch(id -> FLOW_LOG_ID.matcher(id).matches())) {
            throw new AwsException("InvalidParameterValue", "1 validation error detected: Value '" + flowLogIds
                    + "' at 'flowLogId' has an invalid format", 400);
        }
        List<String> absent = flowLogIds.stream().filter(id -> flowLogOf(region, id).isEmpty()).distinct().toList();
        if (!absent.isEmpty()) {
            throw new AwsException("InvalidFlowLogId.NotFound", "These flow log ids in the input list are not found: "
                    + "[TotalCount: " + absent.size() + "] " + String.join(" ", absent), 400);
        }
        deleteFlowLogs(region, flowLogIds);
    }

    /** Deletes those of the flow logs that are there, and names them. */
    public List<String> deleteFlowLogs(String region, List<String> flowLogIds) {
        List<String> deleted = new ArrayList<>();
        if (flowLogIds == null) {
            return deleted;
        }
        for (String id : flowLogIds) {
            if (flowLogOf(region, id).isEmpty()) {
                continue;
            }
            flowLogs.delete(id);
            deleted.add(id);
        }
        return deleted;
    }

    Optional<FlowLog> flowLogOf(String region, String id) {
        return flowLogs.get(id)
                .filter(log -> region == null || log.getRegion() == null || region.equals(log.getRegion()));
    }

    // ─── Generation ───────────────────────────────────────────────────────────

    /** Delivers a file of every flow log, each in the account and Region it is of: the scheduler's thread has none. */
    void generateForAll() {
        for (FlowLog fl : flowLogs instanceof AccountAwareStorageBackend<FlowLog> accounts
                ? namedForTheirAccounts(accounts) : flowLogs.scan(k -> true)) {
            if (!"s3".equals(fl.getLogDestinationType()) || fl.getBucketName() == null) {
                continue;
            }
            try {
                RequestScopes.runAs(fl.getAccountId(), fl.getRegion(), () -> generateAndDeliver(fl));
            } catch (Exception e) {
                LOG.warnv("Scheduled flow-log delivery failed for {0}: {1}", fl.getFlowLogId(), e.getMessage());
            }
        }
    }

    /** Earlier versions named the default account on every flow log, though each is in its own account's store. */
    private static List<FlowLog> namedForTheirAccounts(AccountAwareStorageBackend<FlowLog> accounts) {
        List<FlowLog> logs = new ArrayList<>();
        for (AccountAwareStorageBackend.AccountEntry<FlowLog> entry : accounts.scanAllAccountEntries(k -> true)) {
            entry.value().setAccountId(entry.accountId());
            logs.add(entry.value());
        }
        return logs;
    }

    /**
     * Synthesize one flow-log file for the given flow log and write it to S3
     * at the AWS-native key prefix. Records are derived from the live EC2
     * inventory of the flow log's resource (its instances/ENIs).
     */
    void generateAndDeliver(FlowLog fl) {
        List<Eni> enis = resolveEnis(fl);
        if (enis.isEmpty()) {
            LOG.debugv("No ENIs found for flow log {0} resource {1}; skipping",
                    fl.getFlowLogId(), fl.getResourceId());
            return;
        }

        Instant now = Instant.now();
        long endEpoch = now.getEpochSecond();
        long startEpoch = endEpoch - fl.getMaxAggregationInterval();

        List<String> fields = fieldsOf(fl);
        StringBuilder sb = new StringBuilder();
        sb.append(String.join(" ", fields)).append('\n');

        // Collect the private IPs of all sibling ENIs in this flow log's resource
        // so instances in the same VPC actually talk to EACH OTHER (not just to
        // random external peers). This yields realistic intra-VPC conversations
        // between the resources that exist in the account.
        List<String> siblingIps = new ArrayList<>();
        for (Eni e : enis) {
            if (e.privateIp != null && !e.privateIp.isBlank()) {
                siblingIps.add(e.privateIp);
            }
        }

        // Interface VPC endpoints (e.g. S3 PrivateLink) have an ENI with a private
        // IP in this VPC. Treat those as peers so instances send flows to the
        // endpoint — which is how traffic to an AWS service over PrivateLink shows
        // up in flow logs. The endpoint's service is recorded in pkt-dst-aws-service.
        List<String> endpointIps = new ArrayList<>();
        Map<String, String> endpointService = new HashMap<>(); // ip -> service short name (e.g. S3)
        String resourceVpc = vpcOfFlowLogResource(fl);
        for (NetworkInterface ni : ec2Service.endpointNetworkInterfaces(fl.getRegion())) {
            if (ni.getPrivateIpAddress() == null || ni.getPrivateIpAddress().isBlank()) {
                continue;
            }
            // Only endpoints in the same VPC this flow log covers.
            if (resourceVpc != null && ni.getVpcId() != null && !resourceVpc.equals(ni.getVpcId())) {
                continue;
            }
            endpointIps.add(ni.getPrivateIpAddress());
            endpointService.put(ni.getPrivateIpAddress(), awsServiceFromEndpoint(ni, fl.getRegion()));
        }

        int recordCount = 0;
        for (Eni eni : enis) {
            // Peers this ENI should talk to: every OTHER sibling VM in the VPC
            // (guaranteed intra-VPC edges), every interface endpoint (VM -> S3),
            // plus a couple of random external peers.
            List<String> peers = new ArrayList<>();
            for (String ip : siblingIps) {
                if (!ip.equals(eni.privateIp)) {
                    peers.add(ip); // intra-VPC: app-01 <-> web-01
                }
            }
            peers.addAll(endpointIps); // VM -> S3 endpoint
            int externals = 2 + ThreadLocalRandom.current().nextInt(2); // 2-3 external conversations
            for (int i = 0; i < externals; i++) {
                peers.add(randomPeer(eni.privateIp));
            }

            for (String peer : peers) {
                int dstPort = pickServicePort();
                int srcPortEph = 32768 + ThreadLocalRandom.current().nextInt(28000);
                String svc = endpointService.get(peer); // non-null only for endpoint peers
                // egress: eni -> peer
                sb.append(record(fl, fields, eni, eni.privateIp, peer, srcPortEph, dstPort,
                        "egress", startEpoch, endEpoch, svc)).append('\n');
                // ingress: peer -> eni (response)
                sb.append(record(fl, fields, eni, peer, eni.privateIp, dstPort, srcPortEph,
                        "ingress", startEpoch, endEpoch, svc)).append('\n');
                recordCount += 2;
            }
        }

        byte[] gz = Gzip.compress(sb.toString().getBytes(StandardCharsets.UTF_8));
        String key = s3Key(fl, now);
        try {
            bucketAccess.write(fl, key, gz);
            LOG.infov("Delivered {0} flow records to s3://{1}/{2}", recordCount, fl.getBucketName(), key);
        } catch (RuntimeException e) {
            // Bucket may not exist yet (e.g. flow log created before the bucket), or its policy no longer let
            // the files in. Skip this delivery; the next scheduled tick will retry.
            LOG.debugv("Flow-log delivery skipped for {0} (bucket {1}): {2}",
                    fl.getFlowLogId(), fl.getBucketName(), e.getMessage());
        }
    }

    /**
     * Build one space-delimited default-format flow record line.
     *
     * @param svc AWS service short-name (e.g. "S3") when the peer is an interface
     *            VPC endpoint, else null. Sets pkt-dst-aws-service (egress) or
     *            pkt-src-aws-service (ingress) so the record looks like real
     *            AWS-service traffic.
     */
    /**
     * The fields this flow log delivers, taken from its LogFormat.
     *
     * <p>A token naming a field this emulator has no value for is kept rather than dropped, so the
     * record still has one column per token the caller asked for, carrying "-" as AWS does for a
     * field that does not apply.
     */
    static List<String> fieldsOf(FlowLog fl) {
        String format = fl.getLogFormat();
        if (format == null || format.isBlank()) {
            return DEFAULT_FIELDS;
        }
        List<String> fields = tokensOf(format);
        return fields.isEmpty() ? DEFAULT_FIELDS : fields;
    }

    /** The field names a LogFormat string names, in the order it names them. */
    private static List<String> tokensOf(String format) {
        List<String> fields = new ArrayList<>();
        Matcher matcher = FIELD_TOKEN.matcher(format);
        while (matcher.find()) {
            fields.add(matcher.group(1));
        }
        return List.copyOf(fields);
    }

    /**
     * The version AWS numbers a format by, which is the highest any of its fields belongs to.
     *
     * <p>{@link #FIELD_VERSIONS} is complete through version 5, so a field missing from it belongs
     * to a later version, and one this emulator has no value for either. Such a field counts as
     * the highest version the table does define rather than the lowest, which would report 2 for a
     * record that plainly is not a version 2 one.
     */
    private static String formatVersion(List<String> fields) {
        int highestKnown = FIELD_VERSIONS.values().stream().mapToInt(Integer::intValue).max().orElse(2);
        int version = 2;
        for (String field : fields) {
            version = Math.max(version, FIELD_VERSIONS.getOrDefault(field, highestKnown));
        }
        return String.valueOf(version);
    }

    private String record(FlowLog fl, List<String> fields, Eni eni, String src, String dst,
                          int srcPort, int dstPort, String direction, long start, long end,
                          String svc) {
        int bytes = 200 + ThreadLocalRandom.current().nextInt(40000);
        int packets = 1 + ThreadLocalRandom.current().nextInt(60);
        int protocol = 6; // TCP
        String action = "ACCEPT";
        String azId = azId(fl.getRegion(), eni.az);
        int tcpFlags = "egress".equals(direction) ? 2 : 18; // SYN / SYN-ACK-ish
        boolean egress = "egress".equals(direction);
        // For endpoint traffic, the AWS service tags the side that is the endpoint:
        // egress (eni->endpoint) => dst is the service; ingress (endpoint->eni) => src.
        String pktDstSvc = (svc != null && egress) ? svc : "-";
        String pktSrcSvc = (svc != null && !egress) ? svc : "-";
        Map<String, String> values = Map.ofEntries(
                Map.entry("version", formatVersion(fields)),
                Map.entry("account-id", nz(fl.getAccountId())),
                Map.entry("interface-id", nz(eni.eniId)),
                Map.entry("srcaddr", nz(src)),
                Map.entry("dstaddr", nz(dst)),
                Map.entry("srcport", String.valueOf(srcPort)),
                Map.entry("dstport", String.valueOf(dstPort)),
                Map.entry("protocol", String.valueOf(protocol)),
                Map.entry("packets", String.valueOf(packets)),
                Map.entry("bytes", String.valueOf(bytes)),
                Map.entry("start", String.valueOf(start)),
                Map.entry("end", String.valueOf(end)),
                Map.entry("action", action),
                Map.entry("log-status", "OK"),
                Map.entry("vpc-id", nz(eni.vpcId)),
                Map.entry("subnet-id", nz(eni.subnetId)),
                Map.entry("instance-id", nz(eni.instanceId)),
                Map.entry("tcp-flags", String.valueOf(tcpFlags)),
                Map.entry("type", "IPv4"),
                Map.entry("pkt-srcaddr", nz(src)),
                Map.entry("pkt-dstaddr", nz(dst)),
                Map.entry("region", nz(fl.getRegion())),
                Map.entry("az-id", nz(azId)),
                Map.entry("sublocation-type", "-"),
                Map.entry("sublocation-id", "-"),
                Map.entry("pkt-src-aws-service", pktSrcSvc),
                Map.entry("pkt-dst-aws-service", pktDstSvc),
                Map.entry("flow-direction", direction),
                Map.entry("traffic-path", egress ? "1" : "-"));

        StringBuilder row = new StringBuilder();
        for (String field : fields) {
            if (row.length() > 0) {
                row.append(' ');
            }
            row.append(values.getOrDefault(field, "-"));
        }
        return row.toString();
    }

    // ─── Inventory correlation ─────────────────────────────────────────────────

    /** The VPC id a flow log covers (its resource is a VPC, or a subnet/eni in one). */
    private String vpcOfFlowLogResource(FlowLog fl) {
        String rid = fl.getResourceId();
        if (rid == null) {
            return null;
        }
        if (rid.startsWith("vpc-")) {
            return rid;
        }
        // subnet/eni: find the owning VPC from a matching instance ENI.
        List<Reservation> reservations = ec2Service.describeInstances(fl.getRegion(), List.of(), Map.of());
        for (Reservation res : reservations) {
            for (Instance inst : res.getInstances()) {
                if (rid.equals(inst.getSubnetId())) {
                    return inst.getVpcId();
                }
                List<InstanceNetworkInterface> nis = inst.getNetworkInterfaces();
                if (nis != null) {
                    for (InstanceNetworkInterface ni : nis) {
                        if (rid.equals(ni.getNetworkInterfaceId()) || rid.equals(ni.getSubnetId())) {
                            return ni.getVpcId() != null ? ni.getVpcId() : inst.getVpcId();
                        }
                    }
                }
            }
        }
        return null;
    }

    /** Map an endpoint ENI to its service short tag (com.amazonaws.us-east-1.s3 -> S3). */
    private String awsServiceFromEndpoint(NetworkInterface eni, String region) {
        String desc = eni.getDescription(); // "VPC Endpoint Interface vpce-..."
        int marker = desc != null ? desc.indexOf("vpce-") : -1;
        if (marker >= 0) {
            String endpointId = desc.substring(marker).trim();
            try {
                for (VpcEndpoint endpoint : ec2Service.describeVpcEndpoints(region, List.of(endpointId), Map.of())) {
                    String serviceName = endpoint.getServiceName();
                    if (serviceName != null && serviceName.contains(".")) {
                        return serviceName.substring(serviceName.lastIndexOf('.') + 1).toUpperCase();
                    }
                }
            } catch (AwsException e) {
                LOG.debugv("Endpoint {0} not resolvable for service tagging: {1}", endpointId, e.getMessage());
            }
        }
        return "S3";
    }

    /** Resolve the ENIs to attribute flows to, based on the flow log's resource. */
    private List<Eni> resolveEnis(FlowLog fl) {
        List<Eni> enis = new ArrayList<>();
        String region = fl.getRegion();
        String resourceId = fl.getResourceId();
        String resourceType = fl.getResourceType();

        List<Reservation> reservations = ec2Service.describeInstances(region, List.of(), Map.of());
        for (Reservation res : reservations) {
            for (Instance inst : res.getInstances()) {
                boolean match = switch (resourceType) {
                    case "VPC" -> resourceId == null || resourceId.equals(inst.getVpcId());
                    case "Subnet" -> resourceId == null || resourceId.equals(inst.getSubnetId());
                    case "NetworkInterface" -> hasEni(inst, resourceId);
                    default -> true;
                };
                if (!match) {
                    continue;
                }
                String az = inst.getPlacement() != null ? inst.getPlacement().getAvailabilityZone()
                        : AvailabilityZones.first(region);
                List<InstanceNetworkInterface> nis = inst.getNetworkInterfaces();
                if (nis != null && !nis.isEmpty()) {
                    for (InstanceNetworkInterface ni : nis) {
                        if ("NetworkInterface".equals(resourceType) && resourceId != null
                                && !resourceId.equals(ni.getNetworkInterfaceId())) {
                            continue;
                        }
                        Eni e = new Eni();
                        e.eniId = ni.getNetworkInterfaceId();
                        e.privateIp = ni.getPrivateIpAddress() != null ? ni.getPrivateIpAddress() : inst.getPrivateIpAddress();
                        e.instanceId = inst.getInstanceId();
                        e.subnetId = ni.getSubnetId() != null ? ni.getSubnetId() : inst.getSubnetId();
                        e.vpcId = ni.getVpcId() != null ? ni.getVpcId() : inst.getVpcId();
                        e.az = az;
                        enis.add(e);
                    }
                } else {
                    // Fall back to a synthetic ENI from instance fields.
                    Eni e = new Eni();
                    e.eniId = "eni-" + randomHex(17);
                    e.privateIp = inst.getPrivateIpAddress();
                    e.instanceId = inst.getInstanceId();
                    e.subnetId = inst.getSubnetId();
                    e.vpcId = inst.getVpcId();
                    e.az = az;
                    enis.add(e);
                }
            }
        }
        return enis;
    }

    private boolean hasEni(Instance inst, String eniId) {
        if (eniId == null || inst.getNetworkInterfaces() == null) {
            return false;
        }
        return inst.getNetworkInterfaces().stream()
                .anyMatch(ni -> eniId.equals(ni.getNetworkInterfaceId()));
    }

    // ─── Helpers ────────────────────────────────────────────────────────────

    private static String s3Key(FlowLog fl, Instant when) {
        boolean hive = Boolean.TRUE.equals(fl.getHiveCompatiblePartitions());
        String folder = (hive ? HIVE_DAY_FMT : DAY_FMT).format(when);
        if (Boolean.TRUE.equals(fl.getPerHourPartition())) {
            folder += (hive ? HIVE_HOUR_FMT : HOUR_FMT).format(when);
        }
        return s3Folder(fl) + folder + fl.getAccountId() + "_vpcflowlogs_" + fl.getRegion() + "_" + fl.getFlowLogId()
                + "_" + FILE_TS_FMT.format(when) + "_" + randomHex(8) + ".log.gz";
    }

    /** The folder of a flow log's files, ahead of their date, with its closing slash. */
    static String s3Folder(FlowLog fl) {
        return s3AccountFolder(fl) + (Boolean.TRUE.equals(fl.getHiveCompatiblePartitions())
                ? "aws-service=vpcflowlogs/aws-region=" : "vpcflowlogs/") + fl.getRegion() + "/";
    }

    /** The folder of the log files of a flow log's account, with its closing slash. */
    static String s3AccountFolder(FlowLog fl) {
        return keyPrefixFromArn(fl.getLogDestination()) + "AWSLogs/"
                + (Boolean.TRUE.equals(fl.getHiveCompatiblePartitions()) ? "aws-account-id=" : "")
                + fl.getAccountId() + "/";
    }

    /**
     * The LogDestinationType a flow log gets: the requested one, else cloud-watch-logs when a log
     * group is named directly or by a CloudWatch Logs ARN, else s3. CloudFormation compares an
     * update against this, so create and compare cannot drift apart.
     */
    public static String effectiveLogDestinationType(String logDestinationType, String logDestination,
                                                     String logGroupName) {
        if (logDestinationType != null && !logDestinationType.isBlank()) {
            return logDestinationType;
        }
        return effectiveLogGroupName(logDestination, logGroupName) != null ? "cloud-watch-logs" : "s3";
    }

    /** The effective group for both creation and CloudFormation's unchanged-configuration check. */
    public static String effectiveLogGroupName(String logDestination, String logGroupName) {
        return logGroupName != null ? logGroupName : logGroupFromArn(logDestination);
    }

    /**
     * The group named by a CloudWatch Logs ARN ({@code arn:aws:logs:r:a:log-group:name[:*]}), or
     * null for anything else. Only a {@code logs} ARN counts: an S3 prefix may itself contain
     * {@code :log-group:}.
     */
    static String logGroupFromArn(String arn) {
        String resource = AwsArnUtils.resourceIfArnFor(arn, "logs").orElse("");
        if (!resource.startsWith(CloudWatchLogsResourceType.LOG_GROUP.prefix())) {
            return null;
        }
        String name = resource.substring(CloudWatchLogsResourceType.LOG_GROUP.prefix().length());
        name = name.endsWith(":*") ? name.substring(0, name.length() - 2) : name;
        return name.isBlank() ? null : name;
    }

    static String bucketFromArn(String arn) {
        if (arn == null) {
            return null;
        }
        // arn:aws:s3:::bucket-name[/optional/prefix] OR a bare bucket name. The prefix may itself
        // contain ':', so the resource is everything after the ARN's fifth ':', not its last.
        String name = AwsArnUtils.resourceIfArnFor(arn, "s3").orElse(arn);
        int slash = name.indexOf('/');
        return slash >= 0 ? name.substring(0, slash) : name;
    }

    /**
     * The folder a destination names after its bucket, ending in {@code /}, or the empty string
     * when it names the bucket alone. The files go under it, ahead of {@code AWSLogs/}.
     */
    static String keyPrefixFromArn(String arn) {
        if (arn == null) {
            return "";
        }
        String name = AwsArnUtils.resourceIfArnFor(arn, "s3").orElse(arn);
        int slash = name.indexOf('/');
        String folder = slash >= 0 ? name.substring(slash + 1) : "";
        while (folder.endsWith("/")) {
            folder = folder.substring(0, folder.length() - 1);
        }
        return folder.isEmpty() ? "" : folder + "/";
    }

    /** Random peer IP: ~half inside the same /16 (intra-VPC), half "external". */
    private static String randomPeer(String selfIp) {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        if (selfIp != null && selfIp.contains(".") && r.nextBoolean()) {
            String[] o = selfIp.split("\\.");
            if (o.length == 4) {
                return o[0] + "." + o[1] + "." + r.nextInt(256) + "." + (1 + r.nextInt(254));
            }
        }
        return "10." + r.nextInt(256) + "." + r.nextInt(256) + "." + (1 + r.nextInt(254));
    }

    private static int pickServicePort() {
        int[] ports = {443, 80, 53, 5432, 3306, 6379, 8080, 22};
        return ports[ThreadLocalRandom.current().nextInt(ports.length)];
    }

    /**
     * The zone id of the ENI's zone, derived exactly as subnets and DescribeAvailabilityZones
     * derive it ({@link AvailabilityZoneIds}), so a record's {@code az-id} matches the
     * {@code AvailabilityZoneId} of the subnet it came from, in every region and partition.
     */
    private static String azId(String region, String az) {
        return region == null ? null : AvailabilityZoneIds.forZoneName(region, az);
    }

    private static String nz(String s) {
        return (s == null || s.isEmpty()) ? "-" : s;
    }

    /** Lightweight holder for the ENI fields a flow record needs. */
    private static final class Eni {
        String eniId;
        String privateIp;
        String instanceId;
        String subnetId;
        String vpcId;
        String az;
    }
}
