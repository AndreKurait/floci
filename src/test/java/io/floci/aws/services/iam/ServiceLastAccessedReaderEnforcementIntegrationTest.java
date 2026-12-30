package io.floci.aws.services.iam;

import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

/** The same where IAM is enforced, for principals who may read every report. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ServiceLastAccessedReaderEnforcementIntegrationTest extends ServiceLastAccessedReaderIntegrationTest {
}
