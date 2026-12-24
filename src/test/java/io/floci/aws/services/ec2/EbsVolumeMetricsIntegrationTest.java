package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.Datapoint;
import software.amazon.awssdk.services.cloudwatch.model.Dimension;
import software.amazon.awssdk.services.cloudwatch.model.StandardUnit;
import software.amazon.awssdk.services.cloudwatch.model.Statistic;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.InstanceStateName;
import software.amazon.awssdk.services.ec2.model.VolumeType;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The account of a running instance finds the metrics of all its volumes in CloudWatch, and none once it has stopped. */
@QuarkusTest
class EbsVolumeMetricsIntegrationTest {

    private static final String ACCOUNT = "820000000001";
    private static final Region REGION = Region.EU_WEST_1;

    @Inject
    EbsVolumeMetricsPublisher publisher;

    @Test
    void theVolumesOfARunningInstanceHaveMetrics() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, REGION);
             CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), ACCOUNT, REGION)) {
            String instanceId = ec2.runInstances(r -> r.imageId("ami-12345678").minCount(1).maxCount(1)
                    .blockDeviceMappings(mapping -> mapping.deviceName("/dev/sdf")
                            .ebs(ebs -> ebs.volumeType(VolumeType.GP2).volumeSize(1).deleteOnTermination(true))))
                    .instances().getFirst().instanceId();
            await().atMost(Duration.ofSeconds(60)).until(() -> InstanceStateName.RUNNING.equals(state(ec2, instanceId)));
            List<String> volumes = ec2.describeInstances(r -> r.instanceIds(instanceId)).reservations().getFirst()
                    .instances().getFirst().blockDeviceMappings().stream().map(each -> each.ebs().volumeId()).toList();
            assertEquals(2, volumes.size());

            // Ahead of the publisher's own clock, which takes no minute twice.
            Instant minute = Instant.now().truncatedTo(ChronoUnit.MINUTES).plus(Duration.ofMinutes(10));
            publisher.publish(minute.plusSeconds(61));
            ec2.stopInstances(r -> r.instanceIds(instanceId));
            await().atMost(Duration.ofSeconds(60)).until(() -> InstanceStateName.STOPPED.equals(state(ec2, instanceId)));
            publisher.publish(minute.plusSeconds(121));

            for (String volume : volumes) {
                List<Datapoint> idle = cloudWatch.getMetricStatistics(r -> r.namespace("AWS/EBS").metricName("VolumeIdleTime")
                        .dimensions(Dimension.builder().name("VolumeId").value(volume).build()).startTime(minute)
                        .endTime(minute.plusSeconds(120)).period(60).statistics(Statistic.SUM)).datapoints();
                assertEquals(1, idle.size());
                assertEquals(minute, idle.getFirst().timestamp());
                assertEquals(60, idle.getFirst().sum());
                assertEquals(StandardUnit.SECONDS, idle.getFirst().unit());
            }
            ec2.terminateInstances(r -> r.instanceIds(instanceId));
        }
    }

    private static InstanceStateName state(Ec2Client ec2, String instanceId) {
        return ec2.describeInstances(r -> r.instanceIds(instanceId)).reservations().getFirst().instances().getFirst()
                .state().name();
    }
}
