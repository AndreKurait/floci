package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.backup.BackupAuditService;
import io.floci.aws.services.backup.BackupService;
import io.floci.aws.services.backup.model.BackupPlan;
import io.floci.aws.services.backup.model.BackupSelection;
import io.floci.aws.services.backup.model.Framework;
import io.floci.aws.services.backup.model.FrameworkControl;
import io.floci.aws.services.backup.model.ReportDeliveryChannel;
import io.floci.aws.services.backup.model.ReportPlan;
import io.floci.aws.services.backup.model.ReportSetting;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Provisions backup plans and their selections, and the frameworks and report plans of Backup Audit Manager. */
@ApplicationScoped
public class BackupPlanCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String PLAN = "AWS::Backup::BackupPlan";
    private static final String SELECTION = "AWS::Backup::BackupSelection";
    private static final String FRAMEWORK = "AWS::Backup::Framework";
    private static final String REPORT_PLAN = "AWS::Backup::ReportPlan";
    private static final int NAME_MAX = 256;

    private final BackupService backup;
    private final BackupAuditService audit;

    @Inject
    public BackupPlanCfnProvisioner(BackupService backup, BackupAuditService audit) {
        this.backup = backup;
        this.audit = audit;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(PLAN, SELECTION, FRAMEWORK, REPORT_PLAN);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = switch (r.getResourceType()) {
            case PLAN -> ctx.resolveTags(props, "BackupPlanTags");
            case FRAMEWORK -> ctx.resolveTags(props, "FrameworkTags");
            case REPORT_PLAN -> ctx.resolveTags(props, "ReportPlanTags");
            default -> Map.of();
        };
        switch (r.getResourceType()) {
            case PLAN -> plan(r, values, tags, creates, ctx);
            case SELECTION -> selection(r, values, creates);
            case FRAMEWORK -> framework(r, values, tags, creates, ctx);
            case REPORT_PLAN -> reportPlan(r, values, tags, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void plan(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                      ProvisionContext ctx) {
        ObjectNode definition = structure(values, "BackupPlan");
        rename(definition, "BackupPlanRule", "Rules");
        definition.path("Rules").forEach(rule ->
                rename((ObjectNode) rule, "TargetBackupVault", "TargetBackupVaultName"));
        BackupPlan requested = MAPPER.convertValue(definition, BackupPlan.class);
        if (creates) {
            requested.setTags(tags);
            r.setPhysicalId(backup.createBackupPlan(requested, ctx.region()).getBackupPlanId());
        } else {
            String arn = backup.getBackupPlan(r.getPhysicalId()).getBackupPlanArn();
            change(r, arn, tags, ctx, () -> backup.updateBackupPlan(r.getPhysicalId(), requested));
        }
        BackupPlan plan = backup.getBackupPlan(r.getPhysicalId());
        r.getAttributes().put("BackupPlanId", plan.getBackupPlanId());
        r.getAttributes().put("BackupPlanArn", plan.getBackupPlanArn());
        r.getAttributes().put("VersionId", plan.getVersionId());
    }

    /** Every property of a selection is create-only, so an update that keeps it has nothing to change. */
    private void selection(StackResource r, JsonNode values, boolean creates) {
        if (creates) {
            BackupSelection requested = MAPPER.convertValue(structure(values, "BackupSelection"),
                    BackupSelection.class);
            r.setPhysicalId(backup.createBackupSelection(text(values, "BackupPlanId"), requested).getSelectionId());
        }
        BackupSelection selection = backup.getBackupSelection(r.getPhysicalId());
        r.getAttributes().put("Id", selection.getSelectionId());
        r.getAttributes().put("SelectionId", selection.getSelectionId());
        r.getAttributes().put("BackupPlanId", selection.getBackupPlanId());
    }

    private void framework(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                           ProvisionContext ctx) {
        String description = text(values, "FrameworkDescription");
        List<FrameworkControl> controls = controls(values.path("FrameworkControls"));
        if (creates) {
            String name = name(text(values, "FrameworkName"), r, ctx);
            create(FRAMEWORK, name, "AlreadyExistsException", () -> r.setPhysicalId(audit.createFramework(name,
                    description, controls, tags, null, ctx.region()).getFrameworkArn()));
        } else {
            String name = audit.frameworkOf(r.getPhysicalId()).getFrameworkName();
            change(r, r.getPhysicalId(), tags, ctx,
                    () -> audit.updateFramework(name, description, controls, ctx.region()));
        }
        Framework framework = audit.frameworkOf(r.getPhysicalId());
        r.getAttributes().put("FrameworkArn", framework.getFrameworkArn());
        r.getAttributes().put("CreationTime", Instant.ofEpochMilli(framework.getCreationTimeMillis()).toString());
        r.getAttributes().put("FrameworkStatus", "ACTIVE");
        r.getAttributes().put("DeploymentStatus", "COMPLETED");
    }

    /** The controls as the API takes them: parameters as a list even when there are none, a scope's tags as a map. */
    private static List<FrameworkControl> controls(JsonNode declared) {
        List<FrameworkControl> controls = new ArrayList<>();
        for (JsonNode element : declared) {
            ObjectNode control = (ObjectNode) element.deepCopy();
            if (!control.hasNonNull("ControlInputParameters")) {
                control.putArray("ControlInputParameters");
            }
            if (control.path("ControlScope") instanceof ObjectNode scope
                    && scope.path("Tags") instanceof ArrayNode list) {
                ObjectNode tags = scope.putObject("Tags");
                list.forEach(tag -> tags.set(text(tag, "Key"), tag.path("Value")));
            }
            controls.add(MAPPER.convertValue(control, FrameworkControl.class));
        }
        return controls;
    }

    private void reportPlan(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                            ProvisionContext ctx) {
        String description = text(values, "ReportPlanDescription");
        ReportDeliveryChannel channel = MAPPER.convertValue(structure(values, "ReportDeliveryChannel"),
                ReportDeliveryChannel.class);
        ReportSetting setting = MAPPER.convertValue(structure(values, "ReportSetting"), ReportSetting.class);
        if (creates) {
            String name = name(text(values, "ReportPlanName"), r, ctx);
            create(REPORT_PLAN, name, "AlreadyExistsException", () -> r.setPhysicalId(audit.createReportPlan(name,
                    description, channel, setting, tags, null, ctx.region()).getReportPlanArn()));
        } else {
            String name = audit.reportPlanOf(r.getPhysicalId()).getReportPlanName();
            change(r, r.getPhysicalId(), tags, ctx,
                    () -> audit.updateReportPlan(name, description, channel, setting, ctx.region()));
        }
        r.getAttributes().put("ReportPlanArn", r.getPhysicalId());
    }

    /** A framework or report plan name has no hyphens, which a generated name does. */
    private static String name(String declared, StackResource r, ProvisionContext ctx) {
        return declared != null ? declared
                : ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX, false, name -> name.replace('-', '_'));
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return switch (resourceType) {
            case PLAN -> backup.getBackupPlan(physicalId);
            case FRAMEWORK -> audit.frameworkOf(physicalId);
            default -> audit.reportPlanOf(physicalId);
        };
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        switch (resourceType) {
            case PLAN -> backup.updateBackupPlan(physicalId, MAPPER.convertValue(held, BackupPlan.class));
            case FRAMEWORK -> audit.restoreSettings(MAPPER.convertValue(held, Framework.class));
            default -> audit.restoreSettings(MAPPER.convertValue(held, ReportPlan.class));
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return isPlan(arn) ? backup.listTags(arn) : audit.listTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        if (isPlan(arn)) {
            backup.tagResource(arn, tags);
        } else {
            audit.tagResource(arn, tags);
        }
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        if (isPlan(arn)) {
            backup.untagResource(arn, keys);
        } else {
            audit.untagResource(arn, keys);
        }
    }

    private static boolean isPlan(String arn) {
        return AwsArnUtils.isArnFor(arn, "backup", "backup-plan");
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case PLAN -> backup.deleteBackupPlan(physicalId);
                case SELECTION -> backup.deleteBackupSelection(
                        backup.getBackupSelection(physicalId).getBackupPlanId(), physicalId);
                case FRAMEWORK -> audit.deleteFramework(audit.frameworkOf(physicalId).getFrameworkName(), region);
                default -> audit.deleteReportPlan(audit.reportPlanOf(physicalId).getReportPlanName(), region);
            }
        }, "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
