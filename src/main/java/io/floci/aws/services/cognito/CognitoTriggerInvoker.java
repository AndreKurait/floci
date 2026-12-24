package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;

/**
 * Invokes the functions of a user pool's Lambda triggers. Under IAM enforcement a function's own policy has to let
 * {@code cognito-idp.amazonaws.com} invoke it for the user pool ({@code aws:SourceArn}) of its account
 * ({@code aws:SourceAccount}).
 */
final class CognitoTriggerInvoker {

    private final LambdaService lambdaService;
    private final ServiceCallAuthorizer serviceCalls;

    CognitoTriggerInvoker(LambdaService lambdaService, ServiceCallAuthorizer serviceCalls) {
        this.lambdaService = lambdaService;
        this.serviceCalls = serviceCalls;
    }

    /** Throws {@code AccessDeniedException}, as Lambda answers Cognito, for a function Cognito may not invoke. */
    InvokeResult invoke(UserPool pool, String region, String functionArn, byte[] payload, InvocationType type) {
        if (serviceCalls.authorize("cognito-idp", "lambda:InvokeFunction", functionArn, pool.getArn(),
                AwsArnUtils.parse(pool.getArn()).accountId()) != Decision.ALLOW) {
            throw new AwsException("AccessDeniedException", "Amazon Cognito may not invoke the function.", 403);
        }
        return lambdaService.invoke(region, functionArn, payload, type);
    }
}
