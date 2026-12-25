package io.floci.aws.services.ce;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** The tags IAM asks Cost Explorer for: those of an anomaly monitor, an anomaly subscription or a cost category. */
@ApplicationScoped
public class CostExplorerStoredResourceArns implements StoredResourceArns {

    private final CostAnomalyService anomalies;
    private final CostCategoryService categories;

    @Inject
    public CostExplorerStoredResourceArns(CostAnomalyService anomalies, CostCategoryService categories) {
        this.anomalies = anomalies;
        this.categories = categories;
    }

    @Override
    public String namespace() {
        return "ce";
    }

    /** A request names each of them by its ARN: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        Map<String, String> tags = anomalies.storedTags(arn);
        return tags.isEmpty() ? categories.storedTags(arn) : tags;
    }
}
