package io.floci.aws.services.cloudhsmv2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks CloudHSM of the resources a request names: the cluster or backup a tag call's {@code ResourceId}
 * names, which the id itself tells apart, and the tags of either. A cluster's or backup's ARN ends in its id, which
 * the other requests give.
 */
@ApplicationScoped
public class CloudHsmV2StoredResourceArns implements StoredResourceArns {

    private final CloudHsmV2Service cloudHsm;
    private final RegionResolver regionResolver;

    @Inject
    public CloudHsmV2StoredResourceArns(CloudHsmV2Service cloudHsm, RegionResolver regionResolver) {
        this.cloudHsm = cloudHsm;
        this.regionResolver = regionResolver;
    }

    @Override
    public String namespace() {
        return "cloudhsm";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public List<String> through(String member, String value, String region) {
        return "ResourceId".equals(member) ? cloudHsm.findResource(value, region)
                .map(resource -> regionResolver.buildArn("cloudhsm", region, resource)).stream().toList() : List.of();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        return StoredResourceArns.withEmptyValues(cloudHsm.storedTags(parsed.resource(), parsed.region()));
    }
}
