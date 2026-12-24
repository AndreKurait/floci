package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourceAccountRelationship;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Decides whether a customer's service role may be assumed by an AWS service to perform actions on
 * their behalf, such as EventBridge submitting statements to Redshift Data API or Redshift Serverless
 * taking scheduled snapshots. The role has to belong to the caller's account, trust the service
 * principal (with optional conditions such as {@code aws:SourceArn} and {@code aws:SourceAccount}),
 * and its identity policies, permissions boundary and SCPs must allow every required action.
 *
 * <p>Only active with IAM enforcement on. With it off, every role is allowed.
 */
@ApplicationScoped
public class ServiceRoleAuthorizer {

    private static final Logger LOG = Logger.getLogger(ServiceRoleAuthorizer.class);

    /**
     * One IAM action the role needs, on the resource it acts on. {@code region} is the Region the call is made in, for
     * a call whose resource and source name none; null when one of them does.
     */
    public record Permission(String action, String resourceArn, String region) {
        public Permission(String action, String resourceArn) {
            this(action, resourceArn, null);
        }
    }

    private final EmulatorConfig config;
    private final IamService iamService;
    private final IamPolicyEvaluator evaluator;
    private final AssumeRolePolicyEvaluator trustEvaluator;
    private final IamConditionContextResolver conditions;
    private final Instance<ResourcePolicyProvider> resourcePolicies;

    /** The same authorizer with no resource policies to read, for callers that have none. */
    public ServiceRoleAuthorizer(EmulatorConfig config, IamService iamService,
                                 IamPolicyEvaluator evaluator,
                                 AssumeRolePolicyEvaluator trustEvaluator,
                                 IamConditionContextResolver conditions) {
        this(config, iamService, evaluator, trustEvaluator, null, conditions);
    }

    /**
     * @param resourcePolicies the resource-based policies of the services a permission's resource belongs to, which
     *                         a Deny in one of them refuses the call as it does a direct request
     */
    @Inject
    public ServiceRoleAuthorizer(EmulatorConfig config, IamService iamService,
                                 IamPolicyEvaluator evaluator,
                                 AssumeRolePolicyEvaluator trustEvaluator,
                                 Instance<ResourcePolicyProvider> resourcePolicies,
                                 IamConditionContextResolver conditions) {
        this.config = config;
        this.iamService = iamService;
        this.evaluator = evaluator;
        this.trustEvaluator = trustEvaluator;
        this.resourcePolicies = resourcePolicies;
        this.conditions = conditions;
    }

    /**
     * Returns why {@code roleArn} may not be used by {@code servicePrincipal}, or empty when it may.
     *
     * @param roleArn the IAM role the service assumes
     * @param accountId the account that owns the resource and the role
     * @param servicePrincipal the AWS service principal that assumes the role (e.g. {@code events.amazonaws.com})
     * @param sourceArn optional ARN of the trigger or resource, checked against {@code aws:SourceArn} trust conditions
     * @param permissions the actions and resource ARNs the service needs to execute
     */
    public Optional<String> refusal(String roleArn, String accountId, String servicePrincipal,
                                    String sourceArn, List<Permission> permissions) {
        return refusal(roleArn, accountId, servicePrincipal, sourceArn, accountId, permissions);
    }

    /** As above, with the source account independent of the account that owns the service role. */
    public Optional<String> refusal(String roleArn, String accountId, String servicePrincipal,
                                    String sourceArn, String sourceAccountId, List<Permission> permissions) {
        return refusal(roleArn, accountId, servicePrincipal, sourceArn, sourceAccountId, Map.of(), permissions);
    }

    /**
     * As above, with {@code requestKeys} the service's assume request also carries, such as the
     * {@code aws:RequestTag/...} session tags EKS Pod Identity sends. A key the service does not send is left out, so a
     * trust condition on it does not match.
     */
    public Optional<String> refusalWithRequestKeys(String roleArn, String accountId, String servicePrincipal,
                                                   String sourceArn, String sourceAccountId,
                                                   Map<String, List<String>> requestKeys,
                                                   List<Permission> permissions) {
        return refusal(roleArn, accountId, servicePrincipal, sourceArn, sourceAccountId, requestKeys, permissions);
    }

    private Optional<String> refusal(String roleArn, String accountId, String servicePrincipal,
                                     String sourceArn, String sourceAccountId, Map<String, List<String>> requestKeys,
                                     List<Permission> permissions) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed;
        try {
            parsed = AwsArnUtils.parse(roleArn);
        } catch (IllegalArgumentException e) {
            return Optional.of("The role " + roleArn + " is not a valid ARN.");
        }
        Optional<String> roleName = AwsArnShapes.roleName(parsed);
        if (roleName.isEmpty()) {
            return Optional.of("The role " + roleArn + " is not an IAM role.");
        }
        if (!accountId.equals(parsed.accountId())) {
            return Optional.of("The role " + roleArn + " belongs to another account.");
        }
        Optional<IamRole> role = iamService.findRole(accountId, roleName.get())
                .filter(found -> IamService.roleArnMatches(roleArn, found));
        if (role.isEmpty()) {
            return Optional.of("The role " + roleArn + " does not exist.");
        }
        if (!trusts(role.get(), servicePrincipal, sourceArn, sourceAccountId, requestKeys)) {
            return Optional.of("The role " + roleArn + " does not trust " + servicePrincipal + ".");
        }
        if (permissions.isEmpty()) {
            return Optional.empty();
        }
        CallerContext caller = iamService.resolvePrincipalContext(role.get().getArn());
        List<List<String>> scpLevels = iamService.effectiveScpLevels(accountId);
        if (scpLevels != null) {
            caller = caller.withScpLevels(scpLevels);
        }
        for (Permission permission : permissions) {
            if (evaluate(caller, role.get(), accountId, sourceArn, permission) != Decision.ALLOW) {
                return Optional.of("The role " + roleArn + " is not authorized to perform "
                        + permission.action() + " on " + permission.resourceArn() + ".");
            }
        }
        return Optional.empty();
    }

    /** Whether the trust policy of {@code role} lets the service assume it, given the role tags and request keys. */
    private boolean trusts(IamRole role, String servicePrincipal, String sourceArn, String sourceAccountId,
                           Map<String, List<String>> requestKeys) {
        if (requestKeys == null || requestKeys.isEmpty()) {
            return trustEvaluator.allowsService(role, servicePrincipal, sourceArn, sourceAccountId);
        }
        Map<String, List<String>> keys = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Map<String, List<String>> tags = IamConditionContextResolver.resourceTagKeys(role.getArn(), role.getTags());
        if (tags != null) {
            keys.putAll(tags);
        }
        keys.putAll(requestKeys);
        return trustEvaluator.allowsService(role.getAssumeRolePolicyDocument(), servicePrincipal, sourceArn,
                sourceAccountId, keys, null);
    }

    /**
     * The decision on {@code permission}, with the global keys of the call and the keys the stored resource gives the
     * same call made directly, its tags and record. The Region of the call is the resource's own, else the one the
     * permission names, else that of {@code sourceArn}. A resource whose keys cannot be read, and a call whose Region
     * is not known, is denied: a check that cannot be decided does not allow the call.
     */
    private Decision evaluate(CallerContext caller, IamRole role, String accountId, String sourceArn,
                              Permission permission) {
        String roleArn = role.getArn();
        AwsArnUtils.Arn resource = AwsArnUtils.isArn(permission.resourceArn())
                ? AwsArnUtils.parse(permission.resourceArn()) : null;
        String region = ResourcePolicyProviders.regionCalled(resourcePolicies, permission.resourceArn(), Map.of(),
                permission.region() != null ? permission.region() : AwsArnUtils.regionOrDefault(sourceArn, null));
        if (region == null) {
            LOG.warnv("The Region {0} calls {1} in is not known, so it may not {2} it", roleArn,
                    permission.resourceArn(), permission.action());
            return Decision.DENY;
        }
        String resourceAccount = resource != null ? resource.accountId() : accountId;
        // The role's principal keys as a session of it carries them, so a Deny on any of them in a policy sees them.
        Map<String, List<String>> principalKeys = new HashMap<>();
        RoleResourceAccessAuthorizer.serviceSession(role, iamService.organizationContextOf(accountId).orElse(null))
                .putPrincipalKeys(principalKeys);
        Map<String, List<String>> context = IamConditionContextResolver.withGlobalContext(principalKeys,
                permission.resourceArn(), region, accountId, resourceAccount, permission.action());
        IamConditionContextResolver.putServiceCallTransport(context);
        Map<String, List<String>> withResource;
        try {
            withResource = conditions.withResourceContext(context, permission.action(), permission.resourceArn());
        } catch (RuntimeException unreadable) {
            LOG.warnv(unreadable, "The condition keys of {0} could not be read, so {1} may not {2} it",
                    permission.resourceArn(), roleArn, permission.action());
            return Decision.DENY;
        }
        // The resource's own policy decides as it does for a direct request: a Deny in it refuses the call, and an
        // Allow in it counts only with the role's own policies when the resource is in another account.
        List<ResourcePolicy> policies = resource == null ? List.of()
                : ResourcePolicyProviders.policiesFor(resourcePolicies, resource.service(), permission.action(),
                        permission.resourceArn());
        List<String> documents = policies.stream().map(ResourcePolicy::policyDocument)
                .filter(document -> document != null && !document.isBlank()).toList();
        RequestPrincipal principal = RequestPrincipal.roleSession(RoleResourceAccessAuthorizer.sessionArn(roleArn),
                roleArn);
        ResourcePolicyDecision resourcePolicy = ResourcePolicyProviders.withGrants(resourcePolicies, evaluator,
                IamPolicyEvaluator.withRequirement(evaluator.evaluateResourcePolicyFor(
                        documents.isEmpty() ? null : documents, principal, permission.action(),
                        permission.resourceArn(), withResource), !documents.isEmpty(), permission.resourceArn()),
                principal, permission.action(), permission.resourceArn(), withResource, null);
        String ownerAccount = ResourcePolicyProviders.ownerAccount(policies, permission.resourceArn());
        ResourceAccountRelationship relationship = RoleResourceAccessAuthorizer.relationship(accountId,
                ownerAccount == null ? accountId : ownerAccount);
        return evaluator.evaluateResolvedResourcePolicy(caller, resourcePolicy, relationship, permission.action(),
                permission.resourceArn(), withResource);
    }
}
