package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.pipes.PipeSettings;
import io.floci.aws.services.pipes.PipesService;
import io.floci.aws.services.pipes.model.DesiredState;
import io.floci.aws.services.pipes.model.Pipe;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Provisions {@code AWS::Pipes::Pipe}. Another {@code Name} or {@code Source}, or another of the source parameters
 * that only a create takes, such as a starting position, makes another pipe, and the old one is deleted once the
 * stack update is done.
 */
@ApplicationScoped
public class PipesCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(PipesCfnProvisioner.class);

    private static final String PIPE = "AWS::Pipes::Pipe";
    private static final int PIPE_NAME_MAX_LENGTH = 64;
    /** On a pipe a rollback could not delete: when it was created. */
    private static final String CREATED_ATTR = "__FlociPipeCreatedAt";

    private final PipesService pipesService;
    private final ObjectMapper objectMapper;

    @Inject
    public PipesCfnProvisioner(PipesService pipesService, ObjectMapper objectMapper) {
        this.pipesService = pipesService;
        this.objectMapper = objectMapper;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(PIPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight. The one an earlier update left behind goes
        // before this run decides whether it mutates the pipe at all, so a rollback never puts back
        // a target the pipe stopped carrying two updates ago. The rename cleanup goes with it: only
        // a rename this run performs owes a pipe deleted after the update commits.
        r.getAttributes().remove(CfnRollback.PIPE_UPDATE_SNAPSHOT_ATTR);
        r.getAttributes().remove(CfnRollback.PIPE_RENAME_CLEANUP_ATTR);
        String priorPhysicalId = ctx.priorPhysicalId();
        String source = ctx.resolveOptional(props, "Source");
        // A Source that is absent, null or resolves blank is a missing required property, which the create path
        // reports as such, not a changed one that would replace the pipe.
        if (ctx.isUpdate() && (source == null || source.isBlank())) {
            throw new AwsException("ValidationException", "Source is required", 400);
        }
        ProvisionContext.NamedChange change = ctx.changes(PIPE, props, ctx.resolveOptional(props, "Name"),
                r.getLogicalId(), PIPE_NAME_MAX_LENGTH, false, UnaryOperator.identity());
        String name = change.name();

        String target = ctx.resolveOptional(props, "Target");
        String roleArn = ctx.resolveOptional(props, "RoleArn");
        String description = ctx.resolveOptional(props, "Description");
        String enrichment = ctx.resolveOptional(props, "Enrichment");

        String stateStr = ctx.resolveOptional(props, "DesiredState");
        DesiredState desiredState = "STOPPED".equals(stateStr) ? DesiredState.STOPPED : DesiredState.RUNNING;

        JsonNode sourceParameters = resolvedObject(props, "SourceParameters", ctx);
        JsonNode targetParameters = resolvedObject(props, "TargetParameters", ctx);
        JsonNode enrichmentParameters = resolvedObject(props, "EnrichmentParameters", ctx);
        PipeSettings settings = settings(props, ctx);

        Map<String, String> tags = ctx.resolveTags(props, "Tags");

        // provision is also the update path. createPipe throws ConflictException on an existing
        // name, and the name stays steady across updates, so a second UpdateStack must reconcile the
        // pipe rather than recreate it. A replacing update has a different name and still creates.
        // Null here is a first create, a replacement, or a pipe deleted out of band since the
        // prior deploy, and all three create.
        Pipe existingPipe = ctx.isUpdate() && !change.replaces() ? pipeOnFile(name, ctx.region()) : null;

        if (existingPipe == null) {
            ctx.requireCreate(r, props);
        }
        Pipe pipe = existingPipe != null
                ? updateExistingPipe(r, existingPipe, name, source, target, roleArn, description,
                        desiredState, enrichment, sourceParameters, targetParameters,
                        enrichmentParameters, settings, tags, ctx)
                : createPipeAndRecordRenamedPrior(r, name, source, target, roleArn, description,
                        desiredState, enrichment, sourceParameters, targetParameters,
                        enrichmentParameters, settings, tags, priorPhysicalId, ctx);

        // Ref returns the pipe name; Fn::GetAtt Arn returns the pipe ARN.
        r.setPhysicalId(name);
        r.getAttributes().put("Arn", pipe.getArn());
    }

    /**
     * Reconciles the pipe already on file under this name, tags included.
     *
     * <p>updatePipe and the tag calls each write the pipe as they go, so a failure among them would
     * otherwise leave the pipe carrying an update the stack is about to disown. This path therefore
     * restores eagerly: the pipe goes back to the snapshot taken a line earlier before the failure
     * leaves the provisioner, and the failure itself is what reaches the caller.
     */
    private Pipe updateExistingPipe(StackResource r, Pipe existingPipe, String name, String source,
                                    String target, String roleArn, String description,
                                    DesiredState desiredState, String enrichment,
                                    JsonNode sourceParameters, JsonNode targetParameters,
                                    JsonNode enrichmentParameters, PipeSettings settings,
                                    Map<String, String> tags, ProvisionContext ctx) {
        // The stack may not know the template the pipe was made from. A pipe that reads another source is then
        // refused rather than silently kept on the old one: UpdatePipe takes no Source.
        if (!source.equals(existingPipe.getSource())) {
            throw CfnExceptions.customNamedReplacement(name);
        }
        snapshotPipeBeforeUpdate(r, existingPipe, ctx.region());
        try {
            Pipe pipe = ctx.changesTagsAlone(r) ? existingPipe
                    : pipesService.updatePipe(name, target, roleArn, description, desiredState,
                            enrichment, sourceParameters, targetParameters, enrichmentParameters, settings,
                            ctx.region());
            if (!ctx.leavesTags(r)) {
                reconcileTags(pipe, tags, ctx.region());
            }
            return pipe;
        } catch (RuntimeException updateFailure) {
            if (ctx.mayUndo(r)) {
                restorePipeAfterFailedUpdate(r, updateFailure);
            }
            throw updateFailure;
        }
    }

    /**
     * Puts the pipe back from the snapshot this update took, while the failure that interrupted the
     * update is on its way out of the provisioner. The snapshot is spent here, so the rollback hook
     * finds nothing left to act on for a resource already restored.
     *
     * <p>A restore that fails itself leaves the pipe in a configuration nobody recorded. Its reason
     * goes on the resource under {@link CfnRollback#UPDATE_ROLLBACK_FAILURE_ATTR}, which is what
     * makes the stack report UPDATE_ROLLBACK_FAILED naming this resource instead of a clean
     * rollback, and it is attached to the update failure as suppressed so neither is lost. The
     * restore repeats the calls the update just made, so it can come back carrying the very
     * exception that interrupted the update; suppressing a throwable under itself is rejected by
     * the JDK, and that one is already the failure being reported.
     */
    private void restorePipeAfterFailedUpdate(StackResource r, RuntimeException updateFailure) {
        String rawSnapshot = r.getAttributes().get(CfnRollback.PIPE_UPDATE_SNAPSHOT_ATTR);
        try {
            restoreSnapshottedPipe(r, objectMapper.readTree(rawSnapshot));
        } catch (RuntimeException  restoreFailure) {
            if (restoreFailure != updateFailure) {
                updateFailure.addSuppressed(restoreFailure);
            }
            String reason = restoreFailure.getMessage() != null
                    ? restoreFailure.getMessage()
                    : restoreFailure.getClass().getSimpleName();
            LOG.errorv("Could not restore pipe {0} after a failed update: {1}",
                    r.getPhysicalId(), reason);
            r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR, reason);
        }
    }

    /**
     * Records what the pipe carries before updatePipe and the tag calls change it, so it can be put
     * back when the stack update fails: by {@link #restorePipeAfterFailedUpdate} when this pipe's
     * own update is what failed, and by {@link #rollbackUpdate} when a later resource is. Only the
     * properties
     * updatePipe accepts, plus the tags: Name, Source and Arn cannot change on this path. The
     * region travels with them because the rollback hook is handed the stack resource alone, and
     * name plus region is how PipesService addresses a pipe.
     */
    private void snapshotPipeBeforeUpdate(StackResource r, Pipe existingPipe, String region) {
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.put("region", region);
        snapshot.put("target", existingPipe.getTarget());
        snapshot.put("roleArn", existingPipe.getRoleArn());
        snapshot.put("description", existingPipe.getDescription());
        snapshot.put("desiredState", existingPipe.getDesiredState() == null
                ? null : existingPipe.getDesiredState().name());
        snapshot.put("enrichment", existingPipe.getEnrichment());
        snapshot.set("sourceParameters", existingPipe.getSourceParameters());
        snapshot.set("targetParameters", existingPipe.getTargetParameters());
        snapshot.set("enrichmentParameters", existingPipe.getEnrichmentParameters());
        snapshot.put("kmsKeyIdentifier", existingPipe.getKmsKeyIdentifier());
        snapshot.set("logConfiguration", existingPipe.getLogConfiguration());
        snapshot.set("tags", objectMapper.valueToTree(
                existingPipe.getTags() == null ? Map.of() : existingPipe.getTags()));
        r.getAttributes().put(CfnRollback.PIPE_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
    }

    /**
     * Puts the pipe back to what it carried before this update, under either shape the update takes:
     * a reconciliation in place, undone from the snapshot, or a replacement, undone by pointing the
     * resource at the prior pipe again. A run performs one or the other, so the two never meet on
     * the same resource.
     *
     * <p>This is the hook for an update a <em>later</em> resource failed: this pipe's own update
     * committed, so its snapshot is still unspent and holds the configuration to put back. When the
     * pipe's own update is what failed, {@link #restorePipeAfterFailedUpdate} has already restored
     * it inside {@code provision} and spent the snapshot there, and the service reaches this hook
     * for that resource neither by the restored marker nor by the rollback-failure one.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        String rawSnapshot = resource.getAttributes().get(CfnRollback.PIPE_UPDATE_SNAPSHOT_ATTR);
        if (rawSnapshot != null) {
            try {
                restoreSnapshottedPipe(resource, objectMapper.readTree(rawSnapshot));
            } catch (JacksonException unreadableSnapshot) {
                throw new IllegalStateException("Could not read the pipe update snapshot for "
                        + resource.getLogicalId(), unreadableSnapshot);
            }
            return true;
        }
        JsonNode cleanup = renameCleanup(resource);
        if (cleanup == null) {
            return false;
        }
        restoreRenamedPipe(resource, cleanup);
        return true;
    }

    /**
     * Undoes a rename: the resource names the prior pipe again and the replacement this update
     * created is deleted, so the failed update leaves nothing behind. The prior pipe is only read,
     * never written: the rename displaced it without changing it. A pipe standing under the new name
     * whose creation time is not the one recorded when this update created it belongs to someone
     * else, so the rollback refuses and leaves both pipes where they are rather than guess.
     *
     * <p>{@code UpdateReplacePolicy: Retain} does not reach this delete. It governs the resource a
     * committed replacement displaces, which here is the prior pipe, and this path keeps that pipe
     * either way by making it the resource's physical id again. The replacement is a resource this
     * update created, which a rollback removes like any other.
     *
     * <p>The rename cleanup is spent here. It owes a delete only once the stack update commits, and
     * a rollback is the update never committing, so leaving it on the resource would put the pipe
     * this rollback just restored on the next cleanup's delete list.
     *
     * <p>The resource names the prior pipe and the cleanup is spent before the delete is attempted, and a delete that
     * may not be made or fails leaves that so: the stack takes over the replacement and deletes it later. A resource
     * still naming the replacement, with the cleanup still on it, is one the next update deletes the prior pipe for,
     * which is the pipe this rollback exists to keep.
     */
    private void restoreRenamedPipe(StackResource resource, JsonNode cleanup) {
        String priorPipeName = JsonNodes.asText(cleanup.path("priorPipeName"), null);
        String region = JsonNodes.asText(cleanup.path("region"), null);
        Pipe priorPipe = pipeOnFile(priorPipeName, region);
        if (priorPipe == null) {
            throw new IllegalStateException("Cannot roll back resource " + resource.getLogicalId()
                    + ": the pipe " + priorPipeName + " it was renamed from is no longer on file.");
        }
        StackResource replacement = renamed(resource, cleanup);
        Pipe pipe = pipeOnFile(replacement.getPhysicalId(), region);
        Runnable restore = () -> {
            resource.setPhysicalId(priorPipeName);
            resource.getAttributes().put("Arn", priorPipe.getArn());
            resource.getAttributes().remove(CfnRollback.PIPE_RENAME_CLEANUP_ATTR);
        };
        if (pipe != null && !isThatOf(replacement, pipe)) {
            restore.run();
            throw new IllegalStateException("Refusing to delete pipe " + replacement.getPhysicalId()
                    + " while rolling back resource " + resource.getLogicalId()
                    + ": it was not created by this stack update, so both pipes are left as they are.");
        }
        UndeletedReplacement.undo(resource, replacement, restore, () -> {
            // One that is not there was deleted out of band.
            if (pipe != null) {
                pipesService.deletePipe(replacement.getPhysicalId(), region);
            }
        });
    }

    @Override
    public Optional<StackResource> undoDeletes(StackResource resource) {
        return Optional.ofNullable(renameCleanup(resource)).map(cleanup -> renamed(resource, cleanup));
    }

    /** The pipe the update created under the new name, told from another of that name by when it was created. */
    private static StackResource renamed(StackResource resource, JsonNode cleanup) {
        return createdAt(resource, resource.getPhysicalId(), cleanup.path("replacementCreatedAtEpochMilli"));
    }

    private static StackResource createdAt(StackResource resource, String pipeName, JsonNode epochMilli) {
        return UndeletedReplacement.of(resource, pipeName, Map.of(),
                Map.of(CREATED_ATTR, Long.toString(JsonNodes.asLong(epochMilli, -1))));
    }

    @Override
    public Optional<StackResource> owedDelete(StackResource resource) {
        String priorPipeName = updateCleanupPhysicalId(resource);
        return priorPipeName == null || priorPipeName.equals(resource.getPhysicalId()) ? Optional.empty()
                : Optional.of(createdAt(resource, priorPipeName,
                        renameCleanup(resource).path("priorCreatedAtEpochMilli")));
    }

    @Override
    public void forgetOwedDelete(StackResource resource) {
        clearUpdate(resource);
    }

    private static boolean isThatOf(StackResource resource, Pipe pipe) {
        return pipe.getCreationTime() != null && Long.toString(pipe.getCreationTime().toEpochMilli())
                .equals(resource.getAttributes().get(CREATED_ATTR));
    }

    /** Leaves alone a pipe that was made under the name of one a rollback had left. */
    @Override
    public void delete(StackResource resource, String region) {
        Pipe pipe = resource.getAttributes().containsKey(CREATED_ATTR)
                ? pipeOnFile(resource.getPhysicalId(), region) : null;
        if (pipe != null && pipe.getCreationTime() != null && !isThatOf(resource, pipe)) {
            LOG.warnv("Left pipe {0} in place: the stack did not create it", resource.getPhysicalId());
            return;
        }
        delete(resource.getResourceType(), resource.getPhysicalId(), region);
    }

    /**
     * Puts the pipe back to the configuration the snapshot holds and spends the snapshot. Tags go
     * through the same reconciliation the update uses.
     *
     * <p>The snapshot holds the whole configuration, so a property the pipe did not carry is
     * cleared: restorePipe writes every property as the snapshot has it, and what the failed update
     * added does not survive the rollback.
     */
    private void restoreSnapshottedPipe(StackResource resource, JsonNode snapshot) {
        String region = JsonNodes.asText(snapshot.get("region"));
        String desiredState = snapshotText(snapshot, "desiredState");
        Pipe restored = pipesService.restorePipe(resource.getPhysicalId(),
                snapshotText(snapshot, "target"),
                snapshotText(snapshot, "roleArn"),
                snapshotText(snapshot, "description"),
                desiredState == null ? null : DesiredState.valueOf(desiredState),
                snapshotText(snapshot, "enrichment"),
                snapshotValue(snapshot, "sourceParameters"),
                snapshotValue(snapshot, "targetParameters"),
                snapshotValue(snapshot, "enrichmentParameters"),
                new PipeSettings(snapshotText(snapshot, "kmsKeyIdentifier"),
                        snapshotValue(snapshot, "logConfiguration")),
                region);
        Map<String, String> tags = new HashMap<>();
        snapshot.path("tags").properties().iterator().forEachRemaining(
                tag -> tags.put(tag.getKey(), JsonNodes.asText(tag.getValue())));
        reconcileTags(restored, tags, region);
        resource.getAttributes().remove(CfnRollback.PIPE_UPDATE_SNAPSHOT_ATTR);
    }

    /** A snapshotted property, or null when the pipe carried none. */
    private static JsonNode snapshotValue(JsonNode snapshot, String property) {
        JsonNode value = snapshot.get(property);
        return value == null || value.isNull() ? null : value;
    }

    private static String snapshotText(JsonNode snapshot, String property) {
        JsonNode value = snapshotValue(snapshot, property);
        return value == null ? null : JsonNodes.asText(value);
    }

    /**
     * Creates the pipe, and on a rename records the pipe the prior deploy left under the old name
     * so {@link #completeUpdate} deletes it once the stack update has committed. Nothing is deleted
     * here: the prior pipe outlives this call, which is what lets a rollback of a later resource
     * failure still find it.
     *
     * <p>A createPipe that throws therefore leaves the original intact, and the resource is marked
     * as already restored: rollback does not restore what was never deleted.
     */
    private Pipe createPipeAndRecordRenamedPrior(StackResource r, String name, String source,
                                                 String target, String roleArn, String description,
                                                 DesiredState desiredState, String enrichment,
                                                 JsonNode sourceParameters, JsonNode targetParameters,
                                                 JsonNode enrichmentParameters, PipeSettings settings,
                                                 Map<String, String> tags, String priorPhysicalId,
                                                 ProvisionContext ctx) {
        Pipe preservedPriorPipe = priorPhysicalId != null && !priorPhysicalId.equals(name)
                ? pipeOnFile(priorPhysicalId, ctx.region())
                : null;
        Pipe pipe;
        try {
            pipe = pipesService.createPipe(name, source, target, roleArn, description, desiredState,
                    enrichment, sourceParameters, targetParameters, enrichmentParameters, tags,
                    settings, ctx.region());
        } catch (RuntimeException failure) {
            if (preservedPriorPipe != null) {
                // The prior pipe is untouched: the rename records its deletion for the committed
                // update cleanup, which this failure means the stack never reaches.
                r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, "true");
            }
            throw failure;
        }
        if (preservedPriorPipe != null) {
            recordRenamedPriorPipe(r, priorPhysicalId, preservedPriorPipe, pipe, ctx.region());
        }
        return pipe;
    }

    /**
     * Records the pipe this rename displaced, with the region that addresses it, the attempt count
     * {@link #completeUpdate} carries across its retries, and the moment each of the two was
     * created, which is how {@link #rollbackUpdate} tells the pipe this run created from one that
     * already stood under the same name, and a later delete the displaced one from a pipe made since.
     */
    private void recordRenamedPriorPipe(StackResource r, String priorPhysicalId, Pipe prior, Pipe replacement,
                                        String region) {
        ObjectNode cleanup = objectMapper.createObjectNode();
        cleanup.put("priorPipeName", priorPhysicalId);
        cleanup.put("region", region);
        cleanup.put("cleanupAttempts", 0);
        cleanup.put("priorCreatedAtEpochMilli", epochMilli(prior));
        cleanup.put("replacementCreatedAtEpochMilli", epochMilli(replacement));
        r.getAttributes().put(CfnRollback.PIPE_RENAME_CLEANUP_ATTR, cleanup.toString());
    }

    private static long epochMilli(Pipe pipe) {
        return pipe.getCreationTime() == null ? -1 : pipe.getCreationTime().toEpochMilli();
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        if ("Retain".equals(resource.getUpdateReplacePolicy())) {
            return null;
        }
        JsonNode cleanup = renameCleanup(resource);
        return cleanup == null ? null : JsonNodes.asText(cleanup.path("priorPipeName"), null);
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        JsonNode cleanup = renameCleanup(resource);
        return cleanup != null && JsonNodes.asText(cleanup.path("priorPipeName"), null) != null;
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.PIPE_RENAME_CLEANUP_ATTR);
    }

    /**
     * Deletes the pipe the rename displaced, one attempt per call, now that the stack update has
     * committed. The attempt count and the last failure are written back onto the resource, so the
     * caller's retries pick up where this one left off.
     */
    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        JsonNode cleanup = renameCleanup(resource);
        if (cleanup == null) {
            return UpdateCleanupResult.notApplicable();
        }
        String priorPipeName = JsonNodes.asText(cleanup.path("priorPipeName"), null);
        String region = JsonNodes.asText(cleanup.path("region"), null);
        if (priorPipeName == null || priorPipeName.equals(resource.getPhysicalId())) {
            return new UpdateCleanupResult(true, true, priorPipeName, 0, null);
        }
        if ("Retain".equals(resource.getUpdateReplacePolicy())) {
            return new UpdateCleanupResult(true, true, priorPipeName, 0, null);
        }

        int attempts = JsonNodes.asInt(cleanup.path("cleanupAttempts"), 0);
        String failureReason = JsonNodes.asText(cleanup.path("cleanupFailureReason"), null);
        if (attempts >= 3) {
            return new UpdateCleanupResult(true, false, priorPipeName, attempts, failureReason);
        }
        try {
            if (pipeOnFile(priorPipeName, region) != null) {
                pipesService.deletePipe(priorPipeName, region);
            }
            return new UpdateCleanupResult(true, true, priorPipeName, attempts, null);
        } catch (RuntimeException deleteFailure) {
            attempts++;
            ((ObjectNode) cleanup).put("cleanupAttempts", attempts);
            ((ObjectNode) cleanup).put("cleanupFailureReason", deleteFailure.getMessage());
            resource.getAttributes().put(CfnRollback.PIPE_RENAME_CLEANUP_ATTR, cleanup.toString());
            return new UpdateCleanupResult(
                    true, false, priorPipeName, attempts, deleteFailure.getMessage());
        }
    }

    /** The rename cleanup recorded on this resource, or null when no rename displaced a pipe. */
    private JsonNode renameCleanup(StackResource resource) {
        String rawCleanup = resource.getAttributes().get(CfnRollback.PIPE_RENAME_CLEANUP_ATTR);
        if (rawCleanup == null) {
            return null;
        }
        try {
            return objectMapper.readTree(rawCleanup);
        } catch (JacksonException unreadableCleanup) {
            throw new IllegalStateException("Could not read the pipe rename cleanup for "
                    + resource.getLogicalId(), unreadableCleanup);
        }
    }

    /**
     * The pipe on file under this name, or null when it is not there. Only the not-found error
     * yields null: any other failure reaches the user as itself, instead of sending the caller into
     * the create arm to report ConflictException over an unrelated fault.
     */
    private Pipe pipeOnFile(String name, String region) {
        try {
            return pipesService.describePipe(name, region);
        } catch (AwsException lookupFailure) {
            if (!"NotFoundException".equals(lookupFailure.getErrorCode())
                    && lookupFailure.getHttpStatus() != 404) {
                throw lookupFailure;
            }
            // Expected when the pipe was deleted out of band since the prior deploy, and on the
            // rename arm when the prior pipe is already gone; both fall back to a plain create.
            LOG.debugv(lookupFailure, "No pipe {0} found on file", name);
            return null;
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        pipesService.deletePipe(physicalId, region);
    }

    /**
     * KmsKeyIdentifier and LogConfiguration, which UpdatePipe treats unlike the rest. A KmsKeyIdentifier
     * the previous template declared and this one dropped goes out as the empty string, the value
     * UpdatePipe documents for putting a pipe back on the AWS owned key. A dropped LogConfiguration is left
     * as the pipe holds it: the UpdatePipe reference says a given one replaces the whole of the old, and
     * names no way to remove it.
     */
    private PipeSettings settings(JsonNode props, ProvisionContext ctx) {
        String kmsKeyIdentifier = ctx.resolveOptional(props, "KmsKeyIdentifier");
        if (kmsKeyIdentifier == null && ctx.previouslyDeclared("KmsKeyIdentifier")) {
            kmsKeyIdentifier = "";
        }
        return new PipeSettings(kmsKeyIdentifier, resolvedObject(props, "LogConfiguration", ctx));
    }

    private JsonNode resolvedObject(JsonNode props, String name, ProvisionContext ctx) {
        if (props == null || !props.has(name) || props.get(name).isNull()) {
            return null;
        }
        return ctx.engine().resolveNode(props.get(name));
    }

    /**
     * UpdatePipe carries no Tags (only CreatePipe does), so on the update path the template's tags
     * are driven to their desired state through TagResource and UntagResource, keyed by the pipe's
     * ARN. A key the template dropped is untagged rather than left over.
     */
    private void reconcileTags(Pipe pipe, Map<String, String> desired, String region) {
        List<String> stale = ProvisionContext.staleTagKeys(
                pipesService.listTags(region, pipe.getArn()), desired);
        if (!stale.isEmpty()) {
            pipesService.untagResource(region, pipe.getArn(), stale);
        }
        if (!desired.isEmpty()) {
            pipesService.tagResource(region, pipe.getArn(), desired);
        }
    }
}
