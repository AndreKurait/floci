package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.s3.S3ConditionKeys;
import io.floci.aws.services.s3.S3ObjectActions;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.PutObjectOptions;
import io.floci.aws.services.s3.model.S3Object;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Decides the requests a bulk put items operation, an import and an export have DynamoDB make to Amazon S3 as their
 * caller while they run. The DynamoDB developer guide's import and export pages give the policy of a caller starting
 * one, its Amazon S3 actions beside the operation ("You can import data from any Amazon S3 bucket you have permission
 * to read from"), which the generated table gives ImportTable and ExportTableToPointInTime
 * ({@link IamAuthorizedActions#callerRequests}). For a bulk put items operation the guide says: "DynamoDB uses the
 * caller's credentials to access Amazon S3, so the caller's principal, not a DynamoDB service principal, needs bucket
 * access", the actions it lists for the input and the output, which the generated table gives StartBulkPutItems by the
 * member naming each ({@link IamAuthorizedActions#callerRunRequests}), and "the operation fails with S3AccessDenied".
 * Each such request is S3's own, so the requests S3 makes to AWS KMS as its caller for it are the caller's to make too
 * ({@link IamAuthorizedActions#forwarded}): a read of an object under a KMS key needs {@code kms:Decrypt} on the key, a
 * write under one {@code kms:GenerateDataKey}, as the bulk page's {@code AllowKMSAccess} statement grants "If you use
 * AWS KMS encryption on the Amazon S3 objects", and the import page asks "make sure that the role or user initiating
 * the import has access to decrypt using the AWS KMS key". The bulk page also says "DynamoDB checks the
 * caller's permissions again while the operation runs", which the generated table gives StartBulkPutItems
 * ({@link IamAuthorizedActions#callerRunChecks}) with the code a lost one fails the operation with; the guide's table
 * of failure codes gives the code of a lost key "an AWS KMS key for the table or the Amazon S3 objects", so the
 * generated check fails a refused request S3 makes to AWS KMS for an object with it too
 * ({@link IamAuthorizedActions.RunCheck#failsThrough}). An operation another service calls as a role it acts as (an
 * API Gateway integration's, a Step Functions task's) has that role as its caller ({@link #asRole}), and an import a
 * CloudFormation stack makes the identity the stack acts as ({@link #callerOf}). S3 is asked as the caller too, so that
 * the AWS KMS key of an object is used by the caller or not at all ({@link S3Caller}).
 */
@ApplicationScoped
public class DynamoDbCallerAccess {

    static final String OPERATION = "StartBulkPutItems";
    static final String IMPORT_OPERATION = "ImportTable";
    static final String EXPORT_OPERATION = "ExportTableToPointInTime";
    static final String INPUT = "InputS3Configuration";
    static final String OUTPUT = "OutputS3Configuration";
    private static final String NAMESPACE = "dynamodb";
    private static final String PRINCIPAL = ServicePrincipals.of(NAMESPACE);
    private static final String LIST_BUCKET = "s3:ListBucket";
    private static final String GET_OBJECT = "s3:GetObject";
    private static final String PUT_OBJECT = "s3:PutObject";
    private static final Optional<String> NAMES_NOBODY = Optional.of("The request names no caller.");
    private static final ThreadLocal<Caller> ROLE_CALLER = new ThreadLocal<>();

    private final IamEnforcementFilter iamEnforcement;
    private final S3Service s3Service;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final IamConditionContextResolver conditions;
    private final IamService iam;
    private final RequestContext requestContext;

    @Inject
    public DynamoDbCallerAccess(IamEnforcementFilter iamEnforcement, S3Service s3Service,
                                RoleResourceAccessAuthorizer roleAccess, IamConditionContextResolver conditions,
                                IamService iam, RequestContext requestContext) {
        this.iamEnforcement = iamEnforcement;
        this.s3Service = s3Service;
        this.roleAccess = roleAccess;
        this.conditions = conditions;
        this.iam = iam;
        this.requestContext = requestContext;
    }

    /**
     * How S3 encrypts the objects of a request that names {@code algorithm}, {@code AES256} or {@code KMS}, and the
     * key; as the bucket says when it names none.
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

    /**
     * Runs {@code call}, an operation another service calls in {@code region} as the role {@code roleArn} it acts
     * as, with the role as the caller the operation reads and writes as ({@link #currentCaller}): each request it
     * makes as its caller decided for the role ({@link RoleResourceAccessAuthorizer#requestCheck}), as is each S3
     * makes to AWS KMS for one ({@link RoleResourceAccessAuthorizer#forwardedRequestCheck}), and what it checks again
     * while it runs ({@link RoleResourceAccessAuthorizer#operationRecheck}). The import page asks "make sure that the
     * role or user initiating the import has access to decrypt using the AWS KMS key". A null role is refused each.
     */
    <T> T asRole(String roleArn, String region, Callable<T> call) throws Exception {
        Caller previous = ROLE_CALLER.get();
        ROLE_CALLER.set(callerOf(ForwardedRequestAuthorizer.Caller.role(roleArn), region));
        try {
            return call.call();
        } finally {
            if (previous == null) {
                ROLE_CALLER.remove();
            } else {
                ROLE_CALLER.set(previous);
            }
        }
    }

    /**
     * The caller of the current request, as an operation it starts reads and writes as it: decided on the worker's
     * thread after the request was answered, against the policies IAM holds when asked
     * ({@link IamEnforcementFilter#callerRequestCheck}, {@link IamEnforcementFilter#forwardedRequestCheck}), and
     * checked again for what it started ({@link IamEnforcementFilter#operationRecheck}); the role of an operation
     * another service calls as it ({@link #asRole}). A request that names nobody is refused each of them. Unchecked
     * with IAM enforcement off.
     */
    Caller currentCaller() {
        Caller role = ROLE_CALLER.get();
        if (role != null) {
            return role;
        }
        if (!iamEnforcement.enforces()) {
            return Caller.UNCHECKED;
        }
        return iamEnforcement.forwardableCaller()
                .map(accessKeyId -> new Caller(iamEnforcement.callerRequestCheck(),
                        iamEnforcement.forwardedRequestCheck(), s3Service::forwardedKmsRequest,
                        iamEnforcement.operationRecheck(), new SignerS3Caller(accessKeyId)))
                .orElseGet(this::nobody);
    }

    /**
     * {@link #currentCaller} for an operation served for {@code caller} in {@code region}, which says who it is served
     * for where no request names it: the role another service calls it as, or the identity a CloudFormation stack acts
     * as, which signs no request here. A caller who is nobody known is refused each request. Unchecked with IAM
     * enforcement off.
     */
    Caller callerOf(ForwardedRequestAuthorizer.Caller caller, String region) {
        if (!iamEnforcement.enforces()) {
            return Caller.UNCHECKED;
        }
        return switch (caller) {
            case ForwardedRequestAuthorizer.Caller.Signer signer when signer.authorization() != null ->
                    currentCaller();
            case ForwardedRequestAuthorizer.Caller.Role role when role.roleArn() != null ->
                    roleCaller(role.roleArn(), region);
            case ForwardedRequestAuthorizer.Caller.Session session
                    when session.policies() != null && session.session() != null -> sessionCaller(session, region);
            case null, default -> nobody();
        };
    }

    private Caller roleCaller(String roleArn, String region) {
        ForwardedRequestAuthorizer.Caller.Session session = roleAccess.role(roleArn)
                .map(role -> new ForwardedRequestAuthorizer.Caller.Session(iam.resolvePrincipalContext(role.getArn()),
                        roleAccess.serviceSession(role)))
                .orElse(null);
        return new Caller(roleAccess.requestCheck(roleArn, region), roleAccess.forwardedRequestCheck(roleArn),
                s3Service::forwardedKmsRequest, roleAccess.operationRecheck(roleArn, region),
                new SessionS3Caller(session));
    }

    /**
     * {@code session} as a caller. S3 asks AWS KMS for an object's key as the session itself when it opens the object
     * ({@link S3Caller#open}), so nothing is asked of KMS before it. A session starts no operation the service checks
     * again while it runs, so such a check is refused.
     */
    private Caller sessionCaller(ForwardedRequestAuthorizer.Caller.Session session, String region) {
        IamEnforcementFilter.CallerRequestCheck check = (endpoint, action, resource, requestKeys) -> {
            Map<String, List<String>> keys = new HashMap<>(requestKeys);
            IamConditionContextResolver.putForwardedCallValues(keys);
            IamConditionContextResolver.putForwardingService(keys, endpoint);
            return roleAccess.sessionRefusal(session.policies(), session.session(), action, resource, region,
                    conditions.withResourceContext(keys, action, resource), null);
        };
        return new Caller(check, IamEnforcementFilter.ForwardedRequestCheck.UNCHECKED, s3Service::forwardedKmsRequest,
                new RefusedRecheck(), new SessionS3Caller(session));
    }

    /** The caller of a request that names nobody IAM can tell: each request is refused. */
    private Caller nobody() {
        return new Caller((endpoint, action, resource, requestKeys) -> NAMES_NOBODY,
                (calledVia, use, name, account, region, request) -> NAMES_NOBODY, s3Service::forwardedKmsRequest,
                new RefusedRecheck(), new SessionS3Caller(null));
    }

    private static final class RefusedRecheck implements IamEnforcementFilter.OperationRecheck {

        @Override
        public Optional<String> action(String action, String resource) {
            return NAMES_NOBODY;
        }

        @Override
        public Optional<String> held(IamAuthorizedActions.HeldUse held, String resource) {
            return NAMES_NOBODY;
        }
    }

    /**
     * What a request an operation makes to S3 says that a policy may ask for: the prefix a listing is of, and the
     * encryption a write names. Null for what the request does not say.
     */
    record S3Request(String prefix, PutObjectOptions encryption) {

        private static final S3Request PLAIN = new S3Request(null, null);

        static S3Request listing(String prefix) {
            return new S3Request(prefix, null);
        }

        static S3Request writing(PutObjectOptions encryption) {
            return new S3Request(null, encryption);
        }
    }

    /**
     * How S3 is asked as a caller, on the thread the operation runs on, which no request is signed on. S3 asks AWS KMS
     * for the key of an object as its own caller, and refuses nobody a customer managed key, so an object under one is
     * read and written as the caller the operation runs for.
     */
    interface S3Caller {

        /** Asks S3 as the thread does, with nothing to decide, as with IAM enforcement off. */
        S3Caller UNCHECKED = new S3Caller() {
            @Override
            public String resource(String arn) {
                return arn;
            }

            @Override
            public Map<String, List<String>> conditions(String action, String arn, S3Request request) {
                return Map.of();
            }

            @Override
            public S3Service.ObjectRead open(S3Service s3, String bucket, String key) {
                return s3.openObject(bucket, key, null);
            }

            @Override
            public <T> T write(PutObjectOptions options, Function<PutObjectOptions, T> write) {
                return write.apply(options);
            }
        };

        /** The bucket or object {@code arn} names, by the ARN the caller's own request is decided on. */
        String resource(String arn);

        /** The condition keys {@code action} on {@code arn} has of S3's own, as the caller's own request has them. */
        Map<String, List<String>> conditions(String action, String arn, S3Request request);

        /** Opens the object with the caller's use of its AWS KMS key. */
        S3Service.ObjectRead open(S3Service s3, String bucket, String key);

        /** Runs {@code write} on the options to write with, for the caller's use of the AWS KMS key they name. */
        <T> T write(PutObjectOptions options, Function<PutObjectOptions, T> write);
    }

    private abstract class DecidedS3Caller implements S3Caller {

        /** In the partition of the bucket's own Region, as a policy names it ({@link S3Service#bucketPartition}). */
        @Override
        public String resource(String arn) {
            String bucket = S3ResourceArns.bucketOf(arn);
            String key = S3ResourceArns.keyOf(arn);
            String partition = s3Service.bucketPartition(bucket);
            return partition == null ? arn : key == null ? S3ResourceArns.bucket(partition, bucket)
                    : S3ResourceArns.object(partition, bucket, key);
        }

        @Override
        public Map<String, List<String>> conditions(String action, String arn, S3Request request) {
            Map<String, List<String>> keys = switch (action) {
                case LIST_BUCKET -> S3ConditionKeys.listing(request.prefix());
                case GET_OBJECT -> conditions.existingObjectTags(action, arn);
                case PUT_OBJECT -> request.encryption() == null ? null : conditions.withFoundResourceArns(action,
                        S3ObjectActions.encryptionConditions(request.encryption().getServerSideEncryption(),
                                request.encryption().getSseKmsKeyId()), null,
                        s3Service.findBucketRegion(S3ResourceArns.bucketOf(arn)).orElse(null));
                default -> null;
            };
            return keys == null ? Map.of() : keys;
        }
    }

    /**
     * The signer of the current request, whose credentials go with it to the thread that asks, with the address the
     * request came from. What S3 asks AWS KMS for the signer is called via DynamoDB first and then S3.
     */
    private final class SignerS3Caller extends DecidedS3Caller {

        private final String accountId = requestContext.getAccountId();
        private final String region = requestContext.getRegion();
        private final String sessionToken = requestContext.getSessionToken();
        private final Map<String, List<String>> connectionKeys = requestContext.getForwardedConnectionKeys();
        private final String accessKeyId;

        private SignerS3Caller(String accessKeyId) {
            this.accessKeyId = accessKeyId;
        }

        @Override
        public S3Service.ObjectRead open(S3Service s3, String bucket, String key) {
            return asSigner(() -> s3.openObject(bucket, key, null));
        }

        @Override
        public <T> T write(PutObjectOptions options, Function<PutObjectOptions, T> write) {
            return asSigner(() -> write.apply(options));
        }

        private <T> T asSigner(Supplier<T> call) {
            return RequestScopes.callAsCaller(accountId, region, accessKeyId, sessionToken,
                    () -> requestContext.callServing(null, PRINCIPAL,
                            () -> requestContext.callWithForwardedConnectionKeys(connectionKeys, call)));
        }
    }

    /**
     * A session no request is signed by: a role's, or the identity a CloudFormation stack acts as; null for nobody
     * known. S3 is given no credential, so what takes no session (a multipart upload) is refused a customer managed
     * key.
     */
    private final class SessionS3Caller extends DecidedS3Caller {

        private final ForwardedRequestAuthorizer.Caller.Session session;

        private SessionS3Caller(ForwardedRequestAuthorizer.Caller.Session session) {
            this.session = session;
        }

        @Override
        public S3Service.ObjectRead open(S3Service s3, String bucket, String key) {
            return withoutCredential(() -> session == null ? s3.openObject(bucket, key, null)
                    : s3.openObjectAs(session, bucket, key, null));
        }

        @Override
        public <T> T write(PutObjectOptions options, Function<PutObjectOptions, T> write) {
            return withoutCredential(() -> write.apply(session == null ? options
                    : options.withCallerSession(session)));
        }

        private <T> T withoutCredential(Supplier<T> call) {
            return RequestScopes.callAsService(null, null,
                    () -> requestContext.callServing(null, PRINCIPAL, call));
        }
    }

    /**
     * A caller an operation reads and writes Amazon S3 as: {@code check} deciding each request it makes, called via the
     * service the table says makes it, and {@code forwarded} each S3 makes to AWS KMS for one, called via that service
     * and then S3, with the body {@code keyRequest} writes for a key; {@code recheck} asking again what the
     * operation's start decided; {@code s3} asking S3 as the caller, and giving each request the condition keys S3
     * does.
     */
    record Caller(IamEnforcementFilter.CallerRequestCheck check,
                  IamEnforcementFilter.ForwardedRequestCheck forwarded,
                  BiFunction<IamAuthorizedActions.ForwardedContext, S3Service.NamedKmsKey, JsonNode> keyRequest,
                  IamEnforcementFilter.OperationRecheck recheck, S3Caller s3) {

        static final Caller UNCHECKED = new Caller(IamEnforcementFilter.CallerRequestCheck.UNCHECKED,
                IamEnforcementFilter.ForwardedRequestCheck.UNCHECKED, (context, key) -> null,
                IamEnforcementFilter.OperationRecheck.UNCHECKED);

        /** For this package's tests, whose S3 is asked as the thread is. */
        Caller(IamEnforcementFilter.CallerRequestCheck check, IamEnforcementFilter.ForwardedRequestCheck forwarded,
               BiFunction<IamAuthorizedActions.ForwardedContext, S3Service.NamedKmsKey, JsonNode> keyRequest,
               IamEnforcementFilter.OperationRecheck recheck) {
            this(check, forwarded, keyRequest, recheck, S3Caller.UNCHECKED);
        }

        /** Whether policies decide each request, so that another account's bucket can be used by its policy's grant. */
        boolean checked() {
            return check != IamEnforcementFilter.CallerRequestCheck.UNCHECKED;
        }

        /**
         * Throws, with the code the table gives it as its error code and the refusal as its message, for the first of
         * what the service checks again of the caller while the operation runs that it no longer allows, in the
         * table's order: each action on {@code table}, the table the operation writes to, and the requests the
         * operation makes to another service on what the table holds (its customer managed key's).
         */
        void requireStillAllowed(String table) {
            for (IamAuthorizedActions.RunCheck check : IamAuthorizedActions.callerRunChecks(NAMESPACE, OPERATION)) {
                if (check.describes(table)) {
                    lost(check, recheck.action(check.action(), table));
                }
                for (IamAuthorizedActions.HeldUse held : IamAuthorizedActions.heldUses(NAMESPACE + ":" + OPERATION)) {
                    if (check.asksAgain(held)) {
                        lost(check, recheck.held(held, table));
                    }
                }
            }
        }

        private static void lost(IamAuthorizedActions.RunCheck check, Optional<String> refusal) {
            if (refusal.isPresent()) {
                throw new OperationFailure(check.failureCode(), refusal.get());
            }
        }

        /**
         * Throws S3's {@code AccessDenied}, the refusal its message, for the first request made on {@code arn} for what
         * the member {@code member} of the StartBulkPutItems request names that the caller may not make: each the
         * table gives the member whose ARN formats describe {@code arn}, in its order.
         */
        void requireAllowed(String member, String arn) {
            requireAllowed(member, arn, S3Request.PLAIN);
        }

        /** As {@link #requireAllowed(String, String)}, for a request that says {@code sent}. */
        void requireAllowed(String member, String arn, S3Request sent) {
            requireEach(describing(member, arn), arn, sent);
        }

        /**
         * Throws S3's {@code AccessDenied}, the refusal its message, for the first request {@code operation} makes on
         * {@code arn} that the caller may not make: each the table gives the operation
         * ({@link IamAuthorizedActions#callerRequests}) whose ARN formats describe {@code arn}, in its order.
         */
        void requireRequestAllowed(String operation, String arn) {
            requireRequestAllowed(operation, arn, S3Request.PLAIN);
        }

        /** As {@link #requireRequestAllowed(String, String)}, for a request that says {@code sent}. */
        void requireRequestAllowed(String operation, String arn, S3Request sent) {
            requireEach(requested(operation, arn), arn, sent);
        }

        /** Throws S3's {@code AccessDenied}, the refusal its message, for the first of {@code requests} refused. */
        private void requireEach(List<IamAuthorizedActions.RunRequest> requests, String arn, S3Request sent) {
            if (requests.isEmpty()) {
                return;
            }
            String resource = s3.resource(arn);
            for (IamAuthorizedActions.RunRequest request : requests) {
                refuse(check.refusal(request.endpoint(), request.action(), resource,
                        s3.conditions(request.action(), resource, sent)));
            }
        }

        /**
         * Throws, the refusal its message, for the first request S3 makes to AWS KMS as the caller, for those
         * {@link #requireAllowed(String, String)} decides, that the caller may not make, on {@code key}: the KMS key
         * the object is read or written under, null for none, as {@link S3Service#objectKmsKey(S3Object)} and
         * {@link S3Service#creationKmsKey} answer. It fails the operation with the code of the check the table fails
         * it through ({@link IamAuthorizedActions.RunCheck#failsThrough}), and is S3's {@code AccessDenied} where
         * none does. The key is looked up only where a request is decided on it, so never with IAM enforcement off.
         */
        void requireKeyAllowed(String member, String arn, Supplier<S3Service.NamedKmsKey> key) {
            requireKeys(OPERATION, describing(member, arn), arn, key);
        }

        /**
         * As {@link #requireKeyAllowed}, for the requests {@link #requireRequestAllowed} decides for
         * {@code operation}: a refusal is S3's {@code AccessDenied} unless the table has the operation checked again
         * through the request.
         */
        void requireRequestKeyAllowed(String operation, String arn, Supplier<S3Service.NamedKmsKey> key) {
            requireKeys(operation, requested(operation, arn), arn, key);
        }

        private void requireKeys(String operation, List<IamAuthorizedActions.RunRequest> requests, String arn,
                                 Supplier<S3Service.NamedKmsKey> key) {
            if (forwarded == IamEnforcementFilter.ForwardedRequestCheck.UNCHECKED) {
                return;
            }
            if (requests.stream().allMatch(request -> forwardedFor(request.action()).isEmpty())) {
                return;
            }
            S3Service.NamedKmsKey named = key.get();
            if (named == null) {
                return;
            }
            for (IamAuthorizedActions.RunRequest request : requests) {
                for (IamAuthorizedActions.Forwarded use : forwardedFor(request.action())) {
                    Optional<String> refusal = forwarded.refusal(request.endpoint(), use, named.name(),
                            named.account(), named.region(), keyRequest.apply(use.context(), named));
                    if (refusal.isPresent()) {
                        throw keyRefused(operation, request.action(), use, refusal.get());
                    }
                }
            }
        }

        /**
         * What a refusal of {@code use}, a request S3 makes to AWS KMS for {@code action}'s, throws: the failure with
         * the code of the first check the table gives {@code operation} that it fails through, S3's
         * {@code AccessDenied} where none does.
         */
        private static AwsException keyRefused(String operation, String action, IamAuthorizedActions.Forwarded use,
                                               String refusal) {
            return IamAuthorizedActions.callerRunChecks(NAMESPACE, operation).stream()
                    .filter(check -> check.failsThrough(action, use))
                    .<AwsException>map(check -> new OperationFailure(check.failureCode(), refusal))
                    .findFirst()
                    .orElseGet(() -> accessDenied(refusal));
        }

        /** The requests the table gives {@code operation} whose ARN formats describe {@code arn}. */
        private static List<IamAuthorizedActions.RunRequest> requested(String operation, String arn) {
            return IamAuthorizedActions.callerRequests(NAMESPACE, operation).stream()
                    .filter(request -> request.describes(arn)).toList();
        }

        /** The requests the table gives the member {@code member} whose ARN formats describe {@code arn}. */
        private static List<IamAuthorizedActions.RunRequest> describing(String member, String arn) {
            return IamAuthorizedActions.callerRunRequests(NAMESPACE, OPERATION, member).stream()
                    .filter(request -> request.describes(arn)).toList();
        }

        private static void refuse(Optional<String> refusal) {
            if (refusal.isPresent()) {
                throw accessDenied(refusal.get());
            }
        }

        private static AwsException accessDenied(String refusal) {
            return new AwsException("AccessDenied", refusal, 403);
        }

        /**
         * The requests S3 makes to another service as its caller for {@code action}'s request: those of the operation
         * the action is named after where the table has that operation checked as the action
         * ({@link IamAuthorizedActions#actionFor}), the GetObject and PutObject the worker makes.
         */
        private static List<IamAuthorizedActions.Forwarded> forwardedFor(String action) {
            int colon = action.indexOf(':');
            String operation = action.substring(colon + 1);
            return action.equals(IamAuthorizedActions.actionFor(action.substring(0, colon), operation))
                    ? IamAuthorizedActions.forwarded(action) : List.of();
        }
    }

    /**
     * A refusal that fails the operation with its own code, the one the generated table gives it
     * ({@link IamAuthorizedActions#callerRunChecks}): never a bucket's or an object's failure.
     */
    static final class OperationFailure extends AwsException {

        OperationFailure(String code, String refusal) {
            super(code, refusal, 403);
        }
    }
}
