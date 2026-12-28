package io.floci.aws.services.efs;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.PolicyDocument;
import io.floci.aws.services.iam.RequestCallerResolver;
import io.floci.aws.services.iam.RequestPrincipal;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Sets a file system policy as {@code PutFileSystemPolicy} does: not one "malformed or contains an error such as a
 * parameter value that is not valid or a missing required parameter", nor one that "will lock out, or prevent, the IAM
 * principal that is making the request from making future PutFileSystemPolicy requests on this file system", unless the
 * request bypasses that check.
 *
 * <p>A policy locks the caller out by a statement that denies it the action. One with a condition on a key that is not
 * known here, as the source address, is not counted: a later request may bring any value of it.
 *
 * @see <a href="https://docs.aws.amazon.com/efs/latest/ug/API_PutFileSystemPolicy.html">AWS's page</a>
 */
@ApplicationScoped
public class EfsFileSystemPolicies {

    private static final String PUT_POLICY =
            IamAuthorizedActions.actionFor("elasticfilesystem", "PutFileSystemPolicy");
    private static final int MAX_LENGTH = 20_000;

    private final EfsService efs;
    private final RequestCallerResolver callers;
    private final IamPolicyEvaluator evaluator;
    private final ObjectMapper objectMapper;

    @Inject
    public EfsFileSystemPolicies(EfsService efs, RequestCallerResolver callers, IamPolicyEvaluator evaluator,
                                 ObjectMapper objectMapper) {
        this.efs = efs;
        this.callers = callers;
        this.evaluator = evaluator;
        this.objectMapper = objectMapper;
    }

    /** As {@link #put(String, String, String, boolean, CallerArns)}, for the caller of the current request. */
    public void put(String region, String fileSystemId, String policy, boolean bypassLockoutCheck) {
        put(region, fileSystemId, policy, bypassLockoutCheck, null);
    }

    /**
     * Sets the policy of a file system.
     *
     * @param bypassLockoutCheck whether the policy may lock {@code caller} out
     * @param caller             who sets it; null for the caller of the current request, or outside of one the account
     * @throws EfsException {@code InvalidPolicyException} when it is no policy or locks the caller out
     */
    public void put(String region, String fileSystemId, String policy, boolean bypassLockoutCheck,
                    CallerArns caller) {
        String arn = efs.getFileSystem(region, fileSystemId).getFileSystemArn();
        JsonNode document = document(policy);
        if (!bypassLockoutCheck && locksOut(document, arn, caller == null ? callers.caller() : caller)) {
            throw EfsException.invalidPolicy("The new file system policy would prevent the caller of this request from "
                    + "changing it with PutFileSystemPolicy in the future. Set BypassPolicyLockoutSafetyCheck to true "
                    + "to apply it nevertheless.");
        }
        efs.putFileSystemPolicy(region, fileSystemId, policy);
    }

    private JsonNode document(String policy) {
        if (policy == null || policy.isBlank()) {
            throw EfsException.invalidPolicy("A file system policy is required.");
        }
        if (policy.length() > MAX_LENGTH) {
            throw EfsException.invalidPolicy("A file system policy can have at most " + MAX_LENGTH + " characters.");
        }
        JsonNode document;
        try {
            document = objectMapper.readTree(policy);
        } catch (JacksonException e) {
            throw EfsException.invalidPolicy("The file system policy is not valid JSON.");
        }
        if (document == null || !document.isObject()) {
            throw EfsException.invalidPolicy("The file system policy is not a JSON object.");
        }
        if (!PolicyDocument.statementsOf(document).stream().allMatch(EfsFileSystemPolicies::isStatement)) {
            throw EfsException.invalidPolicy("Each statement of a file system policy needs an Effect of Allow or Deny, "
                    + "a Principal or NotPrincipal, and an Action or NotAction.");
        }
        return document;
    }

    /** Whether a statement has the elements IAM's policy grammar needs of a resource policy's. */
    private static boolean isStatement(JsonNode statement) {
        String effect = JsonNodes.asText(statement.path("Effect"), null);
        return ("Allow".equals(effect) || "Deny".equals(effect))
                && (statement.hasNonNull("Principal") || statement.hasNonNull("NotPrincipal"))
                && (statement.hasNonNull("Action") || statement.hasNonNull("NotAction"));
    }

    private boolean locksOut(JsonNode document, String arn, CallerArns caller) {
        AwsArnUtils.Arn fileSystem = AwsArnUtils.parse(arn);
        Map<String, List<String>> keys = new HashMap<>();
        caller.putPrincipalKeys(keys);
        // AWS's own endpoint takes no other request.
        keys.put("aws:SecureTransport", List.of("true"));
        Map<String, List<String>> context = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        context.putAll(IamConditionContextResolver.withGlobalContext(keys, arn, fileSystem.region(),
                fileSystem.accountId(), fileSystem.accountId()));
        ArrayNode decided = objectMapper.createArrayNode();
        PolicyDocument.statementsOf(document).stream().filter(statement -> readsOnly(statement, context))
                .forEach(decided::add);
        ObjectNode policy = objectMapper.createObjectNode().put("Version", "2012-10-17");
        policy.set("Statement", decided);
        return evaluator.evaluateResourcePolicyFor(
                List.of(ResourcePolicyProvider.withResource(objectMapper, policy.toString(), arn)),
                RequestPrincipal.caller(caller), PUT_POLICY, arn, context) == ResourcePolicyDecision.EXPLICIT_DENY;
    }

    /** Whether each key the conditions of {@code statement} read is in {@code context}. */
    private static boolean readsOnly(JsonNode statement, Map<String, List<String>> context) {
        return statement.path("Condition").valueStream()
                .allMatch(operator -> context.keySet().containsAll(operator.propertyNames()));
    }
}
