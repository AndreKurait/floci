package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.BeansOnce;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.RequestChecks;
import io.floci.aws.core.common.RequestConditionSpelling;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.iam.AccessDeniedMessages.PolicyType;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator.TrustDecision;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourceAccountRelationship;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.ResourcePolicyProviders;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.ResourceGrant;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Decides a Lambda Task's call to its function. The task calls Invoke as its role: the state
 * machine's execution role (Step Functions Developer Guide, "I can't invoke a Lambda function from
 * another account": the role "must have the right permissions to invoke cross-account Lambda
 * functions"), or the role its {@code Credentials} name, which the execution role must assume
 * first (Developer Guide, Task state "Credentials"). Within one account, the role's policies or the
 * resource's policy can allow a call; across accounts, both have to (IAM User Guide, cross-account
 * policy evaluation logic). The role's permissions boundary and its account's service control
 * policies limit it, and an explicit Deny in any of them refuses it.
 *
 * <p>{@link #authorize} is the same decision for any other integration's call, ahead of which it
 * requires the execution role to exist and to trust Step Functions.
 */
@ApplicationScoped
public class LambdaTaskAuthorizer {

    private static final Logger LOG = Logger.getLogger(LambdaTaskAuthorizer.class);
    // The actions the IAM table authorizes the calls a Lambda task makes as: Lambda's Invoke, which it makes as its
    // role, and STS's AssumeRole, which takes the execution role to the role its Credentials name.
    private static final String INVOKE = IamAuthorizedActions.actionFor("lambda", "Invoke");
    private static final String ASSUME_ROLE = IamAuthorizedActions.stepFunctionsAssumeRoleAction();
    private static final String ANY_RESOURCE = "*";

    private final IamService iamService;
    private final IamPolicyEvaluator evaluator;
    private final AssumeRolePolicyEvaluator trustEvaluator;
    private final Instance<ResourcePolicyProvider> resourcePolicies;
    private final RoleResourceAccessAuthorizer access;
    private final ServiceRoleCallAuthorizer roleSessions;

    public LambdaTaskAuthorizer(IamService iamService, IamPolicyEvaluator evaluator,
                                AssumeRolePolicyEvaluator trustEvaluator,
                                Instance<ResourcePolicyProvider> resourcePolicies,
                                RoleResourceAccessAuthorizer access) {
        this(iamService, evaluator, trustEvaluator, resourcePolicies, access, null);
    }

    @Inject
    public LambdaTaskAuthorizer(IamService iamService, IamPolicyEvaluator evaluator,
                                AssumeRolePolicyEvaluator trustEvaluator,
                                Instance<ResourcePolicyProvider> resourcePolicies,
                                RoleResourceAccessAuthorizer access, ServiceRoleCallAuthorizer roleSessions) {
        this.iamService = iamService;
        this.evaluator = evaluator;
        this.trustEvaluator = trustEvaluator;
        this.resourcePolicies = BeansOnce.of(resourcePolicies);
        this.access = access;
        this.roleSessions = roleSessions;
    }

    /** The same service-owned spelling the shared request authorizer uses. */
    RequestConditionSpelling requestConditionSpellingFor(String operation) {
        return access == null ? null : access.requestConditionSpellingFor(operation);
    }

    /**
     * One IAM action a task's call needs.
     *
     * @param action        the IAM action, such as {@code sqs:SendMessage}
     * @param resourceArn   the resource it acts on, or {@code *} for an action with no resource-level
     *                      permissions. An S3 ARN carries no account: the bucket's owner comes from S3
     * @param conditionKeys the condition keys the integrated service adds to the global ones
     */
    public record Permission(String action, String resourceArn, Map<String, List<String>> conditionKeys) {

        public Permission(String action, String resourceArn) {
            this(action, resourceArn, Map.of());
        }
    }

    /**
     * Decides a task's call to its integrated service, throwing the failure the task records. The
     * execution role has to exist and to trust Step Functions, then to assume the role the task's
     * {@code Credentials} name, if any, and the role the task ends up with has to be allowed every
     * permission.
     *
     * @param credentialsRoleArn the role the task's {@code Credentials} resolved to, or null
     * @param deniedError        the error a refused permission fails with, such as {@code SQS.AmazonSQSException}
     * @throws AslExecutor.FailStateException {@code States.TaskFailed} for an execution role Step Functions cannot
     *         assume and for a refused assumption, {@code States.Permissions} for one of another account, and
     *         {@code deniedError} for a refused permission
     */
    void authorize(StateMachine machine, String credentialsRoleArn, String deniedError, List<Permission> permissions) {
        requireExecutionRole(machine);
        decide(machine, credentialsRoleArn, new TaskPermissions(deniedError, permissions));
    }

    /**
     * As {@link #authorize(StateMachine, String, String, List)}, for the call {@code required} gives, whose
     * role also needs the requests its operation has its service make to another as the role, on what the records of
     * the resources it acts on hold ({@link IamAuthorizedActions#heldUses}): DynamoDB's {@code kms:Decrypt} on the
     * customer managed key of a table a task reads or writes. Such a request refused fails the task with
     * {@code required}'s {@link TaskPermissions#deniedError}, as the integrated service refuses the same request made
     * directly.
     */
    void authorize(StateMachine machine, String credentialsRoleArn, TaskPermissions required) {
        requireExecutionRole(machine);
        decide(machine, credentialsRoleArn, required);
    }

    /**
     * Decides the calls a Distributed Map makes as its execution role, which have no error prefix of their own: a
     * refused permission fails the state with the error given, the one its reader or writer fails with on any other S3
     * failure, or the one a run its role may not start fails with.
     * The execution role has to exist and to trust Step Functions, as for a task, and is refused with
     * {@code States.Permissions}. A Map has no {@code Credentials} to assume.
     *
     * @param refusedError the error a refused permission fails with
     * @throws AslExecutor.FailStateException {@code States.Permissions} for the execution role, and
     *         {@code refusedError} for a refused permission
     */
    void authorizeMap(StateMachine machine, String refusedError, List<Permission> permissions) {
        requireOwnAccountExecutionRole(machine);
        IamRole executionRole = access.role(machine.getRoleArn()).orElseThrow(
                () -> new AslExecutor.FailStateException("States.Permissions",
                        "The execution role " + machine.getRoleArn() + " does not exist."));
        if (!trustsStepFunctions(executionRole, machine.getStateMachineArn())) {
            throw new AslExecutor.FailStateException("States.Permissions",
                    "The execution role " + machine.getRoleArn() + " does not trust Step Functions.");
        }
        decide(machine, null, new TaskPermissions(refusedError, permissions));
    }

    /**
     * The execution role as the caller of a call the machine makes as it, for a service that asks another one as its
     * caller, as Amazon S3 asks AWS KMS to decrypt an object. {@link #authorizeMap} decides the call itself first.
     */
    Caller.Session executionRoleSession(StateMachine machine) {
        IamRole role = access.role(machine.getRoleArn()).orElseThrow(
                () -> new AslExecutor.FailStateException("States.Permissions",
                        "The execution role " + machine.getRoleArn() + " does not exist."));
        return new Caller.Session(iamService.resolvePrincipalContext(role.getArn()), access.serviceSession(role));
    }

    private void decide(StateMachine machine, String credentialsRoleArn, TaskPermissions required) {
        Optional<TaskRoleRefusal> refusal = taskRoleRefusal(machine, credentialsRoleArn, required.permissions(),
                required.operation(), required.request());
        if (refusal.isPresent()) {
            throw refusal.get().assumption() ? NestedTaskCredentials.assumptionDenied(machine, credentialsRoleArn)
                    : required.failure(refusal.get().refused(), refusal.get().reason());
        }
    }

    /**
     * Why the role a task's calls run as, its {@code Credentials} role or else the execution role, may not make a call
     * needing {@code permissions}, as the call cancelling a {@code .sync} task's job, decided as a task's own call is
     * ({@link #taskRoleRefusal}). Empty when it may.
     */
    Optional<String> cancelRefusal(StateMachine machine, String credentialsRoleArn, List<Permission> permissions) {
        return taskRoleRefusal(machine, credentialsRoleArn, permissions, null, null).map(TaskRoleRefusal::reason);
    }

    /**
     * Why the role a task's calls run as may not make calls needing {@code permissions}: the execution role refused the
     * assumption of the {@code Credentials} role, when there is one, or else the role the calls run as, that one or the
     * execution role, refused the first permission, or then a request {@code operation}, where given, has its service
     * make as that role on what the records of the permissions' resources hold
     * ({@link RoleResourceAccessAuthorizer#heldRefusal}), or then a service-linked role {@code request} has its service
     * create as that role ({@link RoleResourceAccessAuthorizer#createdRoleRefusal}). Empty when it may.
     */
    private Optional<TaskRoleRefusal> taskRoleRefusal(StateMachine machine, String credentialsRoleArn,
                                                      List<Permission> permissions, String operation,
                                                      JsonNode request) {
        String effectiveRoleArn = machine.getRoleArn();
        if (credentialsRoleArn != null) {
            Optional<String> assumption = assumeRefusal(machine.getRoleArn(), credentialsRoleArn,
                    machine.getStateMachineArn());
            if (assumption.isPresent()) {
                return Optional.of(new TaskRoleRefusal(true, null, assumption.get()));
            }
            effectiveRoleArn = credentialsRoleArn;
        }
        String callingRoleArn = effectiveRoleArn;
        String region = AwsArnUtils.parse(machine.getStateMachineArn()).region();
        return firstRefused(callingRoleArn, region, permissions)
                .or(() -> access.heldRefusal(callingRoleArn, operation,
                                permissions.stream().map(Permission::resourceArn).toList())
                        .or(() -> access.createdRoleRefusal(callingRoleArn, operation, request, region))
                        .map(reason -> new TaskRoleRefusal(false, null, reason)));
    }

    /**
     * A refusal of the role a task's calls run as, and whether it is the assumption of its Credentials role.
     *
     * @param refused the permission of the task's own that was refused, or null for the assumption and for a request
     *                the task's service makes to another
     */
    private record TaskRoleRefusal(boolean assumption, Permission refused, String reason) {
    }

    /**
     * Why {@code roleArn} may not make a task's calls in {@code region} needing {@code permissions}: the refusal of the
     * first it is not allowed, each decided with its condition keys. Empty when it may.
     */
    Optional<String> firstRefusal(String roleArn, String region, List<Permission> permissions) {
        return firstRefused(roleArn, region, permissions).map(TaskRoleRefusal::reason);
    }

    private Optional<TaskRoleRefusal> firstRefused(String roleArn, String region, List<Permission> permissions) {
        for (Permission permission : permissions) {
            Optional<String> refusal = refusal(roleArn, permission.action(), evaluatedOn(permission.resourceArn()),
                    region, permission.conditionKeys());
            if (refusal.isPresent()) {
                return Optional.of(new TaskRoleRefusal(false, permission, refusal.get()));
            }
        }
        return Optional.empty();
    }

    /**
     * The ARN a permission is evaluated on, the one a direct request is: S3's global bucket namespace reaches a
     * bucket in another partition, whose ARN is in the bucket's partition and not the state machine's.
     */
    private String evaluatedOn(String resourceArn) {
        return ANY_RESOURCE.equals(resourceArn) ? resourceArn : ResourcePolicyProviders.resolveResourceArn(
                resourcePolicies, AwsArnUtils.parse(resourceArn).service(), resourceArn);
    }

    /**
     * The sets of condition keys the same request for {@code operation} made directly gives {@code check}, one of
     * its checks, its resource's aside ({@link RoleResourceAccessAuthorizer#checkContexts}): such as
     * {@code ecs:cluster} on an {@code ecs:RunTask}, read in {@code region} of {@code accountId}.
     */
    List<Map<String, List<String>>> checkContexts(String operation, SentRequest request, String region,
                                                  String accountId, RequestChecks.Check check) {
        return access.checkContexts(operation, request, region, accountId, check);
    }

    /**
     * Requires the execution role Step Functions makes every task's calls as, or assumes a task's {@code Credentials}
     * role as: one of the state machine's own account ({@link #requireOwnAccountExecutionRole}) that exists and trusts
     * Step Functions. The failure is the one AWS's evaluation suite records
     * (behavioral/stepfunctions/check_execution_role_trust_source_arn_naming_another_account_blocks_task.py).
     *
     * @throws AslExecutor.FailStateException {@code States.TaskFailed} for a role Step Functions cannot assume
     */
    void requireExecutionRole(StateMachine machine) {
        requireOwnAccountExecutionRole(machine);
        assumptionRefusal(machine.getRoleArn(), machine.getStateMachineArn()).ifPresent(refusal -> {
            throw new AslExecutor.FailStateException("States.TaskFailed", refusal);
        });
    }

    /**
     * Returns why Step Functions cannot assume {@code roleArn} for the state machine, or nothing when it can: the role
     * exists and its trust policy lets Step Functions assume it.
     */
    Optional<String> assumptionRefusal(String roleArn, String stateMachineArn) {
        return access.role(roleArn).filter(role -> trustsStepFunctions(role, stateMachineArn)).isPresent()
                ? Optional.empty()
                : Optional.of("The principal " + ServicePrincipals.of("states")
                        + " is not authorized to assume the provided role. (role: " + roleArn + ")");
    }

    private boolean trustsStepFunctions(IamRole role, String stateMachineArn) {
        return trustEvaluator.allowsService(role, ServicePrincipals.of("states"), stateMachineArn,
                AwsArnUtils.parse(stateMachineArn).accountId());
    }

    /**
     * Refuses an execution role of another account than the state machine's, which CreateStateMachine and
     * UpdateStateMachine refuse under IAM enforcement, for a state machine stored before: a role can be passed only to
     * a service of its own account.
     *
     * @throws AslExecutor.FailStateException {@code States.Permissions}
     */
    private void requireOwnAccountExecutionRole(StateMachine machine) {
        String roleArn = machine.getRoleArn();
        String owner = AwsArnUtils.parse(machine.getStateMachineArn()).accountId();
        if (roleArn == null || !AwsArnUtils.isArn(roleArn) || !owner.equals(AwsArnUtils.parse(roleArn).accountId())) {
            throw new AslExecutor.FailStateException("States.Permissions",
                    "The execution role " + roleArn + " belongs to another account than the state machine's.");
        }
    }

    /**
     * Returns why {@code roleArn} may not invoke {@code functionArn}, as Lambda's access denied
     * message words it, or nothing when it may.
     *
     * @param functionArn the function, version or alias the task invokes, qualified as it names it
     */
    public Optional<String> refusal(String roleArn, String functionArn) {
        return refusal(roleArn, INVOKE, functionArn);
    }

    /** Applies the task role's identity policies, boundary and SCPs to the requested action. */
    public Optional<String> refusal(String roleArn, String action, String resourceArn) {
        return refusal(roleArn, action, resourceArn, AwsArnUtils.regionOrDefault(resourceArn, null), Map.of());
    }

    /**
     * Decides the call with the condition keys the same request made directly has: the ones the task gives it and
     * those its resource gives it, such as its tags as {@code aws:ResourceTag} or the service's own form of them
     * ({@link RoleResourceAccessAuthorizer#failClosedResourceRefusal}). A call whose resource's keys cannot be read is
     * refused.
     */
    private Optional<String> refusal(String roleArn, String action, String resourceArn, String requestedRegion,
                                     Map<String, List<String>> conditionKeys) {
        return access.failClosedResourceRefusal(roleArn, action, resourceArn, requestedRegion, conditionKeys);
    }

    /**
     * Returns why the execution role {@code executionRoleArn} may not assume {@code roleArn}, the
     * role a task's {@code Credentials} name, as STS's access denied message words it, or nothing
     * when it may. The role's trust policy has to allow the execution role, and the execution
     * role's own policies have to allow {@code sts:AssumeRole} on it when the role is in another
     * account or the trust policy names only the execution role's account. Step Functions gives the
     * request each key the Developer Guide's trust policies condition, with the ARN of the resource
     * it names ({@link IamAuthorizedActions#stepFunctionsAssumeRoleKeys}): "The sts:ExternalId field
     * further controls who can assume the role", the state machine's.
     */
    public Optional<String> assumeRefusal(String executionRoleArn, String roleArn, String stateMachineArn) {
        Optional<IamRole> executionRole = access.role(executionRoleArn);
        if (executionRole.isEmpty()) {
            LOG.infov("Execution role {0} names no existing role, so it cannot assume {1}", executionRoleArn, roleArn);
            return Optional.of(RoleResourceAccessAuthorizer.denied(executionRoleArn, ASSUME_ROLE, roleArn,
                    PolicyType.IDENTITY_BASED_POLICY.noAllow(ASSUME_ROLE)));
        }
        String callerRoleArn = executionRole.get().getArn();
        Optional<IamRole> target = access.role(roleArn);
        if (target.isEmpty()) {
            // STS refuses a role that does not exist as it refuses one the caller may not assume,
            // and no policy of the role took part, so the message names none.
            LOG.infov("Role {0} named by a task''s Credentials does not exist", roleArn);
            return Optional.of(RoleResourceAccessAuthorizer.denied(callerRoleArn, ASSUME_ROLE, roleArn, null));
        }
        if (roleSessions != null) {
            String owner = AwsArnUtils.parse(stateMachineArn).accountId();
            return roleSessions.withRoleSessionForPolicyEvaluation(callerRoleArn, stateMachineArn, owner,
                    session -> assumeRefusal(session.role(), target.get(), roleArn, stateMachineArn,
                            session.caller(), session.principal()),
                    Optional.of(RoleResourceAccessAuthorizer.denied(callerRoleArn, ASSUME_ROLE, roleArn, null)));
        }
        CallerArns serviceCaller = access.serviceSession(executionRole.get());
        CallerArns knownCaller = new CallerArns(serviceCaller.callerArn(), serviceCaller.principalArn(),
                serviceCaller.principalType(), null, serviceCaller.userName(), serviceCaller.permissionsBoundary(),
                serviceCaller.principalTags(), serviceCaller.sessionMfa(), serviceCaller.organization(),
                serviceCaller.tokenIssueTime(), serviceCaller.sourceIdentity(), serviceCaller.verifiedIdentityContext(),
                serviceCaller.carriedKeys());
        return assumeRefusal(executionRole.get(), target.get(), roleArn, stateMachineArn,
                iamService.resolvePrincipalContext(callerRoleArn), knownCaller);
    }

    private Optional<String> assumeRefusal(IamRole executionRole, IamRole target, String roleArn,
                                           String stateMachineArn, CallerContext caller, CallerArns trustCaller) {
        String callerRoleArn = executionRole.getArn();
        String targetRoleArn = target.getArn();
        AwsArnUtils.Arn callerId = AwsArnUtils.parse(callerRoleArn);
        String roleAccount = AwsArnUtils.parse(targetRoleArn).accountId();
        List<List<String>> scpLevels = access.scpLevels(callerId.accountId());
        if (caller == null || (trustCaller.userId() == null && dependsOnUserId(target, caller, scpLevels))) {
            // Without an issued ID, a conditional Deny in any applicable policy cannot safely be ruled out.
            return Optional.of(RoleResourceAccessAuthorizer.denied(callerRoleArn, ASSUME_ROLE, roleArn, null));
        }
        Map<String, List<String>> given = new LinkedHashMap<>();
        IamAuthorizedActions.stepFunctionsAssumeRoleKeys().forEach((key, arn) -> {
            if (RequestResources.isOfType(arn.namespace(), arn.type(), stateMachineArn)) {
                given.put(key, List.of(stateMachineArn));
            }
        });
        Map<String, List<String>> context = new LinkedHashMap<>(IamConditionContextResolver.withResourceTags(
                IamConditionContextResolver.withGlobalContext(given,
                        targetRoleArn, AwsArnUtils.parse(stateMachineArn).region(), callerId.accountId(), roleAccount),
                IamConditionContextResolver.resourceTagKeys(targetRoleArn, target.getTags())));
        IamConditionContextResolver.putServiceCallTransport(context);

        // The issued caller's identity is shared by the trust, identity, boundary and SCP evaluations.
        trustCaller.putPrincipalKeys(context);
        TrustDecision trust = trustEvaluator.decideWithPrincipalId(target, trustCaller,
                callerId.accountId(), context, executionRole.getRoleId());
        ResourceAccountRelationship relationship = RoleResourceAccessAuthorizer.relationship(callerId.accountId(), roleAccount);
        // A grant to the execution role's account delegates to that account, so within it the
        // role's own policies have to allow the call too, as they do across accounts anyway.
        ResourcePolicyDecision trustGrant = switch (trust) {
            case ALLOW -> ResourcePolicyDecision.ALLOW;
            case ALLOW_ACCOUNT -> ResourcePolicyDecision.ALLOW_ACCOUNT;
            case EXPLICIT_DENY -> ResourcePolicyDecision.EXPLICIT_DENY;
            case NEUTRAL -> ResourcePolicyDecision.NEUTRAL;
        };
        ResourceGrant grant = ResourceGrant.of(trust);
        Decision decision = grant.allows()
                ? evaluator.evaluateResolvedResourcePolicy(caller.withScpLevels(scpLevels), trustGrant, relationship,
                        ASSUME_ROLE, targetRoleArn, context)
                : Decision.DENY;
        if (decision == Decision.ALLOW) {
            return Optional.empty();
        }
        return Optional.of(RoleResourceAccessAuthorizer.denied(callerRoleArn, ASSUME_ROLE, roleArn,
                access.reason(caller, scpLevels, ASSUME_ROLE, targetRoleArn, context, relationship, grant)));
    }

    private boolean dependsOnUserId(IamRole target, CallerContext caller, List<List<String>> scpLevels) {
        List<String> documents = new ArrayList<>();
        documents.add(target.getAssumeRolePolicyDocument());
        if (caller.identityPolicies() != null) {
            documents.addAll(caller.identityPolicies());
        }
        documents.addAll(caller.sessionPolicyDocuments());
        documents.add(caller.boundaryPolicyDocument());
        if (scpLevels != null) {
            for (List<String> level : scpLevels) {
                documents.addAll(level);
            }
        }
        return evaluator.contextKeysReferencedIn(documents.stream().filter(document -> document != null).toList())
                .stream().anyMatch("aws:userid"::equalsIgnoreCase);
    }

    void authorizeTestStateRole(String roleArn, String accountId, String partition) {
        AwsArnUtils.Arn requested = AwsArnUtils.parse(roleArn);
        if (!accountId.equals(requested.accountId()) || !partition.equals(requested.partition())) {
            throw new AwsException("AccessDeniedException",
                    "TestState requires an execution role in the caller account and partition.", 400);
        }
        IamRole executionRole = access.role(roleArn).orElseThrow(() -> new AwsException("AccessDeniedException",
                "The TestState execution role does not exist.", 400));
        // TestState has no persisted state machine. A SourceArn condition cannot match a fabricated ARN.
        if (!trustEvaluator.allowsService(executionRole.getAssumeRolePolicyDocument(),
                ServicePrincipals.of("states"), null, null)) {
            throw new AwsException("AccessDeniedException",
                    "The TestState execution role does not trust Step Functions for this request.", 400);
        }
    
    }
}
