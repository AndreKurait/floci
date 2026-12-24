package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CloudFormationSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

/** Resources that a new stack creates at the same time. */
@QuarkusTest
@TestProfile(CloudFormationSettingsProfile.class)
class CloudFormationConcurrentCreateIntegrationTest extends CloudFormationConcurrentResources {

    @Override
    void create(String parents, String... children) {
        stack.create(template(parents, String.join(",", children)));
    }
}
