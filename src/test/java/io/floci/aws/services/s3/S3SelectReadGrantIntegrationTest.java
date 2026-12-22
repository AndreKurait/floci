package io.floci.aws.services.s3;

import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testutil.S3RequestSigner;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * S3 Select's floci-duck read is made with a grant of that one read, never with the caller's own key. floci-duck is a
 * backend that a request can make run SQL of its choosing, so a caller's long-term secret must not reach it. On AWS,
 * S3 Select reads the object it was asked about within the one request, so the grant is accepted for exactly that
 * read, without the policies being judged again, and for nothing else: not another object, not a write, not a
 * listing, and not after the select is answered.
 *
 * <p>floci-duck stands in here for the sidecar: while the select runs it records the credential it was given and
 * makes the requests a backend holding it could make.
 */
@QuarkusTest
@TestProfile(S3SelectReadGrantIntegrationTest.Profile.class)
class S3SelectReadGrantIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String CSV = "<CSV><FileHeaderInfo>USE</FileHeaderInfo></CSV>";
    private static final S3RequestSigner ROOT = S3RequestSigner.signedAs("test", "test");

    /** IAM enforcement, with S3 checking every request's access and signatures checked everywhere. */
    public static class Profile extends IamEnforcementProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.put("floci.services.s3.enforce-auth", "true");
            overrides.put("floci.auth.validate-signatures", "true");
            return overrides;
        }
    }

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @InjectMock
    FlociDuckClient duck;

    @Inject
    IamService iam;

    @Inject
    KmsService kms;

    private final String bucket = "select-grant-" + UUID.randomUUID().toString().substring(0, 8);

    @BeforeEach
    void createObjects() {
        given().filter(ROOT).put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> given().filter(ROOT).delete("/" + bucket));
        for (String key : List.of("rows.csv", "other.csv")) {
            given().filter(ROOT).body("name\nselected\n").put("/" + bucket + "/" + key).then().statusCode(200);
            cleanup.register(() -> given().filter(ROOT).delete("/" + bucket + "/" + key));
        }
        when(duck.isAvailable()).thenReturn(true);
    }

    @Test
    void floci_duck_reads_with_a_grant_of_the_one_read_and_never_the_callers_key() {
        AccessKey caller = SignedIamUsers.createUser(iam, cleanup, ACCOUNT, "select-" + bucket, "reads",
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":[\"s3:GetObject\","
                        + "\"s3:ListBucket\",\"s3:PutObject\"],\"Resource\":[\"arn:aws:s3:::" + bucket + "\","
                        + "\"arn:aws:s3:::" + bucket + "/*\"]}]}");
        AtomicReference<List<String>> given = new AtomicReference<>();
        Map<String, Integer> answered = new HashMap<>();
        when(duck.query(anyString(), any(), any(), any(), any())).thenAnswer(invocation -> {
            // A long-term key comes with no session token, which List.of would refuse.
            List<String> credential = new ArrayList<>(Arrays.asList(invocation.getArgument(2),
                    invocation.getArgument(3), invocation.getArgument(4)));
            given.set(credential);
            S3RequestSigner grant = S3RequestSigner.signedAs(credential.get(0), credential.get(1), credential.get(2));
            answered.put("the object", given().filter(grant).get("/" + bucket + "/rows.csv").statusCode());
            answered.put("another object", given().filter(grant).get("/" + bucket + "/other.csv").statusCode());
            answered.put("a write", given().filter(grant).body("x").put("/" + bucket + "/rows.csv").statusCode());
            answered.put("a listing", given().filter(grant).get("/" + bucket).statusCode());
            return List.of(Map.of("name", "selected"));
        });

        int selected = given().filter(S3RequestSigner.signedAs(caller.getAccessKeyId(), caller.getSecretAccessKey()))
                .queryParam("select", "")
                .queryParam("select-type", "2")
                .body(S3SelectRequests.body("SELECT s.name FROM S3Object s", CSV, CSV))
                .post("/" + bucket + "/rows.csv")
                .statusCode();

        // What floci-duck was given is checked first: a stub signing as a long-term key, with no session token, fails
        // the select, which would hide that it was handed the caller's key.
        List<String> credential = given.get();
        assertNotNull(credential, "floci-duck was not asked to read the object");
        assertNotEquals(caller.getAccessKeyId(), credential.get(0), "floci-duck was given the caller's key");
        assertFalse(credential.contains(caller.getSecretAccessKey()), "the caller's secret reached floci-duck");
        assertTrue(credential.get(0).startsWith("ASIA"), credential.get(0));
        assertEquals(200, selected);
        assertEquals(Map.of("the object", 200, "another object", 403, "a write", 403, "a listing", 403), answered);
        // The grant ends with the select.
        assertFalse(iam.isPreAuthorizedSession(credential.get(0)));
        assertEquals(403, given().filter(S3RequestSigner.signedAs(credential.get(0), credential.get(1),
                credential.get(2))).get("/" + bucket + "/rows.csv").statusCode());
    }

    /**
     * The grant is not judged again: a bucket policy that refuses the object to every principal but the caller still
     * lets floci-duck read it for the caller's select, as S3 Select's own read is no second request on AWS.
     */
    @Test
    void the_grants_read_is_not_judged_again() {
        AccessKey caller = SignedIamUsers.createUser(iam, cleanup, ACCOUNT, "select-only-" + bucket, "reads",
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"s3:GetObject\","
                        + "\"Resource\":\"arn:aws:s3:::" + bucket + "/*\"}]}");
        String callerArn = "arn:aws:iam::" + ACCOUNT + ":user/select-only-" + bucket;
        given().filter(ROOT)
                .contentType("application/json")
                .body("{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\",\"Principal\":\"*\","
                        + "\"Action\":\"s3:GetObject\",\"Resource\":\"arn:aws:s3:::" + bucket + "/*\","
                        + "\"Condition\":{\"StringNotEquals\":{\"aws:PrincipalArn\":\"" + callerArn + "\"}}}]}")
                .put("/" + bucket + "?policy")
                .then()
                .statusCode(200);
        cleanup.register(() -> given().filter(ROOT).delete("/" + bucket + "?policy"));
        AtomicReference<Integer> read = new AtomicReference<>();
        when(duck.query(anyString(), any(), any(), any(), any())).thenAnswer(invocation -> {
            S3RequestSigner grant = S3RequestSigner.signedAs(invocation.getArgument(2), invocation.getArgument(3),
                    invocation.getArgument(4));
            read.set(given().filter(grant).get("/" + bucket + "/rows.csv").statusCode());
            return List.of(Map.of("name", "selected"));
        });

        given().filter(S3RequestSigner.signedAs(caller.getAccessKeyId(), caller.getSecretAccessKey()))
                .queryParam("select", "")
                .queryParam("select-type", "2")
                .body(S3SelectRequests.body("SELECT s.name FROM S3Object s", CSV, CSV))
                .post("/" + bucket + "/rows.csv")
                .then()
                .statusCode(200);

        assertEquals(200, read.get());
    }

    /**
     * An object encrypted with a customer managed key is read with the grant as well: the select was authorized to
     * decrypt it ({@code kms:Decrypt}, the caller's), so the grant's read of that version under that key needs nothing
     * more.
     */
    @Test
    void an_sse_kms_object_is_read_with_the_key_the_select_was_authorized_to_decrypt() {
        String key = kms.createKey("s3 select " + bucket, "us-east-1").getArn();
        given().filter(ROOT)
                .body("<ServerSideEncryptionConfiguration><Rule><ApplyServerSideEncryptionByDefault>"
                        + "<SSEAlgorithm>aws:kms</SSEAlgorithm><KMSMasterKeyID>" + key + "</KMSMasterKeyID>"
                        + "</ApplyServerSideEncryptionByDefault></Rule></ServerSideEncryptionConfiguration>")
                .put("/" + bucket + "?encryption")
                .then()
                .statusCode(200);
        given().filter(ROOT).body("name\nselected\n").put("/" + bucket + "/rows.csv").then().statusCode(200)
                .header("x-amz-server-side-encryption", "aws:kms");
        AccessKey caller = SignedIamUsers.createUser(iam, cleanup, ACCOUNT, "select-kms-" + bucket, "reads",
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"s3:GetObject\","
                        + "\"Resource\":\"arn:aws:s3:::" + bucket + "/*\"},{\"Effect\":\"Allow\","
                        + "\"Action\":\"kms:Decrypt\",\"Resource\":\"" + key + "\"}]}");
        AtomicReference<Integer> read = new AtomicReference<>();
        when(duck.query(anyString(), any(), any(), any(), any())).thenAnswer(invocation -> {
            S3RequestSigner grant = S3RequestSigner.signedAs(invocation.getArgument(2), invocation.getArgument(3),
                    invocation.getArgument(4));
            read.set(given().filter(grant).get("/" + bucket + "/rows.csv").statusCode());
            return List.of(Map.of("name", "selected"));
        });

        int selected = select(caller);

        assertEquals(200, read.get(), "the grant could not read the object the select was authorized to decrypt");
        assertEquals(200, selected);
    }

    /**
     * The grant reads the version the select was authorized for, and no other: once a write replaces the object, a
     * read or head with the grant is refused, as the new version's tags and KMS key were never judged for the caller.
     */
    @Test
    void a_grant_reads_only_the_version_the_select_was_authorized_for() {
        AccessKey caller = SignedIamUsers.createUser(iam, cleanup, ACCOUNT, "select-version-" + bucket, "reads",
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"s3:GetObject\","
                        + "\"Resource\":\"arn:aws:s3:::" + bucket + "/*\"}]}");
        Map<String, Integer> answered = new HashMap<>();
        when(duck.query(anyString(), any(), any(), any(), any())).thenAnswer(invocation -> {
            S3RequestSigner grant = S3RequestSigner.signedAs(invocation.getArgument(2), invocation.getArgument(3),
                    invocation.getArgument(4));
            answered.put("the version authorized", given().filter(grant).get("/" + bucket + "/rows.csv").statusCode());
            given().filter(ROOT).body("name\nreplaced\n").put("/" + bucket + "/rows.csv").then().statusCode(200);
            answered.put("a read after a replace", given().filter(grant).get("/" + bucket + "/rows.csv").statusCode());
            answered.put("a head after a replace", given().filter(grant).head("/" + bucket + "/rows.csv").statusCode());
            return List.of(Map.of("name", "selected"));
        });

        int selected = select(caller);

        assertEquals(Map.of("the version authorized", 200, "a read after a replace", 403,
                "a head after a replace", 403), answered);
        assertEquals(200, selected);
    }

    private int select(AccessKey caller) {
        return given().filter(S3RequestSigner.signedAs(caller.getAccessKeyId(), caller.getSecretAccessKey()))
                .queryParam("select", "")
                .queryParam("select-type", "2")
                .body(S3SelectRequests.body("SELECT s.name FROM S3Object s", CSV, CSV))
                .post("/" + bucket + "/rows.csv")
                .statusCode();
    }
}
