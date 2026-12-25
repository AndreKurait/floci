package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.AccessDeniedMessages;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.scheduler.model.Schedule;
import io.floci.aws.services.sns.SnsKeyAuthorizer;
import io.floci.aws.services.sqs.SqsKeyAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@ApplicationScoped
public class SchedulerExecutionRole {

    private final EmulatorConfig config;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final ServiceRoleAuthorizer serviceRoles;
    private final SqsKeyAuthorizer queueKeys;
    private final SnsKeyAuthorizer topicKeys;

    @Inject
    public SchedulerExecutionRole(EmulatorConfig config, RoleResourceAccessAuthorizer roleAccess,
                                  ServiceRoleAuthorizer serviceRoles, SqsKeyAuthorizer queueKeys,
                                  SnsKeyAuthorizer topicKeys) {
        this.config = config;
        this.roleAccess = roleAccess;
        this.serviceRoles = serviceRoles;
        this.queueKeys = queueKeys;
        this.topicKeys = topicKeys;
    }

    /** Why the role cannot be checked: under IAM enforcement a missing authorizer refuses, never allows. */
    private static final String NO_ROLE_AUTHORIZER = "no role authorizer";

    /** Why a queue's key cannot be checked: under IAM enforcement a missing authorizer refuses, never allows. */
    private static final String NO_QUEUE_KEY_AUTHORIZER = "no queue key authorizer";

    /** Why a topic's key cannot be checked: under IAM enforcement a missing authorizer refuses, never allows. */
    private static final String NO_TOPIC_KEY_AUTHORIZER = "no topic key authorizer";

    /** The call {@link #invokeRefusal} checks: a Lambda function's, templated or universal. */
    private static final String LAMBDA_INVOKE = "lambda:Invoke";

    /** Scheduler gives {@code aws:SourceArn} the schedule group's ARN when it assumes the role. */
    Optional<String> assumeRefusal(Schedule schedule) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        if (serviceRoles == null) {
            return Optional.of(NO_ROLE_AUTHORIZER);
        }
        AwsArnUtils.Arn owner = AwsArnUtils.parse(schedule.getArn());
        String groupArn = new AwsArnUtils.Arn(owner.partition(), "scheduler", owner.region(), owner.accountId(),
                SchedulerResourceType.SCHEDULE_GROUP.prefix() + schedule.getGroupName()).toString();
        return serviceRoles.refusal(schedule.getTarget().getRoleArn(), owner.accountId(),
                ServicePrincipals.of("scheduler"), groupArn, List.of());
    }

    /**
     * Why the role may not make {@code request}, the target's call for {@code operation}, or nothing when it may: the
     * same request made directly in the schedule's account and in {@code region}. It is checked in that account and
     * Region, which is where a resource the request names by name is found (a Redshift Serverless workgroup), as the
     * call itself then runs there; the dispatcher's own thread serves no request of the schedule's account.
     */
    Optional<String> refusal(Schedule schedule, String operation, JsonNode request, String region) {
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
                : roleAccess.requestRefusal(roleArn, operation, SentRequest.json(request), owner.partition(), region,
                        owner.accountId())).map(message -> AccessDeniedMessages.withCaller(message,
                        sessionArn(roleArn)));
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
     * {@link #refusal} for a Lambda Invoke of the function {@code request} names by its ARN: Lambda runs the function
     * an ARN names in that ARN's own account and Region ({@code LambdaService#resolveInvokeTarget}), so the call is
     * checked on that function alone. The request-resource table also checks an ARN of another account as the
     * caller's resource of that name, for a handler that might act on that one, which Lambda's Invoke never does.
     */
    private Optional<String> invokeRefusal(String roleArn, String operation, JsonNode request, AwsArnUtils.Arn owner,
                                           String region) {
        String functionArn = JsonNodes.asText(request.path("FunctionName"), null);
        return roleAccess.requestRefusalAs(operation, SentRequest.json(request), owner.partition(), region,
                owner.accountId(), (check, context) -> namesAnotherCopy(check.resource(), functionArn)
                        ? Optional.empty()
                        : roleAccess.refusal(roleArn, check.action(), check.resource(), region, context, request));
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
