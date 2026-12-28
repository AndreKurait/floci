package io.floci.aws.services.autoscaling;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.LifecycleHook;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceLinkedRoles;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer.Permission;
import io.floci.aws.services.sns.SnsKeyAuthorizer;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsKeyAuthorizer;
import io.floci.aws.services.sqs.SqsService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.stream.Collectors;

/**
 * Sends what an Auto Scaling lifecycle hook gives its {@code NotificationTargetARN}, an SNS topic or an SQS queue, as
 * the hook's role: Auto Scaling assumes the role, so the role has to trust {@code autoscaling.amazonaws.com} and be
 * allowed to publish to the target, and the target's KMS key, when it has one, has to allow the role. An SNS topic gets
 * the notification as key-value lines and an SQS queue as a JSON object with the same members, as the PutLifecycleHook
 * API reference describes. A target of another kind, such as a Lambda function, is neither sent to nor refused here.
 *
 * <p>The test notification goes out inside PutLifecycleHook, which it can refuse. The launching notification leaves the
 * group's lock through a bounded in-memory queue and is best effort: a refused or failed delivery is logged, the
 * instance stays in {@code Pending:Wait} until the hook completes or times out, and queued messages are not persisted
 * or replayed after shutdown.
 *
 * <p>It also sends what a group's notification configuration names: the test notification when a topic is put, and
 * the launch, terminate and error events of an instance, to the topics that take that event type. Each is a JSON
 * object with a subject that names the group. Those go as the
 * group's service-linked role, which the guide gives the permission to publish, through the same queue and the same
 * publish path, and a refused or failed delivery is only logged: it never fails or delays the scaling.
 */
@ApplicationScoped
public class AutoScalingLifecycleNotifier {

    private static final Logger LOG = Logger.getLogger(AutoScalingLifecycleNotifier.class);
    static final String SERVICE = "AWS Auto Scaling";
    static final String TEST_NOTIFICATION = "autoscaling:TEST_NOTIFICATION";
    static final String LAUNCH = "autoscaling:EC2_INSTANCE_LAUNCH";
    static final String LAUNCH_ERROR = "autoscaling:EC2_INSTANCE_LAUNCH_ERROR";
    static final String TERMINATE = "autoscaling:EC2_INSTANCE_TERMINATE";
    static final String TERMINATE_ERROR = "autoscaling:EC2_INSTANCE_TERMINATE_ERROR";
    private static final int MAX_PENDING = 4096;
    private static final int MAX_SUBJECT_LENGTH = 100;
    /** What the subject of a notification calls its event. */
    private static final Map<String, String> SUBJECTS = Map.of(LAUNCH, "launch", LAUNCH_ERROR, "launch error",
            TERMINATE, "termination", TERMINATE_ERROR, "termination error", TEST_NOTIFICATION, "test notification");

    /**
     * What one notification needs once it leaves the group's lock. {@code roleArn} is the hook's role, or, for a
     * notification of the group's configuration ({@code serviceLinked}), the group's own service-linked role, which is
     * blank for the account's default one. {@code subject} is null for a hook's.
     */
    private record Pending(String groupArn, String targetArn, String roleArn, boolean serviceLinked,
                           Map<String, Object> fields, String subject, String what) {}

    /**
     * One instance that a group really started or ended, or failed to, as its notification topics are told. Placement
     * is empty for a failure, which has no instance placed.
     */
    record Scaling(String event, String activityId, String description, String cause, Instant started, Instant ended,
                   String statusCode, String statusMessage, int progress, String instanceId, String subnetId,
                   String zone) {}

    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private final EmulatorConfig config;
    private final ServiceRoleAuthorizer serviceRoles;
    private final IamService iam;
    private final SqsService sqsService;
    private final SnsService snsService;
    private final SqsKeyAuthorizer queueKeys;
    private final SnsKeyAuthorizer topicKeys;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final BlockingQueue<Pending> pending = new ArrayBlockingQueue<>(MAX_PENDING);
    private volatile boolean stopping;
    private Thread worker;

    @Inject
    public AutoScalingLifecycleNotifier(EmulatorConfig config, ServiceRoleAuthorizer serviceRoles, IamService iam,
                                        SqsService sqsService, SnsService snsService, SqsKeyAuthorizer queueKeys,
                                        SnsKeyAuthorizer topicKeys, ObjectMapper mapper) {
        this(config, serviceRoles, iam, sqsService, snsService, queueKeys, topicKeys, mapper, Clock.systemUTC());
    }

    AutoScalingLifecycleNotifier(EmulatorConfig config, ServiceRoleAuthorizer serviceRoles, IamService iam,
                                 SqsService sqsService, SnsService snsService, SqsKeyAuthorizer queueKeys,
                                 SnsKeyAuthorizer topicKeys, ObjectMapper mapper, Clock clock) {
        this.config = config;
        this.serviceRoles = Objects.requireNonNull(serviceRoles, "serviceRoles");
        this.iam = iam;
        this.sqsService = sqsService;
        this.snsService = snsService;
        this.queueKeys = Objects.requireNonNull(queueKeys, "queueKeys");
        this.topicKeys = Objects.requireNonNull(topicKeys, "topicKeys");
        this.mapper = mapper;
        this.clock = clock;
    }

    /** Whether {@code arn} names a target that gets notifications: an SNS topic or an SQS queue. */
    static boolean delivers(String arn) {
        return AwsArnUtils.isArnFor(arn, "sns") || AwsArnUtils.isArnFor(arn, "sqs");
    }

    /**
     * Publishes the test notification that Auto Scaling sends when a hook is put with a target, before the hook is
     * stored.
     *
     * @throws AwsException {@code ValidationError} when the role or the key refuses it or the target does not take it
     */
    void testNotification(String groupArn, String groupName, String targetArn, String roleArn) {
        AwsArnUtils.Arn group = AwsArnUtils.parse(groupArn);
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("Service", SERVICE);
        fields.put("Time", TIME.format(clock.instant()));
        fields.put("RequestId", UUID.randomUUID().toString());
        fields.put("Event", TEST_NOTIFICATION);
        fields.put("AccountId", group.accountId());
        fields.put("AutoScalingGroupName", groupName);
        fields.put("AutoScalingGroupARN", groupArn);
        Optional<String> failure = deliver(group, groupArn, targetArn, roleArn, fields, null, true);
        if (failure.isPresent()) {
            throw new AwsException("ValidationError", "Unable to publish test notification to the target " + targetArn
                    + ". Please check your target and role configuration. " + failure.get(), 400);
        }
    }

    @PostConstruct
    void start() {
        worker = new Thread(this::deliverInOrder, "autoscaling-lifecycle-notifier");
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
     * Queues the notification Auto Scaling sends to the hook's target when {@code instanceId} enters
     * {@code Pending:Wait} for a launching hook. Never blocks and never fails the launch: the caller holds the group's
     * lock.
     */
    void launching(AutoScalingGroup group, LifecycleHook hook, String instanceId, String token, Instant time) {
        if (!delivers(hook.getNotificationTargetArn())) {
            return;
        }
        try {
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("Service", SERVICE);
            fields.put("Time", TIME.format(time));
            fields.put("RequestId", UUID.randomUUID().toString());
            fields.put("Origin", "EC2");
            fields.put("Destination", "AutoScalingGroup");
            fields.put("LifecycleActionToken", token);
            fields.put("AccountId", AwsArnUtils.parse(group.getAutoScalingGroupArn()).accountId());
            fields.put("AutoScalingGroupName", group.getAutoScalingGroupName());
            fields.put("LifecycleHookName", hook.getLifecycleHookName());
            fields.put("EC2InstanceId", instanceId);
            fields.put("LifecycleTransition", hook.getLifecycleTransition());
            if (hook.getNotificationMetadata() != null && !hook.getNotificationMetadata().isEmpty()) {
                fields.put("NotificationMetadata", hook.getNotificationMetadata());
            }
            offer(new Pending(group.getAutoScalingGroupArn(), hook.getNotificationTargetArn(), hook.getRoleArn(),
                    false, fields, null, "the launching notification of hook " + hook.getLifecycleHookName()));
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "Could not queue the launching notification of hook {0} for {1}",
                    hook.getLifecycleHookName(), instanceId);
        }
    }

    /**
     * Queues the test notification a group sends to {@code topicArn} when the topic is put into its configuration,
     * as the group's service-linked role. Never blocks and never fails the put.
     */
    void testTopic(String groupArn, String groupName, String serviceRoleArn, String topicArn) {
        try {
            AwsArnUtils.Arn group = AwsArnUtils.parse(groupArn);
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("Service", SERVICE);
            fields.put("Time", TIME.format(clock.instant()));
            fields.put("RequestId", UUID.randomUUID().toString());
            fields.put("Event", TEST_NOTIFICATION);
            fields.put("AccountId", group.accountId());
            fields.put("AutoScalingGroupName", groupName);
            fields.put("AutoScalingGroupARN", groupArn);
            offer(new Pending(groupArn, topicArn, serviceRoleArn, true, fields,
                    subject(TEST_NOTIFICATION, groupName), "the test notification"));
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "Could not queue the test notification of {0} for {1}", groupName, topicArn);
        }
    }

    /**
     * Queues what the group sends to each of {@code topicArns}, the topics its configuration names for the event,
     * once {@code scaling} has happened: one message per topic, as the group's service-linked role. Never blocks and
     * never fails the scaling.
     */
    void scaling(String groupArn, String groupName, String serviceRoleArn, List<String> topicArns, Scaling scaling) {
        if (topicArns.isEmpty()) {
            return;
        }
        try {
            Map<String, Object> fields = scalingFields(groupArn, groupName, scaling);
            String subject = subject(scaling.event(), groupName);
            for (String topicArn : topicArns) {
                offer(new Pending(groupArn, topicArn, serviceRoleArn, true, fields, subject,
                        "the " + scaling.event() + " notification of " + scaling.instanceId()));
            }
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "Could not queue the {0} notification of {1}", scaling.event(), groupName);
        }
    }

    /** The message of the guide's example, in its order: the event, the group, then the activity and the instance. */
    private Map<String, Object> scalingFields(String groupArn, String groupName, Scaling scaling) {
        boolean launching = LAUNCH.equals(scaling.event()) || LAUNCH_ERROR.equals(scaling.event());
        ObjectNode details = mapper.createObjectNode();
        if (scaling.subnetId() != null) {
            details.put("Subnet ID", scaling.subnetId());
        }
        if (scaling.zone() != null) {
            details.put("Availability Zone", scaling.zone());
        }
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("Service", SERVICE);
        fields.put("Time", TIME.format(scaling.ended()));
        fields.put("RequestId", scaling.activityId());
        fields.put("Event", scaling.event());
        fields.put("AccountId", AwsArnUtils.parse(groupArn).accountId());
        fields.put("AutoScalingGroupName", groupName);
        fields.put("AutoScalingGroupARN", groupArn);
        fields.put("ActivityId", scaling.activityId());
        fields.put("Description", scaling.description());
        fields.put("Cause", scaling.cause() == null ? "" : scaling.cause());
        fields.put("StartTime", TIME.format(scaling.started()));
        fields.put("EndTime", TIME.format(scaling.ended()));
        fields.put("StatusCode", scaling.statusCode());
        fields.put("StatusMessage", scaling.statusMessage() == null ? "" : scaling.statusMessage());
        fields.put("Progress", scaling.progress());
        fields.put("EC2InstanceId", scaling.instanceId() == null ? "" : scaling.instanceId());
        fields.put("Details", details);
        fields.put("Origin", launching ? "EC2" : "AutoScalingGroup");
        fields.put("Destination", launching ? "AutoScalingGroup" : "EC2");
        return fields;
    }

    private static String subject(String event, String groupName) {
        String subject = "Auto Scaling: " + SUBJECTS.get(event) + " for group \"" + groupName + "\"";
        return subject.length() > MAX_SUBJECT_LENGTH ? subject.substring(0, MAX_SUBJECT_LENGTH) : subject;
    }

    /**
     * Whether a group's configuration cannot name {@code topicArn}: it is no topic there is, or, under IAM
     * enforcement, one the group's service-linked role may not publish to.
     */
    boolean refusesTopic(String groupArn, String serviceRoleArn, String topicArn) {
        if (!AwsArnUtils.isArnFor(topicArn, "sns")
                || !snsService.topicExists(topicArn, AwsArnUtils.parse(topicArn).region())) {
            return true;
        }
        if (!config.services().iam().enforcementEnabled()) {
            return false;
        }
        AwsArnUtils.Arn group = AwsArnUtils.parse(groupArn);
        return serviceRoles.refusal(serviceLinkedRole(group, serviceRoleArn), group.accountId(),
                ServicePrincipals.of("autoscaling"), groupArn, List.of(new Permission("sns:Publish", topicArn)))
                .isPresent();
    }

    private void offer(Pending message) {
        if (stopping || !pending.offer(message)) {
            LOG.warnv("Dropping {0}: the notifier is stopping or its queue is full", message.what());
        }
    }

    private void deliverInOrder() {
        try {
            while (!stopping) {
                send(pending.take());
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            int dropped = pending.size();
            pending.clear();
            if (dropped > 0) {
                LOG.warnv("Dropping {0} queued Auto Scaling lifecycle notification(s): the notifier is stopping",
                        dropped);
            }
        }
    }

    private void send(Pending message) {
        try {
            AwsArnUtils.Arn group = AwsArnUtils.parse(message.groupArn());
            String role = message.serviceLinked() ? serviceLinkedRole(group, message.roleArn()) : message.roleArn();
            Optional<String> failure = deliver(group, message.groupArn(), message.targetArn(), role,
                    message.fields(), message.subject(), !message.serviceLinked());
            if (failure.isPresent()) {
                LOG.warnv("Could not send {0} to {1}: {2}", message.what(), message.targetArn(), failure.get());
            }
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "Could not send {0} to {1}", message.what(), message.targetArn());
        }
    }

    /**
     * The role a group's own notifications go out as: the group's service-linked role, or, when it names none or names
     * the account's default one, that one, which Auto Scaling makes when it is first needed. No role is looked for
     * while IAM enforcement is off, which checks none.
     */
    private String serviceLinkedRole(AwsArnUtils.Arn group, String groupRole) {
        if (!config.services().iam().enforcementEnabled()) {
            return groupRole;
        }
        String principal = ServicePrincipals.of("autoscaling");
        boolean standard = groupRole == null || groupRole.isBlank() || ServiceLinkedRoles.roleName(principal)
                .filter(name -> groupRole.endsWith("/" + name)).isPresent();
        if (!standard) {
            return groupRole;
        }
        return RequestScopes.callAsService(group.accountId(), group.region(),
                () -> iam.ensureServiceLinkedRole(principal, null, null).getArn());
    }

    /**
     * Why {@code fields} did not reach {@code targetArn} as {@code roleArn}, or empty once they did. A hook's target is
     * in the group's Region and goes there; the guide names no Region for a topic of the group's configuration, so
     * that one is published to where its ARN says it is.
     */
    private Optional<String> deliver(AwsArnUtils.Arn group, String groupArn, String targetArn, String roleArn,
                                     Map<String, Object> fields, String subject, boolean hook) {
        boolean queue = AwsArnUtils.isArnFor(targetArn, "sqs");
        Optional<String> refusal = refusal(group, groupArn, targetArn, roleArn, queue, hook);
        if (refusal.isPresent()) {
            return refusal;
        }
        // Auto Scaling sends as the service, not as whoever put the hook, so no caller's credentials reach the target.
        return RequestScopes.callAsService(group.accountId(), group.region(), () -> {
            try {
                if (queue) {
                    sqsService.sendMessage(AwsArnUtils.arnToQueueUrl(targetArn, config.baseUrl()), json(fields), null,
                            group.region());
                } else {
                    snsService.publish(targetArn, null, subject == null ? text(fields) : json(fields), subject,
                            hook ? group.region() : AwsArnUtils.parse(targetArn).region());
                }
                return Optional.empty();
            } catch (RuntimeException failure) {
                // Whatever the target answers, the notification did not arrive: that is the reason to give.
                return Optional.of(failure.getMessage() == null ? failure.toString() : failure.getMessage());
            }
        });
    }

    /**
     * Why the hook's role may not send to {@code targetArn}, or empty when it may: the target has to be in the group's
     * Region, and under IAM enforcement the role has to belong to the group's account, trust Auto Scaling for the group
     * and be allowed to send to the target, and the target's key has to allow the role.
     */
    private Optional<String> refusal(AwsArnUtils.Arn group, String groupArn, String targetArn, String roleArn,
                                     boolean queue, boolean hook) {
        if (hook && AwsArnUtils.parseIfArnIn(targetArn, queue ? "sqs" : "sns", group.region()).isEmpty()) {
            return Optional.of("The target must be in the Region of the Auto Scaling group.");
        }
        if (!hook && !AwsArnUtils.isArnFor(targetArn, "sns")) {
            return Optional.of("The target is not an SNS topic.");
        }
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        if (roleArn == null || roleArn.isBlank()) {
            return Optional.of("A role is required to send to the target.");
        }
        List<Permission> permissions = queue
                ? List.of(new Permission("sqs:SendMessage", targetArn), new Permission("sqs:GetQueueUrl", targetArn))
                : List.of(new Permission("sns:Publish", targetArn));
        Optional<String> roleRefusal = serviceRoles.refusal(roleArn, group.accountId(),
                ServicePrincipals.of("autoscaling"), groupArn, permissions);
        if (roleRefusal.isPresent()) {
            return roleRefusal;
        }
        return queue ? queueKeys.roleProducerRefusal(roleArn, targetArn)
                : topicKeys.roleProducerRefusal(roleArn, targetArn);
    }

    /** The key-value lines an SNS topic receives from a hook. */
    private static String text(Map<String, Object> fields) {
        return fields.entrySet().stream().map(field -> field.getKey() + ": " + field.getValue())
                .collect(Collectors.joining("\n"));
    }

    /** The JSON object an SQS queue receives from a hook, and a topic of the group's configuration from the group. */
    private String json(Map<String, Object> fields) {
        return mapper.valueToTree(fields).toString();
    }
}
