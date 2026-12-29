package io.floci.aws.services.appsync.graphql.datasource;

import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Who a GraphQL operation runs for, whose credentials a data source with {@code useCallerCredentials} is called with:
 * the signer of the request, the role another service sent it as, or nobody IAM knows ({@link #NOBODY}).
 *
 * <p>A resolver runs in a request of the GraphQL sidecar's, not in the one the caller signed, so the signer is taken
 * while that one is served ({@link #signer}) and what is asked as it later runs with its credentials
 * ({@link #call}).
 */
public final class OperationCaller {

    /** An operation authorized by an API key, a token or a Lambda function, none of which is an IAM credential. */
    public static final OperationCaller NOBODY = new OperationCaller(Caller.signer(null), null);

    private final Caller caller;
    private final SignedRequest request;

    private OperationCaller(Caller caller, SignedRequest request) {
        this.caller = caller;
        this.request = request;
    }

    /**
     * The signer of the request {@code context} is of, which {@code authorization} names and which arrived on
     * {@code connection}. What a service asks for it carries the address the request came from: "subsequent FAS
     * requests use the same aws:SourceIP condition key value"
     * (https://docs.aws.amazon.com/IAM/latest/UserGuide/access_forward_access_sessions.html).
     */
    public static OperationCaller signer(String authorization, RequestContext context, RequestConnection connection) {
        return new OperationCaller(Caller.signer(authorization), new SignedRequest(context, context.getAccountId(),
                context.getRegion(), context.getAccessKeyId(), context.getSessionToken(),
                IamConditionContextResolver.forwardedConnectionKeys(
                        IamConditionContextResolver.connectionContext(connection))));
    }

    /** The role {@code roleArn} another service sent the operation as. */
    public static OperationCaller role(String roleArn) {
        return new OperationCaller(Caller.role(roleArn), null);
    }

    boolean isNobody() {
        return this == NOBODY;
    }

    /** What {@code body} gives for the caller, run with the credentials of its request where it signed one. */
    <T> T call(Function<Caller, T> body) {
        return request == null ? body.apply(caller) : request.call(() -> body.apply(caller));
    }

    private record SignedRequest(RequestContext context, String accountId, String region, String accessKeyId,
                                 String sessionToken, Map<String, List<String>> connectionKeys) {

        private <T> T call(Supplier<T> body) {
            return RequestScopes.callAsCaller(accountId, region, accessKeyId, sessionToken,
                    () -> context.callWithForwardedConnectionKeys(connectionKeys, body));
        }
    }
}
