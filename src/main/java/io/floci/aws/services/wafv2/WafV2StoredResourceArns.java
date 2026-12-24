package io.floci.aws.services.wafv2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * What IAM asks WAF v2 of the resources a request names: the ARN of the one it names by {@code Scope}, {@code Name} and
 * {@code Id}, as WAF v2 spells it, and the tags it keeps on the resource an ARN names, which the table's resource-tag
 * keys for the type take as their values ({@code aws:ResourceTag/<key>}). There is nothing to find: a request gives all
 * of these three but the id of what it creates, and the service compares the name with the id's.
 */
@ApplicationScoped
public class WafV2StoredResourceArns implements StoredResourceArns {

    private final WafV2Service wafV2;

    @Inject
    public WafV2StoredResourceArns(WafV2Service wafV2) {
        this.wafV2 = wafV2;
    }

    @Override
    public String namespace() {
        return "wafv2";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * A request gives the scope in its own words, and an ARN has {@code regional} or {@code global} for it, with the
     * partition's Region of CloudFront for the latter, where the resource is even for a stack of another Region.
     */
    @Override
    public Optional<String> spelled(String arn) {
        AwsArnUtils.Arn given = AwsArnUtils.parse(arn);
        return Stream.of(WafV2Scope.values()).filter(scope -> given.resource().startsWith(scope.name() + "/"))
                .map(scope -> new AwsArnUtils.Arn(given.partition(), given.service(),
                        scope == WafV2Scope.CLOUDFRONT ? AwsRegions.globalRegionFor(given.region()) : given.region(),
                        given.accountId(), scope.prefix() + given.resource().substring(scope.name().length() + 1))
                        .toString()).findFirst();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return StoredResourceArns.withEmptyValues(wafV2.storedTags(arn));
    }
}
