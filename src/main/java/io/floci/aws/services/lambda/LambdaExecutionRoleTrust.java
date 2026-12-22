package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Optional;

/**
 * Whether Lambda can assume a function's execution role: the role has to be one IAM holds in the function's own
 * account, under the ARN the function names, as a role can be passed only to a service of its own account, and its
 * trust policy must let {@code lambda.amazonaws.com} assume it, read with the function's ARN as {@code aws:SourceArn}
 * and its account as {@code aws:SourceAccount}. Decided under IAM enforcement only; with it off, a role IAM does not
 * hold keeps the credentials Floci gives a function without one.
 */
@ApplicationScoped
public class LambdaExecutionRoleTrust {

    private static final String LAMBDA = ServicePrincipals.of("lambda");

    private final EmulatorConfig config;
    private final IamService iamService;
    private final AssumeRolePolicyEvaluator trust;

    @Inject
    public LambdaExecutionRoleTrust(EmulatorConfig config, IamService iamService, AssumeRolePolicyEvaluator trust) {
        this.config = config;
        this.iamService = iamService;
        this.trust = trust;
    }

    /**
     * Refuses {@code roleArn} for the function {@code functionArn} names when Lambda cannot assume it, because IAM
     * holds no such role in the function's account or its trust policy does not let Lambda assume it, with the error
     * Lambda returns:
     * {@code InvalidParameterValueException} "The role defined for the function cannot be assumed by Lambda."
     * (measured on AWS, CreateFunction).
     */
    public void requireAssumable(String roleArn, String functionArn) {
        if (refuses(roleArn, functionArn)) {
            throw new AwsException("InvalidParameterValueException",
                    "The role defined for the function cannot be assumed by Lambda.", 400);
        }
    }

    /** Whether Lambda cannot assume {@code roleArn} for {@code functionArn}, under IAM enforcement. */
    boolean refuses(String roleArn, String functionArn) {
        if (config == null || !config.services().iam().enforcementEnabled()) {
            return false;
        }
        String function = functionArn == null ? null : LambdaArnUtils.unqualifiedArn(functionArn);
        String functionAccount = function == null ? null : AwsArnUtils.parse(function).accountId();
        Optional<IamRole> role = role(roleArn, functionAccount);
        return role.isEmpty() || !trust.allowsService(role.get(), LAMBDA, function, functionAccount);
    }

    /**
     * The role {@code roleArn} names, at the path it names, when IAM holds it in {@code functionAccountId}: the IAM
     * user guide's "You can only use the PassRole permission to pass an IAM role to a service that shares the same
     * AWS account", so another account's role is none the function can have.
     */
    private Optional<IamRole> role(String roleArn, String functionAccountId) {
        if (roleArn == null || functionAccountId == null || !AwsArnUtils.isArn(roleArn)) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(roleArn);
        if (!"iam".equals(parsed.service()) || !parsed.resource().startsWith("role/")
                || parsed.resourceId().isBlank() || !functionAccountId.equals(parsed.accountId())) {
            return Optional.empty();
        }
        return iamService.findRole(functionAccountId, parsed.resourceId())
                .filter(role -> IamService.roleArnMatches(roleArn, role));
    }
}
