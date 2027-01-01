package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.BeansOnce;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.RequestChecks;
import io.floci.aws.core.common.RequestConditionSpelling;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.common.StsResourceType;
import io.floci.aws.services.iam.AccessDeniedMessages.PolicyType;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator.TrustDecision;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourceAccountRelationship;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.IamPolicyEvaluator.SimulationDecision;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Decides whether a role may perform an action on a resource, the way a service that calls another as that role is
 * judged: the role's identity policies, permissions boundary and its account's service control policies, together
 * with the resource's own policy. A caller who was issued a token, a CodeArtifact authorization token, is judged so
 * on each use of it ({@link #creatorRefusal}). Within one account, the role's policies or the resource's policy can
 * allow the call; across accounts, both have to (IAM User Guide, cross-account policy evaluation logic). An explicit
 * Deny in any of them refuses it. A refusal carries the access denied message AWS words for the policy that refused.
 *
 * <p>Whether IAM is enforced at all is the caller's decision; this class always evaluates.
 */
@ApplicationScoped
public class RoleResourceAccessAuthorizer {

    private static final Logger LOG = Logger.getLogger(RoleResourceAccessAuthorizer.class);
    private static final String ANY_RESOURCE = "*";
    static final String REQUEST_TAG = "aws:RequestTag/";
    private static final String RESOURCE_TAG = "aws:ResourceTag/";

    private final IamService iamService;
    private final IamPolicyEvaluator evaluator;
    private final Instance<ResourcePolicyProvider> resourcePolicies;
    private final Instance<ScpProvider> scpProvider;
    private final ResourceArnBuilder resourceArns;
    private final IamConditionContextResolver conditionContext;
    /** Finds the roles a request passes without naming them, such as a task definition's: each needs iam:PassRole. */
    private final PassedRoleLookups passedRoles;

    public RoleResourceAccessAuthorizer(IamService iamService, IamPolicyEvaluator evaluator,
                                        Instance<ResourcePolicyProvider> resourcePolicies,
                                        ResourceArnBuilder resourceArns,
                                        IamConditionContextResolver conditionContext,
                                        PassedRoleLookups passedRoles) {
        this(iamService, evaluator, resourcePolicies, null, resourceArns, conditionContext, passedRoles);
    }

    @Inject
    public RoleResourceAccessAuthorizer(IamService iamService, IamPolicyEvaluator evaluator,
                                        Instance<ResourcePolicyProvider> resourcePolicies,
                                        Instance<ScpProvider> scpProvider, ResourceArnBuilder resourceArns,
                                        IamConditionContextResolver conditionContext,
                                        PassedRoleLookups passedRoles) {
        this.iamService = iamService;
        this.evaluator = evaluator;
        this.resourcePolicies = BeansOnce.of(resourcePolicies);
        this.scpProvider = scpProvider;
        this.resourceArns = resourceArns;
        this.conditionContext = conditionContext;
        this.passedRoles = Objects.requireNonNull(passedRoles);
    }

    /**
     * Returns why {@code roleArn} may not make the request for {@code operation}, as {@code <namespace>:<Operation>},
     * a JSON request or a Query request's form, that a service sends as the role in the partition, Region and account
     * given, or nothing when it may: each check the same request made directly needs
     * ({@link ResourceArnBuilder#requestChecks}), {@code iam:PassRole} on each role it passes among them, a task
     * definition's too, with the condition keys the request and its resource give it as they
     * do a direct request ({@link #checksRefusal}), decided as {@link #refusal} decides it. The action, the resources
     * and their keys come from the generated tables, so a regeneration moves the call and the direct request together.
     * An operation the tables do not read is refused, since nothing says what it may act on. The role also needs what
     * the same request made directly has its service ask of another as the caller ({@link #heldRefusal}), and to create
     * the service-linked roles that request has its service create ({@link #createdRoleRefusal}). A request to a
     * service with one endpoint for the partition is made in that endpoint's Region
     * ({@link AwsPartitions#regionCalled}).
     */
    public Optional<String> requestRefusal(String roleArn, String operation, SentRequest request, String partition,
                                           String region, String accountId) {
        String calledIn = AwsPartitions.regionCalled(operation.substring(0, operation.indexOf(':')), region);
        return requestRefusal(operation, request, partition, calledIn, accountId, (check, context) ->
                refusal(roleArn, check.action(), check.resource(), calledIn, context, request.body()),
                heldDecision(roleArn), AwsArnUtils.parse(roleArn).accountId());
    }

    /**
     * Returns why the request for {@code operation}, a JSON request or a Query request's form, may not be made, as
     * {@code decision} decides each check the same request made directly needs
     * ({@link ResourceArnBuilder#requestChecks}) with the condition keys the request and its resource give it
     * ({@link #checksRefusal}), then as {@code held} decides each request the operation has its service make to
     * another as the caller on what the records of the checks' resources hold ({@link #heldRefusalAs}), then each
     * service-linked role the request has its service create where the account has none yet
     * ({@link #createdRolesRefusal}), or nothing when every check passes: the order a direct request is decided in. An
     * operation the tables do not read is refused, since nothing says what it may act on.
     */
    public Optional<String> requestRefusalAs(String operation, SentRequest request, String partition, String region,
                                             String accountId, CheckDecision decision, HeldDecision held) {
        return requestRefusal(operation, request, partition, region, accountId, decision, held, accountId);
    }

    /**
     * The first refusal of {@code request} for {@code operation}: of a check it needs ({@link #checksRefusal}), then of
     * a launch it makes from a thing it names ({@link #launchRefusal}), then of a request the operation has its service
     * make to another as the caller on what the records of the checks' resources hold, for a caller of
     * {@code heldAccount} ({@link #heldRefusalAs}), then of a service-linked role it has its service create
     * ({@link #createdRolesRefusal}), as a direct request is decided in that order: the filter decides its checks and
     * held requests, and DynamoDB the roles it creates before the operation runs.
     */
    private Optional<String> requestRefusal(String operation, SentRequest request, String partition, String region,
                                            String accountId, CheckDecision decision, HeldDecision held,
                                            String heldAccount) {
        List<RequestChecks.Check> checks = resourceArns.requestChecks(operation, request, partition, region, accountId,
                contextReader(operation, request, region, accountId), requestConditionSpellingFor(operation),
                passedRoles);
        return checksRefusal(operation, request, region, accountId, checks, decision)
                .or(() -> launchRefusal(operation, request, partition, region, accountId, decision))
                .or(() -> heldRefusalAs(operation, checks.stream().map(RequestChecks.Check::resource).toList(),
                        heldAccount, held))
                .or(() -> createdRolesRefusal(operation, request, region, accountId, decision));
    }

    /**
     * Why {@code roleArn} may not have the requests {@code operation} has its service make to another as the role, on
     * what the records of {@code resources} hold ({@link IamAuthorizedActions#heldUses}), decided as
     * {@link #heldUseRefusal} decides each: DynamoDB's {@code kms:Decrypt} on the customer managed key of a table the
     * operation reads or writes. A resource that is not an ARN holds nothing. Empty when it may, or for no operation.
     */
    public Optional<String> heldRefusal(String roleArn, String operation, Collection<String> resources) {
        return heldRefusalAs(operation, resources, AwsArnUtils.parse(roleArn).accountId(), heldDecision(roleArn));
    }

    /**
     * Why the requests {@code operation} has its service make to another as its caller, of {@code callerAccount}, on
     * what the records of {@code resources} hold ({@link IamAuthorizedActions#heldUses}) may not be made, as
     * {@code decision} decides each ({@link #heldUseRefusalAs}): DynamoDB's {@code kms:Decrypt} on the customer
     * managed key of a table the operation reads or writes. A resource that is not an ARN holds nothing. Empty when
     * each may be, or for no operation.
     */
    public Optional<String> heldRefusalAs(String operation, Collection<String> resources, String callerAccount,
                                          HeldDecision decision) {
        if (operation == null) {
            return Optional.empty();
        }
        List<String> arns = resources.stream().filter(AwsArnUtils::isArn).distinct().toList();
        for (IamAuthorizedActions.HeldUse held : IamAuthorizedActions.heldUses(operation)) {
            for (String resource : arns) {
                Optional<String> refusal = heldUseRefusalAs(held, resource, callerAccount, decision);
                if (refusal.isPresent()) {
                    return refusal;
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Why {@code roleArn} may not have the service of {@code operation} create each service-linked role
     * {@code request} has it create where the account has none yet ({@link CreatedServiceLinkedRoles#due}), decided
     * as {@link #refusal} decides it in {@code region}: the request the service makes to IAM as the role
     * ({@code iam:CreateServiceLinkedRole}), with the keys {@link #createdRoleCheck} gives it. Empty when it may, or
     * for no operation or request.
     */
    public Optional<String> createdRoleRefusal(String roleArn, String operation, JsonNode request, String region) {
        if (operation == null || request == null) {
            return Optional.empty();
        }
        return createdRolesRefusal(operation, SentRequest.json(request), region,
                AwsArnUtils.parse(roleArn).accountId(),
                (check, context) -> refusal(roleArn, check.action(), check.resource(), region, context, request));
    }

    /**
     * An action a request of a service's own needs, with what is known of that request.
     *
     * @param action    the action
     * @param operation the operation, or null when the tables read none for the action, which leaves it all open
     * @param tags      the action tagging what the operation makes, or null when {@code action} is the operation's own;
     *                  it is then needed on what the request makes ({@link RequestChecks#made}), and where that is not
     *                  known, on the one resource the operation needs {@code action} on, if it is one beside what
     *                  that is kept in
     * @param on        the ARN {@code action} is needed on, or null where the request names it
     * @param held      the ARNs known of the resource the request is for
     * @param known     the condition keys known of the request beside those it gives
     * @param open      those it may have beside them, named as {@link IamPolicyEvaluator#OPEN_KEYS} names its own
     * @param further   the operation whose own request {@code tags} is needed for, after the one that makes what it is
     *                  on, or null: the condition keys it has are then those the request's members give that operation
     * @param ahead     whether it is asked before what it is on is there: another account can give it only once that
     *                  is, so of its resources it is not asked then
     */
    public record Needed(String action, String operation, String tags, String on, List<String> held,
                         Map<String, List<String>> known, List<String> open, String further, boolean ahead) {

        public Needed(String action, String operation, String tags, String on, List<String> held,
                      Map<String, List<String>> known, List<String> open) {
            this(action, operation, tags, on, held, known, open, null, false);
        }

        /** The same of a request that is known not to have the condition keys {@code absent}. */
        public Needed without(List<String> absent) {
            return absent.isEmpty() ? this : new Needed(action, operation, tags, on, held, known,
                    Stream.concat(open.stream(), absent.stream().map(key -> IamPolicyEvaluator.NOT_OPEN + key))
                            .toList(), further, ahead);
        }

        String decided() {
            return tags == null ? action : tags;
        }
    }

    /**
     * Returns why {@code needed} is refused whatever the part of the request is that {@code request} leaves out, or
     * nothing when some such request could be allowed. It is for what a service does with a request of its own that
     * Floci knows in part: each check of the action the request gives is decided by {@code decision} on the resource it
     * names, one of those held where that is the only one the rest of the ARN can be, and otherwise with the rest open
     * ({@link IamPolicyEvaluator#OPEN_RESOURCE}). A condition key of the service's own that the action may have
     * ({@link IamConditionContextResolver#ownKeys}), or of a resource nothing holds, is open unless it is known: a tag
     * that a resource its service holds does not have is absent, and so is a key read from that resource alone, as the
     * function rotating a secret, where it holds nothing for it ({@link IamConditionContextResolver#heldKeys}). What
     * the request makes ({@link RequestChecks#makes}) has the request's tags as its own: {@code aws:ResourceTag/<key>}
     * is known, open and absent where {@code aws:RequestTag/<key>} is, the service's own key for them too
     * ({@link RequestChecks#madeTagKeys}), and what may be there already is checked both ways, as for the request made
     * directly. A resource whose type doesn't take the request's tags has no {@code aws:RequestTag/<key>}
     * ({@link RequestChecks#tagKeysNotTaken}). An operation AWS gives no resource type is checked on {@code *}, and one
     * AWS is recorded to refuse on every resource of a type on those ({@link RequestResources#recordedOn}), as the
     * request made directly is. What the request passes by its name, as a Glue connection, needs the action passing it
     * too ({@link IamAuthorizedActions.Companion#named}).
     */
    public Optional<String> neededRefusal(Needed needed, SentRequest request, String partition, String region,
                                          String accountId, CheckDecision decision) {
        String operation = needed.operation();
        boolean own = needed.tags() == null && operation != null;
        List<RequestChecks.Check> passed = own ? passedByName(operation, request, partition, region, accountId)
                : List.of();
        List<RequestChecks.Check> asked = neededChecks(needed, request, partition, region, accountId);
        List<String> resources = asked.stream().map(RequestChecks.Check::resource).toList();
        StoredResourceArns stored = operation == null ? null
                : resourceArns.storedResourceArns(operation.substring(0, operation.indexOf(':')));
        for (RequestChecks.Check check : Stream.concat(asked.stream(), passed.stream()).toList()) {
            String action = passed.contains(check) ? check.action() : needed.decided();
            boolean anyResource = own && (RequestResources.takesNoResource(operation)
                    && RequestResources.actsOnNoResource(operation)
                    || RequestResources.recordedOn(operation, check.resource()));
            String resource = anyResource ? check.resource() : settled(operation, check.resource(), needed.held());
            if (needed.ahead() && relationship(accountId, ResourcePolicyProviders.ownerAccount(List.of(), resource))
                    == ResourceAccountRelationship.CROSS_ACCOUNT) {
                continue;
            }
            List<Map<String, List<String>>> carried = needed.further() != null
                    ? checkContexts(needed.further(), request, region, accountId,
                            new RequestChecks.Check(action, resource, IamConditionContextResolver
                                    .requestConditionsOfBody(needed.further(), request.body(),
                                            requestConditionSpellingFor(needed.further()), partition, region,
                                            accountId)))
                    : operation == null || needed.tags() != null ? List.of(Map.of())
                    : checkContexts(operation, request, region, accountId, check);
            // What a further request is on was made by the one before it, with the tags of that.
            Optional<Boolean> makes = operation == null || needed.further() != null || passed.contains(check)
                    ? Optional.of(false) : RequestChecks.makes(operation, needed.tags(), check.resource(), resources,
                            request, partition, region, accountId, stored, conditionContext::held);
            List<List<String>> ways = new ArrayList<>();
            if (!makes.orElse(false)) {
                ways.add(List.of());
            }
            if (makes.orElse(true)) {
                ways.addAll(RequestChecks.madeTagKeys(operation, needed.tags() != null));
            }
            List<Set<String>> notTaken = own && !passed.contains(check)
                    ? RequestChecks.tagKeysNotTaken(operation, check.resource(), resources) : List.of(Set.of());
            // What the request asks for of what EC2 holds; what it makes, or doesn't say, stays open.
            Map<String, String> asks = operation != null && operation.startsWith("ec2:") && !makes.orElse(false)
                    && !resource.contains(ANY_RESOURCE) && conditionContext.holds(resource)
                    ? request.parameters() : Map.of();
            for (Map<String, List<String>> keys : carried) {
                Map<String, List<String>> known = action.startsWith("ec2:")
                        ? conditionContext.withEc2EntryContext(action, resource, region, accountId, asks, keys) : keys;
                Map<String, List<String>> context = new LinkedHashMap<>(
                        conditionContext.withResourceContext(known, action, resource));
                if (action.startsWith("ec2:")) {
                    // The request may ask for another value than the resource has, which only the whole of it says.
                    IamConditionContextResolver.keysNotAskedFor(action, resource, asks).forEach(context::remove);
                }
                needed.known().forEach(context::putIfAbsent);
                // The value a key has on a request without its member is none where the request may have it otherwise.
                needed.open().stream().filter(key -> IamConditionContextResolver.isDefaulted(
                        needed.further() == null ? operation : needed.further(), key, request.body()))
                        .forEach(context::remove);
                List<String> open = new ArrayList<>(needed.open());
                open.addAll(IamConditionContextResolver.ownKeys(action));
                IamConditionContextResolver.ownRequestTagKeys(action).forEach(prefix ->
                        asRequestTags(prefix, needed, context, open));
                if (!anyResource && resource.contains(ANY_RESOURCE)) {
                    context.put(IamPolicyEvaluator.OPEN_RESOURCE, List.of());
                    open.add("aws:Resource*");
                } else if (!anyResource && !conditionContext.holds(resource)) {
                    open.add(RESOURCE_TAG + "*");
                } else if (!anyResource) {
                    conditionContext.resourceTagPrefixes(action, resource)
                            .forEach(prefix -> open.add(IamPolicyEvaluator.NOT_OPEN + prefix + "*"));
                    if (!makes.orElse(true)) {
                        IamConditionContextResolver.heldKeys(action, resource)
                                .forEach(key -> open.add(IamPolicyEvaluator.NOT_OPEN + key));
                    }
                }
                for (Set<String> without : notTaken) {
                    for (List<String> given : ways) {
                        Optional<String> refused = decision.refusal(new RequestChecks.Check(action, resource,
                                        check.context(), check.part()),
                                withTagKeys(needed, context, open, without, given, ways.getLast()));
                        if (refused.isPresent()) {
                            return refused;
                        }
                    }
                }
            }
        }
        return Optional.empty();
    }

    /**
     * {@code context} with its {@code open} keys, but for the keys of the request's tags that start with one of
     * {@code without}, and with the request's tags as the resource's own under each of {@code given}, prefixes among
     * {@code own}: where it has some, it has none under the others.
     */
    private static Map<String, List<String>> withTagKeys(Needed needed, Map<String, List<String>> context,
                                                         List<String> open, Set<String> without, List<String> given,
                                                         List<String> own) {
        Map<String, List<String>> keys = new LinkedHashMap<>(context);
        List<String> openKeys = new ArrayList<>(open);
        keys.keySet().removeIf(key -> without.stream().anyMatch(key::startsWith));
        keys.computeIfPresent(IamPolicyEvaluator.OPEN_VALUES, (entry, names) -> names.stream()
                .filter(key -> without.stream().noneMatch(key::startsWith)).toList());
        openKeys.removeIf(key -> without.stream().anyMatch(key::startsWith));
        for (String prefix : given.isEmpty() ? given : own) {
            if (given.contains(prefix)) {
                asRequestTags(prefix, needed, keys, openKeys);
            } else {
                openKeys.add(IamPolicyEvaluator.NOT_OPEN + prefix + "*");
            }
        }
        keys.put(IamPolicyEvaluator.OPEN_KEYS, openKeys);
        return keys;
    }

    /**
     * Adds the request's tags under {@code prefix}, the key of its namespace the action takes them as beside
     * {@code aws:RequestTag/}, or that of the tags of what the request makes: known, open and absent where they are so
     * as {@code aws:RequestTag/}.
     */
    private static void asRequestTags(String prefix, Needed needed, Map<String, List<String>> context,
                                      List<String> open) {
        needed.known().forEach((key, value) -> {
            if (key.startsWith(REQUEST_TAG)) {
                context.putIfAbsent(prefix + key.substring(REQUEST_TAG.length()), value);
            }
        });
        List<String> tags = needed.open().stream().filter(key -> key.startsWith(REQUEST_TAG))
                .map(key -> prefix + key.substring(REQUEST_TAG.length())).toList();
        open.addAll(tags);
        if (!tags.contains(prefix + "*")) {
            open.add(IamPolicyEvaluator.NOT_OPEN + prefix + "*");
        }
    }

    /** The checks of the action the request gives, on any resource of the decided action's type where it names none. */
    private List<RequestChecks.Check> neededChecks(Needed needed, SentRequest request, String partition,
                                                   String region, String accountId) {
        if (needed.on() != null) {
            return List.of(new RequestChecks.Check(needed.decided(), needed.on(), Map.of()));
        }
        String operation = needed.operation();
        List<String> made = needed.tags() == null || operation == null ? List.of()
                : RequestChecks.made(operation, needed.tags(), request, partition, region, accountId);
        if (!made.isEmpty()) {
            return made.stream().map(arn -> new RequestChecks.Check(needed.tags(), arn, Map.of())).toList();
        }
        List<RequestChecks.Check> checks = operation == null || !RequestResources.reads(operation) ? List.of()
                : resourceArns.requestChecks(operation, request, partition, region, accountId,
                        contextReader(operation, request, region, accountId), requestConditionSpellingFor(operation),
                        passedRoles).stream()
                .filter(check -> authorizes(needed.action(), operation, check.action())
                        && check.unresolved() == null)
                .toList();
        if (needed.tags() != null) {
            List<String> named = checks.stream().map(RequestChecks.Check::resource).toList();
            checks = checks.stream().filter(check -> named.stream()
                    .noneMatch(resource -> resource.startsWith(check.resource() + "/"))).toList();
        }
        if (checks.isEmpty() || needed.tags() != null && checks.size() > 1) {
            checks = List.of(new RequestChecks.Check(needed.decided(), ANY_RESOURCE, Map.of()));
        }
        String asked = needed.tags() == null ? operation : needed.tags();
        if (asked == null) {
            return checks;
        }
        String any = anyOf(asked, partition, region, accountId);
        return checks.stream().map(check -> !ANY_RESOURCE.equals(check.resource()) ? check
                : new RequestChecks.Check(check.action(), any, check.context(), check.part())).toList();
    }

    /**
     * The reader of a JSON request made by {@code operation}: the context of its parts, and the keys that hold what the
     * resources its body names have.
     * Every check of a request made through this class takes it, so a key that only the reader gives is not left out
     * on one path and given on another.
     */
    private RequestChecks.ContextReader contextReader(String operation, SentRequest request, String region,
                                                     String accountId) {
        return new RequestChecks.ContextReader() {
            @Override
            public Map<String, List<String>> read(String action, JsonNode part) {
                return conditionContext.jsonPartConditions(action, operation, part, request.body(), region,
                        accountId);
            }

            @Override
            public Map<String, List<String>> ofNamed(String action, JsonNode body, List<String> resources) {
                return conditionContext.conditionsOfNamed(action, body, resources, region, accountId);
            }
        };
    }

    /** The checks of what {@code request} passes by its name, each of the action that passes it. */
    private List<RequestChecks.Check> passedByName(String operation, SentRequest request, String partition,
                                                   String region, String accountId) {
        Set<String> passing = IamAuthorizedActions.companions(operation).stream()
                .filter(IamAuthorizedActions.Companion::named).map(IamAuthorizedActions.Companion::action)
                .collect(Collectors.toSet());
        return passing.isEmpty() ? List.of() : resourceArns.requestChecks(operation, request, partition, region,
                accountId, contextReader(operation, request, region, accountId), requestConditionSpellingFor(operation),
                passedRoles).stream()
                .filter(check -> passing.contains(check.action())).toList();
    }

    /**
     * Whether {@code action} is the one a request of {@code operation} is {@code checked} as, which is the operation's
     * own name for one AWS authorizes as the method of its request ({@code apigateway:POST}).
     */
    private static boolean authorizes(String action, String operation, String checked) {
        int name = operation.indexOf(':') + 1;
        return action.equalsIgnoreCase(checked) || operation.equals(checked) && action.equals(
                IamAuthorizedActions.actionFor(operation.substring(0, name - 1), operation.substring(name),
                        action.substring(action.indexOf(':') + 1)));
    }

    /** The ARN of any resource of the one type AWS gives {@code operation}, or {@code *} where it gives several. */
    private static String anyOf(String operation, String partition, String region, String accountId) {
        List<String> formats = RequestResources.arnFormatsOf(operation);
        return formats.size() != 1 ? ANY_RESOURCE
                : RequestResources.openArn(formats.getFirst(), partition, region, accountId);
    }

    /** {@code resource}, or the one of {@code held} it is, where a part of it is open and only one can be meant. */
    private static String settled(String operation, String resource, List<String> held) {
        if (operation == null || !resource.contains(ANY_RESOURCE)) {
            return resource;
        }
        List<String> formats = RequestResources.arnFormatsOf(operation);
        List<String> meant = held.stream().filter(arn -> IamPolicyEvaluator.matchesOpen(arn, resource, false, false,
                true) && formats.stream().anyMatch(format -> RequestResources.describes(format, arn))).toList();
        return meant.size() == 1 ? meant.getFirst() : resource;
    }

    /**
     * The check of each role and network connector the request passes, for a call whose own action is not checked
     * ({@link RequestChecks#ofPassedRoles}), to decide with {@link #passedRolesRefusalAs}.
     */
    public List<RequestChecks.Check> passedRoles(String operation, SentRequest request, String partition,
                                                 String region, String accountId) {
        return RequestChecks.ofPassedRoles(operation, request, partition, region, accountId, passedRoles);
    }

    /**
     * Returns why one of {@code roles}, the {@link #passedRoles} of the request, may not be passed, as {@code decision}
     * decides each with the condition keys its role gives it, or nothing when every one may.
     */
    public Optional<String> passedRolesRefusalAs(String operation, SentRequest request, String region,
                                                 String accountId, List<RequestChecks.Check> roles,
                                                 CheckDecision decision) {
        return roles.isEmpty() ? Optional.empty()
                : checksRefusal(operation, request, region, accountId, roles, decision);
    }

    /** Decides the same generated checks without converting Query list members into JSON field names. */
    public Optional<String> requestRefusalAsForm(String operation, MultivaluedMap<String, String> request,
                                                 String partition, String region, String accountId,
                                                 CheckDecision decision) {
        RequestConditionSpelling spelling = requestConditionSpellingFor(operation);
        List<RequestChecks.Check> checks = resourceArns.requestChecksOfForm(operation, request, partition, region,
                accountId, spelling, passedRoles);
        SentRequest sent = request == null ? SentRequest.json(null) : SentRequest.form(request);
        return checksRefusal(operation, sent, region, accountId, checks, decision)
                .or(() -> launchRefusal(operation, sent, partition, region, accountId, decision));
    }

    /** The registered namespace spelling used by other internal callers of the same generated request checks. */
    public RequestConditionSpelling requestConditionSpellingFor(String operation) {
        return conditionContext.requestConditionSpellingFor(operation);
    }

    /**
     * The first service-linked role {@code request} has the service of {@code operation} create where the account has
     * none yet that {@code decision} refuses ({@link #createdRoleCheck}), walked as the filter walks them for the
     * signer of a request ({@link CreatedServiceLinkedRoles#firstRefusal}). Empty for a request with no JSON body.
     */
    private Optional<String> createdRolesRefusal(String operation, SentRequest request, String region,
                                                 String accountId, CheckDecision decision) {
        if (operation == null || request.body() == null) {
            return Optional.empty();
        }
        return CreatedServiceLinkedRoles.firstRefusal(iamService, operation, request.body(), (created, roleArn) ->
                checkRefusal(operation, request, region, accountId, createdRoleCheck(created, roleArn), decision));
    }

    /**
     * The check of a service-linked role a request has its service create where the account has none yet:
     * {@code iam:CreateServiceLinkedRole} on the role's ARN, with the condition keys of that request
     * ({@link IamConditionContextResolver#createdRoleConditions}), as the filter decides the same role for the signer
     * of a request ({@code IamEnforcementFilter#createdRoleRefusal}).
     */
    private RequestChecks.Check createdRoleCheck(IamAuthorizedActions.CreatedRole created, String roleArn) {
        return new RequestChecks.Check(created.action(), roleArn,
                Map.copyOf(conditionContext.createdRoleConditions(created)));
    }

    /**
     * The first of {@code checks} {@code decision} refuses ({@link #checkRefusal}). A check the tables cannot resolve
     * ({@link RequestChecks.Check#unresolved}) refuses the request with its reason, before anything is decided. The
     * checks of each group of actions any one of which will do ({@link RequestChecks.Check#anyOf}) pass where every
     * check of any one of its actions passes, as the filter decides a create whose tags need either of two tagging
     * actions, and are refused as the group's first action is otherwise; every group has to pass. A Resource Groups
     * Tagging API write is refused whole when one of the resources it names is, where its handler answers that
     * resource alone in {@code FailedResourcesMap} and writes the others: stricter than the direct request, never
     * looser.
     */
    private Optional<String> checksRefusal(String operation, SentRequest request, String region, String accountId,
                                           List<RequestChecks.Check> checks, CheckDecision decision) {
        if (checks.isEmpty()) {
            return Optional.of("the generated IAM tables read no " + operation + " request");
        }
        Optional<String> unresolved = checks.stream().map(RequestChecks.Check::unresolved)
                .filter(Objects::nonNull).findFirst();
        if (unresolved.isPresent()) {
            return unresolved;
        }
        Map<String, Map<String, List<RequestChecks.Check>>> groups = new LinkedHashMap<>();
        for (RequestChecks.Check check : checks) {
            if (check.anyAction()) {
                groups.computeIfAbsent(check.anyOf(), group -> new LinkedHashMap<>())
                        .computeIfAbsent(check.action(), action -> new ArrayList<>()).add(check);
                continue;
            }
            Optional<String> refused = checkRefusal(operation, request, region, accountId, check, decision);
            if (refused.isPresent()) {
                return refused;
            }
        }
        for (Map<String, List<RequestChecks.Check>> group : groups.values()) {
            Optional<String> first = Optional.empty();
            boolean passed = false;
            for (List<RequestChecks.Check> each : group.values()) {
                Optional<String> refused = each.stream()
                        .map(check -> checkRefusal(operation, request, region, accountId, check, decision))
                        .flatMap(Optional::stream).findFirst();
                if (refused.isEmpty()) {
                    passed = true;
                    break;
                }
                if (first.isEmpty()) {
                    first = refused;
                }
            }
            if (!passed) {
                return first;
            }
        }
        return Optional.empty();
    }

    /**
     * Why {@code decision} refuses {@code check}, decided with each set of condition keys a direct request's check has
     * ({@link #checkContexts}) and those its resource gives it, with those EC2 holds for a resource of its own, a
     * network interface's {@code ec2:Vpc} or a VPC peering connection's {@code ec2:AccepterVpc}. A Resource Groups
     * Tagging API write's check has the keys the direct request's has
     * ({@link io.floci.aws.core.common.IamEnforcementFilter#taggingEntryRefusal}), each set of tags the resource may
     * have among them, every one of which {@code decision} must pass. What a Query request to EC2 makes is checked on
     * the keys it will hold, an instance's {@code ec2:InstanceType}, once for each such resource, and what a launch
     * reads from a template on the template's keys.
     */
    private Optional<String> checkRefusal(String operation, SentRequest request, String region, String accountId,
                                          RequestChecks.Check check, CheckDecision decision) {
        boolean taggingApiWrite = RequestChecks.isTaggingApiWrite(operation);
        boolean ec2Query = operation.startsWith("ec2:") && !request.form().isEmpty();
        List<Map<String, List<String>>> carried = checkContexts(operation, request, region, accountId, check);
        List<Map<String, List<String>>> made = !ec2Query ? carried
                : RequestScopes.callInAccount(accountId, region, () -> conditionContext.withMadeResources("ec2",
                        operation, check.resource(), region, accountId, request.form(), carried));
        for (Map<String, List<String>> requestKeys : made) {
            Map<String, List<String>> keys = requestKeys;
            if (ec2Query) {
                keys = RequestScopes.callInAccount(accountId, region, () -> conditionContext.withInheritedKeys(
                        operation, check.resource(), request.form(), region, accountId,
                        conditionContext.withEc2EntryContext(operation, check.resource(), region, accountId,
                                request.form(), requestKeys)));
            } else if (operation.startsWith("ec2:")) {
                keys = conditionContext.withEc2EntryContext(check.action(), check.resource(), region, accountId,
                        request.parameters(), requestKeys);
            } else if (taggingApiWrite || check.action().startsWith("ec2:")) {
                keys = conditionContext.withEc2EntryContext(check.action(), check.resource(), region, accountId,
                        requestKeys);
            }
            List<Map<String, List<String>>> contexts = taggingApiWrite
                    ? conditionContext.withTaggingApiResourceContext(keys, check.action(), check.resource(), region,
                            accountId)
                    : List.of(conditionContext.withResourceContext(keys, check.action(), check.resource()));
            for (Map<String, List<String>> context : contexts) {
                Optional<String> refused = decision.refusal(check, context);
                if (refused.isPresent()) {
                    return refused;
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Why {@code decision} refuses a launch the request makes from a thing it names, as the filter decides the same
     * request made directly: a fleet's launches, each as {@code ec2:RunInstances} on what its launch template gives it
     * and on what it uses beside that ({@link ResourceArnBuilder#launches}, {@link RequestChecks#ofLaunch}), and with
     * the right to tag what that template tags ({@link RequestChecks#ofLaunchTags}).
     */
    private Optional<String> launchRefusal(String operation, SentRequest request, String partition, String region,
                                           String accountId, CheckDecision decision) {
        return RequestScopes.callInAccount(accountId, region, () -> {
            for (RequestResources.Launch launch : resourceArns.launches(operation, request, partition, region,
                    accountId)) {
                for (RequestChecks.Check check : RequestChecks.ofLaunch(launch, partition, region, accountId)) {
                    for (Map<String, List<String>> keys : conditionContext.withMade("ec2", check.action(),
                            check.resource(), region, accountId, type -> launch.made().getOrDefault(type, List.of()),
                            List.of(check.context()))) {
                        Optional<String> refused = decision.refusal(check, conditionContext.withResourceContext(
                                conditionContext.withEc2EntryContext(check.action(), check.resource(), region,
                                        accountId, keys), check.action(), check.resource()));
                        if (refused.isPresent()) {
                            return refused;
                        }
                    }
                }
                for (RequestChecks.Check check : RequestChecks.ofLaunchTags(launch, partition, region, accountId)) {
                    Optional<String> refused = checkRefusal(operation, request, region, accountId, check, decision);
                    if (refused.isPresent()) {
                        return refused;
                    }
                }
            }
            return Optional.empty();
        });
    }

    /**
     * The sets of condition keys {@code check}, one of the checks of {@code request} for {@code operation}, has as a
     * direct request's check has them, its resource's aside: those {@code request} carries for the action the check
     * takes them of ({@link RequestChecks#requestKeysOf}), one set for each the request gives
     * ({@link IamConditionContextResolver#requestContexts}), such as {@code ecs:cluster} or
     * {@code dynamodb:LeadingKeys}; those its part of the request gives it, where it checks one
     * ({@link IamConditionContextResolver#jsonPartConditions}); and the check's own. {@code accountId} is the
     * caller's, whose resources a name in the request names. At least one set, the check's own where the request
     * carries none. A key read from a field of each entry of a list AWS authorizes entry by entry
     * ({@link IamConditionContextResolver#entryKeys}) is an entry's own: each set holds that entry's value of it
     * alone, or none where the entry gives none. A key on what the check's resource is associated with has a set of its
     * own for the request's value and for the stored one ({@link IamConditionContextResolver#perAssociated}).
     */
    public List<Map<String, List<String>>> checkContexts(String operation, SentRequest request, String region,
                                                         String accountId, RequestChecks.Check check) {
        Optional<String> keysOf = RequestChecks.requestKeysOf(operation, check);
        List<Map<String, List<String>>> carried = keysOf
                .map(action -> conditionContext.requestContexts(action, request, check.resource(), region,
                        accountId))
                .orElse(List.of());
        // A check carries the keys its request's members give, read once for the whole request. A key read from
        // a field of each entry of a list AWS authorizes entry by entry (PutEvents' events:source, from
        // Entries.*.Source) is an entry's own: each set the request gives keeps its value of it, which the
        // check's, read over every entry, does not override. Every other key is the check's.
        Set<String> ownKeys = carried.isEmpty() ? Set.of()
                : keysOf.map(IamConditionContextResolver::entryKeys).orElse(Set.of());
        // A check is decided at least once, with no keys of the request where it carries none.
        if (carried.isEmpty()) {
            carried = List.of(Map.of());
        }
        Map<String, List<String>> partKeys = conditionContext.jsonPartConditions(check.action(), operation,
                check.part(), request.body(), region, accountId);
        List<Map<String, List<String>>> contexts = new ArrayList<>();
        for (Map<String, List<String>> each : carried) {
            Map<String, List<String>> requestKeys = new LinkedHashMap<>(each);
            if (partKeys != null) {
                requestKeys.putAll(partKeys);
            }
            // The keys that hold what the resources a whole request names have, which its members do not give.
            if (check.part() == null && request.body() != null) {
                requestKeys.putAll(conditionContext.conditionsOfNamed(check.action(), request.body(),
                        List.of(check.resource()), region, accountId));
            }
            requestKeys.putAll(check.context());
            for (String key : ownKeys) {
                if (each.containsKey(key)) {
                    requestKeys.put(key, each.get(key));
                } else {
                    requestKeys.remove(key);
                }
            }
            contexts.add(requestKeys);
        }
        return IamConditionContextResolver.perAssociated(check.action(), contexts);
    }

    /** Why one check of a request is refused, given the condition keys its resource gives it, or nothing. */
    @FunctionalInterface
    public interface CheckDecision {
        Optional<String> refusal(RequestChecks.Check check, Map<String, List<String>> context);
    }

    /** Why a request an operation has its service make to another as its caller is refused, or nothing. */
    @FunctionalInterface
    public interface HeldDecision {
        Optional<String> refusal(HeldRequest held);

        /**
         * The decision of a held request asked of a caller passed through or of the target's resource policy:
         * {@code onUsable} on a target its service acts on, and on one it no longer acts on a refusal whatever the
         * policies say, in the words the filter refuses one with for a direct request
         * ({@link IamEnforcementFilter#accessDeniedMessage}).
         */
        static HeldDecision unlessUnusable(HeldDecision onUsable) {
            return held -> held.usable() ? onUsable.refusal(held)
                    : Optional.of(IamEnforcementFilter.accessDeniedMessage(held.use().action()));
        }
    }

    /**
     * A request an operation has its service make to another as its caller ({@link IamAuthorizedActions#heldUses}):
     * {@code use}'s action on {@code target}, a resource of {@code account} in {@code region}, with the condition keys
     * {@code context} and the JSON body {@code request}. {@code usable} is false for a target the action's service
     * holds but no longer acts on (a disabled key, or one pending deletion), which that service refuses whatever the
     * policies say; its context is then empty.
     */
    public record HeldRequest(IamAuthorizedActions.Forwarded use, String target, String account, String region,
                              Map<String, List<String>> context, JsonNode request, boolean usable) {}

    /**
     * Returns why {@code roleArn} may not make {@code request}, the JSON body of a request for {@code action}, on the
     * resource of {@code type} its service holds under {@code name} in the account and Region given, or nothing when
     * it may: decided as {@link #refusal} decides it, on the resource's ARN, with the condition keys the request
     * carries and those its resource gives it. A name the service holds nothing under is not decided. An AWS managed
     * key is decided as any other: its policy lets its account use it through a service, and the role makes this
     * request itself.
     */
    public Optional<String> namedResourceRefusal(String roleArn, String action, String type, String name,
                                                 String account, String region, JsonNode request) {
        return heldResourceRefusal(roleArn, action, type, name, account, region, request, target -> {
            Map<String, List<String>> carried = request == null ? null
                    : conditionContext.jsonRequestConditions(action, request, region,
                            AwsArnUtils.parse(roleArn).accountId());
            return conditionContext.withResourceContext(carried == null ? Map.of() : carried, action, target);
        });
    }

    /**
     * Returns why the request {@code use} gives may not be made for {@code roleArn}, whose own request a service is
     * serving, on the resource the service holds under {@code name} in the account and Region given, or nothing when
     * it may: what {@link io.floci.aws.core.common.IamEnforcementFilter#forwardedRefusal} decides for the signer of a
     * request, with the same condition keys, for a role no request is signed by. An AWS managed key is decided as any
     * other, by its key policy, which lets the principals of its account use it through its service.
     *
     * @param request the JSON body of the forwarded request, or null for one whose body no condition key reads
     */
    public Optional<String> forwardedRefusal(String roleArn, IamAuthorizedActions.Forwarded use, String name,
                                             String account, String region, JsonNode request) {
        return heldResourceRefusal(roleArn, use.action(), use.type(), name, account, region, request,
                target -> forwardedKeys(roleArn, use, target, region, request));
    }

    /**
     * As {@link #forwardedRefusal(String, IamAuthorizedActions.Forwarded, String, String, String, JsonNode)}, on
     * {@code target}, the ARN of a resource the caller has found.
     */
    public Optional<String> forwardedRefusal(String roleArn, IamAuthorizedActions.Forwarded use, String target,
                                             String region, JsonNode request) {
        return refusal(roleArn, use.action(), target, region, forwardedKeys(roleArn, use, target, region, request),
                request);
    }

    /**
     * As {@link #forwardedRefusal(String, IamAuthorizedActions.Forwarded, String, String, JsonNode)}, for the request of
     * {@code session}, whose policies are {@code caller} ({@link #sessionRefusal}).
     */
    public Optional<String> forwardedSessionRefusal(CallerContext caller, IamService.CallerArns session,
                                                    IamAuthorizedActions.Forwarded use, String target, String region,
                                                    JsonNode request) {
        return forwardedSessionRefusal(caller, session, use, target, region, request, null);
    }

    /**
     * As above, for a request the service {@code forwardedBy}, a principal, had the service of {@code use} make for the
     * session, null for one no service did ({@link IamConditionContextResolver#calledViaChain}).
     */
    public Optional<String> forwardedSessionRefusal(CallerContext caller, IamService.CallerArns session,
                                                    IamAuthorizedActions.Forwarded use, String target, String region,
                                                    JsonNode request, String forwardedBy) {
        return sessionRefusal(caller, session, use.action(), target, region,
                conditionContext.forwardedConditions(use, target, region, AwsArnUtils.parse(target).partition(),
                        AwsArnUtils.parse(session.principalArn()).accountId(), request, forwardedBy), request);
    }

    /**
     * As the overload on the ARN of a resource, on the resource the service holds under {@code name} in the account
     * and Region given. A name the service holds nothing under is not decided.
     */
    public Optional<String> forwardedSessionRefusal(CallerContext caller, IamService.CallerArns session,
                                                    IamAuthorizedActions.Forwarded use, String name, String account,
                                                    String region, JsonNode request) {
        StoredResourceArns service = resourceArns.storedResourceArns(
                use.action().substring(0, use.action().indexOf(':')));
        return service == null ? Optional.empty() : service.findInAccount(use.type(), List.of(name), account, region)
                .flatMap(target -> forwardedSessionRefusal(caller, session, use, target, region, request));
    }

    private Map<String, List<String>> forwardedKeys(String roleArn, IamAuthorizedActions.Forwarded use, String target,
                                                    String region, JsonNode request) {
        return conditionContext.forwardedConditions(use, target, region, AwsArnUtils.parse(target).partition(),
                AwsArnUtils.parse(roleArn).accountId(), request);
    }

    /**
     * The check of each request a service makes to another as {@code roleArn} while an operation it serves for the
     * role runs, in {@code region}, as {@link IamEnforcementFilter#callerRequestCheck} checks the signer of a request:
     * {@link #refusal} with the keys every call a service makes for its principal holds
     * ({@link IamConditionContextResolver#putForwardedCallValues}), the service making it, which it is called via
     * ({@link IamConditionContextResolver#putForwardingService}), and those its resource gives it. A DynamoDB import an
     * API Gateway integration or a Step Functions task starts as its role reads the source bucket as that role.
     */
    public IamEnforcementFilter.CallerRequestCheck requestCheck(String roleArn, String region) {
        return (endpoint, action, resource, requestKeys) -> {
            Map<String, List<String>> keys = new HashMap<>(requestKeys);
            IamConditionContextResolver.putForwardedCallValues(keys);
            IamConditionContextResolver.putForwardingService(keys, endpoint);
            return refusal(roleArn, action, resource, region,
                    conditionContext.withResourceContext(keys, action, resource));
        };
    }

    /**
     * The check of each request a service makes to another as {@code roleArn}, at the request of the service that
     * serves the role's operation, as {@link IamEnforcementFilter#forwardedRequestCheck} checks the signer of a
     * request: on what the action's service holds by the name given, found in the account given (the role's where
     * null), with the keys of the request ({@link IamConditionContextResolver#forwardedConditions}) called via the
     * service asking first and then the one making it ({@link IamConditionContextResolver#putForwardingServices}).
     * Nothing is checked for a name its service holds nothing under, and one it holds but no longer acts on (a
     * disabled key) is refused whatever the role's policies say. S3's {@code kms:Decrypt} for an object a DynamoDB
     * import reads as the role is one.
     */
    public IamEnforcementFilter.ForwardedRequestCheck forwardedRequestCheck(String roleArn) {
        String roleAccount = AwsArnUtils.parse(roleArn).accountId();
        return (calledVia, use, name, account, region, request) -> {
            StoredResourceArns service = resourceArns.forwardedService(use);
            if (service == null || name == null || name.isBlank()) {
                return Optional.empty();
            }
            Optional<String> target = service.findInAccount(use.type(), List.of(name),
                    account != null ? account : roleAccount, region);
            if (target.isEmpty()) {
                return Optional.empty();
            }
            if (!service.usable(target.get())) {
                LOG.infov("Role {0} may not have {1} made on {2}, which its service does not act on", roleArn,
                        use.action(), target.get());
                return Optional.of(denied(roleArn, use.action(), target.get(), null));
            }
            Map<String, List<String>> context = new HashMap<>(conditionContext.forwardedConditions(use, target.get(),
                    region, AwsArnUtils.parse(target.get()).partition(), roleAccount, request));
            if (calledVia != null) {
                IamConditionContextResolver.putForwardingServices(context, List.of(calledVia, use.endpoint()));
            }
            return refusal(roleArn, use.action(), target.get(), region, context, request);
        };
    }

    /**
     * What a service checks again of {@code roleArn} while an operation it serves for the role runs, in
     * {@code region}, as {@link IamEnforcementFilter#operationRecheck} asks it of the signer of a request: the
     * operation's action on a resource ({@link #resourceRefusal}), and a request the operation makes to another
     * service on what a resource holds ({@link #heldUseRefusal}, a table's customer managed key).
     */
    public IamEnforcementFilter.OperationRecheck operationRecheck(String roleArn, String region) {
        return new IamEnforcementFilter.OperationRecheck() {
            @Override
            public Optional<String> action(String action, String resource) {
                return resourceRefusal(roleArn, action, resource, region);
            }

            @Override
            public Optional<String> held(IamAuthorizedActions.HeldUse held, String resource) {
                return heldUseRefusal(roleArn, held, resource);
            }
        };
    }

    /**
     * Returns why the request {@code held} gives an operation may not be made for {@code roleArn}, whose call on
     * {@code resource} a service is serving: the request that service makes to another as the role, on what the record
     * of the resource {@code resource} is or lies in holds (DynamoDB's {@code kms:Decrypt} on the customer managed key
     * a table is encrypted with), decided as {@link #forwardedRefusal} decides it in that resource's account and
     * Region. Nothing is decided where that service holds no target there ({@link ResourceArnBuilder#heldTarget}); a
     * target it holds but no longer acts on (a disabled key, or one pending deletion) is refused, as IAM enforcement
     * refuses it for the signer of a request, in that service's own words where the operation has errors of its own for
     * it ({@link ResourceArnBuilder#heldRefusal}), as is one it holds no longer.
     */
    public Optional<String> heldUseRefusal(String roleArn, IamAuthorizedActions.HeldUse held, String resource) {
        return heldUseRefusalAs(held, resource, AwsArnUtils.parse(roleArn).accountId(), heldDecision(roleArn));
    }

    /**
     * Why the request {@code held} gives an operation, made on what the record of the resource {@code resource} is or
     * lies in holds by the operation's service as its caller, of {@code callerAccount}, may not be made, as
     * {@code decision} decides it ({@link HeldRequest}) in that resource's account and Region, with the condition keys
     * that request has ({@link IamConditionContextResolver#forwardedConditions}). Nothing is decided where that
     * service holds no target there ({@link ResourceArnBuilder#heldTarget}). A target it holds but no longer acts on
     * (a disabled key, or one pending deletion) is the decision's to refuse, and one it holds no longer is refused in
     * the operation's own words where it has errors of its own for it ({@link ResourceArnBuilder#heldRefusal}).
     */
    private Optional<String> heldUseRefusalAs(IamAuthorizedActions.HeldUse held, String resource,
                                              String callerAccount, HeldDecision decision) {
        Optional<RequestResources.Within> holder = RequestResources.within(resource, held.of());
        Optional<AwsException> refused = holder.flatMap(within -> resourceArns.heldRefusal(held, within));
        if (refused.isPresent()) {
            return refused.map(AwsException::getMessage);
        }
        Optional<String> target = holder.flatMap(within -> resourceArns.heldTarget(held, within));
        if (target.isEmpty()) {
            return Optional.empty();
        }
        IamAuthorizedActions.Forwarded use = held.use();
        AwsArnUtils.Arn arn = AwsArnUtils.parse(holder.get().arn());
        JsonNode request = held.request(holder.get());
        boolean usable = resourceArns.forwardedService(use).usable(target.get());
        Map<String, List<String>> context = !usable ? Map.of() : conditionContext.forwardedConditions(use,
                target.get(), arn.region(), AwsArnUtils.parse(target.get()).partition(), callerAccount, request);
        return decision.refusal(new HeldRequest(use, target.get(), arn.accountId(), arn.region(),
                context == null ? Map.of() : context, request, usable));
    }

    /**
     * The decision of a held request as {@code roleArn}: on a target its service acts on, {@link #refusal} with the
     * request's keys and body, and on one it no longer acts on a refusal whatever the role's policies say.
     */
    public HeldDecision heldDecision(String roleArn) {
        return held -> {
            if (!held.usable()) {
                LOG.infov("Role {0} may not have {1} made on {2}, which its service does not act on", roleArn,
                        held.use().action(), held.target());
                return Optional.of(denied(roleArn, held.use().action(), held.target(), null));
            }
            return refusal(roleArn, held.use().action(), held.target(), held.region(), held.context(),
                    held.request());
        };
    }

    /** {@link #heldDecision} of {@code session}, whose policies are {@code caller} ({@link #sessionRefusal}). */
    public HeldDecision sessionHeldDecision(CallerContext caller, IamService.CallerArns session) {
        return HeldDecision.unlessUnusable(held -> sessionRefusal(caller, session, held.use().action(), held.target(),
                held.region(), held.context(), held.request()));
    }

    /**
     * {@link #refusal} on the resource of {@code type} the action's service holds under {@code name}, if any, for the
     * request whose JSON body is {@code request}.
     */
    private Optional<String> heldResourceRefusal(String roleArn, String action, String type, String name,
                                                 String account, String region, JsonNode request,
                                                 Function<String, Map<String, List<String>>> conditions) {
        StoredResourceArns service = resourceArns.storedResourceArns(action.substring(0, action.indexOf(':')));
        return service == null ? Optional.empty() : service.findInAccount(type, List.of(name), account, region)
                .flatMap(target -> refusal(roleArn, action, target, region, conditions.apply(target), request));
    }

    /**
     * Returns why {@code roleArn} may not perform {@code action} on {@code resourceArn}, as the service that owns
     * the resource words its access denied message, or nothing when it may.
     *
     * @param resourceArn     the resource, or {@code *} for an action with no resource-level permissions
     * @param requestedRegion the Region the call is made in, for the {@code aws:RequestedRegion} condition key
     * @param conditionKeys   the condition keys the called service adds to the global ones
     */
    public Optional<String> refusal(String roleArn, String action, String resourceArn, String requestedRegion,
                                    Map<String, List<String>> conditionKeys) {
        return refusal(roleArn, action, resourceArn, requestedRegion, conditionKeys, null);
    }

    /**
     * As {@link #refusal(String, String, String, String, Map)}, with the condition keys the resource gives the action
     * ({@link IamConditionContextResolver#withResourceContext}), such as its tags as {@code aws:ResourceTag}, as a
     * signed request's check of that resource has them.
     */
    public Optional<String> resourceRefusal(String roleArn, String action, String resourceArn, String requestedRegion) {
        return refusal(roleArn, action, resourceArn, requestedRegion,
                conditionContext.withResourceContext(Map.of(), action, resourceArn));
    }

    /**
     * As {@link #resourceRefusal(String, String, String, String)}, for a request that carries {@code conditionKeys} of
     * its own, which the resource's keys override where they share a name, as in a signed request's check. A resource
     * whose keys cannot be read is refused: a check that cannot be decided does not allow the call.
     */
    public Optional<String> failClosedResourceRefusal(String roleArn, String action, String resourceArn,
                                                      String requestedRegion,
                                                      Map<String, List<String>> conditionKeys) {
        return failClosedResourceRefusal(roleArn, action, resourceArn, requestedRegion, conditionKeys, true);
    }

    /**
     * As {@link #failClosedResourceRefusal(String, String, String, String, Map)}, for a poll of a queue, which Lambda
     * makes with the role's permissions but not as the role: a Deny of the queue's policy that names the role does not
     * stop it, and one for everyone does, as AWS's evaluation suite records it
     * (https://github.com/aws/aws-emulator-evaluation-suite, "check_queue_policy_deny_suppresses_esm_delivery"). A
     * Deny that names the role's account, which it does not record, stops it too.
     */
    Optional<String> pollRefusal(String roleArn, String action, String queueArn, String requestedRegion) {
        return failClosedResourceRefusal(roleArn, action, queueArn, requestedRegion, Map.of(), false);
    }

    private Optional<String> failClosedResourceRefusal(String roleArn, String action, String resourceArn,
                                                       String requestedRegion,
                                                       Map<String, List<String>> conditionKeys,
                                                       boolean deniedByName) {
        Map<String, List<String>> withResource;
        try {
            withResource = conditionContext.withResourceContext(conditionKeys, action, resourceArn);
        } catch (RuntimeException unreadable) {
            LOG.warnv(unreadable, "The condition keys of {0} could not be read, so {1} may not {2} it", resourceArn,
                    roleArn, action);
            return Optional.of(denied(roleArn, action, resourceArn, PolicyType.IDENTITY_BASED_POLICY.noAllow(action)));
        }
        return refusal(roleArn, action, resourceArn, requestedRegion, withResource, null, deniedByName);
    }

    /**
     * As {@link #failClosedResourceRefusal}, for a call a service makes as the role on a resource whose ARN may name
     * neither its Region nor its account, as an S3 bucket's does not. The call is made in the resource's own Region,
     * else in {@code region} ({@link ResourcePolicyProviders#regionCalled}), and {@code *} is of the role's account. A
     * call whose Region is not known, and a resource whose owner is not, is refused: a policy's Deny on
     * {@code aws:RequestedRegion} or {@code aws:ResourceAccount} would go unseen. {@code requestKeys} are the
     * condition keys the call's request carries.
     */
    public Optional<String> serviceCallRefusal(String roleArn, String action, String resourceArn, String region,
                                               Map<String, List<String>> requestKeys) {
        String calledIn = ResourcePolicyProviders.regionCalled(resourcePolicies, resourceArn, Map.of(), region);
        Map<String, List<String>> conditionKeys = new LinkedHashMap<>(requestKeys);
        String owner;
        if (ANY_RESOURCE.equals(resourceArn)) {
            owner = AwsArnUtils.accountOrDefault(roleArn, null);
            IamConditionContextResolver.putResourceAccountKeys(conditionKeys, owner, action);
        } else {
            owner = !AwsArnUtils.isArn(resourceArn) ? null : ResourcePolicyProviders.ownerAccount(
                    ResourcePolicyProviders.policiesFor(resourcePolicies, AwsArnUtils.parse(resourceArn).service(),
                            action, resourceArn), resourceArn);
        }
        if (calledIn == null || owner == null || owner.isBlank()) {
            LOG.warnv("The Region or the owner of {0} is not known, so {1} may not {2} it", resourceArn, roleArn,
                    action);
            return Optional.of(denied(roleArn, action, resourceArn, PolicyType.IDENTITY_BASED_POLICY.noAllow(action)));
        }
        return failClosedResourceRefusal(roleArn, action, resourceArn, calledIn, conditionKeys);
    }

    /**
     * As {@link #refusal(String, String, String, String, Map)}, for the request whose JSON body is {@code request},
     * which a grant allowing the call may need to read ({@link ResourcePolicyProvider#grantees}); null when not known.
     */
    public Optional<String> refusal(String roleArn, String action, String resourceArn, String requestedRegion,
                                    Map<String, List<String>> conditionKeys, JsonNode request) {
        return refusal(roleArn, action, resourceArn, requestedRegion, conditionKeys, request, true);
    }

    /** {@code deniedByName} tells whether a Deny of the resource's policy applies that only names the role. */
    private Optional<String> refusal(String roleArn, String action, String resourceArn, String requestedRegion,
                                     Map<String, List<String>> conditionKeys, JsonNode request,
                                     boolean deniedByName) {
        AwsArnUtils.Arn resource = ANY_RESOURCE.equals(resourceArn) ? null : AwsArnUtils.parse(resourceArn);
        Optional<IamRole> invokingRole = role(roleArn);
        if (invokingRole.isEmpty()) {
            LOG.infov("Role {0} names no existing role, so it cannot invoke {1}", roleArn, resourceArn);
            return Optional.of(denied(roleArn, action, resourceArn, PolicyType.IDENTITY_BASED_POLICY.noAllow(action)));
        }
        // The role is evaluated as itself, under the ARN IAM holds for it, whichever form names it.
        String invokingRoleArn = invokingRole.get().getArn();
        String sessionArn = sessionArn(invokingRoleArn);
        Map<String, List<String>> serviceContext = serviceCallContext(invokingRole.get(), conditionKeys);
        RequestPrincipal session = RequestPrincipal.roleSession(sessionArn, invokingRoleArn);
        return principalRefusal(iamService.resolvePrincipalContext(invokingRoleArn), invokingRoleArn, session,
                deniedByName ? session : accountOf(invokingRoleArn), sessionArn, action, resourceArn,
                requestedRegion, serviceContext, request);
    }

    /** {@code conditionKeys} with those of the principal and the transport of a service's call as {@code role}. */
    private Map<String, List<String>> serviceCallContext(IamRole role, Map<String, List<String>> conditionKeys) {
        Map<String, List<String>> context = new LinkedHashMap<>(conditionKeys);
        String principalTagPrefix = "aws:PrincipalTag/";
        context.keySet().removeIf(key ->
                key.regionMatches(true, 0, principalTagPrefix, 0, principalTagPrefix.length()));
        serviceSession(role).putPrincipalKeys(context);
        IamConditionContextResolver.putServiceCallTransport(context);
        return context;
    }

    /**
     * Returns why {@code roleArn} is denied {@code action} on {@code resourceArn} by its own side, a Deny of its
     * policies or what its account's service control policies withhold, or nothing when it is not. It is for a
     * resource open to clients that do not authorize with IAM at all, an EFS file system that has no policy: there a
     * role of any account needs no Allow. A role that does not exist and a resource whose keys cannot be read are
     * refused.
     */
    public Optional<String> serviceCallDenial(String roleArn, String action, String resourceArn, String region,
                                              Map<String, List<String>> requestKeys) {
        Optional<IamRole> role = role(roleArn);
        if (role.isEmpty()) {
            LOG.infov("Role {0} names no existing role, so it may not {1} {2}", roleArn, action, resourceArn);
            return Optional.of(denied(roleArn, action, resourceArn, PolicyType.IDENTITY_BASED_POLICY.noAllow(action)));
        }
        Map<String, List<String>> withResource;
        try {
            withResource = conditionContext.withResourceContext(requestKeys, action, resourceArn);
        } catch (RuntimeException unreadable) {
            LOG.warnv(unreadable, "The condition keys of {0} could not be read, so {1} may not {2} it", resourceArn,
                    roleArn, action);
            return Optional.of(denied(roleArn, action, resourceArn, PolicyType.IDENTITY_BASED_POLICY.noAllow(action)));
        }
        String held = role.get().getArn();
        String account = AwsArnUtils.parse(held).accountId();
        List<List<String>> scpLevels = scpLevels(account);
        CallerContext principal = iamService.resolvePrincipalContext(held);
        Map<String, List<String>> context = IamConditionContextResolver.withGlobalContext(
                serviceCallContext(role.get(), withResource), resourceArn, region, account,
                ResourcePolicyProviders.ownerAccount(List.of(), resourceArn), action);
        return evaluator.deniesExplicitly(principal.withScpLevels(scpLevels), action, resourceArn, context)
                ? Optional.of(denied(held, action, resourceArn, reason(principal, scpLevels, action, resourceArn,
                        context, ResourceAccountRelationship.SAME_ACCOUNT,
                        ResourceGrant.of(ResourcePolicyDecision.ALLOW))))
                : Optional.empty();
    }

    /**
     * As {@link #refusal(String, String, String, String, Map, JsonNode)}, for a request of {@code session}, a session
     * of a role IAM issued and still holds, whose policies are {@code caller}: its own principal keys, such as
     * {@code aws:TokenIssueTime}, and its session ARN to the resource's policy, as the session's own request has them.
     */
    public Optional<String> sessionRefusal(CallerContext caller, IamService.CallerArns session, String action,
                                           String resourceArn, String requestedRegion,
                                           Map<String, List<String>> conditionKeys, JsonNode request) {
        Map<String, List<String>> serviceContext = new LinkedHashMap<>(conditionKeys);
        String principalTagPrefix = "aws:PrincipalTag/";
        serviceContext.keySet().removeIf(key ->
                key.regionMatches(true, 0, principalTagPrefix, 0, principalTagPrefix.length()));
        session.putPrincipalKeys(serviceContext);
        IamConditionContextResolver.putServiceCallTransport(serviceContext);
        RequestPrincipal principal = RequestPrincipal.caller(session);
        return principalRefusal(caller, session.principalArn(), principal, principal, session.callerArn(),
                action, resourceArn, requestedRegion, serviceContext, request);
    }

    /**
     * The session of {@code role} a service makes a request as, with the principal keys such a session carries. It is
     * "a principal using an IAM role with attached tags", which carries them as {@code aws:PrincipalTag}, and a service
     * that assumes the role passes no session tags. To the principal key values it is an {@code AssumedRole} whose
     * {@code aws:userid} is role-id:caller-specified-role-name, the name being the service's own, which
     * {@link #sessionArn} leaves out, so a role IAM holds no id for has no {@code aws:userid}. The organization of the
     * role's account names it as it names any caller.
     */
    public IamService.CallerArns serviceSession(IamRole role) {
        return serviceSession(role, iamService);
    }

    /** {@link #serviceSession(IamRole)} for a caller that holds no authorizer. */
    static IamService.CallerArns serviceSession(IamRole role, IamService iamService) {
        return serviceSession(role, iamService.organizationContextOf(AwsArnUtils.parse(role.getArn()).accountId())
                .orElse(null));
    }

    /**
     * The {@code aws:userid} of the session of the role {@code roleArn} names that a service makes a request as
     * ({@link #serviceSession(IamRole)}), for what such a request makes to say whose it is. Empty for no role.
     */
    public static Optional<String> serviceUserId(String roleArn, IamService iamService) {
        return role(roleArn, iamService).map(role -> serviceSession(role,
                (PrincipalOrganization.OrganizationContext) null).userId());
    }

    /** {@link #serviceSession(IamRole)} in the organization {@code organization} names, or in none when it is null. */
    static IamService.CallerArns serviceSession(IamRole role, PrincipalOrganization.OrganizationContext organization) {
        String roleArn = role.getArn();
        String roleId = role.getRoleId();
        return new IamService.CallerArns(sessionArn(roleArn), roleArn, IamService.CallerArns.TYPE_ASSUMED_ROLE,
                roleId == null || roleId.isBlank() ? null : roleId + ":", null, false, role.getTags())
                .withOrganization(organization);
    }

    /**
     * Returns why the caller who was issued a token ({@code creator}) may not use it to perform {@code action} on
     * {@code resourceArn}, or nothing when it may: decided as {@link #refusal} decides a role's call, on the caller as
     * IAM holds it now ({@link IamService#tokenCreatorNow}), its policies, principal keys and its account's service
     * control policies, beside the resource's own policy. A caller IAM no longer holds is refused before any policy is
     * read, as the CodeArtifact user guide revokes a token: "modify the user's policy to deny access, or delete the IAM
     * user". A caller enforcement lets act unchecked is not decided. The use is the caller's own request, so
     * {@code conditionKeys} keep the transport that request arrived over and none is added as for a service's call.
     */
    public Optional<String> creatorRefusal(TokenCreator creator, String action, String resourceArn,
                                           String requestedRegion, Map<String, List<String>> conditionKeys) {
        if (creator.isUnchecked()) {
            return Optional.empty();
        }
        Optional<IamService.TokenCreatorNow> now = iamService.tokenCreatorNow(creator);
        if (now.isEmpty()) {
            return Optional.of(AccessDeniedMessages.notAuthorized(creator.caller().callerArn(), action, resourceArn,
                    PolicyType.IDENTITY_BASED_POLICY.noAllow(action)));
        }
        IamService.CallerArns caller = now.get().caller();
        Map<String, List<String>> serviceContext = new LinkedHashMap<>(conditionKeys);
        caller.putPrincipalKeys(serviceContext);
        RequestPrincipal tokenCreator = RequestPrincipal.caller(caller);
        return principalRefusal(now.get().context(), caller.principalArn(), tokenCreator, tokenCreator,
                caller.callerArn(), action, resourceArn, requestedRegion, serviceContext, null);
    }

    private static RequestPrincipal accountOf(String principalArn) {
        AwsArnUtils.Arn principal = AwsArnUtils.parse(principalArn);
        return RequestPrincipal.iam(AwsArnUtils.Arn.global(principal.partition(), "iam", principal.accountId(),
                IamResourceType.ROOT.prefix()).toString());
    }

    /**
     * Why {@code principal}, the identity of {@code principalArn} that {@code requestPrincipal} is to a resource policy
     * and {@code callerArn} to an access denied message, may not perform {@code action} on {@code resourceArn}, or
     * nothing when it may: its policies and its account's service control policies together with the resource's own
     * policy, whose Deny has to apply to {@code deniedAs} too, and the grants on the resource that allow the call, read
     * from the JSON body {@code request} where they need it and it is known, with the global condition keys added to
     * {@code serviceContext}. An object that is data another service keeps there is decided as that service's own
     * resource ({@link IamConditionContextResolver#heldData}).
     */
    private Optional<String> principalRefusal(CallerContext principal, String principalArn,
                                              RequestPrincipal requestPrincipal, RequestPrincipal deniedAs,
                                              String callerArn, String action, String resourceArn,
                                              String requestedRegion,
                                              Map<String, List<String>> serviceContext, JsonNode request) {
        Optional<IamConditionContextResolver.HeldData> held = conditionContext.heldData(action, resourceArn);
        if (held.isPresent()) {
            IamConditionContextResolver.HeldData data = held.get();
            return data.action() == null
                    ? Optional.of(AccessDeniedMessages.notAuthorized(callerArn, action, resourceArn,
                            PolicyType.IDENTITY_BASED_POLICY.noAllow(action)))
                    : principalRefusal(principal, principalArn, requestPrincipal, deniedAs, callerArn, data.action(),
                            data.holder(), requestedRegion, conditionContext.withDataHolder(serviceContext, action,
                                    data), request);
        }
        AwsArnUtils.Arn resource = ANY_RESOURCE.equals(resourceArn) ? null : AwsArnUtils.parse(resourceArn);
        String principalAccount = AwsArnUtils.parse(principalArn).accountId();
        List<List<String>> scpLevels = scpLevels(principalAccount);

        List<ResourcePolicy> policies = resource == null ? List.of()
                : ResourcePolicyProviders.policiesFor(resourcePolicies, resource.service(), action, resourceArn);
        // What the principal's account owns under another account's ARN (its subscription to another account's
        // topic) is judged as a direct request judges it: by the principal's own policies, the ARN's account's policy
        // only able to refuse.
        boolean ownedByPrincipal = resource != null
                && resourceArns.ownedByCaller(resource.service(), action, resourceArn, principalAccount);
        // Another account's resource its service shares by its own means, a Redshift snapshot, is judged as a direct
        // request judges it too: within the principal's account, the handler answering whether it was shared.
        String ownerAccount = resource == null ? ResourcePolicyProviders.ownerAccount(policies, resourceArn)
                : ResourcePolicyProviders.resourceOwner(resourceArns, ownedByPrincipal, resource.service(), action,
                        policies, resourceArn, principalAccount);
        ResourceAccountRelationship relationship = relationship(principalAccount, ownerAccount);
        // The owner's root calls these past the resource's policy, as IamEnforcementFilter decides them: only its own
        // policies and the Organizations policies, both still decided below, can refuse it.
        boolean pastPolicy = relationship == ResourceAccountRelationship.SAME_ACCOUNT
                && IamAuthorizedActions.rootPastPolicy(callerArn, action, resourceArn);
        List<String> documents = pastPolicy ? List.of() : policies.stream()
                .map(ResourcePolicy::policyDocument)
                .filter(document -> document != null && !document.isBlank())
                .toList();
        Map<String, List<String>> context = IamConditionContextResolver.withGlobalContext(
                serviceContext, resourceArn, requestedRegion, principalAccount, ownerAccount, action);

        ResourcePolicyDecision resourcePolicy = ResourcePolicyProviders.withGrants(resourcePolicies, evaluator,
                IamPolicyEvaluator.withRequirement(evaluator.evaluateResourcePolicyFor(
                        documents.isEmpty() ? null : documents, requestPrincipal, deniedAs, action, resourceArn,
                        context), !documents.isEmpty(), action, resourceArn),
                requestPrincipal, action, resourceArn, context, request == null ? null : () -> request);
        if (ownedByPrincipal) {
            resourcePolicy = resourcePolicy.withoutAnotherAccountsAllow();
        }
        Decision decision = evaluator.evaluateResolvedResourcePolicy(
                principal.withScpLevels(scpLevels), resourcePolicy, relationship, action, resourceArn, context);
        if (decision == Decision.ALLOW) {
            return Optional.empty();
        }
        return Optional.of(AccessDeniedMessages.notAuthorized(callerArn, action, resourceArn, reason(principal,
                scpLevels, action, resourceArn, context, relationship, ResourceGrant.of(resourcePolicy))));
    }

    /**
     * The role {@code roleArn} names, matched as STS {@code AssumeRole} matches a role ARN
     * ({@link IamService#roleArnMatches}). A role ARN that names no role, or names one under
     * another path, is not that role, and a grant written for the ARN must not admit it.
     */
    public Optional<IamRole> role(String roleArn) {
        return role(roleArn, iamService);
    }

    /** {@link #role(String)} for a caller that holds no authorizer. */
    static Optional<IamRole> role(String roleArn, IamService iamService) {
        if (!AwsArnUtils.isArn(roleArn)) {
            return Optional.empty();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(roleArn);
        String roleName = arn.resourceId();
        return iamService.findRole(arn.accountId(), roleName)
                .filter(role -> IamService.roleArnMatches(roleArn, role));
    }

    public List<List<String>> scpLevels(String accountId) {
        List<List<String>> canonical = iamService.effectiveScpLevels(accountId);
        List<List<String>> supplied = scpProvider != null && scpProvider.isResolvable()
                ? scpProvider.get().effectiveScpLevels(accountId) : null;
        if (supplied == null || supplied.equals(canonical)) {
            return canonical;
        }
        if (canonical == null) {
            return supplied;
        }
        List<List<String>> levels = new ArrayList<>(canonical);
        for (List<String> level : supplied) {
            if (!levels.contains(level)) {
                levels.add(level);
            }
        }
        return List.copyOf(levels);
    }

    /**
     * A resource whose account is unknown, an action on {@code *} or an S3 ARN of a bucket S3 does
     * not hold, is judged within the caller's account: nothing says it belongs to another.
     */
    public static ResourceAccountRelationship relationship(String callerAccount, String resourceAccount) {
        return resourceAccount == null || resourceAccount.isBlank() || callerAccount.equals(resourceAccount)
                ? ResourceAccountRelationship.SAME_ACCOUNT : ResourceAccountRelationship.CROSS_ACCOUNT;
    }

    /**
     * The context that ends the access denied message (IAM User Guide, "Access denied error message
     * examples"): the first policy type that refuses the call, explicit denials before implicit ones,
     * each in the order AWS evaluates the types: service control policies, the resource's policy,
     * identity-based policies, the permissions boundary, then a session's policy.
     */
    public String reason(CallerContext role, List<List<String>> scpLevels, String action, String resource,
                         Map<String, List<String>> context, ResourceAccountRelationship relationship,
                         ResourceGrant grant) {
        return reason(evaluator, role, scpLevels, action, resource, context, relationship, grant);
    }

    /** The same reason, as {@code evaluator} decides it, for a caller that holds no authorizer. */
    static String reason(IamPolicyEvaluator evaluator, CallerContext role, List<List<String>> scpLevels,
                         String action, String resource, Map<String, List<String>> context,
                         ResourceAccountRelationship relationship, ResourceGrant grant) {
        // Each kind of policy is decided alone, in the place the evaluator reads that kind from, since an incomplete
        // ARN is not read the same way in each: the others stand beside an identity that is allowed everything.
        CallerContext root = CallerContext.accountRoot();
        List<SimulationDecision> scps = scpLevels == null ? List.of() : scpLevels.stream()
                .filter(level -> !level.isEmpty())
                .map(level -> evaluator.simulatePrincipalPolicy(root.withScpLevels(List.of(level)), action, resource,
                        context))
                .toList();
        SimulationDecision identity = evaluator.simulatePrincipalPolicy(CallerContext.of(role.identityPolicies()),
                action, resource, context);
        SimulationDecision boundary = role.boundaryPolicyDocument() == null
                ? SimulationDecision.ALLOWED
                : evaluator.simulatePrincipalPolicy(root.withBoundaryPolicy(role.boundaryPolicyDocument()), action,
                        resource, context);
        SimulationDecision session = role.sessionPolicyDocuments().isEmpty()
                ? SimulationDecision.ALLOWED
                : evaluator.simulatePrincipalPolicy(new CallerContext(root.identityPolicies(),
                        role.sessionPolicyDocument(), null, null, null, role.managedSessionPolicyDocuments(), null),
                        action, resource, context);
        boolean crossAccount = relationship == ResourceAccountRelationship.CROSS_ACCOUNT;

        if (scps.contains(SimulationDecision.EXPLICIT_DENY)) {
            return PolicyType.SERVICE_CONTROL_POLICY.explicitDeny();
        }
        if (grant.explicitDeny()) {
            return grant.type().explicitDeny();
        }
        if (identity == SimulationDecision.EXPLICIT_DENY) {
            return PolicyType.IDENTITY_BASED_POLICY.explicitDeny();
        }
        if (boundary == SimulationDecision.EXPLICIT_DENY) {
            return PolicyType.PERMISSIONS_BOUNDARY.explicitDeny();
        }
        if (session == SimulationDecision.EXPLICIT_DENY) {
            return PolicyType.SESSION_POLICY.explicitDeny();
        }
        if (scps.contains(SimulationDecision.IMPLICIT_DENY)) {
            return PolicyType.SERVICE_CONTROL_POLICY.noAllow(action);
        }
        if ((grant.required() || crossAccount) && !grant.allows()) {
            return grant.type().noAllow(action);
        }
        if (identity != SimulationDecision.ALLOWED && (crossAccount || !grant.sufficient())) {
            return PolicyType.IDENTITY_BASED_POLICY.noAllow(action);
        }
        if (boundary == SimulationDecision.ALLOWED && session != SimulationDecision.ALLOWED) {
            return PolicyType.SESSION_POLICY.noAllow(action);
        }
        return PolicyType.PERMISSIONS_BOUNDARY.noAllow(action);
    }

    public static String denied(String roleArn, String action, String resource, String reason) {
        return AccessDeniedMessages.notAuthorized(sessionArn(roleArn), action, resource, reason);
    }

    /**
     * The role's session, which makes the call, as an access denied message writes it:
     * {@code arn:aws:sts::account-id:assumed-role/role-name}.
     */
    public static String sessionArn(String roleArn) {
        try {
            AwsArnUtils.Arn role = AwsArnUtils.parse(roleArn);
            String roleName = role.resourceId();
            return AwsArnUtils.Arn.global(role.partition(), "sts", role.accountId(), StsResourceType.ASSUMED_ROLE.prefix() + roleName)
                    .toString();
        } catch (IllegalArgumentException ignored) {
            // A role ARN that does not parse names no session, so the message names the ARN as given.
            return roleArn;
        }
    }

    /**
     * What the resource's own policy said about a call, and how the access denied message names it.
     *
     * @param allows     whether it allows the call at all
     * @param sufficient whether, within one account, that allow grants the call without the
     *                   caller's identity-based policies
     * @param required   whether the call needs it to allow even within one account, as a role's
     *                   trust policy does
     * @param type       the policy type, as the access denied message names it
     */
    public record ResourceGrant(boolean explicitDeny, boolean allows, boolean sufficient, boolean required,
                                PolicyType type) {

        public static ResourceGrant of(ResourcePolicyDecision resourcePolicy) {
            boolean sufficient = resourcePolicy == ResourcePolicyDecision.ALLOW
                    || resourcePolicy == ResourcePolicyDecision.ALLOW_DIRECT
                    || resourcePolicy.isGrant();
            return new ResourceGrant(resourcePolicy == ResourcePolicyDecision.EXPLICIT_DENY,
                    sufficient || resourcePolicy == ResourcePolicyDecision.ALLOW_ACCOUNT, sufficient,
                    resourcePolicy == ResourcePolicyDecision.MISSING_REQUIRED_ALLOW, PolicyType.RESOURCE_BASED_POLICY);
        }

        public static ResourceGrant of(TrustDecision trust) {
            return new ResourceGrant(trust == TrustDecision.EXPLICIT_DENY,
                    trust == TrustDecision.ALLOW || trust == TrustDecision.ALLOW_ACCOUNT,
                    trust == TrustDecision.ALLOW, true, PolicyType.ROLE_TRUST_POLICY);
        }
    }
}
