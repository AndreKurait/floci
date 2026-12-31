package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.GetStackOutputRoleAuthorizer.ExecutionIdentity;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Optional;
import java.util.function.UnaryOperator;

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
     * take for a request they check nobody for: an operation that names no caller is one they refuse, and so is a stack
     * set instance whose execution role there is not to be assumed. Only what the service checks is refused then, not
     * every database of the operation.
     */
    public Caller caller(String region) {
        if (!iamEnforcementFilter.enforces()) {
            return null;
        }
        Optional<Caller.Session> known;
        try {
            known = roleAuthorizer.reader(regionResolver.getAccountId(), regionResolver.partitionForRegion(region));
        } catch (AwsException e) {
            return UNKNOWN;
        }
        return known.isPresent() ? known.get() : UNKNOWN;
    }

    /**
     * The ARN of the IAM user or role the stack operation being run acts as, whether or not IAM enforcement is on, for
     * a resource that records who created it, such as an EKS cluster: its execution role, or its caller without one
     * ("By default, CloudFormation uses a temporary session that it generates from your user credentials for stack
     * operations"). Null for the root of an account, for an operation that names no credential, and for a principal of
     * another account, as the administrator of a stack set whose execution role is not to be assumed is.
     */
    public String principalArn() {
        return CloudFormationExecutionScope.checked().map(identity -> identity.caller().userOrRoleArn())
                .filter(arn -> regionResolver.getAccountId().equals(AwsArnUtils.parse(arn).accountId()))
                .orElse(null);
    }

    /**
     * The permissions boundary the delegation behind the Cloud Control request being served puts on the roles it makes
     * or changes, or null, whether or not IAM enforcement is on. The request is carried out after it was answered.
     */
    public String delegatedRoleBoundary(String accountId, String region) {
        return roleAuthorizer.captureCaller(accountId, regionResolver.partitionForRegion(region)).roleBoundaryArn();
    }

    /**
     * Has what the Cloud Control request being served sets off run as {@code roleArn}, or as the request's caller without one, on
     * whatever thread it runs later: {@link #caller} then answers with that identity there. Nothing changes with IAM
     * enforcement off.
     *
     * @throws AwsException where CloudFormation may not assume the role
     */
    public UnaryOperator<Runnable> asRequested(String roleArn, String accountId, String region) {
        if (!iamEnforcementFilter.enforces()) {
            return UnaryOperator.identity();
        }
        String partition = regionResolver.partitionForRegion(region);
        ExecutionIdentity identity = roleAuthorizer.executionIdentity(roleArn, accountId, null, partition,
                roleAuthorizer.captureCaller(accountId, partition).throughCloudControl());
        return operation -> () -> CloudFormationExecutionScope.run(identity, operation);
    }
}
