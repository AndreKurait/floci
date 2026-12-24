package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.codebuild.CodeBuildService;
import io.floci.aws.services.codebuild.model.ReportGroup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Provisions CodeBuild report groups and the credentials that CodeBuild signs in to a source provider with. */
@ApplicationScoped
public class CodeBuildReportGroupCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String REPORT_GROUP = "AWS::CodeBuild::ReportGroup";
    private static final String SOURCE_CREDENTIAL = "AWS::CodeBuild::SourceCredential";
    private static final int NAME_MAX = 128;
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {};

    private final CodeBuildService codeBuild;
    private final RegionResolver regionResolver;

    @Inject
    public CodeBuildReportGroupCfnProvisioner(CodeBuildService codeBuild, RegionResolver regionResolver) {
        this.codeBuild = codeBuild;
        this.regionResolver = regionResolver;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(REPORT_GROUP, SOURCE_CREDENTIAL);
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
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        switch (r.getResourceType()) {
            case REPORT_GROUP -> reportGroup(r, values, tags, creates, ctx);
            case SOURCE_CREDENTIAL -> sourceCredential(r, values, creates, ctx.region());
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        r.getAttributes().put("Arn", r.getPhysicalId());
        settle(r, tags, digest);
    }

    private void reportGroup(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                             ProvisionContext ctx) {
        String region = ctx.region();
        Map<String, Object> export = MAPPER.convertValue(ApiShapeConverter.convert(structure(values, "ExportConfig"),
                ApiShapeConverter.OMIT_NULL_PROPERTIES), OBJECT);
        if (creates) {
            String declared = text(values, "Name");
            String name = declared != null ? declared : ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX, false);
            create(REPORT_GROUP, name, "ResourceAlreadyExistsException", () -> r.setPhysicalId(codeBuild
                    .createReportGroup(region, account(), name, text(values, "Type"), export, listed(tags)).getArn()));
        } else {
            String arn = r.getPhysicalId();
            change(r, arn, tags, ctx, () -> codeBuild.updateReportGroup(region, arn, export, null));
        }
    }

    /**
     * CodeBuild has one credential for a provider and a kind of sign-in, so a new one never takes the place of one the
     * stack did not make, and another kind of sign-in is another credential.
     */
    private void sourceCredential(StackResource r, JsonNode values, boolean creates, String region) {
        String server = text(values, "ServerType");
        String kind = text(values, "AuthType");
        boolean own = !creates && codeBuild.listSourceCredentials(region).stream()
                .anyMatch(held -> held.getArn().equals(r.getPhysicalId()) && held.getAuthType().equals(kind));
        create(SOURCE_CREDENTIAL, server + "/" + kind, "ResourceAlreadyExistsException",
                () -> r.setPhysicalId(codeBuild.importSourceCredentials(region, account(), text(values, "Token"),
                        server, kind, own).getArn()));
    }

    private String account() {
        return regionResolver.getAccountId();
    }

    private static List<Map<String, String>> listed(Map<String, String> tags) {
        return tags.entrySet().stream().map(tag -> Map.of("key", tag.getKey(), "value", tag.getValue())).toList();
    }

    private ReportGroup find(String arn, String region) {
        return codeBuild.batchGetReportGroups(region, List.of(arn)).stream().findFirst()
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Report group not found: " + arn,
                        400));
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            if (REPORT_GROUP.equals(resourceType)) {
                codeBuild.deleteReportGroup(region, physicalId);
            } else {
                codeBuild.deleteSourceCredentials(region, physicalId);
            }
        }, "ResourceNotFoundException");
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return find(physicalId, region);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        codeBuild.updateReportGroup(region, physicalId, MAPPER.convertValue(held.path("exportConfig"), OBJECT), null);
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        Map<String, String> tags = new LinkedHashMap<>();
        List<Map<String, String>> held = find(arn, region).getTags();
        if (held != null) {
            held.forEach(tag -> tags.put(tag.get("key"), tag.get("value")));
        }
        return tags;
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        Map<String, String> all = heldTags(arn, region);
        all.putAll(tags);
        codeBuild.updateReportGroup(region, arn, null, listed(all));
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        Map<String, String> rest = heldTags(arn, region);
        keys.forEach(rest::remove);
        codeBuild.updateReportGroup(region, arn, null, listed(rest));
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
