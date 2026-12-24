package io.floci.aws.services.resourcegroups;

import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.SignedServiceRoute;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.ext.Provider;

import java.util.Set;
import java.util.regex.Pattern;

@Provider
@PreMatching
public class ResourceGroupsRouteFilter implements ContainerRequestFilter {
    static final String INTERNAL_PREFIX = "/_rg";
    private static final Set<String> PUBLIC_PATHS = Set.of(
            "/groups", "/groups-list", "/get-group", "/get-group-query", "/get-group-configuration", "/update-group",
            "/update-group-query", "/put-group-configuration", "/delete-group", "/group-resources",
            "/ungroup-resources", "/list-group-resources", "/resources/search");
    private static final Pattern TAGS_PATH = Pattern.compile("/resources/.+/tags");
    private final SignedServiceRoute route;

    @Inject
    public ResourceGroupsRouteFilter(ResolvedServiceCatalog catalog) {
        route = new SignedServiceRoute(catalog, "resource-groups", INTERNAL_PREFIX, 
                path -> PUBLIC_PATHS.contains(path) || TAGS_PATH.matcher(path).matches());
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        route.apply(ctx);
    }
}
