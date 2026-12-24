package io.floci.aws.services.iot;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iot.model.IotTopicRule;
import io.floci.aws.services.lambda.LambdaArnUtils;
import io.floci.aws.services.s3.model.PutObjectOptions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Optional;

/**
 * Decides what the actions of a topic rule may do, only under IAM enforcement. An action that names a role calls its
 * service as that role: "AWS IoT assumes this role when implementing a rule", in the AWS IoT Core Developer Guide's
 * page on granting a rule access, whose trust policy names {@code iot.amazonaws.com} with the rule's ARN as
 * {@code aws:SourceArn} and its account as {@code aws:SourceAccount}. A {@code lambda} action names none: the
 * function's policy has to let {@code iot.amazonaws.com} invoke it for the rule.
 */
@ApplicationScoped
public class IotRuleActionAccess {

    private final EmulatorConfig config;
    private final ServiceRoleAuthorizer serviceRoles;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final ServiceCallAuthorizer serviceCalls;

    @Inject
    public IotRuleActionAccess(EmulatorConfig config, ServiceRoleAuthorizer serviceRoles,
                               RoleResourceAccessAuthorizer roleAccess, ServiceCallAuthorizer serviceCalls) {
        this.config = config;
        this.serviceRoles = serviceRoles;
        this.roleAccess = roleAccess;
        this.serviceCalls = serviceCalls;
    }

    /**
     * Refuses {@code request}, the request for {@code operation} as {@code <namespace>:<Operation>} an action of
     * {@code rule} sends in {@code region}, unless {@code roleArn}, the role the action names, is one of the rule's
     * account that trusts AWS IoT for the rule and may make it.
     */
    void requireRole(IotTopicRule rule, String roleArn, String operation, JsonNode request, String region) {
        if (!config.services().iam().enforcementEnabled()) {
            return;
        }
        AwsArnUtils.Arn ruleArn = AwsArnUtils.parse(rule.getRuleArn());
        Optional<String> refusal = serviceRoles.refusal(roleArn, ruleArn.accountId(), ServicePrincipals.of("iot"),
                rule.getRuleArn(), List.of());
        if (refusal.isEmpty()) {
            refusal = roleAccess.requestRefusal(roleArn, operation, SentRequest.json(request), ruleArn.partition(),
                    region, ruleArn.accountId());
        }
        refusal.ifPresent(IotRuleActionAccess::refuse);
    }

    /** The options of an object an action writes as {@code roleArn}, whom S3 asks AWS KMS for the bucket's key as. */
    PutObjectOptions writtenBy(String roleArn) {
        PutObjectOptions options = new PutObjectOptions();
        return config.services().iam().enforcementEnabled() ? options.withCallerRole(roleArn) : options;
    }

    /** Refuses to invoke {@code function} for {@code rule} in {@code region} unless its policy lets AWS IoT. */
    void requireFunction(IotTopicRule rule, String function, String region) {
        if (!config.services().iam().enforcementEnabled()) {
            return;
        }
        AwsArnUtils.Arn ruleArn = AwsArnUtils.parse(rule.getRuleArn());
        String functionArn = LambdaArnUtils.functionArn(function, ruleArn.partition(), region, ruleArn.accountId());
        if (serviceCalls.authorize("iot", "lambda:InvokeFunction", functionArn, rule.getRuleArn(), ruleArn.accountId())
                != Decision.ALLOW) {
            refuse("The policy of " + functionArn + " does not let AWS IoT invoke it for " + rule.getRuleArn() + ".");
        }
    }

    private static void refuse(String reason) {
        throw new AwsException("AccessDeniedException", reason, 403);
    }
}
