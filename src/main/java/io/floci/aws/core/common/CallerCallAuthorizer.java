package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.iam.IamAuthorizedActions;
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
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Evaluates calls through the shared IAM pipeline using verified or explicitly anonymous callers. */
@ApplicationScoped
public class CallerCallAuthorizer {

    private static final Logger LOG = Logger.getLogger(CallerCallAuthorizer.class);

    private static final String ROOT_ALLOW_ALL =
            "{\"Statement\":{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}}";

    private final Clock clock;
    private final EmulatorConfig config;
    private final IamService iam;
    private final IamPolicyEvaluator evaluator;
    private final Instance<ResourcePolicyProvider> providers;
    private final Instance<ScpProvider> scpProvider;
    private final IamConditionContextResolver conditions;

    public CallerCallAuthorizer(EmulatorConfig config, IamService iam, IamPolicyEvaluator evaluator,
                                Instance<ResourcePolicyProvider> providers, Instance<ScpProvider> scpProvider) {
        this(config, iam, evaluator, providers, scpProvider, Clock.systemUTC());
    }

    /** An authorizer that gives a resource no condition keys of its own ({@link #authorizeWithResourceKeys}). */
    public CallerCallAuthorizer(EmulatorConfig config, IamService iam, IamPolicyEvaluator evaluator,
                                Instance<ResourcePolicyProvider> providers, Instance<ScpProvider> scpProvider,
                                Clock clock) {
        this(config, iam, evaluator, providers, scpProvider, clock, null);
    }

    @Inject
    public CallerCallAuthorizer(EmulatorConfig config, IamService iam, IamPolicyEvaluator evaluator,
                                Instance<ResourcePolicyProvider> providers, Instance<ScpProvider> scpProvider,
                                Clock clock, IamConditionContextResolver conditions) {
        this.conditions = conditions;
        this.clock = clock;
        this.config = config;
        this.iam = iam;
        this.evaluator = evaluator;
        this.providers = BeansOnce.of(providers);
        this.scpProvider = scpProvider;
    }

    /** Whether endpoints require authenticated callers for opt-in IAM policy evaluation. */
    public boolean enforcementEnabled() {
        return config.services().iam().enforcementEnabled();
    }

    /**
     * The entry point must verify the signature before supplying this identity. Re-resolving it
     * here preserves current policy, session and boundary state without trusting request headers.
     * The verified local test credential represents account root; its implicit identity grant
     * still goes through resource policy and SCP evaluation.
     */
    public Decision authorize(String accessKey, String account, String callerArn, String action,
                              String resourceArn, String partition) {
        return authorize(accessKey, account, callerArn, action, resourceArn, partition, Map.of());
    }

    /**
     * As {@link #authorize(String, String, String, String, String, String)}, for a call made on a stored resource,
     * whose own condition keys, its tags as {@code aws:ResourceTag} and its record, the caller's policies see as they
     * would for the same call made directly. A resource whose keys cannot be read is refused: a check that cannot be
     * decided does not allow the call.
     */
    public Decision authorizeWithResourceKeys(String accessKey, String account, String callerArn, String action,
                                              String resourceArn, String partition) {
        return authorizeWithResourceKeys(accessKey, account, callerArn, action, resourceArn, partition, Map.of());
    }

    /**
     * As {@link #authorizeWithResourceKeys(String, String, String, String, String, String)}, with the keys of the
     * request itself ({@code requestContext}) joined to the resource's, so the caller's policies see both.
     */
    public Decision authorizeWithResourceKeys(String accessKey, String account, String callerArn, String action,
                                              String resourceArn, String partition,
                                              Map<String, List<String>> requestContext) {
        if (!enforcementEnabled()) {
            return Decision.ALLOW;
        }
        Map<String, List<String>> context = withResourceKeys(requestContext, action, resourceArn);
        return context == null ? Decision.DENY
                : authorize(accessKey, account, callerArn, action, resourceArn, partition, context);
    }

    /**
     * The request's keys with the ones the resource gives {@code action}, as a direct request on it has them; the
     * request's own when this authorizer has no resolver or the ARN is not one. Null when the resource's keys cannot
     * be read: a check that cannot be decided does not allow the call.
     */
    private Map<String, List<String>> withResourceKeys(Map<String, List<String>> context, String action,
                                                       String resourceArn) {
        if (conditions == null || !AwsArnUtils.isArn(resourceArn)) {
            return context;
        }
        try {
            return conditions.withResourceContext(context, action, resourceArn);
        } catch (RuntimeException unreadable) {
            LOG.warnv(unreadable, "The condition keys of {0} could not be read, so {1} is refused", resourceArn,
                    action);
            return null;
        }
    }

    /** As {@link #authorizeRequest}, for a call made on a stored resource whose own keys the caller's policies see. */
    public Decision authorizeRequestWithResourceKeys(String accessKey, String account, String callerArn,
                                                     String action, String resourceArn, String partition,
                                                     String sourceIp, boolean secureTransport) {
        return authorizeWithResourceKeys(accessKey, account, callerArn, action, resourceArn, partition,
                transportContext(sourceIp, secureTransport));
    }

    /** Evaluates an inbound request using transport facts supplied by its endpoint. */
    public Decision authorizeRequest(String accessKey, String account, String callerArn, String action,
                                     String resourceArn, String partition, String sourceIp, boolean secureTransport) {
        return authorize(accessKey, account, callerArn, action, resourceArn, partition,
                transportContext(sourceIp, secureTransport));
    }

    private static Map<String, List<String>> transportContext(String sourceIp, boolean secureTransport) {
        Map<String, List<String>> context = new HashMap<>();
        if (sourceIp != null && !sourceIp.isBlank()) {
            context.put("aws:SourceIp", List.of(sourceIp));
        }
        context.put("aws:SecureTransport", List.of(Boolean.toString(secureTransport)));
        return context;
    }

    /**
     * Includes the resource conditions resolved from the verified endpoint's backend request, which name the Region the
     * call is made in for a resource whose own is not known ({@link ResourcePolicyProviders#regionCalled}): without
     * either the call is refused.
     */
    public Decision authorize(String accessKey, String account, String callerArn, String action,
                              String resourceArn, String partition, Map<String, List<String>> requestContext) {
        if (!enforcementEnabled()) {
            return Decision.ALLOW;
        }
        if (accessKey == null || account == null || !AwsArnUtils.isArn(callerArn)
                || !AwsArnUtils.isArn(resourceArn)) {
            return Decision.DENY;
        }
        AwsArnUtils.Arn principal = AwsArnUtils.parse(callerArn);
        AwsArnUtils.Arn resource = AwsArnUtils.parse(resourceArn);
        boolean localRoot = "test".equals(accessKey) && "iam".equals(principal.service())
                && principal.region().isEmpty() && IamResourceType.ROOT.prefix().equals(principal.resource());
        if (!principal.partition().equals(partition) || !resource.partition().equals(partition)
                || !principal.accountId().equals(account)
                || (!localRoot && !iam.resolveAccountId(accessKey).filter(account::equals).isPresent())) {
            return Decision.DENY;
        }
        String region = ResourcePolicyProviders.regionCalled(providers, resourceArn, requestContext, null);
        if (region == null) {
            return Decision.DENY;
        }
        return RequestScopes.callAs(account, () -> authorizeCaller(accessKey, callerArn, action,
                resourceArn, resource, region, localRoot, requestContext));
    }

    /** Evaluates an action whose AWS authorization model has no resource type, against {@code *}. */
    public Decision authorizeUnscopedRequest(String accessKey, String account, String callerArn, String action,
                                            String region, String sourceIp, boolean secureTransport) {
        return authorizeUnscoped(accessKey, account, callerArn, action, region,
                transportContext(sourceIp, secureTransport));
    }

    /**
     * As {@link #authorizeUnscopedRequest}, for a call a service makes for the caller with the keys
     * {@code requestContext} gives: the connection the caller's own request came on gives it none.
     */
    public Decision authorizeUnscoped(String accessKey, String account, String callerArn, String action,
                                      String region, Map<String, List<String>> requestContext) {
        if (!enforcementEnabled()) {
            return Decision.ALLOW;
        }
        if (accessKey == null || account == null || !AwsArnUtils.isArn(callerArn)) {
            return Decision.DENY;
        }
        AwsArnUtils.Arn principal = AwsArnUtils.parse(callerArn);
        boolean localRoot = "test".equals(accessKey) && "iam".equals(principal.service())
                && principal.region().isEmpty() && IamResourceType.ROOT.prefix().equals(principal.resource());
        if (!principal.partition().equals(AwsRegions.partitionFor(region))
                || !principal.accountId().equals(account)
                || (!localRoot && !iam.resolveAccountId(accessKey).filter(account::equals).isPresent())) {
            return Decision.DENY;
        }
        return RequestScopes.callAs(account, region, () -> authorizeCaller(accessKey, callerArn, action,
                "*", null, region, localRoot, requestContext));
    }

    /**
     * Evaluates an unauthenticated public endpoint's resource policy. An endpoint without a
     * policy retains public access; an attached policy must explicitly allow the anonymous
     * caller. The transport supplies the source address, never a forwarded identity header. The policy sees the
     * resource's own keys, such as its tags, as it would on a direct request, and a resource whose keys cannot be
     * read is refused.
     */
    public Decision authorizeAnonymousResource(String action, String resourceArn, String sourceIp,
                                               boolean secureTransport) {
        return authorizeAnonymousResource(action, resourceArn, transportContext(sourceIp, secureTransport));
    }

    /** As above, with the keys of the request itself, those of its transport among them. */
    public Decision authorizeAnonymousResource(String action, String resourceArn,
                                               Map<String, List<String>> requestContext) {
        if (!config.services().iam().enforcementEnabled()) {
            return Decision.ALLOW;
        }
        if (!AwsArnUtils.isArn(resourceArn)) {
            return Decision.DENY;
        }
        AwsArnUtils.Arn resource = AwsArnUtils.parse(resourceArn);
        List<String> documents = ResourcePolicyProviders.policiesFor(providers, resource.service(), resourceArn)
                .stream().map(ResourcePolicy::policyDocument)
                .filter(document -> document != null && !document.isBlank()).toList();
        if (documents.isEmpty()) {
            return Decision.ALLOW;
        }
        Map<String, List<String>> keyed = withResourceKeys(requestContext, action, resourceArn);
        if (keyed == null) {
            return Decision.DENY;
        }
        Map<String, List<String>> context = IamConditionContextResolver.withGlobalContext(keyed, resourceArn,
                resource.region(), "anonymous", resource.accountId());
        putRequestTime(context, clock.instant());
        ResourcePolicyDecision grant = evaluator.evaluateResourcePolicyFor(documents, RequestPrincipal.anonymous(),
                action, resourceArn, context);
        return grant == ResourcePolicyDecision.ALLOW ? Decision.ALLOW : Decision.DENY;
    }

    /** Resource-policy phase for a custom authorizer, whose principalId is not an IAM identity. */
    public ResourcePolicyDecision evaluateAnonymousResourcePolicy(String action, String resourceArn,
                                                                   String sourceIp, boolean secureTransport) {
        if (!config.services().iam().enforcementEnabled()) {
            return ResourcePolicyDecision.NEUTRAL;
        }
        if (!AwsArnUtils.isArn(resourceArn)) {
            return ResourcePolicyDecision.EXPLICIT_DENY;
        }
        AwsArnUtils.Arn resource = AwsArnUtils.parse(resourceArn);
        List<String> documents = ResourcePolicyProviders.policiesFor(providers, resource.service(), resourceArn)
                .stream().map(ResourcePolicy::policyDocument)
                .filter(document -> document != null && !document.isBlank()).toList();
        if (documents.isEmpty()) {
            return ResourcePolicyDecision.NEUTRAL;
        }
        Map<String, List<String>> context = new HashMap<>();
        if (sourceIp != null && !sourceIp.isBlank()) {
            context.put("aws:SourceIp", List.of(sourceIp));
        }
        context.put("aws:SecureTransport", List.of(Boolean.toString(secureTransport)));
        Map<String, List<String>> keyed = withResourceKeys(context, action, resourceArn);
        if (keyed == null) {
            return ResourcePolicyDecision.EXPLICIT_DENY;
        }
        context = IamConditionContextResolver.withGlobalContext(keyed, resourceArn, resource.region(),
                "anonymous", resource.accountId());
        putRequestTime(context, clock.instant());
        return evaluator.evaluateResourcePolicyFor(documents, RequestPrincipal.anonymous(),
                action, resourceArn, context);
    }

    private static void putRequestTime(Map<String, List<String>> context, Instant now) {
        context.put("aws:CurrentTime", List.of(now.toString()));
        context.put("aws:EpochTime", List.of(Long.toString(now.getEpochSecond())));
    }

    /**
     * Whether the caller may take {@code action} on {@code resourceArn}, an object that is data another service keeps
     * there being decided as that service's own resource ({@link IamConditionContextResolver#heldData}).
     */
    private Decision authorizeCaller(String accessKey, String callerArn, String action, String resourceArn,
                                     AwsArnUtils.Arn resource, String region, boolean localRoot,
                                     Map<String, List<String>> requestContext) {
        IamConditionContextResolver.HeldData held = conditions == null ? null
                : conditions.heldData(action, resourceArn).orElse(null);
        if (held != null) {
            return held.action() == null ? Decision.DENY
                    : authorizeCaller(accessKey, callerArn, held.action(), held.holder(),
                            AwsArnUtils.parse(held.holder()), region, localRoot,
                            conditions.withDataHolder(requestContext, action, held));
        }
        Instant now = clock.instant();
        if (iam.isInactiveAccessKey(accessKey) || iam.isExpiredSession(accessKey, now)) {
            return Decision.DENY;
        }
        CallerContext caller = localRoot ? CallerContext.of(List.of(ROOT_ALLOW_ALL))
                : iam.resolveCallerContext(accessKey, now);
        IamService.CallerArns arns = localRoot
                ? IamService.CallerArns.accountRoot(callerArn, AwsArnUtils.parse(callerArn).accountId())
                : iam.resolveCallerArns(accessKey).orElse(null);
        if (caller == null || arns == null || !callerArn.equals(arns.callerArn())) {
            return Decision.DENY;
        }
        String account = AwsArnUtils.parse(callerArn).accountId();
        List<ResourcePolicy> policies = resource == null ? List.of()
                : ResourcePolicyProviders.policiesFor(providers, resource.service(), action, resourceArn);
        // Null for a resource nothing names the account of, such as a document of AWS's own.
        String owner = resource == null ? account : ResourcePolicyProviders.ownerAccount(policies, resourceArn);
        List<List<String>> scps = scpProvider.isResolvable()
                ? scpProvider.get().effectiveScpLevels(account) : null;
        Map<String, List<String>> context = new HashMap<>(requestContext);
        arns.putPrincipalKeys(context);
        context = IamConditionContextResolver.withGlobalContext(context, resourceArn, region, account, owner, action);
        putRequestTime(context, now);
        ResourceAccountRelationship relationship = RoleResourceAccessAuthorizer.relationship(account, owner);
        // The owner's root calls these past the resource's policy, as IamEnforcementFilter decides them: only its own
        // policies and the Organizations policies, both still decided below, can refuse it.
        boolean pastPolicy = relationship == ResourceAccountRelationship.SAME_ACCOUNT
                && IamAuthorizedActions.rootPastPolicy(arns.callerArn(), action, resourceArn);
        ResourcePolicyDecision grant = ResourcePolicyProviders.decide(providers, evaluator,
                pastPolicy ? List.of() : policies, RequestPrincipal.caller(arns), action, resourceArn, context);
        return evaluator.evaluateResolvedResourcePolicy(caller.withPrincipalArn(callerArn).withScpLevels(scps),
                grant, relationship, action, resourceArn, context);
    }
}
