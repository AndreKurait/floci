package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

/** The same with IAM enforcement on. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationLogsDestinationPolicyEnforcementIntegrationTest
        extends CloudFormationLogsDestinationPolicyIntegrationTest {
}
