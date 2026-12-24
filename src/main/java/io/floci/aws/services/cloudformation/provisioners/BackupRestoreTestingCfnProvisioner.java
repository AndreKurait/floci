package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.backup.BackupRestoreTestingService;
import io.floci.aws.services.backup.BackupRestoreTestingService.PlanSettings;
import io.floci.aws.services.backup.BackupRestoreTestingService.SelectionSettings;
import io.floci.aws.services.backup.model.ProtectedResourceConditions;
import io.floci.aws.services.backup.model.RecoveryPointSelection;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions the restore testing plans of AWS Backup and their selections. A selection's physical ID is its identifier:
 * the names of the plan and of the selection, {@code plan|selection}. A property the template drops keeps its value,
 * as a member left out of the update request does.
 */
@ApplicationScoped
public class BackupRestoreTestingCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String PLAN = "AWS::Backup::RestoreTestingPlan";
    private static final String SELECTION = "AWS::Backup::RestoreTestingSelection";
    private static final String TAKEN = "AlreadyExistsException";

    private final BackupRestoreTestingService restoreTesting;

    @Inject
    public BackupRestoreTestingCfnProvisioner(BackupRestoreTestingService restoreTesting) {
        this.restoreTesting = restoreTesting;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(PLAN, SELECTION);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        switch (r.getResourceType()) {
            case PLAN -> {
                Map<String, String> tags = ctx.resolveTags(props, "Tags");
                plan(r, values, tags, creates, !ctx.leavesAllBut(PLAN, props, "Tags"), ctx);
                settle(r, tags, digest);
            }
            case SELECTION -> {
                selection(r, values, creates, ctx);
                settle(r, Map.of(), digest);
            }
            default -> throw new IllegalArgumentException("Unexpected resource type " + r.getResourceType());
        }
    }

    private void plan(StackResource r, JsonNode values, Map<String, String> tags, boolean creates, boolean rewrites,
                      ProvisionContext ctx) {
        String region = ctx.region();
        PlanSettings settings = planSettings(values);
        if (creates) {
            String name = text(values, "RestoreTestingPlanName");
            create(PLAN, name, TAKEN, () -> r.setPhysicalId(
                    restoreTesting.createPlan(name, settings, tags, null, region).getRestoreTestingPlanName()));
        } else {
            String arn = restoreTesting.getPlan(r.getPhysicalId(), region).getRestoreTestingPlanArn();
            change(r, arn, tags, ctx, () -> {
                if (rewrites) {
                    restoreTesting.updatePlan(r.getPhysicalId(), settings, region);
                }
            });
        }
        r.getAttributes().put("RestoreTestingPlanArn",
                restoreTesting.getPlan(r.getPhysicalId(), region).getRestoreTestingPlanArn());
    }

    private void selection(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        SelectionSettings settings = selectionSettings(values);
        if (creates) {
            String plan = text(values, "RestoreTestingPlanName");
            String name = text(values, "RestoreTestingSelectionName");
            create(SELECTION, plan + "|" + name, TAKEN, () -> {
                restoreTesting.createSelection(plan, name, text(values, "ProtectedResourceType"), settings, null,
                        ctx.region());
                r.setPhysicalId(plan + "|" + name);
            });
        } else {
            change(r, null, Map.of(), ctx, () -> restoreTesting.updateSelection(planOf(r.getPhysicalId()),
                    nameOf(r.getPhysicalId()), settings, ctx.region()));
        }
    }

    private static PlanSettings planSettings(JsonNode values) {
        return new PlanSettings(values.hasNonNull("RecoveryPointSelection")
                ? MAPPER.convertValue(values.get("RecoveryPointSelection"), RecoveryPointSelection.class) : null,
                text(values, "ScheduleExpression"), text(values, "ScheduleExpressionTimezone"),
                number(values, "StartWindowHours"));
    }

    private static SelectionSettings selectionSettings(JsonNode values) {
        return new SelectionSettings(text(values, "IamRoleArn"), texts(values, "ProtectedResourceArns"),
                values.hasNonNull("ProtectedResourceConditions") ? MAPPER.convertValue(
                        values.get("ProtectedResourceConditions"), ProtectedResourceConditions.class) : null,
                values.hasNonNull("RestoreMetadataOverrides") ? MAPPER.convertValue(
                        values.get("RestoreMetadataOverrides"), new TypeReference<Map<String, String>>() {}) : null,
                number(values, "ValidationWindowHours"));
    }

    private static String planOf(String physicalId) {
        return physicalId.substring(0, physicalId.indexOf('|'));
    }

    private static String nameOf(String physicalId) {
        return physicalId.substring(physicalId.indexOf('|') + 1);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            if (PLAN.equals(resourceType)) {
                restoreTesting.deletePlan(physicalId, region);
            } else {
                restoreTesting.deleteSelection(planOf(physicalId), nameOf(physicalId), region);
            }
        }, "ResourceNotFoundException");
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return PLAN.equals(resourceType) ? restoreTesting.getPlan(physicalId, region)
                : restoreTesting.getSelection(planOf(physicalId), nameOf(physicalId), region);
    }

    /** The stored plan and selection have the property names of the template. */
    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (PLAN.equals(resourceType)) {
            restoreTesting.updatePlan(physicalId, planSettings(held), region);
        } else {
            restoreTesting.updateSelection(planOf(physicalId), nameOf(physicalId), selectionSettings(held), region);
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return restoreTesting.listTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        restoreTesting.tagResource(arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        restoreTesting.untagResource(arn, keys);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
