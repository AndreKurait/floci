package io.floci.aws.services.ssm;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.OperatingSystem;
import software.amazon.awssdk.services.ssm.model.SsmException;

import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GetDefaultPatchBaseline names no patch baseline; it is checked on the one it answers, as the Service Authorization
 * Reference requires a {@code patchbaseline} for it: the default of the operating system the request gives, and of
 * Windows for a request giving none.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SsmDefaultPatchBaselineIamEnforcementIntegrationTest {

    private static final String ACCOUNT = "731000000224";
    private static final String BASELINE_ARN = "arn:aws:ssm:us-east-1:" + ACCOUNT + ":patchbaseline/";
    private static final String GET_DEFAULT = "ssm:GetDefaultPatchBaseline";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aDenyOnTheDefaultOfAnOperatingSystemRefusesGettingItAndNotAnothers() {
        try (SsmClient root = client(ACCOUNT)) {
            String ubuntu = defaultOf(root, OperatingSystem.UBUNTU);
            String windows = defaultOf(root, OperatingSystem.WINDOWS);
            try (SsmClient user = userWith(IamTestPolicies.allowAllBut(GET_DEFAULT, BASELINE_ARN + ubuntu))) {
                assertRefusedOn(ubuntu, () -> defaultOf(user, OperatingSystem.UBUNTU));
                assertEquals(windows, defaultOf(user, OperatingSystem.WINDOWS));
                assertEquals(windows, user.getDefaultPatchBaseline().baselineId());
            }
            try (SsmClient user = userWith(IamTestPolicies.allowAllBut(GET_DEFAULT, BASELINE_ARN + windows))) {
                assertRefusedOn(windows, user::getDefaultPatchBaseline);
                assertRefusedOn(windows, () -> defaultOf(user, OperatingSystem.WINDOWS));
                assertEquals(ubuntu, defaultOf(user, OperatingSystem.UBUNTU));
            }
        }
    }

    @Test
    void aGrantOnABaselineGivesItOnceItIsTheDefault() {
        try (SsmClient root = client(ACCOUNT)) {
            String predefined = defaultOf(root, OperatingSystem.DEBIAN);
            String own = root.createPatchBaseline(r -> r.name("iam-default-" + UUID.randomUUID())
                    .operatingSystem(OperatingSystem.DEBIAN)).baselineId();
            try (SsmClient user = userWith(IamTestPolicies.allow("\"" + GET_DEFAULT + "\"", BASELINE_ARN + own))) {
                assertRefusedOn(predefined, () -> defaultOf(user, OperatingSystem.DEBIAN));
                root.registerDefaultPatchBaseline(r -> r.baselineId(own));
                assertEquals(own, defaultOf(user, OperatingSystem.DEBIAN));
                assertRefusedOn(defaultOf(root, OperatingSystem.WINDOWS), user::getDefaultPatchBaseline);
            }
        }
    }

    private SsmClient userWith(String policy) {
        String userName = "ssm-default-iam-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                cleanup, RestAssured.port, auth(ACCOUNT, "iam"), userName);
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), userName, "p", policy);
        return client(credentials.accessKeyId());
    }

    private static SsmClient client(String accessKey) {
        return AwsTestClients.create(SsmClient.builder(), accessKey, Region.US_EAST_1);
    }

    private static String defaultOf(SsmClient ssm, OperatingSystem operatingSystem) {
        return ssm.getDefaultPatchBaseline(r -> r.operatingSystem(operatingSystem)).baselineId();
    }

    private static void assertRefusedOn(String baseline, Executable call) {
        SsmException error = assertThrows(SsmException.class, call);
        assertEquals("AccessDeniedException", error.awsErrorDetails().errorCode());
        assertTrue(error.awsErrorDetails().errorMessage().contains(
                "is not authorized to perform: " + GET_DEFAULT + " on resource: " + BASELINE_ARN + baseline + " "),
                error.awsErrorDetails().errorMessage());
    }
}
