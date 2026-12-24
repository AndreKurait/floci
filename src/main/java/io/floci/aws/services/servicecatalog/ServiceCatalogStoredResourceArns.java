package io.floci.aws.services.servicecatalog;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;

/**
 * What IAM asks Service Catalog of the resources a request names: the ARN its calls find a product by, given its ID, the
 * ID of one of its provisioning artifacts or its name, and the portfolio or product a {@code ResourceId} names. The
 * tags of either are asked for by the {@code catalog} their ARNs name ({@link CatalogStoredTags}).
 */
@ApplicationScoped
public class ServiceCatalogStoredResourceArns implements StoredResourceArns {

    private final ServiceCatalogService catalog;
    private final RegionResolver regionResolver;

    @Inject
    public ServiceCatalogStoredResourceArns(ServiceCatalogService catalog, RegionResolver regionResolver) {
        this.catalog = catalog;
        this.regionResolver = regionResolver;
    }

    @Override
    public String namespace() {
        return "servicecatalog";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return "Product".equals(type) && names.size() == 1 ? catalog.productArn(names.getFirst()) : Optional.empty();
    }

    @Override
    public Optional<String> findByMembers(String type, List<String> members, List<String> names, String region) {
        return "Product".equals(type) && names.size() == 1 && members.getFirst().endsWith("Name")
                ? catalog.productArnNamed(names.getFirst(), region) : find(type, names, region);
    }

    /**
     * The one it names, or, where there is none, as for a tag option taken off a portfolio that is gone, the one its
     * ID would name.
     */
    @Override
    public List<String> through(String member, String value, String region) {
        if (!"ResourceId".equals(member)) {
            return List.of();
        }
        ServiceCatalogResourceType kind = value.startsWith("port-") ? ServiceCatalogResourceType.PORTFOLIO
                : ServiceCatalogResourceType.PRODUCT;
        return List.of(catalog.portfolioArn(value).or(() -> catalog.productArn(value))
                .orElseGet(() -> regionResolver.buildArn("catalog", region, kind.resource(value))));
    }
}
