package io.floci.aws.services.cloudformation;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.StsResourceType;
import io.floci.aws.services.iam.AccessDeniedMessages;
import io.floci.aws.services.iam.AccessDeniedMessages.PolicyType;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator.TrustDecision;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourceAccountRelationship;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.IamPolicyEvaluator.SimulationDecision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.ScpProvider;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import static io.floci.aws.core.common.auth.SigV4RequestValidator.LEGACY_ACCESS_KEY_ID;

/**
 * Decides whether CloudFormation may read another stack's outputs through the role a
 * {@code Fn::GetStackOutput} names. On AWS CloudFormation assumes the role as the stack's
 * execution role, or without one as the caller of the stack operation. The selected identity is
 * captured before asynchronous execution; the output reader's trust, identity policies,
 * permissions boundary, session policy and SCPs are evaluated using the shared IAM evaluators.
 */
@ApplicationScoped
public class GetStackOutputRoleAuthorizer {

    private static final String DESCRIBE_STACKS = IamAuthorizedActions.actionFor("cloudformation", "DescribeStacks");
    private static final String ROLE_SESSION_NAME = "sts:RoleSessionName";
    private static final String SESSION_NAME = "GetStackOutput";
    private static final String SERVICE_CALL_SESSION = "ServiceCall";
    /** The role a self-managed StackSet's instance deploys as in its target account unless the StackSet names another. */
    static final String STACK_SET_EXECUTION_ROLE = "AWSCloudFormationStackSetExecutionRole";
    /** The role that assumes it, in the administrator account, unless the StackSet names another. */
    static final String STACK_SET_ADMINISTRATION_ROLE = "AWSCloudFormationStackSetAdministrationRole";
    /** What the role a service-managed StackSet makes in each target account is named, before an id of its own. */
    static final String SERVICE_MANAGED_EXECUTION_ROLE_PREFIX = "stacksets-exec-";
    private static final String ROOT_ALLOW =
            "{\"Statement\":{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}}";

    /**
     * What the identity was made from. {@code NO_KEY}: the operation names no credential, so its caller is made up
     * as the account's root and is no one to read as. {@code LEGACY_KEY}: the credential is the default
     * {@code test} key, which request enforcement lets through unchecked as the account's root stand-in.
     * {@code EXECUTION_ROLE}: a role CloudFormation assumes itself, the stack's service role or a StackSet instance's
     * execution role, whose requests are no calls it forwards for the caller.
     * {@code NO_EXECUTION_ROLE}: a StackSet instance whose execution role the administration role cannot assume, so
     * there is no one to read as there. It is named as that role, which holds nothing.
     */
    public enum Basis { RESOLVED, NO_KEY, LEGACY_KEY, EXECUTION_ROLE, NO_EXECUTION_ROLE }

    /**
     * An operation carries its principal and permission ceilings, never the request's credentials.
     * {@code cloudControl}: it is a request of Cloud Control and not a stack operation.
     * {@code roleBoundaryArn}: the permissions boundary each role the operation makes or changes carries, which the
     * delegation of whoever asked for it registers ({@link IamService#delegatedRoleBoundaryArn}), or null.
     */
    public record ExecutionIdentity(CallerArns caller, CallerContext policies, boolean signatureVerified, Basis basis,
                                    boolean cloudControl, String roleBoundaryArn) {
        public ExecutionIdentity {
            Objects.requireNonNull(basis, "basis");
            if (policies != null) {
                policies = new CallerContext(
                        policies.identityPolicies() == null ? null : List.copyOf(policies.identityPolicies()),
                        policies.sessionPolicyDocument(), policies.boundaryPolicyDocument(),
                        policies.scpLevels() == null ? null
                                : policies.scpLevels().stream().map(List::copyOf).toList(),
                        policies.principalArn(), policies.identityPolicySources() == null ? null
                                : List.copyOf(policies.identityPolicySources()),
                        policies.managedSessionPolicyDocuments(), policies.verifiedIdentityContext());
            }
        }

        public ExecutionIdentity(CallerArns caller, CallerContext policies, boolean signatureVerified, Basis basis) {
            this(caller, policies, signatureVerified, basis, false, null);
        }

        public ExecutionIdentity(CallerArns caller, CallerContext policies, boolean signatureVerified) {
            this(caller, policies, signatureVerified, Basis.RESOLVED);
        }

        public ExecutionIdentity(CallerArns caller, CallerContext policies) {
            this(caller, policies, false);
        }

        ExecutionIdentity throughCloudControl() {
            return new ExecutionIdentity(caller, policies, signatureVerified, basis, true, roleBoundaryArn);
        }

        /** This identity for an operation whose roles carry {@code boundaryArn}, or as it is where that is null. */
        ExecutionIdentity withRoleBoundary(String boundaryArn) {
            return boundaryArn == null ? this
                    : new ExecutionIdentity(caller, policies, signatureVerified, basis, cloudControl, boundaryArn);
        }
    }

    private final IamService iamService;
    private final AssumeRolePolicyEvaluator trustEvaluator;
    private final IamPolicyEvaluator policyEvaluator;
    private final EmulatorConfig config;
    private final CloudFormationServiceRole serviceRoles;
    private final RequestContext requestContext;
    private final Instance<ScpProvider> scpProvider;

    @Inject
    public GetStackOutputRoleAuthorizer(IamService iamService, AssumeRolePolicyEvaluator trustEvaluator,
                                        IamPolicyEvaluator policyEvaluator, EmulatorConfig config,
                                        ServiceRoleAuthorizer serviceRoles, RequestContext requestContext,
                                        Instance<ScpProvider> scpProvider) {
        this.iamService = iamService;
        this.trustEvaluator = trustEvaluator;
        this.policyEvaluator = policyEvaluator;
        this.config = config;
        this.serviceRoles = new CloudFormationServiceRole(serviceRoles);
        this.requestContext = requestContext;
        this.scpProvider = scpProvider;
    }

    /** Capture the API caller while its request scope and temporary-session restrictions are available. */
    public ExecutionIdentity captureCaller(String accountId, String partition) {
        String accessKey = null;
        try {
            accessKey = requestContext.getAccessKeyId();
        } catch (ContextNotActiveException expected) {
            // Internal stack operations can run without an HTTP request.
        }
        CallerArns caller = accessKey == null ? null : iamService.resolveCallerArns(accessKey).orElse(null);
        CallerContext policies = accessKey == null ? null : iamService.resolveCallerContext(accessKey);
        boolean signatureVerified = caller != null && policies != null
                && requestContext.isSignatureVerifiedFor(accessKey);
        Basis basis = accessKey == null ? Basis.NO_KEY
                : caller == null && LEGACY_ACCESS_KEY_ID.equals(accessKey) ? Basis.LEGACY_KEY : Basis.RESOLVED;
        if (caller == null) {
            if (accessKey != null) {
                iamService.refuseEndedSession(accessKey);
            }
            caller = CallerArns.accountRoot(
                    AwsArnUtils.Arn.global(partition, "iam", accountId, IamResourceType.ROOT.prefix()).toString(), accountId);
        }
        if (policies == null) {
            policies = CallerContext.of(accessKey == null || accountId.equals(accessKey)
                    ? List.of(ROOT_ALLOW) : List.of());
        }
        if (accessKey != null) {
            policies = policies.withIdentityPolicies(iamService.limitsOfRequestsMadeFor(accessKey));
        }
        if (signatureVerified) {
            policies = policies.withScpLevels(iamService.effectiveScpLevels(
                    AwsArnUtils.parse(caller.principalArn()).accountId()));
        }
        ExecutionIdentity identity = new ExecutionIdentity(caller, policies, signatureVerified, basis);
        return accessKey == null ? identity
                : identity.withRoleBoundary(iamService.delegatedRoleBoundaryArn(accessKey).orElse(null));
    }

    /**
     * The identity a read CloudFormation makes for a stack is checked as, such as that of a dynamic reference or of a
     * parameter of an SSM type: the execution role or the caller of the operation being run, else the caller of the
     * request being served. Empty where neither is known, as on a thread that serves no request and runs no stack
     * operation, or where the operation was started with no credential (a service-managed stack set's automatic
     * deployment): such a read is refused, never made as the account's root. The default {@code test} key is
     * read as the account's root, as request enforcement lets it through unchecked, under the account's service
     * control policies.
     */
    public Optional<Caller.Session> reader(String accountId, String partition) {
        return actingIdentity(accountId, partition)
                .map(identity -> new Caller.Session(policies(identity), identity.caller()));
    }

    private Optional<ExecutionIdentity> actingIdentity(String accountId, String partition) {
        ExecutionIdentity identity = CloudFormationExecutionScope.checked().orElse(null);
        if (identity == null && requestSignedBy() != null) {
            identity = captureCaller(accountId, partition);
        }
        if (identity == null) {
            return Optional.empty();
        }
        return switch (identity.basis()) {
            case NO_KEY -> Optional.empty();
            case NO_EXECUTION_ROLE -> throw new AwsException("AccessDeniedException",
                    "CloudFormation cannot assume " + identity.caller().principalArn()
                            + " for the StackSet instance in this account: the role is missing or does not trust"
                            + " the administrator.", 400);
            case LEGACY_KEY -> Optional.of(new ExecutionIdentity(identity.caller(), CallerContext.accountRoot()));
            case RESOLVED, EXECUTION_ROLE -> Optional.of(identity);
        };
    }

    /**
     * Whether what CloudFormation asks a service for the operation being run is a call it forwards for the operation's
     * caller, with the caller's own permissions ({@code aws:ViaAWSService} and {@code aws:CalledVia}), and not one of
     * a role it assumed.
     */
    public boolean forwardsCaller() {
        return CloudFormationExecutionScope.checked()
                .map(identity -> identity.basis() != Basis.EXECUTION_ROLE).orElse(true);
    }

    /**
     * The caller of a request a service makes as {@code roleArn} with no signed request of its own, as Step Functions
     * makes a task's as the state machine's role. Null without IAM enforcement, which checks nobody.
     */
    ExecutionIdentity serviceCaller(String roleArn, String partition) {
        return enforced() ? roleSession(roleArn, SERVICE_CALL_SESSION, partition) : null;
    }

    /**
     * The identity a StackSet instance in {@code accountId} is deployed as: the execution role CloudFormation assumes
     * there, never the administrator's own caller, which holds no grant in the target account. With self-managed
     * permissions that is the role the StackSet names, or {@value #STACK_SET_EXECUTION_ROLE}, assumed as
     * {@link #stackSetRoleRefusal} says; with service-managed ones the role StackSets makes in
     * each target account, which has administrator permissions there whoever set the deployment off, so an automatic
     * deployment too ("StackSets attaches the AdministratorAccess policy to this role",
     * https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/stacksets-concepts.html). Without IAM enforcement
     * the administrator's identity stands, as nothing is checked. A self-managed StackSet's administrator that names
     * no credential stays unnamed; a role that cannot be assumed is no one to deploy as either. The roles the instance
     * makes carry the boundary of the administrator's delegation, or else the one the StackSet was given.
     */
    public ExecutionIdentity stackSetInstanceIdentity(String accountId, String partition, String region,
                                                      ExecutionIdentity administrator, StackSetRoles roles) {
        return stackSetInstance(accountId, partition, region, administrator, roles)
                .withRoleBoundary(roles.roleBoundaryArn()).withRoleBoundary(administrator.roleBoundaryArn());
    }

    private ExecutionIdentity stackSetInstance(String accountId, String partition, String region,
                                               ExecutionIdentity administrator, StackSetRoles roles) {
        if (!enforced()) {
            return administrator;
        }
        if (roles.serviceManaged()) {
            return serviceManagedIdentity(accountId, partition, administrator);
        }
        if (administrator.basis() == Basis.NO_KEY) {
            return administrator;
        }
        String roleArn = executionRoleArn(accountId, partition, roles);
        if (stackSetRoleRefusal(accountId, partition, region, administrator, roles).isPresent()) {
            CallerArns role = roleSession(roleArn, CfnHandlerRefusals.sessionName(), partition).caller();
            return new ExecutionIdentity(role, CallerContext.of(List.of()), false, Basis.NO_EXECUTION_ROLE);
        }
        return asRole(roleArn, accountId, partition, administrator);
    }

    /**
     * Why a self-managed StackSet's instance in {@code accountId} cannot be deployed or removed, as AWS says it in the
     * instance's {@code StatusReason}: the administration role of the StackSet's account is missing or does not trust
     * CloudFormation, or the execution role of the target account is missing or not to be assumed by the administration
     * role, which needs {@code sts:AssumeRole} on it and has to be trusted by it
     * (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/stacksets-prereqs-self-managed.html). Each is the
     * role the StackSet names, or the default one. Empty where both can be assumed, without IAM enforcement, with
     * service-managed permissions, and for an administrator that names no credential.
     */
    public Optional<String> stackSetRoleRefusal(String accountId, String partition, String region,
                                                ExecutionIdentity administrator, StackSetRoles roles) {
        if (!enforced() || roles.serviceManaged() || administrator.basis() == Basis.NO_KEY) {
            return Optional.empty();
        }
        String administratorAccount = AwsArnUtils.parse(administrator.caller().principalArn()).accountId();
        String administrationRoleArn = roles.administrationRoleArn() != null ? roles.administrationRoleArn()
                : roleArn(administratorAccount, partition, STACK_SET_ADMINISTRATION_ROLE);
        if (serviceRoles.refusal(administrationRoleArn, administratorAccount, roles.stackSetArn()).isPresent()) {
            return Optional.of("Account " + administratorAccount + " should have '" + roleName(administrationRoleArn)
                    + "' role with trust relationship to CloudFormation service.");
        }
        ExecutionIdentity administration =
                asRole(administrationRoleArn, administratorAccount, partition, administrator);
        String executionRoleArn = executionRoleArn(accountId, partition, roles);
        Map<String, List<String>> context = assumeContext(administration, executionRoleArn, region,
                Map.of(IamPolicyEvaluator.UNKNOWN_KEYS, List.of(ROLE_SESSION_NAME)));
        if (role(executionRoleArn, partition)
                .filter(role -> mayAssume(administration, role, executionRoleArn, context)).isEmpty()) {
            return Optional.of("Account " + accountId + " should have '" + roleName(executionRoleArn)
                    + "' role with trust relationship to Role '" + roleName(administrationRoleArn) + "'.");
        }
        return Optional.empty();
    }

    /** The administrator StackSets acts as in {@code accountId}, bounded by the account's service control policies. */
    private ExecutionIdentity serviceManagedIdentity(String accountId, String partition,
                                                     ExecutionIdentity administrator) {
        String id = UUID.nameUUIDFromBytes(accountId.getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
        String roleArn = AwsArnUtils.Arn.global(partition, "iam", accountId,
                IamResourceType.ROLE.prefix() + SERVICE_MANAGED_EXECUTION_ROLE_PREFIX + id).toString();
        CallerContext policies = CallerContext.accountRoot().withScpLevels(iamService.effectiveScpLevels(accountId));
        return new ExecutionIdentity(roleSession(roleArn, CfnHandlerRefusals.sessionName(), partition).caller(), policies,
                administrator.signatureVerified(), Basis.EXECUTION_ROLE);
    }

    private static String executionRoleArn(String accountId, String partition, StackSetRoles roles) {
        return roleArn(accountId, partition,
                roles.executionRoleName() != null ? roles.executionRoleName() : STACK_SET_EXECUTION_ROLE);
    }

    private static String roleArn(String accountId, String partition, String name) {
        return AwsArnUtils.Arn.global(partition, "iam", accountId, IamResourceType.ROLE.prefix() + name).toString();
    }

    private static String roleName(String roleArn) {
        String resource = AwsArnUtils.parse(roleArn).resource();
        return resource.substring(resource.lastIndexOf('/') + 1);
    }

    /** The access key of the request this thread serves, null where it serves none or the request carries none. */
    private String requestSignedBy() {
        try {
            return requestContext.getAccessKeyId();
        } catch (ContextNotActiveException expected) {
            // No request is being served: the caller is that of the stack operation, if any.
            return null;
        }
    }

    /** RoleARN belongs to this stack's account and must be assumable by CloudFormation. */
    public void validateExecutionRole(String roleArn, String accountId, String stackId, String partition) {
        if (roleArn == null) {
            return;
        }
        if (!AwsArnUtils.isArn(roleArn)) {
            throw CfnHandlerRefusals.unassumableRole(roleArn);
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(roleArn);
        if (!"iam".equals(parsed.service()) || !parsed.resource().startsWith(IamResourceType.ROLE.prefix())
                || !accountId.equals(parsed.accountId()) || !partition.equals(parsed.partition())) {
            throw CfnHandlerRefusals.unassumableRole(roleArn);
        }
        serviceRoles.requireAssumable(roleArn, accountId, stackId);
    }

    public ExecutionIdentity executionIdentity(String roleArn, String accountId, String stackId,
                                                String partition, ExecutionIdentity caller) {
        if (roleArn == null) {
            return caller;
        }
        validateExecutionRole(roleArn, accountId, stackId, partition);
        return asRole(roleArn, accountId, partition, caller);
    }

    private ExecutionIdentity asRole(String roleArn, String accountId, String partition, ExecutionIdentity caller) {
        ExecutionIdentity role = roleSession(roleArn, CfnHandlerRefusals.sessionName(), partition);
        CallerContext policies = role.policies().withScpLevels(iamService.effectiveScpLevels(accountId));
        return new ExecutionIdentity(role.caller(), policies, caller != null && caller.signatureVerified(),
                Basis.EXECUTION_ROLE).withRoleBoundary(caller == null ? null : caller.roleBoundaryArn());
    }

    /** Returns the reader's account after evaluating the actual executing principal's AssumeRole. */
    public String assume(String roleArn, ExecutionIdentity identity, String region, String partition) {
        return assume(roleArn, identity, partition, () -> assumeContext(identity, roleArn, region));
    }

    /**
     * The account of {@code roleArn}, a role a resource names for what CloudFormation does in another account, once the
     * operation's execution role or caller has assumed it in {@code region}. {@code asCalled} adds what the condition
     * keys say of how the request was made. No AWS page names the session, so an Allow on its name does not hold.
     *
     * @throws AwsException {@code AccessDenied} when it may not be assumed, or is not there
     */
    String assumeForResource(String roleArn, String accountId, String region, String partition,
                             UnaryOperator<Map<String, List<String>>> asCalled) {
        ExecutionIdentity identity = enforced()
                ? actingIdentity(accountId, partition).orElseThrow(() ->
                        new AwsException("AccessDenied", "The request names no caller.", 403))
                : CloudFormationExecutionScope.checked().orElseGet(() -> captureCaller(accountId, partition));
        return assume(roleArn, identity, partition, () -> asCalled.apply(assumeContext(identity, roleArn, region,
                Map.of(IamPolicyEvaluator.UNKNOWN_KEYS, List.of(ROLE_SESSION_NAME)))));
    }

    private String assume(String roleArn, ExecutionIdentity identity, String partition,
                          Supplier<Map<String, List<String>>> context) {
        Optional<IamRole> role = role(roleArn, partition);
        if (role.isEmpty() || (enforced() && !mayAssume(identity, role.get(), roleArn, context.get()))) {
            throw new AwsException("AccessDenied", CloudFormationTemplateEngine.sdkErrorMessage(
                    AccessDeniedMessages.notAuthorized(identity.caller().callerArn(),
                            IamAuthorizedActions.actionFor("sts", "AssumeRole"), roleArn, null),
                    "AWSSecurityTokenService", 403, "AccessDenied"), 403);
        }
        return AwsArnUtils.parse(roleArn).accountId();
    }

    private Map<String, List<String>> assumeContext(ExecutionIdentity identity, String roleArn, String region) {
        return assumeContext(identity, roleArn, region, Map.of(ROLE_SESSION_NAME, List.of(SESSION_NAME)));
    }

    private Map<String, List<String>> assumeContext(ExecutionIdentity identity, String roleArn, String region,
                                                    Map<String, List<String>> session) {
        String callerAccount = AwsArnUtils.parse(identity.caller().principalArn()).accountId();
        String roleAccount = AwsArnUtils.parse(roleArn).accountId();
        Map<String, List<String>> context = IamConditionContextResolver.withGlobalContext(
                session, roleArn, region, callerAccount, roleAccount);
        identity.caller().putPrincipalKeys(context);
        return context;
    }

    private boolean mayAssume(ExecutionIdentity identity, IamRole role, String roleArn,
                              Map<String, List<String>> context) {
        String callerAccount = AwsArnUtils.parse(identity.caller().principalArn()).accountId();
        String roleAccount = AwsArnUtils.parse(roleArn).accountId();
        TrustDecision trust = trustEvaluator.decideAssumeRole(role, identity.caller(), callerAccount, context);
        if (trust != TrustDecision.ALLOW && trust != TrustDecision.ALLOW_ACCOUNT) {
            return false;
        }
        ResourcePolicyDecision grant = trust == TrustDecision.ALLOW
                ? ResourcePolicyDecision.ALLOW : ResourcePolicyDecision.ALLOW_ACCOUNT;
        ResourceAccountRelationship relationship = callerAccount.equals(roleAccount)
                ? ResourceAccountRelationship.SAME_ACCOUNT : ResourceAccountRelationship.CROSS_ACCOUNT;
        return policyEvaluator.evaluateResolvedResourcePolicy(policies(identity), grant, relationship,
                "sts:AssumeRole", roleArn, context) == Decision.ALLOW;
    }

    /** An explicit output-reader role uses the GetStackOutput session, after AssumeRole succeeded. */
    public void requireDescribeStacks(String roleArn, String stackId, String partition) {
        requireDescribeStacks(roleSession(roleArn, SESSION_NAME, partition), stackId);
    }

    /** Without a reader RoleArn, DescribeStacks uses the operation's execution role or caller. */
    public void requireDescribeStacks(ExecutionIdentity identity, String stackId) {
        if (!enforced()) {
            return;
        }
        AwsArnUtils.Arn stack = AwsArnUtils.parse(stackId);
        String callerAccount = AwsArnUtils.parse(identity.caller().principalArn()).accountId();
        if (!callerAccount.equals(stack.accountId())) {
            // A stack has no resource-based policy, so an identity policy alone never reaches a stack of another
            // account. The callers resolve the stack in the caller's own account, so this is defence in depth
            // against a caller whose account differs from the one the request was routed to.
            throw new AwsException("AccessDenied", CloudFormationTemplateEngine.sdkErrorMessage(
                    AccessDeniedMessages.notAuthorized(identity.caller().callerArn(), DESCRIBE_STACKS, stackId,
                            PolicyType.RESOURCE_BASED_POLICY.noAllow(DESCRIBE_STACKS)),
                    "AmazonCloudFormation", 403, "AccessDenied"), 403);
        }
        Map<String, List<String>> context = IamConditionContextResolver.withGlobalContext(
                IamConditionContextResolver.regionCalledContext(stack.region()), stackId, stack.region(), callerAccount, stack.accountId());
        identity.caller().putPrincipalKeys(context);
        SimulationDecision decision = policyEvaluator.simulatePrincipalPolicy(
                policies(identity), DESCRIBE_STACKS, stackId, context);
        if (decision == SimulationDecision.ALLOWED) {
            return;
        }
        throw new AwsException("AccessDenied", CloudFormationTemplateEngine.sdkErrorMessage(
                AccessDeniedMessages.notAuthorized(identity.caller().callerArn(), DESCRIBE_STACKS, stackId,
                        PolicyType.IDENTITY_BASED_POLICY.refusal(decision, DESCRIBE_STACKS, null)),
                "AmazonCloudFormation", 403, "AccessDenied"), 403);
    }

    private ExecutionIdentity roleSession(String roleArn, String sessionName, String partition) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(roleArn);
        String session = AwsArnUtils.Arn.global(partition, "sts", arn.accountId(),
                StsResourceType.ASSUMED_ROLE.prefix() + roleName(roleArn) + "/" + sessionName).toString();
        IamRole role = role(roleArn, partition).orElse(null);
        CallerContext policies = role == null ? CallerContext.of(List.of())
                : iamService.resolvePrincipalContext(roleArn);
        CallerArns principal = new CallerArns(session, roleArn, CallerArns.TYPE_ASSUMED_ROLE,
                role == null ? null : role.getRoleId() + ":" + sessionName, null,
                policies.boundaryPolicyDocument() != null, null, role == null ? Map.of() : role.getTags());
        return new ExecutionIdentity(principal, policies);
    }

    private CallerContext policies(ExecutionIdentity identity) {
        String account = AwsArnUtils.parse(identity.caller().principalArn()).accountId();
        List<List<String>> scps = scpProvider.isResolvable()
                ? scpProvider.get().effectiveScpLevels(account) : null;
        return identity.policies().withPrincipalArn(identity.caller().callerArn()).withScpLevels(scps);
    }

    private boolean enforced() {
        return config.services().iam().enforcementEnabled();
    }

    /** The role {@code roleArn} names, matched as STS {@code AssumeRole} matches a role ARN. */
    private Optional<IamRole> role(String roleArn, String partition) {
        if (!AwsArnUtils.isArn(roleArn)) {
            return Optional.empty();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(roleArn);
        if (!"iam".equals(arn.service()) || !partition.equals(arn.partition())
                || !arn.resource().startsWith(IamResourceType.ROLE.prefix())) {
            return Optional.empty();
        }
        String roleName = arn.resource().substring(arn.resource().lastIndexOf('/') + 1);
        return iamService.findRole(arn.accountId(), roleName)
                .filter(role -> IamService.roleArnMatches(roleArn, role));
    }
}
