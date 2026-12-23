package io.floci.aws.services.appconfig;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.appconfig.model.Monitor;
import io.floci.aws.services.cloudwatch.CloudWatchResourceType;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.AlarmFilter;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.DescribedAlarms;
import io.floci.aws.services.cloudwatch.metrics.model.Alarm;
import io.floci.aws.services.cloudwatch.metrics.model.CompositeAlarm;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.List;

/** Reads an environment's alarms using its configured monitoring role. */
@ApplicationScoped
public class AppConfigAlarmMonitor {
    private static final Logger LOG = Logger.getLogger(AppConfigAlarmMonitor.class);
    private final CloudWatchMetricsService cloudWatch;
    private final ServiceRoleCallAuthorizer authorizer;
    private final RegionResolver regions;
    private final boolean acceptExternal;

    @Inject
    public AppConfigAlarmMonitor(CloudWatchMetricsService cloudWatch, ServiceRoleCallAuthorizer authorizer,
                                 RegionResolver regions, EmulatorConfig config) {
        this(cloudWatch, authorizer, regions, config.services().appconfig().acceptExternalMonitors());
    }

    AppConfigAlarmMonitor(CloudWatchMetricsService cloudWatch, ServiceRoleCallAuthorizer authorizer,
                          RegionResolver regions, boolean acceptExternal) {
        this.cloudWatch = cloudWatch;
        this.authorizer = authorizer;
        this.regions = regions;
        this.acceptExternal = acceptExternal;
    }

    /** Validates every monitor before admitting a deployment. */
    void validateMonitors(List<Monitor> monitors) {
        for (Monitor monitor : readable(monitors)) {
            read(monitor);
        }
    }

    /** Retains a confirmed rollback cause even when another monitor cannot be read. */
    String rollbackCause(List<Monitor> monitors) {
        String cause = null;
        RuntimeException unreadable = null;
        for (Monitor monitor : readable(monitors)) {
            try {
                Alarm alarm = read(monitor);
                if (cause == null && alarm.isActionsEnabled()
                        && ("ALARM".equals(alarm.getStateValue()) || "INSUFFICIENT_DATA".equals(alarm.getStateValue()))) {
                    cause = alarm.getAlarmArn() + " is " + alarm.getStateValue();
                }
            } catch (RuntimeException failure) {
                if (unreadable == null) {
                    unreadable = failure;
                }
            }
        }
        if (unreadable != null) {
            if (cause == null) {
                throw unreadable;
            }
            LOG.warnv(unreadable, "Rolling back for {0} despite an unreadable monitor", cause);
        }
        return cause;
    }

    /** The monitors a deployment depends on: all, but for those of other alarm systems where they are accepted. */
    private List<Monitor> readable(List<Monitor> monitors) {
        return monitors == null ? List.of() : monitors.stream()
                .filter(monitor -> !acceptExternal || AwsArnUtils.isArnFor(monitor.alarmArn(), "cloudwatch")).toList();
    }

    private Alarm read(Monitor monitor) {
        String arn = monitor.alarmArn();
        if (!AwsArnUtils.isArnFor(arn, "cloudwatch")) {
            throw unavailable(arn, "a CloudWatch alarm ARN is required");
        }
        AwsArnUtils.Arn id = AwsArnUtils.parse(arn);
        if (!id.accountId().equals(regions.getAccountId()) || !id.region().equals(regions.getRegion())
                || !id.partition().equals(regions.getPartition())
                || !id.resource().startsWith(CloudWatchResourceType.ALARM.prefix()) || id.resource().length() <= CloudWatchResourceType.ALARM.prefix().length()) {
            throw unavailable(arn, "the alarm must belong to the deployment account, region and partition");
        }
        DescribedAlarms described = cloudWatch.describeAlarms(new AlarmFilter(
                List.of(id.resource().substring(CloudWatchResourceType.ALARM.prefix().length())), null,
                List.of("MetricAlarm", "CompositeAlarm"), null, null, null, null), id.region());
        List<Alarm> alarms = new ArrayList<>(described.metricAlarms());
        alarms.addAll(described.compositeAlarms());
        Alarm alarm = alarms.stream().filter(value -> arn.equals(value.getAlarmArn())).findFirst().orElse(null);
        Decision decision = alarm instanceof CompositeAlarm
                ? authorizer.authorizeUnscopedWithoutSourceContext(
                        "appconfig", monitor.alarmRoleArn(), "cloudwatch:DescribeAlarms",
                        id.accountId(), id.region())
                : authorizer.authorizeWithoutSourceContext(
                        "appconfig", monitor.alarmRoleArn(), "cloudwatch:DescribeAlarms", arn,
                        id.accountId(), id.partition());
        if (decision != Decision.ALLOW) {
            throw unavailable(arn, "the monitoring role cannot describe this alarm");
        }
        if (alarm == null) {
            throw unavailable(arn, "the alarm does not exist");
        }
        return alarm;
    }

    private static AwsException unavailable(String arn, String reason) {
        return new AwsException("BadRequestException", "Cannot monitor " + arn + ": " + reason, 400);
    }
}
