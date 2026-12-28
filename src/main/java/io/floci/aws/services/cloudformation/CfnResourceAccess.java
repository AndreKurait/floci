package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartition.GlobalEndpoint;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestChecks.Check;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.SystemTags;
import io.floci.aws.services.cloudformation.GetStackOutputRoleAuthorizer.ExecutionIdentity;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.HeldDecision;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.HeldRequest;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.Needed;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Whether the stack operation being run may make a request of another service for one of the stack's resources:
 * decided for the stack's service role, or without one for the operation's caller with its session policies and
 * permissions boundary, as "you must also have permission to use the underlying services that are described in your
 * template" (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/troubleshooting.html). A rollback's and
 * a delete's requests are decided the same way. An operation nobody is known for is refused. Nothing is checked with
 * IAM enforcement off.
 */
@ApplicationScoped
public class CfnResourceAccess {

    private static final String CLOUDFORMATION = ServicePrincipals.of("cloudformation");
    /** What the name of a request member ends with that takes an ID. */
    private static final String ID = "Id";
    static final String TAG_KEYS = "aws:TagKeys";

    private final IamEnforcementFilter enforcement;
    private final GetStackOutputRoleAuthorizer operationCallers;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final RegionResolver regionResolver;

    @Inject
    public CfnResourceAccess(IamEnforcementFilter enforcement, GetStackOutputRoleAuthorizer operationCallers,
                             RoleResourceAccessAuthorizer roleAccess, RegionResolver regionResolver) {
        this.enforcement = enforcement;
        this.operationCallers = operationCallers;
        this.roleAccess = roleAccess;
        this.regionResolver = regionResolver;
    }

    /** Whether anything is checked at all. */
    public boolean enforces() {
        return enforcement.enforces();
    }

    /**
     * Requires what the IAM request {@code operation} with the Query parameters {@code form} needs when it is made
     * directly: its action on the resource, a create's tagging action and {@code iam:PassRole} for a role it passes,
     * with the condition keys the request and the resource give. IAM is called in its partition's global Region.
     *
     * @throws AwsException {@code AccessDenied} when it may not be made
     */
    public void requireIam(String operation, Map<String, String> form) {
        if (enforces()) {
            requireForm(operation, form,
                    AwsPartitions.find(regionResolver.getPartition()).orElseThrow().implicitGlobalRegion());
        }
    }

    /**
     * As {@link #requireIam}, for the request {@code operation} of another service of the Query protocol, made in
     * {@code region}.
     *
     * @throws AwsException {@code AccessDenied} when it may not be made
     */
    public void requireForm(String operation, Map<String, String> form, String region) {
        requireForm(operation, new SentRequest(null, form), List.of(), region);
    }

    /**
     * As {@link #requireForm(String, Map, String)}, for a Query {@code request} that may have more tags than it gives:
     * {@code open} names the condition keys of those as {@link IamPolicyEvaluator#OPEN_KEYS} does, and
     * {@code aws:TagKeys} among them where the request's tags are not every key it has.
     */
    void requireForm(String operation, SentRequest request, List<String> open, String region) {
        if (!enforces()) {
            return;
        }
        String partition = AwsRegions.partitionFor(region);
        RoleResourceAccessAuthorizer.CheckDecision decision = decision(partition, region, request);
        refuse(roleAccess.requestRefusalAs(operation, request, partition, region, regionResolver.getAccountId(),
                open.isEmpty() ? decision : (check, context) -> {
                    Map<String, List<String>> known = new LinkedHashMap<>(context);
                    if (open.contains(TAG_KEYS)) {
                        known.remove(TAG_KEYS);
                    }
                    known.put(IamPolicyEvaluator.OPEN_KEYS, open);
                    return decision.refusal(check, known);
                }, heldDecision(partition)));
    }

    /**
     * Requires what the request {@code operation} with the JSON {@code body}, its members named as the SDK's input
     * names them, needs when it is made directly in {@code region}, as {@link #requireIam} does for a request to IAM.
     * The tags CloudFormation gives with it ({@link SystemTags}) need nothing, nor does a request that only gives them.
     *
     * @throws AwsException {@code AccessDenied} when it may not be made
     */
    public void require(String operation, JsonNode body, String region) {
        if (!enforces() || SystemTags.only(operation, body)) {
            return;
        }
        String partition = AwsRegions.partitionFor(region);
        String madeIn = requestRegion(operation, region);
        SentRequest request = SentRequest.json(SystemTags.without(body));
        refuse(roleAccess.requestRefusalAs(operation, request, partition, madeIn, regionResolver.getAccountId(),
                decision(partition, madeIn, request), heldDecision(partition)));
    }

    /**
     * As {@link #require}, for a request to a service with one endpoint for the partition, whatever Region the stack is
     * in.
     *
     * @throws AwsException {@code AccessDenied} when it may not be made
     */
    public void requireGlobal(String operation, JsonNode body) {
        if (enforces()) {
            require(operation, body, AwsPartitions.byId(regionResolver.getPartition()).implicitGlobalRegion());
        }
    }

    /**
     * Requires {@code action} on each resource the request {@code operation} with the JSON {@code body} needs it on
     * when it is made directly in {@code region}, as {@link #require} does, and nothing else the request needs.
     *
     * @throws AwsException {@code AccessDenied} when it is not allowed on one of them
     */
    public void requireAction(String action, String operation, JsonNode body, String region) {
        if (enforces() && !SystemTags.only(operation, body)) {
            refuse(actionRefusal(action, operation, body, region));
        }
    }

    /**
     * Why {@link #requireAction} refuses, or empty when it does not. Asked only where something is checked
     * ({@link #enforces}).
     */
    Optional<String> actionRefusal(String action, String operation, JsonNode body, String region) {
        String partition = AwsRegions.partitionFor(region);
        String madeIn = requestRegion(operation, region);
        SentRequest request = SentRequest.json(SystemTags.without(body));
        RoleResourceAccessAuthorizer.CheckDecision decision = decision(partition, madeIn, request);
        return roleAccess.requestRefusalAs(operation, request, partition, madeIn, regionResolver.getAccountId(),
                (check, context) -> action.equals(check.action()) ? decision.refusal(check, context)
                        : Optional.empty(), held -> Optional.empty());
    }

    /**
     * Requires what the Query request {@code operation} with the parameters {@code form} needs when {@code roleArn}, a
     * role of any account, makes it in {@code region}, once the stack's service role or the operation's caller has
     * assumed that role in {@code stsRegion}, and gives the role's account. The role has to exist even where nothing
     * is checked.
     *
     * @throws AwsException {@code AccessDenied} when the role may not be assumed or may not make the request
     */
    public String requireAs(String roleArn, String stsRegion, String operation, Map<String, String> form,
                            String region) {
        String partition = AwsRegions.partitionFor(region);
        String account = operationCallers.assumeForResource(roleArn, regionResolver.getAccountId(), stsRegion,
                partition, this::asCalled);
        if (enforces()) {
            // The resources the request names, and their condition keys, are the role's account's.
            refuse(RequestScopes.callAsService(account, region, () -> roleAccess.requestRefusal(roleArn, operation,
                    new SentRequest(null, form), partition, region, account)));
        }
        return account;
    }

    /**
     * Requires {@code action} on {@code resource} for a request with the condition {@code keys} that is made in
     * {@code region}, and gives who makes it. Asked only where something is checked ({@link #enforces}).
     *
     * @throws AwsException {@code AccessDenied} when it may not be made
     */
    public Caller.Session requireAllowed(String action, String resource, Map<String, List<String>> keys,
                                         String region) {
        Caller.Session caller = caller(AwsRegions.partitionFor(region));
        refuse(roleAccess.sessionRefusal(caller.policies(), caller.session(), action, resource, region,
                asCalled(keys), null));
        return caller;
    }

    /**
     * Why {@code needed}, which a request with the JSON {@code body} needs, is not allowed, or empty when it is or when
     * only something left open could refuse it ({@link RoleResourceAccessAuthorizer#neededRefusal}). Asked only where
     * something is checked ({@link #enforces}).
     */
    Optional<String> neededRefusal(Needed needed, JsonNode body, String region) {
        String partition = AwsRegions.partitionFor(region);
        String madeIn = requestRegion(needed.action(), region);
        String account = regionResolver.getAccountId();
        SentRequest request = SentRequest.json(withIds(body, needed.action(), madeIn, account));
        try {
            return roleAccess.neededRefusal(needed, request, partition, madeIn, account,
                    decision(partition, madeIn, request));
        } catch (AwsException e) {
            return Optional.of(e.getMessage());
        }
    }

    /**
     * {@code body} with the ID a request names a resource by where the template gives its ARN: {@code workspaceId} is
     * what follows {@code workspace/} in the {@code Workspace} of a rule group. The ARN of a resource of another
     * service, account or Region stays, as its ID alone would be that of one here.
     */
    private static JsonNode withIds(JsonNode body, String action, String region, String account) {
        ObjectNode request = JacksonConfig.jsonMapper().createObjectNode();
        for (Map.Entry<String, JsonNode> member : body.properties()) {
            JsonNode given = member.getValue();
            String name = member.getKey();
            if (name.endsWith(ID) && given.isString() && AwsArnUtils.isArn(given.stringValue())) {
                AwsArnUtils.Arn arn = AwsArnUtils.parse(given.stringValue());
                String type = name.substring(0, name.length() - ID.length()) + "/";
                String id = AwsArnUtils.afterLastSlash(arn.resource());
                if (action.startsWith(arn.service() + ":") && arn.region().equals(region)
                        && arn.accountId().equals(account) && arn.resource().equalsIgnoreCase(type + id)) {
                    request.put(name, id);
                    continue;
                }
            }
            request.set(name, given);
        }
        return request;
    }

    /**
     * The {@code iam:PassRole} check of each role, and the {@code lambda:PassNetworkConnector} check of each network
     * connector, the JSON request {@code body} for {@code operation} passes when it is made in {@code region}, read as
     * the same direct request's are.
     */
    public List<Check> passedRoles(String operation, JsonNode body, String region) {
        return roleAccess.passedRoles(operation, SentRequest.json(body), AwsRegions.partitionFor(region), region,
                regionResolver.getAccountId());
    }

    /**
     * Requires each of {@code roles}, the {@link #passedRoles} of the request.
     *
     * @throws AwsException {@code AccessDenied} when one may not be passed
     */
    public void requirePassedRoles(String operation, JsonNode body, String region, List<Check> roles) {
        if (!enforces() || roles.isEmpty()) {
            return;
        }
        SentRequest request = SentRequest.json(SystemTags.without(body));
        refuse(roleAccess.passedRolesRefusalAs(operation, request, region, regionResolver.getAccountId(), roles,
                decision(AwsRegions.partitionFor(region), region, request)));
    }

    /**
     * Who makes the operation's requests, for a service that decides itself what else they need, as EC2 does for the
     * KMS key of a volume. Empty where nothing is checked.
     *
     * @throws AwsException {@code AccessDenied} when nobody is known for the operation
     */
    public Optional<Caller> requester(String region) {
        return enforces() ? Optional.of(caller(AwsRegions.partitionFor(region))) : Optional.empty();
    }

    /**
     * The Region a stack in {@code region} makes the request {@code operation} in: that of the service's only endpoint
     * where it has one for the whole partition, "because this endpoint is physically located in the US East (N.
     * Virginia) Region, IAM calls are always made to the us-east-1 Region"
     * (https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_condition-keys.html).
     */
    private static String requestRegion(String operation, String region) {
        return AwsPartitions.forRegionOrCommercial(region).globalEndpoint(operation.substring(0, operation.indexOf(':')))
                .filter(endpoint -> !endpoint.regionalized()).map(GlobalEndpoint::signingRegion).orElse(region);
    }

    private RoleResourceAccessAuthorizer.CheckDecision decision(String partition, String region, SentRequest request) {
        Caller.Session caller = caller(partition);
        return (check, context) -> roleAccess.sessionRefusal(caller.policies(), caller.session(), check.action(),
                check.resource(), region, asCalled(context), request.body());
    }

    /**
     * How a request the operation has its service make to another as the same caller, on what its resources hold, is
     * decided: DynamoDB's {@code kms:Decrypt} on the key of a table a stack's update reads.
     */
    private HeldDecision heldDecision(String partition) {
        Caller.Session caller = caller(partition);
        return HeldDecision.unlessUnusable(held -> roleAccess.sessionRefusal(caller.policies(), caller.session(),
                held.use().action(), held.target(), held.region(), calledAlsoVia(held), held.request()));
    }

    /** The keys of {@code held}, called via CloudFormation before its own service where that forwards its caller. */
    private Map<String, List<String>> calledAlsoVia(HeldRequest held) {
        if (!operationCallers.forwardsCaller()) {
            return held.context();
        }
        if (CloudFormationExecutionScope.checked().filter(ExecutionIdentity::cloudControl).isPresent()) {
            return IamEnforcementFilter.withUnnamedForwardedCall(held.context());
        }
        Map<String, List<String>> keys = new LinkedHashMap<>(held.context());
        IamConditionContextResolver.putForwardingServices(keys, List.of(CLOUDFORMATION, held.use().endpoint()));
        return keys;
    }

    /**
     * {@code context} with what the request says of how it was made. A role CloudFormation assumed makes its requests
     * itself. For the caller of the operation CloudFormation makes them, so {@code aws:ViaAWSService} is true and
     * {@code aws:CalledVia} names it. So does Cloud Control, but no AWS page says what {@code aws:CalledVia} names
     * there, so an Allow on it does not hold.
     */
    private Map<String, List<String>> asCalled(Map<String, List<String>> context) {
        if (!operationCallers.forwardsCaller()) {
            return context;
        }
        if (CloudFormationExecutionScope.checked().filter(ExecutionIdentity::cloudControl).isEmpty()) {
            return IamEnforcementFilter.withForwardedCall(context, CLOUDFORMATION);
        }
        return IamEnforcementFilter.withUnnamedForwardedCall(context);
    }

    private Caller.Session caller(String partition) {
        Optional<Caller.Session> known;
        try {
            known = operationCallers.reader(regionResolver.getAccountId(), partition);
        } catch (AwsException e) {
            throw denied(e.getMessage());
        }
        return known.filter(caller -> caller.policies() != null && caller.session() != null)
                .orElseThrow(() -> denied("The request names no caller."));
    }

    private static void refuse(Optional<String> refusal) {
        refusal.ifPresent(reason -> {
            throw denied(reason);
        });
    }

    static AwsException denied(String reason) {
        return new CfnRequestRefusedException(reason);
    }
}
