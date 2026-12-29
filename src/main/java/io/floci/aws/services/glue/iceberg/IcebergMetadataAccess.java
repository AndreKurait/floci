package io.floci.aws.services.glue.iceberg;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.glue.GlueCatalogService;
import io.floci.aws.services.glue.S3TablesCatalogAccess;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;

/**
 * Whether the caller of Glue's Iceberg REST catalog may read or write a metadata file in Amazon S3. A table of the
 * default catalog keeps the file in a bucket of its owner's, and neither the request nor the table names a role to
 * reach it with, so the catalog reaches it as its caller: S3 has to allow the caller the object, by the caller's
 * policies and the bucket's, as a request a service makes for its caller. Athena's requests come through Athena
 * ({@link RequestContext#getForwardedVia}); no AWS page says how {@code aws:CalledVia} names Glue. The caller of a
 * request a CloudFormation stack makes is the identity the stack acts as. Nothing is checked with IAM enforcement off.
 *
 * <p>A table bucket of the federated S3 Tables catalog keeps its own tables' files, so what its caller needs there is
 * S3 Tables' to say ({@link S3TablesCatalogAccess}).
 */
@ApplicationScoped
public class IcebergMetadataAccess {

    private final IamEnforcementFilter enforcement;
    private final RequestContext requestContext;
    private final S3Service s3;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final IamConditionContextResolver conditions;
    private final S3TablesCatalogAccess tableBuckets;

    @Inject
    public IcebergMetadataAccess(IamEnforcementFilter enforcement, RequestContext requestContext, S3Service s3,
                                 RoleResourceAccessAuthorizer roleAccess, IamConditionContextResolver conditions,
                                 S3TablesCatalogAccess tableBuckets) {
        this.enforcement = enforcement;
        this.requestContext = requestContext;
        this.s3 = s3;
        this.roleAccess = roleAccess;
        this.conditions = conditions;
        this.tableBuckets = tableBuckets;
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

    /** Refuses {@code operation} as {@link S3TablesCatalogAccess#require} does, in the catalog's error model. */
    S3TablesCatalogAccess.Allowed requireS3Tables(GlueCatalogService.FederatedBucket bucket, String operation,
                                                  String namespace, String name) {
        try {
            return tableBuckets.require(bucket, operation, namespace, name);
        } catch (AwsException e) {
            throw IcebergRestException.refused(e);
        }
    }

    /** As {@link S3TablesCatalogAccess#reader}. */
    S3TablesCatalogAccess.Reader reader(GlueCatalogService.FederatedBucket bucket, String namespace, String name) {
        return tableBuckets.reader(bucket, namespace, name);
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
