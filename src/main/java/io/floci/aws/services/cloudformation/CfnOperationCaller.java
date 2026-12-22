package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Optional;

/**
 * Who the service a provisioner calls for a stack checks, where that service checks the caller of its own API for what
 * it does for them, such as storing a managed password: the stack's execution role, or the caller of the operation
 * being run without one ({@link GetStackOutputRoleAuthorizer#reader}), as {@link CfnReadAccess} reads for a stack.
 */
@ApplicationScoped
public class CfnOperationCaller {

    /** Who an operation is made for where nothing says: named by no ARN, so whoever checks it refuses it. */
    private static final Caller UNKNOWN = Caller.session(null, null);

    private final GetStackOutputRoleAuthorizer roleAuthorizer;
    private final IamEnforcementFilter iamEnforcementFilter;
    private final RegionResolver regionResolver;

    @Inject
    public CfnOperationCaller(GetStackOutputRoleAuthorizer roleAuthorizer, IamEnforcementFilter iamEnforcementFilter,
                              RegionResolver regionResolver) {
        this.roleAuthorizer = roleAuthorizer;
        this.iamEnforcementFilter = iamEnforcementFilter;
        this.regionResolver = regionResolver;
    }

    /**
     * The caller of a request to a service in {@code region}. Null with IAM enforcement off alone, which the services
     * take for a request they check nobody for: an operation that names no caller is one they refuse.
     */
    public Caller caller(String region) {
        if (!iamEnforcementFilter.enforces()) {
            return null;
        }
        Optional<Caller.Session> known = roleAuthorizer.reader(regionResolver.getAccountId(),
                regionResolver.partitionForRegion(region));
        return known.isPresent() ? known.get() : UNKNOWN;
    }
}
