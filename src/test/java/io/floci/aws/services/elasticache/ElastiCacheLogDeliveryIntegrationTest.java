package io.floci.aws.services.elasticache;

import io.floci.aws.services.elasticache.container.ElastiCacheContainerHandle;
import io.floci.aws.services.elasticache.container.ElastiCacheContainerManager;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.StubbedMocks;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.elasticache.ElastiCacheClient;
import software.amazon.awssdk.services.elasticache.model.CacheCluster;
import software.amazon.awssdk.services.elasticache.model.DestinationType;
import software.amazon.awssdk.services.elasticache.model.ElastiCacheException;
import software.amazon.awssdk.services.elasticache.model.IpDiscovery;
import software.amazon.awssdk.services.elasticache.model.LogDeliveryConfiguration;
import software.amazon.awssdk.services.elasticache.model.LogDeliveryConfigurationRequest;
import software.amazon.awssdk.services.elasticache.model.LogDeliveryConfigurationStatus;
import software.amazon.awssdk.services.elasticache.model.LogFormat;
import software.amazon.awssdk.services.elasticache.model.LogType;
import software.amazon.awssdk.services.elasticache.model.NetworkType;
import software.amazon.awssdk.services.elasticache.model.ReplicationGroup;
import software.amazon.awssdk.services.elasticache.model.ReplicationGroupNotFoundException;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/** A replication group reports the log delivery configurations it was created with. */
@QuarkusTest
class ElastiCacheLogDeliveryIntegrationTest {

    @TestHTTPResource
    URI endpoint;

    @InjectMock
    ElastiCacheContainerManager containerManager;

    @BeforeEach
    void stubBackend() {
        containerManager = StubbedMocks.install(ElastiCacheContainerManager.class,
                mock -> when(mock.tryStart(anyString(), anyString(), anyString())).thenAnswer(invocation ->
                        new ElastiCacheContainerHandle("stub-" + invocation.getArgument(0), invocation.getArgument(0),
                                "127.0.0.1", 16379)));
    }

    @Test
    void createAndDescribeReportTheRequestedLogDeliveryConfigurations() {
        String groupId = "log-delivery-" + UUID.randomUUID().toString().substring(0, 8);
        String logGroup = "/aws/ec/slow-" + groupId;
        try (ElastiCacheClient client = client(); CloudWatchLogsClient logs = logs()) {
            logs.createLogGroup(r -> r.logGroupName(logGroup));
            List<LogDeliveryConfiguration> created = client.createReplicationGroup(r -> r
                    .replicationGroupId(groupId).replicationGroupDescription("log delivery").engine("redis")
                    .logDeliveryConfigurations(
                            c -> c.logType(LogType.SLOW_LOG).destinationType(DestinationType.CLOUDWATCH_LOGS)
                                    .destinationDetails(d -> d.cloudWatchLogsDetails(l -> l.logGroup(logGroup)))
                                    .logFormat(LogFormat.JSON).enabled(true),
                            c -> c.logType(LogType.ENGINE_LOG).destinationType(DestinationType.KINESIS_FIREHOSE)
                                    .destinationDetails(d -> d.kinesisFirehoseDetails(k -> k.deliveryStream("engine")))
                                    .logFormat(LogFormat.TEXT).enabled(true)))
                    .replicationGroup().logDeliveryConfigurations();

            List<LogDeliveryConfiguration> expected = List.of(
                    LogDeliveryConfiguration.builder().logType(LogType.SLOW_LOG)
                            .destinationType(DestinationType.CLOUDWATCH_LOGS)
                            .destinationDetails(d -> d.cloudWatchLogsDetails(l -> l.logGroup(logGroup)))
                            .logFormat(LogFormat.JSON).status(LogDeliveryConfigurationStatus.ACTIVE).build(),
                    LogDeliveryConfiguration.builder().logType(LogType.ENGINE_LOG)
                            .destinationType(DestinationType.KINESIS_FIREHOSE)
                            .destinationDetails(d -> d.kinesisFirehoseDetails(k -> k.deliveryStream("engine")))
                            .logFormat(LogFormat.TEXT).status(LogDeliveryConfigurationStatus.ACTIVE).build());
            assertEquals(expected, created);
            assertEquals(expected, client.describeReplicationGroups(r -> r.replicationGroupId(groupId))
                    .replicationGroups().getFirst().logDeliveryConfigurations());
            client.deleteReplicationGroup(r -> r.replicationGroupId(groupId));
            logs.deleteLogGroup(r -> r.logGroupName(logGroup));
        }
    }

    @Test
    void aMissingCloudWatchLogsGroupSettlesTheConfigurationToErrorWithoutCreatingIt() {
        String groupId = "log-missing-" + UUID.randomUUID().toString().substring(0, 8);
        String logGroup = "/aws/ec/missing-" + groupId;
        try (ElastiCacheClient client = client(); CloudWatchLogsClient logs = logs()) {
            client.createReplicationGroup(r -> r.replicationGroupId(groupId).replicationGroupDescription("missing")
                    .engine("redis").logDeliveryConfigurations(c -> c.logType(LogType.SLOW_LOG)
                            .destinationType(DestinationType.CLOUDWATCH_LOGS)
                            .destinationDetails(d -> d.cloudWatchLogsDetails(l -> l.logGroup(logGroup)))
                            .logFormat(LogFormat.JSON).enabled(true)));

            LogDeliveryConfiguration expected = LogDeliveryConfiguration.builder().logType(LogType.SLOW_LOG)
                    .destinationType(DestinationType.CLOUDWATCH_LOGS)
                    .destinationDetails(d -> d.cloudWatchLogsDetails(l -> l.logGroup(logGroup)))
                    .logFormat(LogFormat.JSON).status(LogDeliveryConfigurationStatus.ERROR)
                    .message("Destination log group " + logGroup + " does not exist.").build();
            assertEquals(List.of(expected), client.describeReplicationGroups(r -> r.replicationGroupId(groupId))
                    .replicationGroups().getFirst().logDeliveryConfigurations());
            assertEquals(List.of(), logs.describeLogGroups(r -> r.logGroupNamePrefix(logGroup)).logGroups());
            client.deleteReplicationGroup(r -> r.replicationGroupId(groupId));
        }
    }

    @Test
    void modifyReplacesTheLogDeliveryOfTheTypesItNamesAndKeepsTheOthers() {
        String groupId = "log-modify-" + UUID.randomUUID().toString().substring(0, 8);
        try (ElastiCacheClient client = client()) {
            client.createReplicationGroup(r -> r.replicationGroupId(groupId).replicationGroupDescription("modify")
                    .engine("redis").logDeliveryConfigurations(
                            c -> c.logType(LogType.SLOW_LOG).destinationType(DestinationType.KINESIS_FIREHOSE)
                                    .destinationDetails(d -> d.kinesisFirehoseDetails(k -> k.deliveryStream("slow")))
                                    .logFormat(LogFormat.TEXT).enabled(true),
                            c -> c.logType(LogType.ENGINE_LOG).destinationType(DestinationType.KINESIS_FIREHOSE)
                                    .destinationDetails(d -> d.kinesisFirehoseDetails(k -> k.deliveryStream("engine")))
                                    .logFormat(LogFormat.TEXT).enabled(true)));

            List<LogDeliveryConfiguration> modified = client.modifyReplicationGroup(r -> r
                    .replicationGroupId(groupId).logDeliveryConfigurations(
                            c -> c.logType(LogType.SLOW_LOG).enabled(false)
                                    .destinationType(DestinationType.KINESIS_FIREHOSE).logFormat(LogFormat.TEXT),
                            c -> c.logType(LogType.ENGINE_LOG).destinationType(DestinationType.KINESIS_FIREHOSE)
                                    .destinationDetails(d -> d.kinesisFirehoseDetails(k -> k.deliveryStream("audit")))
                                    .logFormat(LogFormat.JSON).enabled(true)))
                    .replicationGroup().logDeliveryConfigurations();

            LogDeliveryConfiguration expected = LogDeliveryConfiguration.builder().logType(LogType.ENGINE_LOG)
                    .destinationType(DestinationType.KINESIS_FIREHOSE)
                    .destinationDetails(d -> d.kinesisFirehoseDetails(k -> k.deliveryStream("audit")))
                    .logFormat(LogFormat.JSON).status(LogDeliveryConfigurationStatus.ACTIVE).build();
            assertEquals(List.of(expected), modified);
            assertEquals(List.of(expected), client.describeReplicationGroups(r -> r.replicationGroupId(groupId))
                    .replicationGroups().getFirst().logDeliveryConfigurations());
            client.deleteReplicationGroup(r -> r.replicationGroupId(groupId));
        }
    }

    @Test
    void maintenanceNotificationAndNetworkSettingsRoundTripThroughCreateAndModify() {
        String groupId = "settings-" + UUID.randomUUID().toString().substring(0, 8);
        String topic = "arn:aws:sns:us-east-1:000000000000:cache-alerts";
        try (ElastiCacheClient client = client()) {
            ReplicationGroup created = client.createReplicationGroup(r -> r.replicationGroupId(groupId)
                    .replicationGroupDescription("settings").engine("redis").autoMinorVersionUpgrade(false)
                    .preferredMaintenanceWindow("sun:23:00-mon:01:30").notificationTopicArn(topic)
                    .ipDiscovery(IpDiscovery.IPV6).networkType(NetworkType.DUAL_STACK)).replicationGroup();
            assertEquals(false, created.autoMinorVersionUpgrade());
            assertEquals("dual_stack", created.networkTypeAsString());
            assertEquals("ipv6", created.ipDiscoveryAsString());

            CacheCluster member = client.describeCacheClusters(r -> r.cacheClusterId(created.memberClusters()
                    .getFirst())).cacheClusters().getFirst();
            assertEquals(false, member.autoMinorVersionUpgrade());
            assertEquals("sun:23:00-mon:01:30", member.preferredMaintenanceWindow());
            assertEquals(topic, member.notificationConfiguration().topicArn());
            assertEquals("active", member.notificationConfiguration().topicStatus());

            ReplicationGroup modified = client.modifyReplicationGroup(r -> r.replicationGroupId(groupId)
                    .autoMinorVersionUpgrade(true).ipDiscovery(IpDiscovery.IPV4)).replicationGroup();
            assertEquals(true, modified.autoMinorVersionUpgrade());
            assertEquals("ipv4", modified.ipDiscoveryAsString());
            assertEquals("dual_stack", modified.networkTypeAsString());

            ElastiCacheException refused = assertThrows(ElastiCacheException.class, () -> client
                    .modifyReplicationGroup(r -> r.replicationGroupId(groupId).notificationTopicArn("not-an-arn")));
            assertEquals("InvalidParameterValue", refused.awsErrorDetails().errorCode());
            client.deleteReplicationGroup(r -> r.replicationGroupId(groupId));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"logType=audit-log", "destinationType=s3", "logFormat=xml", "logType="})
    void aLogDeliveryConfigurationWithAnUnknownOrMissingValueIsRefused(String override) {
        String groupId = "log-refused-" + UUID.randomUUID().toString().substring(0, 8);
        String[] field = override.split("=", -1);
        String value = field[1].isEmpty() ? null : field[1];
        LogDeliveryConfigurationRequest.Builder configuration = LogDeliveryConfigurationRequest.builder()
                .logType(LogType.SLOW_LOG).destinationType(DestinationType.CLOUDWATCH_LOGS)
                .destinationDetails(d -> d.cloudWatchLogsDetails(l -> l.logGroup("/aws/ec/slow")))
                .logFormat(LogFormat.JSON).enabled(true);
        switch (field[0]) {
            case "logType" -> configuration.logType(value);
            case "destinationType" -> configuration.destinationType(value);
            default -> configuration.logFormat(value);
        }
        try (ElastiCacheClient client = client()) {
            ElastiCacheException refused = assertThrows(ElastiCacheException.class, () -> client
                    .createReplicationGroup(r -> r.replicationGroupId(groupId).replicationGroupDescription("refused")
                            .engine("redis").logDeliveryConfigurations(configuration.build())));

            assertEquals("InvalidParameterValue", refused.awsErrorDetails().errorCode());
            assertThrows(ReplicationGroupNotFoundException.class,
                    () -> client.describeReplicationGroups(r -> r.replicationGroupId(groupId)));
        }
    }

    private CloudWatchLogsClient logs() {
        return AwsTestClients.create(CloudWatchLogsClient.builder(), "000000000000", Region.US_EAST_1, endpoint);
    }

    private ElastiCacheClient client() {
        return AwsTestClients.create(ElastiCacheClient.builder(), "000000000000", Region.US_EAST_1, endpoint);
    }
}
