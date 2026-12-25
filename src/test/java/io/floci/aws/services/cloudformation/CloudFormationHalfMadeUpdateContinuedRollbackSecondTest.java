package io.floci.aws.services.cloudformation;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

/** The second share of the types, looked at after a rollback that was continued. */
@QuarkusTest
@TestProfile(CloudFormationHalfMadeUpdateContinuedRollbackSecondTest.Profile.class)
class CloudFormationHalfMadeUpdateContinuedRollbackSecondTest extends CloudFormationHalfMadeUpdateFixture {

    CloudFormationHalfMadeUpdateContinuedRollbackSecondTest() {
        super(Look.AFTER_A_CONTINUED_ROLLBACK, 1);
    }

    public static class Profile extends CloudFormationHalfMadeUpdateFixture.Profile { }
}
