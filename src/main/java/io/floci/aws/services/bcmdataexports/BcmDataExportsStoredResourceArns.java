package io.floci.aws.services.bcmdataexports;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks BCM Data Exports of the resources a request names: the table an export's query selects from, and the
 * tags it keeps on an export, which the request-resources table's resource-tag keys for that type take as their values
 * ({@code aws:ResourceTag/<key>}).
 */
@ApplicationScoped
public class BcmDataExportsStoredResourceArns implements StoredResourceArns {

    private static final String QUERY = "Export.DataQuery.QueryStatement";

    private final BcmDataExportsService exports;

    @Inject
    public BcmDataExportsStoredResourceArns(BcmDataExportsService exports) {
        this.exports = exports;
    }

    @Override
    public String namespace() {
        return "bcm-data-exports";
    }

    /** A request names an export by its ARN: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /** The table a query selects from, which a create or an update of an export of it acts on. */
    @Override
    public List<String> through(String member, String value, String region) {
        return QUERY.equals(member) ? exports.queriedTableArn(value, region).stream().toList() : List.of();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "bcm-data-exports")) {
            return Map.of();
        }
        return StoredResourceArns.withEmptyValues(exports.storedTags(arn));
    }
}
