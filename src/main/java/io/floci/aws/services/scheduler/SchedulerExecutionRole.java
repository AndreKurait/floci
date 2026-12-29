package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamGlobalConditionKeys;
import io.floci.aws.core.common.IamGlobalConditionKeys.ValueSource;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.VendoredResources;
import io.floci.aws.services.firehose.FirehoseKeyAuthorizer;
import io.floci.aws.services.iam.AccessDeniedMessages;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.scheduler.model.Schedule;
import io.floci.aws.services.sns.SnsKeyAuthorizer;
import io.floci.aws.services.sqs.SqsKeyAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The role a schedule's target is called with. What its trust policy sees of EventBridge Scheduler comes from
 * {@code aws/scheduler-role-trust.json}, which {@code tools/aws/fetch_scheduler_role_trust.py} vendors from the
 * Scheduler User Guide.
 */
@ApplicationScoped
public class SchedulerExecutionRole {

    static final String RESOURCE = "aws/scheduler-role-trust.json";
    private static final JsonNode TRUST = VendoredResources.read(RESOURCE, "Scheduler role trust",
            input -> JacksonConfig.jsonMapper().readTree(input));
    /** What the guide marks as replaceable: in the resource of the source ARN, the schedule group's name. */
    private static final Pattern REPLACEABLE = Pattern.compile("\\$\\{[^}]+}");

    private final EmulatorConfig config;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final ServiceRoleAuthorizer serviceRoles;
    private final SqsKeyAuthorizer queueKeys;
    private final SnsKeyAuthorizer topicKeys;
    private final FirehoseKeyAuthorizer deliveryStreamKeys;
    private final KmsService kms;

    @Inject
    public SchedulerExecutionRole(EmulatorConfig config, RoleResourceAccessAuthorizer roleAccess,
                                  ServiceRoleAuthorizer serviceRoles, SqsKeyAuthorizer queueKeys,
                                  SnsKeyAuthorizer topicKeys, FirehoseKeyAuthorizer deliveryStreamKeys,
                                  KmsService kms) {
        this.config = config;
        this.roleAccess = roleAccess;
        this.serviceRoles = serviceRoles;
        this.queueKeys = queueKeys;
        this.topicKeys = topicKeys;
        this.deliveryStreamKeys = deliveryStreamKeys;
        this.kms = kms;
    }

    /** Why the role cannot be checked: under IAM enforcement a missing authorizer refuses, never allows. */
    private static final String NO_ROLE_AUTHORIZER = "no role authorizer";

    /** Why a queue's key cannot be checked: under IAM enforcement a missing authorizer refuses, never allows. */
    private static final String NO_QUEUE_KEY_AUTHORIZER = "no queue key authorizer";

    /** Why a topic's key cannot be checked: under IAM enforcement a missing authorizer refuses, never allows. */
    private static final String NO_TOPIC_KEY_AUTHORIZER = "no topic key authorizer";

    /** Why a delivery stream's key cannot be checked: under IAM enforcement a missing authorizer refuses. */
    private static final String NO_DELIVERY_STREAM_KEY_AUTHORIZER = "no delivery stream key authorizer";

    /** The call {@link #invokeRefusal} checks: a Lambda function's, templated or universal. */
    private static final String LAMBDA_INVOKE = "lambda:Invoke";

    /**
     * Why Scheduler may not assume the schedule's role: it calls for the schedule's group, whose ARN is the
     * {@code aws:SourceArn} the guide has a trust policy name.
     */
    Optional<String> assumeRefusal(Schedule schedule) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        if (serviceRoles == null) {
            return Optional.of(NO_ROLE_AUTHORIZER);
        }
        AwsArnUtils.Arn owner = AwsArnUtils.parse(schedule.getArn());
        AwsArnUtils.Arn source = AwsArnUtils.parse(given(TRUST.path("conditions"),
                IamGlobalConditionKeys.key(ValueSource.SOURCE_ARN)));
        String groupArn = new AwsArnUtils.Arn(owner.partition(), source.service(), owner.region(), owner.accountId(),
                REPLACEABLE.matcher(source.resource()).replaceAll(Matcher.quoteReplacement(schedule.getGroupName())))
                .toString();
        return serviceRoles.refusal(schedule.getTarget().getRoleArn(), owner.accountId(), given(TRUST, "principal"),
                groupArn, List.of());
    }

    private static String given(JsonNode node, String name) {
        String value = node.path(name).asString("");
        if (value.isEmpty()) {
            throw new IllegalStateException(RESOURCE + " carries no " + name);
        }
        return value;
    }

    /**
     * Why the role may not make {@code request}, the target's call for {@code operation}, or nothing when it may: the
     * same request made directly in the schedule's account and in {@code region}. It is checked in that account and
     * Region, which is where a resource the request names by name is found (a Redshift Serverless workgroup), as the
     * call itself then runs there; the dispatcher's own thread serves no request of the schedule's account.
     */
    Optional<String> refusal(Schedule schedule, String operation, SentRequest request, String region) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        if (roleAccess == null) {
            return Optional.of(NO_ROLE_AUTHORIZER);
        }
        AwsArnUtils.Arn owner = AwsArnUtils.parse(schedule.getArn());
        String roleArn = schedule.getTarget().getRoleArn();
        return RequestScopes.callAs(owner.accountId(), region, () -> LAMBDA_INVOKE.equals(operation)
                ? invokeRefusal(roleArn, operation, request, owner, region)
                : roleAccess.requestRefusal(roleArn, operation, request, owner.partition(), region,
                        owner.accountId())).map(message -> AccessDeniedMessages.withCaller(message,
                        sessionArn(roleArn)));
    }

    /**
     * Why Scheduler could not decrypt the schedule's payload for a delivery, or nothing when it could or the schedule
     * names no customer managed key. The guide's AWS CloudTrail event has the execution role's own session make that
     * request, with the schedule's ARN as its encryption context, so it is decided as the same request the role made
     * directly: it carries no {@code kms:ViaService}, which "only applies for Forward access sessions"
     * (https://docs.aws.amazon.com/kms/latest/developerguide/conditions-kms.html). A key that is disabled or pending
     * deletion decrypts nothing with IAM enforcement off either. One AWS KMS does not hold is refused with enforcement
     * on alone: a schedule stored before its key was checked can name one.
     */
    Optional<UnreadablePayloadException> payloadRefusal(Schedule schedule) {
        String key = schedule.getKmsKeyArn();
        if (key == null) {
            return Optional.empty();
        }
        AwsArnUtils.Arn owner = AwsArnUtils.parse(schedule.getArn());
        Forwarded decryption = ScheduleKeys.decryption();
        ObjectNode request = decryption.request(schedule.getArn(), Map.of()).put("KeyId", key);
        Optional<String> refused = refusal(schedule, decryption.action(), SentRequest.json(request), owner.region());
        if (refused.isPresent()) {
            return refused.map(message -> new UnreadablePayloadException("AccessDeniedException", message));
        }
        return kms.dataKeyRefusal(key, owner.accountId(), owner.region())
                .filter(unusable -> unusable.keyState() != null || config.services().iam().enforcementEnabled())
                .map(unusable -> new UnreadablePayloadException(unusable.error().getErrorCode(),
                        unusable.error().getMessage()));
    }

    /**
     * Why the role may not use the customer managed KMS key of the queue {@code queueArn} names, which SQS encrypts
     * what Scheduler sends it with, or nothing when the queue has no such key or the role may. It is asked after
     * {@link #refusal} allowed the SendMessage request itself, for a target queue and a dead-letter queue alike.
     */
    Optional<String> queueKeyRefusal(Schedule schedule, String queueArn) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        if (queueKeys == null) {
            return Optional.of(NO_QUEUE_KEY_AUTHORIZER);
        }
        return queueKeys.roleProducerRefusal(schedule.getTarget().getRoleArn(), queueArn);
    }

    /**
     * Why the role may not use the customer managed KMS key of the topic {@code topicArn} names, which SNS encrypts
     * what Scheduler publishes to it with, or nothing when the topic has no such key or the role may. It is asked after
     * {@link #refusal} allowed the Publish request itself.
     */
    Optional<String> topicKeyRefusal(Schedule schedule, String topicArn) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        if (topicKeys == null) {
            return Optional.of(NO_TOPIC_KEY_AUTHORIZER);
        }
        return topicKeys.roleProducerRefusal(schedule.getTarget().getRoleArn(), topicArn);
    }

    /**
     * Why the role may not use the customer managed KMS key of the Firehose stream {@code streamArn} names for the
     * record Scheduler puts, or nothing when the stream has no such key or the role may: Firehose's developer guide
     * asks it of who puts a record. It is asked after {@link #refusal} allowed the PutRecord request itself.
     */
    Optional<String> deliveryStreamKeyRefusal(Schedule schedule, String streamArn) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        if (deliveryStreamKeys == null) {
            return Optional.of(NO_DELIVERY_STREAM_KEY_AUTHORIZER);
        }
        return deliveryStreamKeys.roleRefusal(schedule.getTarget().getRoleArn(), "PutRecord", streamArn);
    }

    /**
     * {@link #refusal} for a Lambda Invoke of the function {@code request} names by its ARN: Lambda runs the function
     * an ARN names in that ARN's own account and Region ({@code LambdaService#resolveInvokeTarget}), so the call is
     * checked on that function alone. The request-resource table also checks an ARN of another account as the
     * caller's resource of that name, for a handler that might act on that one, which Lambda's Invoke never does.
     */
    private Optional<String> invokeRefusal(String roleArn, String operation, SentRequest request,
                                           AwsArnUtils.Arn owner, String region) {
        String functionArn = request.value("FunctionName");
        return roleAccess.requestRefusalAs(operation, request, owner.partition(), region, owner.accountId(),
                (check, context) -> namesAnotherCopy(check.resource(), functionArn) ? Optional.empty()
                        : roleAccess.refusal(roleArn, check.action(), check.resource(), region, context,
                                request.body()),
                roleAccess.heldDecision(roleArn));
    }

    /** Whether {@code resource} is the function {@code functionArn} names, but in another account or Region. */
    private static boolean namesAnotherCopy(String resource, String functionArn) {
        if (functionArn == null || !AwsArnUtils.isArn(functionArn) || !AwsArnUtils.isArn(resource)
                || resource.equals(functionArn)) {
            return false;
        }
        AwsArnUtils.Arn checked = AwsArnUtils.parse(resource);
        AwsArnUtils.Arn invoked = AwsArnUtils.parse(functionArn);
        return checked.partition().equals(invoked.partition()) && checked.service().equals(invoked.service())
                && checked.resource().equals(invoked.resource());
    }

    // AWS names the session Scheduler assumes the role in.
    private static String sessionArn(String roleArn) {
        return RoleResourceAccessAuthorizer.sessionArn(roleArn) + "/" + UUID.randomUUID().toString().replace("-", "");
    }
}
