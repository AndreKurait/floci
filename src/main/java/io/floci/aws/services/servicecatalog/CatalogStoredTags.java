package io.floci.aws.services.servicecatalog;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks Service Catalog of the portfolio or product an ARN names, {@code arn:aws:catalog:...:portfolio/<id>}:
 * its tags, which the request-resources table's resource-tag keys for the type take as their values
 * ({@code aws:ResourceTag/<key>}). Apart from {@link ServiceCatalogStoredResourceArns} because these ARNs name another
 * service than the actions on them do.
 */
@ApplicationScoped
public class CatalogStoredTags implements StoredResourceArns {

    private final ServiceCatalogService catalog;

    @Inject
    public CatalogStoredTags(ServiceCatalogService catalog) {
        this.catalog = catalog;
    }

    @Override
    public String namespace() {
        return "catalog";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return catalog.storedTags(arn).orElse(Map.of());
    }

    @Override
    public Optional<Boolean> holds(String arn) {
        return Optional.of(catalog.storedTags(arn).isPresent());
    }
}
