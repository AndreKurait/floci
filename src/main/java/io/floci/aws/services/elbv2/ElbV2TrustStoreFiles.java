package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.s3.PreSignedUrlGenerator;
import io.floci.aws.services.s3.S3ObjectActions;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * The files of trust stores in Amazon S3. Elastic Load Balancing reads a bundle and a revocation list "using your
 * credentials (forward access sessions). You must have permission to read the object" (Application Load Balancers user
 * guide, "Mutual authentication with TLS in Application Load Balancer"), and hands them out again by a link "which is
 * active for ten minutes" (GetTrustStoreCaCertificatesBundle).
 */
@ApplicationScoped
public class ElbV2TrustStoreFiles {

    /** "Revocation list file size". No page gives a size for a bundle, which is held to the same. */
    private static final int MAX_BYTES = 50 * 1024 * 1024;
    private static final int LINK_SECONDS = 600;
    private static final String ELASTIC_LOAD_BALANCING = ServicePrincipals.of("elasticloadbalancing");

    private final IamEnforcementFilter enforcement;
    private final IamConditionContextResolver conditions;
    private final S3Service s3;
    private final PreSignedUrlGenerator links;
    private final EmulatorConfig config;

    @Inject
    public ElbV2TrustStoreFiles(IamEnforcementFilter enforcement, IamConditionContextResolver conditions, S3Service s3,
                                PreSignedUrlGenerator links, EmulatorConfig config) {
        this.enforcement = enforcement;
        this.conditions = conditions;
        this.s3 = s3;
        this.links = links;
        this.config = config;
    }

    /** What a file is, with the errors for one that is not there and one that cannot be used. */
    enum Kind {
        BUNDLE("CaCertificatesBundleNotFound", "The specified ca certificate bundle does not exist.",
                "InvalidCaCertificatesBundle"),
        REVOCATION_LIST("RevocationContentNotFound", "The specified revocation file does not exist.",
                "InvalidRevocationContent");

        private final String missing;
        private final String missingMessage;
        private final String unusable;

        Kind(String missing, String missingMessage, String unusable) {
            this.missing = missing;
            this.missingMessage = missingMessage;
            this.unusable = unusable;
        }
    }

    /**
     * The text of the object for the signer of the request.
     *
     * @throws AwsException {@code AccessDenied} when the signer may not read it, or one of {@code kind}'s errors
     */
    String read(Kind kind, String bucket, String key, String version) {
        if (enforcement.enforces()) {
            String action = S3ObjectActions.forVersion("s3:GetObject", version);
            String object = S3ResourceArns.object(s3.bucketPartition(bucket), bucket, key);
            enforcement.authorizeDelegatedResource(action, object, IamEnforcementFilter.withForwardedCall(
                    conditions.objectVersionConditions(action, object, version), ELASTIC_LOAD_BALANCING));
        }
        // S3 asks AWS KMS for the object's key as the signer when it is opened.
        try (S3Service.ObjectRead object = s3.openObject(bucket, key, version)) {
            byte[] content = object.body().readNBytes(MAX_BYTES + 1);
            if (content.length > MAX_BYTES) {
                throw new AwsException(kind.unusable, "The file is larger than 50 MB.", 400);
            }
            return new String(content, StandardCharsets.UTF_8);
        } catch (AwsException e) {
            throw e.getHttpStatus() == 404 ? new AwsException(kind.missing, kind.missingMessage, 400) : e;
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read s3://" + bucket + "/" + key, e);
        }
    }

    /** A link to {@code content}, kept as the object {@code name} of the trust store in a bucket of Floci's own. */
    String link(String trustStoreArn, String name, String content) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(trustStoreArn);
        String bucket = "elasticloadbalancing-" + arn.region() + "-truststores";
        String key = arn.accountId() + "/" + arn.resource() + "/" + name;
        try {
            s3.createServiceOwnedBucket(bucket, arn.region());
        } catch (AwsException e) {
            if (!"BucketAlreadyOwnedByYou".equals(e.getErrorCode())) {
                throw e;
            }
        }
        s3.putObject(bucket, key, content.getBytes(StandardCharsets.UTF_8), "application/x-pem-file", Map.of());
        return links.generatePresignedUrl(config.effectiveBaseUrl(), bucket, key, "GET", LINK_SECONDS, arn.region(),
                arn.accountId());
    }
}
