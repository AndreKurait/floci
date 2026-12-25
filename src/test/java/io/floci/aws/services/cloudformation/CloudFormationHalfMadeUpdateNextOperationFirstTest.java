package io.floci.aws.services.cloudformation;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

/** The first share of the types, looked at after the next operation of the stack. */
@QuarkusTest
@TestProfile(CloudFormationHalfMadeUpdateNextOperationFirstTest.Profile.class)
class CloudFormationHalfMadeUpdateNextOperationFirstTest extends CloudFormationHalfMadeUpdateFixture {

    CloudFormationHalfMadeUpdateNextOperationFirstTest() {
        super(Look.AFTER_THE_NEXT_OPERATION, 0);
    }

    public static class Profile extends CloudFormationHalfMadeUpdateFixture.Profile { }
}
