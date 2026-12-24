package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.MinuteMetricsPublisher;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.cloudwatch.metrics.model.VendedResource;
import io.floci.aws.services.ec2.Ec2Service.VolumeInUse;
import io.floci.aws.services.ec2.Ec2VolumeBlockDeviceManager.IoCounters;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Supplies the AWS/EBS metrics of each volume that is attached to a running instance to the minute publisher, one sample
 * a minute as on AWS, from what the kernel counts on the volume's loop device. A volume that Floci gives no device, such
 * as a root volume, whose files are the container's, counts as idle.
 */
@ApplicationScoped
public class EbsVolumeMetricsPublisher {

    private static final double MINUTE_SECONDS = 60;
    private static final double MINUTE_MILLIS = 60_000;
    /** The volume types that can go faster for a while and have a balance for that, of which Floci takes nothing. */
    private static final Set<String> BURSTING_TYPES = Set.of("gp2", "st1", "sc1");
    private static final IoCounters IDLE = new IoCounters("", 0, 0, 0, 0, 0, 0, 0, 0);

    private record Use(VolumeInUse volume, IoCounters minute) {
    }

    private final Ec2Service ec2;
    private final Ec2VolumeBlockDeviceManager devices;
    private final MinuteMetricsPublisher<Use> publisher;
    /** The last tick's counters of each volume that has a device. What came between two of them is a minute's. */
    private Map<String, IoCounters> earlier = Map.of();

    @Inject
    public EbsVolumeMetricsPublisher(Ec2Service ec2, Ec2VolumeBlockDeviceManager devices,
                                     CloudWatchMetricsService metrics, EmulatorConfig config) {
        this.ec2 = ec2;
        this.devices = devices;
        boolean enabled = config.services().ec2().enabled() && config.services().ec2().cloudwatchMetricsEnabled()
                && config.services().cloudwatchmetrics().enabled();
        this.publisher = new MinuteMetricsPublisher<>(metrics, "AWS/EBS", enabled,
                config.services().cloudwatchmetrics().maxStoredDatapoints()) {
            @Override
            protected List<Use> collectTargets(Instant now) {
                return collect();
            }

            @Override
            protected List<MetricDatum> collectDatums(Use target, long timestampSeconds) {
                return datums(target.volume(), target.minute(), timestampSeconds);
            }

            @Override
            protected String accountId(Use target) {
                return target.volume().accountId();
            }

            @Override
            protected String region(Use target) {
                return target.volume().region();
            }

            @Override
            protected String targetName(Use target) {
                return target.volume().volumeId();
            }

            @Override
            protected VendedResource resource(Use target) {
                return null;
            }
        };
    }

    void onStart(@Observes StartupEvent ignored) {
        publisher.start();
    }

    void onStop(@Observes @Priority(1000) ShutdownEvent ignored) {
        publisher.stop();
    }

    void publish(Instant now) {
        publisher.publish(now);
    }

    private List<Use> collect() {
        List<VolumeInUse> volumes = ec2.volumesOfRunningInstances();
        Map<String, IoCounters> before = earlier;
        // Without a reading of this minute the next one's sample would be of two.
        earlier = Map.of();
        Map<String, IoCounters> latest = volumes.isEmpty() ? Map.of() : devices.ioCounters();
        earlier = latest;
        List<Use> uses = new ArrayList<>();
        for (VolumeInUse volume : volumes) {
            IoCounters now = latest.get(volume.volumeId());
            IoCounters then = before.get(volume.volumeId());
            if (now == null) {
                uses.add(new Use(volume, IDLE));
            } else if (then != null && then.device().equals(now.device())) {
                uses.add(new Use(volume, now.since(then)));
            }
        }
        return uses;
    }

    private static List<MetricDatum> datums(VolumeInUse volume, IoCounters minute, long timestamp) {
        Dimension volumeId = new Dimension("VolumeId", volume.volumeId());
        List<Dimension> ofVolume = List.of(volumeId);
        List<MetricDatum> datums = new ArrayList<>(List.of(
                MetricDatum.of("VolumeReadOps", "Count", minute.reads(), ofVolume, timestamp),
                MetricDatum.of("VolumeWriteOps", "Count", minute.writes(), ofVolume, timestamp),
                MetricDatum.of("VolumeReadBytes", "Bytes", minute.readBytes(), ofVolume, timestamp),
                MetricDatum.of("VolumeWriteBytes", "Bytes", minute.writtenBytes(), ofVolume, timestamp),
                MetricDatum.of("VolumeIdleTime", "Seconds",
                        Math.clamp(MINUTE_SECONDS - minute.busyMillis() / 1000.0, 0, MINUTE_SECONDS), ofVolume, timestamp),
                MetricDatum.of("VolumeQueueLength", "Count", minute.queuedMillis() / MINUTE_MILLIS, ofVolume, timestamp)));
        if (BURSTING_TYPES.contains(volume.volumeType())) {
            datums.add(MetricDatum.of("BurstBalance", "Percent", 100, ofVolume, timestamp));
        }
        for (String instanceId : volume.instanceIds()) {
            List<Dimension> ofAttachment = List.of(new Dimension("InstanceId", instanceId), volumeId);
            datums.add(MetricDatum.of("VolumeAvgReadLatency", "Milliseconds",
                    average(minute.readMillis(), minute.reads()), ofAttachment, timestamp));
            datums.add(MetricDatum.of("VolumeAvgWriteLatency", "Milliseconds",
                    average(minute.writeMillis(), minute.writes()), ofAttachment, timestamp));
            // Floci holds no volume to its provisioned performance, so nothing exceeds it.
            datums.add(MetricDatum.of("VolumeIOPSExceededCheck", "None", 0, ofAttachment, timestamp));
            datums.add(MetricDatum.of("VolumeThroughputExceededCheck", "None", 0, ofAttachment, timestamp));
        }
        return datums;
    }

    /** 0 without an operation, as on AWS. */
    private static double average(long millis, long operations) {
        return operations == 0 ? 0 : millis / (double) operations;
    }
}
