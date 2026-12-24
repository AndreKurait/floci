package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CfnS3Documents;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudfront.CloudFrontService;
import io.floci.aws.services.cloudfront.model.KeyValueStore;
import io.floci.aws.services.s3.S3ResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Provisions the key value stores of CloudFront functions. {@code Ref} is the name. */
@ApplicationScoped
public class CloudFrontKeyValueStoreCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String STORE = "AWS::CloudFront::KeyValueStore";

    private final CloudFrontService cloudFront;
    private final CfnS3Documents documents;
    private final CfnResourceAccess access;

    @Inject
    public CloudFrontKeyValueStoreCfnProvisioner(CloudFrontService cloudFront, CfnS3Documents documents,
                                                 CfnResourceAccess access) {
        this.cloudFront = cloudFront;
        this.documents = documents;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(STORE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        PropertyChanges changes = ctx.changes(STORE, props);
        boolean creates = !ctx.isUpdate() || stub || changes.requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        String name = text(values, "Name");
        String comment = Objects.requireNonNullElse(text(values, "Comment"), "");
        if (creates) {
            Map<String, String> items = values.hasNonNull("ImportSource")
                    ? imported(structure(values, "ImportSource"), ctx.region()) : Map.of();
            create(STORE, name, "EntityAlreadyExists",
                    () -> r.setPhysicalId(cloudFront.createKeyValueStore(name, comment, items).getName()));
            if (!tags.isEmpty()) {
                tag(arn(name), tags, ctx.region());
            }
        } else {
            // "Update requires: Updates are not supported."
            if (changes.kindOf("ImportSource") != PropertyChanges.Kind.DROPPED
                    && EksCfnProvisioner.changed(changes, "ImportSource", ctx)) {
                throw new AwsException("ValidationError", "Updates are not supported for property ImportSource of "
                        + STORE + ".", 400);
            }
            change(r, arn(name), tags, ctx, () -> comment(name, comment));
        }
        KeyValueStore store = cloudFront.describeKeyValueStore(name);
        r.getAttributes().put("Arn", store.getArn());
        r.getAttributes().put("Id", store.getId());
        r.getAttributes().put("Status", store.getStatus());
        settle(r, tags, digest);
    }

    /**
     * The pairs of the file in S3, which who runs the stack operation has to be able to read: "you must have the
     * s3:GetObject and s3:GetBucketLocation permissions to that bucket".
     */
    private Map<String, String> imported(JsonNode source, String region) {
        String arn = text(source, "SourceArn");
        String key = AwsArnUtils.isArnFor(arn, "s3") ? S3ResourceArns.keyOf(arn) : null;
        if (!"S3".equals(text(source, "SourceType")) || key == null || key.isEmpty()) {
            throw new AwsException("InvalidArgument", "An ImportSource is of the SourceType S3 and names a file by "
                    + "the ARN of the object, but the request submits " + source, 400);
        }
        String bucket = S3ResourceArns.bucketOf(arn);
        access.require("s3:GetBucketLocation", MAPPER.createObjectNode().put("Bucket", bucket), region);
        String file = documents.read(new CfnS3Documents.Location(bucket, key, null), region);
        Map<String, String> items = new LinkedHashMap<>();
        try {
            JsonNode data = MAPPER.readTree(file).path("data");
            if (!data.isArray()) {
                throw invalid(arn);
            }
            for (JsonNode pair : data) {
                if (!pair.path("key").isString() || !pair.path("value").isString()
                        || items.put(pair.get("key").stringValue(), pair.get("value").stringValue()) != null) {
                    throw invalid(arn);
                }
            }
        } catch (JacksonException notJson) {
            throw invalid(arn);
        }
        return items;
    }

    private static AwsException invalid(String arn) {
        return new AwsException("InvalidArgument", "The file " + arn + " is not JSON with the pairs of key and value "
                + "in the list data, each key once.", 400);
    }

    private String arn(String name) {
        return cloudFront.describeKeyValueStore(name).getArn();
    }

    private void comment(String name, String comment) {
        cloudFront.updateKeyValueStore(name, cloudFront.describeKeyValueStore(name).getEtag(), comment);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> cloudFront.deleteKeyValueStore(physicalId,
                cloudFront.describeKeyValueStore(physicalId).getEtag()), "EntityNotFound");
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return cloudFront.describeKeyValueStore(physicalId).getComment();
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        comment(physicalId, held.stringValue(""));
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return cloudFront.listTagsForResource(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        cloudFront.tagResource(arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        cloudFront.untagResource(arn, keys);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
