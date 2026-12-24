package io.floci.aws.core.storage;

import io.floci.aws.core.common.RegionResolver;
import tools.jackson.core.type.TypeReference;

import java.util.Map;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The Region views the regional storage tests share; {@code us-east-1} is the default Region unless a test names one. */
final class RegionalStores {

    private RegionalStores() {
    }

    /** A resolver whose request is in {@code region}. */
    static RegionResolver resolver(String region) {
        return resolver(region, "us-east-1");
    }

    static RegionResolver resolver(String region, String defaultRegion) {
        RegionResolver resolver = mock(RegionResolver.class);
        when(resolver.getRegion()).thenReturn(region);
        when(resolver.getDefaultRegion()).thenReturn(defaultRegion);
        return resolver;
    }

    /** The {@code appconfig} view of {@code file} for a request in {@code region}. */
    static RegionScopedStorage<String> store(StorageFactory factory, String region, String file) {
        return new RegionScopedStorage<>(factory, resolver(region), "appconfig", file,
                new TypeReference<Map<String, String>>() {});
    }
}
