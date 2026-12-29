package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestChecks;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.HeldDecision;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.logging.Logger;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Decides the call an API Gateway integration makes to its backend. An integration without credentials calls as
 * the API Gateway service, so the target's resource policy decides alone. One with a role calls as that role: it
 * has to be in the API's account and trust API Gateway, and its policies and the target's decide together. One that
 * passes the caller through, on a method whose signature was verified, calls as that caller: the endpoint that verified
 * it has the same checks asked of the caller ({@link #serviceRequestRefusalAs}).
 *
 * <p>Only active with IAM enforcement on.
 */
@ApplicationScoped
public class ApiGatewayIntegrationAuthorizer {

    private static final Logger LOG = Logger.getLogger(ApiGatewayIntegrationAuthorizer.class);
    static final String SERVICE = "apigateway";

    private final EmulatorConfig config;
    private final ServiceCallAuthorizer serviceCalls;
    private final ServiceRoleAuthorizer serviceRoles;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final ServiceRoleCallAuthorizer roleCalls;
    private final ResolvedServiceCatalog catalog;
    private final RegionResolver regionResolver;

    public ApiGatewayIntegrationAuthorizer(EmulatorConfig config, ServiceCallAuthorizer serviceCalls,
                                           ServiceRoleAuthorizer serviceRoles,
                                           RoleResourceAccessAuthorizer roleAccess, ResolvedServiceCatalog catalog,
                                           RegionResolver regionResolver) {
        this(config, serviceCalls, serviceRoles, roleAccess, null, catalog, regionResolver);
    }

    @Inject
    public ApiGatewayIntegrationAuthorizer(EmulatorConfig config, ServiceCallAuthorizer serviceCalls,
                                           ServiceRoleAuthorizer serviceRoles,
                                           RoleResourceAccessAuthorizer roleAccess,
                                           ServiceRoleCallAuthorizer roleCalls, ResolvedServiceCatalog catalog,
                                           RegionResolver regionResolver) {
        this.config = config;
        this.serviceCalls = serviceCalls;
        this.serviceRoles = serviceRoles;
        this.roleAccess = roleAccess;
        this.roleCalls = roleCalls;
        this.catalog = catalog;
        this.regionResolver = regionResolver;
    }

    /** Whether backend IAM policy evaluation is enabled for this emulator. */
    public boolean enforcementEnabled() {
        return config.services().iam().enforcementEnabled();
    }

    /** Whether role calls already evaluate a registered, subsequently revoked execution-role session. */
    public boolean evaluatesRegisteredRoleSessions() {
        return roleCalls != null;
    }

    /** Only an execution-role ARN can reuse an already evaluated role session. */
    public boolean evaluatesRegisteredRoleSessions(String credentials) {
        return evaluatesRegisteredRoleSessions() && AwsArnUtils.isArnFor(credentials, "iam")
                && AwsArnUtils.parse(credentials).resource().startsWith(IamResourceType.ROLE.prefix());
    }

    /**
     * Whether an integration, or a Lambda authorizer, may invoke {@code functionArn}, a function, version or alias:
     * Lambda's {@code Invoke} of it, decided as {@link #serviceCallRefusal} decides any service's request. The
     * request is read in the function's account, where Lambda runs it, which may be another than the API's. A function
     * whose condition keys cannot be read is not invoked.
     *
     * @param credentials      the integration's or authorizer's role ARN, or null or blank for none
     * @param region           the function's Region, where Lambda authorizes the call
     * @param sourceArn        the execute-api ARN of the request, or the authorizer's
     * @param accountId        the account that owns the API
     * @param callerIdentified whether the request's caller was authenticated, and is asked apart where the credentials
     *                         pass it through. A {@code $connect} authorizer runs before the caller is known, and a
     *                         WebSocket frame arrives over a connection no AWS principal need have signed
     */
    public boolean mayInvokeFunction(String credentials, String functionArn, String region, String sourceArn,
                                     String accountId, boolean callerIdentified) {
        SentRequest invoke = SentRequest.json(
                JsonNodeFactory.instance.objectNode().put("FunctionName", functionArn));
        try {
            return serviceCallRefusal(credentials, "lambda", "Invoke", invoke, region, sourceArn, accountId,
                    AwsArnUtils.accountOrDefault(functionArn, accountId), callerIdentified).isEmpty();
        } catch (RuntimeException unreadable) {
            LOG.warnv(unreadable, "Whether {0} may invoke {1} could not be decided", sourceArn, functionArn);
            return false;
        }
    }

    /**
     * Why an integration may not send {@code request}, the request for {@code action} of {@code service} as an
     * integration URI names it, or nothing when it may. The action is the service's IAM namespace's
     * ({@code cloudwatch} for the {@code monitoring} endpoint), and the checks are the ones the same request made
     * directly needs, each with the condition keys its resource gives a direct request, and the requests the operation
     * has its service make to another as the caller on what those resources hold (DynamoDB's {@code kms:Decrypt} on a
     * table's customer managed key), and the service-linked roles the request has its service create where the account
     * has none yet ({@link RoleResourceAccessAuthorizer#requestRefusalAs}). An integration with a role calls as the
     * role, which has to be one API Gateway can assume first. One without is decided by each target's resource policy,
     * and so is one naming the caller-passthrough value on a request that carries no caller identity; on one whose
     * caller was authenticated that value means the caller's own identity, and the endpoint that authenticated it has
     * each check asked of that caller ({@link #serviceRequestRefusalAs}).
     * An operation the IAM tables do not read is refused, since nothing says what it acts on, and so is a request
     * whose checks cannot be put.
     *
     * @param callerIdentified whether the request's caller was authenticated
     */
    public Optional<ServiceCallRefusal> serviceCallRefusal(String credentials, String service, String action,
                                                           SentRequest request, String region, String sourceArn,
                                                           String accountId, boolean callerIdentified) {
        return serviceCallRefusal(credentials, service, action, request, region, sourceArn, accountId, accountId,
                callerIdentified);
    }

    /** As the public one, for a request whose names are those of {@code requestAccount}'s resources. */
    private Optional<ServiceCallRefusal> serviceCallRefusal(String credentials, String service, String action,
                                                            SentRequest request, String region, String sourceArn,
                                                            String accountId, String requestAccount,
                                                            boolean callerIdentified) {
        if (callerIdentified && passesCallerThrough(credentials)) {
            return Optional.empty();
        }
        return sentRequestRefusal(credentials, region, sourceArn, accountId,
                sent(service, action, request, region, requestAccount));
    }

    /** The same typed refusal for the original Query parameters. */
    public Optional<ServiceCallRefusal> serviceFormCallRefusal(String credentials, String service, String action,
                                                               MultivaluedMap<String, String> request, String region,
                                                               String sourceArn, String accountId,
                                                               boolean callerIdentified) {
        if (callerIdentified && passesCallerThrough(credentials)) {
            return Optional.empty();
        }
        return sentRequestRefusal(credentials, region, sourceArn, accountId,
                sentForm(service, action, request, region, accountId));
    }

    /**
     * Why an integration may not send {@code request}, the request for {@code action} of {@code service} as an
     * integration URI names it, on a request that carries no caller identity, or nothing when it may, as
     * {@link #serviceCallRefusal} decides it.
     */
    public Optional<String> serviceRequestRefusal(String credentials, String service, String action,
                                                  SentRequest request, String region, String sourceArn,
                                                  String accountId) {
        return sentRequestRefusal(credentials, region, sourceArn, accountId,
                sent(service, action, request, region, accountId)).map(ServiceCallRefusal::reason);
    }

    /**
     * Why an integration's call to a service was refused.
     *
     * @param roleNotAssumable whether API Gateway could not take on the integration's role at all, so the call was
     *                         never made, rather than the call being one the role or the target may not make
     * @param reason           what refused it
     */
    public record ServiceCallRefusal(boolean roleNotAssumable, String reason) {}

    /** Evaluates the original Query parameters through the same role and resource-policy layers. */
    public Optional<String> serviceFormRequestRefusal(String credentials, String service, String action,
                                                      MultivaluedMap<String, String> request, String region,
                                                      String sourceArn, String accountId) {
        return sentRequestRefusal(credentials, region, sourceArn, accountId,
                sentForm(service, action, request, region, accountId)).map(ServiceCallRefusal::reason);
    }

    /**
     * A request an integration sends: what refuses it, as {@code checks} decides each check it needs and {@code held}
     * each request the operation then has its service make to another for the same caller.
     */
    @FunctionalInterface
    private interface SentCall {
        Optional<String> refusal(RoleResourceAccessAuthorizer.CheckDecision checks, HeldDecision held);
    }

    private SentCall sent(String service, String action, SentRequest request, String region, String requestAccount) {
        return (checks, held) -> roleAccess.requestRefusalAs(operation(service, action), request,
                regionResolver.partitionForRegion(region), region, requestAccount, checks, held);
    }

    /** No Query operation has its service make a request to another on what its resources hold. */
    private SentCall sentForm(String service, String action, MultivaluedMap<String, String> request, String region,
                              String accountId) {
        return (checks, held) -> roleAccess.requestRefusalAsForm(operation(service, action), request,
                regionResolver.partitionForRegion(region), region, accountId, checks);
    }

    private String operation(String service, String action) {
        return catalog.canonicalCredentialScope(service) + ":" + action;
    }

    private Optional<ServiceCallRefusal> sentRequestRefusal(String credentials, String region, String sourceArn,
                                                            String accountId, SentCall request) {
        if (!enforcementEnabled()) {
            return Optional.empty();
        }
        if (catalog == null || regionResolver == null || roleAccess == null) {
            return Optional.of(new ServiceCallRefusal(false, "Backend request authorization is not configured"));
        }
        String partition = regionResolver.partitionForRegion(region);
        Optional<ServiceCallRefusal> refusal;
        try {
            if (credentials == null || credentials.isBlank() || passesCallerThrough(credentials)) {
                refusal = request.refusal((check, context) ->
                                resourcePolicyRefusal(check.action(), check.resource(), sourceArn, accountId, context),
                        HeldDecision.unlessUnusable(held -> resourcePolicyRefusal(held.use().action(), held.target(),
                                sourceArn, accountId, held.context())))
                        .map(reason -> new ServiceCallRefusal(false, reason));
            } else {
                Optional<String> assume = serviceRoles.refusal(credentials, accountId, ServicePrincipals.of(SERVICE),
                        sourceArn, List.of());
                refusal = assume.isPresent() ? assume.map(reason -> new ServiceCallRefusal(true, reason))
                        : refusalAs(request, region, (check, context) ->
                                roleRefusal(credentials, check, region, accountId, partition, context))
                                .map(reason -> new ServiceCallRefusal(false, reason));
            }
        } catch (IllegalArgumentException e) {
            refusal = Optional.of(new ServiceCallRefusal(false, e.getMessage()));
        }
        refusal.ifPresent(refused -> LOG.infov("IAM enforcement DENY: API Gateway integration of {0}: {1}",
                sourceArn, refused.reason()));
        return refusal;
    }

    private Optional<String> resourcePolicyRefusal(String action, String resource, String sourceArn,
                                                   String accountId, Map<String, List<String>> context) {
        return serviceCalls.authorize(SERVICE, action, resource, sourceArn, accountId, context) == Decision.ALLOW
                ? Optional.empty() : Optional.of("no resource policy allows " + action + " on " + resource);
    }

    private Optional<String> roleRefusal(String credentials, RequestChecks.Check check, String region,
                                         String accountId, String partition, Map<String, List<String>> context) {
        if (roleCalls == null) {
            return roleAccess.refusal(credentials, check.action(), check.resource(), region, context);
        }
        Decision decision = "*".equals(check.resource())
                ? roleCalls.authorizeUnscopedWithoutSourceContext(SERVICE, credentials, check.action(), accountId,
                        region, context)
                : roleCalls.authorizeWithoutSourceContext(SERVICE, credentials, check.action(), check.resource(),
                        accountId, partition, context);
        return decision == Decision.ALLOW ? Optional.empty()
                : Optional.of(RoleResourceAccessAuthorizer.denied(credentials, check.action(), check.resource(), null));
    }

    /** Decides the same generated backend checks as a verified caller or an additional authorization layer. */
    public Optional<String> serviceRequestRefusalAs(String service, String action, SentRequest request, String region,
                                                   String accountId,
                                                   RoleResourceAccessAuthorizer.CheckDecision decision) {
        return sentRequestRefusalAs(sent(service, action, request, region, accountId), region, decision);
    }

    /** The Query equivalent for a verified caller or an additional legacy authorization layer. */
    public Optional<String> serviceFormRequestRefusalAs(String service, String action,
                                                       MultivaluedMap<String, String> request, String region,
                                                       String accountId,
                                                       RoleResourceAccessAuthorizer.CheckDecision decision) {
        return sentRequestRefusalAs(sentForm(service, action, request, region, accountId), region, decision);
    }

    private Optional<String> sentRequestRefusalAs(SentCall request, String region,
                                                  RoleResourceAccessAuthorizer.CheckDecision decision) {
        if (!enforcementEnabled()) {
            return Optional.empty();
        }
        if (catalog == null || regionResolver == null || roleAccess == null) {
            return Optional.of("Backend request authorization is not configured");
        }
        try {
            return refusalAs(request, region, decision);
        } catch (IllegalArgumentException e) {
            return Optional.of(e.getMessage());
        }
    }

    /**
     * What refuses {@code request} as {@code decision} decides each check it needs, in {@code region}, and each request
     * the operation then has its service make to another for the same caller, in the Region of its target with the keys
     * that request has; one on a target the service no longer acts on is refused.
     */
    private static Optional<String> refusalAs(SentCall request, String region,
                                              RoleResourceAccessAuthorizer.CheckDecision decision) {
        return request.refusal(calledIn(region, decision), HeldDecision.unlessUnusable(held ->
                calledIn(held.region(), decision).refusal(
                        new RequestChecks.Check(held.use().action(), held.target(), Map.of()), held.context())));
    }

    /**
     * {@code decision} with {@code region}, the Region the integration calls its service in, among the keys of each
     * check: the ARN of an S3 bucket or an IAM role names none.
     */
    private static RoleResourceAccessAuthorizer.CheckDecision calledIn(
            String region, RoleResourceAccessAuthorizer.CheckDecision decision) {
        return (check, context) -> {
            Map<String, List<String>> keys = new LinkedHashMap<>(context);
            IamConditionContextResolver.putRegionCalled(keys, region);
            return decision.refusal(check, keys);
        };
    }

    /** Whether the credentials are {@code arn:<partition>:iam::*:user/*}, the caller's identity and not a role. */
    static boolean passesCallerThrough(String credentials) {
        if (!AwsArnUtils.isArnFor(credentials, "iam")) {
            return false;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(credentials);
        return "*".equals(arn.accountId()) && IamResourceType.USER.resource("*").equals(arn.resource());
    }
}
