package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.Datapoint;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.ec2.Ec2Service.VolumeInUse;
import io.floci.aws.services.ec2.Ec2VolumeBlockDeviceManager.IoCounters;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What a volume's metrics say of the counters of its loop device, with the units AWS gives them. */
class EbsVolumeMetricsPublisherTest {

    private static final String REGION = "eu-west-1";
    private static final String ACCOUNT = "111122223333";
    private static final Instant FIRST_TICK = Instant.parse("2026-12-24T08:01:01Z");
    private static final Instant SECOND_TICK = FIRST_TICK.plusSeconds(60);
    private static final IoCounters BEFORE = new IoCounters("loop3", 1_000, 1_000_000, 700, 500, 2_000_000, 900, 9_000, 9_900);
    /** 20 reads that took 7 ms together and 3,000 writes that took 4.5 s, with one of them under way for 1.2 s. */
    private static final IoCounters AFTER = new IoCounters("loop3", 1_020, 1_356_352, 707, 3_500, 120_759_424, 5_400, 10_200, 14_407);

    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final Ec2VolumeBlockDeviceManager devices = mock(Ec2VolumeBlockDeviceManager.class);
    private final CloudWatchMetricsService cloudWatch = new CloudWatchMetricsService(
            new InMemoryStorageFactory(ACCOUNT), new RegionResolver(REGION, ACCOUNT));
    private final EbsVolumeMetricsPublisher publisher = new EbsVolumeMetricsPublisher(ec2, devices, cloudWatch,
            mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS));

    @Test
    void aSampleIsWhatTheDeviceDidInTheMinute() {
        attached(volume("vol-data", "gp3", "i-1"));
        when(devices.ioCounters()).thenReturn(Map.of("vol-data", BEFORE), Map.of("vol-data", AFTER));

        publisher.publish(FIRST_TICK);
        assertNull(point("VolumeIdleTime", FIRST_TICK, "vol-data", null));
        publisher.publish(SECOND_TICK);

        assertSample("Count", 20, "VolumeReadOps", null);
        assertSample("Count", 3_000, "VolumeWriteOps", null);
        assertSample("Bytes", 356_352, "VolumeReadBytes", null);
        assertSample("Bytes", 118_759_424, "VolumeWriteBytes", null);
        assertSample("Seconds", 58.8, "VolumeIdleTime", null);
        assertSample("Count", 4_507 / 60_000.0, "VolumeQueueLength", null);
        assertSample("Milliseconds", 0.35, "VolumeAvgReadLatency", "i-1");
        assertSample("Milliseconds", 1.5, "VolumeAvgWriteLatency", "i-1");
        assertSample("None", 0, "VolumeIOPSExceededCheck", "i-1");
        assertSample("None", 0, "VolumeThroughputExceededCheck", "i-1");
        assertNull(point("BurstBalance", SECOND_TICK, "vol-data", null));
    }

    @Test
    void aVolumeWithoutADeviceIsIdleAndHasItsWholeBalance() {
        attached(volume("vol-root", "gp2", "i-1", "i-2"));
        when(devices.ioCounters()).thenReturn(Map.of());

        publisher.publish(FIRST_TICK);

        assertEquals(60, point("VolumeIdleTime", FIRST_TICK, "vol-root", null).sum());
        assertEquals(1, point("VolumeIdleTime", FIRST_TICK, "vol-root", null).sampleCount());
        assertEquals(0, point("VolumeWriteOps", FIRST_TICK, "vol-root", null).sum());
        assertEquals(100, point("BurstBalance", FIRST_TICK, "vol-root", null).minimum());
        assertEquals(0, point("VolumeAvgReadLatency", FIRST_TICK, "vol-root", "i-1").maximum());
        assertEquals(0, point("VolumeAvgReadLatency", FIRST_TICK, "vol-root", "i-2").maximum());
    }

    /** The counters of another device are not this volume's, and those of two minutes ago would make one minute of two. */
    @Test
    void onlyTwoReadingsOfOneDeviceAMinuteApartMakeASample() {
        attached(volume("vol-data", "gp3", "i-1"));
        IoCounters moved = new IoCounters("loop9", 9_000, 9_000_000, 9_000, 9_000, 9_000_000, 9_000, 90_000, 90_000);
        when(devices.ioCounters()).thenReturn(Map.of("vol-data", BEFORE), Map.of("vol-data", moved))
                .thenThrow(new IllegalStateException("exec timed out")).thenReturn(Map.of("vol-data", moved));

        for (int minute = 0; minute < 5; minute++) {
            publisher.publish(FIRST_TICK.plusSeconds(60 * minute));
        }

        for (int minute = 0; minute < 4; minute++) {
            assertNull(point("VolumeIdleTime", FIRST_TICK.plusSeconds(60 * minute), "vol-data", null));
        }
        assertEquals(60, point("VolumeIdleTime", FIRST_TICK.plusSeconds(240), "vol-data", null).sum());
    }

    /** The host removes a loop device and makes one of the same name, which begins to count anew. */
    @Test
    void aDeviceThatWasMadeAnewHasNoSampleOfThatMinute() {
        attached(volume("vol-data", "gp3", "i-1"));
        IoCounters anew = new IoCounters("loop3", 2, 8_192, 1, 3, 12_288, 1, 2, 2);
        when(devices.ioCounters()).thenReturn(Map.of("vol-data", BEFORE), Map.of("vol-data", anew));

        publisher.publish(FIRST_TICK);
        publisher.publish(SECOND_TICK);
        publisher.publish(SECOND_TICK.plusSeconds(60));

        assertNull(point("VolumeWriteOps", SECOND_TICK, "vol-data", null));
        assertEquals(0, point("VolumeWriteOps", SECOND_TICK.plusSeconds(60), "vol-data", null).sum());
    }

    private void attached(VolumeInUse... volumes) {
        when(ec2.volumesOfRunningInstances()).thenReturn(List.of(volumes));
    }

    private static VolumeInUse volume(String volumeId, String type, String... instanceIds) {
        return new VolumeInUse(ACCOUNT, REGION, volumeId, type, List.of(instanceIds));
    }

    private void assertSample(String unit, double value, String metric, String instanceId) {
        Datapoint point = point(metric, SECOND_TICK, "vol-data", instanceId);
        assertEquals(value, point.sum(), 1e-9, metric);
        assertEquals(1, point.sampleCount(), metric);
        assertEquals(unit, point.unit(), metric);
    }

    private Datapoint point(String metric, Instant tick, String volumeId, String instanceId) {
        List<Dimension> dimensions = instanceId == null ? List.of(new Dimension("VolumeId", volumeId))
                : List.of(new Dimension("VolumeId", volumeId), new Dimension("InstanceId", instanceId));
        Instant minute = tick.minusSeconds(61);
        List<Datapoint> points = cloudWatch.getMetricStatistics("AWS/EBS", metric, dimensions, minute,
                minute.plusSeconds(60), 60, List.of("Sum"), null, REGION);
        return points.isEmpty() ? null : points.getFirst();
    }
}
