package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Decides whether a customer's service role may be assumed by an AWS service to perform actions on
 * their behalf, such as EventBridge submitting statements to Redshift Data API or Redshift Serverless
 * taking scheduled snapshots. The role has to belong to the caller's account, trust the service
 * principal (with optional conditions such as {@code aws:SourceArn} and {@code aws:SourceAccount}),
 * and every required action has to be allowed as any call a service makes as the role is
 * ({@link RoleResourceAccessAuthorizer#serviceCallRefusal}): by its identity policies, permissions
 * boundary and SCPs, together with the policy of the resource the action is on.
 *
 * <p>Only active with IAM enforcement on. With it off, every role is allowed.
 */
@ApplicationScoped
public class ServiceRoleAuthorizer {

    /**
     * One IAM action the role needs, on the resource it acts on. {@code region} is the Region the call is made in, for
     * a call whose resource and source name none; null when one of them does. {@code requestKeys} are the condition
     * keys the call's request carries, such as those of the encryption an S3 write names.
     */
    public record Permission(String action, String resourceArn, String region,
                             Map<String, List<String>> requestKeys) {
        public Permission(String action, String resourceArn, String region) {
            this(action, resourceArn, region, Map.of());
        }

        public Permission(String action, String resourceArn) {
            this(action, resourceArn, null);
        }
    }

    private final EmulatorConfig config;
    private final IamService iamService;
    private final AssumeRolePolicyEvaluator trustEvaluator;
    private final RoleResourceAccessAuthorizer roleAccess;

    @Inject
    public ServiceRoleAuthorizer(EmulatorConfig config, IamService iamService,
                                 AssumeRolePolicyEvaluator trustEvaluator,
                                 RoleResourceAccessAuthorizer roleAccess) {
        this.config = config;
        this.iamService = iamService;
        this.trustEvaluator = trustEvaluator;
        this.roleAccess = roleAccess;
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
        for (Permission permission : permissions) {
            String region = permission.region() != null ? permission.region()
                    : AwsArnUtils.regionOrDefault(sourceArn, null);
            if (roleAccess.serviceCallRefusal(roleArn, permission.action(), permission.resourceArn(), region,
                    permission.requestKeys()).isPresent()) {
                return Optional.of("The role " + roleArn + " is not authorized to perform "
                        + permission.action() + " on " + permission.resourceArn() + ".");
            }
        }
        return Optional.empty();
    }

    /**
     * Whether the trust policy of {@code role} lets the service assume it, given the role tags and request keys. An
     * assume that passes session tags needs {@code sts:TagSession} too: "For roles without this permission in the trust
     * policy, the AssumeRole operation fails" (https://docs.aws.amazon.com/IAM/latest/UserGuide/id_session-tags.html).
     */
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
        String trust = role.getAssumeRolePolicyDocument();
        if (!trustEvaluator.allowsService(trust, servicePrincipal, sourceArn, sourceAccountId, keys, null)) {
            return false;
        }
        boolean passesTags = requestKeys.keySet().stream()
                .anyMatch(key -> key.startsWith(RoleResourceAccessAuthorizer.REQUEST_TAG));
        return !passesTags || IamConditionContextResolver.taggingActions("sts:AssumeRole").stream()
                .allMatch(action -> trustEvaluator.allowsServiceCompanion(action, trust, servicePrincipal, sourceArn,
                        sourceAccountId, keys));
    }
}
