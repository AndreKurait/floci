package io.floci.aws.services.apigatewayv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.apigateway.ApiGatewayIntegrationAuthorizer;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import jakarta.enterprise.inject.Alternative;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.util.Set;

/** Selects the supported six-argument constructor with real authorization dependencies. */
public class LegacyWebSocketIamProfile extends WebSocketConditionIamProfile {

    @Override
    public Set<Class<?>> getEnabledAlternatives() {
        return Set.of(LegacyIntegrationAuthorizer.class);
    }

    @Alternative
    @Singleton
    public static class LegacyIntegrationAuthorizer extends ApiGatewayIntegrationAuthorizer {

        @Inject
        public LegacyIntegrationAuthorizer(EmulatorConfig config, ServiceCallAuthorizer serviceCalls,
                                           ServiceRoleAuthorizer serviceRoles, RoleResourceAccessAuthorizer roleAccess,
                                           ResolvedServiceCatalog catalog, RegionResolver regionResolver) {
            super(config, serviceCalls, serviceRoles, roleAccess, catalog, regionResolver);
        }
    }
}
