package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.LambdaAlias;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.model.LambdaUrlConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * CloudFormation provisioning for the types that address a function from outside it:
 * {@code AWS::Lambda::Permission} and {@code AWS::Lambda::Url}. {@code AWS::Lambda::Version} and
 * {@code AWS::Lambda::Alias} belong to {@link LambdaVersionAliasCfnProvisioner}.
 *
 * <p>{@code AWS::Lambda::Url}: the physical id is the {@code FunctionArn} the URL is attached to
 * (the alias ARN when {@code Qualifier} names one), which is both the schema's primary identifier
 * and enough to address the config again, since a qualified ARN parses back into function and
 * qualifier. {@code Fn::GetAtt FunctionUrl} is the URL itself; a template that omits the attribute
 * would otherwise export the literal string {@code "LogicalId.FunctionUrl"}. The CloudFormation
 * property names for the URL are already the ones the Lambda API takes, {@code Cors} members
 * included, so they are passed through rather than translated.
 *
 * <p>The physical id doubles as the delete handle, since {@link #delete(String, String, String)}
 * only receives the physical id. It stores {@code <functionName>|<statementId>}, and '|' cannot
 * appear in a function name or ARN.
 *
 * <p>Stack updates re-provision every resource in the template, so this is idempotent. The previous
 * statement is captured and removed before the replacement is added, since AddPermission rejects a
 * duplicate Sid, and it goes back if the replacement is rejected. When the update goes on and a later
 * resource fails, the statement it took off is kept in {@link CfnRollback#LAMBDA_PERMISSION_UPDATE_SNAPSHOT_ATTR}
 * with the physical id the permission had, and {@link #rollbackUpdate} takes the statement the update added off its
 * function, puts the removed one back on its own, and names the earlier id again.
 *
 * <p>A function an ARN names in another account is that account's: adding a statement to it, and taking one off it
 * when the template names another function now, when the resource is deleted and when an update is undone, are each
 * asked of the stack's service role, or of the caller without one, and of that function's own policy
 * ({@link CfnLambdaFunctions}) before anything is read or removed, and are made in that account.
 */
@ApplicationScoped
public class LambdaAddressingCfnProvisioner implements CfnResourceProvisioner {

    private static final String PERMISSION = "AWS::Lambda::Permission";
    private static final String URL = "AWS::Lambda::Url";
    private static final String SNAPSHOT = CfnRollback.LAMBDA_PERMISSION_UPDATE_SNAPSHOT_ATTR;
    /** The configuration of a URL before an update in place. */
    private static final String URL_SNAPSHOT = "__FlociLambdaUrlUpdateSnapshot";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final TypeReference<Map<String, Object>> STATEMENT = new TypeReference<>() { };
    // The optional AWS::Lambda::Permission string properties, which share their names with the
    // AddPermission members that become the statement's conditions.
    private static final List<String> PERMISSION_CONDITION_PROPERTIES = List.of(
            "SourceArn", "SourceAccount", "PrincipalOrgID", "FunctionUrlAuthType", "EventSourceToken");

    private final LambdaService lambdaService;
    private final CfnLambdaFunctions functions;

    @Inject
    public LambdaAddressingCfnProvisioner(LambdaService lambdaService, CfnLambdaFunctions functions) {
        this.lambdaService = lambdaService;
        this.functions = functions;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(PERMISSION, URL);
    }

    /**
     * A function URL is named by the ARN of what it serves: an alias's ARN, which is the alias's
     * own id, or its function's, which matches nothing since a function's id is its name.
     */
    @Override
    public boolean takesParentPhysicalId(String resourceType) {
        return URL.equals(resourceType);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case PERMISSION -> provisionPermission(r, props, ctx);
            case URL -> provisionUrl(r, props, ctx);
            default -> throw new IllegalStateException(
                    "LambdaAddressingCfnProvisioner cannot handle " + r.getResourceType());
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null) {
            return;
        }
        if (URL.equals(resourceType)) {
            // The physical id is the function (or alias) ARN, which resolveWithQualifier splits back
            // into name and qualifier, so no create-time attribute is needed to find the config.
            CfnDeletes.safeDelete("function URL", physicalId,
                    () -> lambdaService.deleteFunctionUrlConfig(region, physicalId, null),
                    "ResourceNotFoundException");
            return;
        }
        if (!PERMISSION.equals(resourceType)) {
            return;
        }
        int sep = physicalId.lastIndexOf('|');
        if (sep <= 0) {
            return;
        }
        String function = physicalId.substring(0, sep);
        String statementId = physicalId.substring(sep + 1);
        requirePermissionRemoval(function, statementId, region);
        try {
            // Null qualifier: this provisioner only ever adds statements on the unqualified
            // function, so that is the resource the statement is scoped to.
            functions.actingIn(region, function, () -> {
                lambdaService.removePermission(region, function, null, statementId);
                return null;
            });
        } catch (AwsException e) {
            // The statement or its function is already gone, so a DeleteStack retry must not
            // fail the resource for work that is already done.
            if (!"ResourceNotFoundException".equals(e.getErrorCode()) && e.getHttpStatus() != 404) {
                throw e;
            }
        }
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT);
        resource.getAttributes().remove(URL_SNAPSHOT);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT);
        resource.getAttributes().remove(URL_SNAPSHOT);
        ReplacementCleanup.clear(resource);
    }

    /**
     * Takes the statement a failed update's permission added off its function, puts the statement the
     * update had removed back on its own function, which can be another one when {@code FunctionName}
     * changed, and names the physical id the permission had before the update. A restore that fails keeps
     * the snapshot, so the rollback can be run again. A function URL gets the configuration it had, or, where the
     * update made one on another function, the one that is still on the former.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (URL.equals(resource.getResourceType())) {
            return rollbackUrlUpdate(resource);
        }
        JsonNode snapshot = PERMISSION.equals(resource.getResourceType())
                ? CfnRollback.updateSnapshot(resource, SNAPSHOT) : null;
        if (snapshot == null) {
            return CfnResourceProvisioner.super.rollbackUpdate(resource);
        }
        String region = CfnRollback.snapshotText(snapshot, "region");
        RuntimeException removalFailure = null;
        try {
            delete(PERMISSION, resource.getPhysicalId(), region);
        } catch (RuntimeException e) {
            removalFailure = e;
        }
        JsonNode removed = snapshot.path("removed");
        if (removed.isObject()) {
            try {
                restoreStatement(region, CfnRollback.snapshotText(removed, "functionName"),
                        MAPPER.convertValue(removed.path("statement"), STATEMENT));
            } catch (RuntimeException restoreFailure) {
                if (removalFailure != null) {
                    restoreFailure.addSuppressed(removalFailure);
                }
                throw restoreFailure;
            }
        }
        if (removalFailure != null) {
            throw removalFailure;
        }
        resource.setPhysicalId(CfnRollback.snapshotText(snapshot, "priorId"));
        resource.getAttributes().remove(SNAPSHOT);
        return true;
    }

    private boolean rollbackUrlUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, URL_SNAPSHOT);
        if (snapshot != null) {
            lambdaService.restoreFunctionUrlConfig(CfnRollback.snapshotText(snapshot, "region"),
                    resource.getPhysicalId(), MAPPER.convertValue(snapshot.path("url"), LambdaUrlConfig.class));
            resource.getAttributes().remove(URL_SNAPSHOT);
        }
        return true;
    }

    private static void saveSnapshot(StackResource r, String region, String priorPhysicalId,
                                     RemovedStatement removed) {
        ObjectNode snapshot = MAPPER.createObjectNode()
                .put("region", region)
                .put("priorId", priorPhysicalId);
        if (removed != null) {
            snapshot.putObject("removed")
                    .put("functionName", removed.functionName())
                    .set("statement", MAPPER.valueToTree(removed.statement()));
        }
        r.getAttributes().put(SNAPSHOT, snapshot.toString());
    }

    private void provisionPermission(StackResource r, JsonNode props, ProvisionContext ctx) {
        String functionName = ctx.resolveOptional(props, "FunctionName");
        String statementId = r.getLogicalId();
        r.getAttributes().remove(SNAPSHOT);
        Map<String, Object> request = new HashMap<>();
        request.put("StatementId", statementId);
        request.put("Action", ctx.resolveOptional(props, "Action"));
        request.put("Principal", ctx.resolveOptional(props, "Principal"));
        for (String property : PERMISSION_CONDITION_PROPERTIES) {
            String value = permissionCondition(props, property, ctx);
            if (value != null) {
                request.put(property, value);
            }
        }
        if (permissionCondition(props, "InvokedViaFunctionUrl", ctx) != null) {
            request.put("InvokedViaFunctionUrl", ctx.resolveOptionalBoolean(props, "InvokedViaFunctionUrl"));
        }

        // Stack updates re-provision every resource; drop the previous statement first so
        // AddPermission does not reject the duplicate Sid. The old physical id carries the
        // function the statement was originally attached to. AddPermission rejects a duplicate
        // Sid, so the new statement cannot simply be added first — instead the old one is
        // captured before removal and put back if the replacement is rejected. Every property is
        // resolved before this, so a template that cannot be resolved leaves the statement on.
        String priorPhysicalId = r.getPhysicalId();
        requirePermissionWrites(functionName, request, priorPhysicalId, ctx.region());
        RemovedStatement removed = removePreviousStatement(priorPhysicalId, ctx.region());
        if (priorPhysicalId != null) {
            saveSnapshot(r, ctx.region(), priorPhysicalId, removed);
        }
        try {
            functions.actingIn(ctx.region(), functionName,
                    () -> lambdaService.addPermission(ctx.region(), functionName, null, request));
        } catch (RuntimeException failure) {
            // Without this the rejected update leaves the function with no statement at all, and
            // rollback does not restore it: callers that could invoke before the update lose access.
            if (removed != null) {
                try {
                    restoreStatement(ctx.region(), removed.functionName(), removed.statement());
                } catch (RuntimeException restoreFailure) {
                    CfnRollback.leaveUndo(r, failure, restoreFailure);
                }
            }
            throw failure;
        }
        r.setPhysicalId(functionName + "|" + statementId);
    }

    /**
     * The value of a property that becomes a condition of the statement, or null when the template leaves it out,
     * {@code AWS::NoValue} included. One that is written but resolves to nothing, as a {@code Ref} to an empty
     * parameter does, is refused: without its condition the statement would allow more than the template asks for.
     */
    private static String permissionCondition(JsonNode props, String property, ProvisionContext ctx) {
        if (props == null || !props.has(property)
                || ctx.engine().omitNoValue(props.get(property)).isMissingNode()) {
            return null;
        }
        String value = ctx.resolveOptional(props, property);
        if (value == null || value.isBlank()) {
            throw new AwsException("ValidationError", "Property " + property + " cannot be empty.", 400);
        }
        return value;
    }

    private void provisionUrl(StackResource r, JsonNode props, ProvisionContext ctx) {
        String targetFunctionArn = ctx.resolveOptional(props, "TargetFunctionArn");
        if (targetFunctionArn == null || targetFunctionArn.isBlank()) {
            throw new AwsException("ValidationError", URL + " requires TargetFunctionArn.", 400);
        }
        if (functions.isAnotherAccounts(targetFunctionArn)) {
            // Making, changing and deleting a URL are none of what a function's policy can grant another account
            // (https://docs.aws.amazon.com/lambda/latest/dg/access-control-resource-based.html). LambdaService would
            // give the URL to the function of that name in the stack's own account.
            throw new AwsException("ValidationError",
                    "TargetFunctionArn cannot name another account's function: " + targetFunctionArn, 400);
        }
        String qualifier = ctx.resolveOptional(props, "Qualifier");
        String authType = ctx.resolveOptional(props, "AuthType");

        Map<String, Object> request = new HashMap<>();
        // AuthType is required, by the resource and by CreateFunctionUrlConfig alike, so a template
        // that leaves it out is refused by the call; an update that leaves it out keeps the URL's.
        if (authType != null && !authType.isBlank()) {
            request.put("AuthType", authType);
        }
        String invokeMode = ctx.resolveOptional(props, "InvokeMode");
        if (invokeMode != null && !invokeMode.isBlank()) {
            request.put("InvokeMode", invokeMode);
        } else if (ctx.previouslyDeclared("InvokeMode")) {
            // A dropped mode leaves the URL as it was; its default is BUFFERED (CreateFunctionUrlConfig).
            request.put("InvokeMode", "BUFFERED");
        }
        Map<String, Object> cors = corsRequest(props, ctx);
        LambdaUrlConfig existing = urlConfig(ctx.region(), targetFunctionArn, qualifier);
        boolean updating = existing != null && existing.getFunctionArn().equals(r.getPhysicalId());
        if (cors != null) {
            request.put("Cors", cors);
        } else if (updating) {
            // Present and null, which is how UpdateFunctionUrlConfig is told to clear the policy;
            // omitting the member leaves the CORS rules the template no longer declares in place.
            request.put("Cors", null);
        }

        // provision is the update path too, and CreateFunctionUrlConfig answers 409 on a function
        // that already has one, as it does where that one is not this resource's. Which call to make
        // follows from whether the *intended* target has the resource's config, not from isUpdate():
        // TargetFunctionArn and Qualifier are create-only, so an update that changed either has to
        // create against the new function. The URL on the former one goes once the update committed.
        r.getAttributes().remove(URL_SNAPSHOT);
        if (updating) {
            ObjectNode snapshot = MAPPER.createObjectNode().put("region", ctx.region());
            snapshot.set("url", MAPPER.valueToTree(existing));
            r.getAttributes().put(URL_SNAPSHOT, snapshot.toString());
        } else {
            ctx.requireCreate(r, props);
        }
        LambdaUrlConfig urlConfig = updating
                ? lambdaService.updateFunctionUrlConfig(ctx.region(), targetFunctionArn, qualifier, request)
                : lambdaService.createFunctionUrlConfig(ctx.region(), targetFunctionArn, qualifier, request);

        r.setPhysicalId(urlConfig.getFunctionArn());
        r.getAttributes().put("FunctionArn", urlConfig.getFunctionArn());
        r.getAttributes().put("FunctionUrl", urlConfig.getFunctionUrl());
    }

    /** The URL the function or its alias has, or null. */
    private LambdaUrlConfig urlConfig(String region, String functionName, String qualifier) {
        try {
            return lambdaService.getFunctionUrlConfig(region, functionName, qualifier);
        } catch (AwsException e) {
            // Only "there is no config" means create. A missing function, or a qualifier that does
            // not match the ARN, has to fail the resource rather than be retried as a create.
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                return null;
            }
            throw e;
        }
    }

    /**
     * The {@code Cors} block as the Lambda API takes it, or null when the template has none.
     * {@code AllowCredentials} must arrive as a Boolean and {@code MaxAge} as a number: the service
     * reads them with {@code Boolean.TRUE.equals} and an int coercion, so the resolved strings the
     * template engine hands back for scalars would read as false and 0.
     */
    private Map<String, Object> corsRequest(JsonNode props, ProvisionContext ctx) {
        JsonNode cors = props == null ? null : props.get("Cors");
        if (cors == null || cors.isNull() || !cors.isObject()) {
            return null;
        }
        Map<String, Object> request = new HashMap<>();
        putList(request, "AllowHeaders", ctx.resolveStringList(cors, "AllowHeaders"));
        putList(request, "AllowMethods", ctx.resolveStringList(cors, "AllowMethods"));
        putList(request, "AllowOrigins", ctx.resolveStringList(cors, "AllowOrigins"));
        putList(request, "ExposeHeaders", ctx.resolveStringList(cors, "ExposeHeaders"));
        String allowCredentials = ctx.resolveOptional(cors, "AllowCredentials");
        if (allowCredentials != null && !allowCredentials.isBlank()) {
            request.put("AllowCredentials", Boolean.parseBoolean(allowCredentials));
        }
        String maxAge = ctx.resolveOptional(cors, "MaxAge");
        if (maxAge != null && !maxAge.isBlank()) {
            try {
                request.put("MaxAge", Integer.valueOf(maxAge.trim()));
            } catch (NumberFormatException e) {
                throw new AwsException("ValidationError",
                        URL + " Cors.MaxAge must be a number, got: " + maxAge, 400);
            }
        }
        return request;
    }

    private static void putList(Map<String, Object> request, String key, List<String> values) {
        if (values != null && !values.isEmpty()) {
            request.put(key, values);
        }
    }

    /** A statement taken off a function so it can be put back if the replacement fails. */
    private record RemovedStatement(String functionName, Map<String, Object> statement) {}

    private RemovedStatement removePreviousStatement(String physicalId, String region) {
        if (physicalId == null) {
            return null;
        }
        int sep = physicalId.lastIndexOf('|');
        if (sep <= 0) {
            return null;
        }
        String functionName = physicalId.substring(0, sep);
        String statementId = physicalId.substring(sep + 1);
        Map<String, Object> statement = findStatement(region, functionName, statementId);
        try {
            functions.actingIn(region, functionName, () -> {
                lambdaService.removePermission(region, functionName, null, statementId);
                return null;
            });
        } catch (AwsException ignored) {
            // statement or function already gone — nothing to replace, nothing to restore
            return null;
        }
        return statement == null ? null : new RemovedStatement(functionName, statement);
    }

    /**
     * Requires, before anything is read or removed, the right to add the statement to the function the template
     * names now and to remove the one the previous version of the resource added, each on a function of the stack's
     * own account as on another's: a statement decides who may call the function.
     */
    private void requirePermissionWrites(String functionName, Map<String, Object> request, String priorPhysicalId,
                                         String region) {
        functions.requireOnAnyFunction("AddPermission", region, functionName, request);
        int sep = priorPhysicalId == null ? -1 : priorPhysicalId.lastIndexOf('|');
        if (sep > 0) {
            requirePermissionRemoval(priorPhysicalId.substring(0, sep), priorPhysicalId.substring(sep + 1), region);
        }
    }

    private void requirePermissionRemoval(String functionName, String statementId, String region) {
        functions.requireOnAnyFunction("RemovePermission", region, functionName, Map.of("StatementId", statementId));
    }

    /**
     * Puts a statement taken off a function back, when the stack's service role, or the caller of the operation, may
     * add it: the function can be another account's, which its own policy decides beside them.
     */
    private void restoreStatement(String region, String functionName, Map<String, Object> statement) {
        functions.requireOnAnyFunction("AddPermission", region, functionName, restoredRequest(statement));
        functions.actingIn(region, functionName, () -> {
            lambdaService.restorePermissionStatement(region, functionName, statement);
            return null;
        });
    }

    /** The AddPermission members a statement stands for, as far as the policies that decide on it can tell. */
    private static Map<String, Object> restoredRequest(Map<String, Object> statement) {
        Map<String, Object> request = new HashMap<>();
        request.put("StatementId", statement.get("Sid"));
        request.put("Action", statement.get("Action"));
        Object principal = statement.get("Principal");
        if (principal instanceof Map<?, ?> named && !named.isEmpty()) {
            principal = named.values().iterator().next();
        }
        request.put("Principal", principal);
        return request;
    }

    private Map<String, Object> findStatement(String region, String functionName, String statementId) {
        try {
            Object policy = functions.actingIn(region, functionName,
                    () -> lambdaService.getPolicy(region, functionName, null)).get("policy");
            if (policy instanceof Map<?, ?> policyMap
                    && policyMap.get("Statement") instanceof List<?> statements) {
                for (Object candidate : statements) {
                    if (candidate instanceof Map<?, ?> statement
                            && statementId.equals(statement.get("Sid"))) {
                        Map<String, Object> copy = new LinkedHashMap<>();
                        statement.forEach((k, v) -> copy.put(String.valueOf(k), v));
                        return copy;
                    }
                }
            }
        } catch (AwsException e) {
            if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                // Without the statement a refused update could not put it back.
                throw e;
            }
        }
        return null;
    }

}
