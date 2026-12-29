package io.floci.aws.services.glue.iceberg;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Whether the caller of Glue's Iceberg REST catalog may read or write a metadata file in Amazon S3. A table of the
 * default catalog keeps the file in a bucket of its owner's, and neither the request nor the table names a role to
 * reach it with, so the catalog reaches it as its caller: S3 has to allow the caller the object, by the caller's
 * policies and the bucket's, as a request a service makes for its caller. Athena's requests come through Athena
 * ({@link RequestContext#getForwardedVia}); no AWS page says how {@code aws:CalledVia} names Glue. The caller of a
 * request a CloudFormation stack makes is the identity the stack acts as. Nothing is checked with IAM enforcement off.
 *
 * <p>A table bucket of the federated S3 Tables catalog keeps its own tables' files, so what its caller needs there is
 * S3 Tables' to say ({@link #requireS3Tables}).
 */
@ApplicationScoped
public class IcebergMetadataAccess {

    private static final String NAMESPACE_KEY = "s3tables:namespace";
    private static final String TABLE_NAME_KEY = "s3tables:tableName";
    private static final String TABLE_BUCKET = "TableBucket";

    private final IamEnforcementFilter enforcement;
    private final RequestContext requestContext;
    private final S3Service s3;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final IamConditionContextResolver conditions;

    @Inject
    public IcebergMetadataAccess(IamEnforcementFilter enforcement, RequestContext requestContext, S3Service s3,
                                 RoleResourceAccessAuthorizer roleAccess, IamConditionContextResolver conditions) {
        this.enforcement = enforcement;
        this.requestContext = requestContext;
        this.s3 = s3;
        this.roleAccess = roleAccess;
        this.conditions = conditions;
    }

    /**
     * Refuses the catalog's request unless its caller may take {@code action}, S3's, on the object, and unless it has
     * a caller at all: {@code session} for a request a stack makes, the signer of the request being served where that
     * is null.
     */
    void require(Caller.Session session, String action, String bucket, String key) {
        if (!enforcement.enforces()) {
            return;
        }
        String service = requestContext.getForwardedVia();
        Map<String, List<String>> keys = service != null ? IamEnforcementFilter.withForwardedCall(Map.of(), service)
                : IamEnforcementFilter.withUnnamedForwardedCall(Map.of());
        String object = S3ResourceArns.object(s3.bucketPartition(bucket), bucket, key);
        if (session != null) {
            requireOf(session, action, bucket, object, keys);
            return;
        }
        try {
            enforcement.authorizeDelegatedResource(action, object, keys);
        } catch (AwsException e) {
            throw IcebergRestException.refused(e);
        }
    }

    /**
     * Refuses {@code operation}, S3 Tables' name of what a request asks of the catalog of the table bucket
     * {@code bucketArn}, where a service asks it for a caller who may not have S3 Tables do it. Athena runs a statement
     * as its caller, who needs the actions of S3 Tables its user guide lists
     * ({@link IamAuthorizedActions#catalogActions}): each on the table bucket or on the table {@code tableArn} gives,
     * with the condition keys {@code namespace} and {@code name} give it, null for an operation that names none. A
     * request signed for AWS Glue is none a service asks: it is decided on Glue's actions before it gets here.
     */
    void requireS3Tables(String operation, String bucketArn, String namespace, String name,
                         Supplier<String> tableArn) {
        String service = requestContext.getForwardedVia();
        if (!enforcement.enforces() || service == null) {
            return;
        }
        List<IamAuthorizedActions.CatalogAction> needed = IamAuthorizedActions.catalogActions(
                service.split("\\.", 2)[0], operation);
        if (needed.isEmpty()) {
            throw IcebergRestException.refused("No action of S3 Tables permits " + operation + " through " + service);
        }
        for (IamAuthorizedActions.CatalogAction use : needed) {
            List<String> taken = IamConditionContextResolver.ownKeys(use.action());
            Map<String, List<String>> keys = new HashMap<>();
            if (namespace != null && taken.contains(NAMESPACE_KEY)) {
                keys.put(NAMESPACE_KEY, List.of(namespace));
            }
            if (name != null && taken.contains(TABLE_NAME_KEY)) {
                keys.put(TABLE_NAME_KEY, List.of(name));
            }
            try {
                enforcement.authorizeDelegatedResource(use.action(),
                        TABLE_BUCKET.equals(use.type()) ? bucketArn : tableArn.get(),
                        IamEnforcementFilter.withForwardedCall(keys, service));
            } catch (AwsException e) {
                throw IcebergRestException.refused(e);
            }
        }
    }

    private void requireOf(Caller.Session session, String action, String bucket, String object,
                           Map<String, List<String>> keys) {
        if (session.policies() == null || session.session() == null) {
            throw IcebergRestException.refused("The request names no caller.");
        }
        String region;
        try {
            region = s3.getBucketRegion(bucket);
        } catch (AwsException e) {
            throw IcebergRestException.badRequest("Cannot use the bucket " + bucket + ": " + e.getMessage());
        }
        roleAccess.sessionRefusal(session.policies(), session.session(), action, object, region,
                conditions.withResourceContext(keys, action, object), null).ifPresent(refusal -> {
                    throw IcebergRestException.refused(refusal);
                });
    }
}
