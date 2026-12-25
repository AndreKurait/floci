package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.sagemaker.SageMakerModelPackageGroupService;
import io.floci.aws.services.sagemaker.SageMakerNamedResourceService;
import io.floci.aws.services.sagemaker.SageMakerNotebookService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * SageMaker's notebook instances with their lifecycle configurations and code repositories, and its model package
 * groups, each by its ARN. A setting the template drops stays, as no update request without it takes it away; a dropped
 * policy of a group goes, as the type's update handler deletes one.
 */
@ApplicationScoped
public class SageMakerNamedResourceCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String NOTEBOOK = "AWS::SageMaker::NotebookInstance";
    private static final String LIFECYCLE = "AWS::SageMaker::NotebookInstanceLifecycleConfig";
    private static final String REPOSITORY = "AWS::SageMaker::CodeRepository";
    private static final String GROUP = "AWS::SageMaker::ModelPackageGroup";
    private static final String NOTEBOOK_NAME = "NotebookInstanceName";
    private static final String LIFECYCLE_NAME = "NotebookInstanceLifecycleConfigName";
    private static final String REPOSITORY_NAME = "CodeRepositoryName";
    private static final String GROUP_NAME = "ModelPackageGroupName";
    private static final int NAME_MAX = 63;

    private final SageMakerNotebookService notebooks;
    private final SageMakerModelPackageGroupService groups;
    private final CfnOperationCaller operationCaller;
    private final CfnResourceAccess access;

    @Inject
    public SageMakerNamedResourceCfnProvisioner(SageMakerNotebookService notebooks,
                                                SageMakerModelPackageGroupService groups,
                                                CfnOperationCaller operationCaller,
                                                CfnResourceAccess access) {
        this.notebooks = notebooks;
        this.groups = groups;
        this.operationCaller = operationCaller;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(NOTEBOOK, LIFECYCLE, REPOSITORY, GROUP);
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
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        boolean rewrites = !ctx.leavesAllBut(r.getResourceType(), props, "Tags");
        switch (r.getResourceType()) {
            case NOTEBOOK -> notebook(r, values, tags, creates, rewrites, ctx);
            case LIFECYCLE -> lifecycleConfig(r, values, tags, creates, rewrites, ctx);
            case REPOSITORY -> repository(r, values, tags, creates, rewrites, ctx);
            case GROUP -> group(r, values, tags, creates, rewrites, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void notebook(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                          boolean rewrites, ProvisionContext ctx) {
        String region = ctx.region();
        ObjectNode request = take(values, "InstanceType", "RoleArn", "LifecycleConfigName", "VolumeSizeInGB",
                "AcceleratorTypes", "DefaultCodeRepository", "AdditionalCodeRepositories", "RootAccess",
                "InstanceMetadataServiceConfiguration");
        if (creates) {
            request.setAll(take(values, "SubnetId", "SecurityGroupIds", "KmsKeyId", "DirectInternetAccess",
                    "PlatformIdentifier"));
            request.put(NOTEBOOK_NAME, name(r, text(values, NOTEBOOK_NAME), ctx)).set("Tags", list(tags));
            r.setPhysicalId(text(notebooks.createNotebookInstance(request, region, operationCaller.caller(region)),
                    "NotebookInstanceArn"));
        } else {
            request.setAll(named(NOTEBOOK_NAME, r.getPhysicalId()));
            change(r, r.getPhysicalId(), tags, ctx, () -> {
                if (rewrites) {
                    updateStopped(r, request, ctx);
                }
            });
        }
        r.getAttributes().put("NotebookInstanceArn", r.getPhysicalId());
        r.getAttributes().put("NotebookInstanceName", AwsArnUtils.afterLastSlash(r.getPhysicalId()));
    }

    /** Changes an instance, which takes it to be stopped, and starts it again if it ran. */
    private void updateStopped(StackResource r, ObjectNode request, ProvisionContext ctx) {
        ObjectNode notebook = named(NOTEBOOK_NAME, r.getPhysicalId());
        boolean runs = runs(notebook, ctx.region());
        if (runs) {
            ctx.requireUpdateCall(r, "sagemaker:StopNotebookInstance", notebook);
            ctx.requireUpdateCall(r, "sagemaker:StartNotebookInstance", notebook);
            notebooks.stopNotebookInstance(notebook, ctx.region());
        }
        notebooks.updateNotebookInstance(request, ctx.region());
        if (runs) {
            notebooks.startNotebookInstance(notebook, ctx.region(), operationCaller.caller(ctx.region()));
        }
    }

    private void deleteNotebook(String arn, String region) {
        ObjectNode notebook = named(NOTEBOOK_NAME, arn);
        if (runs(notebook, region)) {
            access.require("sagemaker:StopNotebookInstance", notebook, region);
            notebooks.stopNotebookInstance(notebook, region);
        }
        notebooks.deleteNotebookInstance(notebook, region, operationCaller.caller(region));
    }

    private boolean runs(ObjectNode notebook, String region) {
        return "InService".equals(text(notebooks.describeNotebookInstance(notebook, region),
                "NotebookInstanceStatus"));
    }

    private void lifecycleConfig(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                                 boolean rewrites, ProvisionContext ctx) {
        ObjectNode request = take(values, "OnCreate", "OnStart");
        if (creates) {
            request.put(LIFECYCLE_NAME, name(r, text(values, LIFECYCLE_NAME), ctx)).set("Tags", list(tags));
            r.setPhysicalId(text(notebooks.createLifecycleConfig(request, ctx.region()),
                    "NotebookInstanceLifecycleConfigArn"));
        } else {
            request.setAll(named(LIFECYCLE_NAME, r.getPhysicalId()));
            change(r, r.getPhysicalId(), tags, ctx, () -> {
                if (rewrites) {
                    notebooks.updateLifecycleConfig(request, ctx.region());
                }
            });
        }
        r.getAttributes().put("NotebookInstanceLifecycleConfigArn", r.getPhysicalId());
        r.getAttributes().put("NotebookInstanceLifecycleConfigName",
                AwsArnUtils.afterLastSlash(r.getPhysicalId()));
    }

    private void repository(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                            boolean rewrites, ProvisionContext ctx) {
        if (creates) {
            ObjectNode request = take(values, "GitConfig");
            request.put(REPOSITORY_NAME, name(r, text(values, REPOSITORY_NAME), ctx)).set("Tags", list(tags));
            r.setPhysicalId(text(notebooks.createCodeRepository(request, ctx.region()), "CodeRepositoryArn"));
        } else {
            ObjectNode request = named(REPOSITORY_NAME, r.getPhysicalId());
            request.set("GitConfig", take(structure(values, "GitConfig"), "SecretArn"));
            change(r, r.getPhysicalId(), tags, ctx, () -> {
                if (rewrites) {
                    notebooks.updateCodeRepository(request, ctx.region());
                }
            });
        }
        r.getAttributes().put("CodeRepositoryArn", r.getPhysicalId());
        r.getAttributes().put("CodeRepositoryName", AwsArnUtils.afterLastSlash(r.getPhysicalId()));
    }

    private void group(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                       boolean rewrites, ProvisionContext ctx) {
        String region = ctx.region();
        if (creates) {
            ObjectNode request = take(values, "ModelPackageGroupDescription");
            request.put(GROUP_NAME, text(values, GROUP_NAME)).set("Tags", list(tags));
            r.setPhysicalId(text(groups.createGroup(request, region), "ModelPackageGroupArn"));
            if (values.hasNonNull("ModelPackageGroupPolicy")) {
                putPolicy(r, values, region);
            }
        } else {
            change(r, r.getPhysicalId(), tags, ctx, () -> {
                if (rewrites) {
                    putPolicy(r, values, region);
                }
            });
        }
        r.getAttributes().put("ModelPackageGroupArn", r.getPhysicalId());
        r.getAttributes().put("CreationTime", Instant.ofEpochMilli(
                groups.ofArn(r.getPhysicalId()).orElseThrow().creationTime).toString());
        r.getAttributes().put("ModelPackageGroupStatus", SageMakerModelPackageGroupService.STATUS);
    }

    /** Gives a group the policy of the template, or none where it has none. */
    private void putPolicy(StackResource r, JsonNode values, String region) {
        ObjectNode request = named(GROUP_NAME, r.getPhysicalId());
        if (values.hasNonNull("ModelPackageGroupPolicy")) {
            JsonNode policy = values.get("ModelPackageGroupPolicy");
            groups.putPolicy(request.put("ResourcePolicy", policy.isString() ? policy.stringValue()
                    : policy.toString()), region);
        } else {
            groups.deletePolicy(request, region);
        }
    }

    private static String name(StackResource r, String declared, ProvisionContext ctx) {
        return declared != null ? declared : ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX, false);
    }

    private static ObjectNode named(String member, String arn) {
        return MAPPER.createObjectNode().put(member, AwsArnUtils.afterLastSlash(arn));
    }

    private static ArrayNode list(Map<String, String> tags) {
        ArrayNode list = MAPPER.createArrayNode();
        tags.forEach((key, value) -> list.addObject().put("Key", key).put("Value", value));
        return list;
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            if (service(resourceType).stored(physicalId) == null) {
                return;
            }
            switch (resourceType) {
                case NOTEBOOK -> deleteNotebook(physicalId, region);
                case LIFECYCLE -> notebooks.deleteLifecycleConfig(named(LIFECYCLE_NAME, physicalId), region);
                case REPOSITORY -> notebooks.deleteCodeRepository(named(REPOSITORY_NAME, physicalId), region);
                default -> groups.deleteGroup(named(GROUP_NAME, physicalId), region);
            }
        });
    }

    private SageMakerNamedResourceService service(String resourceType) {
        return GROUP.equals(resourceType) ? groups : notebooks;
    }

    private SageMakerNamedResourceService holding(String arn) {
        return groups.supportsArn(arn) ? groups : notebooks;
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return service(resourceType).stored(physicalId);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        service(resourceType).restore(held);
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return holding(arn).storedTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        ObjectNode request = MAPPER.createObjectNode().put("ResourceArn", arn);
        request.set("Tags", list(tags));
        holding(arn).addTags(request, region);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        ObjectNode request = MAPPER.createObjectNode().put("ResourceArn", arn);
        request.set("TagKeys", MAPPER.valueToTree(keys));
        holding(arn).deleteTags(request, region);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
