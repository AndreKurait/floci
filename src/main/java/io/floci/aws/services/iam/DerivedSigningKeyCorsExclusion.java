package io.floci.aws.services.iam;

import io.floci.aws.core.common.GlobalCorsExclusion;
import jakarta.enterprise.context.ApplicationScoped;

/** Key material must never receive a grant from the shared browser CORS policy. */
@ApplicationScoped
public class DerivedSigningKeyCorsExclusion implements GlobalCorsExclusion {

    @Override
    public boolean excludes(String path) {
        return DerivedSigningKeyController.isKeyPath(path);
    }
}
