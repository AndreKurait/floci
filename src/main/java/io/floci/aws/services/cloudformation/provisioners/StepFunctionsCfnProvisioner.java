package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnS3Documents;
import io.floci.aws.services.cloudformation.CfnS3Documents.Location;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.CloudFormationYamlParser;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.stepfunctions.StepFunctionsResourceType;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Provisions {@code AWS::StepFunctions::StateMachine}.
 *
 * <p>Extracted from the former CloudFormation monolith. This type carried the last
 * fall-through arm in that class's five update-cleanup hooks, so moving it here reduces every
 * one of them to plain registry delegation: a replacement's bookkeeping, its retry budget and
 * its rollback now live beside the code that creates the replacement.
 *
 * <p>A state machine replaces rather than updates in place when its name changes, when the name
 * stops being generated and becomes explicit (or the reverse), or when its type changes, since
 * {@code StateMachineName} and {@code StateMachineType} are create-only in the registry schema.
 * The name mode is remembered on the resource because a generated name is otherwise
 * indistinguishable from an explicit one on the next update.
 */
@ApplicationScoped
public class StepFunctionsCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::StepFunctions::StateMachine";

    private static final Logger LOG = Logger.getLogger(StepFunctionsCfnProvisioner.class);

    private static final String SFN_NAME_MODE_ATTR = "FlociStepFunctionsNameMode";
    /** When a state machine that a rollback or the cleanup of an update left was created, which no update changes. */
    private static final String CREATED_ATTR = "__FlociStateMachineCreated";
    private static final String SFN_UPDATE_SNAPSHOT_ATTR = "__FlociStepFunctionsUpdateSnapshot";
    private static final String NAME_MODE_EXPLICIT = "explicit";
    private static final String NAME_MODE_GENERATED = "generated";
    private static final int STEP_FUNCTIONS_NAME_MAX_LENGTH = 80;
    /** Mirrors the suffix ProvisionContext.generatePhysicalName appends, so a generated name is recognisable. */
    private static final int GENERATED_NAME_SUFFIX_LENGTH = 12;

    /** Matches the non-ARN stub physical id the dispatcher's default arm writes, {@code <logicalId>-<8 hex>}. */
    private static final Pattern STUB_PHYSICAL_ID = Pattern.compile("^[A-Za-z0-9]+-[0-9a-f]{8}$");

    private final StepFunctionsService stepFunctionsService;
    private final CfnS3Documents documents;
    private final ObjectMapper objectMapper;

    @Inject
    public StepFunctionsCfnProvisioner(StepFunctionsService stepFunctionsService, CfnS3Documents documents,
                                       ObjectMapper objectMapper) {
        this.stepFunctionsService = stepFunctionsService;
        this.documents = documents;
        this.objectMapper = objectMapper;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        requireSupported(r.getResourceType());
        provisionStateMachine(r, props, ctx);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        requireSupported(resourceType);
        stepFunctionsService.deleteStateMachine(physicalId);
    }

    /** Leaves alone a state machine that was made under the ARN of one the stack had left. */
    @Override
    public void delete(StackResource resource, String region) {
        String created = resource.getAttributes().get(CREATED_ATTR);
        StateMachine live = created == null ? null : findStateMachine(resource.getPhysicalId());
        if (live != null && !created.equals(Double.toString(live.getCreationDate()))) {
            LOG.warnv("Left state machine {0} in place: the stack did not create it", resource.getPhysicalId());
            return;
        }
        delete(resource.getResourceType(), resource.getPhysicalId(), region);
    }

    private static void requireSupported(String resourceType) {
        if (!TYPE.equals(resourceType)) {
            throw new IllegalStateException(
                    "StepFunctionsCfnProvisioner received an unsupported type: " + resourceType);
        }
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        String rawSnapshot = resource.getAttributes().get(SFN_UPDATE_SNAPSHOT_ATTR);
        if (rawSnapshot == null) {
            return UpdateCleanupResult.notApplicable();
        }
        try {
            JsonNode snapshot = objectMapper.readTree(rawSnapshot);
            String previousArn = JsonNodes.asText(snapshot.path("physicalId"), null);
            if (!JsonNodes.asBoolean(snapshot.path("replacement"), false)
                    || previousArn == null
                    || Objects.equals(previousArn, resource.getPhysicalId())) {
                return new UpdateCleanupResult(true, true, previousArn, 0, null);
            }
            if ("Retain".equals(resource.getUpdateReplacePolicy())) {
                return new UpdateCleanupResult(true, true, previousArn, 0, null);
            }

            int attempts = JsonNodes.asInt(snapshot.path("cleanupAttempts"), 0);
            String failureReason = JsonNodes.asText(snapshot.path("cleanupFailureReason"), null);
            if (attempts >= 3) {
                return new UpdateCleanupResult(
                        true, false, previousArn, attempts, failureReason);
            }

            try {
                String previousRevisionId = JsonNodes.asText(snapshot.path("stateMachine")
                        .path("revisionId"), null);
                StateMachine cleanupTarget = findStateMachine(previousArn);
                if (cleanupTarget != null
                        && !stepFunctionsService.deleteStateMachineIfRevisionMatches(
                                previousArn, previousRevisionId)) {
                    throw new IllegalStateException(
                            "The old state machine no longer matches the replacement snapshot");
                }
                return new UpdateCleanupResult(
                        true, true, previousArn, attempts, null);
            } catch (Exception e) {
                attempts++;
                ((ObjectNode) snapshot).put("cleanupAttempts", attempts);
                ((ObjectNode) snapshot).put("cleanupFailureReason", e.getMessage());
                resource.getAttributes().put(
                        SFN_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
                return new UpdateCleanupResult(
                        true, false, previousArn, attempts, e.getMessage());
            }
        } catch (Exception e) {
            throw new IllegalStateException(
                    "Could not finalize Step Functions state machine "
                            + resource.getLogicalId(), e);
        }
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        if ("Retain".equals(resource.getUpdateReplacePolicy())) {
            return null;
        }
        String rawSnapshot = resource.getAttributes().get(SFN_UPDATE_SNAPSHOT_ATTR);
        if (rawSnapshot == null) {
            return null;
        }
        try {
            JsonNode snapshot = objectMapper.readTree(rawSnapshot);
            if (!JsonNodes.asBoolean(snapshot.path("replacement"), false)) {
                return null;
            }
            return JsonNodes.asText(snapshot.path("physicalId"), null);
        } catch (Exception e) {
            throw new IllegalStateException(
                    "Could not read Step Functions cleanup metadata for "
                            + resource.getLogicalId(), e);
        }
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        String rawSnapshot = resource.getAttributes().get(SFN_UPDATE_SNAPSHOT_ATTR);
        if (rawSnapshot == null) {
            return false;
        }
        try {
            return JsonNodes.asBoolean(objectMapper.readTree(rawSnapshot).path("replacement"), false);
        } catch (Exception e) {
            throw new IllegalStateException(
                    "Could not read Step Functions update metadata for "
                            + resource.getLogicalId(), e);
        }
    }

    @Override
    public Optional<StackResource> owedDelete(StackResource resource) {
        String previousArn = updateCleanupPhysicalId(resource);
        if (previousArn == null || previousArn.equals(resource.getPhysicalId())) {
            return Optional.empty();
        }
        try {
            return entity(resource, previousArn, revision(snapshot(resource).path("stateMachine"), "revisionId"));
        } catch (AwsException unreadable) {
            // Nothing tells whether it is that of the stack, so completeUpdate does not delete it and says why.
            return Optional.empty();
        }
    }

    @Override
    public void forgetOwedDelete(StackResource resource) {
        clearUpdate(resource);
    }

    @Override
    public Optional<StackResource> undoDeletes(StackResource resource) {
        if (!hasReplacementUpdate(resource)) {
            return Optional.empty();
        }
        JsonNode snapshot = snapshot(resource);
        String replacementArn = JsonNodes.asText(snapshot.path("replacementArn"), resource.getPhysicalId());
        return replacementArn == null || replacementArn.equals(JsonNodes.asText(snapshot.path("physicalId"), null))
                ? Optional.empty() : entity(resource, replacementArn, revision(snapshot, "replacementRevisionId"));
    }

    private JsonNode snapshot(StackResource resource) {
        return objectMapper.readTree(resource.getAttributes().get(SFN_UPDATE_SNAPSHOT_ATTR));
    }

    private static String revision(JsonNode record, String field) {
        return JsonNodes.asText(record.path(field), null);
    }

    /** The state machine of {@code resource} that has {@code arn}, or empty where that is not of the revision. */
    private Optional<StackResource> entity(StackResource resource, String arn, String revisionId) {
        return Optional.ofNullable(findStateMachine(arn))
                .filter(live -> revisionId != null && revisionId.equals(live.getRevisionId()))
                .map(live -> UndeletedReplacement.of(resource, arn, Map.of(),
                        Map.of(CREATED_ATTR, Double.toString(live.getCreationDate()))));
    }

    @Override
    public boolean leavesUndoToTheStack(StackResource resource) {
        return resource.getAttributes().containsKey(SFN_UPDATE_SNAPSHOT_ATTR);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SFN_UPDATE_SNAPSHOT_ATTR);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        String rawSnapshot = resource.getAttributes().get(SFN_UPDATE_SNAPSHOT_ATTR);
        if (rawSnapshot == null) {
            return false;
        }
        try {
            JsonNode snapshot = objectMapper.readTree(rawSnapshot);
            String previousArn = JsonNodes.asText(snapshot.path("physicalId"), null);
            StateMachine previous = objectMapper.treeToValue(
                    snapshot.path("stateMachine"), StateMachine.class);
            StateMachine current = findStateMachine(previousArn);
            String restoredRevisionId = null;
            if (current == null) {
                throw new IllegalStateException(
                        "The original state machine no longer exists: " + previousArn);
            }
            if (!JsonNodes.asBoolean(snapshot.path("replacement"), false)) {
                if (!CfnRollback.takeTagsAlone(snapshot) && !stateMachineConfigurationMatches(
                        current,
                        previous.getDefinition(),
                        previous.getRoleArn(),
                        previous.getLoggingConfiguration(),
                        previous.getTracingConfiguration(),
                        previous.getEncryptionConfiguration())) {
                    stepFunctionsService.updateStateMachine(
                            previousArn,
                            new StepFunctionsService.UpdateStateMachineRequest(
                                    previous.getDefinition(),
                                    previous.getRoleArn(),
                                    previous.getLoggingConfiguration(), true,
                                    previous.getTracingConfiguration(), true,
                                    previous.getEncryptionConfiguration(), true,
                                    false,
                                    null));
                }
                restoredRevisionId = revisionAttribute(stepFunctionsService.describeStateMachine(previousArn));
                MovedTags.restore(resource, this::tagCalls);
            }

            String revisionId = restoredRevisionId;
            Runnable restore = () -> {
                resource.setPhysicalId(previousArn);
                resource.getAttributes().clear();
                snapshot.path("attributes").properties().iterator().forEachRemaining(entry ->
                        resource.getAttributes().put(entry.getKey(), JsonNodes.asText(entry.getValue())));
                if (revisionId != null) {
                    resource.getAttributes().put("StateMachineRevisionId", revisionId);
                }
                resource.setStatus("UPDATE_COMPLETE");
                resource.setStatusReason(null);
            };
            undoDeletes(resource).ifPresentOrElse(made -> UndeletedReplacement.undo(resource, made, restore,
                    () -> stepFunctionsService.deleteStateMachineIfRevisionMatches(made.getPhysicalId(),
                            revision(snapshot, "replacementRevisionId"))), restore);
            return true;
        } catch (Exception e) {
            throw new IllegalStateException(
                    "Could not roll back Step Functions state machine "
                            + resource.getLogicalId(), e);
        }
    }

    private void provisionStateMachine(StackResource r, JsonNode props, ProvisionContext ctx) {
        CloudFormationTemplateEngine engine = ctx.engine();
        String region = ctx.region();
        String accountId = ctx.accountId();
        String explicitName = ctx.resolveOptional(props, "StateMachineName");
        boolean hasExplicitName = explicitName != null && !explicitName.isBlank();
        String roleArn = ctx.resolveOptional(props, "RoleArn");
        if (roleArn == null || roleArn.isBlank()) {
            throw new AwsException("ValidationError", "RoleArn is required for a state machine", 400);
        }
        String type = ctx.resolveOrDefault(props, "StateMachineType", "STANDARD");
        Map<String, String> tags = parseCfnTags(props != null ? props.get("Tags") : null, engine);
        String definition = resolveStateMachineDefinition(props, ctx);
        JsonNode loggingConfiguration = resolveStateMachineLoggingConfiguration(props, engine);
        JsonNode tracingConfiguration = resolveStateMachineTracingConfiguration(props, engine);
        JsonNode encryptionConfiguration = resolveStateMachineEncryptionConfiguration(props, engine);

        StateMachine existing = findExistingOrStubbedStateMachine(r.getPhysicalId());
        String desiredNameMode = hasExplicitName ? NAME_MODE_EXPLICIT : NAME_MODE_GENERATED;
        String previousNameMode = r.getAttributes().get(SFN_NAME_MODE_ATTR);
        if (existing != null && previousNameMode == null) {
            previousNameMode = inferStepFunctionsNameMode(existing, ctx.stackName(), r.getLogicalId());
        }
        boolean nameModeReplacement = existing != null
                && !Objects.equals(previousNameMode, desiredNameMode);
        boolean typeReplacement = existing != null && !Objects.equals(existing.getType(), type);

        String name;
        if (hasExplicitName) {
            name = explicitName;
        } else if (existing != null && !nameModeReplacement && !typeReplacement) {
            name = existing.getName();
        } else {
            name = ctx.generatePhysicalName(r.getLogicalId(), STEP_FUNCTIONS_NAME_MAX_LENGTH, false);
        }
        String desiredArn = AwsArnUtils.Arn.of(
                "states", region, accountId, StepFunctionsResourceType.STATE_MACHINE.prefix() + name).toString();

        boolean nameReplacement = existing != null && !Objects.equals(existing.getName(), name);
        boolean replacement = nameReplacement || nameModeReplacement || typeReplacement;
        if (replacement && Objects.equals(existing.getName(), name)) {
            throw new AwsException("ValidationError",
                    "Cannot replace state machine " + existing.getName()
                            + " without a new StateMachineName", 400);
        }

        // The tags have actions of their own, so an update that changes only them leaves the rest, and the other way.
        boolean configurationChanged = existing != null && !ctx.changesTagsAlone(r)
                && !stateMachineConfigurationMatches(
                        existing,
                        definition,
                        roleArn,
                        loggingConfiguration,
                        tracingConfiguration,
                        encryptionConfiguration);
        boolean tagsChanged = existing != null && !ctx.leavesTags(r);

        if (existing == null || replacement) {
            ctx.requireCreate(r, props, replacement);
        }
        StateMachine sm;
        if (existing == null) {
            sm = stepFunctionsService.createStateMachine(
                    name, definition, roleArn, type, region, tags,
                    loggingConfiguration, tracingConfiguration, encryptionConfiguration);
        } else if (!replacement && !configurationChanged && !tagsChanged) {
            sm = existing;
        } else {
            String replacementRevisionId = replacement
                    ? UUID.randomUUID().toString()
                    : null;
            beginStepFunctionsUpdate(
                    r,
                    existing,
                    replacement,
                    replacement ? desiredArn : null,
                    replacementRevisionId,
                    ctx);
            if (replacement) {
                sm = stepFunctionsService.createStateMachineWithRevisionId(
                        name, definition, roleArn, type, region, tags,
                        loggingConfiguration,
                        tracingConfiguration,
                        encryptionConfiguration,
                        replacementRevisionId);
                markStepFunctionsReplacementCreated(r, sm);
            } else {
                sm = existing;
                if (configurationChanged) {
                    sm = stepFunctionsService.updateStateMachine(
                            existing.getStateMachineArn(),
                            new StepFunctionsService.UpdateStateMachineRequest(
                                    definition,
                                    roleArn,
                                    loggingConfiguration, true,
                                    tracingConfiguration, true,
                                    encryptionConfiguration, true,
                                    false,
                                    null)).stateMachine();
                }
                if (tagsChanged) {
                    MovedTags.move(r, tags, ctx, sm.getStateMachineArn(), this::tagCalls);
                    sm = stepFunctionsService.describeStateMachine(sm.getStateMachineArn());
                }
            }
        }

        r.setPhysicalId(sm.getStateMachineArn());
        r.getAttributes().put("Arn", sm.getStateMachineArn());
        r.getAttributes().put("Name", sm.getName());
        r.getAttributes().put("StateMachineRevisionId", revisionAttribute(sm));
        r.getAttributes().put(SFN_NAME_MODE_ATTR, desiredNameMode);
    }

    private MovedTags.Calls tagCalls(String arn, String region) {
        return new MovedTags.Calls(() -> stepFunctionsService.listTags(arn),
                keys -> stepFunctionsService.untagResource(arn, keys),
                tags -> stepFunctionsService.tagResource(arn, tags));
    }

    /** What {@code Fn::GetAtt StateMachineRevisionId} answers: {@code INITIAL} until the first update. */
    private static String revisionAttribute(StateMachine stateMachine) {
        String revisionId = StepFunctionsService.assignedRevisionId(stateMachine);
        return revisionId != null ? revisionId : StepFunctionsService.INITIAL_REVISION;
    }

    /**
     * Looks up a state machine by ARN, treating {@code StateMachineDoesNotExist} as "not found".
     * An {@code InvalidArn} error is not swallowed here: every caller of this method reads an ARN
     * this floci instance itself recorded (a cleanup or rollback snapshot), so a malformed value
     * reaching {@code describeStateMachine} is a real anomaly, not a legitimate "not found" case.
     */
    private StateMachine findStateMachine(String stateMachineArn) {
        if (stateMachineArn == null || stateMachineArn.isBlank()) {
            return null;
        }
        return CfnLookups.findOrNull("Step Functions state machine", stateMachineArn,
                () -> stepFunctionsService.describeStateMachine(stateMachineArn), "StateMachineDoesNotExist");
    }

    /**
     * Same as {@link #findStateMachine}, but additionally treats {@code InvalidArn} as "not found"
     * when {@code physicalId} matches the stub shape a pre-SAM-expansion floci build wrote
     * ({@code <logicalId>-<8 hex>}, produced at :523). A stack whose
     * {@code AWS::Serverless::StateMachine} resource was provisioned before floci expanded SAM
     * types carries that stub value into its next update; without this, {@code describeStateMachine}
     * throws {@code InvalidArn} for it and the update fails instead of creating the real resource.
     * Used only at the provisioning entry point, where that upgrade path is legitimate: unlike
     * {@link #findStateMachine}'s other callers, a stub here is expected, not an anomaly.
     */
    private StateMachine findExistingOrStubbedStateMachine(String physicalId) {
        if (physicalId == null || physicalId.isBlank()) {
            return null;
        }
        return isStubPhysicalId(physicalId)
                ? CfnLookups.findOrNull("Step Functions state machine", physicalId,
                        () -> stepFunctionsService.describeStateMachine(physicalId),
                        "StateMachineDoesNotExist", "InvalidArn")
                : findStateMachine(physicalId);
    }
    private static boolean isStubPhysicalId(String physicalId) {
        return STUB_PHYSICAL_ID.matcher(physicalId).matches();
    }
    private String inferStepFunctionsNameMode(
            StateMachine existing, String stackName, String logicalId) {
        String base = stackName + "-" + logicalId;
        int keep = STEP_FUNCTIONS_NAME_MAX_LENGTH - GENERATED_NAME_SUFFIX_LENGTH - 1;
        String prefix = base.substring(0, Math.min(base.length(), keep));
        while (prefix.endsWith("-")) {
            prefix = prefix.substring(0, prefix.length() - 1);
        }
        String generatedPrefix = prefix.isEmpty() ? "" : prefix + "-";
        String name = existing.getName();
        if (name == null || !name.startsWith(generatedPrefix)) {
            return NAME_MODE_EXPLICIT;
        }
        String suffix = name.substring(generatedPrefix.length());
        boolean generatedSuffix = suffix.length() == GENERATED_NAME_SUFFIX_LENGTH
                && suffix.chars().allMatch(c -> c >= '0' && c <= '9' || c >= 'a' && c <= 'f');
        return generatedSuffix
                ? NAME_MODE_GENERATED
                : NAME_MODE_EXPLICIT;
    }
    private boolean stateMachineConfigurationMatches(
            StateMachine existing,
            String definition,
            String roleArn,
            JsonNode loggingConfiguration,
            JsonNode tracingConfiguration,
            JsonNode encryptionConfiguration) {
        String region = AwsArnUtils.parse(existing.getStateMachineArn()).region();
        return Objects.equals(existing.getDefinition(), definition)
                && Objects.equals(existing.getRoleArn(), roleArn)
                && Objects.equals(
                        effectiveLoggingConfiguration(existing.getLoggingConfiguration()),
                        loggingConfiguration)
                && Objects.equals(
                        effectiveTracingConfiguration(existing.getTracingConfiguration()),
                        tracingConfiguration)
                // The stored configuration names the key by its ARN, the template's may by its id or an alias.
                && Objects.equals(
                        stepFunctionsService.withKeyArn(
                                effectiveEncryptionConfiguration(existing.getEncryptionConfiguration()), region),
                        stepFunctionsService.withKeyArn(encryptionConfiguration, region));
    }
    private JsonNode effectiveLoggingConfiguration(JsonNode configuration) {
        return configuration != null ? configuration : defaultStateMachineLoggingConfiguration();
    }
    private JsonNode effectiveTracingConfiguration(JsonNode configuration) {
        return configuration != null ? configuration : defaultStateMachineTracingConfiguration();
    }
    private JsonNode effectiveEncryptionConfiguration(JsonNode configuration) {
        return configuration != null ? configuration : defaultStateMachineEncryptionConfiguration();
    }
    private String resolveStateMachineDefinition(JsonNode props, ProvisionContext ctx) {
        CloudFormationTemplateEngine engine = ctx.engine();
        if (props == null) {
            throw new AwsException(
                    "ValidationError",
                    "A state machine definition is required",
                    400);
        }

        boolean hasDefinitionString =
                props.has("DefinitionString")
                        && !props.get("DefinitionString").isNull();
        boolean hasDefinition =
                props.has("Definition")
                        && !props.get("Definition").isNull();
        boolean hasS3Location =
                props.has("DefinitionS3Location")
                        && !props.get("DefinitionS3Location").isNull();
        int sourceCount = (hasDefinitionString ? 1 : 0)
                + (hasDefinition ? 1 : 0)
                + (hasS3Location ? 1 : 0);
        if (sourceCount != 1) {
            throw new AwsException(
                    "ValidationError",
                    "Specify exactly one of Definition, DefinitionString, or DefinitionS3Location",
                    400);
        }

        boolean definitionFromS3 = false;
        String definition;
        if (hasDefinitionString) {
            definition = ctx.resolveOptional(props, "DefinitionString");
        } else if (hasDefinition) {
            definition = engine.resolveJsonAttribute(props.get("Definition"));
        } else {
            JsonNode written = engine.resolveNode(props.get("DefinitionS3Location"));
            Location location = Optional.of(written).filter(JsonNode::isObject).flatMap(Location::of)
                    .orElseThrow(() -> new AwsException(
                            "ValidationError",
                            "DefinitionS3Location requires Bucket and Key",
                            400));
            definition = documents.read(location, ctx.region());
            definitionFromS3 = true;
        }

        JsonNode subsNode = props.get("DefinitionSubstitutions");
        if (subsNode != null && !subsNode.isNull()) {
            JsonNode resolvedSubs = engine.resolveNode(subsNode);
            Iterator<Map.Entry<String, JsonNode>> entries = resolvedSubs.properties().iterator();
            while (entries.hasNext()) {
                Map.Entry<String, JsonNode> entry = entries.next();
                String placeholder = "${" + entry.getKey() + "}";
                String value = entry.getValue().isString()
                        ? JsonNodes.asText(entry.getValue())
                        : entry.getValue().toString();
                definition = definition.replace(placeholder, value);
            }
        }

        if (definitionFromS3) {
            try {
                definition = new CloudFormationYamlParser(objectMapper)
                        .parse(definition)
                        .toString();
            } catch (Exception e) {
                throw new AwsException(
                        "ValidationError",
                        "DefinitionS3Location contains invalid JSON or YAML: "
                                + e.getMessage(),
                        400);
            }
        }

        return definition;
    }
    private JsonNode resolveStateMachineLoggingConfiguration(
            JsonNode props, CloudFormationTemplateEngine engine) {
        if (props == null || !props.has("LoggingConfiguration")
                || props.get("LoggingConfiguration").isNull()) {
            return defaultStateMachineLoggingConfiguration();
        }
        JsonNode source = engine.resolveNode(props.get("LoggingConfiguration"));
        if (!source.isObject()) {
            throw new AwsException("ValidationError",
                    "LoggingConfiguration must be an object", 400);
        }

        ObjectNode result = objectMapper.createObjectNode();
        JsonNode level = source.get("Level");
        if (level != null && !level.isString()) {
            throw new AwsException("ValidationError",
                    "LoggingConfiguration.Level must be a string", 400);
        }
        result.put("level", level != null ? JsonNodes.asText(level) : "OFF");

        JsonNode includeExecutionData = source.get("IncludeExecutionData");
        if (includeExecutionData != null && !includeExecutionData.isBoolean()) {
            throw new AwsException("ValidationError",
                    "LoggingConfiguration.IncludeExecutionData must be a boolean", 400);
        }
        result.put("includeExecutionData",
                includeExecutionData != null && JsonNodes.asBoolean(includeExecutionData, false));

        ArrayNode destinations = result.putArray("destinations");
        JsonNode sourceDestinations = source.get("Destinations");
        if (sourceDestinations != null) {
            if (!sourceDestinations.isArray()) {
                throw new AwsException("ValidationError",
                        "LoggingConfiguration.Destinations must be an array", 400);
            }
            for (JsonNode destination : sourceDestinations) {
                JsonNode logGroupArn = destination.path("CloudWatchLogsLogGroup").get("LogGroupArn");
                if (logGroupArn == null || !logGroupArn.isString()) {
                    throw new AwsException("ValidationError",
                            "LoggingConfiguration destination LogGroupArn must be a string", 400);
                }
                destinations.addObject()
                        .putObject("cloudWatchLogsLogGroup")
                        .put("logGroupArn", JsonNodes.asText(logGroupArn));
            }
        }
        return result;
    }
    private ObjectNode defaultStateMachineLoggingConfiguration() {
        ObjectNode result = objectMapper.createObjectNode();
        result.put("level", "OFF");
        result.put("includeExecutionData", false);
        result.putArray("destinations");
        return result;
    }
    private JsonNode resolveStateMachineTracingConfiguration(
            JsonNode props, CloudFormationTemplateEngine engine) {
        if (props == null || !props.has("TracingConfiguration")
                || props.get("TracingConfiguration").isNull()) {
            return defaultStateMachineTracingConfiguration();
        }
        JsonNode source = engine.resolveNode(props.get("TracingConfiguration"));
        if (!source.isObject()) {
            throw new AwsException("ValidationError",
                    "TracingConfiguration must be an object", 400);
        }
        JsonNode enabled = source.get("Enabled");
        if (enabled != null && !enabled.isBoolean()) {
            throw new AwsException("ValidationError",
                    "TracingConfiguration.Enabled must be a boolean", 400);
        }
        return objectMapper.createObjectNode()
                .put("enabled", enabled != null && JsonNodes.asBoolean(enabled, false));
    }
    private ObjectNode defaultStateMachineTracingConfiguration() {
        return objectMapper.createObjectNode().put("enabled", false);
    }
    private JsonNode resolveStateMachineEncryptionConfiguration(
            JsonNode props, CloudFormationTemplateEngine engine) {
        if (props == null || !props.has("EncryptionConfiguration")
                || props.get("EncryptionConfiguration").isNull()) {
            return defaultStateMachineEncryptionConfiguration();
        }
        return encryptionConfiguration(engine.resolveNode(props.get("EncryptionConfiguration")));
    }

    /**
     * A template's resolved {@code EncryptionConfiguration} in the shape the Step Functions API takes, which
     * {@code AWS::StepFunctions::StateMachine} and {@code AWS::StepFunctions::Activity} share.
     */
    static ObjectNode encryptionConfiguration(JsonNode source) {
        if (!source.isObject()) {
            throw new AwsException("ValidationError",
                    "EncryptionConfiguration must be an object", 400);
        }

        JsonNode type = source.get("Type");
        if (type == null || !type.isString() || JsonNodes.asText(type).isBlank()) {
            throw new AwsException("ValidationError",
                    "EncryptionConfiguration.Type is required and must be a string", 400);
        }
        ObjectNode result = JacksonConfig.jsonMapper().createObjectNode().put("type", JsonNodes.asText(type));

        JsonNode keyId = source.get("KmsKeyId");
        if (keyId != null) {
            if (!keyId.isString()) {
                throw new AwsException("ValidationError",
                        "EncryptionConfiguration.KmsKeyId must be a string", 400);
            }
            result.put("kmsKeyId", JsonNodes.asText(keyId));
        }

        JsonNode reusePeriod = source.get("KmsDataKeyReusePeriodSeconds");
        if (reusePeriod != null) {
            if (!reusePeriod.isIntegralNumber()) {
                throw new AwsException("ValidationError",
                        "EncryptionConfiguration.KmsDataKeyReusePeriodSeconds must be an integer", 400);
            }
            result.put("kmsDataKeyReusePeriodSeconds", JsonNodes.intValue(reusePeriod));
        }
        return result;
    }
    private ObjectNode defaultStateMachineEncryptionConfiguration() {
        return objectMapper.createObjectNode().put("type", "AWS_OWNED_KEY");
    }
    private void beginStepFunctionsUpdate(
            StackResource resource,
            StateMachine existing,
            boolean replacement,
            String replacementArn,
            String replacementRevisionId,
            ProvisionContext ctx) {
        if (hasReplacementUpdate(resource)) {
            // A rollback skipped the resource: only this tells which state machine it displaced. Written again it is the
            // record of this update as well.
            resource.getAttributes().put(SFN_UPDATE_SNAPSHOT_ATTR, snapshot(resource).toString());
            return;
        }
        resource.getAttributes().remove(SFN_UPDATE_SNAPSHOT_ATTR);
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.put("physicalId", resource.getPhysicalId());
        snapshot.put("replacement", replacement);
        CfnRollback.noteTagsAlone(snapshot, resource, ctx);
        if (replacementArn != null) {
            snapshot.put("replacementArn", replacementArn);
        }
        if (replacementRevisionId != null) {
            snapshot.put("replacementRevisionId", replacementRevisionId);
        }
        snapshot.put("replacementCreated", false);
        snapshot.put("cleanupAttempts", 0);
        snapshot.set("stateMachine", objectMapper.valueToTree(existing));
        ObjectNode attributes = snapshot.putObject("attributes");
        resource.getAttributes().forEach(attributes::put);
        resource.getAttributes().put(SFN_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
    }
    private void markStepFunctionsReplacementCreated(
            StackResource resource, StateMachine replacement) {
        String rawSnapshot = resource.getAttributes().get(SFN_UPDATE_SNAPSHOT_ATTR);
        if (rawSnapshot == null) {
            throw new IllegalStateException(
                    "Step Functions replacement metadata is missing for "
                            + resource.getLogicalId());
        }
        try {
            ObjectNode snapshot = (ObjectNode) objectMapper.readTree(rawSnapshot);
            snapshot.put("replacementCreated", true);
            snapshot.put("replacementArn", replacement.getStateMachineArn());
            snapshot.put("replacementRevisionId", replacement.getRevisionId());
            resource.getAttributes().put(
                    SFN_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
        } catch (Exception e) {
            throw new IllegalStateException(
                    "Could not record Step Functions replacement ownership for "
                            + resource.getLogicalId(), e);
        }
    }
    private Map<String, String> parseCfnTags(JsonNode tagsNode, CloudFormationTemplateEngine engine) {
        tagsNode = engine.resolveNode(tagsNode);
        Map<String, String> out = new HashMap<>();
        if (tagsNode == null || tagsNode.isNull() || !tagsNode.isArray()) {
            return out;
        }
        for (JsonNode entry : tagsNode) {
            JsonNode resolved = engine.resolveNode(entry);
            String key = JsonNodes.asText(resolved.path("Key"), null);
            String value = JsonNodes.asText(resolved.path("Value"), "");
            if (key != null) {
                out.put(key, value);
            }
        }
        return out;
    }
}
