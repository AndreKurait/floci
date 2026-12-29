package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourceAccountRelationship;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RequestPrincipal;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import io.floci.aws.services.iam.ResourcePolicyProviders;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ScpProvider;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;

/** Evaluates a service's configured execution role, separately from direct service-principal calls. */
@ApplicationScoped
public class ServiceRoleCallAuthorizer {

    private static final Logger LOG = Logger.getLogger(ServiceRoleCallAuthorizer.class);

    private final SecureRandom random = new SecureRandom();
    private final Clock clock;
    private final EmulatorConfig config;
    private final IamService iam;
    private final AssumeRolePolicyEvaluator trust;
    private final IamPolicyEvaluator evaluator;
    private final Instance<ResourcePolicyProvider> providers;
    private final Instance<ScpProvider> scpProvider;
    private final IamConditionContextResolver conditions;

    public ServiceRoleCallAuthorizer(EmulatorConfig config, IamService iam, AssumeRolePolicyEvaluator trust,
                                     IamPolicyEvaluator evaluator, Instance<ResourcePolicyProvider> providers,
                                     Instance<ScpProvider> scpProvider, IamConditionContextResolver conditions) {
        this(config, iam, trust, evaluator, providers, scpProvider, conditions, Clock.systemUTC());
    }

    @Inject
    public ServiceRoleCallAuthorizer(EmulatorConfig config, IamService iam, AssumeRolePolicyEvaluator trust,
                                     IamPolicyEvaluator evaluator, Instance<ResourcePolicyProvider> providers,
                                     Instance<ScpProvider> scpProvider, IamConditionContextResolver conditions,
                                     Clock clock) {
        this.clock = clock;
        this.config = config;
        this.iam = iam;
        this.trust = trust;
        this.evaluator = evaluator;
        this.providers = BeansOnce.of(providers);
        this.scpProvider = scpProvider;
        this.conditions = conditions;
    }

    /** Whether a service role's calls are checked at all, for a caller whose own work before a check is costly. */
    public boolean enforcementEnabled() {
        return config.services().iam().enforcementEnabled();
    }

    /**
     * Checks service trust and the role session's identity, resource, boundary and SCP policies.
     * The caller supplies the service-specific trust source, not the event payload's account.
     */
    public Decision authorize(String service, String roleArn, String action, String resourceArn,
                              String sourceArn, String sourceAccount) {
        return authorize(service, roleArn, action, resourceArn, sourceArn, sourceAccount, Map.of());
    }

    /**
     * As {@link #authorize(String, String, String, String, String, String)}, with {@code trustKeys} the service's
     * assume request carries besides its source keys, such as the {@code sts:ExternalId} Firehose sends, which the
     * role's trust policy is evaluated with.
     */
    public Decision authorize(String service, String roleArn, String action, String resourceArn,
                              String sourceArn, String sourceAccount, Map<String, List<String>> trustKeys) {
        return authorize(service, roleArn, action, resourceArn, sourceArn, sourceAccount, trustKeys, Map.of());
    }

    /**
     * As {@link #authorize(String, String, String, String, String, String)}, for a call that carries request
     * conditions ({@code requestContext}, such as {@code ecs:cluster}) and acts on a stored resource, whose own keys,
     * its tags, are added as the service's request for it would carry them.
     */
    public Decision authorizeWithResourceContext(String service, String roleArn, String action, String resourceArn,
                                                 String sourceArn, String sourceAccount,
                                                 Map<String, List<String>> requestContext) {
        if (!config.services().iam().enforcementEnabled()) {
            return Decision.ALLOW;
        }
        if (!AwsArnUtils.isArn(resourceArn)) {
            return Decision.DENY;
        }
        return authorize(service, roleArn, action, resourceArn, sourceArn, sourceAccount, Map.of(),
                conditions.withResourceContext(requestContext, action, resourceArn));
    }

    /**
     * As {@link #authorize(String, String, String, String, String, String, Map)}, for a call whose resource gives the
     * action condition keys of its own, its tags as {@code aws:ResourceTag} and its record, which the role's policies
     * see as they would for the same call made directly. A resource whose keys cannot be read is refused: a check that
     * cannot be decided does not allow the call.
     */
    public Decision authorizeWithResourceKeys(String service, String roleArn, String action, String resourceArn,
                                              String sourceArn, String sourceAccount,
                                              Map<String, List<String>> trustKeys) {
        return authorizeWithResourceKeys(service, roleArn, action, resourceArn, sourceArn, sourceAccount, trustKeys,
                Map.of());
    }

    /**
     * As {@link #authorizeWithResourceKeys(String, String, String, String, String, String, Map)}, for a call that
     * carries {@code requestKeys}, the condition keys of its request, such as those of the encryption an S3 write
     * names; a KMS key named by an alias is given as the key's ARN.
     */
    public Decision authorizeWithResourceKeys(String service, String roleArn, String action, String resourceArn,
                                              String sourceArn, String sourceAccount,
                                              Map<String, List<String>> trustKeys,
                                              Map<String, List<String>> requestKeys) {
        if (!config.services().iam().enforcementEnabled()) {
            return Decision.ALLOW;
        }
        if (!AwsArnUtils.isArn(resourceArn) || !AwsArnUtils.isArn(sourceArn)) {
            return Decision.DENY;
        }
        Map<String, List<String>> resourceContext = readableResourceContext(roleArn, action, resourceArn,
                requestKeys.isEmpty() ? requestKeys : conditions.withFoundResourceArns(action, requestKeys,
                        sourceAccount, AwsArnUtils.parse(sourceArn).region()));
        if (resourceContext == null) {
            return Decision.DENY;
        }
        return authorize(service, roleArn, action, resourceArn, sourceArn, sourceAccount, trustKeys, resourceContext);
    }

    private Decision authorize(String service, String roleArn, String action, String resourceArn,
                               String sourceArn, String sourceAccount, Map<String, List<String>> trustKeys,
                               Map<String, List<String>> resourceContext) {
        if (!config.services().iam().enforcementEnabled()) {
            return Decision.ALLOW;
        }
        if (!AwsArnUtils.isArn(sourceArn)) {
            return Decision.DENY;
        }
        AwsArnUtils.Arn source = AwsArnUtils.parse(sourceArn);
        if (!source.accountId().equals(sourceAccount)) {
            return Decision.DENY;
        }
        if (!AwsArnUtils.isArn(resourceArn)) {
            return Decision.DENY;
        }
        return authorizeRole(service, roleArn, action, resourceArn, sourceAccount, source.partition(), sourceArn,
                sourceAccount, source.region(), resourceContext,
                trustKeys == null ? Map.of() : Map.copyOf(trustKeys));
    }

    /**
     * Evaluates service trust without asserting service-specific source condition keys.
     * The owning account still constrains which execution role the service may use. The role's policies see the
     * condition keys the stored resource gives the same call made directly, its tags and record; a resource whose
     * keys cannot be read is refused, as a check that cannot be decided does not allow the call.
     */
    public Decision authorizeWithoutSourceContext(String service, String roleArn, String action,
                                                  String resourceArn, String ownerAccount, String ownerPartition) {
        if (!config.services().iam().enforcementEnabled()) {
            return Decision.ALLOW;
        }
        Map<String, List<String>> resourceContext = readableResourceContext(roleArn, action, resourceArn, Map.of());
        if (resourceContext == null) {
            return Decision.DENY;
        }
        return authorizeWithoutSourceContext(service, roleArn, action, resourceArn,
                ownerAccount, ownerPartition, resourceContext);
    }

    /**
     * As {@link #authorizeWithoutSourceContext(String, String, String, String, String, String)}, for a call that
     * carries request conditions of its own ({@code requestContext}), which the resource's keys override where they
     * share a name, as in a signed request's check.
     */
    public Decision authorizeWithoutSourceContextWithResourceKeys(String service, String roleArn, String action,
                                                                  String resourceArn, String ownerAccount,
                                                                  String ownerPartition,
                                                                  Map<String, List<String>> requestContext) {
        if (!config.services().iam().enforcementEnabled()) {
            return Decision.ALLOW;
        }
        if (!AwsArnUtils.isArn(resourceArn)) {
            return Decision.DENY;
        }
        Map<String, List<String>> resourceContext = readableResourceContext(roleArn, action, resourceArn,
                requestContext);
        if (resourceContext == null) {
            return Decision.DENY;
        }
        return authorizeWithoutSourceContext(service, roleArn, action, resourceArn,
                ownerAccount, ownerPartition, resourceContext);
    }

    /** The keys {@code requestContext} and the resource give together; null when the resource's cannot be read. */
    private Map<String, List<String>> readableResourceContext(String roleArn, String action, String resourceArn,
                                                              Map<String, List<String>> requestContext) {
        try {
            return conditions.withResourceContext(requestContext, action, resourceArn);
        } catch (RuntimeException unreadable) {
            LOG.warnv(unreadable, "The condition keys of {0} could not be read, so {1} may not {2} it", resourceArn,
                    roleArn, action);
            return null;
        }
    }

    /**
     * Includes resource conditions obtained by the calling service from its stored resource, which name the Region the
     * call is made in for a resource whose own is not known ({@link ResourcePolicyProviders#regionCalled}): without
     * either the call is refused.
     */
    public Decision authorizeWithoutSourceContext(String service, String roleArn, String action,
                                                  String resourceArn, String ownerAccount, String ownerPartition,
                                                  Map<String, List<String>> resourceContext) {
        if (!config.services().iam().enforcementEnabled()) {
            return Decision.ALLOW;
        }
        if (!AwsArnUtils.isArn(resourceArn)
                || !AwsArnUtils.parse(resourceArn).partition().equals(ownerPartition)) {
            return Decision.DENY;
        }
        return authorizeRole(service, roleArn, action, resourceArn, ownerAccount,
                ownerPartition, null, null, null, resourceContext);
    }

    /**
     * Evaluates {@code iam:PassRole} of {@code passedRoleArn}, which a service role needs for the role it hands to
     * {@code passedToService} (an ECS task's roles, to {@code ecs-tasks.amazonaws.com}), with the
     * {@code iam:PassedToService} key that call sets, as AWS evaluates it, and the trust source of
     * {@link #authorizeWithResourceContext}.
     */
    public Decision authorizePassRole(String service, String roleArn, String passedRoleArn, String passedToService,
                                      String sourceArn, String sourceAccount) {
        return authorizeWithResourceContext(service, roleArn, PassedRoles.action(), passedRoleArn, sourceArn,
                sourceAccount, Map.of(PassedRoles.passedToServiceKey(), List.of(passedToService)));
    }

    /** Evaluates an action whose AWS authorization model has no resource type, against {@code *}. */
    public Decision authorizeUnscopedWithoutSourceContext(String service, String roleArn, String action,
                                                          String ownerAccount, String region) {
        return authorizeUnscopedWithoutSourceContext(service, roleArn, action, ownerAccount, region, Map.of());
    }

    /** Includes generated request conditions for an action without resource-level permissions. */
    public Decision authorizeUnscopedWithoutSourceContext(String service, String roleArn, String action,
                                                          String ownerAccount, String region,
                                                          Map<String, List<String>> requestContext) {
        if (!config.services().iam().enforcementEnabled()) {
            return Decision.ALLOW;
        }
        return authorizeRole(service, roleArn, action, "*", ownerAccount,
                AwsRegions.partitionFor(region), null, null, region, requestContext);
    }

    /**
     * As {@link #authorizeUnscopedWithoutSourceContext(String, String, String, String, String)}, with the trust source
     * of {@link #authorizeWithResourceContext}: {@code sourceArn} and {@code sourceAccount}, which also give the
     * account and partition that own the role.
     */
    public Decision authorizeUnscoped(String service, String roleArn, String action, String sourceArn,
                                      String sourceAccount, String region) {
        if (!config.services().iam().enforcementEnabled()) {
            return Decision.ALLOW;
        }
        if (!AwsArnUtils.isArn(sourceArn)) {
            return Decision.DENY;
        }
        AwsArnUtils.Arn source = AwsArnUtils.parse(sourceArn);
        if (!source.accountId().equals(sourceAccount)) {
            return Decision.DENY;
        }
        return authorizeRole(service, roleArn, action, "*", sourceAccount, source.partition(), sourceArn,
                sourceAccount, region, Map.of());
    }

    /**
     * Whether {@code service} may assume {@code roleArn} for {@code sourceArn} at all, with {@code trustKeys} its
     * assume request carries besides its source keys: for a caller that was refused and reports a role it cannot
     * assume apart from one that does not allow the call.
     */
    public boolean mayAssume(String service, String roleArn, String sourceArn, String sourceAccount,
                             Map<String, List<String>> trustKeys) {
        if (!config.services().iam().enforcementEnabled()) {
            return true;
        }
        if (!AwsArnUtils.isArn(sourceArn)) {
            return false;
        }
        AwsArnUtils.Arn source = AwsArnUtils.parse(sourceArn);
        return source.accountId().equals(sourceAccount) && withRoleSession(service, roleArn,
                new RoleTrustSource(sourceAccount, source.partition(), sourceArn, sourceAccount,
                        Map.copyOf(trustKeys)), session -> true, false);
    }

    /**
     * Whether {@code roleArn} is no role IAM holds in {@code account}, the account of the resource that names it. A
     * service role it is missing for is reported apart from a role that refuses the call. A role of another account
     * is not looked up and is never reported missing, so the report does not tell whether that role exists.
     */
    public boolean roleMissing(String roleArn, String account) {
        if (!AwsArnUtils.isArnFor(roleArn, "iam")) {
            return true;
        }
        AwsArnUtils.Arn roleId = AwsArnUtils.parse(roleArn);
        if (!roleId.region().isEmpty() || !roleId.resource().startsWith(IamResourceType.ROLE.prefix())) {
            return true;
        }
        return roleId.accountId().equals(account) && findRole(roleArn, roleId) == null;
    }

    /**
     * The ARN IAM holds the role {@code roleName} names in {@code account} under, which a request may give by its
     * short name without the path the role was created under. A name prefixed with a path names the role of that name
     * and path alone, as a role's own name holds no slash. None when IAM holds no such role.
     */
    public Optional<String> heldRoleArn(String account, String roleName) {
        int name = roleName.lastIndexOf('/');
        return iam.findRole(account, roleName.substring(name + 1))
                .filter(role -> name < 0 || roleName.substring(0, name + 1).equals(role.getPath()))
                .map(IamRole::getArn);
    }

    private Decision authorizeRole(String service, String roleArn, String action, String resourceArn,
                                    String ownerAccount, String partition, String sourceArn, String sourceAccount,
                                    String region, Map<String, List<String>> resourceContext) {
        return authorizeRole(service, roleArn, action, resourceArn, ownerAccount, partition, sourceArn, sourceAccount,
                region, resourceContext, Map.of());
    }

    private Decision authorizeRole(String service, String roleArn, String action, String resourceArn,
                                    String ownerAccount, String partition, String sourceArn, String sourceAccount,
                                    String region, Map<String, List<String>> resourceContext,
                                    Map<String, List<String>> trustKeys) {
        if (!"*".equals(resourceArn) && (!AwsArnUtils.isArn(resourceArn)
                || !AwsArnUtils.parse(resourceArn).partition().equals(partition))) {
            return Decision.DENY;
        }
        String calledIn = "*".equals(resourceArn) ? region
                : ResourcePolicyProviders.regionCalled(providers, resourceArn, resourceContext, region);
        if (calledIn == null) {
            return Decision.DENY;
        }
        RoleTrustSource source = new RoleTrustSource(ownerAccount, partition, sourceArn, sourceAccount, trustKeys);
        return withRoleSession(service, roleArn, source,
                session -> evaluateSession(action, resourceArn, session.role(), session.principal(), session.caller(),
                        session.now(), calledIn, resourceContext), Decision.DENY);
    }

    /**
     * Runs {@code operation} as {@code service} does with the execution role {@code roleArn} it assumed: the role must
     * allow {@code action} on {@code resourceArn}, and a session of it is the caller meanwhile, so what the operation
     * asks other services, such as S3 asking KMS for a bucket's key, is decided for the role too. With IAM enforcement
     * off the operation runs with no caller.
     *
     * @throws AwsException AccessDenied when the role is not the account's, does not trust the service, or does not
     *         allow the action, or when {@code resourceArn} names no account, not {@code region} or another partition
     *         than that Region's: the operation could then reach a resource whose own ARN, which a policy names, is
     *         another
     */
    public void runWithServiceRole(String service, String roleArn, String action, String resourceArn, String account,
                                   String region, Runnable operation) {
        AwsArnUtils.Arn resource = AwsArnUtils.parse(resourceArn);
        boolean ownArn = resource.partition().equals(AwsRegions.partitionFor(region))
                && resource.region().equals(region) && !resource.accountId().isEmpty();
        runAsRole(service, roleArn, account, region, session -> ownArn && evaluateSession(action, resourceArn,
                        session.role(), session.principal(), session.caller(), session.now(), region, Map.of())
                                == Decision.ALLOW,
                operation, "The role " + roleArn + " is not authorized to perform " + action + " on resource "
                        + resourceArn + ".");
    }

    /**
     * As {@link #runWithServiceRole}, for an operation that checks itself what the role may do before it does it: only
     * that the role is the account's and trusts the service is checked here.
     *
     * @throws AwsException AccessDenied when the role is not the account's or does not trust the service
     */
    public void runAsServiceRole(String service, String roleArn, String account, String region, Runnable operation) {
        runAsRole(service, roleArn, account, region, session -> true, operation,
                "The role " + roleArn + " cannot be assumed by " + ServicePrincipals.of(service) + ".");
    }

    private void runAsRole(String service, String roleArn, String account, String region,
                           Predicate<RoleSessionContext> allows, Runnable operation, String refusal) {
        if (!config.services().iam().enforcementEnabled()) {
            operation.run();
            return;
        }
        RoleTrustSource source = new RoleTrustSource(account, AwsRegions.partitionFor(region), null, null);
        boolean allowed = withIssuedSession(service, roleArn, source, (session, accessKeyId) -> {
            if (!allows.test(session)) {
                return false;
            }
            RequestScopes.callAsCredential(account, accessKeyId, () -> {
                operation.run();
                return null;
            });
            return true;
        }, false);
        if (!allowed) {
            throw new AwsException("AccessDenied", refusal, 403);
        }
    }

    /** Evaluates an operation with an issued execution-role session and retires that session on every exit. */
    public <T> T withServiceRoleSession(String service, String roleArn, String sourceArn, String sourceAccount,
                                        Function<RoleSessionContext, T> operation, T refused) {
        return withSourceRoleSession(service, roleArn, sourceArn, sourceAccount, operation, refused);
    }

    /**
     * Resolves an issued role identity for a policy preflight. The caller retains its own service-trust contract:
     * unlike a service call, a nested Step Functions task's existing preflight does not require that trust.
     * No credential secrets leave the callback, and the temporary identity is retired before this method returns.
     */
    public <T> T withRoleSessionForPolicyEvaluation(String roleArn, String sourceArn, String sourceAccount,
                                                    Function<RoleSessionContext, T> operation, T refused) {
        return withSourceRoleSession(null, roleArn, sourceArn, sourceAccount, operation, refused);
    }

    private <T> T withSourceRoleSession(String service, String roleArn, String sourceArn, String sourceAccount,
                                        Function<RoleSessionContext, T> operation, T refused) {
        if (!AwsArnUtils.isArn(sourceArn)) {
            return refused;
        }
        AwsArnUtils.Arn source = AwsArnUtils.parse(sourceArn);
        if (!source.accountId().equals(sourceAccount)) {
            return refused;
        }
        return withRoleSession(service, roleArn,
                new RoleTrustSource(sourceAccount, source.partition(), sourceArn, sourceAccount), operation, refused);
    }

    /** The principal and policies resolved from the temporary credential held during an operation. */
    public record RoleSessionContext(IamRole role, IamService.CallerArns principal, CallerContext caller, Instant now) {
    }

    private record RoleTrustSource(String ownerAccount, String partition, String sourceArn, String sourceAccount,
                                   Map<String, List<String>> trustKeys) {

        RoleTrustSource(String ownerAccount, String partition, String sourceArn, String sourceAccount) {
            this(ownerAccount, partition, sourceArn, sourceAccount, Map.of());
        }
    }

    private <T> T withRoleSession(String service, String roleArn, RoleTrustSource source,
                                  Function<RoleSessionContext, T> operation, T refused) {
        return withIssuedSession(service, roleArn, source, (session, accessKeyId) -> operation.apply(session), refused);
    }

    /** As {@link #withRoleSession}, with the ID of the session's access key, for an operation that runs as it. */
    private <T> T withIssuedSession(String service, String roleArn, RoleTrustSource source,
                                    BiFunction<RoleSessionContext, String, T> operation, T refused) {
        if (!AwsArnUtils.isArnFor(roleArn, "iam")) {
            return refused;
        }
        AwsArnUtils.Arn roleId = AwsArnUtils.parse(roleArn);
        if (!roleId.region().isEmpty() || !roleId.resource().startsWith(IamResourceType.ROLE.prefix())
                || !roleId.accountId().equals(source.ownerAccount()) || !roleId.partition().equals(source.partition())) {
            return refused;
        }
        IamRole role = findRole(roleArn, roleId);
        Instant now = clock.instant();
        Map<String, List<String>> trustKeys = new HashMap<>(source.trustKeys());
        IamConditionContextResolver.putServiceCallTransport(trustKeys);
        if (role == null || (service != null && !trust.allowsService(role.getAssumeRolePolicyDocument(),
                ServicePrincipals.of(service), source.sourceArn(), source.sourceAccount(), trustKeys, now))) {
            return refused;
        }
        String accessKeyId = "ASIA" + randomHex();
        String sessionName = "floci-service-" + randomHex();
        String assumedRoleId = role.getRoleId() == null ? null : role.getRoleId() + ":" + sessionName;
        try (RoleSession session = new RoleSession(iam, roleId.accountId(), accessKeyId)) {
            iam.registerSessionForAccount(roleId.accountId(), accessKeyId, randomBase64(30), randomBase64(150),
                    role.getArn(), now.plusSeconds(900), null, sessionName, assumedRoleId);
            IamService.CallerArns principal = iam.resolveCallerArns(accessKeyId).orElse(null);
            CallerContext caller = iam.resolveCallerContext(accessKeyId, now);
            if (principal == null || caller == null || !role.getArn().equals(principal.principalArn())) {
                return refused;
            }
            return operation.apply(new RoleSessionContext(role, principal, caller, now), accessKeyId);
        }
    }

    private IamRole findRole(String roleArn, AwsArnUtils.Arn roleId) {
        String roleName = roleId.resource().substring(roleId.resource().lastIndexOf('/') + 1);
        return iam.findRole(roleId.accountId(), roleName)
                .filter(found -> IamService.roleArnMatches(roleArn, found)).orElse(null);
    }

    private record RoleSession(IamService iam, String accountId, String accessKeyId) implements AutoCloseable {
        @Override
        public void close() {
            iam.unregisterSession(accountId, accessKeyId);
        }
    }

    /**
     * Whether the role's session may take {@code action} on {@code resourceArn}, an object that is data another
     * service keeps there being decided as that service's own resource
     * ({@link IamConditionContextResolver#heldData}).
     */
    private Decision evaluateSession(String action, String resourceArn, IamRole role,
                                      IamService.CallerArns principal, CallerContext caller, Instant now,
                                      String region, Map<String, List<String>> resourceContext) {
        IamConditionContextResolver.HeldData held = conditions == null ? null
                : conditions.heldData(action, resourceArn).orElse(null);
        if (held != null) {
            return held.action() == null ? Decision.DENY
                    : evaluateSession(held.action(), held.holder(), role, principal, caller, now, region,
                            conditions.withDataHolder(resourceContext, action, held));
        }
        AwsArnUtils.Arn roleId = AwsArnUtils.parse(role.getArn());
        AwsArnUtils.Arn resource = "*".equals(resourceArn) ? null : AwsArnUtils.parse(resourceArn);
        List<ResourcePolicy> policies = resource == null ? List.of()
                : ResourcePolicyProviders.policiesFor(providers, resource.service(), action, resourceArn);
        // Null for a resource nothing names the account of, such as a document of AWS's own.
        String owner = resource == null ? roleId.accountId()
                : ResourcePolicyProviders.ownerAccount(policies, resourceArn);
        List<List<String>> scps = scpProvider.isResolvable()
                ? scpProvider.get().effectiveScpLevels(roleId.accountId()) : null;
        Map<String, List<String>> principalContext = new HashMap<>(resourceContext);
        principal.putPrincipalKeys(principalContext);
        Map<String, List<String>> context = IamConditionContextResolver.withGlobalContext(
                principalContext, resourceArn, region, roleId.accountId(), owner, action);
        IamConditionContextResolver.putServiceCallTransport(context);
        context.put("aws:CurrentTime", List.of(now.toString()));
        context.put("aws:EpochTime", List.of(Long.toString(now.getEpochSecond())));
        ResourcePolicyDecision grant = ResourcePolicyProviders.decide(providers, evaluator, policies,
                RequestPrincipal.caller(principal), action, resourceArn, context);
        ResourceAccountRelationship relationship = RoleResourceAccessAuthorizer.relationship(roleId.accountId(), owner);
        return evaluator.evaluateResolvedResourcePolicy(caller.withScpLevels(scps), grant, relationship,
                action, resourceArn, context);
    }

    private String randomHex() {
        byte[] bytes = new byte[8];
        random.nextBytes(bytes);
        return HexFormat.of().withUpperCase().formatHex(bytes);
    }

    private String randomBase64(int size) {
        byte[] bytes = new byte[size];
        random.nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }
}
