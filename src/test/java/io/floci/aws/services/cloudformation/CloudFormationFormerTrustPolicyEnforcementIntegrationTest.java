package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

/** The same where IAM is enforced, for the account's root user. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationFormerTrustPolicyEnforcementIntegrationTest
        extends CloudFormationFormerTrustPolicyIntegrationTest {
}
