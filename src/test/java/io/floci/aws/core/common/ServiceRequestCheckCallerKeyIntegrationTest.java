package io.floci.aws.core.common;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.function.BiFunction;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A service that finishes its caller's work after the request was answered, as Athena writes the files of a
 * {@code CREATE TABLE AS} while the query runs, asks IAM again for each request it makes, with the access key the
 * request was signed with. A key that ended since is refused as a request signed with it is; one that can still be
 * used is decided by its policies.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ServiceRequestCheckCallerKeyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String WRITE = "s3:PutObject";
    private static final String FIRST = "arn:aws:s3:::job-bucket/t/first";
    private static final String SECOND = "arn:aws:s3:::job-bucket/t/second";
    private static final String OUTSIDE = "arn:aws:s3:::job-bucket/other/file";
    private static final String MAY_WRITE = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:PutObject",
              "Resource":"arn:aws:s3:::job-bucket/t/*"}]}""";

    @TestHTTPResource("/")
    static URI baseUri;

    @Inject
    IamEnforcementFilter enforcement;

    @Inject
    IamService iamService;

    @Inject
    MutableClock clock;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** How the key a job was started with ends while the job runs, and what S3 tells of such a key. */
    private enum Ending {
        DELETED("The AWS Access Key Id you provided does not exist in our records."),
        DEACTIVATED("The AWS Access Key Id you provided does not exist in our records."),
        EXPIRED("The provided token has expired.");

        private final String told;

        Ending(String told) {
            this.told = told;
        }
    }

    @ParameterizedTest
    @EnumSource(Ending.class)
    void aKeyThatEndsBetweenTwoRequestsOfAJobIsRefusedAtTheNext(Ending ending) {
        String name = "job-caller-" + suffix();
        String accessKeyId = ending == Ending.EXPIRED ? session() : user(name).accessKeyId();
        BiFunction<String, String, Optional<String>> check = checkAs(accessKeyId);
        assertEquals(Optional.empty(), check.apply(WRITE, FIRST));

        switch (ending) {
            case DELETED -> key("DeleteAccessKey", "UserName", name, "AccessKeyId", accessKeyId);
            case DEACTIVATED -> key("UpdateAccessKey", "UserName", name, "AccessKeyId", accessKeyId,
                    "Status", "Inactive");
            case EXPIRED -> clock.advance(Duration.ofMinutes(16));
        }

        // Asked again, it is told the same: an expired session is not deleted by the first refusal.
        assertEquals(Optional.of(ending.told), check.apply(WRITE, FIRST));
        assertEquals(Optional.of(ending.told), check.apply(WRITE, SECOND));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aKeyThatStaysIsDecidedByItsPoliciesAtEachRequest(boolean ofASession) {
        BiFunction<String, String, Optional<String>> check = checkAs(
                ofASession ? session() : user("job-caller-" + suffix()).accessKeyId());

        assertEquals(Optional.empty(), check.apply(WRITE, FIRST));
        assertEquals(Optional.empty(), check.apply(WRITE, SECOND));
        assertTrue(check.apply(WRITE, OUTSIDE).orElseThrow().contains("is not authorized to perform: " + WRITE));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"test", ACCOUNT})
    void aJobOfNoSignerOrOfARootKeyIsAllowedAtEachRequest(String accessKeyId) {
        BiFunction<String, String, Optional<String>> check = checkAs(accessKeyId);

        assertEquals(Optional.empty(), check.apply(WRITE, FIRST));
        assertEquals(Optional.empty(), check.apply(WRITE, OUTSIDE));
    }

    private UserCredentials user(String name) {
        UserCredentials key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), name);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), name, "p", MAY_WRITE);
        return key;
    }

    /** The key of a session of a role that may write, which lives for 15 minutes. */
    private String session() {
        String role = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", "job-role-" + suffix(),
                MAY_WRITE);
        String accessKeyId = "ASIAJOB" + suffix().toUpperCase(Locale.ROOT) + "00000";
        cleanup.register(() -> iamService.unregisterSession(ACCOUNT, accessKeyId));
        iamService.registerSessionForAccount(ACCOUNT, accessKeyId, "secret", role,
                clock.instant().plus(Duration.ofMinutes(15)), null);
        return accessKeyId;
    }

    private static void key(String action, String... parameters) {
        EnforcementFixtures.query(baseUri.getPort(), auth(ACCOUNT, "iam"), action, parameters).statusCode(200);
    }

    /** The check a service makes for the caller whose request it is serving, asked later as the job goes on. */
    private BiFunction<String, String, Optional<String>> checkAs(String accessKeyId) {
        return RequestScopes.callAsCaller(ACCOUNT, REGION, accessKeyId, null,
                () -> enforcement.serviceRequestCheck(ServicePrincipals.of("athena")));
    }
}
