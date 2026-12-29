package io.floci.aws.services.transcribe;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.ServiceRoleS3Access;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Reads the file of a vocabulary or vocabulary filter from S3 as the signer of the request, or as the role its
 * {@code DataAccessRoleArn} names: "make sure the IAM role making the CreateVocabulary request has permissions to
 * access this bucket. If the role doesn't have the correct permissions, your request fails. You can optionally specify
 * an IAM role within your request by including the DataAccessRoleArn parameter" (Transcribe Developer Guide, "Creating
 * a custom vocabulary using a table"; the page on vocabulary filters says the same). With IAM enforcement off nothing
 * is checked.
 */
@ApplicationScoped
public class VocabularyFileAccess {

    private static final String GET_OBJECT = "s3:GetObject";
    private static final String TRANSCRIBE = ServicePrincipals.of("transcribe");

    private final IamEnforcementFilter enforcement;
    private final IamConditionContextResolver conditions;
    private final ServiceRoleS3Access roleAccess;
    private final S3Service s3;
    private final RegionResolver regions;

    @Inject
    public VocabularyFileAccess(IamEnforcementFilter enforcement, IamConditionContextResolver conditions,
                                ServiceRoleS3Access roleAccess, S3Service s3, RegionResolver regions) {
        this.enforcement = enforcement;
        this.conditions = conditions;
        this.roleAccess = roleAccess;
        this.s3 = s3;
        this.regions = regions;
    }

    /**
     * The object {@code key} of {@code bucket}, for the {@code resource} it is to be the terms of, such as
     * {@code vocabulary/names}. {@code roleArn} is null when the request names no role.
     *
     * @throws AwsException S3's {@code AccessDenied} when the signer or the role may not read the object or use its
     *                      AWS KMS key, also when there is no such object, or S3's error for one it cannot find
     */
    byte[] read(String bucket, String key, String roleArn, String resource) {
        if (roleArn != null) {
            String source = AwsArnUtils.Arn.of("transcribe", regions.getRegion(), regions.getAccountId(), resource)
                    .toString();
            return roleAccess.read(new ServiceRole(roleArn, regions.getAccountId(), TRANSCRIBE, source),
                    regions.getRegion(), bucket, key, null).getData();
        }
        if (enforcement.enforces()) {
            String object = S3ResourceArns.object(s3.bucketPartition(bucket), bucket, key);
            enforcement.authorizeDelegatedResource(GET_OBJECT, object, IamEnforcementFilter.withForwardedCall(
                    conditions.objectVersionConditions(GET_OBJECT, object, null), TRANSCRIBE));
        }
        // S3 asks AWS KMS for the object's key as the signer.
        return s3.getObject(bucket, key).getData();
    }
}
