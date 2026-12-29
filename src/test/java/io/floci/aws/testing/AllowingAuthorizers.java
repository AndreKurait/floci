package io.floci.aws.testing;

import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.cloudformation.CloudFormationServiceRole;
import io.floci.aws.services.cognito.verification.CognitoSmsRole;
import io.floci.aws.services.eventbridge.EventBridgeKeyAccess;
import io.floci.aws.services.eventbridge.EventBridgeKeyAccess.KeyUse;
import io.floci.aws.services.eventbridge.EventBusKeyAuthorizer;
import io.floci.aws.services.glue.ConnectionPasswordKey;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer;
import io.floci.aws.services.kinesis.KinesisKeyAuthorizer;
import io.floci.aws.services.kms.CallerKeyRequests;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.scheduler.SchedulerExecutionRole;
import io.floci.aws.services.sqs.SqsKeyAuthorizer;
import org.mockito.Answers;
import org.mockito.Mockito;

/**
 * Authorizers that allow every request, for a test of something other than access. A class that decides access takes
 * its authorizer as a required argument, so such a test passes one of these, never null.
 */
public final class AllowingAuthorizers {

    private AllowingAuthorizers() {
    }

    /**
     * A {@code type} whose decisions are {@link Decision#ALLOW}, whose {@code may…} methods answer true and which
     * otherwise answers as a plain mock does: no refusal, and nothing thrown.
     */
    public static <T> T allowing(Class<T> type) {
        return Mockito.mock(type, call -> {
            Class<?> answer = call.getMethod().getReturnType();
            if (answer == Decision.class) {
                return Decision.ALLOW;
            }
            if (answer == boolean.class && call.getMethod().getName().startsWith("may")) {
                return true;
            }
            return Answers.RETURNS_DEFAULTS.answer(call);
        });
    }

    /** Lets a service deliver to every resource. */
    public static ServiceCallAuthorizer allowServiceCalls() {
        return allowing(ServiceCallAuthorizer.class);
    }

    /** Lets every service assume every role. */
    public static ServiceRoleAuthorizer allowServiceRoles() {
        return allowing(ServiceRoleAuthorizer.class);
    }

    /** Lets CloudFormation assume every role a stack, a stack set or a request of Cloud Control names. */
    public static CloudFormationServiceRole allowStackRoles() {
        return new CloudFormationServiceRole(allowServiceRoles());
    }

    /** Lets every user pool send its SMS messages. */
    public static CognitoSmsRole anySmsRole() {
        return new CognitoSmsRole(allowing(ServiceRoleRequestAuthorizer.class), allowServiceRoles());
    }

    /** Lets every caller encrypt a Glue connection's password with {@code kms}'s keys and every role decrypt it. */
    public static ConnectionPasswordKey anyPasswordKey(KmsService kms) {
        return new ConnectionPasswordKey(allowing(CallerKeyRequests.class),
                allowing(ServiceRoleRequestAuthorizer.class), kms);
    }

    /** Lets Scheduler assume every execution role a schedule names. */
    public static SchedulerExecutionRole allowSchedulerRoles() {
        return allowing(SchedulerExecutionRole.class);
    }

    /** Lets every caller, role and service use a queue's key. */
    public static SqsKeyAuthorizer allowQueueKeys() {
        return allowing(SqsKeyAuthorizer.class);
    }

    /** Lets every caller and role use a stream's key. */
    public static KinesisKeyAuthorizer allowStreamKeys() {
        return allowing(KinesisKeyAuthorizer.class);
    }

    /** Lets every caller use an event bus's key. */
    public static EventBusKeyAuthorizer allowBusKeys() {
        return allowing(EventBusKeyAuthorizer.class);
    }

    /** Lets every caller give an event bus, an archive or a connection any key, by asking nothing. */
    public static EventBridgeKeyAccess anyEventBridgeKey() {
        return Mockito.mock(EventBridgeKeyAccess.class, call -> call.getMethod().getReturnType() == KeyUse.class
                ? KeyUse.UNASKED : Answers.RETURNS_DEFAULTS.answer(call));
    }
}
