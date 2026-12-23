package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.s3.S3ObjectActions;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Reads a package from S3 for a caller of Lambda that has the permissions the read needs: "To publish a layer version
 * from an object in Amazon S3, Lambda reads the object with the principal's credentials. The principal needs permission
 * for the {@code s3:GetObject} action on the object. If you specify an object version, the principal also needs
 * permission for the {@code s3:GetObjectVersion} action" (Lambda Developer Guide, "Controlling access to Lambda
 * layers"). The guide names no principal for a function's code, which is held to the same. The principal is the signer
 * of the request, or the identity a CloudFormation stack acts as. Its own policies, those of its session and the
 * bucket's decide together, as they do for its own GetObject. With IAM enforcement off, nothing is checked.
 */
@ApplicationScoped
public class LambdaPackageAccess {

    private static final String GET_OBJECT = "s3:GetObject";
    private static final String GET_OBJECT_VERSION = "s3:GetObjectVersion";
    private static final String LAMBDA = ServicePrincipals.of("lambda");

    private final IamEnforcementFilter enforcement;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final IamConditionContextResolver conditions;
    private final S3Service s3Service;
    private final RegionResolver regionResolver;

    @Inject
    public LambdaPackageAccess(IamEnforcementFilter enforcement, RoleResourceAccessAuthorizer roleAccess,
                               IamConditionContextResolver conditions, S3Service s3Service,
                               RegionResolver regionResolver) {
        this.enforcement = enforcement;
        this.roleAccess = roleAccess;
        this.conditions = conditions;
        this.s3Service = s3Service;
        this.regionResolver = regionResolver;
    }

    /** What is done with an open object. It closes it. */
    interface Reader<T> {
        T read(S3Service.ObjectRead object) throws IOException;
    }

    /**
     * Reads for {@code caller} from the account the request is in now, that of its credentials, also once Lambda acts
     * in another: an UpdateFunctionCode on another account's function runs in that account, while the caller's
     * permissions, and its buckets where names are per account, are those of its own.
     */
    Reads as(Caller caller) {
        return new Reads(caller, regionResolver.getAccountId());
    }

    /** What is read for one caller ({@link LambdaPackageAccess#as}). */
    final class Reads {

        private final Caller caller;
        private final String account;

        private Reads(Caller caller, String account) {
            this.caller = caller;
            this.account = account;
        }

        /** {@link LambdaPackageAccess#read}, in the caller's account. */
        <T> T read(String what, String bucket, String key, String versionId, String region, Reader<T> reader) {
            return inCallersAccount(() ->
                    LambdaPackageAccess.this.read(caller, what, bucket, key, versionId, region, reader));
        }

        <T> T inCallersAccount(Supplier<T> call) {
            return RequestScopes.callInAccount(account, null, call);
        }
    }

    /**
     * Has {@code reader} read the object {@code key} of {@code bucket}, or its version {@code versionId}, null for the
     * current one, for {@code caller}. {@code what} names the package in the error for an object that cannot be read.
     *
     * @throws AwsException {@code AccessDeniedException} when the caller may not read the object or use its KMS key, or
     *         is nobody known; {@code InvalidParameterValueException} when it cannot be read
     */
    <T> T read(Caller caller, String what, String bucket, String key, String versionId, String region,
               Reader<T> reader) {
        requireReadable(caller, bucket, key, versionId, region);
        try {
            return reader.read(caller instanceof Caller.Session session
                    ? s3Service.openObjectAs(session, bucket, key, versionId)
                    : s3Service.openObject(bucket, key, versionId));
        } catch (Exception e) {
            // S3 asks AWS KMS for the object's key as the caller when it is opened.
            if (e instanceof AwsException error && isRefusal(error)) {
                throw refused(error.getMessage());
            }
            throw new AwsException("InvalidParameterValueException",
                    "Unable to fetch " + what + " from s3://" + bucket + "/" + key + ": " + e.getMessage(), 400);
        }
    }

    private void requireReadable(Caller caller, String bucket, String key, String versionId, String region) {
        if (!enforcement.enforces()) {
            return;
        }
        String object = S3ResourceArns.object(s3Service.bucketPartition(bucket), bucket, key);
        requireMay(caller, GET_OBJECT, object, versionId, region);
        if (versionId != null) {
            requireMay(caller, GET_OBJECT_VERSION, object, versionId, region);
        }
    }

    private void requireMay(Caller caller, String action, String object, String versionId, String region) {
        Map<String, List<String>> call = IamEnforcementFilter.withForwardedCall(
                conditions.existingObjectTags(action, object, versionId), LAMBDA);
        if (GET_OBJECT_VERSION.equals(action)) {
            call.putAll(S3ObjectActions.versionConditions(action, versionId));
        }
        switch (caller) {
            case Caller.Signer signer -> {
                try {
                    enforcement.authorizeDelegatedResource(action, object, call);
                } catch (AwsException error) {
                    throw isRefusal(error) ? refused(error.getMessage()) : error;
                }
            }
            case Caller.Session session when session.policies() != null && session.session() != null ->
                    roleAccess.sessionRefusal(session.policies(), session.session(), action, object, region,
                            conditions.withResourceContext(call, action, object), null).ifPresent(refusal -> {
                                throw refused(refusal);
                            });
            case null, default -> throw refused("The request names no caller.");
        }
    }

    private static boolean isRefusal(AwsException error) {
        return "AccessDenied".equals(error.getErrorCode());
    }

    /** Lambda's answer to a caller refused the read: no AWS page gives its message, so S3's own stands in for it. */
    private static AwsException refused(String message) {
        return new AwsException("AccessDeniedException", message, 403);
    }
}
