package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.cloudwatch.CloudWatchResourceType;
import io.floci.aws.services.cloudwatch.dashboards.CloudWatchDashboardsService;
import io.floci.aws.services.cloudwatch.insights.CloudWatchInsightRulesService;
import io.floci.aws.services.cloudwatch.metricstreams.CloudWatchMetricStreamsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks CloudWatch of the resources a request names: whether it holds an alarm, a dashboard, a metric stream or
 * a Contributor Insights rule, and the tags it keeps on one, which the request-resources table's resource-tag keys for
 * those types take as their values ({@code aws:ResourceTag/<key>}).
 */
@ApplicationScoped
public class CloudWatchStoredResourceArns implements StoredResourceArns {

    private final CloudWatchMetricsService metrics;
    private final CloudWatchDashboardsService dashboards;
    private final CloudWatchMetricStreamsService streams;
    private final CloudWatchInsightRulesService insightRules;

    @Inject
    public CloudWatchStoredResourceArns(CloudWatchMetricsService metrics, CloudWatchDashboardsService dashboards,
                                        CloudWatchMetricStreamsService streams,
                                        CloudWatchInsightRulesService insightRules) {
        this.metrics = metrics;
        this.dashboards = dashboards;
        this.streams = streams;
        this.insightRules = insightRules;
    }

    @Override
    public String namespace() {
        return "cloudwatch";
    }

    /** A request names each of them by the name its ARN ends in: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * {@inheritDoc}
     *
     * <p>The tags of the alarm, dashboard, metric stream or rule the ARN names, as CloudWatch's tag operations read
     * them, each kind from the service that keeps it, in the account the ARN names, whichever account the request is made
     * in, so a Deny on the resource's tags holds for a request of another account too, and as a copy taken under the
     * monitor its tag changes hold; none for an ARN naming no resource that account holds.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "cloudwatch")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String account = parsed.accountId();
        if (account.isBlank()) {
            return Map.of();
        }
        // Each kind by the resource part its ARN starts with, as the table's formats name it: a name may hold another
        // kind's word (an alarm named x:dashboard/y), which a match anywhere in the ARN would send to the wrong store.
        String resource = parsed.resource();
        Map<String, String> tags;
        if (resource.startsWith(CloudWatchResourceType.ALARM.prefix()) && !parsed.region().isBlank()) {
            tags = metrics.tagsInAccount(account, arn, parsed.region());
        } else if (resource.startsWith(CloudWatchResourceType.DASHBOARD.prefix())) {
            tags = dashboards.tagsInAccount(account, arn);
        } else if (resource.startsWith(CloudWatchResourceType.METRIC_STREAM.prefix()) && !parsed.region().isBlank()) {
            tags = streams.tagsInAccount(account, arn, parsed.region());
        } else if (resource.startsWith(CloudWatchResourceType.INSIGHT_RULE.prefix()) && !parsed.region().isBlank()) {
            tags = insightRules.tagsInAccount(account, arn, parsed.region());
        } else {
            return Map.of();
        }
        return StoredResourceArns.withEmptyValues(tags);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Of an alarm, a dashboard, a metric stream or a rule, from the service that keeps it, in the account and Region
     * the ARN names; of another kind, or an ARN giving no account, or no Region for a kind kept by Region, it can't tell.
     */
    @Override
    public Optional<Boolean> holds(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "cloudwatch")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String account = parsed.accountId();
        String region = parsed.region();
        String resource = parsed.resource();
        if (account.isBlank()) {
            return Optional.empty();
        }
        if (resource.startsWith(CloudWatchResourceType.DASHBOARD.prefix())) {
            return dashboards.holdsInAccount(account, arn,
                    resource.substring(CloudWatchResourceType.DASHBOARD.prefix().length()));
        }
        if (region.isBlank()) {
            return Optional.empty();
        }
        if (resource.startsWith(CloudWatchResourceType.ALARM.prefix())) {
            return metrics.holdsInAccount(account, arn,
                    resource.substring(CloudWatchResourceType.ALARM.prefix().length()), region);
        }
        if (resource.startsWith(CloudWatchResourceType.METRIC_STREAM.prefix())) {
            return streams.holdsInAccount(account, arn,
                    resource.substring(CloudWatchResourceType.METRIC_STREAM.prefix().length()), region);
        }
        if (resource.startsWith(CloudWatchResourceType.INSIGHT_RULE.prefix())) {
            return insightRules.holdsInAccount(account, arn,
                    resource.substring(CloudWatchResourceType.INSIGHT_RULE.prefix().length()), region);
        }
        return Optional.empty();
    }
}
