package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.AccessDeniedMessages;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.s3.model.S3Object;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Decides what S3 may do as the role of a replication configuration, from the permissions "Setting up permissions for
 * live replication" of the S3 user guide lists: the role's policies on the source bucket, and on the destination
 * bucket together with that bucket's policy, which has to allow a role of another account. Each method throws
 * {@link S3ReplicationFailure} where the role may not, and where that cannot be decided. All of them allow everything
 * where S3 checks no access ({@link S3Service#checksAccess()}).
 */
@ApplicationScoped
class S3ReplicationRole {

    private final S3Service s3;
    private final RoleResourceAccessAuthorizer roles;
    private final AssumeRolePolicyEvaluator trust;

    @Inject
    S3ReplicationRole(S3Service s3, RoleResourceAccessAuthorizer roles, AssumeRolePolicyEvaluator trust) {
        this.s3 = s3;
        this.roles = roles;
        this.trust = trust;
    }

    /** What S3 needs to replicate anything of {@code source}: the role trusts S3, and may read the bucket. */
    void requireSourceBucket(String roleArn, S3OwnedBucket source) {
        if (!s3.checksAccess()) {
            return;
        }
        boolean assumable = roles.role(roleArn)
                .filter(role -> source.account().equals(AwsArnUtils.parse(role.getArn()).accountId()))
                .filter(role -> trust.allowsService(role, ServicePrincipals.of("s3"), source.arn(), source.account()))
                .isPresent();
        if (!assumable) {
            throw new S3ReplicationFailure("AssumeRoleNotPermitted", "The role " + roleArn
                    + " is not a role of the source bucket's account that trusts " + ServicePrincipals.of("s3"));
        }
        require("InitiateReplicationNotPermitted",
                refusal(roleArn, "s3:GetReplicationConfiguration", source, source.arn(), Map.of()));
        require("InitiateReplicationNotPermitted",
                refusal(roleArn, "s3:ListBucket", source, source.arn(), Map.of()));
    }

    /** What S3 needs to read {@code object} and its ACL, and its retention where the source bucket has Object Lock. */
    void requireSourceObject(String roleArn, S3OwnedBucket source, S3Object object) {
        if (!s3.checksAccess()) {
            return;
        }
        String arn = objectArn(source, object.getKey());
        Optional<String> read = refusal(roleArn, "s3:GetObjectVersionForReplication", source, arn, Map.of());
        // "The s3:GetObjectVersion action allows replication of unencrypted and SSE-S3-encrypted objects, but not of
        // objects that are encrypted by using KMS keys" (S3 user guide, "Replicating encrypted objects").
        if (read.isPresent() && !AccessDeniedMessages.isExplicitDeny(read.get())
                && !S3ReplicationConfiguration.isKmsEncrypted(object)
                && sourceRefusal(roleArn, "s3:GetObjectVersion", source, object).isEmpty()) {
            read = Optional.empty();
        }
        require("SrcGetObjectNotPermitted", read);
        require("SrcGetAclNotPermitted", sourceRefusal(roleArn, "s3:GetObjectVersionAcl", source, object));
        if (source.bucket().isObjectLockEnabled()) {
            require("SrcGetRetentionNotPermitted", sourceRefusal(roleArn, "s3:GetObjectRetention", source, object));
            require("SrcGetLegalHoldNotPermitted", sourceRefusal(roleArn, "s3:GetObjectLegalHold", source, object));
        }
        if (!S3Service.bucketOwnerMayReplicate(source, object)) {
            throw new S3ReplicationFailure("SrcGetObjectNotPermitted", "The object belongs to another account, "
                    + "whose ACL does not give the bucket owner READ and READ_ACP");
        }
    }

    /**
     * Whether the tags of {@code object} go to {@code destination} with it. A role that may not read them replicates
     * the object without them, and {@code s3:ReplicateObject} covers them there unless a policy denies
     * {@code s3:ReplicateTags}.
     */
    boolean replicatesTags(String roleArn, S3OwnedBucket source, S3Object object, S3OwnedBucket destination) {
        if (!s3.checksAccess()) {
            return true;
        }
        return sourceRefusal(roleArn, "s3:GetObjectVersionTagging", source, object).isEmpty()
                && refusal(roleArn, "s3:ReplicateTags", destination, objectArn(destination, object.getKey()), Map.of())
                        .filter(AccessDeniedMessages::isExplicitDeny).isEmpty();
    }

    /**
     * What S3 needs to write the replica of {@code key} to {@code destination}. {@code encryption} is the one the
     * replica gets, null for none S3 applies, and {@code overridesOwner} tells that the rule gives the replica to the
     * destination bucket's owner.
     */
    void requireReplica(String roleArn, S3OwnedBucket destination, String key, S3ObjectEncryption encryption,
                        boolean overridesOwner) {
        if (!s3.checksAccess()) {
            return;
        }
        requireOwnPolicy(roleArn, destination);
        Map<String, List<String>> conditions = new HashMap<>();
        if (encryption != null && encryption.algorithm() != null) {
            conditions.put("s3:x-amz-server-side-encryption", List.of(encryption.algorithm()));
            if (encryption.kmsKeyId() != null) {
                conditions.put("s3:x-amz-server-side-encryption-aws-kms-key-id", List.of(encryption.kmsKeyId()));
            }
        }
        String arn = objectArn(destination, key);
        require("DstPutObjectNotPermitted", refusal(roleArn, "s3:ReplicateObject", destination, arn, conditions));
        // A destination bucket that enforces its ownership has the replicas without this permission.
        if (overridesOwner && !destination.bucket().isObjectOwnershipEnforced()) {
            require("DstPutObjectNotPermitted",
                    refusal(roleArn, "s3:ObjectOwnerOverrideToBucketOwner", destination, arn, Map.of()));
        }
    }

    /** What S3 needs to write a delete marker for {@code key} to {@code destination}. */
    void requireDeleteMarker(String roleArn, S3OwnedBucket destination, String key) {
        if (!s3.checksAccess()) {
            return;
        }
        requireOwnPolicy(roleArn, destination);
        require("DstDelObjNotPermitted",
                refusal(roleArn, "s3:ReplicateDelete", destination, objectArn(destination, key), Map.of()));
    }

    /** {@code RestrictPublicBuckets} keeps a bucket with a public policy to the principals of its own account. */
    private void requireOwnPolicy(String roleArn, S3OwnedBucket destination) {
        if (!destination.account().equals(AwsArnUtils.parse(roleArn).accountId())
                && s3.restrictsPublicPolicy(destination)) {
            throw new S3ReplicationFailure("DstPutObjectNotPermitted",
                    "RestrictPublicBuckets keeps the destination bucket to its own account");
        }
    }

    /** {@link #refusal} on an object S3 has read, with its tags where the action takes them as condition keys. */
    private Optional<String> sourceRefusal(String roleArn, String action, S3OwnedBucket source, S3Object object) {
        Map<String, List<String>> conditions = new HashMap<>();
        if (object.getTags() != null
                && S3ControlTagConditionKeys.takes(action, S3ControlTagConditionKeys.EXISTING_OBJECT_TAG)) {
            object.getTags().forEach((key, value) ->
                    conditions.put(IamConditionContextResolver.EXISTING_OBJECT_TAG_PREFIX + key, List.of(value)));
        }
        return refusal(roleArn, action, source, objectArn(source, object.getKey()), conditions);
    }

    private Optional<String> refusal(String roleArn, String action, S3OwnedBucket bucket, String resourceArn,
                                     Map<String, List<String>> conditions) {
        Map<String, List<String>> context = new HashMap<>(conditions);
        // The services sign their requests with Signature Version 4.
        context.put("s3:signatureversion", List.of("AWS4-HMAC-SHA256"));
        return RequestScopes.callAsService(bucket.account(), bucket.region(), () ->
                roles.failClosedResourceRefusal(roleArn, action, resourceArn, bucket.region(), context));
    }

    private static String objectArn(S3OwnedBucket bucket, String key) {
        return S3ResourceArns.object(bucket.partition(), bucket.name(), key);
    }

    private static void require(String reason, Optional<String> refusal) {
        refusal.ifPresent(message -> {
            throw new S3ReplicationFailure(reason, message);
        });
    }
}
