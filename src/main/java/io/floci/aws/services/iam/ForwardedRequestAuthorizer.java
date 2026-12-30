package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.IamEnforcementFilter.CallerRefusal;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.iam.AccessDeniedMessages.PolicyType;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.HeldDecision;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.HeldRequest;
import io.floci.aws.services.iam.model.CallerContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Decides the requests a service makes to another for a resource it holds, such as the AWS KMS requests on the key a
 * secret is encrypted with. The generated table says which requests an operation makes and what they carry
 * ({@link IamAuthorizedActions#forwarded}); the service gives who they are made as, the resource it holds, the name
 * that resource gives the other service's resource and the values of the request the table can't, and answers each
 * {@link Decision} itself.
 */
@ApplicationScoped
public class ForwardedRequestAuthorizer {

    private static final Logger LOG = Logger.getLogger(ForwardedRequestAuthorizer.class);

    /**
     * Who the requests are made as, each of them checked: AWS makes no such request but as some principal. One naming
     * nobody is refused, so a path that loses its caller is not unchecked.
     */
    public sealed interface Caller {

        /**
         * The signer of the request being served, as {@link IamEnforcementFilter#requestAuthorization} reads it. One
         * IAM cannot tell is refused, and so is a request nobody signed.
         */
        record Signer(String authorization) implements Caller {
        }

        /**
         * The role an integration or a task calls the service as, or, where the request is made {@code directly}, one
         * whose credentials the service has and sends it with, so that it comes through no service and has none of the
         * keys of a request made with a forward access session.
         */
        record Role(String roleArn, boolean directly) implements Caller {
        }

        /**
         * A session IAM already resolved, as a caller IAM holds it with its policies: the identity a CloudFormation
         * stack acts as, which is its role's session or the principal who made the request, and which no request is
         * signed by here. One with no policies or no ARN is refused.
         */
        record Session(CallerContext policies, IamService.CallerArns session) implements Caller {
        }

        /**
         * A service acting on its own behalf, {@code principal}, which the resource's policy alone decides, with the
         * resource whose configuration triggered the call and its account as {@code aws:SourceArn} and
         * {@code aws:SourceAccount}, each null where the service sends none.
         */
        record Service(String principal, String sourceArn, String sourceAccount) implements Caller {
        }

        static Caller signer(String authorization) {
            return new Signer(authorization);
        }

        static Caller role(String roleArn) {
            return new Role(roleArn, false);
        }

        static Caller directRole(String roleArn) {
            return new Role(roleArn, true);
        }

        static Caller session(CallerContext policies, IamService.CallerArns session) {
            return new Session(policies, session);
        }

        static Caller service(String principal, String sourceArn, String sourceAccount) {
            return new Service(principal, sourceArn, sourceAccount);
        }

        private boolean namesNobody() {
            String name = switch (this) {
                case Signer signer -> signer.authorization();
                case Role role -> role.roleArn();
                case Session session -> session.policies() == null || session.session() == null ? null
                        : session.session().callerArn();
                case Service service -> service.principal();
            };
            return name == null || name.isBlank();
        }
    }

    /** What is decided of the requests. */
    public sealed interface Decision {

        /** Every request is allowed, or nothing is checked as IAM enforcement is off. */
        record Allowed() implements Decision {
        }

        /** One is refused, for the reason {@code message} gives in the words of the service it goes to. */
        record Refused(String message) implements Decision {
        }

        /**
         * The other service holds nothing under {@code name}, so nothing was decided: the caller is not allowed it.
         * Only a check that runs gives this, so a service also has to tell a missing name itself where enforcement
         * is off.
         */
        record NoSuchKey(String name) implements Decision {
        }
    }

    private static final Decision ALLOWED = new Decision.Allowed();

    private final IamEnforcementFilter iamEnforcementFilter;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final ServiceCallAuthorizer serviceCalls;
    private final IamConditionContextResolver conditions;
    private final ResourceArnBuilder resourceArns;
    private final ForwardedEncryptionContexts contexts;

    @Inject
    public ForwardedRequestAuthorizer(IamEnforcementFilter iamEnforcementFilter,
                                      RoleResourceAccessAuthorizer roleAccess, ServiceCallAuthorizer serviceCalls,
                                      IamConditionContextResolver conditions, ResourceArnBuilder resourceArns,
                                      ForwardedEncryptionContexts contexts) {
        this.iamEnforcementFilter = iamEnforcementFilter;
        this.roleAccess = roleAccess;
        this.serviceCalls = serviceCalls;
        this.conditions = conditions;
        this.resourceArns = resourceArns;
        this.contexts = contexts;
    }

    public ForwardedRequestAuthorizer(IamEnforcementFilter iamEnforcementFilter,
                                      RoleResourceAccessAuthorizer roleAccess, ServiceCallAuthorizer serviceCalls,
                                      IamConditionContextResolver conditions, ResourceArnBuilder resourceArns) {
        this(iamEnforcementFilter, roleAccess, serviceCalls, conditions, resourceArns,
                ForwardedEncryptionContexts.none());
    }

    /** Whether requests are decided: with IAM enforcement off each one is allowed. */
    public boolean enforces() {
        return iamEnforcementFilter.enforces();
    }

    /** As {@link #decide(Caller, List, String, String, Map)}, for requests the table gives every value of. */
    public Decision decide(Caller caller, List<Forwarded> uses, String name, String holderArn) {
        return decide(caller, uses, name, holderArn, Map.of());
    }

    /**
     * Decides {@code uses}, made as {@code caller} on the resource {@code name} names, up to the first refused.
     *
     * <p>A name that is no ARN, a key ID or an alias, is read in the account and Region of {@code holderArn}, the
     * resource holding it, whoever the caller is: another account's secret names that account's alias. An AWS managed
     * key is decided as any other, by its key policy, which lets the principals of its own account use it through its
     * service and no one else.
     *
     * <p>The encryption context the request being served gives, or the one the resource was encrypted with, goes with
     * them beside the pairs of the table ({@link ForwardedEncryptionContexts}).
     *
     * @param contextValues the encryption context's pairs whose value the table leaves to the service, by key, and the
     *                      parts of the request it does ({@link Forwarded#given}), and no others
     * @throws IllegalStateException when {@code contextValues} are not those: a condition on a pair AWS sends would be
     *         decided as if it sent none
     */
    public Decision decide(Caller caller, List<Forwarded> uses, String name, String holderArn,
                           Map<String, String> contextValues) {
        return decide(caller, uses, name, holderArn, null, contextValues);
    }

    /**
     * As {@link #decide(Caller, List, String, String, Map)}, for a holder whose ARN names no Region, as a policy
     * store's doesn't.
     *
     * @param holderRegion the Region the holder is in; null for the one its ARN names
     */
    public Decision decide(Caller caller, List<Forwarded> uses, String name, String holderArn, String holderRegion,
                           Map<String, String> contextValues) {
        Set<String> given = uses.stream().flatMap(use -> use.given().stream()).collect(Collectors.toSet());
        if (!given.equals(contextValues.keySet())) {
            throw new IllegalStateException("The requests " + uses.stream().map(Forwarded::action).toList()
                    + " take the values " + given + " from their service, not " + contextValues.keySet());
        }
        Map<String, String> added = contexts.of(uses, holderArn);
        if (!iamEnforcementFilter.enforces()) {
            contexts.keep(uses, holderArn, added);
            return ALLOWED;
        }
        if (caller == null || caller.namesNobody()) {
            LOG.warnv("IAM enforcement DENY: a request for {0} names no caller", holderArn);
            return new Decision.Refused("The request names no caller.");
        }
        Map<String, String> values = new HashMap<>(added);
        values.putAll(contextValues);
        Decision decision = decided(caller, uses.stream().map(use -> use.adding(added.keySet())).toList(), name,
                holderArn, holderRegion, values);
        if (decision instanceof Decision.Allowed) {
            contexts.keep(uses, holderArn, added);
        }
        return decision;
    }

    /** What is decided of {@code uses}, whose service gives {@code values}, up to the first refused. */
    private Decision decided(Caller caller, List<Forwarded> uses, String name, String holderArn, String holderRegion,
                             Map<String, String> values) {
        AwsArnUtils.Arn holder = AwsArnUtils.parse(holderArn);
        String region = holderRegion == null ? holder.region() : holderRegion;
        for (Forwarded use : uses) {
            Optional<String> target = target(use, name, holder.accountId(), region);
            if (target.isEmpty()) {
                return new Decision.NoSuchKey(name);
            }
            JsonNode request = use.request(holderArn, values);
            Optional<String> refusal = switch (caller) {
                case Caller.Signer signer -> iamEnforcementFilter.forwardedRefusal(signer.authorization(), use,
                        target.get(), region, request);
                case Caller.Role role when role.directly() -> roleAccess.refusal(role.roleArn(), use.action(),
                        target.get(), region, directKeys(use, target.get(), region,
                                AwsArnUtils.parse(role.roleArn()).accountId(), request), request);
                case Caller.Role role -> roleAccess.forwardedRefusal(role.roleArn(), use, target.get(),
                        region, request);
                case Caller.Session session -> roleAccess.forwardedSessionRefusal(session.policies(),
                        session.session(), use, target.get(), region, request);
                case Caller.Service service -> serviceRefusal(service, use, target.get(), region,
                        holder.accountId(), request);
            };
            if (refusal.isPresent()) {
                if (!use.unknown().isEmpty()) {
                    LOG.infov("AWS documents no value of {0} in this {1} request, so a policy limiting one of them may "
                            + "be why it was refused", use.unknown(), use.action());
                }
                return new Decision.Refused(refusal.get());
            }
        }
        return ALLOWED;
    }

    /**
     * Why {@code caller} may not make the request for {@code operation}, as {@code <namespace>:<Operation>}, which a
     * service makes as it in the partition, Region and account given, or nothing when it may or IAM enforcement is
     * off: decided for every check the same request made directly needs, with the condition keys the request and its
     * resource give it ({@link RoleResourceAccessAuthorizer#requestRefusalAs}).
     */
    public Optional<String> requestRefusal(Caller caller, String operation, SentRequest request, String partition,
                                           String region, String accountId) {
        return !iamEnforcementFilter.enforces() ? Optional.empty()
                : roleAccess.requestRefusalAs(operation, request, partition, region, accountId, (check, context) ->
                        refusal(caller, check.action(), check.resource(), region, context, request.body()),
                        heldDecision(caller, HeldRequest::context));
    }

    /**
     * How a request an operation {@code caller} may make has its service make to another as the caller, on what its
     * resources hold, is decided, with the condition {@code keys} of it.
     */
    private HeldDecision heldDecision(Caller caller, Function<HeldRequest, Map<String, List<String>>> keys) {
        return HeldDecision.unlessUnusable(held -> refusal(caller, held.use().action(), held.target(), held.region(),
                keys.apply(held), held.request()));
    }

    /**
     * The keys of a request that {@code held}'s service makes while it serves one {@code service} made for the caller:
     * it is called via both, in that order, or where no AWS page names {@code service} there, null, via one unknown.
     */
    private static Map<String, List<String>> heldKeys(HeldRequest held, String service) {
        if (service == null) {
            return IamEnforcementFilter.withUnnamedForwardedCall(held.context());
        }
        Map<String, List<String>> keys = new HashMap<>(held.context());
        IamConditionContextResolver.putForwardingServices(keys, List.of(service, held.use().endpoint()));
        return keys;
    }

    /**
     * As {@link #requestRefusal}, of what the request needs only the permission for {@code action}, one of those it is
     * checked for: for an operation whose own request names what that acts on in no way the tables read.
     *
     * @param below what follows the ARN the tables name in the one AWS asks of, empty for that ARN itself
     * @throws IllegalStateException when the request is not checked for {@code action}, which would allow it unasked
     */
    public Optional<String> actionRefusal(Caller caller, String action, String operation, SentRequest request,
                                          String below, String partition, String region, String accountId) {
        if (!iamEnforcementFilter.enforces()) {
            return Optional.empty();
        }
        AtomicBoolean asked = new AtomicBoolean();
        Optional<String> refusal = roleAccess.requestRefusalAs(operation, request, partition, region, accountId,
                (check, context) -> {
                    if (!check.action().equals(action)) {
                        return Optional.empty();
                    }
                    asked.set(true);
                    return refusal(caller, action, check.resource() + below, region, context, request.body());
                }, held -> Optional.empty());
        if (refusal.isEmpty() && !asked.get()) {
            throw new IllegalStateException("The tables ask nothing of " + action + " for " + operation);
        }
        return refusal;
    }

    /**
     * As {@link #requestRefusal}, for a request that {@code service}, a principal, makes for {@code caller} with a
     * forward access session: it has the keys of such a call ({@link IamEnforcementFilter#withForwardedCall}; for a
     * {@code service} of null, one no AWS page says how {@code aws:CalledVia} names, those of
     * {@link IamEnforcementFilter#withUnnamedForwardedCall}), and
     * {@code aws:RequestedRegion} is {@code region}, whichever Region the caller's own request was sent to. A caller
     * who is nobody known is refused.
     */
    public Optional<String> madeForRefusal(Caller caller, String service, String operation, SentRequest request,
                                           String partition, String region, String accountId) {
        return madeForRefusal(caller, service, operation, request, partition, region, accountId, action -> true,
                heldDecision(caller, held -> heldKeys(held, service)));
    }

    /**
     * As {@link #madeForRefusal}, of {@code operation}'s own action alone: for a request whose permissions an AWS page
     * lists, none of them for what else one sent directly is checked for (a launch it makes, a role it passes).
     */
    public Optional<String> ownActionMadeForRefusal(Caller caller, String service, String operation,
                                                    SentRequest request, String partition, String region,
                                                    String accountId) {
        return madeForRefusal(caller, service, operation, request, partition, region, accountId, operation::equals,
                held -> Optional.empty());
    }

    private Optional<String> madeForRefusal(Caller caller, String service, String operation, SentRequest request,
                                            String partition, String region, String accountId,
                                            Predicate<String> asksFor, HeldDecision held) {
        if (!iamEnforcementFilter.enforces()) {
            return Optional.empty();
        }
        if (caller == null || caller.namesNobody()) {
            LOG.warnv("IAM enforcement DENY: a request for {0} names no caller", operation);
            return Optional.of("The request names no caller.");
        }
        return roleAccess.requestRefusalAs(operation, request, partition, region, accountId, (check, context) ->
                !asksFor.test(check.action()) ? Optional.empty()
                        : refusal(caller, check.action(), check.resource(), region,
                                IamConditionContextResolver.invokedIn(service == null
                                        ? IamEnforcementFilter.withUnnamedForwardedCall(context)
                                        : IamEnforcementFilter.withForwardedCall(context, service), region),
                                request.body()), held);
    }

    /** Why the policies refuse {@code caller} the {@code request}'s {@code action} on {@code resource}, or nothing. */
    private Optional<String> refusal(Caller caller, String action, String resource, String region,
                                     Map<String, List<String>> context, JsonNode request) {
        return switch (caller) {
            case null -> Optional.of("The request names no caller.");
            case Caller.Signer signer -> iamEnforcementFilter.entryRefusal(signer.authorization(), action, resource,
                    context).map(CallerRefusal::message);
            case Caller.Role role -> roleAccess.refusal(role.roleArn(), action, resource, region, context, request);
            case Caller.Session session -> roleAccess.sessionRefusal(session.policies(), session.session(), action,
                    resource, region, context, request);
            case Caller.Service own -> serviceCalls.authorize(own.principal(), action, resource, own.sourceArn(),
                    own.sourceAccount(), context) == IamPolicyEvaluator.Decision.ALLOW ? Optional.empty()
                    : Optional.of("No resource policy allows " + own.principal() + " to perform " + action + " on "
                            + resource);
        };
    }

    /** The ARN an access denied message names {@code caller} by, or a service's principal. */
    public String callerArn(Caller caller) {
        return switch (caller) {
            case Caller.Signer signer -> iamEnforcementFilter.signerArn(signer.authorization());
            case Caller.Role role -> role.roleArn();
            case Caller.Session session -> session.session().callerArn();
            case Caller.Service service -> ServicePrincipals.of(service.principal());
        };
    }

    /**
     * The keys of a request sent with its sender's own credentials: those it carries and those the resource gives it,
     * but not those of a request made for a principal.
     */
    private Map<String, List<String>> directKeys(Forwarded use, String target, String region, String account,
                                                 JsonNode request) {
        Map<String, List<String>> keys = conditions.withResourceContext(
                conditions.carriedConditions(use, request, region, account), use.action(), target);
        return keys == null ? Map.of() : keys;
    }

    /** Why the policy of {@code target} refuses {@code service} the request, which it makes itself. */
    private Optional<String> serviceRefusal(Caller.Service service, Forwarded use, String target, String region,
                                            String account, JsonNode request) {
        return serviceCalls.authorize(service.principal(), use.action(), target, service.sourceArn(),
                service.sourceAccount(), directKeys(use, target, region, account, request))
                == IamPolicyEvaluator.Decision.ALLOW
                ? Optional.empty()
                : Optional.of(AccessDeniedMessages.notAuthorized(ServicePrincipals.of(service.principal()),
                        use.action(), target, PolicyType.RESOURCE_BASED_POLICY.noAllow(use.action())));
    }

    /** The ARN of what {@code name} names for a holder there, read as its account, so its AWS managed keys are. */
    private Optional<String> target(Forwarded use, String name, String account, String region) {
        StoredResourceArns service = resourceArns.storedResourceArns(
                use.action().substring(0, use.action().indexOf(':')));
        return service == null || name == null || name.isBlank() ? Optional.empty()
                : RequestScopes.callAs(account, () -> service.findInAccount(use.type(), List.of(name), account,
                        region));
    }
}
