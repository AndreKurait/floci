package io.floci.aws.services.apigatewayv2;

import io.floci.aws.testing.SignedIamEnforcementProfile;

import java.util.HashMap;
import java.util.Map;

/** Signed IAM requests with native Organizations service control policy enforcement. */
public class WebSocketConditionIamProfile extends SignedIamEnforcementProfile {

    @Override
    public Map<String, String> getConfigOverrides() {
        Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
        overrides.put("floci.services.organizations.scp-enforcement-enabled", "true");
        return overrides;
    }
}
