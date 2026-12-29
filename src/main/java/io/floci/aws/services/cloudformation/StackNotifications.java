package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.cloudformation.GetStackOutputRoleAuthorizer.ExecutionIdentity;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.sns.SnsKeyAuthorizer;
import io.floci.aws.services.sns.SnsService;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Publishes the events of a stack to the Amazon SNS topics of its {@code NotificationARNs}, in the
 * {@code Key='value'} lines CloudFormation writes.
 *
 * <p>A publish is checked as the operation's own request would be: for the stack's service role or, without one, the
 * operation's caller, with the topic's policy and the key of an encrypted topic. AWS does not document who publishes;
 * an event that may not be published stays in the log, and the operation goes on.
 *
 * <p>One daemon worker publishes in the order the events are given, since an event can be recorded under the stack's
 * lock and a publish calls the topic's subscribers. What it has not published when Floci stops is dropped.
 */
@ApplicationScoped
public class StackNotifications {

    private static final Logger LOG = Logger.getLogger(StackNotifications.class);
    static final String SUBJECT = "AWS CloudFormation Notification";
    /** What a line has where AWS has no value for it. */
    private static final String NONE = "null";

    private final SnsService snsService;
    private final CfnResourceAccess access;
    private final SnsKeyAuthorizer topicKeys;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("cloudformation-notifications").factory());

    @Inject
    public StackNotifications(SnsService snsService, CfnResourceAccess access, SnsKeyAuthorizer topicKeys) {
        this.snsService = snsService;
        this.access = access;
        this.topicKeys = topicKeys;
    }

    @PreDestroy
    void stop() {
        int dropped = worker.shutdownNow().size();
        if (dropped > 0) {
            LOG.warnv("Dropping {0} stack event(s) not yet published to Amazon SNS: Floci is stopping", dropped);
        }
    }

    /**
     * Publishes {@code event} to each of {@code topics} and returns at once.
     *
     * @param ofTheStack whether the event is the stack's own and not one of a resource
     * @param identity who the operation is run as
     */
    void send(List<String> topics, Stack stack, StackEvent event, boolean ofTheStack, String accountId,
              ExecutionIdentity identity) {
        String message = message(event, accountId, ofTheStack ? principalId(identity, accountId) : null);
        String statusBefore = ofTheStack ? stack.getStatus() : event.getResourceStatus();
        try {
            worker.execute(() -> publish(topics, stack, event, message, statusBefore, accountId, identity));
        } catch (RejectedExecutionException stopped) {
            LOG.warnv("Event {0} of stack {1} is not published to Amazon SNS: Floci is stopping", event.getEventId(),
                    event.getStackName());
        }
    }

    private void publish(List<String> topics, Stack stack, StackEvent event, String message, String statusBefore,
                         String accountId, ExecutionIdentity identity) {
        try {
            // A subscriber that describes the stack finds the status it is told.
            CloudFormationEventPublisher.awaitStatusWrite(stack, statusBefore, event.getResourceStatus());
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            LOG.warnv("Event {0} of stack {1} is not published to Amazon SNS: Floci is stopping", event.getEventId(),
                    event.getStackName());
            return;
        }
        RequestScopes.runAs(accountId, stack.getRegion(), () -> CloudFormationExecutionScope.run(identity,
                () -> topics.forEach(topic -> publish(topic, message, event))));
    }

    private void publish(String topic, String message, StackEvent event) {
        try {
            String region = AwsArnUtils.parse(topic).region();
            access.require("sns:Publish", JacksonConfig.jsonMapper().createObjectNode().put("TopicArn", topic), region);
            access.requester(region).ifPresent(caller -> topicKeys.requireProducer(caller, topic));
            snsService.publish(topic, null, message, SUBJECT, region);
        } catch (RuntimeException e) {
            LOG.warnv("Event {0} of stack {1} is not published to {2}: {3}", event.getEventId(), event.getStackName(),
                    topic, e.getMessage());
        }
    }

    private static String principalId(ExecutionIdentity identity, String accountId) {
        String userId = identity == null || identity.caller() == null ? null : identity.caller().userId();
        return userId == null ? accountId : userId;
    }

    /** The lines in CloudFormation's order, the physical ID once there is one and who acts for the stack's own. */
    private static String message(StackEvent event, String accountId, String principalId) {
        StringBuilder lines = new StringBuilder();
        line(lines, "StackId", event.getStackId());
        line(lines, "Timestamp", time(event.getTimestamp()));
        line(lines, "EventId", event.getEventId());
        line(lines, "LogicalResourceId", event.getLogicalResourceId());
        line(lines, "Namespace", accountId);
        if (event.getPhysicalResourceId() != null && !event.getPhysicalResourceId().isEmpty()) {
            line(lines, "PhysicalResourceId", event.getPhysicalResourceId());
        }
        if (principalId != null) {
            line(lines, "PrincipalId", principalId);
        }
        line(lines, "ResourceProperties", NONE);
        line(lines, "ResourceStatus", event.getResourceStatus());
        line(lines, "ResourceStatusReason", Objects.requireNonNullElse(event.getResourceStatusReason(), ""));
        line(lines, "DetailedStatus", Objects.requireNonNullElse(event.getDetailedStatus(), ""));
        line(lines, "ResourceType", event.getResourceType());
        line(lines, "StackName", event.getStackName());
        line(lines, "ClientRequestToken", Objects.requireNonNullElse(event.getClientRequestToken(), NONE));
        return lines.toString();
    }

    private static void line(StringBuilder lines, String key, String value) {
        lines.append(key).append("='").append(value).append("'\n");
    }

    private static String time(Instant at) {
        return at.truncatedTo(ChronoUnit.MILLIS).toString();
    }
}
