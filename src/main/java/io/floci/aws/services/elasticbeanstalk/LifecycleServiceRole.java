package io.floci.aws.services.elasticbeanstalk;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer.Permission;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The service role that an application's lifecycle settings name: "the service role under which the application
 * version is deleted" (https://docs.aws.amazon.com/elasticbeanstalk/latest/dg/applications-lifecycle.html).
 */
@ApplicationScoped
class LifecycleServiceRole {

    private static final String SERVICE = "elasticbeanstalk";
    /**
     * The external ID that Elastic Beanstalk assumes a role with, by the trust policy of its default service role
     * (https://docs.aws.amazon.com/elasticbeanstalk/latest/dg/iam-servicerole.html).
     */
    private static final Map<String, List<String>> ASSUME_ROLE_KEYS = Map.of("sts:ExternalId", List.of(SERVICE));

    private final ServiceRoleAuthorizer roles;
    private final RegionResolver regionResolver;

    @Inject
    LifecycleServiceRole(ServiceRoleAuthorizer roles, RegionResolver regionResolver) {
        this.roles = roles;
        this.regionResolver = regionResolver;
    }

    /**
     * Why Elastic Beanstalk may not assume the role and make the call as it; empty when it may, and always while IAM
     * enforcement is off.
     */
    Optional<String> refusal(String roleArn, String namespace, String operation, String resourceArn, String region) {
        return roles.refusalWithRequestKeys(roleArn, regionResolver.getAccountId(), ServicePrincipals.of(SERVICE),
                null, null, ASSUME_ROLE_KEYS, List.of(new Permission(
                        IamAuthorizedActions.actionFor(namespace, operation), resourceArn, region)));
    }
}
