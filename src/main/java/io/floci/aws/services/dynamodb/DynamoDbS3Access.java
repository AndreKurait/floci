package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.s3.S3ConditionKeys;
import io.floci.aws.services.s3.S3ObjectActions;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.PutObjectOptions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * What DynamoDB asks of S3 for its caller. ImportTable reads: "You can import data from any Amazon S3 bucket you have
 * permission to read from", which takes {@code s3:ListBucket} on the bucket and {@code s3:GetObject} on its objects
 * (https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/S3DataImport.Requesting.html).
 * ExportTableToPointInTime writes: "You can export your table data to any Amazon S3 bucket you have permission to write
 * to", for which the caller's policy "needs to allow" {@link #EXPORT}
 * (https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/S3DataExport_Requesting.html). StartBulkPutItems
 * reads as an import does and writes its output with {@link #BULK_OUTPUT}, all "with the credentials of the IAM principal
 * that calls StartBulkPutItems"
 * (https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/BulkPutItems.Output.html). Each takes the use of the
 * AWS KMS key an object is encrypted with. The caller's policies and the bucket's decide together, as they do for the
 * caller's own request. With IAM enforcement off nothing is checked.
 */
@ApplicationScoped
public class DynamoDbS3Access {

    private static final String DYNAMODB = ServicePrincipals.of("dynamodb");
    private static final String LIST_BUCKET = "s3:ListBucket";
    private static final String GET_OBJECT = "s3:GetObject";
    private static final String PUT_OBJECT = "s3:PutObject";
    /** The actions an export needs on each object it writes. */
    static final List<String> EXPORT = List.of(PUT_OBJECT, "s3:AbortMultipartUpload", "s3:PutObjectAcl");
    /** The actions a bulk operation needs on its manifest and its reports. */
    static final List<String> BULK_OUTPUT = List.of(PUT_OBJECT, "s3:AbortMultipartUpload");

    private final IamEnforcementFilter enforcement;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final IamConditionContextResolver conditions;
    private final IamService iam;
    private final S3Service s3;
    private final RegionResolver regionResolver;

    @Inject
    public DynamoDbS3Access(IamEnforcementFilter enforcement, RoleResourceAccessAuthorizer roleAccess,
                            IamConditionContextResolver conditions, IamService iam, S3Service s3,
                            RegionResolver regionResolver) {
        this.enforcement = enforcement;
        this.roleAccess = roleAccess;
        this.conditions = conditions;
        this.iam = iam;
        this.s3 = s3;
        this.regionResolver = regionResolver;
    }

    /**
     * How S3 encrypts the objects of a request that names {@code algorithm}, {@code AES256} or {@code KMS}, and the key;
     * as the bucket says when it names none.
     */
    static PutObjectOptions encryption(String algorithm, String kmsKeyId) {
        PutObjectOptions options = new PutObjectOptions();
        if ("KMS".equals(algorithm)) {
            options.withServerSideEncryption("aws:kms").withSseKmsKeyId(kmsKeyId);
        } else if (algorithm != null) {
            options.withServerSideEncryption(algorithm);
        }
        return options;
    }

    /** Asks S3 for one caller. A refusal is an {@link AwsException} with the code {@code AccessDenied}. */
    interface Requests {

        /** Whether policies decide each request, so that another account's bucket can be used by its policy's grant. */
        boolean checked();

        /** Refuses a caller who may not list the objects of {@code bucket} under {@code prefix}. */
        void requireMayList(String bucket, String prefix);

        /** Opens the object, once the caller may read it. */
        S3Service.ObjectRead open(String bucket, String key);

        /**
         * Runs {@code write}, which writes the object encrypted as {@code encryption} says, once the caller may perform
         * each of {@code actions} on it.
         */
        <T> T write(List<String> actions, String bucket, String key, PutObjectOptions encryption, Supplier<T> write);
    }

    /** Does whatever is asked, as with IAM enforcement off. */
    static Requests unchecked(S3Service s3) {
        return new Requests() {
            @Override
            public boolean checked() {
                return false;
            }

            @Override
            public void requireMayList(String bucket, String prefix) {
            }

            @Override
            public S3Service.ObjectRead open(String bucket, String key) {
                return s3.openObject(bucket, key, null);
            }

            @Override
            public <T> T write(List<String> actions, String bucket, String key, PutObjectOptions encryption,
                               Supplier<T> write) {
                return write.get();
            }
        };
    }

    /**
     * The requests for {@code caller}, whose own request in {@code region} is being served, for a thread that goes on in
     * the request's account after its answer. A caller who is nobody known is refused each of them.
     */
    Requests as(Caller caller, String region) {
        if (!enforcement.enforces()) {
            return unchecked(s3);
        }
        return switch (caller) {
            case Caller.Signer signer when signer.authorization() != null -> new SignerRequests(
                    enforcement.forwardableCaller().orElse(null), regionResolver.getAccountId());
            case Caller.Role role -> roleAccess.role(role.roleArn())
                    .map(held -> new SessionRequests(new Caller.Session(iam.resolvePrincipalContext(held.getArn()),
                            roleAccess.serviceSession(held)), region))
                    .orElseGet(() -> new SessionRequests(null, region));
            case Caller.Session session when session.policies() != null && session.session() != null ->
                    new SessionRequests(session, region);
            case null, default -> new SessionRequests(null, region);
        };
    }

    private abstract class CheckedRequests implements Requests {

        @Override
        public boolean checked() {
            return true;
        }

        @Override
        public void requireMayList(String bucket, String prefix) {
            require(LIST_BUCKET, S3ResourceArns.bucket(s3.bucketPartition(bucket), bucket),
                    S3ConditionKeys.listing(prefix));
        }

        @Override
        public S3Service.ObjectRead open(String bucket, String key) {
            String object = S3ResourceArns.object(s3.bucketPartition(bucket), bucket, key);
            require(GET_OBJECT, object, conditions.existingObjectTags(GET_OBJECT, object));
            return read(bucket, key);
        }

        /** A policy may ask for the encryption, which the write names, as it may of a PutObject the caller sends. */
        @Override
        public <T> T write(List<String> actions, String bucket, String key, PutObjectOptions encryption,
                           Supplier<T> write) {
            String object = S3ResourceArns.object(s3.bucketPartition(bucket), bucket, key);
            Map<String, List<String>> named = conditions.withFoundResourceArns(PUT_OBJECT,
                    S3ObjectActions.encryptionConditions(encryption.getServerSideEncryption(),
                            encryption.getSseKmsKeyId()), null, s3.findBucketRegion(bucket).orElse(null));
            for (String action : actions) {
                require(action, object, PUT_OBJECT.equals(action) ? named : Map.of());
            }
            return asCaller(write);
        }

        private void require(String action, String resource, Map<String, List<String>> context) {
            decide(action, resource, IamEnforcementFilter.withForwardedCall(context, DYNAMODB));
        }

        abstract void decide(String action, String resource, Map<String, List<String>> context);

        /** Opens the object with the caller's use of its AWS KMS key. */
        abstract S3Service.ObjectRead read(String bucket, String key);

        /** Runs {@code call} with the caller's use of the AWS KMS key S3 needs for it. */
        abstract <T> T asCaller(Supplier<T> call);
    }

    /** Asks as the signer of the request, whose credential goes with it to the thread that asks. */
    private final class SignerRequests extends CheckedRequests {

        private final String accessKeyId;
        private final String accountId;

        private SignerRequests(String accessKeyId, String accountId) {
            this.accessKeyId = accessKeyId;
            this.accountId = accountId;
        }

        @Override
        void decide(String action, String resource, Map<String, List<String>> context) {
            asCaller(() -> {
                try {
                    enforcement.authorizeDelegatedResource(action, resource, context);
                } catch (AwsException refusal) {
                    // A credential that expired or was deactivated since the request reads no more either.
                    throw denied(refusal.getMessage());
                }
                return null;
            });
        }

        @Override
        S3Service.ObjectRead read(String bucket, String key) {
            return asCaller(() -> s3.openObject(bucket, key, null));
        }

        @Override
        <T> T asCaller(Supplier<T> call) {
            return RequestScopes.callAsCredential(accountId, accessKeyId, call);
        }
    }

    /** Asks as a session no request is signed by: a role's, or the identity a CloudFormation stack acts as. */
    private final class SessionRequests extends CheckedRequests {

        private final Caller.Session session;
        private final String region;

        /** {@code session} is null for nobody known. */
        private SessionRequests(Caller.Session session, String region) {
            this.session = session;
            this.region = region;
        }

        @Override
        void decide(String action, String resource, Map<String, List<String>> context) {
            if (session == null) {
                throw denied("The request names no caller.");
            }
            roleAccess.sessionRefusal(session.policies(), session.session(), action, resource, region,
                    conditions.withResourceContext(context, action, resource), null).ifPresent(refusal -> {
                        throw denied(refusal);
                    });
        }

        @Override
        S3Service.ObjectRead read(String bucket, String key) {
            return s3.openObjectAs(session, bucket, key, null);
        }

        /** S3 takes no session to write as: with no credential, it is refused a customer managed key. */
        @Override
        <T> T asCaller(Supplier<T> call) {
            return RequestScopes.callAsCredential(regionResolver.getAccountId(), null, call);
        }
    }

    private static AwsException denied(String message) {
        return new AwsException("AccessDenied", message, 403);
    }
}
