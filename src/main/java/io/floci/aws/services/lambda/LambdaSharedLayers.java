package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.RequestCallerResolver;
import io.floci.aws.services.iam.RequestPrincipal;
import io.floci.aws.services.lambda.model.LambdaLayerVersion;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * The layer versions of another account that their owner shares with a caller. A layer version is read in the account
 * its ARN names, through that account's resource-based policy, never as a layer of the caller's own: "To use a layer in
 * another account, the owner of that account must grant your account permission in a resource-based policy" (Lambda
 * Developer Guide, "Providing access to layers"). The layer version's policy is asked for
 * {@code lambda:GetLayerVersion} with the caller as principal, so a layer with no policy, one that names other
 * accounts, or one whose condition the caller does not meet is not shared, and the caller sees what it sees for a
 * layer that does not exist.
 *
 * <p>This is the resource-policy half of a cross-account request. With IAM enforcement on, the caller's own policies
 * are asked as well, by the enforcement filter, before a request reaches here.
 */
@ApplicationScoped
public class LambdaSharedLayers {

    static final String GET_ACTION = "lambda:GetLayerVersion";

    private static final Pattern LAYER_VERSION_ARN = Pattern.compile(LambdaArnUtils.LAYER_VERSION_ARN_PATTERN);

    private final LambdaLayerStore layerStore;
    private final IamPolicyEvaluator evaluator;
    private final RequestCallerResolver callers;
    private final IamService iamService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public LambdaSharedLayers(LambdaLayerStore layerStore, IamPolicyEvaluator evaluator, RequestCallerResolver callers,
                              IamService iamService, RegionResolver regionResolver, ObjectMapper objectMapper) {
        this.layerStore = layerStore;
        this.evaluator = evaluator;
        this.callers = callers;
        this.iamService = iamService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    /**
     * The layer version {@code layerVersionArn} names when it is another account's and its policy allows the caller of
     * the current request to get it; empty for an ARN of the caller's own account or another partition, a layer
     * version that does not exist and one whose policy does not allow the caller.
     */
    public Optional<LambdaLayerVersion> sharedWithCaller(String layerVersionArn) {
        return shared(layerVersionArn, regionResolver.getAccountId(), regionResolver.getPartition(), callers::caller);
    }

    /**
     * The layer version {@code layerVersionArn} names when it is another account's and its policy allows the root of
     * {@code accountId}, the account of a function in {@code functionRegion}, to get it. Outside a request, as a
     * function's layers are mounted when it starts, there is no caller to ask, so a policy that names only a user or
     * a role of that account does not share the layer here.
     */
    public Optional<LambdaLayerVersion> sharedWithAccount(String layerVersionArn, String accountId,
                                                          String functionRegion) {
        String partition = regionResolver.partitionForRegion(functionRegion);
        return shared(layerVersionArn, accountId, partition, () -> rootOf(accountId, partition));
    }

    /**
     * The layer version {@code layerVersionArn} names when it is another account's and its owner keeps it for
     * {@code accountId}, the account of a function in {@code functionRegion} that had it when the owner took the
     * permission back or deleted the version ({@link LambdaLayerVersion#getKeptForAccounts()}): "Event Functions that
     * already use the layer version can continue to use it", and "any Event Function that already references the
     * deleted layer version continues to run with that layer content" (Lambda Developer Guide, "Providing access to
     * layers" and "Deleting a layer version"). Finds a deleted version, which {@link #sharedWithAccount} does not, and
     * answers for no account that is not recorded, whatever the policy says.
     */
    public Optional<LambdaLayerVersion> keptForAccount(String layerVersionArn, String accountId,
                                                       String functionRegion) {
        return reference(layerVersionArn, accountId, regionResolver.partitionForRegion(functionRegion))
                .flatMap(ref -> layerStore.getForFunction(ref.arn().accountId(), ref.arn().region(), ref.layerName(),
                        ref.version()))
                .filter(layer -> layerVersionArn.equals(layer.getLayerVersionArn()))
                .filter(layer -> layer.getKeptForAccounts() != null && layer.getKeptForAccounts().contains(accountId));
    }

    private Optional<LambdaLayerVersion> shared(String layerVersionArn, String callerAccount, String partition,
                                                Supplier<CallerArns> caller) {
        return reference(layerVersionArn, callerAccount, partition)
                .flatMap(ref -> layerStore.getForAccount(ref.arn().accountId(), ref.arn().region(), ref.layerName(),
                                ref.version())
                        .filter(layer -> layerVersionArn.equals(layer.getLayerVersionArn()))
                        .filter(layer -> layer.getPolicy() != null && !layer.getPolicy().isEmpty())
                        .filter(layer -> allows(layer.getPolicy(), ref.arn(), callerAccount, caller.get())));
    }

    /** The layer version of another account in {@code partition} that {@code layerVersionArn} names, if it does. */
    private static Optional<Reference> reference(String layerVersionArn, String callerAccount, String partition) {
        if (layerVersionArn == null || !LAYER_VERSION_ARN.matcher(layerVersionArn).matches()) {
            return Optional.empty();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(layerVersionArn);
        String[] parts = arn.resource().split(":");
        if (parts.length != 3 || !LambdaResourceType.LAYER.stem().equals(parts[0])) {
            return Optional.empty();
        }
        // another partition is unreachable whatever a policy says, and the caller's own layer is not shared
        if (AwsArnUtils.isForeignPartition(arn, partition) || !AwsArnUtils.isForeignAccount(arn, callerAccount)) {
            return Optional.empty();
        }
        try {
            return Optional.of(new Reference(arn, parts[1], Long.parseLong(parts[2])));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    private record Reference(AwsArnUtils.Arn arn, String layerName, long version) {
    }

    private boolean allows(List<Map<String, Object>> statements, AwsArnUtils.Arn arn, String callerAccount,
                           CallerArns caller) {
        String layerVersionArn = arn.toString();
        Map<String, List<String>> context = new HashMap<>();
        caller.putPrincipalKeys(context);
        Map<String, List<String>> effective = IamConditionContextResolver.withGlobalContext(context, layerVersionArn,
                arn.region(), callerAccount, arn.accountId(), GET_ACTION);
        ResourcePolicyDecision decision = evaluator.evaluateResourcePolicyFor(List.of(policyDocument(statements)),
                RequestPrincipal.caller(caller), GET_ACTION, layerVersionArn, effective);
        // ALLOW_ACCOUNT is a grant to the caller's whole account, which is how AddLayerVersionPermission shares one.
        return decision == ResourcePolicyDecision.ALLOW || decision == ResourcePolicyDecision.ALLOW_ACCOUNT
                || decision == ResourcePolicyDecision.ALLOW_DIRECT;
    }

    private CallerArns rootOf(String accountId, String partition) {
        String rootArn = AwsArnUtils.Arn.global(partition, "iam", accountId, IamResourceType.ROOT.prefix()).toString();
        return CallerArns.accountRoot(rootArn, accountId)
                .withOrganization(iamService.organizationContextOf(accountId).orElse(null));
    }

    private String policyDocument(List<Map<String, Object>> statements) {
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("Version", "2012-10-17");
        policy.put("Statement", statements);
        try {
            return objectMapper.writeValueAsString(policy);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not serialize the layer version policy", e);
        }
    }
}
