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
 * (https://docs.aws.amazon.com/lambda/latest/dg/access-control-resource-based.html), those on versions, aliases,
 * provisioned concurrency and event invoke configurations among them. So each such call first asks whether the stack's
 * service role, or the caller of the operation, may make it ({@link CfnResourceAccess}), which that function's policy
 * has to allow too, and then acts in that function's account, as the same direct call does.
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
        return !accountOf(LambdaArnUtils.resolve(reference)).equals(regionResolver.getAccountId());
    }

    /**
     * Whether two names or ARNs give one function. A name is of the stack's account; without a Region it is the same as
     * an ARN of any, since Lambda refuses an ARN of another Region than the request's.
     */
    boolean areTheSame(String one, String other) {
        LambdaArnUtils.ResolvedFunctionRef first = LambdaArnUtils.resolve(one);
        LambdaArnUtils.ResolvedFunctionRef second = LambdaArnUtils.resolve(other);
        return first.name().equals(second.name())
                && (first.region() == null || second.region() == null || first.region().equals(second.region()))
                && accountOf(first).equals(accountOf(second));
    }

    private String accountOf(LambdaArnUtils.ResolvedFunctionRef function) {
        return function.account() != null ? function.account() : regionResolver.getAccountId();
    }

    /**
     * How a call names the function of {@code qualifiedArn}, a version's or an alias's: by its name, or by its ARN
     * when another account has it.
     */
    String functionOf(String qualifiedArn) {
        String functionArn = LambdaArnUtils.unqualifiedArn(qualifiedArn);
        return isAnotherAccounts(functionArn) ? functionArn : AwsArnUtils.parse(functionArn).resourceAfterType();
    }

    /**
     * Runs {@code call}, which makes the Lambda request {@code operation} on {@code function} with these other
     * {@code members}: as it is on a function of the stack's account.
     *
     * @throws io.floci.aws.core.common.AwsException {@code AccessDenied} when it may not be made on another account's
     */
    <T> T call(String operation, String region, String function, Map<String, Object> members, Supplier<T> call) {
        require(operation, region, function, members);
        return actingIn(region, function, call);
    }

    /**
     * Requires, for a function of another account, that the stack's service role, or the caller of the operation, may
     * make the Lambda request {@code operation} on it with these other {@code members}. Where a call is made in
     * several steps, this asks for all of them before the first.
     *
     * @throws io.floci.aws.core.common.AwsException {@code AccessDenied} when it may not be made
     */
    void require(String operation, String region, String function, Map<String, Object> members) {
        if (isAnotherAccounts(function)) {
            requireOnAnyFunction(operation, region, function, members);
        }
    }

    /**
     * {@link #require} for a request that changes who may call the function, whichever account has it: the stack's
     * own function is asked for too, as a caller with the right to run the stack alone may not open it to others.
     *
     * @throws io.floci.aws.core.common.AwsException {@code AccessDenied} when it may not be made
     */
    void requireOnAnyFunction(String operation, String region, String function, Map<String, Object> members) {
        ObjectNode body = MAPPER.valueToTree(members);
        access.require("lambda:" + operation, body.put("FunctionName", function), region);
    }

    /** {@link #requireRuntimeVersion(CfnResourceAccess, String, String, String)} of the stack operation. */
    void requireRuntimeVersion(String region, String function, String runtimeVersion) {
        requireRuntimeVersion(access, region, function, runtimeVersion);
    }

    /**
     * Requires {@code lambda:AssociateRuntimeVersion} on the version of the runtime that {@code function} is set to, as
     * PutRuntimeManagementConfig needs it of its caller. One that is set to none needs none.
     *
     * @throws io.floci.aws.core.common.AwsException {@code AccessDenied} when it is not allowed
     */
    static void requireRuntimeVersion(CfnResourceAccess access, String region, String function,
                                      String runtimeVersion) {
        if (runtimeVersion != null) {
            access.requireAction("lambda:AssociateRuntimeVersion", "lambda:PutRuntimeManagementConfig", MAPPER
                    .createObjectNode().put("FunctionName", function).put("RuntimeVersionArn", runtimeVersion), region);
        }
    }

    /** Runs {@code call} in the account {@code function} names, which is the stack's own when it names none. */
    <T> T actingIn(String region, String function, Supplier<T> call) {
        return isAnotherAccounts(function) ? lambdaService.inNamedAccount(region, function, call) : call.get();
    }

    /** {@link #call} for a request that answers with nothing. */
    void run(String operation, String region, String function, Map<String, Object> members, Runnable call) {
        call(operation, region, function, members, () -> {
            call.run();
            return null;
        });
    }
}
