package io.floci.aws.services.cloudformation;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

/** The second share of the types, looked at after the rollback. */
@QuarkusTest
@TestProfile(CloudFormationHalfMadeUpdateRollbackSecondTest.Profile.class)
class CloudFormationHalfMadeUpdateRollbackSecondTest extends CloudFormationHalfMadeUpdateFixture {

    CloudFormationHalfMadeUpdateRollbackSecondTest() {
        super(Look.AFTER_ITS_ROLLBACK, 1);
    }

    public static class Profile extends CloudFormationHalfMadeUpdateFixture.Profile { }
}
