package io.floci.aws.services.swf;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

/**
 * Runtime {@link LambdaInvoker}: runs the function through Floci's own Lambda service, which
 * executes it in a container exactly as an {@code Invoke} API call would.
 *
 * <p>Uses {@link InvocationType#RequestResponse} because SWF needs the response body to record
 * as the LambdaFunctionCompleted {@code result} — an {@code Event} invocation would return
 * immediately with nothing to record, the same reason the EventBridge and Scheduler invokers
 * pick {@code Event} for their fire-and-forget targets and this one does not.
 *
 * <p>Under IAM enforcement the call is made as the execution's {@code lambdaRole}, "an IAM role that provides access
 * to Lambda from Amazon SWF": its trust policy has to let {@code swf.amazonaws.com} assume it, where a condition may
 * name the execution's domain, and its policies have to allow {@code lambda:InvokeFunction} on the function.
 */
@ApplicationScoped
public class SwfLambdaInvoker implements LambdaInvoker {

    private static final String PRINCIPAL = ServicePrincipals.of("swf");

    private final LambdaService lambdaService;
    private final ServiceRoleAuthorizer roles;
    private final ServiceRoleRequestAuthorizer roleRequests;

    @Inject
    public SwfLambdaInvoker(LambdaService lambdaService, ServiceRoleAuthorizer roles,
                            ServiceRoleRequestAuthorizer roleRequests) {
        this.lambdaService = lambdaService;
        this.roles = roles;
        this.roleRequests = roleRequests;
    }

    @Override
    public Optional<String> roleRefusal(String role, String domainArn) {
        return roles.refusal(role, AwsArnUtils.parse(domainArn).accountId(), PRINCIPAL, domainArn, List.of());
    }

    @Override
    public LambdaInvocationResult invoke(String role, String domainArn, String functionName, byte[] payload) {
        AwsArnUtils.Arn domain = AwsArnUtils.parse(domainArn);
        ObjectNode request = JsonNodeFactory.instance.objectNode().put("FunctionName", functionName);
        roleRequests.refusal(new ServiceRole(role, domain.accountId(), PRINCIPAL, domainArn), "lambda:Invoke", request,
                domain.accountId(), domain.region()).ifPresent(refusal -> {
                    throw new AwsException("AccessDeniedException", refusal, 403);
                });
        InvokeResult result = RequestScopes.callAsService(domain.accountId(), domain.region(), () ->
                lambdaService.invoke(domain.region(), functionName, payload, InvocationType.RequestResponse));
        byte[] body = result.getPayload();
        return new LambdaInvocationResult(
                body == null ? "" : new String(body, StandardCharsets.UTF_8),
                result.getFunctionError());
    }
}
