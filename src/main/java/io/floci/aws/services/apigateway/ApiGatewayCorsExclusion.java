package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.GlobalCorsExclusion;
import jakarta.enterprise.context.ApplicationScoped;

/** Deployed API stages own their preflights and response CORS headers. */
@ApplicationScoped
public class ApiGatewayCorsExclusion implements GlobalCorsExclusion {

    @Override
    public boolean excludes(String path) {
        if (path == null) {
            return false;
        }
        String normalized = path.startsWith("/") ? path : "/" + path;
        return normalized.startsWith("/execute-api/")
                || normalized.startsWith("/_aws/execute-api/")
                || normalized.contains("/_user_request_");
    }
}
