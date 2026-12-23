package io.floci.aws.services.autoscaling;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.LifecycleHook;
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
 */
@ApplicationScoped
public class AutoScalingLifecycleNotifier {

    private static final Logger LOG = Logger.getLogger(AutoScalingLifecycleNotifier.class);
    static final String SERVICE = "AWS Auto Scaling";
    static final String TEST_NOTIFICATION = "autoscaling:TEST_NOTIFICATION";
    private static final int MAX_PENDING = 4096;

    /** What one launching notification needs once it leaves the group's lock. */
    private record Launching(String groupArn, String targetArn, String roleArn, Map<String, String> fields) {}

    /** Why the role cannot be checked: under IAM enforcement a missing authorizer refuses, never allows. */
    private static final String NO_ROLE_AUTHORIZER = "no role authorizer";

    /** Why a queue's key cannot be checked: under IAM enforcement a missing authorizer refuses, never allows. */
    private static final String NO_QUEUE_KEY_AUTHORIZER = "no queue key authorizer";

    /** Why a topic's key cannot be checked: under IAM enforcement a missing authorizer refuses, never allows. */
    private static final String NO_TOPIC_KEY_AUTHORIZER = "no topic key authorizer";

    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private final EmulatorConfig config;
    private final ServiceRoleAuthorizer serviceRoles;
    private final SqsService sqsService;
    private final SnsService snsService;
    private final SqsKeyAuthorizer queueKeys;
    private final SnsKeyAuthorizer topicKeys;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final BlockingQueue<Launching> pending = new ArrayBlockingQueue<>(MAX_PENDING);
    private volatile boolean stopping;
    private Thread worker;

    @Inject
    public AutoScalingLifecycleNotifier(EmulatorConfig config, ServiceRoleAuthorizer serviceRoles,
                                        SqsService sqsService, SnsService snsService, SqsKeyAuthorizer queueKeys,
                                        SnsKeyAuthorizer topicKeys, ObjectMapper mapper) {
        this(config, serviceRoles, sqsService, snsService, queueKeys, topicKeys, mapper, Clock.systemUTC());
    }

    AutoScalingLifecycleNotifier(EmulatorConfig config, ServiceRoleAuthorizer serviceRoles, SqsService sqsService,
                                 SnsService snsService, SqsKeyAuthorizer queueKeys, SnsKeyAuthorizer topicKeys,
                                 ObjectMapper mapper, Clock clock) {
        this.config = config;
        this.serviceRoles = serviceRoles;
        this.sqsService = sqsService;
        this.snsService = snsService;
        this.queueKeys = queueKeys;
        this.topicKeys = topicKeys;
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
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("Service", SERVICE);
        fields.put("Time", TIME.format(clock.instant()));
        fields.put("RequestId", UUID.randomUUID().toString());
        fields.put("Event", TEST_NOTIFICATION);
        fields.put("AccountId", group.accountId());
        fields.put("AutoScalingGroupName", groupName);
        fields.put("AutoScalingGroupARN", groupArn);
        Optional<String> failure = deliver(group, groupArn, targetArn, roleArn, fields);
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
            Map<String, String> fields = new LinkedHashMap<>();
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
            Launching message = new Launching(group.getAutoScalingGroupArn(), hook.getNotificationTargetArn(),
                    hook.getRoleArn(), fields);
            if (stopping || !pending.offer(message)) {
                LOG.warnv("Dropping the launching notification of hook {0} for {1}: the notifier is stopping or its "
                        + "queue is full", hook.getLifecycleHookName(), instanceId);
            }
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "Could not queue the launching notification of hook {0} for {1}",
                    hook.getLifecycleHookName(), instanceId);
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

    private void send(Launching message) {
        String hookName = message.fields().get("LifecycleHookName");
        try {
            Optional<String> failure = deliver(AwsArnUtils.parse(message.groupArn()), message.groupArn(),
                    message.targetArn(), message.roleArn(), message.fields());
            if (failure.isPresent()) {
                LOG.warnv("Could not send the launching notification of hook {0} to {1}: {2}", hookName,
                        message.targetArn(), failure.get());
            }
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "Could not send the launching notification of hook {0} to {1}", hookName,
                    message.targetArn());
        }
    }

    /** Why {@code fields} did not reach {@code targetArn} as {@code roleArn}, or empty once they did. */
    private Optional<String> deliver(AwsArnUtils.Arn group, String groupArn, String targetArn, String roleArn,
                                     Map<String, String> fields) {
        boolean queue = AwsArnUtils.isArnFor(targetArn, "sqs");
        Optional<String> refusal = refusal(group, groupArn, targetArn, roleArn, queue);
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
                    snsService.publish(targetArn, null, text(fields), null, group.region());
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
                                     boolean queue) {
        if (AwsArnUtils.parseIfArnIn(targetArn, queue ? "sqs" : "sns", group.region()).isEmpty()) {
            return Optional.of("The target must be in the Region of the Auto Scaling group.");
        }
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        if (serviceRoles == null) {
            return Optional.of(NO_ROLE_AUTHORIZER);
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
        if (queue) {
            return queueKeys == null ? Optional.of(NO_QUEUE_KEY_AUTHORIZER)
                    : queueKeys.roleProducerRefusal(roleArn, targetArn);
        }
        return topicKeys == null ? Optional.of(NO_TOPIC_KEY_AUTHORIZER)
                : topicKeys.roleProducerRefusal(roleArn, targetArn);
    }

    /** The key-value lines an SNS topic receives. */
    private static String text(Map<String, String> fields) {
        return fields.entrySet().stream().map(field -> field.getKey() + ": " + field.getValue())
                .collect(Collectors.joining("\n"));
    }

    /** The JSON object an SQS queue receives, with the members the key-value lines name. */
    private String json(Map<String, String> fields) {
        ObjectNode message = mapper.createObjectNode();
        fields.forEach(message::put);
        return message.toString();
    }
}
