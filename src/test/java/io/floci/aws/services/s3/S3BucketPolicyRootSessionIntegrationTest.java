package io.floci.aws.services.s3;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.OrganizationsFixture;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.S3EnforceAuthProfile;
import io.floci.aws.testutil.S3RequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.xml.XmlPath;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

/**
 * Where S3 checks access and IAM enforcement is off, who calls the bucket policy operations as the owner's root past
 * a bucket policy that denies them: "the root principal in a bucket owner's Amazon Web Services account can perform
 * the GetBucketPolicy, PutBucketPolicy, and DeleteBucketPolicy API actions, even if their bucket policy explicitly
 * denies the root principal's access". A session acting as that root does so only for what its own policies allow.
 */
@QuarkusTest
@TestProfile(S3EnforceAuthProfile.class)
class S3BucketPolicyRootSessionIntegrationTest {

    /** Its own management account, so no other class under this profile meets this organization. */
    private static final String MANAGEMENT = "393939393938";
    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final S3RequestSigner ROOT = S3RequestSigner.signedAs("test", "test");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final OrganizationsFixture organizations = new OrganizationsFixture();

    @TestHTTPResource
    URI endpoint;

    @Inject
    IamService iamService;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @AfterEach
    void removeTheOrganization() {
        organizations.cleanup();
    }

    /**
     * AssumeRoot's {@code TaskPolicyArn} "scopes the session to the privileged tasks that can be performed":
     * {@code S3UnlockBucketPolicy} reads, edits and deletes the policy that denies it, and
     * {@code IAMAuditRootUserCredentials} does none of the three.
     */
    @Test
    void anAssumeRootSessionPassesThePolicyOnlyForItsTask() {
        organizations.request(MANAGEMENT, "CreateOrganization", "{\"FeatureSet\":\"ALL\"}")
                .post("/").then().statusCode(200);
        String member = organizations.createAccount(MANAGEMENT, "s3-root-session@example.com", "s3-root-session");
        organizations.request(MANAGEMENT, "EnableAWSServiceAccess", "{\"ServicePrincipal\":\"iam.amazonaws.com\"}")
                .post("/").then().statusCode(200);
        String management = EnforcementFixtures.auth(MANAGEMENT, "iam");
        EnforcementFixtures.query(endpoint.getPort(), management, "EnableOrganizationsRootSessions").statusCode(200);
        String caller = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), management,
                EnforcementFixtures.uniqueName("root-session-caller")).accessKeyId();
        UserCredentials memberUser = EnforcementFixtures.createUser(cleanup, endpoint.getPort(),
                EnforcementFixtures.auth(member, "iam"), EnforcementFixtures.uniqueName("bucket-owner"));
        S3RequestSigner user = S3RequestSigner.signedAs(memberUser.accessKeyId(), memberUser.secretAccessKey());
        String bucket = lockedBucket(user);
        assertRefused(user, bucket);

        assertRefused(assumeRoot(caller, member, "IAMAuditRootUserCredentials"), bucket);

        assertServed(assumeRoot(caller, member, "S3UnlockBucketPolicy"), bucket);
    }

    /** The root's own key, and a GetSessionToken session of it, which no session policy limits. */
    @Test
    void theRootAndItsOwnSessionPassThePolicy() {
        XmlPath credentials = given()
                .header("Authorization", EnforcementFixtures.auth("test", "sts"))
                .formParam("Action", "GetSessionToken")
                .formParam("Version", "2011-06-15")
        .when()
                .post("/")
        .then()
                .statusCode(200)
                .extract().xmlPath().setRootPath("GetSessionTokenResponse.GetSessionTokenResult.Credentials");
        S3RequestSigner session = S3RequestSigner.signedAs(credentials.getString("AccessKeyId"),
                credentials.getString("SecretAccessKey"), credentials.getString("SessionToken"));

        assertServed(session, lockedBucket(ROOT));
        assertServed(ROOT, lockedBucket(ROOT));
    }

    /** Temporary delegation the root approved: the session policy decides each operation. */
    @Test
    void aDelegatedSessionOfTheRootPassesThePolicyOnlyForWhatItsSessionPolicyAllows() {
        String bucket = lockedBucket(ROOT);
        S3RequestSigner reader = delegated("arn:aws:iam::" + DEFAULT_ACCOUNT + ":root",
                EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", "s3:GetBucketPolicy", "*")));

        get(reader, bucket, 200);
        put(reader, bucket, 403);
        delete(reader, bucket, 403);
        delete(ROOT, bucket, 204);
    }

    /** A session whose approver was deleted acts as nobody, not as the account's root. */
    @Test
    void aSessionWhoseIdentityIsGoneIsNotTheRoot() {
        String bucket = lockedBucket(ROOT);

        assertRefused(delegated("arn:aws:iam::" + DEFAULT_ACCOUNT + ":user/"
                        + EnforcementFixtures.uniqueName("deleted-approver"),
                EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", "s3:*", "*"))), bucket);
        delete(ROOT, bucket, 204);
    }

    private S3RequestSigner delegated(String approverArn, String sessionPolicy) {
        String accessKeyId = "ASIA" + EnforcementFixtures.uniqueName("").replaceAll("[^A-Za-z0-9]", "").toUpperCase();
        iamService.registerDelegatedSession(accessKeyId, "delegated-secret", "delegated-token", approverArn,
                Instant.now().plus(1, ChronoUnit.HOURS), sessionPolicy, DEFAULT_ACCOUNT);
        return S3RequestSigner.signedAs(accessKeyId, "delegated-secret", "delegated-token");
    }

    private static S3RequestSigner assumeRoot(String callerAccessKeyId, String member, String taskPolicy) {
        XmlPath credentials = given()
                .header("Authorization", EnforcementFixtures.auth(callerAccessKeyId, "sts"))
                .formParam("Action", "AssumeRoot")
                .formParam("Version", "2011-06-15")
                .formParam("TargetPrincipal", member)
                .formParam("TaskPolicyArn.arn", "arn:aws:iam::aws:policy/root-task/" + taskPolicy)
        .when()
                .post("/")
        .then()
                .statusCode(200)
                .extract().xmlPath().setRootPath("AssumeRootResponse.AssumeRootResult.Credentials");
        return S3RequestSigner.signedAs(credentials.getString("AccessKeyId"),
                credentials.getString("SecretAccessKey"), credentials.getString("SessionToken"));
    }

    /** A bucket of {@code owner} whose policy denies everyone the three operations. */
    private String lockedBucket(S3RequestSigner owner) {
        String bucket = EnforcementFixtures.uniqueName("policy-root-session");
        given().filter(owner)
        .when()
                .put("/" + bucket)
        .then()
                .statusCode(200);
        cleanup.register(() -> given().filter(owner).delete("/" + bucket));
        put(owner, bucket, 200);
        return bucket;
    }

    private static void assertServed(S3RequestSigner caller, String bucket) {
        get(caller, bucket, 200);
        put(caller, bucket, 200);
        delete(caller, bucket, 204);
    }

    private static void assertRefused(S3RequestSigner caller, String bucket) {
        get(caller, bucket, 403);
        put(caller, bucket, 403);
        delete(caller, bucket, 403);
    }

    private static void get(S3RequestSigner caller, String bucket, int status) {
        given().filter(caller)
        .when()
                .get("/" + bucket + "?policy")
        .then()
                .statusCode(status)
                .body(status == 200 ? containsString("s3:DeleteBucketPolicy") : containsString("AccessDenied"));
    }

    private static void put(S3RequestSigner caller, String bucket, int status) {
        given().filter(caller)
                .contentType("application/json")
                .body("""
                        {"Version":"2012-10-17","Statement":[
                          {"Effect":"Deny","Principal":"*","Action":["s3:GetBucketPolicy","s3:PutBucketPolicy",
                           "s3:DeleteBucketPolicy"],"Resource":"arn:aws:s3:::%s"}
                        ]}""".formatted(bucket))
        .when()
                .put("/" + bucket + "?policy")
        .then()
                .statusCode(status);
    }

    private static void delete(S3RequestSigner caller, String bucket, int status) {
        given().filter(caller)
        .when()
                .delete("/" + bucket + "?policy")
        .then()
                .statusCode(status);
    }
}
