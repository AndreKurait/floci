package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SentRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Optional;

/**
 * Decides a request a service makes as a customer's role it assumes: the role exists, belongs to the account the
 * service acts for and trusts the service ({@link ServiceRoleAuthorizer}), and the same request made directly as the
 * role is allowed by its policies and the resource's own ({@link RoleResourceAccessAuthorizer#requestRefusal}).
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
     */
    public record ServiceRole(String arn, String accountId, String servicePrincipal, String sourceArn) {
    }

    private final EmulatorConfig config;
    private final ServiceRoleAuthorizer serviceRoles;
    private final RoleResourceAccessAuthorizer roleAccess;

    @Inject
    public ServiceRoleRequestAuthorizer(EmulatorConfig config, ServiceRoleAuthorizer serviceRoles,
                                        RoleResourceAccessAuthorizer roleAccess) {
        this.config = config;
        this.serviceRoles = serviceRoles;
        this.roleAccess = roleAccess;
    }

    /**
     * Returns why {@code role} may not make {@code request}, the JSON request for {@code operation} as
     * {@code <namespace>:<Operation>}, or empty when it may. A resource the request names by name is
     * {@code ownerAccount}'s in {@code region}: the role's own account, or the one the ARN of a shared resource names,
     * whose resource policy then has to allow the role too.
     */
    public Optional<String> refusal(ServiceRole role, String operation, JsonNode request, String ownerAccount,
                                    String region) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        if (role.arn() == null || role.arn().isBlank()) {
            return Optional.of("No role is configured to perform " + operation + ".");
        }
        Optional<String> refusal = serviceRoles.refusal(role.arn(), role.accountId(), role.servicePrincipal(),
                role.sourceArn(), List.of());
        if (refusal.isPresent()) {
            return refusal;
        }
        String partition = AwsArnUtils.parse(role.arn()).partition();
        if (AwsPartitions.forRegion(region).filter(published -> !published.id().equals(partition)).isPresent()) {
            return Optional.of("The role " + role.arn() + " is not in the partition of Region " + region + ".");
        }
        return RequestScopes.callAsService(ownerAccount, region, () -> roleAccess.requestRefusal(role.arn(), operation,
                SentRequest.json(request), partition, region, ownerAccount));
    }
}
