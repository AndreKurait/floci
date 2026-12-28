package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.FunctionEventInvokeConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::Lambda::EventInvokeConfig}, the asynchronous invocation settings of one
 * function version or alias.
 *
 * <p>The physical id is the registry schema's composite primary identifier, {@code FunctionName}
 * and {@code Qualifier} joined by a pipe, which is what a real stack shows and all that
 * {@link #delete(String, String, String)} receives. Neither part can contain a pipe.
 *
 * <p>Both identifier parts are create-only. An update that still names the same function version
 * or alias, whether by the same text or by another form of the function name (a short name and
 * the function's ARN address one configuration), applies the template's settings through the
 * merge-style update call, as the AWS handler does, so a setting the template drops keeps its
 * stored value. The settings the configuration had are kept on the resource so a failed stack
 * update can put them back. An update that names another function or qualifier creates the
 * configuration for the new target and leaves the displaced one to the {@link ReplacementCleanup}
 * record, which deletes it once the stack update commits or puts it back on rollback.
 *
 * <p>A {@code FunctionName} that is the ARN of another account's function gives that function's configuration, which
 * its policy decides on ({@link CfnLambdaFunctions}).
 *
 * <p>The schema declares no read-only properties, so there is nothing for {@code Fn::GetAtt}.
 */
@ApplicationScoped
public class LambdaEventInvokeConfigCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(LambdaEventInvokeConfigCfnProvisioner.class);
    private static final String TYPE = "AWS::Lambda::EventInvokeConfig";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final int MIN_RETRY_ATTEMPTS = 0;
    private static final int MAX_RETRY_ATTEMPTS = 2;
    private static final int MIN_EVENT_AGE_SECONDS = 60;
    private static final int MAX_EVENT_AGE_SECONDS = 21600;

    private final LambdaService lambdaService;
    private final CfnLambdaFunctions functions;

    @Inject
    public LambdaEventInvokeConfigCfnProvisioner(LambdaService lambdaService, CfnLambdaFunctions functions) {
        this.lambdaService = lambdaService;
        this.functions = functions;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(CfnRollback.EVENT_INVOKE_CONFIG_SNAPSHOT_ATTR);
        String functionName = required(ctx.resolveOptional(props, "FunctionName"), "FunctionName");
        String qualifier = required(ctx.resolveOptional(props, "Qualifier"), "Qualifier");
        Map<String, Object> settings = settings(props, ctx);

        if (ctx.isUpdate() && namesTheSameTarget(ctx.priorPhysicalId(), functionName, qualifier)) {
            snapshotBeforeUpdate(r, functionName, qualifier, ctx.region());
            functions.call("UpdateFunctionEventInvokeConfig", ctx.region(), functionName,
                    Map.of("Qualifier", qualifier),
                    () -> lambdaService.updateEventInvokeConfig(ctx.region(), functionName, qualifier, settings));
            // The prior id stays, so a function renamed to another form of the same name is not
            // recorded as a replacement whose cleanup would delete the one configuration.
            r.setPhysicalId(ctx.priorPhysicalId());
        } else {
            ctx.requireCreate(r, props);
            // The put replaces the configuration the version or alias has, so a create, or a move onto another
            // one, refuses one the stack did not make. Another account's function is asked for the put's right
            // first, so a caller its policy does not let in is told so rather than whether it is configured.
            functions.require("PutFunctionEventInvokeConfig", ctx.region(), functionName,
                    Map.of("Qualifier", qualifier));
            if (configured(ctx.region(), functionName, qualifier)) {
                throw CfnExceptions.alreadyExists(TYPE, functionName + "|" + qualifier);
            }
            put(ctx.region(), functionName, qualifier, settings);
            r.setPhysicalId(functionName + "|" + qualifier);
        }
    }

    /**
     * Whether the prior physical id addresses the configuration the template now names. The
     * service keys a configuration by the function's ARN and the qualifier, so a short name and the
     * ARN of that function in the stack's account are the same target, and treating them as a
     * replacement would delete that one configuration through the old name once the update committed.
     */
    private boolean namesTheSameTarget(String priorPhysicalId, String functionName, String qualifier) {
        int separator = priorPhysicalId.lastIndexOf('|');
        if (separator <= 0 || !qualifier.equals(priorPhysicalId.substring(separator + 1))) {
            return false;
        }
        String priorFunction = priorPhysicalId.substring(0, separator);
        if (priorFunction.equals(functionName)) {
            return true;
        }
        try {
            return functions.areTheSame(priorFunction, functionName);
        } catch (AwsException malformed) {
            return false;
        }
    }

    /**
     * The settings the template names, in the request shape the Lambda service reads. Only named
     * settings are sent: on a create the service stores nothing for the rest, and on an in-place
     * update the merge-style call leaves them as they are. {@code DestinationConfig} is resolved
     * before it is looked at, so a conditional value that resolves to {@code AWS::NoValue} is
     * omitted rather than sent as an empty destination set that would clear the stored ones.
     */
    private Map<String, Object> settings(JsonNode props, ProvisionContext ctx) {
        Map<String, Object> settings = new LinkedHashMap<>();
        Integer retryAttempts = integerInRange(ctx.resolveOptional(props, "MaximumRetryAttempts"),
                "MaximumRetryAttempts", MIN_RETRY_ATTEMPTS, MAX_RETRY_ATTEMPTS);
        if (retryAttempts != null) {
            settings.put("MaximumRetryAttempts", retryAttempts);
        }
        Integer eventAge = integerInRange(ctx.resolveOptional(props, "MaximumEventAgeInSeconds"),
                "MaximumEventAgeInSeconds", MIN_EVENT_AGE_SECONDS, MAX_EVENT_AGE_SECONDS);
        if (eventAge != null) {
            settings.put("MaximumEventAgeInSeconds", eventAge);
        }
        // AWS::NoValue drops a Destination rather than resolving to an empty one, so a destination
        // left without one fails below as the registry schema requires.
        JsonNode destinations = props == null || !props.hasNonNull("DestinationConfig")
                ? null
                : ctx.engine().resolveNodeOmittingNoValue(props.get("DestinationConfig"));
        if (destinations != null && destinations.isObject()) {
            settings.put("DestinationConfig", destinationConfig(destinations));
        }
        return settings;
    }

    private Map<String, Object> destinationConfig(JsonNode resolved) {
        Map<String, Object> config = new LinkedHashMap<>();
        for (String side : new String[] {"OnSuccess", "OnFailure"}) {
            JsonNode destination = resolved.get(side);
            if (destination == null || !destination.isObject()) {
                continue;
            }
            JsonNode arn = destination.get("Destination");
            if (arn == null || arn.isNull() || !arn.isValueNode()) {
                throw new AwsException("ValidationError",
                        TYPE + " DestinationConfig." + side + " requires Destination", 400);
            }
            config.put(side, Map.of("Destination", JsonNodes.asText(arn)));
        }
        return config;
    }

    /**
     * Checks a numeric property against the bounds the registry schema declares. Real
     * CloudFormation validates the template against the schema before the handler runs, so an
     * out-of-range value fails the resource here rather than being stored.
     */
    private static Integer integerInRange(String value, String property, int min, int max) {
        if (value == null || value.isBlank()) {
            return null;
        }
        int parsed;
        try {
            parsed = Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError",
                    TYPE + " " + property + " must be an integer, got '" + value + "'", 400);
        }
        if (parsed < min || parsed > max) {
            throw new AwsException("ValidationError",
                    TYPE + " " + property + " must be between " + min + " and " + max + ", got " + parsed, 400);
        }
        return parsed;
    }

    private static String required(String value, String property) {
        if (value == null || value.isBlank()) {
            throw new AwsException("ValidationError", TYPE + " requires " + property, 400);
        }
        return value;
    }

    /**
     * Keeps the settings the configuration has before an in-place update changes them, in the
     * request shape a put takes, so {@link #rollbackUpdate} can put every one of them back. A
     * configuration that is already gone leaves no snapshot; the update that follows fails on the
     * same absence and changes nothing.
     */
    private void snapshotBeforeUpdate(StackResource r, String functionName, String qualifier, String region) {
        ObjectNode settings = storedSettings(functionName, qualifier, region);
        if (settings == null) {
            return;
        }
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("region", region);
        snapshot.put("functionName", functionName);
        snapshot.put("qualifier", qualifier);
        snapshot.set("settings", settings);
        r.getAttributes().put(CfnRollback.EVENT_INVOKE_CONFIG_SNAPSHOT_ATTR, snapshot.toString());
    }

    private void put(String region, String functionName, String qualifier, Map<String, Object> settings) {
        functions.call("PutFunctionEventInvokeConfig", region, functionName, Map.of("Qualifier", qualifier),
                () -> lambdaService.putEventInvokeConfig(region, functionName, qualifier, settings));
    }

    /**
     * Whether the function version or alias already has a configuration. It decides whether the put that follows
     * may go ahead, so it asks for no more than that put does, in the account the function names.
     */
    private boolean configured(String region, String functionName, String qualifier) {
        try {
            functions.actingIn(region, functionName,
                    () -> lambdaService.getEventInvokeConfig(region, functionName, qualifier));
            return true;
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                return false;
            }
            throw e;
        }
    }

    /** The settings the configuration has, in the request shape a put takes; null when there is none. */
    private ObjectNode storedSettings(String functionName, String qualifier, String region) {
        FunctionEventInvokeConfig current;
        try {
            current = functions.call("GetFunctionEventInvokeConfig", region, functionName,
                    Map.of("Qualifier", qualifier),
                    () -> lambdaService.getEventInvokeConfig(region, functionName, qualifier));
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                return null;
            }
            throw e;
        }
        ObjectNode settings = MAPPER.createObjectNode();
        if (current.getMaximumRetryAttempts() != null) {
            settings.put("MaximumRetryAttempts", current.getMaximumRetryAttempts());
        }
        if (current.getMaximumEventAgeInSeconds() != null) {
            settings.put("MaximumEventAgeInSeconds", current.getMaximumEventAgeInSeconds());
        }
        FunctionEventInvokeConfig.DestinationConfig destinations = current.getDestinationConfig();
        if (destinations != null) {
            ObjectNode config = settings.putObject("DestinationConfig");
            if (destinations.getOnSuccess() != null && destinations.getOnSuccess().getDestination() != null) {
                config.putObject("OnSuccess").put("Destination", destinations.getOnSuccess().getDestination());
            }
            if (destinations.getOnFailure() != null && destinations.getOnFailure().getDestination() != null) {
                config.putObject("OnFailure").put("Destination", destinations.getOnFailure().getDestination());
            }
        }
        return settings;
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null) {
            return;
        }
        int separator = physicalId.lastIndexOf('|');
        if (separator <= 0) {
            return;
        }
        String functionName = physicalId.substring(0, separator);
        String qualifier = physicalId.substring(separator + 1);
        // The service answers ResourceNotFoundException both for a missing configuration and
        // for a function that is already gone; either way there is nothing left to delete.
        CfnDeletes.safeDelete("Lambda event invoke config", physicalId,
                () -> functions.run("DeleteFunctionEventInvokeConfig", region, functionName,
                        Map.of("Qualifier", qualifier),
                        () -> lambdaService.deleteEventInvokeConfig(region, functionName, qualifier)),
                "ResourceNotFoundException");
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.EVENT_INVOKE_CONFIG_SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /**
     * A replacement is undone through the cleanup record and an in-place update from the snapshot
     * taken before it, put back in full so a setting the update changed or cleared is as it was.
     * With neither on the resource the provision failed before it changed anything, since every
     * mutation is preceded by the snapshot or followed by the record, so there is nothing to undo.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        // The snapshot is spent only once the restore succeeded: a restore that throws leaves it in
        // place for the next attempt instead of reporting a rollback that never happened.
        String raw = resource.getAttributes().get(CfnRollback.EVENT_INVOKE_CONFIG_SNAPSHOT_ATTR);
        if (raw == null) {
            return true;
        }
        JsonNode snapshot;
        try {
            snapshot = MAPPER.readTree(raw);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the event invoke config snapshot for "
                    + resource.getLogicalId(), e);
        }
        String region = JsonNodes.asText(snapshot.path("region"));
        String functionName = JsonNodes.asText(snapshot.path("functionName"));
        String qualifier = JsonNodes.asText(snapshot.path("qualifier"));
        JsonNode settings = snapshot.path("settings");
        // A refused update of another account's configuration changed nothing, so its undo asks for no right to put.
        if (!functions.isAnotherAccounts(functionName)
                || !settings.equals(storedSettings(functionName, qualifier, region))) {
            restore(region, functionName, qualifier, settingsFrom(settings));
        }
        resource.getAttributes().remove(CfnRollback.EVENT_INVOKE_CONFIG_SNAPSHOT_ATTR);
        return true;
    }

    /**
     * Puts the settings back. A put names a version or alias that exists, so one the stack has removed since
     * the snapshot (its settings went with it) is not made again to hold them. Settings that alone were deleted since
     * are not made again either, and fail the rollback: who may only update them was not asked for more.
     */
    private void restore(String region, String functionName, String qualifier, Map<String, Object> settings) {
        try {
            functions.actingIn(region, functionName,
                    () -> lambdaService.getFunction(region, functionName, qualifier));
        } catch (AwsException e) {
            if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("Event invoke config of {0}:{1} not restored: {2}", functionName, qualifier, e.getMessage());
            return;
        }
        functions.call("PutFunctionEventInvokeConfig", region, functionName, Map.of("Qualifier", qualifier),
                () -> lambdaService.restoreEventInvokeConfig(region, functionName, qualifier, settings));
    }

    private static Map<String, Object> settingsFrom(JsonNode settings) {
        Map<String, Object> request = new LinkedHashMap<>();
        if (settings.hasNonNull("MaximumRetryAttempts")) {
            request.put("MaximumRetryAttempts", JsonNodes.asInt(settings.get("MaximumRetryAttempts"), 0));
        }
        if (settings.hasNonNull("MaximumEventAgeInSeconds")) {
            request.put("MaximumEventAgeInSeconds", JsonNodes.asInt(settings.get("MaximumEventAgeInSeconds"), 0));
        }
        JsonNode destinations = settings.get("DestinationConfig");
        if (destinations != null && destinations.isObject()) {
            Map<String, Object> config = new LinkedHashMap<>();
            for (String side : new String[] {"OnSuccess", "OnFailure"}) {
                String destination = JsonNodes.asText(destinations.path(side).path("Destination"), null);
                if (destination != null) {
                    config.put(side, Map.of("Destination", destination));
                }
            }
            request.put("DestinationConfig", config);
        }
        return request;
    }
}
