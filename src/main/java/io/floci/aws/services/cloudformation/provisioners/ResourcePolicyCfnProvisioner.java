package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourcePolicies.Policy;
import io.floci.aws.services.cloudformation.provisioners.CfnResourcePolicies.Store;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Provisions the types that put one resource policy on one resource: {@code AWS::SecretsManager::ResourcePolicy},
 * {@code AWS::SQS::QueueInlinePolicy}, {@code AWS::SNS::TopicInlinePolicy}, {@code AWS::Kinesis::ResourcePolicy},
 * {@code AWS::S3Vectors::VectorBucketPolicy}, {@code AWS::Bedrock::ResourcePolicy} and
 * {@code AWS::BedrockAgentCore::ResourcePolicy}, {@code AWS::ECR::RegistryPolicy}, of the account's own registry, and
 * {@code AWS::Logs::ResourcePolicy}, which CloudWatch Logs keeps under a name. The physical id is the resource, the
 * registry's account or that name ({@link CfnResourcePolicies}).
 *
 * <p>The document updates in place. Another resource or name requires replacement: the policy is put there and the old
 * one is deleted once the update commits. A create fails where there is a policy already, which is not the stack's to
 * overwrite.
 */
@ApplicationScoped
public class ResourcePolicyCfnProvisioner implements CfnResourceProvisioner {

    static final String SECRET = "AWS::SecretsManager::ResourcePolicy";
    static final String QUEUE = "AWS::SQS::QueueInlinePolicy";
    static final String TOPIC = "AWS::SNS::TopicInlinePolicy";
    static final String LOGS = "AWS::Logs::ResourcePolicy";
    static final String STREAM = "AWS::Kinesis::ResourcePolicy";
    static final String VECTOR_BUCKET = "AWS::S3Vectors::VectorBucketPolicy";
    static final String REGISTRY = "AWS::ECR::RegistryPolicy";
    static final String GUARDRAIL = "AWS::Bedrock::ResourcePolicy";
    static final String AGENT_CORE = "AWS::BedrockAgentCore::ResourcePolicy";
    private static final String BLOCK_PUBLIC_POLICY = "BlockPublicPolicy";
    private static final String SNAPSHOT_ATTR = "__FlociResourcePolicyUpdateSnapshot";
    private static final String[] MISSING_CODES = {"ResourceNotFoundException", "NotFound", "NotFoundException",
        "AWS.SimpleQueueService.NonExistentQueue", "QueueDoesNotExist"};
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final CfnResourcePolicies policies;

    @Inject
    public ResourcePolicyCfnProvisioner(CfnResourcePolicies policies) {
        this.policies = policies;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(SECRET, QUEUE, TOPIC, LOGS, STREAM, VECTOR_BUCKET, REGISTRY, GUARDRAIL, AGENT_CORE);
    }

    @Override
    public boolean requiresItsRequests(String resourceType) {
        return true;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case SECRET -> {
                Boolean blockPublic = blockPublic(ctx.resolveOptionalLimit(props, BLOCK_PUBLIC_POLICY, SECRET));
                provisionPolicy(r, props, "SecretId", "ResourcePolicy", blockPublic, ctx);
                r.getAttributes().put("Id", r.getPhysicalId());
            }
            case QUEUE -> provisionPolicy(r, props, "Queue", "PolicyDocument", null, ctx);
            case TOPIC -> provisionPolicy(r, props, "TopicArn", "PolicyDocument", null, ctx);
            case LOGS -> provisionPolicy(r, props, "PolicyName", "PolicyDocument", null, ctx);
            case STREAM -> provisionPolicy(r, props, "ResourceArn", "ResourcePolicy", null, ctx);
            case VECTOR_BUCKET -> putPolicy(r, props, vectorBucket(props, ctx), "Policy", null, ctx);
            case REGISTRY -> {
                putPolicy(r, props, ctx.accountId(), "PolicyText", null, ctx);
                r.getAttributes().put("RegistryId", r.getPhysicalId());
            }
            case GUARDRAIL -> provisionPolicy(r, props, "ResourceArn", "PolicyDocument", null, ctx);
            case AGENT_CORE -> provisionPolicy(r, props, "ResourceArn", "Policy", null, ctx);
            default -> throw new IllegalStateException(
                    "ResourcePolicyCfnProvisioner cannot handle " + r.getResourceType());
        }
    }

    private void provisionPolicy(StackResource r, JsonNode props, String targetProperty, String documentProperty,
                                 Boolean blockPublic, ProvisionContext ctx) {
        String target = ctx.resolveOptional(props, targetProperty);
        if (target == null || target.isBlank()) {
            throw new AwsException("ValidationError", r.getResourceType() + " requires " + targetProperty + ".", 400);
        }
        putPolicy(r, props, target, documentProperty, blockPublic, ctx);
    }

    /** The bucket by the one of its ARN and its name the template gives. */
    private static String vectorBucket(JsonNode props, ProvisionContext ctx) {
        String arn = ctx.resolveOptional(props, "VectorBucketArn");
        String name = ctx.resolveOptional(props, "VectorBucketName");
        boolean named = name != null && !name.isBlank();
        if (named == (arn != null && !arn.isBlank())) {
            throw new AwsException("ValidationError",
                    VECTOR_BUCKET + " requires either VectorBucketName or VectorBucketArn.", 400);
        }
        return named ? name : arn;
    }

    private void putPolicy(StackResource r, JsonNode props, String target, String documentProperty,
                           Boolean blockPublic, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        r.getAttributes().remove(SNAPSHOT_ATTR);
        String type = r.getResourceType();
        Store store = policies.store(type);
        Policy policy = new Policy(document(props, documentProperty, ctx.engine()), blockPublic);

        store.requirePut(target, policy, ctx.region());
        String id = store.id(target, ctx.region());
        String previous = store.find(id, ctx.region());
        boolean update = ctx.isUpdate() && !ctx.changes(type, props).requiresReplacement()
                && id.equals(ctx.priorPhysicalId());
        if (previous != null && !update) {
            throw CfnExceptions.alreadyExists(type, id);
        }
        String priorClaims = r.getAttributes().get(CfnWrittenPolicy.CLAIMS_ATTR);
        if (ctx.takesFormerValues()) {
            store.putFormer(id, policy, ctx.region());
        } else {
            store.put(id, policy, ctx.region());
        }
        r.setPhysicalId(id);
        String claimKey = claimKey(type, id);
        if (claimKey != null) {
            CfnWrittenPolicy.claim(r.getAttributes(), List.of(claimKey), policy.document());
        }
        if (update) {
            ObjectNode snapshot = MAPPER.createObjectNode().put("region", ctx.region()).put("document", previous)
                    .put("claims", priorClaims);
            if (ctx.priorProperties() != null && ctx.priorProperties().has(BLOCK_PUBLIC_POLICY)) {
                snapshot.put("blockPublic",
                        ctx.deployedEngine().resolve(ctx.priorProperties().get(BLOCK_PUBLIC_POLICY)));
            }
            r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        }
    }

    /** The policy document, an object or its text; SNS and CloudWatch Logs would keep anything else as it is. */
    private static String document(JsonNode props, String property, CloudFormationTemplateEngine engine) {
        String document = props.has(property) ? engine.resolveJsonAttributeStrict(props.get(property)) : null;
        JsonNode parsed;
        try {
            parsed = document == null ? null : MAPPER.readTree(document);
        } catch (JacksonException e) {
            parsed = null;
        }
        if (parsed == null || !parsed.isObject()) {
            throw new AwsException("ValidationError", property + " must be a JSON object.", 400);
        }
        return document;
    }

    private static Boolean blockPublic(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new AwsException("ValidationError", BLOCK_PUBLIC_POLICY + " must be true or false.", 400);
        };
    }

    /** A stub from before the type was provisioned put no policy, so it takes none off. */
    @Override
    public void delete(StackResource resource, String region) {
        delete(resource, region, List.of());
    }

    /**
     * As the delete by id, but the policy of a queue or topic that another resource of the stack wrote stays: a stack
     * update that moves the target from one policy resource to another writes the new one first and deletes the old
     * one after ({@link CfnWrittenPolicy}).
     */
    @Override
    public void delete(StackResource resource, String region, Collection<StackResource> peers) {
        if (!CfnResourceDispatcher.isStub(resource.getPhysicalId(), resource.getAttributes())) {
            deleteWithPeers(resource.getResourceType(), resource.getPhysicalId(), region, peers);
        }
    }

    /** A resource or policy that is gone has nothing left to delete; a refusal keeps the stack's resource. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        deleteWithPeers(resourceType, physicalId, region, List.of());
    }

    private void deleteWithPeers(String resourceType, String physicalId, String region,
                                 Collection<StackResource> peers) {
        Store store = policies.store(resourceType);
        Runnable clear = () -> {
            if (store.find(physicalId, region) != null) {
                store.delete(physicalId, region);
            }
        };
        String claimKey = peers.isEmpty() ? null : claimKey(resourceType, physicalId);
        if (claimKey == null) {
            CfnDeletes.safeDelete("resource policy", physicalId, clear, MISSING_CODES);
            return;
        }
        CfnWrittenPolicy.clearUnlessClaimed("resource policy", physicalId, claimKey,
                CfnWrittenPolicy.attributesOf(peers), () -> store.find(physicalId, region), clear, MISSING_CODES);
    }

    /**
     * The key the other policy resources of the stack claim the target by: a queue and a topic have two types of
     * policy resource each, which see each other's claims. The other types have one resource of their own, so no
     * claim.
     */
    private static String claimKey(String resourceType, String physicalId) {
        return switch (resourceType) {
            case QUEUE -> SqsCfnProvisioner.queueKey(physicalId);
            case TOPIC -> SnsCfnProvisioner.topicKey(physicalId);
            default -> null;
        };
    }

    /** A replacement is deleted; an update in place puts the earlier document back. */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return true;
        }
        String region = CfnRollback.snapshotText(snapshot, "region");
        String document = CfnRollback.snapshotText(snapshot, "document");
        String id = resource.getPhysicalId();
        if (document == null) {
            delete(resource.getResourceType(), id, region);
        } else {
            Policy policy = new Policy(document, blockPublic(CfnRollback.snapshotText(snapshot, "blockPublic")));
            Store store = policies.store(resource.getResourceType());
            store.requirePut(id, policy, region);
            store.restore(id, policy, region);
        }
        String claims = CfnRollback.snapshotText(snapshot, "claims");
        if (claims == null) {
            resource.getAttributes().remove(CfnWrittenPolicy.CLAIMS_ATTR);
        } else {
            resource.getAttributes().put(CfnWrittenPolicy.CLAIMS_ATTR, claims);
        }
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return true;
    }

    /** The id is the resource's the policy is on; one of CloudWatch Logs or of the registry is on none. */
    @Override
    public boolean takesParentPhysicalId(String resourceType) {
        return !LOGS.equals(resourceType) && !REGISTRY.equals(resourceType);
    }

    @Override
    public boolean idPrefixCanNameParent(String resourceType) {
        return takesParentPhysicalId(resourceType);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return completeUpdate(resource, List.of());
    }

    /** As {@link #completeUpdate(StackResource)}; the policy of a displaced queue or topic stays when a peer took it. */
    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource, Collection<StackResource> peers) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource,
                (resourceType, physicalId, region) -> deleteWithPeers(resourceType, physicalId, region, peers));
    }

    @Override
    public UpdateCleanupResult completeDeleteCleanup(StackResource resource, Collection<StackResource> peers) {
        return completeUpdate(resource, peers);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }
}
