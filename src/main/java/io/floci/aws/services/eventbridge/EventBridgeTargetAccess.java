package io.floci.aws.services.eventbridge;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.firehose.FirehoseKeyAuthorizer;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.kinesis.KinesisKeyAuthorizer;
import io.floci.aws.services.sns.SnsKeyAuthorizer;
import io.floci.aws.services.sqs.SqsKeyAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Whether a rule may deliver to a target EventBridge reaches through the target's execution role, under IAM
 * enforcement: the role is one of the rule's account that trusts EventBridge for the rule, and the request EventBridge
 * sends is one a session of the role may make directly, decided for a session IAM issues for the delivery
 * ({@link ServiceRoleCallAuthorizer#withRoleSessionForPolicyEvaluation}) as that session's own request is: its identity
 * policies, permissions boundary and service control policies, and, for a resource of another account, the resource's
 * own policy too ({@link RoleResourceAccessAuthorizer#requestRefusalAs}). A role of another partition than the rule's
 * is refused. The EventBridge user guide gives the role as the target's {@code RoleArn}, says "This execution role must
 * be in the same account as the event bus", and that "EventBridge now requires all new cross account event bus targets
 * to add IAM roles". A refusal is an {@code AccessDeniedException}, or for a role EventBridge may not assume
 * {@link IamAuthorizedActions.RuleTargets#roleNotAssumed}, neither of which a delivery retries. With enforcement off
 * every delivery is allowed, as before.
 *
 * <p>The guide gives a resource-based policy for a few kinds of target ({@link IamAuthorizedActions#ruleTargets}); a
 * rule reaches a target of any other kind only as its role, so such a target needs one the rule's account has and
 * EventBridge may assume for the rule ({@link #requireRole}), whatever the delivery is then checked for.
 *
 * <p>A Lambda function, SQS queue or SNS topic target may name no role ({@link #requireRoleOrPolicy}): "For Lambda,
 * Amazon SNS, and Amazon SQS resources, EventBridge can use either an IAM execution role or a resource-based policy",
 * and "If no execution role is configured, EventBridge uses resource-based policies on the target resource". The
 * target's own policy then has to allow {@code events.amazonaws.com} for the rule.
 */
@ApplicationScoped
public class EventBridgeTargetAccess {

    private static final Logger LOG = Logger.getLogger(EventBridgeTargetAccess.class);
    /** The principal a target's role trusts and its resource-based policy allows. */
    private static final String EVENTS = IamAuthorizedActions.ruleTargets().principal();

    /** Why EventBridge may not assume the role for the rule, or nothing when it may. */
    @FunctionalInterface
    interface RoleTrust {
        Optional<String> refusal(String roleArn, String ruleArn, String ruleAccount);
    }

    /** Why the role may not make the request a delivery sends, or nothing when it may. */
    @FunctionalInterface
    interface RoleDecision {
        Optional<String> refusal(String roleArn, String ruleArn, String ruleAccount, String targetArn,
                                 String operation, JsonNode request, String region);
    }

    /** Why the role may not perform {@code action} on the target, for an action no API operation has, or nothing. */
    @FunctionalInterface
    interface ActionDecision {
        Optional<String> refusal(String roleArn, String ruleArn, String ruleAccount, String targetArn, String action,
                                 String region);
    }

    /** Why the target's resource-based policy does not allow EventBridge {@code action} for the rule, or nothing. */
    @FunctionalInterface
    interface PolicyDecision {
        Optional<String> refusal(String ruleArn, String ruleAccount, String targetArn, String action);
    }

    /**
     * Why a delivery to the queue, topic or stream {@code targetArn} may not use the key it is encrypted with, through
     * {@code roleArn}, or as EventBridge itself when null, or nothing when it may or the target has no key.
     */
    @FunctionalInterface
    interface TargetKeyDecision {
        Optional<String> refusal(String ruleArn, String ruleAccount, String targetArn, String roleArn);
    }

    private final EmulatorConfig config;
    private final RoleTrust trust;
    private final RoleDecision decision;
    private final ActionDecision actionDecision;
    private final PolicyDecision policyDecision;
    private final TargetKeyDecision targetKeyDecision;

    @Inject
    public EventBridgeTargetAccess(EmulatorConfig config, ServiceRoleAuthorizer serviceRoles,
                                   RoleResourceAccessAuthorizer roleAccess, ServiceRoleCallAuthorizer roleSessions,
                                   ServiceCallAuthorizer serviceCalls, SqsKeyAuthorizer queueKeys,
                                   SnsKeyAuthorizer topicKeys, KinesisKeyAuthorizer streamKeys,
                                   FirehoseKeyAuthorizer deliveryStreamKeys) {
        this(config, roleTrust(Objects.requireNonNull(serviceRoles)),
                iamDecision(Objects.requireNonNull(roleAccess), Objects.requireNonNull(roleSessions)),
                iamActionDecision(roleAccess, roleSessions),
                policyDecision(Objects.requireNonNull(serviceCalls)),
                targetKeyDecision(Objects.requireNonNull(queueKeys), Objects.requireNonNull(topicKeys),
                        Objects.requireNonNull(streamKeys), Objects.requireNonNull(deliveryStreamKeys)));
    }

    private EventBridgeTargetAccess(EmulatorConfig config, RoleTrust trust, RoleDecision decision,
                                    ActionDecision actionDecision, PolicyDecision policyDecision,
                                    TargetKeyDecision targetKeyDecision) {
        this.config = Objects.requireNonNull(config);
        this.trust = trust;
        this.decision = decision;
        this.actionDecision = actionDecision;
        this.policyDecision = policyDecision;
        this.targetKeyDecision = targetKeyDecision;
    }

    /**
     * The decision for an invoker built with no IAM to decide a role or a policy with: under IAM enforcement every
     * delivery it decides is refused, and with enforcement off each is allowed, as with IAM.
     */
    public static EventBridgeTargetAccess withoutIam(EmulatorConfig config) {
        return new EventBridgeTargetAccess(config,
                (roleArn, ruleArn, ruleAccount) -> Optional.of("Nothing decides the trust of the role " + roleArn
                        + " here."),
                (roleArn, ruleArn, ruleAccount, targetArn, operation, request, region) -> Optional.of(
                        "Nothing decides the role " + roleArn + " for " + operation + " here."),
                (roleArn, ruleArn, ruleAccount, targetArn, action, region) -> Optional.of(
                        "Nothing decides the role " + roleArn + " for " + action + " here."),
                (ruleArn, ruleAccount, targetArn, action) -> Optional.of("Nothing decides the policy of " + targetArn
                        + " for " + action + " here."),
                (ruleArn, ruleAccount, targetArn, roleArn) -> Optional.of("Nothing decides the key of " + targetArn
                        + " here."));
    }

    /**
     * Refuses, under IAM enforcement, a delivery to {@code targetArn}, a Lambda function, an SQS queue or an SNS topic,
     * that neither its role nor its own policy allows: through {@code roleArn} when the target names one, as
     * {@link #requireAllowed} decides it for {@code operation} and {@code request}; otherwise as
     * {@code events.amazonaws.com}, which the target's resource-based policy has to allow {@code action} for the rule
     * {@code ruleArn} of {@code ruleAccount}, its {@code aws:SourceArn} and {@code aws:SourceAccount}, on a target of
     * the rule's partition.
     *
     * @throws AwsException {@link IamAuthorizedActions.RuleTargets#roleNotAssumed} when EventBridge may not assume the
     *         role named, {@code AWS.SimpleQueueService.NonExistentQueue} when a queue's own policy does not allow the
     *         delivery, {@code AccessDeniedException} for any other refusal
     */
    public void requireRoleOrPolicy(String ruleArn, String ruleAccount, String targetArn, String roleArn,
                                    String action, String operation, JsonNode request, String region) {
        if (!enforced()) {
            return;
        }
        if (roleArn != null && !roleArn.isBlank()) {
            requireAllowed(ruleArn, ruleAccount, targetArn, roleArn, operation, request, region);
            requireTargetKey(ruleArn, ruleAccount, targetArn, roleArn);
            return;
        }
        if (ruleArn == null || !AwsArnUtils.isArn(ruleArn) || ruleAccount == null || ruleAccount.isBlank()) {
            refuse(ruleArn, targetArn, "No rule names " + targetArn + " as its target.");
        }
        if (!inPartition(targetArn, ruleArn, region)) {
            refuse(ruleArn, targetArn, "The target " + targetArn + " is not of the rule's partition.");
        }
        policyDecision.refusal(ruleArn, ruleAccount, targetArn, action)
                .ifPresent(reason -> refuseByPolicy(ruleArn, targetArn, reason));
        requireTargetKey(ruleArn, ruleAccount, targetArn, null);
    }

    /**
     * Refuses a delivery to a queue or topic encrypted with a KMS key that the role, or EventBridge without one, may
     * not use: the SQS and Amazon SNS developer guides' "Key management" ask the key's policy to allow
     * {@code events.amazonaws.com} the actions a service that sends to an encrypted queue or topic needs. A Kinesis
     * stream's key is the role's to use: the Kinesis Data Streams developer guide has the producer's role allow
     * {@code kms:GenerateDataKey} on it. So is a Firehose stream's: the Firehose developer guide asks it of who calls
     * {@code PutRecord}, with {@code kms:Decrypt}.
     */
    private void requireTargetKey(String ruleArn, String ruleAccount, String targetArn, String roleArn) {
        if (AwsArnUtils.isArnFor(targetArn, "sqs") || AwsArnUtils.isArnFor(targetArn, "sns")
                || AwsArnUtils.isArnFor(targetArn, "kinesis") || AwsArnUtils.isArnFor(targetArn, "firehose")) {
            targetKeyDecision.refusal(ruleArn, ruleAccount, targetArn, roleArn)
                    .ifPresent(reason -> refuse(ruleArn, targetArn, reason));
        }
    }

    /**
     * Refuses, under IAM enforcement, a delivery to the Kinesis or Firehose stream {@code streamArn} through
     * {@code roleArn} when the stream is encrypted with a KMS key the role may not use to put a record.
     *
     * @throws AwsException {@code AccessDeniedException} when the role may not use the stream's key
     */
    public void requireStreamKey(String ruleArn, String ruleAccount, String streamArn, String roleArn) {
        if (enforced()) {
            requireTargetKey(ruleArn, ruleAccount, streamArn, roleArn);
        }
    }

    /**
     * Refuses, under IAM enforcement, a delivery to {@code targetArn}, a target the rule {@code ruleArn} of
     * {@code ruleAccount} reaches only as the role in its {@code RoleArn}, unless {@code roleArn} is a role of that
     * account and of the rule's partition, or of {@code region}'s without a rule, that trusts EventBridge for the rule.
     *
     * @throws AwsException {@link IamAuthorizedActions.RuleTargets#roleNotAssumed} when the target needs a role and
     *         has no such one
     */
    public void requireRole(String ruleArn, String ruleAccount, String targetArn, String roleArn, String region) {
        String service = AwsArnUtils.isArn(targetArn) ? AwsArnUtils.parse(targetArn).service() : null;
        if (enforced() && IamAuthorizedActions.ruleTargets().needRole(service)) {
            requireTrusted(ruleArn, ruleAccount, targetArn, roleArn, region);
        }
    }

    private void requireTrusted(String ruleArn, String ruleAccount, String targetArn, String roleArn, String region) {
        if (roleArn == null || roleArn.isBlank()) {
            refuseRole(ruleArn, targetArn, "The target " + targetArn
                    + " has no RoleArn for EventBridge to deliver with.");
        }
        if (ruleAccount == null || ruleAccount.isBlank()) {
            refuseRole(ruleArn, targetArn, "No rule account to check the role " + roleArn + " against.");
        }
        if (!inPartition(roleArn, ruleArn, region)) {
            refuseRole(ruleArn, targetArn, "The role " + roleArn + " is not of the rule's partition.");
        }
        trust.refusal(roleArn, ruleArn, ruleAccount).ifPresent(reason -> refuseRole(ruleArn, targetArn, reason));
    }

    /**
     * Refuses, under IAM enforcement, a delivery to {@code targetArn} through {@code roleArn} that the role may not make:
     * the request for {@code operation}, as {@code <namespace>:<Operation>}, whose JSON body is {@code request}, sent in
     * {@code region} for the rule {@code ruleArn} of {@code ruleAccount}.
     *
     * @throws AwsException {@link IamAuthorizedActions.RuleTargets#roleNotAssumed} when the role is missing or
     *         untrusted, {@code AccessDeniedException} when it is not allowed
     */
    public void requireAllowed(String ruleArn, String ruleAccount, String targetArn, String roleArn,
                               String operation, JsonNode request, String region) {
        if (!enforced()) {
            return;
        }
        requireTrusted(ruleArn, ruleAccount, targetArn, roleArn, region);
        if (!inPartition(targetArn, ruleArn, region)) {
            refuse(ruleArn, targetArn, "The target " + targetArn + " is not of the rule's partition.");
        }
        decision.refusal(roleArn, ruleArn, ruleAccount, targetArn, operation, request, region)
                .ifPresent(reason -> refuse(ruleArn, targetArn, reason));
    }

    /**
     * Refuses, under IAM enforcement, a call of the API destination {@code destinationArn} for the rule
     * {@code ruleArn} of {@code ruleAccount} that {@code roleArn} may not make. The EventBridge user guide says "If the
     * target is an API destination, the role you specify must include a policy with" {@code Allow} for
     * {@code events:InvokeApiDestination}, an action no API operation has, on the destination.
     *
     * @throws AwsException {@link IamAuthorizedActions.RuleTargets#roleNotAssumed} when the role is missing or
     *         untrusted, {@code AccessDeniedException} when it is not allowed
     */
    public void requireApiDestination(String ruleArn, String ruleAccount, String destinationArn, String roleArn,
                                      String region) {
        if (!enforced()) {
            return;
        }
        requireTrusted(ruleArn, ruleAccount, destinationArn, roleArn, region);
        if (!inPartition(destinationArn, ruleArn, region)) {
            refuse(ruleArn, destinationArn, "The target " + destinationArn + " is not of the rule's partition.");
        }
        actionDecision.refusal(roleArn, ruleArn, ruleAccount, destinationArn, "events:InvokeApiDestination", region)
                .ifPresent(reason -> refuse(ruleArn, destinationArn, reason));
    }

    /**
     * Refuses, under IAM enforcement, a delivery to {@code targetArn}, a resource of an account other than
     * {@code ruleAccount}, that no execution role can make: {@code reason} says why.
     *
     * @throws AwsException {@code AccessDeniedException} when the target is another account's
     */
    public void requireSameAccount(String ruleArn, String ruleAccount, String targetArn, String reason) {
        if (enforced() && AwsArnUtils.isForeignAccount(AwsArnUtils.parse(targetArn), ruleAccount)) {
            refuse(ruleArn, targetArn, reason);
        }
    }

    /** Whether IAM lets EventBridge assume the role, one of the rule's account, for the rule. */
    private static RoleTrust roleTrust(ServiceRoleAuthorizer serviceRoles) {
        return (roleArn, ruleArn, ruleAccount) ->
                serviceRoles.refusal(roleArn, ruleAccount, EVENTS, ruleArn, List.of());
    }

    /**
     * The decision IAM makes: each check the same request made directly by a session of the role needs passes, but the
     * one on the rule's account's resource of the target's name when the target is another account's, which the request
     * table also names for a member taking a name or an ARN and which EventBridge never sends to.
     */
    private static RoleDecision iamDecision(RoleResourceAccessAuthorizer roleAccess,
                                            ServiceRoleCallAuthorizer roleSessions) {
        return (roleArn, ruleArn, ruleAccount, targetArn, operation, request, region) -> {
            Map<String, List<String>> forwarded = forwardKeys(operation, ruleArn, targetArn);
            // Each check is decided as a request of a session of the role IAM issues for it, so the keys only a
            // session carries, such as aws:TokenIssueTime, and its session ARN apply as they do to the role's own
            // request.
            return roleSessions.withRoleSessionForPolicyEvaluation(roleArn, ruleArn, ruleAccount,
                    session -> roleAccess.requestRefusalAs(operation, SentRequest.json(request),
                            AwsRegions.partitionFor(region), region, ruleAccount,
                            // The handler acts on the ARN's account here: a delivery to another account's target sends
                            // to that account's resource, never to the rule's account's resource of the same name.
                            (check, context) -> namesake(check.resource(), targetArn, ruleAccount) ? Optional.empty()
                                    : roleAccess.sessionRefusal(session.caller(), session.principal(), check.action(),
                                            check.resource(), region, withKeys(context, forwarded), request),
                            roleAccess.sessionHeldDecision(session.caller(), session.principal())),
                    Optional.of("No session of the role " + roleArn + " could be issued to decide " + operation
                            + " with."));
        };
    }

    /** The decision IAM makes for an action on the target itself, for a session of the role as {@link #iamDecision}. */
    private static ActionDecision iamActionDecision(RoleResourceAccessAuthorizer roleAccess,
                                                    ServiceRoleCallAuthorizer roleSessions) {
        return (roleArn, ruleArn, ruleAccount, targetArn, action, region) ->
                roleSessions.withRoleSessionForPolicyEvaluation(roleArn, ruleArn, ruleAccount,
                        session -> roleAccess.sessionRefusal(session.caller(), session.principal(), action, targetArn,
                                region, Map.of(), null),
                        Optional.of("No session of the role " + roleArn + " could be issued to decide " + action
                                + " with."));
    }

    /**
     * The keys a rule's forward of an event to the bus {@code targetArn} carries beside the request's own:
     * {@code events:eventBusInvocation}, which the EventBridge user guide gives as true "when a rule sends an event to a
     * target that is an event bus in another account", and as false for a cross-Region target, since "This key is
     * true only when the rule and the target event bus are in the same Region". None for any other delivery.
     */
    static Map<String, List<String>> forwardKeys(String operation, String ruleArn, String targetArn) {
        if (!"events:PutEvents".equals(operation) || !AwsArnUtils.isArnFor(targetArn, "events")
                || !AwsArnUtils.isArn(ruleArn)) {
            return Map.of();
        }
        boolean sameRegion = AwsArnUtils.parse(ruleArn).region().equals(AwsArnUtils.parse(targetArn).region());
        return Map.of("events:eventBusInvocation", List.of(Boolean.toString(sameRegion)));
    }

    private static Map<String, List<String>> withKeys(Map<String, List<String>> context,
                                                      Map<String, List<String>> keys) {
        if (keys.isEmpty()) {
            return context;
        }
        Map<String, List<String>> merged = new HashMap<>(context);
        merged.putAll(keys);
        return merged;
    }

    /**
     * Refuses, under IAM enforcement, sending a rule's undelivered event to its target's dead-letter queue
     * {@code queueArn}, unless the queue's resource-based policy allows {@code events.amazonaws.com}
     * {@code sqs:SendMessage} for the rule {@code ruleArn} of {@code ruleAccount}, its {@code aws:SourceArn} and
     * {@code aws:SourceAccount}, and the queue is of the rule's partition, or of {@code region}'s. An event bus's
     * dead-letter queue is decided the same way with the bus's ARN and account in their place, as the guide's
     * "Event bus dead-letter queue permissions example" has it. The user guide says
     * "To successfully deliver events to the queue, EventBridge must have permission to do so", and "If you specify a
     * DLQ using the API, or use a queue that is in a different AWS account, you must manually create a resource-based
     * policy that grants the required permissions".
     *
     * @throws AwsException {@code AccessDeniedException} when the queue is of another partition or its policy does not
     *                      allow it
     */
    public void requireDeadLetterAllowed(String ruleArn, String ruleAccount, String queueArn, String region) {
        if (!enforced()) {
            return;
        }
        if (ruleArn == null || !AwsArnUtils.isArn(ruleArn) || ruleAccount == null || ruleAccount.isBlank()) {
            refuse(ruleArn, queueArn, "No rule names " + queueArn + " as its dead-letter queue.");
        }
        if (!inPartition(queueArn, ruleArn, region)) {
            refuse(ruleArn, queueArn, "The dead-letter queue " + queueArn + " is not of the rule's partition.");
        }
        policyDecision.refusal(ruleArn, ruleAccount, queueArn, "sqs:SendMessage")
                .ifPresent(reason -> refuse(ruleArn, queueArn, reason));
        requireTargetKey(ruleArn, ruleAccount, queueArn, null);
    }

    /** The decision IAM makes for a target with no role: its resource-based policy allows EventBridge the action. */
    private static PolicyDecision policyDecision(ServiceCallAuthorizer serviceCalls) {
        return (ruleArn, ruleAccount, targetArn, action) ->
                serviceCalls.authorize("events", action, targetArn, ruleArn, ruleAccount) == Decision.ALLOW
                        ? Optional.empty()
                        : Optional.of("The resource-based policy of " + targetArn + " does not allow " + EVENTS
                                + " to perform " + action + " for " + ruleArn + ".");
    }

    /**
     * The decision for a queue's or a topic's key: the key's policy allows EventBridge, or the role's policies and the
     * key's do. A topic's key is decided with no source ARN or account, because the SNS developer guide says
     * {@code aws:SourceArn}, {@code aws:SourceAccount} and {@code aws:SourceOrgID} conditions are not supported on a key
     * policy for EventBridge to an encrypted topic; a queue's key is decided for the rule, as the SQS guide lists
     * CloudWatch Events among the services that send {@code aws:SourceArn}.
     */
    private static TargetKeyDecision targetKeyDecision(SqsKeyAuthorizer queueKeys, SnsKeyAuthorizer topicKeys,
                                                       KinesisKeyAuthorizer streamKeys,
                                                       FirehoseKeyAuthorizer deliveryStreamKeys) {
        return (ruleArn, ruleAccount, targetArn, roleArn) -> {
            if (AwsArnUtils.isArnFor(targetArn, "kinesis") || AwsArnUtils.isArnFor(targetArn, "firehose")) {
                return roleArn == null
                        ? Optional.of("The target " + targetArn + " has no RoleArn to use its key with.")
                        : streamKeys.roleRefusal(roleArn, "PutRecord", targetArn)
                                .or(() -> deliveryStreamKeys.roleRefusal(roleArn, "PutRecord", targetArn));
            }
            if (AwsArnUtils.isArnFor(targetArn, "sns")) {
                return roleArn == null
                        ? topicKeys.serviceRefusal("events", targetArn, null, null)
                        : topicKeys.roleProducerRefusal(roleArn, targetArn);
            }
            return roleArn == null
                    ? queueKeys.serviceRefusal("events", targetArn, ruleArn, ruleAccount)
                    : queueKeys.roleProducerRefusal(roleArn, targetArn);
        };
    }

    /**
     * Whether {@code arn}, a role or a target, is of the partition of the rule {@code ruleArn}, or of {@code region}'s
     * when the delivery names no rule.
     */
    static boolean inPartition(String arn, String ruleArn, String region) {
        if (!AwsArnUtils.isArn(arn)) {
            return false;
        }
        String rulePartition = AwsArnUtils.isArn(ruleArn) ? AwsArnUtils.parse(ruleArn).partition()
                : AwsRegions.partitionFor(region);
        return AwsArnUtils.parse(arn).partition().equals(rulePartition);
    }

    /**
     * Whether {@code resource} is the rule's account's resource of the name of {@code targetArn}, another account's:
     * the same ARN in the rule's account.
     */
    static boolean namesake(String resource, String targetArn, String ruleAccount) {
        if (!AwsArnUtils.isArn(resource) || resource.equals(targetArn)) {
            return false;
        }
        AwsArnUtils.Arn checked = AwsArnUtils.parse(resource);
        AwsArnUtils.Arn target = AwsArnUtils.parse(targetArn);
        return AwsArnUtils.isForeignAccount(target, ruleAccount) && ruleAccount.equals(checked.accountId())
                && checked.partition().equals(target.partition()) && checked.service().equals(target.service())
                && checked.region().equals(target.region()) && checked.resource().equals(target.resource());
    }

    private boolean enforced() {
        return config.services().iam().enforcementEnabled();
    }

    /** Refuses a delivery whose target has no role EventBridge can assume, an error EventBridge names by itself. */
    private static void refuseRole(String ruleArn, String targetArn, String reason) {
        String message = EVENTS + " could not perform sts:AssumeRole: " + reason;
        refuse(ruleArn, targetArn, message,
                new AwsException(IamAuthorizedActions.ruleTargets().roleNotAssumed(), message, 403));
    }

    private static void refuse(String ruleArn, String targetArn, String reason) {
        refuse(ruleArn, targetArn, reason, new AwsException("AccessDeniedException", reason, 403));
    }

    /** SQS answers a sender the queue's policy does not allow as it does for a missing queue. */
    private static void refuseByPolicy(String ruleArn, String targetArn, String reason) {
        refuse(ruleArn, targetArn, reason, AwsArnUtils.isArnFor(targetArn, "sqs")
                ? new AwsException("AWS.SimpleQueueService.NonExistentQueue",
                        "The specified queue does not exist or you do not have access to it.", 400)
                : new AwsException("AccessDeniedException", reason, 403));
    }

    private static void refuse(String ruleArn, String targetArn, String reason, AwsException refusal) {
        LOG.infov("EventBridge rule {0} may not deliver to {1}: {2}", ruleArn, targetArn, reason);
        throw refusal;
    }
}
