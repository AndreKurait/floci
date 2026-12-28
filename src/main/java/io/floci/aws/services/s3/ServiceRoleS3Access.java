package io.floci.aws.services.s3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.SessionCreds;
import io.floci.aws.services.s3.model.PutObjectOptions;
import io.floci.aws.services.s3.model.S3Object;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Lists, reads and writes S3 objects as the role a service assumes to act for a customer, such as the execution role
 * SageMaker reads a training job's input as. The role has to be one of the account the service acts for and to trust
 * the service, and each call is decided as the same request made directly by the role is: by the role's policies and
 * the bucket's, with the use of the AWS KMS key an object is encrypted with. A refusal is an {@code AccessDenied}, as
 * S3 answers it. With IAM enforcement off nothing is checked.
 */
@ApplicationScoped
public class ServiceRoleS3Access {

    private static final String ACCESS_DENIED = "AccessDenied";
    private static final String KMS_ENCRYPTION = "aws:kms";
    private static final int PAGE_SIZE = 1000;

    private final EmulatorConfig config;
    private final ServiceRoleAuthorizer serviceRoles;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final IamConditionContextResolver conditions;
    private final IamService iam;
    private final S3Service s3;

    @Inject
    public ServiceRoleS3Access(EmulatorConfig config, ServiceRoleAuthorizer serviceRoles,
                               RoleResourceAccessAuthorizer roleAccess, IamConditionContextResolver conditions,
                               IamService iam, S3Service s3) {
        this.config = config;
        this.serviceRoles = serviceRoles;
        this.roleAccess = roleAccess;
        this.conditions = conditions;
        this.iam = iam;
        this.s3 = s3;
    }

    /** The object {@code key} of {@code bucket} with its content, or its version {@code versionId}, null for none. */
    public S3Object read(ServiceRole role, String region, String bucket, String key, String versionId) {
        return as(role, region, () -> {
            if (!enforced()) {
                return versionId == null ? s3.getObject(bucket, key) : s3.getObject(bucket, key, versionId);
            }
            String action = S3ObjectActions.forVersion("s3:GetObject", versionId);
            String object = S3ResourceArns.object(s3.bucketPartition(bucket), bucket, key);
            require(role, action, object, region, conditions.objectVersionConditions(action, object, versionId));
            return s3.getObjectAs(session(role), bucket, key, versionId);
        });
    }

    /** As {@link #read}, the current object with its content still to be read, which the caller closes. */
    public S3Service.ObjectRead open(ServiceRole role, String region, String bucket, String key) {
        return as(role, region, () -> {
            if (!enforced()) {
                return s3.openObject(bucket, key, null);
            }
            String object = S3ResourceArns.object(s3.bucketPartition(bucket), bucket, key);
            require(role, "s3:GetObject", object, region,
                    conditions.objectVersionConditions("s3:GetObject", object, null));
            return s3.openObjectAs(session(role), bucket, key, null);
        });
    }

    /** Every object of {@code bucket} under {@code prefix}, without its content. */
    public List<S3Object> list(ServiceRole role, String region, String bucket, String prefix) {
        return as(role, region, () -> {
            if (enforced()) {
                require(role, "s3:ListBucket", S3ResourceArns.bucket(s3.bucketPartition(bucket), bucket), region,
                        S3ConditionKeys.listing(prefix));
            }
            List<S3Object> objects = new ArrayList<>();
            String continuationToken = null;
            do {
                S3Service.ListObjectsResult page = s3.listObjectsWithPrefixes(bucket, prefix, null, PAGE_SIZE,
                        continuationToken, null);
                objects.addAll(page.objects());
                continuationToken = page.isTruncated() ? page.nextContinuationToken() : null;
            } while (continuationToken != null);
            return objects;
        });
    }

    /**
     * Writes {@code data} as the object {@code key} of {@code bucket}, encrypted with the AWS KMS key {@code kmsKeyId}
     * names, or, when it is null, as the bucket encrypts by default.
     */
    public void write(ServiceRole role, String region, String bucket, String key, byte[] data, String contentType,
                      String kmsKeyId) {
        as(role, region, () -> {
            requireWrite(role, region, bucket, key, kmsKeyId);
            return s3.putObject(bucket, key, data, contentType, Map.of(), writtenBy(role, kmsKeyId));
        });
    }

    /** As the other {@code write}, with the content read from {@code data}, so that it need not be held in memory. */
    public void write(ServiceRole role, String region, String bucket, String key, InputStream data,
                      String contentType, String kmsKeyId) {
        as(role, region, () -> {
            requireWrite(role, region, bucket, key, kmsKeyId);
            return s3.putObjectFromStream(bucket, key, data, contentType, Map.of(), writtenBy(role, kmsKeyId));
        });
    }

    /**
     * The object {@code key} of {@code bucket} without its content, for a workload of {@code accountId} that runs with
     * {@code session}, the credentials of its role: as the workload's own request would be, the call is decided by the
     * session, with the session policies it is scoped by. Under IAM enforcement a null session is refused.
     */
    public S3Object head(SessionCreds session, String accountId, String region, String bucket, String key) {
        return as(session, accountId, region, "s3:GetObject", bucket, key, null,
                () -> s3.headObject(bucket, key));
    }

    /** As {@link #head}, the object with its content still to be read, which the caller closes. */
    public S3Service.ObjectRead open(SessionCreds session, String accountId, String region, String bucket,
                                     String key) {
        return as(session, accountId, region, "s3:GetObject", bucket, key, null,
                () -> s3.openObject(bucket, key, null));
    }

    /**
     * Writes {@code data} as the object {@code key} of {@code bucket}, for a workload as {@link #head} reads, encrypted
     * as the other {@code write} says.
     */
    public void write(SessionCreds session, String accountId, String region, String bucket, String key,
                      InputStream data, String contentType, String kmsKeyId) {
        as(session, accountId, region, "s3:PutObject", bucket, key, kmsKeyId,
                () -> s3.putObjectFromStream(bucket, key, data, contentType, Map.of(), encryptedWith(kmsKeyId)));
    }

    private <T> T as(SessionCreds session, String accountId, String region, String action, String bucket, String key,
                     String kmsKeyId, Supplier<T> call) {
        return RequestScopes.callAsService(accountId, region, () -> {
            if (!enforced()) {
                return call.get();
            }
            CallerContext policies = session == null ? null : iam.resolveCallerContext(session.accessKeyId());
            Optional<CallerArns> caller = session == null ? Optional.empty()
                    : iam.resolveCallerArns(session.accessKeyId());
            if (policies == null || caller.isEmpty()) {
                throw denied("There is no session of a role to use Amazon S3 as.");
            }
            String object = S3ResourceArns.object(s3.bucketPartition(bucket), bucket, key);
            roleAccess.sessionRefusal(policies, caller.get(), action, object, region,
                    resourceKeys("s3:PutObject".equals(action) ? encryptionKeys(accountId, region, bucket, kmsKeyId)
                            : conditions.objectVersionConditions(action, object, null), action, object), null)
                    .ifPresent(refusal -> {
                        throw denied(refusal);
                    });
            // S3 asks AWS KMS for the object's key as the session too.
            return RequestScopes.callAsCredential(accountId, session.accessKeyId(), call);
        });
    }

    /** Refuses the very request the write is, with the encryption it names. */
    private void requireWrite(ServiceRole role, String region, String bucket, String key, String kmsKeyId) {
        if (!enforced()) {
            return;
        }
        ObjectNode request = JsonNodeFactory.instance.objectNode().put("Bucket", bucket).put("Key", key);
        if (kmsKeyId != null) {
            request.put("ServerSideEncryption", KMS_ENCRYPTION).put("SSEKMSKeyId", kmsKeyId);
        }
        roleAccess.requestRefusal(role.arn(), "s3:PutObject", SentRequest.json(request), s3.bucketPartition(bucket),
                region, role.accountId()).ifPresent(refusal -> {
                    throw denied(refusal);
                });
    }

    /** The condition keys of the encryption a write names, its key as the ARN S3 finds for it. */
    private Map<String, List<String>> encryptionKeys(String accountId, String region, String bucket,
                                                     String kmsKeyId) {
        return kmsKeyId == null ? Map.of() : conditions.withFoundResourceArns("s3:PutObject",
                S3ObjectActions.encryptionConditions(KMS_ENCRYPTION, kmsKeyId), accountId,
                s3.findBucketRegion(bucket).orElse(region));
    }

    private PutObjectOptions writtenBy(ServiceRole role, String kmsKeyId) {
        PutObjectOptions options = encryptedWith(kmsKeyId);
        return enforced() ? options.withCallerRole(role.arn()) : options;
    }

    private static PutObjectOptions encryptedWith(String kmsKeyId) {
        PutObjectOptions options = new PutObjectOptions();
        return kmsKeyId == null ? options
                : options.withServerSideEncryption(KMS_ENCRYPTION).withSseKmsKeyId(kmsKeyId);
    }

    private boolean enforced() {
        return config.services().iam().enforcementEnabled();
    }

    /**
     * Runs {@code call} in the account and Region the service acts in, with IAM enforcement on once {@code role} may be
     * assumed there.
     */
    private <T> T as(ServiceRole role, String region, Supplier<T> call) {
        if (enforced()) {
            if (role.arn() == null || role.arn().isBlank() || role.accountId() == null) {
                throw denied("No role is configured to use Amazon S3 as.");
            }
            serviceRoles.refusal(role.arn(), role.accountId(), role.servicePrincipal(), role.sourceArn(), List.of())
                    .ifPresent(refusal -> {
                        throw denied(refusal);
                    });
        }
        return role.accountId() == null ? call.get() : RequestScopes.callAsService(role.accountId(), region, call);
    }

    private void require(ServiceRole role, String action, String resource, String region,
                         Map<String, List<String>> requestKeys) {
        roleAccess.refusal(role.arn(), action, resource, region, resourceKeys(requestKeys, action, resource))
                .ifPresent(refusal -> {
                    throw denied(refusal);
                });
    }

    private Map<String, List<String>> resourceKeys(Map<String, List<String>> requestKeys, String action,
                                                   String resource) {
        return conditions.withResourceContext(requestKeys == null ? Map.of() : requestKeys, action, resource);
    }

    /** The role as the session S3 asks AWS KMS for the key of an object as: a role no request is signed by. */
    private Caller.Session session(ServiceRole role) {
        IamRole held = roleAccess.role(role.arn()).orElseThrow(() ->
                denied("The role " + role.arn() + " does not exist."));
        return new Caller.Session(iam.resolvePrincipalContext(held.getArn()), roleAccess.serviceSession(held));
    }

    private static AwsException denied(String reason) {
        return new AwsException(ACCESS_DENIED, reason, 403);
    }
}
