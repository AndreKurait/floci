package io.floci.aws.services.macie2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks Macie of the resources a request names: the tags it keeps on a member account, which the
 * request-resources table's resource-tag keys for the member type take as their values ({@code aws:ResourceTag/<key>}).
 */
@ApplicationScoped
public class MacieStoredResourceArns implements StoredResourceArns {

    private final MacieService macie;

    @Inject
    public MacieStoredResourceArns(MacieService macie) {
        this.macie = macie;
    }

    @Override
    public String namespace() {
        return "macie2";
    }

    /** A request names a member by the account ID its ARN ends in: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * {@inheritDoc}
     *
     * <p>The tags of the member the ARN's account holds that the ARN names, the ones it was created with, whichever
     * account the request is made in, so a Deny on the member's tags holds for a request of another account too.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "macie2")) {
            return Map.of();
        }
        return StoredResourceArns.withEmptyValues(macie.storedTags(arn, AwsArnUtils.parse(arn).accountId()));
    }
}
