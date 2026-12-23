package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.cloudformation.GetStackOutputRoleAuthorizer.ExecutionIdentity;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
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
    private static final String PASS_ROLE = "iam:PassRole";

    private final GetStackOutputRoleAuthorizer roleAuthorizer;
    private final IamEnforcementFilter iamEnforcementFilter;
    private final RegionResolver regionResolver;
    private final RoleResourceAccessAuthorizer roleAccess;

    @Inject
    public CfnOperationCaller(GetStackOutputRoleAuthorizer roleAuthorizer, IamEnforcementFilter iamEnforcementFilter,
                              RegionResolver regionResolver, RoleResourceAccessAuthorizer roleAccess) {
        this.roleAuthorizer = roleAuthorizer;
        this.iamEnforcementFilter = iamEnforcementFilter;
        this.regionResolver = regionResolver;
        this.roleAccess = roleAccess;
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
     * Refuses a stack whose {@link #caller} may not pass a role that {@code operation} is given, as the same request
     * made directly is refused: it needs {@code iam:PassRole} on each role the generated table says {@code operation}
     * passes, with {@code iam:PassedToService} naming the service it goes to. A member the table reads no role of is
     * refused, as nothing says who may pass it. Nothing is checked with IAM enforcement off.
     *
     * @param operation the operation the provisioner has its service perform, as {@code <namespace>:<Operation>}
     * @param form      the members of a Query request for it that name roles, by the name the request gives them; one
     *                  with a null value is a role the request does not name
     * @throws AwsException {@code AccessDenied} when it may not, or when the operation names no caller
     */
    public void requireMayPassRoles(String operation, Map<String, String> form, String region) {
        if (!iamEnforcementFilter.enforces()) {
            return;
        }
        form.forEach((member, role) -> {
            if (role != null && !role.isBlank()) {
                requireMayPassRole(operation, member, role, region);
            }
        });
    }

    private void requireMayPassRole(String operation, String member, String role, String region) {
        if (!(caller(region) instanceof Caller.Session session) || session.policies() == null
                || session.session() == null) {
            throw new AwsException("AccessDenied", "The request names no caller.", 403);
        }
        AtomicBoolean decided = new AtomicBoolean();
        Optional<String> refusal = roleAccess.requestRefusalAs(operation, new SentRequest(null, Map.of(member, role)),
                regionResolver.partitionForRegion(region), region, regionResolver.getAccountId(),
                (check, conditions) -> {
                    if (!PASS_ROLE.equals(check.action())) {
                        return Optional.empty();
                    }
                    decided.set(true);
                    return roleAccess.sessionRefusal(session.policies(), session.session(), check.action(),
                            check.resource(), region, asCalled(conditions), null);
                });
        if (refusal.isPresent() || !decided.get()) {
            throw new AwsException("AccessDenied",
                    refusal.orElse(member + " " + role + " names no role that can be passed."), 403);
        }
    }

    /**
     * {@code conditions} with what a request for the {@link #caller} says of how it was made. For the caller of the
     * operation CloudFormation makes it with a forward access session, so {@code aws:ViaAWSService} is true and
     * {@code aws:CalledVia} names CloudFormation, as here for Cloud Control too, of which no AWS page says it. An
     * execution role is a session of CloudFormation's own, whose requests are direct ones.
     */
    private Map<String, List<String>> asCalled(Map<String, List<String>> conditions) {
        return roleAuthorizer.forwardsCaller()
                ? IamEnforcementFilter.withForwardedCall(conditions, ServicePrincipals.of("cloudformation")) : conditions;
    }

    /**
     * Has what the request being served sets off run as {@code roleArn}, or as the request's caller without one, on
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
                roleAuthorizer.captureCaller(accountId, partition));
        return operation -> () -> CloudFormationExecutionScope.run(identity, operation);
    }
}
