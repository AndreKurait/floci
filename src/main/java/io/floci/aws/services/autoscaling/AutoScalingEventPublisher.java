package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.LifecycleHook;
import io.floci.aws.services.autoscaling.model.ScalingActivity;
import io.floci.aws.services.ec2.Ec2ResourceType;
import io.floci.aws.services.ec2.TerminationObserver;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.eventbridge.EventBridgeService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

/**
 * Best-effort successful scaling and launch lifecycle action events. Immutable events leave the group's lock through a
 * bounded in-memory queue. Queued events are not persisted or replayed after shutdown.
 */
@ApplicationScoped
public class AutoScalingEventPublisher {

    private static final Logger LOG = Logger.getLogger(AutoScalingEventPublisher.class);
    static final String SOURCE = "aws.autoscaling";
    static final String LAUNCH = "EC2 Instance Launch Successful";
    static final String TERMINATE = "EC2 Instance Terminate Successful";
    static final String LAUNCH_LIFECYCLE_ACTION = "EC2 Instance-launch Lifecycle Action";
    private static final int MAX_PENDING = 4096;

    private record Group(String arn, String name, String region, String account) {}

    /** {@code instanceArn} is null for an event whose only resource is the group. */
    private record Event(Group group, String instanceArn, String type, String detail, Instant time) {}

    final class Termination implements TerminationObserver {
        private final Group group;
        private final BiConsumer<Instance, ScalingActivity> onceEnded;
        private final Map<String, CompletableFuture<ScalingActivity>> activities = new LinkedHashMap<>();
        private final Set<String> ending = ConcurrentHashMap.newKeySet();

        private Termination(Group group, List<String> instanceIds,
                            BiConsumer<Instance, ScalingActivity> onceEnded) {
            this.group = group;
            this.onceEnded = onceEnded;
            instanceIds.forEach(id -> activities.put(id, new CompletableFuture<>()));
        }

        void activity(List<String> instanceIds, ScalingActivity activity) {
            if (activity == null) {
                return;
            }
            instanceIds.forEach(id -> {
                CompletableFuture<ScalingActivity> pendingActivity = activities.get(id);
                if (pendingActivity != null) {
                    pendingActivity.complete(activity);
                }
            });
        }

        @Override
        public void ending(Instance instance) {
            ending.add(instance.getInstanceId());
        }

        /**
         * The instances that EC2 ends, also when its call failed. Each is told of once {@link #activity} names it, and in
         * no later call, as it is ending already.
         */
        List<String> ending() {
            return activities.keySet().stream().filter(ending::contains).toList();
        }

        @Override
        public void accept(Instance instance) {
            CompletableFuture<ScalingActivity> activity = activities.get(instance.getInstanceId());
            if (activity == null) {
                return;
            }
            activity.thenAccept(captured -> {
                try {
                    if (enqueue(group, instance, false, captured) && onceEnded != null) {
                        onceEnded.accept(instance, captured);
                    }
                } catch (RuntimeException failure) {
                    LOG.warnv(failure, "Could not queue Auto Scaling termination event for {0}",
                            instance.getInstanceId());
                }
            });
        }
    }

    private final EventBridgeService eventBridge;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final BlockingQueue<Event> pending = new ArrayBlockingQueue<>(MAX_PENDING);
    private volatile boolean stopping;
    private Thread worker;

    @Inject
    public AutoScalingEventPublisher(EventBridgeService eventBridge, ObjectMapper mapper) {
        // Existing Auto Scaling activity constructors use the system UTC clock.
        this(eventBridge, mapper, Clock.systemUTC());
    }

    public AutoScalingEventPublisher(EventBridgeService eventBridge, ObjectMapper mapper, Clock clock) {
        this.eventBridge = eventBridge;
        this.mapper = mapper;
        this.clock = clock;
    }

    @PostConstruct
    void start() {
        worker = new Thread(this::deliverInOrder, "autoscaling-event-publisher");
        worker.setDaemon(true);
        worker.start();
    }

    @PreDestroy
    void stop() {
        stopping = true;
        if (worker != null) {
            worker.interrupt();
        }
    }

    void launched(AutoScalingGroup group, Instance instance, ScalingActivity activity) {
        try {
            enqueue(snapshot(group), instance, true, activity);
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "Could not queue Auto Scaling launch event for {0}", instance.getInstanceId());
        }
    }

    /**
     * The event Auto Scaling emits when an instance enters {@code Pending:Wait} for a launching lifecycle hook, with or
     * without a notification target. Its only resource is the group.
     */
    void launchLifecycleAction(AutoScalingGroup group, LifecycleHook hook, String instanceId, String token,
                               Instant time) {
        try {
            Group owner = snapshot(group);
            ObjectNode detail = mapper.createObjectNode();
            detail.put("LifecycleActionToken", token);
            detail.put("AutoScalingGroupName", owner.name());
            detail.put("LifecycleHookName", hook.getLifecycleHookName());
            detail.put("EC2InstanceId", instanceId);
            detail.put("LifecycleTransition", hook.getLifecycleTransition());
            if (hook.getNotificationMetadata() != null && !hook.getNotificationMetadata().isEmpty()) {
                detail.put("NotificationMetadata", hook.getNotificationMetadata());
            }
            detail.put("Origin", "EC2");
            detail.put("Destination", "AutoScalingGroup");
            offer(new Event(owner, null, LAUNCH_LIFECYCLE_ACTION, detail.toString(),
                    time.truncatedTo(ChronoUnit.SECONDS)), instanceId);
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "Could not queue Auto Scaling lifecycle action event of hook {0} for {1}",
                    hook.getLifecycleHookName(), instanceId);
        }
    }

    /**
     * Captures ownership before membership or the group is deleted. EC2 invokes this callback
     * only for an instance the request ends, also when it then fails, and once native teardown
     * established that the container is gone; {@code onceEnded}, unless it is null, is told of each
     * such instance once its event is queued.
     */
    Termination termination(AutoScalingGroup group, List<String> instanceIds,
                            BiConsumer<Instance, ScalingActivity> onceEnded) {
        try {
            return new Termination(snapshot(group), instanceIds, onceEnded);
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "Could not capture Auto Scaling event ownership for {0}",
                    group.getAutoScalingGroupName());
            return null;
        }
    }

    private static Group snapshot(AutoScalingGroup group) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(group.getAutoScalingGroupArn());
        if (!"autoscaling".equals(arn.service()) || arn.accountId().isBlank()
                || arn.region().isBlank() || !arn.region().equals(group.getRegion())) {
            throw new IllegalArgumentException("Auto Scaling group has inconsistent event ownership");
        }
        return new Group(group.getAutoScalingGroupArn(), group.getAutoScalingGroupName(),
                arn.region(), arn.accountId());
    }

    /** Whether the instance is in the state the event tells of, which is queued only then. */
    private boolean enqueue(Group group, Instance instance, boolean launch, ScalingActivity activity) {
        if (!group.account().equals(instance.getOwnerId()) || !group.region().equals(instance.getRegion())) {
            throw new IllegalArgumentException("EC2 instance does not belong to the event's account and Region");
        }
        String expectedState = launch ? "running" : "terminated";
        if (instance.getState() == null || !expectedState.equals(instance.getState().getName())) {
            return false;
        }
        String instanceId = instance.getInstanceId();
        // A backward wall-clock adjustment cannot put completion before its recorded activity start.
        Instant started = activity.getStartTime();
        Instant ended = clock.instant();
        Instant completed = (ended.isBefore(started) ? started : ended).truncatedTo(ChronoUnit.SECONDS);
        ObjectNode detail = mapper.createObjectNode();
        // AWS's successful scaling event examples retain InProgress in this member.
        detail.put("StatusCode", "InProgress");
        detail.put("Description", (launch ? "Launching a new EC2 instance: " : "Terminating EC2 instance: ")
                + instanceId);
        detail.put("AutoScalingGroupName", group.name());
        detail.put("ActivityId", activity.getActivityId());
        ObjectNode placement = detail.putObject("Details");
        if (instance.getPlacement() != null && instance.getPlacement().getAvailabilityZone() != null) {
            placement.put("Availability Zone", instance.getPlacement().getAvailabilityZone());
        }
        if (instance.getSubnetId() != null) {
            placement.put("Subnet ID", instance.getSubnetId());
        }
        detail.put("RequestId", UUID.randomUUID().toString());
        detail.put("StatusMessage", "");
        detail.put("EndTime", completed.toString());
        detail.put("EC2InstanceId", instanceId);
        detail.put("StartTime", started.truncatedTo(ChronoUnit.SECONDS).toString());
        detail.put("Cause", activity.getCause() == null ? "" : activity.getCause());
        detail.put("Origin", launch ? "EC2" : "AutoScalingGroup");
        detail.put("Destination", launch ? "AutoScalingGroup" : "EC2");
        String instanceArn = AwsArnUtils.Arn.of("ec2", group.region(), group.account(),
                Ec2ResourceType.INSTANCE.prefix() + instanceId).toString();
        offer(new Event(group, instanceArn, launch ? LAUNCH : TERMINATE, detail.toString(), completed), instanceId);
        return true;
    }

    private void offer(Event event, String instanceId) {
        if (stopping || !pending.offer(event)) {
            LOG.warnv("Dropping Auto Scaling event for {0}: publisher is stopping or its queue is full", instanceId);
        }
    }

    private void deliverInOrder() {
        try {
            while (!stopping) {
                deliver(pending.take());
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            int dropped = pending.size();
            pending.clear();
            if (dropped > 0) {
                LOG.warnv("Dropping {0} queued Auto Scaling event(s): publisher is stopping", dropped);
            }
        }
    }

    private void deliver(Event event) {
        String subject = event.instanceArn() == null ? event.group().arn() : event.instanceArn();
        try {
            Map<String, Object> entry = EventBridgeService.serviceEventEntry(
                    SOURCE, event.type(), event.detail(), event.group().arn());
            if (event.instanceArn() != null) {
                ((ArrayNode) entry.get("Resources")).add(event.instanceArn());
            }
            entry.put("EventBusName", "default");
            entry.put("Account", event.group().account());
            entry.put("Region", event.group().region());
            entry.put("Time", event.time());
            RequestScopes.runAs(event.group().account(), event.group().region(), () -> {
                EventBridgeService.PutEventsResult result =
                        eventBridge.putEvents(List.of(entry), event.group().region());
                if (result.failedCount() > 0) {
                    LOG.warnv("EventBridge rejected Auto Scaling event for {0}", subject);
                }
            });
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "Could not deliver Auto Scaling event for {0}", subject);
        }
    }
}
