package io.floci.aws.services.cloudformation;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

/** The second share of the types, looked at after the next operation of the stack. */
@QuarkusTest
@TestProfile(CloudFormationHalfMadeUpdateNextOperationSecondTest.Profile.class)
class CloudFormationHalfMadeUpdateNextOperationSecondTest extends CloudFormationHalfMadeUpdateFixture {

    CloudFormationHalfMadeUpdateNextOperationSecondTest() {
        super(Look.AFTER_THE_NEXT_OPERATION, 1);
    }

    public static class Profile extends CloudFormationHalfMadeUpdateFixture.Profile { }
}
