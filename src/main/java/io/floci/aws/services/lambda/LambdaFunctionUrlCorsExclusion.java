package io.floci.aws.services.lambda;

import io.floci.aws.core.common.GlobalCorsExclusion;
import jakarta.enterprise.context.ApplicationScoped;

/** Function URLs use their function's CORS configuration. */
@ApplicationScoped
public class LambdaFunctionUrlCorsExclusion implements GlobalCorsExclusion {

    @Override
    public boolean excludes(String path) {
        if (path == null) {
            return false;
        }
        String normalized = path.startsWith("/") ? path : "/" + path;
        return normalized.startsWith("/lambda-url/");
    }
}
