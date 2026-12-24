package io.floci.aws.services.glue.iceberg;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RequestContext;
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
 * ({@link RequestContext#getForwardedVia}); no AWS page says how {@code aws:CalledVia} names Glue. Nothing is checked
 * with IAM enforcement off.
 */
@ApplicationScoped
public class IcebergMetadataAccess {

    private final IamEnforcementFilter enforcement;
    private final RequestContext requestContext;
    private final S3Service s3;

    @Inject
    public IcebergMetadataAccess(IamEnforcementFilter enforcement, RequestContext requestContext, S3Service s3) {
        this.enforcement = enforcement;
        this.requestContext = requestContext;
        this.s3 = s3;
    }

    /**
     * Refuses the catalog's request unless its caller may take {@code action}, S3's, on the object, and unless it has
     * a caller at all.
     */
    void require(String action, String bucket, String key) {
        if (!enforcement.enforces()) {
            return;
        }
        String service = requestContext.getForwardedVia();
        Map<String, List<String>> keys = service != null ? IamEnforcementFilter.withForwardedCall(Map.of(), service)
                : IamEnforcementFilter.withUnnamedForwardedCall(Map.of());
        try {
            enforcement.authorizeDelegatedResource(action,
                    S3ResourceArns.object(s3.bucketPartition(bucket), bucket, key), keys);
        } catch (AwsException e) {
            throw IcebergRestException.refused(e);
        }
    }
}
