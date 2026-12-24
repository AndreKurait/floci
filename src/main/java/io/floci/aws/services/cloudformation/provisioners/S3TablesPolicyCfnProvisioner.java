package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.s3tables.S3TablesService;
import io.floci.aws.services.s3tables.model.S3Table;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::S3Tables::TablePolicy} and {@code AWS::S3Tables::TableBucketPolicy}. {@code Ref} is the ARN of
 * the table or the table bucket. A policy it already has is not replaced: the create fails.
 */
@ApplicationScoped
public class S3TablesPolicyCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TABLE_POLICY = "AWS::S3Tables::TablePolicy";
    private static final String BUCKET_POLICY = "AWS::S3Tables::TableBucketPolicy";

    private final S3TablesService tables;
    private final CfnResourceAccess access;

    @Inject
    public S3TablesPolicyCfnProvisioner(S3TablesService tables, CfnResourceAccess access) {
        this.tables = tables;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TABLE_POLICY, BUCKET_POLICY);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        String type = r.getResourceType();
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(type, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        switch (r.getResourceType()) {
            case TABLE_POLICY -> tablePolicy(r, values, creates, ctx);
            case BUCKET_POLICY -> bucketPolicy(r, values, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, Map.of(), digest);
    }

    private void tablePolicy(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        String arn = creates ? text(values, "TableARN") : r.getPhysicalId();
        String policy = document(values.path("ResourcePolicy"));
        S3Table table = tables.getTableByArn(arn, region);
        ctx.requireCall(r, "s3tables:PutTablePolicy",
                S3TablesTableCfnProvisioner.named(table).put("resourcePolicy", policy));
        if (creates) {
            create(TABLE_POLICY, arn, "ConflictException", () -> tables.createTablePolicy(arn, policy, region));
            r.setPhysicalId(arn);
        } else {
            change(r, null, Map.of(), ctx, () -> putTablePolicy(arn, policy, region));
        }
        r.getAttributes().put("TableBucketARN", S3TablesService.tableBucketArn(arn));
        r.getAttributes().put("Namespace", table.getNamespace());
        r.getAttributes().put("TableName", table.getName());
    }

    private void bucketPolicy(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        String arn = creates ? text(values, "TableBucketARN") : r.getPhysicalId();
        String policy = document(values.path("ResourcePolicy"));
        ctx.requireCall(r, "s3tables:PutTableBucketPolicy",
                MAPPER.createObjectNode().put("tableBucketARN", arn).put("resourcePolicy", policy));
        if (creates) {
            create(BUCKET_POLICY, arn, "ConflictException", () -> tables.createTableBucketPolicy(arn, policy, region));
            r.setPhysicalId(arn);
        } else {
            change(r, null, Map.of(), ctx, () -> tables.putTableBucketPolicy(arn, policy, region));
        }
    }

    /** The policy as the API takes it, for a template that gives it as text or as an object. */
    private static String document(JsonNode policy) {
        return policy.isString() ? policy.asString() : policy.toString();
    }

    private void putTablePolicy(String arn, String policy, String region) {
        S3Table table = tables.getTableByArn(arn, region);
        tables.putTablePolicy(S3TablesService.tableBucketArn(arn), table.getNamespace(), table.getName(), policy,
                region);
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return Map.of();
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        throw new IllegalStateException("A policy has no tags");
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        throw new IllegalStateException("A policy has no tags");
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        if (BUCKET_POLICY.equals(resourceType)) {
            return tables.getTableBucketPolicy(physicalId, region);
        }
        S3Table table = tables.getTableByArn(physicalId, region);
        return tables.getTablePolicy(S3TablesService.tableBucketArn(physicalId), table.getNamespace(), table.getName(),
                region);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (BUCKET_POLICY.equals(resourceType)) {
            tables.putTableBucketPolicy(physicalId, held.asString(), region);
        } else {
            putTablePolicy(physicalId, held.asString(), region);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            if (BUCKET_POLICY.equals(resourceType)) {
                access.require("s3tables:DeleteTableBucketPolicy",
                        MAPPER.createObjectNode().put("tableBucketARN", physicalId), region);
                tables.deleteTableBucketPolicy(physicalId, region);
                return;
            }
            S3Table table = tables.getTableByArn(physicalId, region);
            access.require("s3tables:DeleteTablePolicy", S3TablesTableCfnProvisioner.named(table), region);
            tables.deleteTablePolicy(S3TablesService.tableBucketArn(physicalId), table.getNamespace(),
                    table.getName(), region);
        }, "NotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
