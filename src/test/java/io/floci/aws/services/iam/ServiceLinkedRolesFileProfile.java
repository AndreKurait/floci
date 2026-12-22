package io.floci.aws.services.iam;

import io.quarkus.test.junit.QuarkusTestProfile;

import java.util.Map;

/**
 * Adds the service-linked role row of {@code src/test/resources/iam/example-service-linked-roles.tsv} through
 * {@code floci.services.iam.service-linked-roles-file}, for the classes that check what the file gives a principal.
 */
public class ServiceLinkedRolesFileProfile implements QuarkusTestProfile {

    @Override
    public Map<String, String> getConfigOverrides() {
        return Map.of("floci.services.iam.service-linked-roles-file",
                "src/test/resources/iam/example-service-linked-roles.tsv");
    }
}
