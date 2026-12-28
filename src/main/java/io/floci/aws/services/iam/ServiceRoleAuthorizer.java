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

    /** Whether roles are checked at all: IAM enforcement is on. */
    public boolean enforces() {
        return config.services().iam().enforcementEnabled();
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
        return refusal(roleArn, accountId, ServiceCaller.of(servicePrincipal, sourceArn, sourceAccountId), permissions);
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
        return refusal(roleArn, accountId, new ServiceCaller(List.of(servicePrincipal), null, sourceArn,
                sourceAccountId, requestKeys == null ? Map.of() : requestKeys), permissions);
    }

    /** As {@link #refusal(String, String, String, String, List)}, for a service whose call says more of itself. */
    public Optional<String> refusal(String roleArn, String accountId, ServiceCaller caller,
                                    List<Permission> permissions) {
        if (!enforces()) {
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
        if (!trusts(role.get(), caller)) {
            return Optional.of("The role " + roleArn + " does not trust " + caller.description() + ".");
        }
        for (Permission permission : permissions) {
            String region = permission.region() != null ? permission.region()
                    : AwsArnUtils.regionOrDefault(caller.sourceArn(), null);
            if (roleAccess.serviceCallRefusal(roleArn, permission.action(), permission.resourceArn(), region,
                    permission.requestKeys()).isPresent()) {
                return Optional.of("The role " + roleArn + " is not authorized to perform "
                        + permission.action() + " on " + permission.resourceArn() + ".");
            }
        }
        return Optional.empty();
    }

    /**
     * Whether the trust policy of {@code role} lets the service assume it, given the role's tags and the request's keys.
     * An assume that passes session tags needs {@code sts:TagSession} too: "For roles without this permission in the
     * trust policy, the AssumeRole operation fails"
     * (https://docs.aws.amazon.com/IAM/latest/UserGuide/id_session-tags.html).
     */
    private boolean trusts(IamRole role, ServiceCaller caller) {
        if (!trustEvaluator.allowsService(role, caller)) {
            return false;
        }
        boolean passesTags = caller.requestKeys().keySet().stream()
                .anyMatch(key -> key.startsWith(RoleResourceAccessAuthorizer.REQUEST_TAG));
        return !passesTags || IamConditionContextResolver.taggingActions("sts:AssumeRole").stream()
                .allMatch(action -> trustEvaluator.allowsServiceCompanion(action, role, caller));
    }
}
