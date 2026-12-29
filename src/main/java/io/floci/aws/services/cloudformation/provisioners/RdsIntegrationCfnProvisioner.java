package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.integration.RdsIntegrationService;
import io.floci.aws.services.rds.integration.RdsIntegrationService.CreateRequest;
import io.floci.aws.services.rds.model.Integration;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Provisions {@code AWS::RDS::Integration} through the RDS integration service. {@code Ref} is the integration's ARN,
 * so a new {@code IntegrationName} renames it, while another source, target, key or encryption context makes a new
 * integration. ModifyIntegration cannot unset the name, the data filter or the description, so each stays when the
 * template drops it.
 */
@ApplicationScoped
public class RdsIntegrationCfnProvisioner extends RdsCfnLifecycle implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::RDS::Integration";
    private static final int NAME_MAX_LENGTH = 63;
    private static final DateTimeFormatter CREATE_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSSXXX").withZone(ZoneOffset.UTC);

    private final RdsService rds;
    private final RdsIntegrationService integrations;

    @Inject
    public RdsIntegrationCfnProvisioner(RdsService rds, RdsIntegrationService integrations) {
        this.rds = rds;
        this.integrations = integrations;
    }

    @Override
    RdsService rds() {
        return rds;
    }

    @Override
    String type() {
        return TYPE;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        begin(r, ctx);
        // Resolved before anything changes, so a template that cannot be read changes nothing.
        String region = ctx.region();
        String source = required(ctx, props, "SourceArn");
        String target = required(ctx, props, "TargetArn");
        String name = declared(ctx, props, "IntegrationName");
        String dataFilter = declared(ctx, props, "DataFilter");
        String description = declared(ctx, props, "Description");
        String key = declared(ctx, props, "KMSKeyId");
        Map<String, String> encryptionContext = encryptionContext(props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        boolean stub = isStub(r, ctx);
        if (ctx.isUpdate() && !stub && !ctx.changes(TYPE, props).requiresReplacement()) {
            String arn = ctx.priorPhysicalId();
            Integration before = integrations.describeIntegrations(arn, Map.of(), region).getFirst();
            String newName = changed(before.getIntegrationName(), name);
            String newFilter = changed(before.getDataFilter(), dataFilter);
            String newDescription = changed(before.getDescription(), description);
            updateInPlace(r, ctx, arn, arn, new HashMap<>(before.getTags()), tags, () -> {
                // Only an active integration can be modified, and one that loads a database can still be tagged.
                if (newName != null || newFilter != null || newDescription != null) {
                    integrations.modifyIntegration(arn, newName, newFilter, newDescription, region);
                }
            });
        } else {
            create(r, ctx, stub, () -> {
                Integration created = integrations.createIntegration(new CreateRequest(
                        name != null ? name : generated(r, ctx),
                        source, target, key, encryptionContext, tags, dataFilter, description), region);
                r.setPhysicalId(created.getIntegrationArn());
                r.getAttributes().put("IntegrationArn", created.getIntegrationArn());
                r.getAttributes().put("CreateTime", CREATE_TIME.format(created.getCreateTime()));
            });
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        // replacement-policy.tsv gives this type to the engine, which records a replacement once this returns.
    }

    /** The name takes no two hyphens in a row, which a stack's name and a shortened one may have. */
    private static String generated(StackResource r, ProvisionContext ctx) {
        return ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX_LENGTH, false,
                name -> name.replaceAll("-{2,}", "-"));
    }

    private static String declared(ProvisionContext ctx, JsonNode props, String name) {
        String value = ctx.resolveOptional(props, name);
        return value == null || value.isBlank() ? null : value;
    }

    /** {@code desired} when the template declares it and the integration has another value, otherwise null. */
    private static String changed(String current, String desired) {
        return desired == null || desired.equals(current) ? null : desired;
    }

    private static Map<String, String> encryptionContext(JsonNode props, ProvisionContext ctx) {
        Map<String, String> encryptionContext = new LinkedHashMap<>();
        if (props.hasNonNull("AdditionalEncryptionContext")) {
            ctx.engine().resolveNode(props.get("AdditionalEncryptionContext")).properties()
                    .forEach(entry -> encryptionContext.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        }
        return encryptionContext;
    }

    @Override
    void recordSettings(String arn, String region, ObjectNode snapshot) {
        Integration held = integrations.describeIntegrations(arn, Map.of(), region).getFirst();
        snapshot.put("integrationName", held.getIntegrationName()).put("dataFilter", held.getDataFilter())
                .put("description", held.getDescription());
    }

    @Override
    String restoreSettings(String arn, String region, JsonNode snapshot) {
        return integrations.replaceIntegrationSettings(arn, CfnRollback.snapshotText(snapshot, "integrationName"),
                CfnRollback.snapshotText(snapshot, "dataFilter"), CfnRollback.snapshotText(snapshot, "description"),
                region).getIntegrationArn();
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("integration", physicalId, () -> integrations.deleteIntegration(physicalId, region),
                "IntegrationNotFoundFault");
    }
}
