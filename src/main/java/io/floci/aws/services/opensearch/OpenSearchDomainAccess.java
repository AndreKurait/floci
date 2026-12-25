package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CallerCallAuthorizer;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.core.common.RequestHost;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.auth.SigV4HttpRequestAuthenticator;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.services.iam.AccessDeniedMessages;
import io.floci.aws.services.iam.AccessDeniedMessages.PolicyType;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.IamService;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.vertx.core.MultiMap;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.http.HttpServerRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Whether a request may reach a domain, decided before it does, as the OpenSearch Service developer guide places it:
 * the access policy "accepts or rejects requests at the 'edge' of the domain, before they reach OpenSearch itself"
 * (Fine-grained access control). The same check serves the domain's host on Floci's ports and its SigV4 front.
 *
 * <p>With IAM enforcement on, a request is authorized for the {@code es:ESHttp} action of its method on the domain's
 * ARN and the path it asks for. A signed one is its signer's, whose own policies and the domain's access policy decide
 * together ("When policies collide", Identity and Access Management); one with no signature, HTTP basic and bearer
 * tokens among them, is an anonymous caller's, which only the access policy can allow. A domain with no access policy
 * therefore answers a signer its own policies allow and no one else: "By default, all requests are denied". A request
 * whose signature doesn't hold is refused, never taken for an unsigned one. With IAM enforcement off nothing is
 * decided here.
 */
@ApplicationScoped
public class OpenSearchDomainAccess {

    private static final String SERVICE = "es";
    private static final String HTTP_ACTION = "ESHttp";
    private static final String ANONYMOUS = "anonymous";
    private static final String SIGNED = "AWS4-";
    private static final List<String> PRESIGNED = List.of("X-Amz-Algorithm", "X-Amz-Credential", "X-Amz-Signature");
    private static final String ENCODED_SLASH = "%2F";
    private static final String BAD_SIGNATURE = "The request signature we calculated does not match the signature you"
            + " provided. Check your AWS Secret Access Key and signing method. Consult the service documentation for"
            + " details.";

    private final IamEnforcementFilter iamEnforcement;
    private final CallerCallAuthorizer callers;
    private final IamConditionContextResolver conditionKeys;
    private final SigV4HttpRequestAuthenticator authenticator;

    @Inject
    public OpenSearchDomainAccess(IamService iamService, IamEnforcementFilter iamEnforcement,
                                  CallerCallAuthorizer callers, IamConditionContextResolver conditionKeys) {
        this.iamEnforcement = iamEnforcement;
        this.callers = callers;
        this.conditionKeys = conditionKeys;
        this.authenticator = new SigV4HttpRequestAuthenticator(iamService);
    }

    /**
     * What the check reads of a request, taken where the request is served, as the check itself blocks.
     *
     * @param uri        the request's target as sent, which the domain's node is asked for as {@link #nodeUri} has it
     * @param path       the path the client signed
     * @param connection what the request came on; null with IAM enforcement off, where nothing asks
     */
    record Call(String method, String uri, String path, String query, MultiMap headers, MultiMap params, Buffer body,
                RequestConnection connection) {

        /** Whether the request carries a signature, one that holds or not. */
        boolean claimsSignature() {
            String authorization = headers.get(HttpHeaders.AUTHORIZATION);
            return authorization == null || authorization.isBlank()
                    ? PRESIGNED.stream().anyMatch(params::contains)
                    : authorization.stripLeading().regionMatches(true, 0, SIGNED, 0, SIGNED.length());
        }
    }

    /** Whether {@link #refusal} decides anything: IAM enforcement is on. */
    boolean decides() {
        return iamEnforcement.enforces();
    }

    Call call(HttpServerRequest request, Buffer body) {
        // HTTP/2 names the host the client signed in :authority, and no Host header.
        MultiMap headers = MultiMap.caseInsensitiveMultiMap().addAll(request.headers())
                .set(HttpHeaders.HOST, RequestHost.of(request));
        return new Call(request.method().name(), request.uri(), request.path(), request.query(), headers,
                request.params(), body, decides() ? RequestConnection.of(request) : null);
    }

    /** The access key whose signature for {@code es} in {@code region} {@code call} carries, null when none holds. */
    String signer(Call call, String region) {
        return authenticator.authenticate(new SigV4HttpRequestAuthenticator.Request(call.method(), call.path(),
                call.query(), call.headers(), call.params(), Digests.sha256Hex(call.body().getBytes())), SERVICE,
                region);
    }

    /**
     * Why {@code call}, signed by {@code signer} ({@link #signer}), may not reach the domain {@code domainArn}; empty
     * when it may, and always with IAM enforcement off. Read anew for every request, so a policy that changed counts
     * for the next one. A failure inside Floci is thrown, and the request then not served.
     */
    Optional<String> refusal(String domainArn, Call call, String signer) {
        if (!decides()) {
            return Optional.empty();
        }
        if (signer == null && call.claimsSignature()) {
            return Optional.of(BAD_SIGNATURE);
        }
        Optional<String> action = action(call.method());
        Optional<String> path = path(call.uri());
        if (action.isEmpty() || path.isEmpty()) {
            return Optional.of("No access policy can allow this request: its method or its path is not one the domain"
                    + " authorizes");
        }
        AwsArnUtils.Arn domain = AwsArnUtils.parse(domainArn);
        return RequestScopes.callAs(domain.accountId(), domain.region(),
                () -> refusal(domain, action.get(), domainArn + path.get(), call.connection(), signer));
    }

    private Optional<String> refusal(AwsArnUtils.Arn domain, String action, String resource,
                                     RequestConnection connection, String signer) {
        // The guide has the domain's tags decide for its subresources, which carry none of their own.
        Map<String, List<String>> tags = conditionKeys.resourceTags(action, domain.toString());
        Map<String, List<String>> conditions = tags == null ? Map.of() : tags;
        if (signer == null) {
            ResourcePolicyDecision decision = iamEnforcement.anonymousCallerDecision(action, resource, conditions,
                    connection);
            return decision == ResourcePolicyDecision.ALLOW ? Optional.empty()
                    : Optional.of(AccessDeniedMessages.notAuthorizedUnnamed(ANONYMOUS, action,
                            decision == ResourcePolicyDecision.EXPLICIT_DENY
                                    ? PolicyType.RESOURCE_BASED_POLICY.explicitDeny()
                                    : PolicyType.RESOURCE_BASED_POLICY.noAllow(action)));
        }
        if (SigV4RequestValidator.LEGACY_ACCESS_KEY_ID.equals(signer)) {
            return localKeyRefusal(domain, action, resource, connection, conditions);
        }
        // Names the key that was verified, not what a header says besides.
        String verified = AccountResolver.SIGV4_SCHEME + " Credential=" + signer + "/00000000/" + domain.region()
                + "/" + SERVICE + "/aws4_request";
        try {
            return iamEnforcement.signedCallerRefusal(verified, action, resource, conditions, connection)
                    .map(refused -> AccessDeniedMessages.notAuthorizedUnnamed(refused.callerArn(), action,
                            refused.reason()));
        } catch (AwsException e) {
            if (e.getHttpStatus() >= 500) {
                throw e;
            }
            return Optional.of(e.getMessage());
        }
    }

    /**
     * The local {@code test} key acts as the root of the domain's account, as at API Gateway's endpoints: the root's
     * own allow still meets the access policy and the account's service control policies.
     */
    private Optional<String> localKeyRefusal(AwsArnUtils.Arn domain, String action, String resource,
                                             RequestConnection connection, Map<String, List<String>> conditions) {
        String root = AwsArnUtils.Arn.global(domain.partition(), "iam", domain.accountId(),
                IamResourceType.ROOT.prefix()).toString();
        Map<String, List<String>> context = new HashMap<>(conditions);
        IamConditionContextResolver.putConnectionKeys(context, connection, action);
        return callers.authorize(SigV4RequestValidator.LEGACY_ACCESS_KEY_ID, domain.accountId(), root, action, resource,
                domain.partition(), context) == Decision.ALLOW ? Optional.empty()
                : Optional.of(AccessDeniedMessages.notAuthorizedUnnamed(root, action, null));
    }

    /** The action the service authorization reference has for a method, {@code es:ESHttpGet} for GET, if any. */
    static Optional<String> action(String method) {
        String name = HTTP_ACTION + method.substring(0, 1) + method.substring(1).toLowerCase(Locale.ROOT);
        return RequestResources.policyActions(SERVICE).containsKey(name.toLowerCase(Locale.ROOT))
                ? Optional.of(SERVICE + ":" + name) : Optional.empty();
    }

    /**
     * The target the domain's node is asked for when a client sent {@code uri}: with IAM enforcement on, its path
     * without empty segments, so that the node reads the very path {@link #refusal} decided on.
     */
    String nodeUri(String uri) {
        if (!decides()) {
            return uri;
        }
        String path = pathOf(uri);
        return withoutEmptySegments(path) + uri.substring(path.length());
    }

    /**
     * The path of {@code uri} as a policy names it and the domain's node reads it, asked for {@link #nodeUri}:
     * everything before the query, each segment decoded, without empty segments. An escaped slash stays escaped, as
     * the node takes it for part of its segment. Empty when it is no path, or holds an escape that isn't one.
     */
    static Optional<String> path(String uri) {
        String sent = pathOf(uri);
        if (!sent.startsWith("/")) {
            return Optional.empty();
        }
        try {
            // A plus sign is itself in a path.
            return Optional.of(QueryStringDecoder.decodeComponent(withoutEmptySegments(sent)
                    .replace("%2f", ENCODED_SLASH).replace(ENCODED_SLASH, "%252F").replace("+", "%2B")));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private static String pathOf(String uri) {
        int query = uri.indexOf('?');
        return query < 0 ? uri : uri.substring(0, query);
    }

    private static String withoutEmptySegments(String path) {
        return "/" + Arrays.stream(path.split("/")).filter(segment -> !segment.isEmpty())
                .collect(Collectors.joining("/"));
    }

    /** Answers {@code request} as a domain answers one it refuses. */
    static void refuse(HttpServerRequest request, String message) {
        request.response().setStatusCode(403).putHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                .end(Buffer.buffer(JacksonConfig.jsonMapper().writeValueAsBytes(Map.of("Message", message))));
    }
}
