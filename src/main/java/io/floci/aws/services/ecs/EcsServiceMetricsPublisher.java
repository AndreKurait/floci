package io.floci.aws.services.ecs;

import com.github.dockerjava.api.model.Statistics;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.docker.DockerStatsUsage;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.MetricSamples;
import io.floci.aws.services.cloudwatch.metrics.MinuteMetricsPublisher;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.cloudwatch.metrics.model.VendedResource;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.model.Container;
import io.floci.aws.services.ecs.model.EcsTask;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Supplies the AWS/ECS metrics CPUUtilization and MemoryUtilization of each service to the minute publisher: how much
 * of the CPU units and the memory that its task definition reserves a running task uses, one sample for each task. So
 * their average is the service's use, and their minimum and maximum are those of its least and its most busy task, as
 * the ECS developer guide has it. A service with no running task publishes nothing.
 */
@ApplicationScoped
public class EcsServiceMetricsPublisher {

    private static final double MIB = 1024 * 1024;
    private static final double CPU_UNITS_OF_A_VCPU = 1024;

    private record Use(String serviceArn, String clusterName, MetricSamples cpu, MetricSamples memory) {
    }

    private final EcsService ecs;
    private final EcsContainerManager containers;
    private final MinuteMetricsPublisher<Use> publisher;
    /** The last tick's reading of each container by its Docker id. The CPU time between two of them is a minute's. */
    private Map<String, Statistics> earlier = Map.of();

    @Inject
    public EcsServiceMetricsPublisher(EcsService ecs, EcsContainerManager containers, CloudWatchMetricsService metrics,
                                      EmulatorConfig config) {
        this.ecs = ecs;
        this.containers = containers;
        boolean enabled = config.services().ecs().enabled() && config.services().ecs().cloudwatchMetricsEnabled()
                && config.services().cloudwatchmetrics().enabled();
        this.publisher = new MinuteMetricsPublisher<>(metrics, "AWS/ECS", enabled,
                config.services().cloudwatchmetrics().maxStoredDatapoints()) {
            @Override
            protected List<Use> collectTargets(Instant now) {
                return collect();
            }

            @Override
            protected List<MetricDatum> collectDatums(Use target, long timestampSeconds) {
                List<Dimension> dimensions = List.of(new Dimension("ClusterName", target.clusterName()),
                        new Dimension("ServiceName", lastSegment(target.serviceArn())));
                List<MetricDatum> datums = new ArrayList<>();
                if (target.cpu().count() > 0) {
                    datums.add(target.cpu().datum("CPUUtilization", "Percent", dimensions, timestampSeconds));
                }
                if (target.memory().count() > 0) {
                    datums.add(target.memory().datum("MemoryUtilization", "Percent", dimensions, timestampSeconds));
                }
                return datums;
            }

            @Override
            protected String accountId(Use target) {
                return AwsArnUtils.parse(target.serviceArn()).accountId();
            }

            @Override
            protected String region(Use target) {
                return AwsArnUtils.parse(target.serviceArn()).region();
            }

            @Override
            protected String targetName(Use target) {
                return target.serviceArn();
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

    /** Reads all containers of all services in one pass, which costs about a second however many they are. */
    private List<Use> collect() {
        List<EcsTask> tasks = ecs.runningServiceTasks();
        Map<String, Statistics> latest = new LinkedHashMap<>();
        containers.sampleContainerStats(tasks.stream().flatMap(task -> task.getContainers().stream())
                        .map(Container::getDockerId).filter(Objects::nonNull).toList())
                .forEach((dockerId, stats) -> latest.put(dockerId, stats.statistics()));
        Map<String, Use> uses = new LinkedHashMap<>();
        for (EcsTask task : tasks) {
            Use use = uses.computeIfAbsent(task.getOwningServiceArn(), arn ->
                    new Use(arn, lastSegment(task.getClusterArn()), new MetricSamples(), new MetricSamples()));
            List<Container> read = task.getContainers().stream()
                    .filter(container -> container.getDockerId() != null && latest.containsKey(container.getDockerId()))
                    .toList();
            addCpu(use.cpu(), task, read, latest);
            addMemory(use.memory(), task, read, latest);
        }
        earlier = latest;
        return List.copyOf(uses.values());
    }

    /** Nothing for a task with a container that has no reading of a minute ago, or one that reserves no CPU. */
    private void addCpu(MetricSamples samples, EcsTask task, List<Container> read, Map<String, Statistics> latest) {
        Integer ofTask = EcsContainerManager.parseTaskCpuUnits(task.getCpu());
        double reserved = ofTask != null ? ofTask : read.stream().mapToDouble(each -> number(each.getCpu())).sum();
        if (reserved == 0 || read.isEmpty()
                || !read.stream().allMatch(each -> earlier.containsKey(each.getDockerId()))) {
            return;
        }
        double vcpus = 0;
        for (Container container : read) {
            // Null for one that has ended since.
            Double used = DockerStatsUsage.vcpusUsed(earlier.get(container.getDockerId()),
                    latest.get(container.getDockerId()));
            vcpus += used == null ? 0 : used;
        }
        double percent = 100 * vcpus * CPU_UNITS_OF_A_VCPU / reserved;
        // "If you define CPU units at the task level, the utilization will not go above the defined task-level limit."
        samples.add(ofTask != null ? Math.min(100, percent) : percent);
    }

    private static void addMemory(MetricSamples samples, EcsTask task, List<Container> read,
                                  Map<String, Statistics> latest) {
        Integer ofTask = EcsContainerManager.parseTaskMemoryMb(task.getMemory());
        // "If you specify a soft limit (memoryReservation), it's used to calculate the amount of reserved memory."
        double reserved = ofTask != null ? ofTask : read.stream().mapToDouble(each -> number(
                each.getMemoryReservation() != null ? each.getMemoryReservation() : each.getMemory())).sum();
        if (reserved == 0 || read.isEmpty()) {
            return;
        }
        double used = read.stream().map(each -> latest.get(each.getDockerId()).getMemoryStats())
                .filter(memory -> memory != null && memory.getUsage() != null)
                .mapToDouble(DockerStatsUsage::memoryInUse).sum();
        samples.add(100 * used / MIB / reserved);
    }

    private static double number(String value) {
        return value == null ? 0 : Double.parseDouble(value);
    }

    private static String lastSegment(String arn) {
        return arn.substring(arn.lastIndexOf('/') + 1);
    }
}
