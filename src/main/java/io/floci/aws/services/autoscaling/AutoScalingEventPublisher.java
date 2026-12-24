package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.LifecycleHook;
import io.floci.aws.services.autoscaling.model.ScalingActivity;
import io.floci.aws.services.ec2.Ec2ResourceType;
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
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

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

    private record Activity(String id, String cause, Instant started) {}

    final class Termination implements Consumer<Instance> {
        private final Group group;
        private final Consumer<AutoScalingLifecycleNotifier.Scaling> listener;
        private final Map<String, CompletableFuture<Activity>> activities = new LinkedHashMap<>();

        private Termination(Group group, List<String> instanceIds,
                            Consumer<AutoScalingLifecycleNotifier.Scaling> listener) {
            this.group = group;
            this.listener = listener;
            instanceIds.forEach(id -> activities.put(id, new CompletableFuture<>()));
        }

        void activity(List<String> instanceIds, ScalingActivity activity) {
            if (activity == null) {
                return;
            }
            Activity captured = new Activity(activity.getActivityId(), activity.getCause(), activity.getStartTime());
            instanceIds.forEach(id -> {
                CompletableFuture<Activity> pendingActivity = activities.get(id);
                if (pendingActivity != null) {
                    pendingActivity.complete(captured);
                }
            });
        }

        @Override
        public void accept(Instance instance) {
            CompletableFuture<Activity> activity = activities.get(instance.getInstanceId());
            if (activity == null) {
                return;
            }
            activity.thenAccept(captured -> {
                try {
                    enqueue(group, instance, false, captured.id(), captured.cause(),
                            captured.started(), clock.instant(), listener);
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

    /**
     * {@code listener} is told, once the event is queued, of an instance that has really started, which is what the
     * group's notification topics are sent; it is null when nobody is told.
     */
    void launched(AutoScalingGroup group, Instance instance, ScalingActivity activity,
                  Consumer<AutoScalingLifecycleNotifier.Scaling> listener) {
        try {
            enqueue(snapshot(group), instance, true, activity.getActivityId(), activity.getCause(),
                    activity.getStartTime(), clock.instant(), listener);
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
     * only after the request succeeded and native teardown established that the container is gone.
     */
    Termination termination(AutoScalingGroup group, List<String> instanceIds,
                            Consumer<AutoScalingLifecycleNotifier.Scaling> listener) {
        try {
            return new Termination(snapshot(group), instanceIds, listener);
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

    private void enqueue(Group group, Instance instance, boolean launch, String activityId,
                         String cause, Instant started, Instant ended,
                         Consumer<AutoScalingLifecycleNotifier.Scaling> listener) {
        if (!group.account().equals(instance.getOwnerId()) || !group.region().equals(instance.getRegion())) {
            throw new IllegalArgumentException("EC2 instance does not belong to the event's account and Region");
        }
        String expectedState = launch ? "running" : "terminated";
        if (instance.getState() == null || !expectedState.equals(instance.getState().getName())) {
            return;
        }
        String instanceId = instance.getInstanceId();
        // A backward wall-clock adjustment cannot put completion before its recorded activity start.
        Instant settled = ended.isBefore(started) ? started : ended;
        Instant completed = settled.truncatedTo(ChronoUnit.SECONDS);
        ObjectNode detail = mapper.createObjectNode();
        // AWS's successful scaling event examples retain InProgress in this member.
        detail.put("StatusCode", "InProgress");
        detail.put("Description", (launch ? "Launching a new EC2 instance: " : "Terminating EC2 instance: ")
                + instanceId);
        detail.put("AutoScalingGroupName", group.name());
        detail.put("ActivityId", activityId);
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
        detail.put("Cause", cause == null ? "" : cause);
        detail.put("Origin", launch ? "EC2" : "AutoScalingGroup");
        detail.put("Destination", launch ? "AutoScalingGroup" : "EC2");
        String instanceArn = AwsArnUtils.Arn.of("ec2", group.region(), group.account(),
                Ec2ResourceType.INSTANCE.prefix() + instanceId).toString();
        offer(new Event(group, instanceArn, launch ? LAUNCH : TERMINATE, detail.toString(), completed), instanceId);
        if (listener != null) {
            tell(listener, new AutoScalingLifecycleNotifier.Scaling(
                    launch ? AutoScalingLifecycleNotifier.LAUNCH : AutoScalingLifecycleNotifier.TERMINATE,
                    activityId, (launch ? "Launching a new EC2 instance: " : "Terminating EC2 instance: ") + instanceId,
                    cause, started, settled, "InProgress", "", 50, instanceId, instance.getSubnetId(),
                    instance.getPlacement() == null ? null : instance.getPlacement().getAvailabilityZone()));
        }
    }

    /** The event is queued already, so whoever listens cannot take it back: a failure there is only logged. */
    private static void tell(Consumer<AutoScalingLifecycleNotifier.Scaling> listener,
                             AutoScalingLifecycleNotifier.Scaling scaling) {
        try {
            listener.accept(scaling);
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "Could not queue the notifications of Auto Scaling event for {0}",
                    scaling.instanceId());
        }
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
