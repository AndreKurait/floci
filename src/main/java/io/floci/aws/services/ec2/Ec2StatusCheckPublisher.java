package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Container;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.FlociOwnership;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.MinuteMetricsPublisher;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.cloudwatch.metrics.model.VendedResource;
import io.floci.aws.services.ec2.Ec2Service.RunningInstance;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Checks every running instance once a minute, as AWS does, and supplies the results to CloudWatch.
 *
 * <p>AWS asks the instance's network interface for its address. The kernel of the Docker host would answer that for a
 * container of which nothing runs any more, and a command in the container takes arbitrarily long where the instance is
 * only busy. So the check asks Docker whether the container is paused: that is exact, and one call says it of them all.
 */
@ApplicationScoped
public class Ec2StatusCheckPublisher {

    private final Ec2Service ec2;
    private final Ec2InstanceStatusChecks checks;
    private final DockerClient docker;
    private final EmulatorConfig config;
    private final MinuteMetricsPublisher<RunningInstance> publisher;

    @Inject
    public Ec2StatusCheckPublisher(Ec2Service ec2, Ec2InstanceStatusChecks checks, DockerClient docker,
                                   CloudWatchMetricsService metrics, EmulatorConfig config) {
        this.ec2 = ec2;
        this.checks = checks;
        this.docker = docker;
        this.config = config;
        boolean published = config.services().ec2().cloudwatchMetricsEnabled()
                && config.services().cloudwatchmetrics().enabled();
        this.publisher = new MinuteMetricsPublisher<>(metrics, "AWS/EC2", config.services().ec2().enabled(),
                config.services().cloudwatchmetrics().maxStoredDatapoints()) {
            @Override
            protected List<RunningInstance> collectTargets(Instant now) {
                List<RunningInstance> running = check(now);
                return published ? running : List.of();
            }

            @Override
            protected List<MetricDatum> collectDatums(RunningInstance target, long timestampSeconds) {
                return datums(target.instanceId(), timestampSeconds);
            }

            @Override
            protected String accountId(RunningInstance target) {
                return target.accountId();
            }

            @Override
            protected String region(RunningInstance target) {
                return target.region();
            }

            @Override
            protected String targetName(RunningInstance target) {
                return target.instanceId();
            }

            @Override
            protected VendedResource resource(RunningInstance target) {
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

    /** Where Docker does not answer this throws, so that every instance keeps the result of its last check. */
    private List<RunningInstance> check(Instant now) {
        List<RunningInstance> running = ec2.runningInstances();
        List<RunningInstance> checked = running.stream().filter(instance -> instance.containerId() != null).toList();
        if (config.services().ec2().mock()) {
            return running;
        }
        checks.checkBegins();
        Map<String, Set<String>> byState = checked.isEmpty() ? Map.of() : containersByState();
        Set<String> paused = byState.getOrDefault("paused", Set.of());
        Set<String> working = byState.getOrDefault("running", Set.of());
        Set<String> captured = checks.captured(paused, working);
        Set<String> failed = checked.stream()
                .filter(instance -> paused.contains(instance.containerId()) && !captured.contains(instance.containerId()))
                .map(RunningInstance::instanceId).collect(Collectors.toSet());
        boolean oneWorks = checked.stream()
                .anyMatch(instance -> working.contains(instance.containerId()) && !checks.isCaptured(instance.containerId()));
        // Whoever pauses all of them at once, for a snapshot of the machine for example, means none of the instances.
        checks.checked(failed, failed.size() > 1 && !oneWorks, now);
        return running;
    }

    private Map<String, Set<String>> containersByState() {
        return FlociOwnership.listContainers(config, docker, Map.of(ContainerStorageHelper.SERVICE_LABEL, "ec2"))
                .stream().filter(container -> container.getState() != null)
                .collect(Collectors.groupingBy(Container::getState, Collectors.mapping(Container::getId, Collectors.toSet())));
    }

    private List<MetricDatum> datums(String instanceId, long timestamp) {
        List<Dimension> ofInstance = List.of(new Dimension("InstanceId", instanceId));
        double failed = checks.failure(instanceId).isPresent() ? 1 : 0;
        return List.of(MetricDatum.of("StatusCheckFailed", "Count", failed, ofInstance, timestamp),
                MetricDatum.of("StatusCheckFailed_Instance", "Count", failed, ofInstance, timestamp),
                MetricDatum.of("StatusCheckFailed_System", "Count", 0, ofInstance, timestamp));
    }
}
