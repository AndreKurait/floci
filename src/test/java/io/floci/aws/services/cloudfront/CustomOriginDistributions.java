package io.floci.aws.services.cloudfront;

import io.floci.aws.services.cloudfront.model.DefaultCacheBehavior;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.cloudfront.model.DistributionConfig;
import io.floci.aws.services.cloudfront.model.Origin;
import io.floci.aws.testing.PartitionCleanup;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Distributions with one custom origin and no caching that forward every method and are removed after the test. */
record CustomOriginDistributions(CloudFrontService service, PartitionCleanup cleanup) {

    private static final String CACHING_DISABLED = "4135ea2d-6df8-44a3-9df3-4b5a84be39ad";

    static Origin origin(String domain, String originPath, int httpPort, int httpsPort, String protocolPolicy) {
        Origin origin = new Origin();
        origin.setId("custom");
        origin.setDomainName(domain);
        origin.setOriginPath(originPath);
        origin.setCustomOriginConfig(new LinkedHashMap<>(Map.of("HTTPPort", String.valueOf(httpPort),
                "HTTPSPort", String.valueOf(httpsPort), "OriginProtocolPolicy", protocolPolicy)));
        return origin;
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
