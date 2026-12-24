package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.logging.Logger;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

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
                                           RoleResourceAccessAuthorizer roleAccess) {
        this(config, serviceCalls, serviceRoles, roleAccess, null, null, null);
    }

    public ApiGatewayIntegrationAuthorizer(EmulatorConfig config, ServiceCallAuthorizer serviceCalls,
                                           ServiceRoleAuthorizer serviceRoles,
                                           RoleResourceAccessAuthorizer roleAccess,
                                           ServiceRoleCallAuthorizer roleCalls) {
        this(config, serviceCalls, serviceRoles, roleAccess, roleCalls, null, null);
    }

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

    /**
     * Whether an integration may make a call.
     *
     * @param credentials the integration's role ARN, or null or blank for none
     * @param action      the IAM action, such as {@code lambda:InvokeFunction}
     * @param resourceArn the target resource, or {@code *} for an action that acts on none
     * @param region      the Region the call is made in, which a role's policies see as
     *                    {@code aws:RequestedRegion}
     * @param sourceArn   the execute-api ARN of the request
     * @param accountId   the account that owns the API
     */
    public boolean mayCall(String credentials, String action, String resourceArn, String region, String sourceArn,
                           String accountId) {
        if (!enforcementEnabled()) {
            return true;
        }
        if (credentials == null || credentials.isBlank()) {
            return serviceCalls.authorize(SERVICE, action, resourceArn, sourceArn, accountId) == Decision.ALLOW;
        }
        if (passesCallerThrough(credentials)) {
            return true;
        }
        Optional<String> refusal = serviceRoles.refusal(credentials, accountId, ServicePrincipals.of(SERVICE),
                sourceArn, List.of());
        if (refusal.isEmpty()) {
            if (roleCalls == null) {
                refusal = roleAccess.failClosedResourceRefusal(credentials, action, resourceArn, region, Map.of());
            } else {
                Decision decision = !AwsArnUtils.isArn(sourceArn) ? Decision.DENY
                        : "*".equals(resourceArn)
                            ? roleCalls.authorizeUnscopedWithoutSourceContext(SERVICE, credentials, action, accountId, region)
                            : roleCalls.authorizeWithoutSourceContext(SERVICE, credentials, action, resourceArn,
                                    accountId, AwsArnUtils.parse(sourceArn).partition());
                if (decision != Decision.ALLOW) {
                    refusal = Optional.of("The registered execution-role session does not allow the backend call");
                }
            }
        }
        refusal.ifPresent(reason -> LOG.infov("IAM enforcement DENY: API Gateway integration of {0}: {1}",
                sourceArn, reason));
        return refusal.isEmpty();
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
     * Whether a call made on a request that carries no caller identity may proceed. Neither a {@code $connect}
     * authorizer nor a WebSocket route's integration has such an identity: an authorizer runs before the caller is
     * known, and a WebSocket frame arrives over a connection no AWS principal signed. The caller-passthrough value
     * names no role to call as there, so it decides nothing, and a resource naming it is left to the target's
     * resource policy as one with no credentials is. A real role is still decided the way {@link #mayCall} decides
     * it, and a REST or HTTP request, which can be SigV4-signed, keeps the passthrough meaning.
     */
    public boolean mayCallWithoutCallerIdentity(String credentials, String action, String resourceArn, String region,
            String sourceArn, String accountId) {
        return mayCall(passesCallerThrough(credentials) ? null : credentials, action, resourceArn, region, sourceArn,
                accountId);
    }

    /**
     * Why an integration may not send {@code request}, the request for {@code action} of {@code service} as an
     * integration URI names it, a JSON request or a Query request's form, on a request that carries no caller identity
     * ({@link #mayCallWithoutCallerIdentity}), or nothing when it may, as {@link #serviceCallRefusal} decides it.
     */
    public record ServiceCallRefusal(boolean roleNotAssumable, String reason) {}

    /** The typed backend refusal, after the controller has independently verified any caller identity. */
    public Optional<ServiceCallRefusal> serviceCallRefusal(String credentials, String service, String action,
                                                           SentRequest request, String region, String sourceArn,
                                                           String accountId, boolean callerIdentified) {
        if (!enforcementEnabled() || (callerIdentified && passesCallerThrough(credentials))) {
            return Optional.empty();
        }
        return serviceCallRefusal(credentials, region, sourceArn, accountId,
                decision -> roleAccess.requestRefusalAs(catalog.canonicalCredentialScope(service) + ":" + action,
                        request, regionResolver.partitionForRegion(region), region, accountId, decision));
    }

    /** The same typed refusal for the original Query parameters. */
    public Optional<ServiceCallRefusal> serviceFormCallRefusal(String credentials, String service, String action,
                                                               MultivaluedMap<String, String> request, String region,
                                                               String sourceArn, String accountId,
                                                               boolean callerIdentified) {
        if (!enforcementEnabled() || (callerIdentified && passesCallerThrough(credentials))) {
            return Optional.empty();
        }
        return serviceCallRefusal(credentials, region, sourceArn, accountId,
                decision -> roleAccess.requestRefusalAsForm(catalog.canonicalCredentialScope(service) + ":" + action,
                        request, regionResolver.partitionForRegion(region), region, accountId, decision));
    }

    public Optional<String> serviceRequestRefusal(String credentials, String service, String action,
                                                  SentRequest request, String region, String sourceArn,
                                                  String accountId) {
        return serviceCallRefusal(credentials, region, sourceArn, accountId,
                decision -> roleAccess.requestRefusalAs(catalog.canonicalCredentialScope(service) + ":" + action,
                        request, regionResolver.partitionForRegion(region), region, accountId, decision))
                .map(ServiceCallRefusal::reason);
    }

    /** Evaluates the original Query parameters through the same role and resource-policy layers. */
    public Optional<String> serviceFormRequestRefusal(String credentials, String service, String action,
                                                      MultivaluedMap<String, String> request, String region,
                                                      String sourceArn, String accountId) {
        return serviceCallRefusal(credentials, region, sourceArn, accountId,
                decision -> roleAccess.requestRefusalAsForm(catalog.canonicalCredentialScope(service) + ":" + action,
                        request, regionResolver.partitionForRegion(region), region, accountId, decision))
                .map(ServiceCallRefusal::reason);
    }

    private Optional<ServiceCallRefusal> serviceCallRefusal(String credentials, String region, String sourceArn,
                                                    String accountId,
                                                    Function<RoleResourceAccessAuthorizer.CheckDecision,
                                                            Optional<String>> request) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        if (catalog == null || regionResolver == null || roleAccess == null) {
            return Optional.of(new ServiceCallRefusal(false, "Backend request authorization is not configured"));
        }
        String partition = regionResolver.partitionForRegion(region);
        Optional<String> refusal;
        boolean roleNotAssumable = false;
        try {
            if (credentials == null || credentials.isBlank() || passesCallerThrough(credentials)) {
                refusal = request.apply((check, context) ->
                        serviceCalls.authorize(SERVICE, check.action(), check.resource(), sourceArn, accountId, context)
                                == Decision.ALLOW ? Optional.empty()
                                : Optional.of("no resource policy allows " + check.action() + " on " + check.resource()));
            } else {
                refusal = serviceRoles.refusal(credentials, accountId, ServicePrincipals.of(SERVICE), sourceArn,
                        List.of());
                roleNotAssumable = refusal.isPresent();
                if (refusal.isEmpty()) {
                    refusal = request.apply(calledIn(region, (check, context) -> {
                        if (roleCalls == null) {
                            return roleAccess.refusal(credentials, check.action(), check.resource(), region, context);
                        }
                        Decision decision = "*".equals(check.resource())
                                ? roleCalls.authorizeUnscopedWithoutSourceContext(SERVICE, credentials,
                                        check.action(), accountId, region, context)
                                : roleCalls.authorizeWithoutSourceContext(SERVICE, credentials,
                                        check.action(), check.resource(), accountId, partition, context);
                        return decision == Decision.ALLOW ? Optional.empty()
                                : Optional.of(RoleResourceAccessAuthorizer.denied(credentials,
                                        check.action(), check.resource(), null));
                    }));
                }
            }
        } catch (IllegalArgumentException e) {
            refusal = Optional.of(e.getMessage());
        }
        refusal.ifPresent(reason -> LOG.infov("IAM enforcement DENY: API Gateway integration of {0}: {1}",
                sourceArn, reason));
        boolean refusedRole = roleNotAssumable;
        return refusal.map(reason -> new ServiceCallRefusal(refusedRole, reason));
    }

    /** Decides the same generated backend checks as a verified caller or an additional authorization layer. */
    public Optional<String> serviceRequestRefusalAs(String service, String action, SentRequest request, String region,
                                                   String accountId,
                                                   RoleResourceAccessAuthorizer.CheckDecision decision) {
        return serviceRequestRefusalAs(check -> roleAccess.requestRefusalAs(
                catalog.canonicalCredentialScope(service) + ":" + action, request,
                regionResolver.partitionForRegion(region), region, accountId, check), calledIn(region, decision));
    }

    /** The Query equivalent for a verified caller or an additional legacy authorization layer. */
    public Optional<String> serviceFormRequestRefusalAs(String service, String action,
                                                       MultivaluedMap<String, String> request, String region,
                                                       String accountId,
                                                       RoleResourceAccessAuthorizer.CheckDecision decision) {
        return serviceRequestRefusalAs(check -> roleAccess.requestRefusalAsForm(
                catalog.canonicalCredentialScope(service) + ":" + action, request,
                regionResolver.partitionForRegion(region), region, accountId, check), calledIn(region, decision));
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

    private Optional<String> serviceRequestRefusalAs(
            Function<RoleResourceAccessAuthorizer.CheckDecision, Optional<String>> request,
            RoleResourceAccessAuthorizer.CheckDecision decision) {
        if (!enforcementEnabled()) {
            return Optional.empty();
        }
        if (catalog == null || regionResolver == null || roleAccess == null) {
            return Optional.of("Backend request authorization is not configured");
        }
        try {
            return request.apply(decision);
        } catch (IllegalArgumentException e) {
            return Optional.of(e.getMessage());
        }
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
