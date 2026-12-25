package io.floci.aws.services.cloudformation;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

/** The first share of the types, looked at after the rollback. */
@QuarkusTest
@TestProfile(CloudFormationHalfMadeUpdateRollbackFirstTest.Profile.class)
class CloudFormationHalfMadeUpdateRollbackFirstTest extends CloudFormationHalfMadeUpdateFixture {

    CloudFormationHalfMadeUpdateRollbackFirstTest() {
        super(Look.AFTER_ITS_ROLLBACK, 0);
    }

    public static class Profile extends CloudFormationHalfMadeUpdateFixture.Profile { }
}
