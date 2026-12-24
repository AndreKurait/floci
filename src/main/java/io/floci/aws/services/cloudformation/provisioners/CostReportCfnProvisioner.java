package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.bcmdataexports.BcmDataExportsJsonHandler;
import io.floci.aws.services.bcmdataexports.BcmDataExportsService;
import io.floci.aws.services.bcmdataexports.model.Export;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cur.CurJsonHandler;
import io.floci.aws.services.cur.CurService;
import io.floci.aws.services.cur.model.ReportDefinition;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::CUR::ReportDefinition}, whose physical ID is the report's name, and
 * {@code AWS::BCMDataExports::Export}, whose is its ARN. An update sends the whole definition, as the APIs take it.
 */
@ApplicationScoped
public class CostReportCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String REPORT = "AWS::CUR::ReportDefinition";
    private static final String EXPORT = "AWS::BCMDataExports::Export";

    private final CurJsonHandler curApi;
    private final CurService cur;
    private final BcmDataExportsJsonHandler exportsApi;
    private final BcmDataExportsService exports;

    @Inject
    public CostReportCfnProvisioner(CurJsonHandler curApi, CurService cur, BcmDataExportsJsonHandler exportsApi,
                                    BcmDataExportsService exports) {
        this.curApi = curApi;
        this.cur = cur;
        this.exportsApi = exportsApi;
        this.exports = exports;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(REPORT, EXPORT);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub
                || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        switch (r.getResourceType()) {
            case REPORT -> report(r, values, tags, creates, ctx);
            case EXPORT -> export(r, values, tags, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void report(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                        ProvisionContext ctx) {
        String name = text(values, "ReportName");
        ObjectNode definition = take(values, "ReportName", "TimeUnit", "Format", "Compression",
                "AdditionalSchemaElements", "S3Bucket", "S3Prefix", "S3Region", "AdditionalArtifacts",
                "RefreshClosedReports", "ReportVersioning", "BillingViewArn");
        if (!definition.has("AdditionalSchemaElements")) {
            definition.putArray("AdditionalSchemaElements");
        }
        ObjectNode request = MAPPER.createObjectNode();
        request.set("ReportDefinition", definition);
        if (creates) {
            list(request, "Tags", tags);
            create(REPORT, name, "DuplicateReportNameException",
                    () -> curApi.handle("PutReportDefinition", request, ctx.region()));
            r.setPhysicalId(name);
        } else {
            request.put("ReportName", name);
            change(r, name, tags, ctx, () -> curApi.handle("ModifyReportDefinition", request, ctx.region()));
        }
    }

    private void export(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                        ProvisionContext ctx) {
        ObjectNode request = take(values, "Export");
        if (creates) {
            list(request, "ResourceTags", tags);
            // What the request needs beside its own action, which the create of any export was asked for already: an
            // export of a Cost and Usage Report table needs cur:PutReportDefinition too.
            ctx.requireUpdateCall(r, "bcm-data-exports:CreateExport", request);
            JsonNode made = (JsonNode) exportsApi.handle("CreateExport", request, ctx.region()).getEntity();
            r.setPhysicalId(text(made, "ExportArn"));
        } else {
            String arn = r.getPhysicalId();
            request.put("ExportArn", arn);
            // The update handler's permissions name no action of CUR, which an update of the same exports needs too.
            ctx.requireUpdateCall(r, "bcm-data-exports:UpdateExport", request);
            change(r, arn, tags, ctx, () -> exportsApi.handle("UpdateExport", request, ctx.region()));
        }
        r.getAttributes().put("ExportArn", r.getPhysicalId());
        r.getAttributes().put("Export.ExportArn", r.getPhysicalId());
    }

    private static void list(ObjectNode request, String member, Map<String, String> tags) {
        if (!tags.isEmpty()) {
            tags.forEach((key, value) -> request.withArray(member).addObject().put("Key", key).put("Value", value));
        }
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return REPORT.equals(resourceType) ? cur.reportDefinition(physicalId, region) : exports.getExport(physicalId);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (REPORT.equals(resourceType)) {
            cur.modifyReportDefinition(physicalId, MAPPER.convertValue(held, ReportDefinition.class), region);
        } else {
            exports.putBack(physicalId, MAPPER.convertValue(held, Export.class));
        }
    }

    private static boolean isExport(String named) {
        return AwsArnUtils.isArn(named);
    }

    @Override
    Map<String, String> heldTags(String named, String region) {
        Map<String, String> tags = isExport(named) ? exports.getExport(named).getResourceTags()
                : cur.listTags(named, region);
        return tags == null ? new LinkedHashMap<>() : new LinkedHashMap<>(tags);
    }

    @Override
    void tag(String named, Map<String, String> tags, String region) {
        if (isExport(named)) {
            Map<String, String> all = heldTags(named, region);
            all.putAll(tags);
            exports.replaceTags(named, all);
        } else {
            cur.tagResource(named, tags, region);
        }
    }

    @Override
    void untag(String named, List<String> keys, String region) {
        if (isExport(named)) {
            Map<String, String> left = heldTags(named, region);
            keys.forEach(left::remove);
            exports.replaceTags(named, left);
        } else {
            cur.untagResource(named, keys, region);
        }
    }

    /** Both APIs take the delete of what is gone already. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (REPORT.equals(resourceType)) {
            cur.deleteReportDefinition(physicalId, region);
        } else {
            exports.deleteExport(physicalId);
        }
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
