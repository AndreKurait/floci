package io.floci.aws.services.cloudfront;

import io.floci.aws.services.cloudfront.model.DefaultCacheBehavior;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.cloudfront.model.DistributionConfig;
import io.floci.aws.services.cloudfront.model.Origin;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.WebsiteConfiguration;
import io.floci.aws.testing.PartitionCleanup;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.ALL_VIEWER_EXCEPT_HOST_HEADER;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.CACHING_DISABLED;

/** Distributions with one custom origin and no caching that forward every method and are removed after the test. */
record CustomOriginDistributions(CloudFrontService service, PartitionCleanup cleanup) {

    static Origin origin(String domain, String originPath, int httpPort, int httpsPort, String protocolPolicy) {
        Origin origin = new Origin();
        origin.setId("custom");
        origin.setDomainName(domain);
        origin.setOriginPath(originPath);
        origin.setCustomOriginConfig(new LinkedHashMap<>(Map.of("HTTPPort", String.valueOf(httpPort),
                "HTTPSPort", String.valueOf(httpsPort), "OriginProtocolPolicy", protocolPolicy)));
        return origin;
    }

    /** A new bucket with a website of one page, asked at its website endpoint. */
    Distribution website(S3Service s3Service, String bucket) {
        s3Service.createBucket(bucket, "us-east-1");
        s3Service.putObject(bucket, "index.html", "WEBSITE".getBytes(StandardCharsets.UTF_8), "text/html", Map.of());
        s3Service.putBucketWebsite(bucket, new WebsiteConfiguration("index.html", null));
        return create(origin(bucket + ".s3-website-us-east-1.amazonaws.com", "", 80, 443, "http-only"),
                ALL_VIEWER_EXCEPT_HOST_HEADER);
    }

    Distribution create(Origin origin, String originRequestPolicyId, String... aliases) {
        DefaultCacheBehavior behavior = new DefaultCacheBehavior();
        behavior.setTargetOriginId(origin.getId());
        behavior.setViewerProtocolPolicy("allow-all");
        behavior.setAllowedMethods(List.of("GET", "HEAD", "OPTIONS", "PUT", "POST", "PATCH", "DELETE"));
        behavior.setCachePolicyId(CACHING_DISABLED);
        behavior.setOriginRequestPolicyId(originRequestPolicyId);
        DistributionConfig config = new DistributionConfig();
        config.setEnabled(true);
        config.setOrigins(List.of(origin));
        config.setDefaultCacheBehavior(behavior);
        config.setAliases(List.of(aliases));
        Distribution distribution = new Distribution();
        distribution.setConfig(config);
        Distribution created = service.createDistribution(distribution, Map.of());
        cleanup.register(() -> service.removeDistribution(created.getId()));
        return created;
    }
}
