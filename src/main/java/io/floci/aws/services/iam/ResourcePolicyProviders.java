package io.floci.aws.services.iam;

import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ResourcePolicyRequirements;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import jakarta.enterprise.inject.Instance;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Collects what the registered {@link ResourcePolicyProvider}s supply for one resource. Shared by the
 * request filter, for the resource a request names, and by the authorizer for calls one AWS service
 * makes to another's resource, so both see the same policies and the same owning account.
 */
public final class ResourcePolicyProviders {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ANY_RESOURCE = "*";

    private ResourcePolicyProviders() {
    }

    /**
     * The resource-based policies every provider supplies for {@code resourceArn}, in provider order,
     * or an empty list when there are no providers or none applies.
     */
    public static List<ResourcePolicyProvider.ResourcePolicy> policiesFor(
            Instance<ResourcePolicyProvider> providers, String credentialScope, String resourceArn) {
        return policiesFor(providers, credentialScope, null, resourceArn);
    }

    /** The ARN policies are evaluated on for {@code resourceArn}, as each provider resolves it. */
    public static String resolveResourceArn(Instance<ResourcePolicyProvider> providers, String credentialScope,
                                            String resourceArn) {
        if (providers == null || providers.isUnsatisfied()) {
            return resourceArn;
        }
        String resolved = resourceArn;
        for (ResourcePolicyProvider provider : providers) {
            resolved = provider.resolveResourceArn(credentialScope, resolved);
        }
        return resolved;
    }

    /**
     * The Region {@code resourceArn} lives in: the one its ARN names, else the first a provider knows
     * ({@link ResourcePolicyProvider#resourceRegion}); null when neither gives one.
     */
    public static String resourceRegion(Instance<ResourcePolicyProvider> providers, String credentialScope,
                                        String resourceArn) {
        if (AwsArnUtils.isArn(resourceArn) && !AwsArnUtils.parse(resourceArn).region().isEmpty()) {
            return AwsArnUtils.parse(resourceArn).region();
        }
        if (providers == null || providers.isUnsatisfied()) {
            return null;
        }
        for (ResourcePolicyProvider provider : providers) {
            String region = provider.resourceRegion(credentialScope, resourceArn);
            if (region != null) {
                return region;
            }
        }
        return null;
    }

    /**
     * The Region a call a service makes on {@code resourceArn} is made in: the resource's own
     * ({@link #resourceRegion}), else the one {@code context}, the condition keys of the call, names, else
     * {@code region}. The ARN of an S3 bucket or an IAM role holds none, and {@code *} is no resource. Null when none
     * of them gives one: a policy's Deny on {@code aws:RequestedRegion} would go unseen then, so the call is to be
     * refused.
     */
    public static String regionCalled(Instance<ResourcePolicyProvider> providers, String resourceArn,
                                      Map<String, List<String>> context, String region) {
        String called = !AwsArnUtils.isArn(resourceArn) ? null
                : resourceRegion(providers, AwsArnUtils.parse(resourceArn).service(), resourceArn);
        if (called == null) {
            called = IamConditionContextResolver.regionCalled(context);
        }
        if (called == null) {
            called = region;
        }
        return called == null || called.isBlank() ? null : called;
    }

    /**
     * The account that owns {@code resourceArn}: the one the first policy supplied for it names, or else the account
     * its ARN names, so a request on another account's resource that supplies no policy is judged as cross-account,
     * where the owner's resource-based policy must allow it too ("AWS allows the request only if both account policy
     * evaluations allow the request", IAM's cross-account policy evaluation logic). Null for an ARN that names no
     * account (an S3 bucket's, an AWS managed policy's), or no ARN.
     */
    public static String ownerAccount(List<ResourcePolicyProvider.ResourcePolicy> policies, String resourceArn) {
        if (policies != null && !policies.isEmpty()) {
            return policies.getFirst().ownerAccountId();
        }
        if (!AwsArnUtils.isArn(resourceArn)) {
            return null;
        }
        String account = AwsArnUtils.parse(resourceArn).accountId();
        return AccountResolver.isAccountId(account) ? account : null;
    }

    /**
     * The account a request for {@code action} on {@code resource} is judged as owned by, for a caller of
     * {@code accountId}: {@link #ownerAccount}'s, except for another account's resource that no resource-based policy
     * can give {@code action} on, as the vendored {@link ResourcePolicyRequirements#givenByNoPolicy} says ("Systems
     * Manager doesn't support resource-based policies"), and that the service of {@code namespace} acts on in that
     * account (a RAM invitation sent to the caller, an SSM document another account owns), as {@code arns} looks it up
     * ({@link ResourceArnBuilder#reachedInItsAccount}): that account has no policy to judge the request by, its
     * service sharing the resource by its own means, so the request is judged within the caller's account and the
     * handler answers whether it was shared. So is a request on what the caller's account owns under another account's
     * ARN ({@code ownedByCaller}, as {@link ResourceArnBuilder#ownedByCaller} answers), where the policy the ARN's
     * account holds is another account's and can only refuse. {@code policies} are the resource's for {@code action}.
     */
    public static String resourceOwner(ResourceArnBuilder arns, boolean ownedByCaller, String namespace, String action,
                                       List<ResourcePolicyProvider.ResourcePolicy> policies, String resource,
                                       String accountId) {
        if (ownedByCaller) {
            return accountId;
        }
        boolean noPolicy = policies.stream().map(ResourcePolicyProvider.ResourcePolicy::policyDocument)
                .allMatch(document -> document == null || document.isBlank());
        return noPolicy && ResourcePolicyRequirements.givenByNoPolicy(action, resource)
                && arns.reachedInItsAccount(namespace, resource, accountId) ? null : ownerAccount(policies, resource);
    }

    /**
     * The policies applying to an action, as determined by each resource-owning service. A permission the
     * resource's policy does not give ({@link ResourcePolicyRequirements#effectiveIn}) is decided without the
     * policy, which still names the account owning the resource.
     */
    public static List<ResourcePolicyProvider.ResourcePolicy> policiesFor(
            Instance<ResourcePolicyProvider> providers, String credentialScope, String action, String resourceArn) {
        return policiesFor(providers, credentialScope, action, action, resourceArn);
    }

    /** Policies for a permission checked as part of the original request operation. */
    public static List<ResourcePolicyProvider.ResourcePolicy> policiesFor(
            Instance<ResourcePolicyProvider> providers, String credentialScope, String action,
            String operationAction, String resourceArn) {
        if (providers == null || providers.isUnsatisfied()) {
            return List.of();
        }
        boolean effective = ResourcePolicyRequirements.effectiveIn(action, resourceArn);
        List<ResourcePolicyProvider.ResourcePolicy> policies = new ArrayList<>();
        for (ResourcePolicyProvider provider : providers) {
            List<ResourcePolicyProvider.ResourcePolicy> supplied;
            if (action == null) {
                supplied = provider.getResourcePolicies(credentialScope, resourceArn);
            } else if (action.equals(operationAction)) {
                supplied = provider.getResourcePolicies(credentialScope, action, resourceArn);
            } else {
                supplied = provider.getResourcePolicies(credentialScope, action, operationAction, resourceArn);
            }
            if (supplied == null) {
                continue;
            }
            for (ResourcePolicyProvider.ResourcePolicy policy : supplied) {
                policies.add(effective ? policy
                        : new ResourcePolicyProvider.ResourcePolicy(null, policy.ownerAccountId()));
            }
        }
        return policies;
    }

    /**
     * {@code decision}, made on the policy of {@code resourceArn}, with the grants on it that allow the request
     * ({@link ResourcePolicyProvider#grantees}), on a resource whose grants allow their grantees
     * ({@link ResourcePolicyRequirements#grantsAllow}), or on none where the request names its grant itself. A grant
     * names its grantee as a policy names a principal, so the caller is matched against the grantees as a policy's
     * {@code Principal} would match it: a grant naming the caller is {@link ResourcePolicyDecision#GRANT}, one naming
     * the caller's session itself {@link ResourcePolicyDecision#GRANT_TO_SESSION}, and one naming only the caller's
     * account delegates to the account's IAM policies, as such a policy does. A grantee
     * written as a service principal is matched as a policy's {@code Service} principal, so a grant names a service
     * calling on its own behalf, as AMP's on a workspace's key names {@code aps.region.amazonaws.com}. An explicit
     * Deny in the resource's policy is left as it is, which no grant overrides. So is a policy naming an IAM user of
     * the resource's own account, which allows it past its permissions boundary, as a grant does not. A setting a
     * provider keeps on the resource that refuses the caller's account ({@link ResourcePolicyProvider#refuses}) is an
     * explicit Deny, ahead of the grants. Where the grants allow a request the resource's policy alone did not, the
     * providers are told it rests on them ({@link ResourcePolicyProvider#decidedByGrants}).
     *
     * @param request reads the request's JSON body, which a provider asks for only when a grant needs it; null when it
     *                is not known
     */
    public static ResourcePolicyDecision withGrants(Instance<ResourcePolicyProvider> providers,
                                                    IamPolicyEvaluator evaluator, ResourcePolicyDecision decision,
                                                    RequestPrincipal principal, String action, String resourceArn,
                                                    Map<String, List<String>> context,
                                                    Supplier<JsonNode> request) {
        return withGrants(providers, evaluator, decision, principal, action, action, resourceArn, context, request);
    }

    /**
     * As {@link #withGrants(Instance, IamPolicyEvaluator, ResourcePolicyDecision, RequestPrincipal, String, String,
     * Map, Supplier)}, for an {@code action} a request of {@code operationAction} needs besides its own: a resource
     * whose setting does not refuse the operation, as an existing bucket does not refuse the creation of one of its
     * name, does not refuse what the operation needs either.
     */
    public static ResourcePolicyDecision withGrants(Instance<ResourcePolicyProvider> providers,
                                                    IamPolicyEvaluator evaluator, ResourcePolicyDecision decision,
                                                    RequestPrincipal principal, String action,
                                                    String operationAction, String resourceArn,
                                                    Map<String, List<String>> context,
                                                    Supplier<JsonNode> request) {
        if (decision == ResourcePolicyDecision.EXPLICIT_DENY || providers == null || providers.isUnsatisfied()) {
            return decision;
        }
        String account = IamConditionContextResolver.principalAccount(context);
        boolean acceptsGrants = ResourcePolicyRequirements.grantsAllow(resourceArn)
                || ANY_RESOURCE.equals(resourceArn) && ResourcePolicyRequirements.grantsAllowIn(action);
        List<ResourcePolicyProvider> grantProviders = acceptsGrants ? new ArrayList<>() : List.of();
        for (ResourcePolicyProvider provider : providers) {
            if (account != null && provider.refuses(resourceArn, operationAction, account)) {
                return ResourcePolicyDecision.EXPLICIT_DENY;
            }
            if (acceptsGrants) {
                grantProviders.add(provider);
            }
        }
        if (grantProviders.isEmpty()) {
            return decision;
        }
        List<String> grantees = new ArrayList<>();
        for (ResourcePolicyProvider provider : grantProviders) {
            grantees.addAll(provider.grantees(resourceArn, action, context, request));
        }
        if (grantees.isEmpty()) {
            return decision;
        }
        ResourcePolicyDecision granted = switch (evaluator.evaluateResourcePolicyFor(
                List.of(granteesAllowed(grantees, action, resourceArn)), principal, action, resourceArn, context)) {
            case ALLOW, ALLOW_DIRECT -> {
                if (decision == ResourcePolicyDecision.ALLOW_DIRECT && sameAccount(principal, resourceArn)) {
                    yield decision;
                }
                yield namesSession(grantees, principal)
                        ? ResourcePolicyDecision.GRANT_TO_SESSION : ResourcePolicyDecision.GRANT;
            }
            case ALLOW_ACCOUNT -> decision == ResourcePolicyDecision.NEUTRAL
                    || decision == ResourcePolicyDecision.MISSING_REQUIRED_ALLOW
                    ? ResourcePolicyDecision.ALLOW_ACCOUNT : decision;
            default -> decision;
        };
        if (!allows(decision) && allows(granted)) {
            for (ResourcePolicyProvider provider : grantProviders) {
                provider.decidedByGrants(resourceArn, action, account);
            }
        }
        return granted;
    }

    /**
     * What the resource {@code resourceArn} decides of {@code action} for {@code principal}, as it decides the same
     * request made directly: {@code policies}, those {@link #policiesFor} supplies for the action, one of which must
     * allow it on a resource whose own policy has to ({@link IamPolicyEvaluator#withRequirement}: "Unless the key
     * policy explicitly allows it, you cannot use IAM policies to allow access to a KMS key"), then the resource's
     * settings and grants ({@link #withGrants}).
     */
    public static ResourcePolicyDecision decide(Instance<ResourcePolicyProvider> providers,
                                                IamPolicyEvaluator evaluator,
                                                List<ResourcePolicyProvider.ResourcePolicy> policies,
                                                RequestPrincipal principal, String action, String resourceArn,
                                                Map<String, List<String>> context) {
        List<String> documents = policies.stream().map(ResourcePolicyProvider.ResourcePolicy::policyDocument)
                .filter(document -> document != null && !document.isBlank()).toList();
        ResourcePolicyDecision decision = withGrants(providers, evaluator, IamPolicyEvaluator.withRequirement(
                evaluator.evaluateResourcePolicyFor(documents.isEmpty() ? null : documents, principal, action,
                        resourceArn, context), !documents.isEmpty(), action, resourceArn),
                principal, action, resourceArn, context, null);
        return decision == ResourcePolicyDecision.NEUTRAL
                && policies.stream().anyMatch(ResourcePolicyProvider.ResourcePolicy::grantRequired)
                ? ResourcePolicyDecision.EXPLICIT_DENY : decision;
    }

    /** Whether {@code decision} allows the request on the resource's side. */
    private static boolean allows(ResourcePolicyDecision decision) {
        return decision == ResourcePolicyDecision.ALLOW || decision == ResourcePolicyDecision.ALLOW_DIRECT
                || decision == ResourcePolicyDecision.ALLOW_ACCOUNT || decision.isGrant();
    }

    /** Whether {@code principal} is a session that {@code grantees} name by its own ARN, not only by its role's. */
    private static boolean namesSession(List<String> grantees, RequestPrincipal principal) {
        return AwsArnUtils.isArn(principal.arn())
                && AwsArnShapes.isSessionPrincipal(AwsArnUtils.parse(principal.arn()))
                && grantees.contains(principal.arn());
    }

    /** Whether {@code principal} is of the account {@code resourceArn} is in. */
    private static boolean sameAccount(RequestPrincipal principal, String resourceArn) {
        return AwsArnUtils.isArn(principal.arn()) && AwsArnUtils.isArn(resourceArn) && AwsArnUtils.parse(
                principal.arn()).accountId().equals(AwsArnUtils.parse(resourceArn).accountId());
    }

    /** The statement allowing {@code action} on {@code resourceArn} to {@code grantees}, which their grants make. */
    private static String granteesAllowed(List<String> grantees, String action, String resourceArn) {
        ObjectNode statement = MAPPER.createObjectNode();
        statement.put("Effect", "Allow");
        // A grantee written as a service principal is matched as a policy's Service principal, as a call the service
        // makes on its own behalf is.
        List<String> services = grantees.stream().filter(ServicePrincipals::isServicePrincipal).toList();
        List<String> others = grantees.stream().filter(grantee -> !ServicePrincipals.isServicePrincipal(grantee))
                .toList();
        ObjectNode principal = statement.putObject("Principal");
        if (!others.isEmpty()) {
            others.forEach(principal.putArray("AWS")::add);
        }
        if (!services.isEmpty()) {
            services.forEach(principal.putArray("Service")::add);
        }
        statement.put("Action", action);
        statement.put("Resource", resourceArn);
        ObjectNode policy = MAPPER.createObjectNode();
        policy.put("Version", "2012-10-17");
        policy.putArray("Statement").add(statement);
        return policy.toString();
    }
}
