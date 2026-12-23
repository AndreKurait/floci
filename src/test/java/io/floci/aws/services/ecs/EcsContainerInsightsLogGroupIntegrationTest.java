package io.floci.aws.services.ecs;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.LogGroup;
import software.amazon.awssdk.services.cloudwatchlogs.model.MetricFilter;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.ClusterField;
import software.amazon.awssdk.services.ecs.model.ClusterSetting;
import software.amazon.awssdk.services.ecs.model.ClusterSettingName;
import software.amazon.awssdk.services.ecs.model.SettingName;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The log group that Container Insights gives a cluster, by each way the setting gets to the cluster. */
@QuarkusTest
class EcsContainerInsightsLogGroupIntegrationTest {

    private static final String ACCOUNT = "616161616161";

    private final String cluster = "insights-" + UUID.randomUUID();
    private final EcsClient ecs = AwsTestClients.create(EcsClient.builder(), ACCOUNT, Region.EU_CENTRAL_1);
    private final CloudWatchLogsClient logs =
            AwsTestClients.create(CloudWatchLogsClient.builder(), ACCOUNT, Region.EU_CENTRAL_1);

    @AfterEach
    void close() {
        ecs.deleteAccountSetting(request -> request.name(SettingName.CONTAINER_INSIGHTS));
        ecs.close();
        logs.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"enabled", "enhanced"})
    void aClusterCreatedWithTheSettingHasItsLogGroup(String value) {
        ecs.createCluster(request -> request.clusterName(cluster).settings(insights(value)));

        assertEquals(List.of(1), retentionOfTheLogGroup());
    }

    @Test
    void aClusterThatGetsTheSettingLaterHasItsLogGroupAndKeepsIt() {
        ecs.createCluster(request -> request.clusterName(cluster).settings(insights("disabled")));
        assertEquals(List.of(), retentionOfTheLogGroup());

        ecs.updateClusterSettings(request -> request.cluster(cluster).settings(insights("enabled")));
        assertEquals(List.of(1), retentionOfTheLogGroup());

        // One that is there already stays as it is.
        logs.putRetentionPolicy(request -> request.logGroupName(logGroup()).retentionInDays(30));
        ecs.updateCluster(request -> request.cluster(cluster).settings(insights("enhanced")));
        ecs.updateClusterSettings(request -> request.cluster(cluster).settings(insights("disabled")));
        ecs.deleteCluster(request -> request.cluster(cluster));
        assertEquals(List.of(30), retentionOfTheLogGroup());
    }

    @Test
    void updateClusterCreatesTheLogGroupToo() {
        ecs.createCluster(request -> request.clusterName(cluster));

        ecs.updateCluster(request -> request.cluster(cluster).settings(insights("enhanced")));

        assertEquals(List.of(1), retentionOfTheLogGroup());
    }

    @Test
    void aNewClusterTakesTheAccountsDefaultUnlessItNamesItsOwn() {
        ecs.putAccountSettingDefault(request -> request.name(SettingName.CONTAINER_INSIGHTS).value("enhanced"));

        ecs.createCluster(request -> request.clusterName(cluster).settings(insights("disabled")));
        assertEquals(List.of(insights("disabled")), settings(cluster));
        assertEquals(List.of(), retentionOfTheLogGroup());

        ecs.createCluster(request -> request.clusterName(cluster + "-default"));
        assertEquals(List.of(insights("enhanced")), settings(cluster + "-default"));
        assertEquals(1, logs.describeLogGroups(request -> request.logGroupNamePrefix(
                "/aws/ecs/containerinsights/" + cluster + "-default/performance")).logGroups().size());
    }

    @Test
    void aStackMakesAMetricFilterForTheLogGroupOfItsCluster() {
        try (CloudFormationClient cloudFormation =
                     AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.EU_CENTRAL_1)) {
            CfnStackWaits.createStack(cloudFormation, cluster, """
                    {"Resources": {
                      "Cluster": {"Type": "AWS::ECS::Cluster", "Properties": {"ClusterName": "%1$s",
                        "ClusterSettings": [{"Name": "containerInsights", "Value": "enabled"}]}},
                      "Restarts": {"Type": "AWS::Logs::MetricFilter", "DependsOn": "Cluster", "Properties": {
                        "LogGroupName": "/aws/ecs/containerinsights/%1$s/performance",
                        "FilterPattern": "{ $.Type = \\"Task\\" }",
                        "MetricTransformations": [{"MetricName": "Tasks", "MetricNamespace": "Insights",
                          "MetricValue": "1"}]}}}}
                    """.formatted(cluster), "CREATE_COMPLETE");

            assertEquals(List.of(logGroup()), logs.describeMetricFilters(request -> request.logGroupName(logGroup()))
                    .metricFilters().stream().map(MetricFilter::logGroupName).toList());
        }
    }

    private String logGroup() {
        return "/aws/ecs/containerinsights/" + cluster + "/performance";
    }

    private List<Integer> retentionOfTheLogGroup() {
        return logs.describeLogGroups(request -> request.logGroupNamePrefix(logGroup())).logGroups().stream()
                .map(LogGroup::retentionInDays).toList();
    }

    private List<ClusterSetting> settings(String name) {
        return ecs.describeClusters(request -> request.clusters(name).include(ClusterField.SETTINGS))
                .clusters().getFirst().settings();
    }

    private static ClusterSetting insights(String value) {
        return ClusterSetting.builder().name(ClusterSettingName.CONTAINER_INSIGHTS).value(value).build();
    }
}
