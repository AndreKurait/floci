package io.floci.aws.services.cloudtrail;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.docker.ContainerLogSink;
import io.floci.aws.services.cloudtrail.model.Trail;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsResourceType;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Sends a trail's events to its CloudWatch Logs log group as CloudTrail does: as the trail's role, which has to trust
 * {@code cloudtrail.amazonaws.com} and may "create a CloudWatch Logs log stream in the log group you specify and ...
 * deliver CloudTrail events to that log stream" (CloudTrail user guide, "Sending events to CloudWatch Logs"). With IAM
 * enforcement off neither the role nor the log group is asked for when the trail is made.
 */
@ApplicationScoped
public class TrailLogGroupAccess {

    private static final Logger LOG = Logger.getLogger(TrailLogGroupAccess.class);

    private static final String PRINCIPAL = ServicePrincipals.of("cloudtrail");
    private static final String INVALID_GROUP = "InvalidCloudWatchLogsLogGroupArnException";
    private static final String EVERY_STREAM = ":*";
    /** "CloudTrail does not send events over 256 KB to CloudWatch Logs or EventBridge" (user guide, "Quotas"). */
    static final int MAX_EVENT_BYTES = 256 * 1024;

    private final ServiceRoleAuthorizer roles;
    private final CloudWatchLogsService logs;
    private final ContainerLogSink sink;

    @Inject
    public TrailLogGroupAccess(ServiceRoleAuthorizer roles, CloudWatchLogsService logs, ContainerLogSink sink) {
        this.roles = roles;
        this.logs = logs;
        this.sink = sink;
    }

    /**
     * Refuses {@code trail}, which names a log group and a role, when CloudTrail may not assume the role, and then when
     * the log group is not one of the trail's account. What the role may do there is asked with each delivery.
     */
    void requireDeliverable(Trail trail) {
        String account = accountId(trail);
        // The guide names no condition key of this request, so a trust policy that asks for one does not match.
        roles.refusal(trail.cloudWatchLogsRoleArn(), account, PRINCIPAL, null, null, List.of()).ifPresent(refusal -> {
            LOG.debugv("CloudTrail may not use the role of trail {0}: {1}", trail.name(), refusal);
            throw new AwsException("InvalidCloudWatchLogsRoleArnException",
                    "Access denied. Verify in IAM that the role has adequate trust relationships.", 400);
        });
        AwsArnUtils.Arn group = findLogGroup(trail).orElseThrow(() -> new AwsException(INVALID_GROUP,
                "CloudTrail cannot validate the specified log group ARN.", 400));
        if (roles.enforces() && !(ofTrailsAccount(group, trail)
                && logs.logGroupExistsForAccount(account, name(group), group.region()))) {
            throw new AwsException(INVALID_GROUP, "You must specify an existing log group.", 400);
        }
    }

    /**
     * Puts {@code events} in the trail's log stream, which is created with the first of them: "it names the log stream
     * according to the following format: account_ID_CloudTrail_trail_region" (user guide, "CloudWatch log group and log
     * stream naming for CloudTrail"), so the events of every Region of a multi-Region trail are in one. Each is the
     * event as JSON, at the time it happened.
     */
    void write(Trail trail, List<ObjectNode> events) {
        String account = accountId(trail);
        AwsArnUtils.Arn group = findLogGroup(trail).filter(arn -> ofTrailsAccount(arn, trail))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "The specified log group does not exist.", 400));
        List<ContainerLogSink.Event> logEvents = new ArrayList<>(events.size());
        for (ObjectNode event : events) {
            String message = event.toString();
            if (message.getBytes(StandardCharsets.UTF_8).length > MAX_EVENT_BYTES) {
                LOG.debugv("CloudTrail event {0} is too large for CloudWatch Logs", event.path("eventID").asString());
                continue;
            }
            logEvents.add(new ContainerLogSink.Event(
                    Instant.parse(event.path("eventTime").asString()).toEpochMilli(), message));
        }
        if (logEvents.isEmpty()) {
            return;
        }
        String stream = account + "_CloudTrail_" + trail.homeRegion();
        ContainerLogSink asRole = sink.writingAs(new ContainerLogSink.Writer(account, trail.cloudWatchLogsRoleArn(),
                PRINCIPAL, null));
        asRole.ensureStream(account, name(group), stream, group.region());
        asRole.putEvents(account, name(group), stream, logEvents, group.region());
    }

    private static Optional<AwsArnUtils.Arn> findLogGroup(Trail trail) {
        String arn = trail.cloudWatchLogsLogGroupArn();
        return AwsArnUtils.isArnFor(arn, "logs", "log-group") ? Optional.of(AwsArnUtils.parse(arn)) : Optional.empty();
    }

    /** "You must use a log group that exists in your account" (API reference, CreateTrail). */
    private static boolean ofTrailsAccount(AwsArnUtils.Arn group, Trail trail) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(trail.trailArn());
        return arn.partition().equals(group.partition()) && arn.accountId().equals(group.accountId());
    }

    /** The name in the ARN of a log group, which CloudWatch Logs gives with and without the {@code :*} at its end. */
    private static String name(AwsArnUtils.Arn group) {
        String name = group.resource().substring(CloudWatchLogsResourceType.LOG_GROUP.prefix().length());
        return name.endsWith(EVERY_STREAM) ? name.substring(0, name.length() - EVERY_STREAM.length()) : name;
    }

    private static String accountId(Trail trail) {
        return AwsArnUtils.parse(trail.trailArn()).accountId();
    }
}
