package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.lambda.LambdaArnUtils;
import io.floci.aws.services.lambda.LambdaService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.function.Supplier;

/**
 * The calls a stack makes on a Lambda function that is another account's. A template can name one by its ARN, and a
 * function's policy can grant other accounts the operations "Supported API actions" lists
 * (https://docs.aws.amazon.com/lambda/latest/dg/access-control-resource-based.html), those on aliases and provisioned
 * concurrency among them. So each such call first asks whether the stack's service role, or the caller of the
 * operation, may make it ({@link CfnResourceAccess}), which that function's policy has to allow too, and then acts in
 * that function's account, as the same direct call does.
 */
@ApplicationScoped
public class CfnLambdaFunctions {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final LambdaService lambdaService;
    private final CfnResourceAccess access;
    private final RegionResolver regionResolver;

    @Inject
    public CfnLambdaFunctions(LambdaService lambdaService, CfnResourceAccess access, RegionResolver regionResolver) {
        this.lambdaService = lambdaService;
        this.access = access;
        this.regionResolver = regionResolver;
    }

    /** Whether {@code reference}, the name or ARN of a function, names another account's. */
    boolean isAnotherAccounts(String reference) {
        String account = LambdaArnUtils.resolve(reference).account();
        return account != null && !account.equals(regionResolver.getAccountId());
    }

    /** How a call names the function of {@code aliasArn}: by its name, or by its ARN when another account has it. */
    String functionOf(String aliasArn) {
        String functionArn = LambdaArnUtils.unqualifiedArn(aliasArn);
        return isAnotherAccounts(functionArn) ? functionArn : AwsArnUtils.parse(functionArn).resourceAfterType();
    }

    /**
     * Runs {@code call}, which makes the Lambda request {@code operation} on {@code function} with these other
     * {@code members}: as it is on a function of the stack's account.
     *
     * @throws io.floci.aws.core.common.AwsException {@code AccessDenied} when it may not be made on another account's
     */
    <T> T call(String operation, String region, String function, Map<String, Object> members, Supplier<T> call) {
        if (!isAnotherAccounts(function)) {
            return call.get();
        }
        ObjectNode body = MAPPER.valueToTree(members);
        access.require("lambda:" + operation, body.put("FunctionName", function), region);
        return lambdaService.inNamedAccount(region, function, call);
    }

    /** {@link #call} for a request that answers with nothing. */
    void run(String operation, String region, String function, Map<String, Object> members, Runnable call) {
        call(operation, region, function, members, () -> {
            call.run();
            return null;
        });
    }
}
