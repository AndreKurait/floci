package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;

/**
 * The Lambda functions that rotate secrets. Under IAM enforcement a function's own policy has to let
 * {@code secretsmanager.amazonaws.com} invoke it for the secret ({@code aws:SourceArn}) of its account
 * ({@code aws:SourceAccount}), whoever starts the rotation.
 */
public final class RotationFunctions {

    private final LambdaService lambdaService;
    private final ServiceCallAuthorizer serviceCalls;

    public RotationFunctions(LambdaService lambdaService, ServiceCallAuthorizer serviceCalls) {
        this.lambdaService = lambdaService;
        this.serviceCalls = serviceCalls;
    }

    /**
     * Refuses a function Secrets Manager cannot invoke for the secret: one that does not exist or whose policy does
     * not let it. Any other error of the lookup is Lambda's own.
     */
    void requireInvocable(String functionArn, String secretArn) {
        try {
            lambdaService.getFunctionByArn(functionArn);
        } catch (AwsException e) {
            throw e.getHttpStatus() == 404 ? notInvocable() : e;
        }
        requirePermission(functionArn, secretArn);
    }

    InvokeResult invoke(String functionArn, String secretArn, String region, byte[] payload) {
        requirePermission(functionArn, secretArn);
        return lambdaService.invoke(region, functionArn, payload, InvocationType.RequestResponse);
    }

    private void requirePermission(String functionArn, String secretArn) {
        if (serviceCalls.authorize("secretsmanager", "lambda:InvokeFunction", functionArn, secretArn,
                AwsArnUtils.parse(secretArn).accountId()) != Decision.ALLOW) {
            throw notInvocable();
        }
    }

    /** As AWS reports both: {@code AccessDeniedException} with HTTP 400. */
    private static AwsException notInvocable() {
        return new AwsException("AccessDeniedException",
                "Secrets Manager cannot invoke the specified Lambda function. Ensure that the function policy grants "
                        + "access to the principal " + ServicePrincipals.of("secretsmanager") + ".", 400);
    }
}
