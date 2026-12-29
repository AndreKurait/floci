package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

/** An instance without credentials gets the same answers where IAM is enforced: no policy lets it in or keeps it out. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationInstanceIdentityEnforcementIntegrationTest extends CloudFormationInstanceIdentityIntegrationTest {
}
