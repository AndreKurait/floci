package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.model.CallerContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * Decides a request a service makes as a customer's role it assumes: the role exists, belongs to the account the
 * service acts for and trusts the service ({@link ServiceRoleAuthorizer}), and the same request made directly as the
 * role is allowed by its policies and the resource's own ({@link RoleResourceAccessAuthorizer#requestRefusal}). A
 * request a workload's own session of the role makes is decided for that session ({@link #sessionRefusal}).
 *
 * <p>Only active with IAM enforcement on. With it off, nothing is refused.
 */
@ApplicationScoped
public class ServiceRoleRequestAuthorizer {

    /**
     * A role a service assumes.
     *
     * @param arn              the role's ARN, null or blank when the customer configured none, which is refused
     * @param accountId        the account the service acts for, which has to own the role
     * @param servicePrincipal the service principal that assumes the role
     * @param sourceArn        the resource the service acts for, as the role's trust policy sees it in
     *                         {@code aws:SourceArn}; null when the service sends none
     * @param externalId       the {@code sts:ExternalId} the customer configured for the assume request; null when the
     *                         service sends none
     */
    public record ServiceRole(String arn, String accountId, String servicePrincipal, String sourceArn,
                              String externalId) {

        /** A role of a service that sends no external ID. */
        public ServiceRole(String arn, String accountId, String servicePrincipal, String sourceArn) {
            this(arn, accountId, servicePrincipal, sourceArn, null);
        }

        /** The keys the assume request carries besides the source's. */
        public Map<String, List<String>> requestKeys() {
            return externalId == null ? Map.of() : Map.of("sts:ExternalId", List.of(externalId));
        }
    }

    private final EmulatorConfig config;
    private final ServiceRoleAuthorizer serviceRoles;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final IamService iam;

    @Inject
    public ServiceRoleRequestAuthorizer(EmulatorConfig config, ServiceRoleAuthorizer serviceRoles,
                                        RoleResourceAccessAuthorizer roleAccess, IamService iam) {
        this.config = config;
        this.serviceRoles = serviceRoles;
        this.roleAccess = roleAccess;
        this.iam = iam;
    }

    /**
     * Returns why {@code role} may not make {@code request}, the JSON request for {@code operation} as
     * {@code <namespace>:<Operation>}, or empty when it may. A resource the request names by name is
     * {@code ownerAccount}'s in {@code region}: the role's own account, or the one the ARN of a shared resource names,
     * whose resource policy then has to allow the role too.
     */
    public Optional<String> refusal(ServiceRole role, String operation, JsonNode request, String ownerAccount,
                                    String region) {
        return refusal(role, operation, region, partition -> RequestScopes.callAsService(ownerAccount, region,
                () -> roleAccess.requestRefusal(role.arn(), operation, SentRequest.json(request), partition, region,
                        ownerAccount)));
    }

    /**
     * As {@link #refusal}, for the request {@code use} gives, which the service makes for {@code role} on
     * {@code target}, the ARN of a resource: with the keys of a request a service makes for a principal, among them
     * the one that names the service ({@code kms:ViaService}). A null target is refused.
     */
    public Optional<String> forwardedRefusal(ServiceRole role, Forwarded use, String target, String region) {
        return refusal(role, use.action(), region, partition -> target == null
                ? Optional.of("There is no resource to perform " + use.action() + " on.")
                : RequestScopes.callAsService(AwsArnUtils.parse(target).accountId(), region,
                        () -> roleAccess.forwardedRefusal(role.arn(), use, target, region, null)));
    }

    /** Why {@code role} cannot be assumed or, once it can, what {@code access} gives for its partition. */
    private Optional<String> refusal(ServiceRole role, String operation, String region,
                                     Function<String, Optional<String>> access) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        if (role.arn() == null || role.arn().isBlank()) {
            return Optional.of("No role is configured to perform " + operation + ".");
        }
        Optional<String> refusal = serviceRoles.refusalWithRequestKeys(role.arn(), role.accountId(),
                role.servicePrincipal(), role.sourceArn(), role.accountId(), role.requestKeys(), List.of());
        if (refusal.isPresent()) {
            return refusal;
        }
        String partition = AwsArnUtils.parse(role.arn()).partition();
        if (inAnotherPartition(partition, region)) {
            return Optional.of("The role " + role.arn() + " is not in the partition of Region " + region + ".");
        }
        return access.apply(partition);
    }

    /**
     * As {@link #refusal}, for a request of a workload that runs with the session {@code accessKeyId} names: its
     * role's, whose session policies then have to allow the request too. A null or ended session is refused.
     */
    public Optional<String> sessionRefusal(String accessKeyId, String operation, JsonNode request, String ownerAccount,
                                           String region) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        return RequestScopes.callAsService(ownerAccount, region, () -> {
            CallerContext policies = accessKeyId == null ? null : iam.resolveCallerContext(accessKeyId);
            Optional<CallerArns> session = accessKeyId == null ? Optional.empty() : iam.resolveCallerArns(accessKeyId);
            if (policies == null || session.isEmpty()) {
                return Optional.of("There is no session of a role to perform " + operation + ".");
            }
            String partition = AwsArnUtils.parse(session.get().principalArn()).partition();
            if (inAnotherPartition(partition, region)) {
                return Optional.of("The role " + session.get().principalArn() + " is not in the partition of Region "
                        + region + ".");
            }
            String calledIn = AwsPartitions.regionCalled(operation.substring(0, operation.indexOf(':')), region);
            return roleAccess.requestRefusalAs(operation, SentRequest.json(request), partition, calledIn, ownerAccount,
                    (check, context) -> roleAccess.sessionRefusal(policies, session.get(), check.action(),
                            check.resource(), calledIn, context, request),
                    roleAccess.sessionHeldDecision(policies, session.get()));
        });
    }

    private static boolean inAnotherPartition(String partition, String region) {
        return AwsPartitions.forRegion(region).filter(published -> !published.id().equals(partition)).isPresent();
    }
}
