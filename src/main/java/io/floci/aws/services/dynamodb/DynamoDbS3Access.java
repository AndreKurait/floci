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
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * What ImportTable reads from S3 for its caller: "You can import data from any Amazon S3 bucket you have permission to
 * read from", which takes {@code s3:ListBucket} on the bucket and {@code s3:GetObject} on its objects, and the use of
 * the AWS KMS key an object is encrypted with
 * (https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/S3DataImport.Requesting.html). The caller's
 * policies and the bucket's decide together, as they do for the caller's own request. With IAM enforcement off nothing
 * is checked.
 */
@ApplicationScoped
public class DynamoDbS3Access {

    private static final String DYNAMODB = ServicePrincipals.of("dynamodb");
    private static final String LIST_BUCKET = "s3:ListBucket";
    private static final String GET_OBJECT = "s3:GetObject";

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

    /** Reads S3 for one caller. A refusal is an {@link AwsException} with the code {@code AccessDenied}. */
    interface Reader {

        /** Whether policies decide each read, so that another account's bucket can be read by the grant of its own. */
        boolean checked();

        /** Refuses a caller who may not list the objects of {@code bucket} under {@code prefix}. */
        void requireMayList(String bucket, String prefix);

        /** Opens the object, once the caller may read it. */
        S3Service.ObjectRead open(String bucket, String key);
    }

    /** Reads whatever is asked, as with IAM enforcement off. */
    static Reader unchecked(S3Service s3) {
        return new Reader() {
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
        };
    }

    /**
     * The reads of {@code caller}, whose request in {@code region} is being served, for a thread that goes on in the
     * request's account after its answer. A caller who is nobody known is refused each of them.
     */
    Reader as(Caller caller, String region) {
        if (!enforcement.enforces()) {
            return unchecked(s3);
        }
        return switch (caller) {
            case Caller.Signer signer when signer.authorization() != null -> new SignerReader(
                    enforcement.forwardableCaller().orElse(null), regionResolver.getAccountId());
            case Caller.Role role -> roleAccess.role(role.roleArn())
                    .map(held -> new SessionReader(new Caller.Session(iam.resolvePrincipalContext(held.getArn()),
                            roleAccess.serviceSession(held)), region))
                    .orElseGet(() -> new SessionReader(null, region));
            case Caller.Session session when session.policies() != null && session.session() != null ->
                    new SessionReader(session, region);
            case null, default -> new SessionReader(null, region);
        };
    }

    private abstract class CheckedReader implements Reader {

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

        private void require(String action, String resource, Map<String, List<String>> context) {
            decide(action, resource, IamEnforcementFilter.withForwardedCall(context, DYNAMODB));
        }

        abstract void decide(String action, String resource, Map<String, List<String>> context);

        /** Opens the object with the caller's use of its AWS KMS key. */
        abstract S3Service.ObjectRead read(String bucket, String key);
    }

    /** Reads as the signer of the request, whose credential goes with it to the thread that reads. */
    private final class SignerReader extends CheckedReader {

        private final String accessKeyId;
        private final String accountId;

        private SignerReader(String accessKeyId, String accountId) {
            this.accessKeyId = accessKeyId;
            this.accountId = accountId;
        }

        @Override
        void decide(String action, String resource, Map<String, List<String>> context) {
            asSigner(() -> {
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
            return asSigner(() -> s3.openObject(bucket, key, null));
        }

        private <T> T asSigner(Supplier<T> call) {
            return RequestScopes.callAsCredential(accountId, accessKeyId, call);
        }
    }

    /** Reads as a session no request is signed by: a role's, or the identity a CloudFormation stack acts as. */
    private final class SessionReader extends CheckedReader {

        private final Caller.Session session;
        private final String region;

        /** {@code session} is null for nobody known. */
        private SessionReader(Caller.Session session, String region) {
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
    }

    private static AwsException denied(String message) {
        return new AwsException("AccessDenied", message, 403);
    }
}
