package io.floci.aws.testing;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * Signed requests under IAM enforcement, with accounts that are members of service principals:
 * {@code src/test/resources/iam/service-principal-memberships.json}. A bucket's name reaches the bucket of any
 * account, so that a member can read another account's. IoT is off, as no class here calls it.
 */
public class ServicePrincipalMembershipsProfile extends SignedIamEnforcementProfile {

    @Override
    public Map<String, String> getConfigOverrides() {
        Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
        overrides.put("floci.services.iam.service-principal-memberships-path",
                Path.of("src/test/resources/iam/service-principal-memberships.json").toAbsolutePath().toString());
        overrides.put("floci.services.s3.global-bucket-namespace", "true");
        overrides.put("floci.services.iot.enabled", "false");
        return overrides;
    }
}
