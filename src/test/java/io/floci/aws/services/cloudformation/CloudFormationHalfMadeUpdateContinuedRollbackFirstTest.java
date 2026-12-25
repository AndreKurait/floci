package io.floci.aws.services.cloudformation;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

/** The first share of the types, looked at after a rollback that was continued. */
@QuarkusTest
@TestProfile(CloudFormationHalfMadeUpdateContinuedRollbackFirstTest.Profile.class)
class CloudFormationHalfMadeUpdateContinuedRollbackFirstTest extends CloudFormationHalfMadeUpdateFixture {

    CloudFormationHalfMadeUpdateContinuedRollbackFirstTest() {
        super(Look.AFTER_A_CONTINUED_ROLLBACK, 0);
    }

    public static class Profile extends CloudFormationHalfMadeUpdateFixture.Profile { }
}
