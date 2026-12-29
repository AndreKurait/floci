package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.services.opensearch.OpenSearchPackageService.Source;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * The files of packages in Amazon S3, read as the signer of the request: "You also need permissions on the Amazon S3
 * bucket path or object where the custom package resides" (Amazon OpenSearch Service Developer Guide, "Importing and
 * managing packages in Amazon OpenSearch Service"). With IAM enforcement off nothing is checked.
 */
@ApplicationScoped
public class OpenSearchPackageFiles {

    private static final Logger LOG = Logger.getLogger(OpenSearchPackageFiles.class);

    private static final String GET_OBJECT = "s3:GetObject";

    private final IamEnforcementFilter enforcement;
    private final IamConditionContextResolver conditions;
    private final S3Service s3;

    @Inject
    public OpenSearchPackageFiles(IamEnforcementFilter enforcement, IamConditionContextResolver conditions,
                                  S3Service s3) {
        this.enforcement = enforcement;
        this.conditions = conditions;
        this.s3 = s3;
    }

    /**
     * The file, from a bucket of the caller's account in {@code region}.
     *
     * @throws AwsException the one error AWS has for a file that is not there and for one the caller may not read
     */
    byte[] read(Source source, String region) {
        if (source.bucket() != null && source.key() != null && s3.ownsBucket(source.bucket())
                && s3.findBucketRegion(source.bucket()).filter(region::equals).isPresent()) {
            try {
                if (enforcement.enforces()) {
                    String object = S3ResourceArns.object(s3.bucketPartition(source.bucket()), source.bucket(),
                            source.key());
                    enforcement.authorizeDelegatedResource(GET_OBJECT, object,
                            IamEnforcementFilter.withUnnamedForwardedCall(
                                    conditions.objectVersionConditions(GET_OBJECT, object, null)));
                }
                // S3 asks AWS KMS for the object's key as the signer.
                return s3.getObject(source.bucket(), source.key()).getData();
            } catch (AwsException e) {
                LOG.debugv("Package file s3://{0}/{1} is not accessible: {2}", source.bucket(), source.key(),
                        e.getMessage());
            }
        }
        throw new AwsException("ValidationException", "Package file not accessible. Please validate that you have"
                + " access to the S3 object and S3 bucket is present in the same region.", 400);
    }
}
