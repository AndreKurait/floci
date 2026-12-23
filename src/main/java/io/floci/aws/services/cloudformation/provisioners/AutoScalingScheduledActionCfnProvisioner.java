package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.autoscaling.AutoScalingService;
import io.floci.aws.services.autoscaling.model.ScheduledAction;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Set;

/**
 * Provisions {@code AWS::AutoScaling::ScheduledAction}. {@code Ref} is the action's name, always a generated one.
 * CloudFormation's primary identifier is {@code <name>|<group>}, which the delete takes too.
 */
@ApplicationScoped
public class AutoScalingScheduledActionCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::AutoScaling::ScheduledAction";
    private static final String SNAPSHOT_ATTR = "__FlociScheduledActionUpdateSnapshot";
    private static final int NAME_MAX = 255;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final AutoScalingService autoScaling;

    @Inject
    public AutoScalingScheduledActionCfnProvisioner(AutoScalingService autoScaling) {
        this.autoScaling = autoScaling;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        r.getAttributes().remove(SNAPSHOT_ATTR);
        boolean update = ctx.isUpdate() && !ctx.changes(TYPE, props).requiresReplacement()
                && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        String group = ctx.resolveOptional(props, "AutoScalingGroupName");
        Integer minSize = ctx.resolveOptionalInt(props, "MinSize");
        Integer maxSize = ctx.resolveOptionalInt(props, "MaxSize");
        Integer desiredCapacity = ctx.resolveOptionalInt(props, "DesiredCapacity");
        if (group == null || group.isBlank()) {
            throw invalid("AutoScalingGroupName is required.");
        }
        if (minSize == null && maxSize == null && desiredCapacity == null) {
            throw invalid("At least one of MinSize, MaxSize and DesiredCapacity is required.");
        }
        String name = update ? ctx.priorPhysicalId() : ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX, false);
        ScheduledAction held = update ? held(ctx.region(), group, name) : new ScheduledAction();
        // The put below changes the stored action itself.
        String snapshot = MAPPER.writeValueAsString(held);

        // PutScheduledUpdateGroupAction replaces the whole action, so what the template doesn't have is sent as it was.
        String timeZone = ctx.resolveOptional(props, "TimeZone");
        String recurrence = ctx.resolveOptional(props, "Recurrence");
        Instant startTime = time("StartTime", ctx.resolveOptional(props, "StartTime"));
        Instant endTime = time("EndTime", ctx.resolveOptional(props, "EndTime"));
        put(ctx.region(), group, name,
                startTime == null ? held.getStartTime() : startTime,
                endTime == null ? held.getEndTime() : endTime,
                recurrence == null ? held.getRecurrence() : recurrence,
                timeZone == null && !ctx.previouslyDeclared("TimeZone") ? held.getTimeZone() : timeZone,
                minSize == null ? held.getMinSize() : minSize,
                maxSize == null ? held.getMaxSize() : maxSize,
                desiredCapacity == null ? held.getDesiredCapacity() : desiredCapacity);
        if (update) {
            r.getAttributes().put(SNAPSHOT_ATTR, snapshot);
        }
        r.setPhysicalId(name);
        r.getAttributes().put("ScheduledActionName", name);
    }

    private ScheduledAction held(String region, String group, String name) {
        return autoScaling.describeScheduledActions(region, group, List.of(name)).stream().findFirst()
                .orElseThrow(() -> invalid("Scheduled action " + name + " of " + group + " not found."));
    }

    private void put(String region, String group, String name, Instant startTime, Instant endTime, String recurrence,
                     String timeZone, Integer minSize, Integer maxSize, Integer desiredCapacity) {
        autoScaling.putScheduledUpdateGroupAction(region, group, name, startTime, endTime, recurrence, timeZone,
                minSize, maxSize, desiredCapacity);
    }

    private static Instant time(String property, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            throw invalid(property + " '" + value + "' is not a valid ISO 8601 timestamp.");
        }
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationError", message, 400);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        int separator = physicalId.indexOf('|');
        String name = separator < 0 ? physicalId : physicalId.substring(0, separator);
        String group = separator < 0 ? null : physicalId.substring(separator + 1);
        for (ScheduledAction action : autoScaling.describeScheduledActions(region, group, List.of(name))) {
            autoScaling.deleteScheduledAction(region, action.getAutoScalingGroupName(), name);
        }
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot != null) {
            ScheduledAction earlier = MAPPER.treeToValue(snapshot, ScheduledAction.class);
            put(earlier.getRegion(), earlier.getAutoScalingGroupName(), earlier.getScheduledActionName(),
                    earlier.getStartTime(), earlier.getEndTime(), earlier.getRecurrence(), earlier.getTimeZone(),
                    earlier.getMinSize(), earlier.getMaxSize(), earlier.getDesiredCapacity());
            resource.getAttributes().remove(SNAPSHOT_ATTR);
        }
        return true;
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT_ATTR);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }
}
