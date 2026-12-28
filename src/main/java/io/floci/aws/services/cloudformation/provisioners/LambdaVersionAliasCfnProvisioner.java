package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.ResourceCreation;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.lambda.LambdaArnUtils;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.ProvisionedAllocationRetiringException;
import io.floci.aws.services.lambda.ProvisionedConcurrencyPool;
import io.floci.aws.services.lambda.model.LambdaAlias;
import io.floci.aws.services.lambda.model.LambdaFunction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * CloudFormation provisioning for {@code AWS::Lambda::Version} and {@code AWS::Lambda::Alias}.
 *
 * <p>Covers only these two types, not {@code AWS::Lambda::Function}, which
 * {@code LambdaCfnProvisioner} owns. The
 * two types are what SAM's {@code AutoPublishAlias} expands into, and without them an
 * alias-qualified invoke ({@code <function>:production}) fails with "Alias not found" even though
 * the template declared the alias and the stack reported CREATE_COMPLETE.
 *
 * <p>The Lambda service already implements both operations, so this is plumbing rather than new
 * service behavior.
 */
@ApplicationScoped
public class LambdaVersionAliasCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(LambdaVersionAliasCfnProvisioner.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SNAPSHOT_ATTR = "__FlociLambdaAliasUpdateSnapshot";
    /**
     * Marks a version that was there when the stack asked for one, as its function had not changed since, and holds
     * the settings it had where the stack puts its own on it.
     */
    static final String FOUND_ATTR = "__FlociLambdaVersionFound";
    /** How long an alias waits for its provisioned concurrency to initialize, and how often it looks. */
    private static final Duration READINESS_TIMEOUT = Duration.ofMinutes(5);
    private static final Duration READINESS_POLL = Duration.ofMillis(200);

    private static final Duration PROVISIONED_RETIREMENT_WAIT = Duration.ofSeconds(30);

    private final LambdaService lambdaService;
    private final CfnLambdaFunctions functions;
    private final ProvisionedConcurrencyPool provisionedConcurrency;
    private final LambdaAliasDeployment deployments;
    private final LongSupplier nanoTime;
    private final Sleeper sleeper;
    private final Duration readyWait;
    private final Duration poll;

    @Inject
    public LambdaVersionAliasCfnProvisioner(LambdaService lambdaService, CfnLambdaFunctions functions,
                                           ProvisionedConcurrencyPool provisionedConcurrency,
                                           LambdaAliasDeployment deployments) {
        this(lambdaService, functions, provisionedConcurrency, deployments, System::nanoTime, Thread::sleep);
    }

    /** For tests that put the wait for provisioned concurrency on a timeline they control. */
    LambdaVersionAliasCfnProvisioner(LambdaService lambdaService, CfnLambdaFunctions functions,
                                     ProvisionedConcurrencyPool provisionedConcurrency,
                                     LambdaAliasDeployment deployments,
                                     LongSupplier nanoTime, Sleeper sleeper) {
        this(lambdaService, functions, provisionedConcurrency, deployments, nanoTime, sleeper, READINESS_TIMEOUT,
                READINESS_POLL);
    }

    LambdaVersionAliasCfnProvisioner(LambdaService lambdaService, CfnLambdaFunctions functions,
                                     ProvisionedConcurrencyPool provisionedConcurrency,
                                     LambdaAliasDeployment deployments, Duration readyWait, Duration poll) {
        this(lambdaService, functions, provisionedConcurrency, deployments, System::nanoTime, Thread::sleep, readyWait,
                poll);
    }

    private LambdaVersionAliasCfnProvisioner(LambdaService lambdaService, CfnLambdaFunctions functions,
                                            ProvisionedConcurrencyPool provisionedConcurrency,
                                            LambdaAliasDeployment deployments, LongSupplier nanoTime,
                                            Sleeper sleeper, Duration readyWait, Duration poll) {
        this.readyWait = readyWait;
        this.poll = poll;
        this.lambdaService = lambdaService;
        this.functions = functions;
        this.provisionedConcurrency = provisionedConcurrency;
        this.deployments = deployments;
        this.nanoTime = nanoTime;
        this.sleeper = sleeper;
    }

    @FunctionalInterface
    interface Sleeper {
        void sleep(Duration delay) throws InterruptedException;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::Lambda::Version", "AWS::Lambda::Alias");
    }

    /** Publishing gives the version that is there when the function has not changed, so two resources can have it. */
    @Override
    public boolean writesOverExisting(String resourceType) {
        return "AWS::Lambda::Version".equals(resourceType);
    }

    @Override
    public boolean undoTakeover(StackResource resource, String region) {
        JsonNode found = CfnRollback.updateSnapshot(resource, FOUND_ATTR);
        if (found == null) {
            return false;
        }
        giveSettingsBack(found);
        return true;
    }

    @Override
    public String takeoverRecord() {
        return FOUND_ATTR;
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        // The update committed, so what an in-place change snapshotted for a rollback is spent. clearUpdate runs
        // only after a replacement, and a snapshot left here would be put back by the rollback of a later update.
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        resource.getAttributes().remove(LambdaAliasDeployment.DEPLOYMENT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        switch (r.getResourceType()) {
            case "AWS::Lambda::Version" -> provisionVersion(r, props, ctx);
            case "AWS::Lambda::Alias" -> provisionAlias(r, props, ctx);
            default -> throw new IllegalStateException(
                    "LambdaVersionAliasCfnProvisioner cannot handle " + r.getResourceType());
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if ("AWS::Lambda::Version".equals(resourceType)) {
            deleteVersion(physicalId, region);
            return;
        }
        if (!"AWS::Lambda::Alias".equals(resourceType)) {
            return;
        }
        // The physical id is the alias ARN (arn:…:function:<name>:<alias>), so the function name
        // and alias name come back out of it. It is taken apart here, since an alias of up to 128 characters
        // makes it longer than a FunctionName can be.
        String functionArn = AwsArnUtils.isArn(physicalId) ? LambdaArnUtils.unqualifiedArn(physicalId) : physicalId;
        if (Objects.equals(functionArn, physicalId)) {
            LOG.debugv("Not an alias ARN, nothing to delete: {0}", physicalId);
            return;
        }
        try {
            deleteAlias(region, functions.functionOf(physicalId), physicalId.substring(functionArn.length() + 1));
        } catch (AwsException e) {
            if (e.getHttpStatus() != 404 || !"ResourceNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            // Already gone (function deleted first, or a partial rollback) — deleting a stack
            // must stay idempotent.
            LOG.debugv("Alias {0} already absent: {1}", physicalId, e.getMessage());
        }
    }

    private void deleteVersion(String physicalId, String region) {
        LambdaArnUtils.ResolvedFunctionRef ref = LambdaArnUtils.resolveWithRegion(region, physicalId, null);
        String version = ref.qualifier();
        if (version == null || !version.chars().allMatch(value -> value >= '0' && value <= '9')) {
            // Older stacks can carry a generic placeholder. Never turn that into a whole-function delete.
            LOG.debugv("Not a published version ARN, nothing to delete: {0}", physicalId);
            return;
        }
        CfnDeletes.safeDelete("Lambda version", physicalId,
                () -> functions.run("DeleteFunction", region, physicalId, Map.of(),
                        () -> lambdaService.deleteFunction(region, physicalId, version)),
                "ResourceNotFoundException");
    }

    private void provisionVersion(StackResource r, JsonNode props, ProvisionContext ctx) {
        Map<String, String> attributesBefore = new LinkedHashMap<>(r.getAttributes());
        String functionName = ctx.resolveOptional(props, "FunctionName");
        if (functionName == null || functionName.isBlank()) {
            throw new IllegalArgumentException(
                    "AWS::Lambda::Version requires FunctionName (" + r.getLogicalId() + ")");
        }
        String description = ctx.resolveOptional(props, "Description");
        // Both settings are create-only, so they are read and checked before anything is published.
        Integer provisionedCount = provisionedCount(props, ctx);
        RuntimePolicy runtimePolicy = runtimePolicy(props, ctx);
        if (runtimePolicy != null && functions.isAnotherAccounts(functionName)) {
            // PutRuntimeManagementConfig is none of the operations a function's policy can grant another account.
            throw new AwsException("ValidationError",
                    "RuntimePolicy cannot be set on a version of another account's function.", 400);
        }

        // Version resources are immutable in CloudFormation. An update re-invokes provision with
        // the prior physical id, and publishing again would mint a new version and repoint every
        // Ref to it, so the version this resource already published is kept while it still exists
        // and none of its settings changed, all of which are create-only.
        String previous = r.getPhysicalId();
        boolean published = previous != null && existingVersionIsCurrent(ctx.region(), functionName, previous);
        if (published && !settingChanged(props, ctx)) {
            r.getAttributes().put("Version", previous.substring(previous.lastIndexOf(':') + 1));
            r.getAttributes().put("FunctionArn", previous);
            return;
        }

        // CodeSha256 is PublishVersion's precondition: the version is cut only while $LATEST still has that hash.
        String codeSha256 = ctx.resolveOptional(props, "CodeSha256");
        boolean hasSettings = provisionedCount != null || runtimePolicy != null;
        if (hasSettings) {
            // Among the permissions AWS lists for a create, and asked before anything is published.
            publishedVersions(ctx.region(), functionName);
        }
        ctx.requireCreate(r, props);
        if (runtimePolicy != null) {
            functions.requireRuntimeVersion(ctx.region(), functionName, runtimePolicy.runtimeVersionArn());
        }
        LambdaService.PublishedVersion given = functions.call("PublishVersion", ctx.region(), functionName,
                Map.of(), () -> published
                        ? lambdaService.publishChangedVersionOrLast(ctx.region(), functionName, description, codeSha256)
                        : lambdaService.publishVersionOrLast(ctx.region(), functionName, description, codeSha256));
        LambdaFunction version = given.version();
        if (published && !given.created()) {
            throw new AwsException("AlreadyExists", "A version for this Lambda function exists ( "
                    + version.getVersion() + " ). Modify the function to create a new version.", 400);
        }

        // Matches real CloudFormation: Ref returns the qualified ARN, GetAtt Version the version
        // number (what the Alias resource references), GetAtt FunctionArn the qualified ARN.
        r.setPhysicalId(version.getFunctionArn());
        r.getAttributes().put("Version", version.getVersion());
        r.getAttributes().put("FunctionArn", version.getFunctionArn());
        if (given.created()) {
            r.getAttributes().remove(FOUND_ATTR);
        } else {
            markFound(r, version, provisionedCount, runtimePolicy, ctx);
        }
        if (hasSettings) {
            applyVersionSettings(r, version, provisionedCount, runtimePolicy, given.created(), ctx);
        }
        // The version the resource had before goes once the update commits, and is the stack's again when it rolls
        // back.
        ReplacementCleanup.record(r, ctx, attributesBefore,
                ctx.isUpdate() && !ctx.priorPhysicalId().equals(r.getPhysicalId()), given.created());
    }

    /** Whether the update changes what only another version can have. FunctionName can name the same function anew. */
    private static boolean settingChanged(JsonNode props, ProvisionContext ctx) {
        PropertyChanges changes = ctx.changes("AWS::Lambda::Version", props);
        return changes.requiresReplacement() && changes.byName().values().stream()
                .anyMatch(change -> change.createOnly() && change.kind() != PropertyChanges.Kind.UNCHANGED
                        && !"FunctionName".equals(change.name()));
    }

    /** Marks a version that was there before, with its settings as far as the stack is about to change them. */
    private void markFound(StackResource r, LambdaFunction version, Integer provisionedCount,
                           RuntimePolicy runtimePolicy, ProvisionContext ctx) {
        String functionName = functions.functionOf(version.getFunctionArn());
        ObjectNode found = MAPPER.createObjectNode();
        found.put("version", version.getFunctionArn()).put("region", ctx.region()).put("account", ctx.accountId());
        // Marked before its settings are read: a refusal to read them must not have the rollback delete the version.
        r.getAttributes().put(FOUND_ATTR, found.toString());
        if (runtimePolicy != null) {
            LambdaFunction runtime = lambdaService.getRuntimeManagementConfig(ctx.region(), functionName,
                    version.getVersion());
            found.putObject("runtime").put("updateRuntimeOn", runtime.getUpdateRuntimeOn())
                    .put("runtimeVersionArn", runtime.getRuntimeVersionArn());
        }
        if (provisionedCount != null) {
            found.put("provisionedCount", heldConcurrency(ctx.region(), functionName, version.getVersion(),
                    ctx.accountId()).map(ProvisionedConcurrencyPool.Status::requested).orElse(0));
        }
        r.getAttributes().put(FOUND_ATTR, found.toString());
    }

    /**
     * Gives a version the stack did not publish the settings it had before the stack put its own on it. A failure is
     * logged alone: the version stays either way, and a failed rollback would have the stack's delete take it.
     */
    private void giveSettingsBack(JsonNode found) {
        if (!found.hasNonNull("version")) {
            // The mark of an earlier Floci version, which kept no settings.
            return;
        }
        String versionArn = JsonNodes.asText(found.path("version"));
        String region = JsonNodes.asText(found.path("region"));
        String account = JsonNodes.asText(found.path("account"));
        String qualifier = AwsArnUtils.afterLastColon(versionArn);
        try {
            String functionName = functions.functionOf(versionArn);
            JsonNode runtime = found.path("runtime");
            if (runtime.isObject()) {
                lambdaService.putRuntimeManagementConfig(region, functionName, qualifier,
                        CfnRollback.snapshotText(runtime, "updateRuntimeOn"),
                        CfnRollback.snapshotText(runtime, "runtimeVersionArn"));
            }
            if (found.has("provisionedCount")) {
                int count = found.path("provisionedCount").asInt();
                if (count > 0) {
                    putProvisionedConcurrency(region, functionName, qualifier, count, account);
                } else {
                    deleteProvisionedConcurrency(region, functionName, qualifier, account);
                }
            }
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "Could not give version {0} the settings back that it had before", versionArn);
        }
    }

    /**
     * Puts the runtime policy and the provisioned concurrency on the version just published. A failure takes
     * back what this run made, the version itself only when it did not exist before, so a stack that fails to create
     * leaves no allocation behind; a stack that keeps its failed resources keeps them.
     */
    private void applyVersionSettings(StackResource r, LambdaFunction version, Integer provisionedCount,
                                      RuntimePolicy runtimePolicy, boolean publishedHere, ProvisionContext ctx) {
        String functionName = functions.functionOf(version.getFunctionArn());
        String qualifier = version.getVersion();
        try {
            if (runtimePolicy != null) {
                lambdaService.putRuntimeManagementConfig(ctx.region(), functionName, qualifier,
                        runtimePolicy.updateRuntimeOn(), runtimePolicy.runtimeVersionArn());
            }
            if (provisionedCount != null) {
                ProvisionedConcurrencyPool.Status status = putProvisionedConcurrency(
                        ctx.region(), functionName, qualifier, provisionedCount, ctx.accountId());
                awaitProvisionedConcurrency("version", functionName, qualifier, provisionedCount, status,
                        ctx.region(), ctx.accountId());
            }
        } catch (RuntimeException failure) {
            if (publishedHere && !ctx.retainFailedResources()) {
                deletePublishedVersion(r, version, failure, ctx);
            } else if (!publishedHere && ctx.isUpdate() && !ctx.retainFailedResources()) {
                // The rollback of a create gives them back itself.
                giveSettingsBack(CfnRollback.updateSnapshot(r, FOUND_ATTR));
            }
            throw failure;
        }
    }

    private void deletePublishedVersion(StackResource r, LambdaFunction version, RuntimeException cause,
                                        ProvisionContext ctx) {
        String versionArn = version.getFunctionArn();
        if (functions.isAnotherAccounts(versionArn)) {
            if (!ctx.isUpdate()) {
                // Left to the stack's rollback, which says so when that function's policy does not allow it.
                r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
                return;
            }
            try {
                functions.run("DeleteFunction", ctx.region(), versionArn, Map.of(),
                        () -> lambdaService.deleteFunction(ctx.region(), versionArn, version.getVersion()));
            } catch (RuntimeException refused) {
                // The owner can allow it only now that there is a version, so the next cleanup asks again.
                ReplacementCleanup.recordOrphan(r, versionArn, r.getResourceType(), ctx.region());
                CfnRollback.reportLeftover(ctx, versionArn, refused);
                cause.addSuppressed(refused);
            }
            return;
        }
        CfnRollback.removeCreated(r, ctx, versionArn, cause, () -> {
            provisionedConcurrency.delete(ctx.region(), version.getFunctionName(), version.getVersion(),
                    ctx.accountId());
            lambdaService.deleteFunction(ctx.region(), version.getFunctionName(), version.getVersion());
        });
    }

    private Set<String> publishedVersions(String region, String functionName) {
        Set<String> versions = new HashSet<>();
        for (LambdaFunction published : functions.call("ListVersionsByFunction", region, functionName, Map.of(),
                () -> lambdaService.listVersionsByFunction(region, functionName))) {
            versions.add(published.getVersion());
        }
        return versions;
    }

    /** The {@code RuntimePolicy} of a version, checked as PutRuntimeManagementConfig checks it. */
    private RuntimePolicy runtimePolicy(JsonNode props, ProvisionContext ctx) {
        JsonNode raw = props.get("RuntimePolicy");
        if (raw == null || raw.isNull()) {
            return null;
        }
        JsonNode policy = ctx.engine().resolveNodeOmittingNoValue(raw);
        if (policy == null || policy.isNull() || policy.isMissingNode()) {
            return null;
        }
        if (!policy.isObject()) {
            throw new AwsException("ValidationError", "RuntimePolicy must be an object.", 400);
        }
        RuntimePolicy parsed = new RuntimePolicy(ctx.resolveOptional(policy, "UpdateRuntimeOn"),
                ctx.resolveOptional(policy, "RuntimeVersionArn"));
        LambdaService.validateRuntimeManagementConfig(parsed.updateRuntimeOn(), parsed.runtimeVersionArn());
        return parsed;
    }

    private record RuntimePolicy(String updateRuntimeOn, String runtimeVersionArn) { }

    /** True when {@code physicalId} names a still-published version of the function in the template. */
    private boolean existingVersionIsCurrent(String region, String functionName, String physicalId) {
        int sep = physicalId.lastIndexOf(':');
        if (sep <= 0) {
            return false;
        }
        String version = physicalId.substring(sep + 1);
        String baseArn = physicalId.substring(0, sep);
        if (functions.isAnotherAccounts(functionName)) {
            // A refusal to list fails the update: read as "not published" it would publish another version.
            return functions.areTheSame(baseArn, functionName)
                    && publishedVersions(region, functionName).contains(version);
        }
        try {
            LambdaFunction fn = lambdaService.getFunction(region, functionName);
            if (!baseArn.equals(fn.getFunctionArn().replace(":$LATEST", ""))) {
                return false; // the FunctionName property now points at a different function
            }
            return lambdaService.listVersionsByFunction(region, functionName).stream()
                    .anyMatch(v -> version.equals(v.getVersion()));
        } catch (AwsException e) {
            return false;
        }
    }

    private void provisionAlias(StackResource r, JsonNode props, ProvisionContext ctx) {
        // What ReplacementCleanup puts back when a replacement this update made is rolled back.
        Map<String, String> attributesBefore = new LinkedHashMap<>(r.getAttributes());
        String functionName = ctx.resolveOptional(props, "FunctionName");
        String aliasName = ctx.resolveOptional(props, "Name");
        if (functionName == null || functionName.isBlank() || aliasName == null || aliasName.isBlank()) {
            throw new IllegalArgumentException(
                    "AWS::Lambda::Alias requires FunctionName and Name (" + r.getLogicalId() + ")");
        }
        String functionVersion = ctx.resolveOptional(props, "FunctionVersion");
        String description = ctx.resolveOptional(props, "Description");

        Map<String, Double> routingConfig = parseRoutingConfig(props, ctx);
        Integer provisionedCount = provisionedCount(props, ctx);
        JsonNode policy = LambdaAliasDeployment.policy(ctx);
        if (policy != null && functions.isAnotherAccounts(functionName)) {
            // CodeDeploy would shift the alias of that name on this account's function.
            throw new AwsException("ValidationError",
                    "CodeDeployLambdaAliasUpdate cannot shift an alias of another account's function.", 400);
        }
        LambdaAlias current = currentAlias(ctx, functionName, aliasName);
        if (current != null) {
            ObjectNode deployment = LambdaAliasDeployment.request(r, current, functionVersion, policy);
            if (deployment != null) {
                LambdaAliasDeployment.NEEDED.forEach(action ->
                        ctx.requireUpdateAction(action, LambdaAliasDeployment.CREATE_DEPLOYMENT, deployment));
            }
            snapshotAlias(r, current, ctx);
            String formerVersion = current.getFunctionVersion();
            CfnRollback.guarded(r, ctx, false, () -> {}, () -> restoreAlias(r, ctx.progress()), () -> {
                dropProvisionedBeforeMove(functionName, aliasName, provisionedCount, ctx);
                LambdaAlias updated;
                try {
                    deployments.shift(r, ctx.region(), current, functionVersion, policy, ctx.progress());
                    updated = updateAlias(ctx.region(), functionName, aliasName,
                            functionVersion, description,
                            routingConfig != null ? routingConfig : Map.of());
                } finally {
                    undoneByDeployment(r, functionName, aliasName, formerVersion, ctx);
                }
                if (description == null && ctx.droppedProperties(props).contains("Description")) {
                    updated = clearDescription(ctx.region(), functionName, aliasName);
                }
                r.setPhysicalId(updated.getAliasArn());
                r.getAttributes().put("AliasArn", updated.getAliasArn());
                reconcileProvisionedConcurrency(functionName, aliasName, provisionedCount, ctx, false, props);
            });
            return;
        }

        ctx.requireCreate(r, props);
        // An alias that has the name and is not this resource's stays as it is: Lambda refuses the create.
        LambdaAlias alias = functions.call("CreateAlias", ctx.region(), functionName, Map.of("Name", aliasName),
                () -> lambdaService.createAlias(ctx.region(), functionName, aliasName,
                        functionVersion, description, routingConfig));
        r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        r.setPhysicalId(alias.getAliasArn());
        r.getAttributes().put("AliasArn", alias.getAliasArn());
        Runnable reconcileCapacity = () -> reconcileProvisionedConcurrency(functionName, aliasName, provisionedCount,
                ctx, true, props);
        if (!ctx.isUpdate() && ctx.retainFailedResources()) {
            reconcileCapacity.run();
        } else {
            CfnRollback.guarded(r, ctx, true,
                    () -> delete("AWS::Lambda::Alias", r.getPhysicalId(), ctx.region()),
                    () -> { }, reconcileCapacity);
        }
        if (ctx.isUpdate()) {
            // Name and FunctionName are replacement properties: the new alias exists and is ready, so
            // the displaced one is deleted once the stack update commits and put back if it rolls back.
            ReplacementCleanup.record(r, ctx, attributesBefore);
        }
        r.getAttributes().remove(CfnRollback.ROLLBACK_OWNED_ATTR);
    }

    /**
     * Has the rollback ask for the deployment that {@link #restoreAlias} makes by the previous template's policy, where
     * the alias is on another version than {@code formerVersion} by now. A deployment that failed may have moved it
     * too.
     */
    private void undoneByDeployment(StackResource r, String functionName, String aliasName, String formerVersion,
                                    ProvisionContext ctx) {
        JsonNode policy = LambdaAliasDeployment.resolvedPolicy(ctx.priorUpdatePolicy());
        LambdaAlias moved = policy == null ? null : currentAlias(ctx, functionName, aliasName);
        ObjectNode deployment = moved == null ? null
                : LambdaAliasDeployment.request(r, moved, formerVersion, policy);
        if (deployment != null) {
            LambdaAliasDeployment.NEEDED.forEach(action ->
                    ctx.undoneByAction(r, action, LambdaAliasDeployment.CREATE_DEPLOYMENT, deployment));
        }
    }

    private LambdaAlias currentAlias(ProvisionContext ctx, String functionName, String aliasName) {
        if (!ctx.isUpdate()) {
            return null;
        }
        try {
            LambdaAlias alias = getAlias(ctx.region(), functionName, aliasName);
            return ctx.priorPhysicalId().equals(alias.getAliasArn()) ? alias : null;
        } catch (AwsException failure) {
            if (!"ResourceNotFoundException".equals(failure.getErrorCode())) {
                throw failure;
            }
            LOG.debugv("Alias {0} is absent on {1}; creating it", aliasName, functionName);
            return null;
        }
    }

    private void dropProvisionedBeforeMove(String functionName, String aliasName, Integer count,
                                            ProvisionContext ctx) {
        if (count == null && ctx.previouslyDeclared("ProvisionedConcurrencyConfig")) {
            CfnDeletes.safeDelete("Lambda alias provisioned concurrency", aliasName,
                    () -> deleteProvisionedConcurrency(ctx.region(), functionName, aliasName, ctx.accountId()),
                    "ResourceNotFoundException");
        }
    }

    private void reconcileProvisionedConcurrency(String functionName, String aliasName, Integer count,
                                                  ProvisionContext ctx, boolean created, JsonNode props) {
        if (count == null) {
            return;
        }
        ProvisionedConcurrencyPool.Status status;
        if (created || !ctx.isUpdate()
                || ctx.changes("AWS::Lambda::Alias", props).kindOf("ProvisionedConcurrencyConfig")
                        != PropertyChanges.Kind.UNCHANGED) {
            status = putProvisionedConcurrency(ctx.region(), functionName, aliasName, count, ctx.accountId());
        } else {
            status = getProvisionedConcurrency(ctx.region(), functionName, aliasName, ctx.accountId());
        }
        awaitProvisionedConcurrency("alias", functionName, aliasName, count, status, ctx.region(), ctx.accountId());
    }

    private void snapshotAlias(StackResource resource, LambdaAlias alias, ProvisionContext ctx) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("region", ctx.region()).put("account", ctx.accountId());
        snapshot.set("alias", MAPPER.valueToTree(alias));
        snapshot.set("policy", LambdaAliasDeployment.resolvedPolicy(ctx.priorUpdatePolicy()));
        heldConcurrency(ctx.region(), functions.functionOf(alias.getAliasArn()), alias.getName(), ctx.accountId())
                .ifPresentOrElse(held -> snapshot.put("provisionedCount", held.requested()),
                        () -> LOG.debugv("Alias {0} has no prior provisioned concurrency", alias.getAliasArn()));
        resource.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        resource.getAttributes().remove(LambdaAliasDeployment.DEPLOYMENT_ATTR);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource, Consumer<StackEvent> progress) {
        if (!"AWS::Lambda::Alias".equals(resource.getResourceType())) {
            // A version is replaced or kept as it was published, never changed.
            if (!ReplacementCleanup.hasRollbackState(resource)) {
                return true;
            }
            String replacement = resource.getPhysicalId();
            JsonNode found = CfnRollback.updateSnapshot(resource, FOUND_ATTR);
            boolean restored = ReplacementCleanup.rollback(resource, this::delete);
            // A retry of the replacement's delete starts from the former version, which keeps its settings.
            if (found != null && !Objects.equals(replacement, resource.getPhysicalId())) {
                giveSettingsBack(found);
            }
            return restored;
        }
        // A replacement (new Name or FunctionName) points back at the displaced alias and deletes the
        // one this update created; an in-place update restores the snapshotted configuration.
        if (ReplacementCleanup.hasRollbackState(resource)) {
            return ReplacementCleanup.rollback(resource, this::delete);
        }
        restoreAlias(resource, progress);
        return true;
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        resource.getAttributes().remove(LambdaAliasDeployment.DEPLOYMENT_ATTR);
        ReplacementCleanup.retainExhaustedOrphansForRetry(resource, resource.getResourceType());
        ReplacementCleanup.clear(resource);
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        if (attempted.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR)) {
            for (String key : Set.of(SNAPSHOT_ATTR, LambdaAliasDeployment.DEPLOYMENT_ATTR)) {
                if (attempted.getAttributes().containsKey(key)) {
                    previous.getAttributes().put(key, attempted.getAttributes().get(key));
                }
            }
        }
    }

    private void restoreAlias(StackResource resource, Consumer<StackEvent> progress) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return;
        }
        String region = JsonNodes.asText(snapshot.path("region"));
        String account = JsonNodes.asText(snapshot.path("account"));
        LambdaAlias prior = MAPPER.convertValue(snapshot.get("alias"), LambdaAlias.class);
        String functionName = functions.functionOf(prior.getAliasArn());
        Consumer<StackEvent> rollbackProgress = event -> {
            event.setResourceStatus("UPDATE_ROLLBACK_IN_PROGRESS");
            progress.accept(event);
        };
        deployments.stopBeforeRestore(resource, region, rollbackProgress);
        LambdaAlias current = getAlias(region, functionName, prior.getName());
        JsonNode policy = snapshot.get("policy");
        if (policy != null && policy.isNull()) {
            policy = null;
        }
        deployments.shift(resource, region, current, prior.getFunctionVersion(), policy, rollbackProgress);
        // On another account's function only what differs is asked for: the update may have been refused that right.
        boolean asked = functions.isAnotherAccounts(functionName);
        boolean restored = !asked || !hasSettingsOf(prior, current);
        if (restored) {
            boolean clears = prior.getDescription() == null && current.getDescription() != null;
            updateAlias(region, functionName, prior.getName(), prior.getFunctionVersion(), prior.getDescription(),
                    prior.getRoutingConfig() != null ? prior.getRoutingConfig() : Map.of());
            if (clears) {
                clearDescription(region, functionName, prior.getName());
            }
        }
        Optional<ProvisionedConcurrencyPool.Status> held = asked
                ? heldConcurrency(region, functionName, prior.getName(), account) : Optional.empty();
        if (snapshot.has("provisionedCount")) {
            int count = snapshot.path("provisionedCount").asInt();
            boolean kept = held.isPresent() && held.get().requested() == count;
            // An alias that went back to its version has its environments started there anew.
            if (restored || !kept) {
                ProvisionedConcurrencyPool.Status status = kept ? held.get()
                        : putProvisionedConcurrency(region, functionName, prior.getName(), count, account);
                awaitProvisionedConcurrency("alias", functionName, prior.getName(), count, status, region, account);
            }
        } else if (!asked || held.isPresent()) {
            deleteProvisionedConcurrency(region, functionName, prior.getName(), account);
        }
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        resource.getAttributes().remove(LambdaAliasDeployment.DEPLOYMENT_ATTR);
    }

    private Integer provisionedCount(JsonNode props, ProvisionContext ctx) {
        JsonNode raw = props.get("ProvisionedConcurrencyConfig");
        if (raw == null || raw.isNull()) {
            return null;
        }
        JsonNode config = ctx.engine().resolveNodeOmittingNoValue(raw);
        if (config == null || config.isNull() || config.isMissingNode()) {
            return null;
        }
        if (!config.isObject()) {
            throw new AwsException("ValidationError", "ProvisionedConcurrencyConfig must be an object.", 400);
        }
        Integer count = ctx.resolveOptionalInt(config, "ProvisionedConcurrentExecutions");
        if (count == null || count < 1) {
            throw new AwsException("ValidationError",
                    "ProvisionedConcurrencyConfig requires a positive ProvisionedConcurrentExecutions.", 400);
        }
        return count;
    }

    /** Waits for the allocation on {@code qualifier}, an alias or a version as {@code kind} says. */
    private void awaitProvisionedConcurrency(String kind, String functionName, String qualifier, int requested,
                                            ProvisionedConcurrencyPool.Status first, String region, String account) {
        // The environments start by themselves, those of the stack's other aliases and versions beside them, as on AWS.
        ResourceCreation.whileOnlyWaiting(() ->
                awaitReady(kind, functionName, qualifier, requested, first, region, account));
    }

    private void awaitReady(String kind, String functionName, String qualifier, int requested,
                            ProvisionedConcurrencyPool.Status first, String region, String account) {
        ProvisionedConcurrencyPool.Status status = first;
        long started = nanoTime.getAsLong();
        while (true) {
            if ("READY".equals(status.status()) && status.requested() == requested
                    && status.allocated() == requested) {
                return;
            }
            if ("FAILED".equals(status.status()) || nanoTime.getAsLong() - started >= readyWait.toNanos()) {
                throw new AwsException("InternalFailure", "Provisioned concurrency for " + kind + " " + qualifier
                        + " did not become READY (status " + status.status() + "): "
                        + (status.reason() == null ? "initialization deadline exceeded" : status.reason()), 500);
            }
            try {
                sleeper.sleep(poll);
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new AwsException("InternalFailure",
                        "Interrupted while initializing provisioned concurrency for " + kind + " " + qualifier, 500);
            }
            status = getProvisionedConcurrency(region, functionName, qualifier, account);
        }
    }

    /**
     * Retries while the pool is still stopping the environments of the version the alias left, which
     * it refuses with {@link ProvisionedAllocationRetiringException} until they are gone.
     */
    private ProvisionedConcurrencyPool.Status putProvisionedConcurrency(String region, String functionName,
                                                                         String aliasName, int count, String account) {
        long deadline = nanoTime.getAsLong() + PROVISIONED_RETIREMENT_WAIT.toNanos();
        while (true) {
            try {
                return functions.call("PutProvisionedConcurrencyConfig", region, functionName,
                        Map.of("Qualifier", aliasName, "ProvisionedConcurrentExecutions", count),
                        () -> provisionedConcurrency.put(region, functionName, aliasName, count, account));
            } catch (ProvisionedAllocationRetiringException retiring) {
                if (nanoTime.getAsLong() >= deadline) {
                    throw retiring;
                }
                try {
                    sleeper.sleep(poll);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AwsException("InternalFailure",
                            "Interrupted while waiting for the provisioned concurrency of "
                                    + functionName + ":" + aliasName, 500);
                }
            }
        }
    }

    private ProvisionedConcurrencyPool.Status getProvisionedConcurrency(String region, String functionName,
                                                                         String qualifier, String account) {
        return functions.call("GetProvisionedConcurrencyConfig", region, functionName, Map.of("Qualifier", qualifier),
                () -> provisionedConcurrency.get(region, functionName, qualifier, account));
    }

    private static boolean hasSettingsOf(LambdaAlias prior, LambdaAlias current) {
        return Objects.equals(prior.getFunctionVersion(), current.getFunctionVersion())
                && Objects.equals(prior.getDescription(), current.getDescription())
                && Objects.equals(Objects.requireNonNullElse(prior.getRoutingConfig(), Map.of()),
                        Objects.requireNonNullElse(current.getRoutingConfig(), Map.of()));
    }

    /** The provisioned concurrency of {@code qualifier}, when it has any. */
    private Optional<ProvisionedConcurrencyPool.Status> heldConcurrency(String region, String functionName,
                                                                         String qualifier, String account) {
        try {
            return Optional.of(getProvisionedConcurrency(region, functionName, qualifier, account));
        } catch (AwsException failure) {
            if (!"ProvisionedConcurrencyConfigNotFoundException".equals(failure.getErrorCode())) {
                throw failure;
            }
            return Optional.empty();
        }
    }

    private void deleteProvisionedConcurrency(String region, String functionName, String aliasName, String account) {
        functions.run("DeleteProvisionedConcurrencyConfig", region, functionName, Map.of("Qualifier", aliasName),
                () -> provisionedConcurrency.delete(region, functionName, aliasName, account));
    }

    private LambdaAlias getAlias(String region, String functionName, String aliasName) {
        return functions.call("GetAlias", region, functionName, Map.of("Name", aliasName),
                () -> lambdaService.getAlias(region, functionName, aliasName));
    }

    private LambdaAlias updateAlias(String region, String functionName, String aliasName, String functionVersion,
                                    String description, Map<String, Double> routingConfig) {
        return functions.call("UpdateAlias", region, functionName, Map.of("Name", aliasName),
                () -> lambdaService.updateAlias(region, functionName, aliasName, functionVersion, description,
                        routingConfig));
    }

    private LambdaAlias clearDescription(String region, String functionName, String aliasName) {
        return functions.call("UpdateAlias", region, functionName, Map.of("Name", aliasName),
                () -> lambdaService.replaceAliasDescription(region, functionName, aliasName, null));
    }

    private void deleteAlias(String region, String functionName, String aliasName) {
        functions.run("DeleteAlias", region, functionName, Map.of("Name", aliasName),
                () -> lambdaService.deleteAlias(region, functionName, aliasName));
    }

    /**
     * Parses the CloudFormation {@code RoutingConfig.AdditionalVersionWeights} list
     * ({@code [{FunctionVersion, FunctionWeight}]}) into the service's version-to-weight map.
     */
    private Map<String, Double> parseRoutingConfig(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.has("RoutingConfig") || props.get("RoutingConfig").isNull()) {
            return null;
        }
        Map<String, Double> routing = new LinkedHashMap<>();
        JsonNode weights = props.get("RoutingConfig").path("AdditionalVersionWeights");
        if (weights.isArray()) {
            for (JsonNode weight : weights) {
                String version = ctx.engine().resolve(weight.get("FunctionVersion"));
                routing.put(version, Double.parseDouble(ctx.engine().resolve(weight.get("FunctionWeight"))));
            }
        }
        return routing;
    }
}
