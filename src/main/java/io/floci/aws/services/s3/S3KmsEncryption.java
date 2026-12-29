package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.kms.KmsGrantConditions;
import io.floci.aws.services.kms.KmsResourceType;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.s3.model.S3KmsEnvelope;
import io.floci.aws.services.s3.model.ServiceWriter;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.InputStream;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/** S3's delegated KMS calls retain the original caller and use the native key policy and key material. */
@ApplicationScoped
public class S3KmsEncryption {

    /** The operations whose requests to KMS the generated table gives, for a write a role makes and a session's read. */
    private static final String PUT_OBJECT = "s3:PutObject";
    private static final String COMPLETE_MULTIPART_UPLOAD = "s3:CompleteMultipartUpload";
    private static final String GET_OBJECT = "s3:GetObject";

    private final KmsService kms;
    private final IamService iam;
    private final IamEnforcementFilter authorization;
    private final RequestContext request;
    private final RegionResolver regions;
    private final S3SelectReadGrants selectReadGrants;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final ServiceWriterKeyAccess serviceWriters;
    /** Finds the objects that are data another service keeps in a bucket; null where no object is such. */
    private final IamConditionContextResolver resources;
    private final SecureRandom random = new SecureRandom();

    /**
     * {@code selectReadGrants} are the grants S3 Select reads objects with, null for none. {@code roleAccess} decides
     * the KMS requests of a write a role makes and of a read made as a session, {@code serviceWriters} those of a write
     * an AWS service makes.
     */
    @Inject
    public S3KmsEncryption(KmsService kms, IamEnforcementFilter authorization,
                           RequestContext request, RegionResolver regions, IamService iam,
                           S3SelectReadGrants selectReadGrants, RoleResourceAccessAuthorizer roleAccess,
                           ServiceWriterKeyAccess serviceWriters, IamConditionContextResolver resources) {
        this.kms = kms;
        this.iam = iam;
        this.authorization = authorization;
        this.request = request;
        this.regions = regions;
        this.selectReadGrants = selectReadGrants;
        this.roleAccess = Objects.requireNonNull(roleAccess);
        this.serviceWriters = Objects.requireNonNull(serviceWriters);
        this.resources = resources;
    }

    /** As above where every object is its bucket's own. */
    S3KmsEncryption(KmsService kms, IamEnforcementFilter authorization, RequestContext request, RegionResolver regions,
                    IamService iam, S3SelectReadGrants selectReadGrants, RoleResourceAccessAuthorizer roleAccess,
                    ServiceWriterKeyAccess serviceWriters) {
        this(kms, authorization, request, regions, iam, selectReadGrants, roleAccess, serviceWriters, null);
    }

    public record Material(S3KmsEnvelope envelope, byte[] plaintextKey) implements AutoCloseable {
        @Override
        public void close() {
            Arrays.fill(plaintextKey, (byte) 0);
        }
    }

    Material generate(String bucket, String object, String keyId, String region) {
        return generate(bucket, object, keyId, region, false, null);
    }

    Material generate(String bucket, String object, String keyId, String region, boolean bucketKey,
                      Map<String, String> providedContext) {
        return generate(bucket, object, keyId, region, bucketKey, providedContext, null, null);
    }

    /**
     * As above, for a put made as {@code callerRole}, the ARN of a role no request is signed for (a Step Functions
     * task's), whose policies decide the {@code kms:GenerateDataKey} S3 asks for, or as {@code serviceWriter}, an AWS
     * service, whom the key's policy has to let make it; both null for the request's own caller.
     */
    Material generate(String bucket, String object, String keyId, String region, boolean bucketKey,
                      Map<String, String> providedContext, String callerRole, ServiceWriter serviceWriter) {
        return generate(bucket, object, keyId, region, bucketKey, providedContext, callerRole, null, serviceWriter);
    }

    /**
     * As above, for a put made as {@code callerSession}, an identity no request is signed by (the one a CloudFormation
     * stack acts as), whose policies decide the {@code kms:GenerateDataKey}; null for a put made as anyone else.
     */
    Material generate(String bucket, String object, String keyId, String region, boolean bucketKey,
                      Map<String, String> providedContext, String callerRole, Caller.Session callerSession,
                      ServiceWriter serviceWriter) {
        return generate(bucket, object, keyId, region, bucketKey, providedContext, callerRole, callerSession,
                serviceWriter, false);
    }

    /**
     * As above. {@code inParts} is for an object that is written as a multipart upload is, which takes what completing
     * one does too: S3 reads the parts with the key then.
     */
    Material generate(String bucket, String object, String keyId, String region, boolean bucketKey,
                      Map<String, String> providedContext, String callerRole, Caller.Session callerSession,
                      ServiceWriter serviceWriter, boolean inParts) {
        List<IamAuthorizedActions.Forwarded> uses = new ArrayList<>(IamAuthorizedActions.forwarded(PUT_OBJECT)
                .stream().filter(use -> !use.source()).toList());
        if (inParts) {
            uses.addAll(IamAuthorizedActions.forwarded(COMPLETE_MULTIPART_UPLOAD));
        }
        return generate(bucket, object, keyId, region, bucketKey, providedContext, callerRole, callerSession,
                serviceWriter, uses);
    }

    /**
     * As above, for the replica S3 writes as the role {@code replicationRole}. The S3 user guide has the role need
     * {@code kms:Encrypt} on the replica's key, or {@code kms:GenerateDataKey} where the source object is not
     * encrypted ("Replicating encrypted objects"), and {@code kms:Decrypt} too with an S3 Bucket Key ("Using an S3
     * Bucket Key with replication").
     */
    Material generateReplica(String bucket, String object, String keyId, String region, boolean bucketKey,
                             boolean encryptedSource, String replicationRole) {
        IamAuthorizedActions.Forwarded put = IamAuthorizedActions.forwarded(PUT_OBJECT).getFirst();
        List<IamAuthorizedActions.Forwarded> uses = new ArrayList<>();
        uses.add(encryptedSource ? withAction(put, "kms:Encrypt") : put);
        if (bucketKey) {
            uses.add(withAction(put, "kms:Decrypt"));
        }
        return generate(bucket, object, keyId, region, bucketKey, null, Objects.requireNonNull(replicationRole), null,
                null, uses);
    }

    /** The request {@code use} gives, for another KMS action on the same key with the same encryption context. */
    private static IamAuthorizedActions.Forwarded withAction(IamAuthorizedActions.Forwarded use, String action) {
        return new IamAuthorizedActions.Forwarded(action, use.type(), use.viaService(), use.endpoint(), false, null,
                null, use.context(), use.calledVia(), Map.of(), Set.of(), Set.of());
    }

    private Material generate(String bucket, String object, String keyId, String region, boolean bucketKey,
                              Map<String, String> providedContext, String callerRole, Caller.Session callerSession,
                              ServiceWriter serviceWriter, List<IamAuthorizedActions.Forwarded> uses) {
        String selected = keyId == null || keyId.isBlank() ? KmsResourceType.ALIAS.resource("aws/s3") : keyId;
        String owner = keyOwner(selected, region, callerRole, callerSession, serviceWriter);
        String arn = withOwner(owner, () -> kms.describeKey(selected, region).getArn());
        Map<String, String> context = new HashMap<>();
        if (providedContext != null) {
            providedContext.forEach((name, value) -> {
                if (!"aws:s3:arn".equalsIgnoreCase(name)) {
                    context.put(name, value);
                }
            });
        }
        context.put("aws:s3:arn", contextArn(resources, AwsRegions.partitionFor(region), bucket, object, bucketKey));
        if (serviceWriter != null) {
            for (IamAuthorizedActions.Forwarded use : uses) {
                serviceWriters.require(serviceWriter, use, arn, region, forwardedRequest(use.context(), context));
            }
        } else if (callerSession != null) {
            authorizeSession(callerSession, uses, arn, context, region);
        } else if (callerRole == null) {
            authorize(arn, "kms:GenerateDataKey", context, region);
        } else {
            authorizeRole(callerRole, uses, arn, context, region);
        }
        Map<String, Object> result = withOwner(owner,
                () -> kms.generateDataKey(arn, "AES_256", null, context, region));
        return new Material(envelope(arn, (byte[]) result.get("CiphertextBlob"), context),
                (byte[]) result.get("Plaintext"));
    }

    /**
     * The ARN S3 has a data key bound to: the object's, or its bucket's ({@code ofBucket}) with an S3 Bucket Key. An
     * object that is data another service keeps in the bucket, as {@code resources} finds it (null where none is),
     * has its place in that service's resource instead, which the key policies the S3 user guide gives for S3 Tables
     * name with {@code <table-or-table-bucket-arn>/*}
     * (<a href="https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-tables-kms-permissions.html">user guide</a>).
     */
    static String contextArn(IamConditionContextResolver resources, String partition, String bucket, String object,
                             boolean ofBucket) {
        String arn = S3ResourceArns.object(partition, bucket, object);
        return (resources == null ? Optional.<IamConditionContextResolver.HeldData>empty()
                : resources.heldData(PUT_OBJECT, arn))
                .map(held -> held.holder() + "/" + object)
                .orElseGet(() -> ofBucket ? S3ResourceArns.bucket(partition, bucket) : arn);
    }

    Material decrypt(S3KmsEnvelope envelope) {
        requireEnvelope(envelope);
        AwsArnUtils.Arn arn = AwsArnUtils.parse(envelope.keyArn());
        if (!decryptGranted(envelope.keyArn())) {
            authorize(envelope.keyArn(), "kms:Decrypt", envelope.encryptionContext(), arn.region());
        }
        return unwrap(envelope, arn);
    }

    private Material unwrap(S3KmsEnvelope envelope, AwsArnUtils.Arn arn) {
        byte[] key = withOwner(arn.accountId(),
                () -> kms.decryptAndResolveKey(envelope.wrappedKey(), envelope.encryptionContext(), arn.region(),
                        envelope.keyArn()).plaintext());
        return new Material(envelope, key);
    }

    Material nextBody(S3KmsEnvelope existing) {
        Material key = decrypt(existing);
        return new Material(envelope(existing.keyArn(), existing.wrappedKey(), existing.encryptionContext()),
                key.plaintextKey());
    }

    InputStream encrypt(InputStream body, Material material) {
        return S3KmsCipher.encrypt(body, material.plaintextKey(), material.envelope().noncePrefix());
    }

    InputStream decrypt(InputStream body, S3KmsEnvelope envelope, long size) {
        try (Material material = decrypt(envelope)) {
            return S3KmsCipher.decrypt(body, material.plaintextKey(), envelope.noncePrefix(), size);
        }
    }

    /**
     * As above, for a read made as {@code reader}, an identity no request is signed by (the one a CloudFormation stack
     * acts as), whose policies decide the {@code kms:Decrypt} S3 asks for.
     */
    InputStream decrypt(InputStream body, S3KmsEnvelope envelope, long size, Caller.Session reader) {
        requireEnvelope(envelope);
        AwsArnUtils.Arn arn = AwsArnUtils.parse(envelope.keyArn());
        authorizeSession(reader, IamAuthorizedActions.forwarded(GET_OBJECT), envelope.keyArn(),
                envelope.encryptionContext(), arn.region());
        try (Material material = unwrap(envelope, arn)) {
            return S3KmsCipher.decrypt(body, material.plaintextKey(), envelope.noncePrefix(), size);
        }
    }

    /**
     * As above, for a read an AWS service makes as itself, whose {@code kms:Decrypt} the key's policy has been found to
     * allow it ({@link S3Service#openObjectForService}): S3 asks for no identity's.
     */
    InputStream decryptAdmitted(InputStream body, S3KmsEnvelope envelope, long size) {
        requireEnvelope(envelope);
        try (Material material = unwrap(envelope, AwsArnUtils.parse(envelope.keyArn()))) {
            return S3KmsCipher.decrypt(body, material.plaintextKey(), envelope.noncePrefix(), size);
        }
    }

    /**
     * As {@link #decrypt(InputStream, S3KmsEnvelope, long)}, for the source of a replica S3 reads as the role
     * {@code replicationRole}, whose policies decide the {@code kms:Decrypt} S3 asks for.
     */
    InputStream decryptForReplica(InputStream body, S3KmsEnvelope envelope, long size, String replicationRole) {
        requireEnvelope(envelope);
        AwsArnUtils.Arn arn = AwsArnUtils.parse(envelope.keyArn());
        authorizeRole(Objects.requireNonNull(replicationRole),
                List.of(IamAuthorizedActions.forwarded(GET_OBJECT).getFirst()), envelope.keyArn(),
                envelope.encryptionContext(), arn.region());
        try (Material material = unwrap(envelope, arn)) {
            return S3KmsCipher.decrypt(body, material.plaintextKey(), envelope.noncePrefix(), size);
        }
    }

    /**
     * Checks the {@code kms:Decrypt} of {@link #decryptForReplica} for an object that is stored without an envelope,
     * as one encrypted with {@code aws:kms:dsse} is, by the key it names.
     */
    void authorizeReplicaRead(String bucket, String object, String keyId, String region, String replicationRole) {
        String selected = keyId == null || keyId.isBlank() ? KmsResourceType.ALIAS.resource("aws/s3") : keyId;
        String arn = withOwner(keyOwner(selected, region, replicationRole, null, null),
                () -> kms.describeKey(selected, region).getArn());
        authorizeRole(Objects.requireNonNull(replicationRole),
                List.of(IamAuthorizedActions.forwarded(GET_OBJECT).getFirst()), arn, Map.of("aws:s3:arn",
                        S3ResourceArns.object(AwsRegions.partitionFor(region), bucket, object)), region);
    }

    static long storedSize(long size, S3KmsEnvelope envelope) {
        return envelope == null ? size : S3KmsCipher.storedSize(size);
    }

    static void requireEnvelope(S3KmsEnvelope envelope) {
        if (envelope == null || envelope.version() != 1) {
            throw new AwsException("InvalidObjectState",
                    "This SSE-KMS object predates encrypted storage. Re-upload it with an available KMS key.", 403);
        }
    }

    private S3KmsEnvelope envelope(String arn, byte[] wrappedKey, Map<String, String> context) {
        byte[] prefix = new byte[S3KmsCipher.PREFIX_SIZE];
        random.nextBytes(prefix);
        return new S3KmsEnvelope(1, arn, wrappedKey, context, prefix);
    }

    /**
     * Whether the request is S3 Select's read of an object with the grant the select minted
     * ({@link S3SelectReadGrants}), of a version under the key the select was authorized to decrypt: the caller's
     * {@code kms:Decrypt} on that key was checked on the select, as on AWS S3 asks KMS for the one request, and the
     * grant's own policy allows the read alone. A grant's read under any other key is checked, and so refused.
     */
    private boolean decryptGranted(String keyArn) {
        String accessKey = request.getAccessKeyId();
        return selectReadGrants != null && accessKey != null && iam.isPreAuthorizedSession(accessKey)
                && selectReadGrants.snapshot(accessKey).map(S3SelectReadGrants.Snapshot::kmsKey)
                .filter(keyArn::equals).isPresent();
    }

    private String keyOwner(String selected, String region, String callerRole, Caller.Session callerSession,
                            ServiceWriter serviceWriter) {
        if (AwsArnUtils.looksLikeArn(selected)) {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(selected);
            if (!"kms".equals(arn.service()) || !region.equals(arn.region())
                    || !AwsRegions.partitionFor(region).equals(arn.partition())) {
                throw new AwsException("KMS.NotFoundException", "The KMS key is not in the bucket's region.", 400);
            }
            return arn.accountId();
        }
        if (serviceWriter != null) {
            return serviceWriter.sourceAccount();
        }
        if (callerSession != null && callerSession.session() != null) {
            return AwsArnUtils.parse(callerSession.session().principalArn()).accountId();
        }
        return callerRole == null ? callerAccount() : AwsArnUtils.parse(callerRole).accountId();
    }

    private <T> T withOwner(String account, Supplier<T> operation) {
        String previous = request.getAccountId();
        request.setAccountId(account);
        try {
            return operation.get();
        } catch (AwsException error) {
            throw new AwsException("KMS." + error.getErrorCode(), error.getMessage(), error.getHttpStatus());
        } finally {
            request.setAccountId(previous);
        }
    }

    private String callerAccount() {
        String accessKey = request.getAccessKeyId();
        if (accessKey != null && accessKey.matches("[0-9]{12}")) {
            return accessKey;
        }
        return accessKey == null ? regions.getAccountId()
                : iam.resolveAccountId(accessKey).orElse(regions.getAccountId());
    }

    /**
     * Checks the requests S3 makes to KMS for an operation made as the role {@code roleArn}, {@code uses}, such as the
     * {@code kms:GenerateDataKey} of a PutObject the generated table gives from the S3 user guide
     * ({@link IamAuthorizedActions#forwarded}): each on the key {@code keyArn}, with {@code encryptionContext}, the
     * pairs S3 sends. The role's policies and the key's decide it as
     * they decide the KMS requests any service makes for a role ({@link RoleResourceAccessAuthorizer#forwardedRefusal}),
     * refusing it as S3 refuses a caller KMS refuses.
     */
    private void authorizeRole(String roleArn, List<IamAuthorizedActions.Forwarded> uses, String keyArn,
                               Map<String, String> encryptionContext, String region) {
        if (!authorization.enforces()) {
            return;
        }
        for (IamAuthorizedActions.Forwarded use : uses) {
            roleAccess.forwardedRefusal(roleArn, use, keyArn, region,
                    forwardedRequest(use.context(), encryptionContext)).ifPresent(refusal -> {
                        throw new AwsException("AccessDenied", refusal, 403);
                    });
        }
    }

    /** As {@link #authorizeRole}, for an operation made as {@code caller}. */
    private void authorizeSession(Caller.Session caller, List<IamAuthorizedActions.Forwarded> uses, String keyArn,
                                  Map<String, String> encryptionContext, String region) {
        if (!authorization.enforces()) {
            return;
        }
        if (caller.policies() == null || caller.session() == null) {
            throw new AwsException("AccessDenied", "The request names no caller.", 403);
        }
        for (IamAuthorizedActions.Forwarded use : uses) {
            roleAccess.forwardedSessionRefusal(caller.policies(), caller.session(), use, keyArn, region,
                    forwardedRequest(use.context(), encryptionContext), request.getForwardedVia())
                    .ifPresent(refusal -> {
                        throw new AwsException("AccessDenied", refusal, 403);
                    });
        }
    }

    /** The body of the request S3 sends KMS: the table's member holding the pairs of {@code encryptionContext}. */
    private static ObjectNode forwardedRequest(IamAuthorizedActions.ForwardedContext table,
                                               Map<String, String> encryptionContext) {
        if (table == null) {
            return null;
        }
        ObjectNode request = JsonNodeFactory.instance.objectNode();
        ObjectNode pairs = request.putObject(table.member());
        encryptionContext.forEach(pairs::put);
        return request;
    }

    private void authorize(String keyArn, String action, Map<String, String> encryptionContext, String region) {
        String account = callerAccount();
        Map<String, List<String>> context = new HashMap<>();
        context.put("kms:ViaService", List.of("s3." + region + "." + AwsRegions.dnsSuffixFor(region)));
        context.put("kms:CallerAccount", List.of(account));
        context.put("aws:ViaAWSService", List.of("true"));
        // S3 asks for the key for its caller: after the service that sent the request with its caller's forward access
        // session, when one did.
        IamConditionContextResolver.putCalledVia(context,
                IamConditionContextResolver.calledViaChain(request.getForwardedVia(), ServicePrincipals.of("s3")));
        context.put("kms:EncryptionContextKeys", List.copyOf(encryptionContext.keySet()));
        for (Map.Entry<String, String> entry : encryptionContext.entrySet()) {
            context.put("kms:EncryptionContext:" + entry.getKey(), List.of(entry.getValue()));
        }
        KmsGrantConditions.putEncryptionContext(context, encryptionContext.keySet(), encryptionContext::get);
        String previousAccount = request.getAccountId();
        request.setAccountId(account);
        try {
            authorization.authorizeDelegatedResource(action, keyArn, context);
        } finally {
            request.setAccountId(previousAccount);
        }
    }
}
