package io.floci.aws.services.kms;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

/**
 * Under IAM enforcement, a grant on another account's key authorizes its grantee on its own:
 * "users and roles in the external account cannot use the KMS key until you attach IAM policies
 * that delegate those permissions, or use grants to manage access to the KMS key"
 * (KMS Developer Guide, key-policy-modifying-external-accounts). The grantee's identity policy
 * here allows KMS only on its own account's keys.
 * Explicit denies still win, and without a grant the request stays refused.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class KmsCrossAccountGrantIamEnforcementIntegrationTest {

    private static final String KMS_CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final String OWNER = "000000000311";
    private static final String GRANTEE = "000000000312";
    private static final String OBJECTS_ONLY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:*","Resource":"*"}]}""";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static Response kms(String accessKeyId, String operation, String body) {
        return given()
                .header("Authorization", auth(accessKeyId, "kms"))
                .header("X-Amz-Target", "TrentService." + operation)
                .contentType(KMS_CONTENT_TYPE)
                .body(body)
                .when().post("/");
    }

    private static String plaintext() {
        return Base64.getEncoder().encodeToString("grant-plaintext".getBytes(StandardCharsets.UTF_8));
    }

    private EnforcementFixtures.UserCredentials granteeUser(String userName, String extraStatement) {
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                cleanup, RestAssured.port, auth(GRANTEE, "iam"), userName);
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(GRANTEE, "iam"), userName, "own-keys", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Action":["kms:Encrypt","kms:Decrypt","kms:DescribeKey","kms:CreateGrant","kms:RetireGrant"],
                  "Resource":"arn:aws:kms:us-east-1:%s:key/*"}%s]}""".formatted(GRANTEE, extraStatement));
        return credentials;
    }

    private static String customerKey() {
        return kms(OWNER, "CreateKey", "{\"Description\":\"customer key\"}")
                .then().statusCode(200).extract().path("KeyMetadata.Arn");
    }

    private static Response grant(String keyArn, String grantee, String operations) {
        return kms(OWNER, "CreateGrant", "{\"KeyId\":\"" + keyArn + "\",\"GranteePrincipal\":\"" + grantee
                + "\",\"RetiringPrincipal\":\"" + grantee + "\",\"Operations\":" + operations + "}")
                .then().statusCode(200).extract().response();
    }

    @Test
    void aGrantOnAnotherAccountsKeyAuthorizesItsGranteeWithoutAnIdentityPolicyForThatKey() {
        String userName = "grantee-" + UUID.randomUUID().toString().substring(0, 8);
        EnforcementFixtures.UserCredentials user = granteeUser(userName, "");
        String userArn = "arn:aws:iam::" + GRANTEE + ":user/" + userName;
        String keyArn = customerKey();
        String ungranted = customerKey();
        Response grant = grant(keyArn, userArn, "[\"Encrypt\"]");
        String grantToken = grant.path("GrantToken");

        kms(user.accessKeyId(), "Encrypt", "{\"KeyId\":\"" + keyArn + "\",\"Plaintext\":\"" + plaintext()
                + "\",\"GrantTokens\":[\"" + grantToken + "\"]}")
                .then().statusCode(200).body("CiphertextBlob", notNullValue()).body("KeyId", equalTo(keyArn));
        // The retiring principal retires its grant by key ID and grant ID (RetireGrant API reference).
        kms(user.accessKeyId(), "RetireGrant", "{\"KeyId\":\"" + keyArn + "\",\"GrantId\":\""
                + grant.path("GrantId") + "\"}")
                .then().statusCode(200);
        // Retired: the grant no longer authorizes the grantee.
        kms(user.accessKeyId(), "Encrypt", "{\"KeyId\":\"" + keyArn + "\",\"Plaintext\":\"" + plaintext() + "\"}")
                .then().statusCode(400).body("__type", equalTo("AccessDeniedException"));
        // No grant on this key: still refused.
        kms(user.accessKeyId(), "Encrypt", "{\"KeyId\":\"" + ungranted + "\",\"Plaintext\":\"" + plaintext() + "\"}")
                .then().statusCode(400).body("__type", equalTo("AccessDeniedException"));
    }

    @Test
    void aGrantOnAnotherAccountsKeyAuthorizesDeriveSharedSecretToo() {
        String userName = "derive-" + UUID.randomUUID().toString().substring(0, 8);
        EnforcementFixtures.UserCredentials user = granteeUser(userName, "");
        String userArn = "arn:aws:iam::" + GRANTEE + ":user/" + userName;
        String keyArn = keyAgreementKey();
        String publicKey = kms(OWNER, "GetPublicKey", "{\"KeyId\":\"" + keyArn + "\"}")
                .then().statusCode(200).extract().path("PublicKey");
        String derive = "{\"KeyId\":\"" + keyArn + "\",\"KeyAgreementAlgorithm\":\"ECDH\",\"PublicKey\":\""
                + publicKey + "\"}";

        kms(user.accessKeyId(), "DeriveSharedSecret", derive)
                .then().statusCode(400).body("__type", equalTo("AccessDeniedException"));
        grant(keyArn, userArn, "[\"DeriveSharedSecret\"]");
        kms(user.accessKeyId(), "DeriveSharedSecret", derive)
                .then().statusCode(200).body("SharedSecret", notNullValue()).body("KeyId", equalTo(keyArn));
    }

    private static String keyAgreementKey() {
        return kms(OWNER, "CreateKey", "{\"KeyUsage\":\"KEY_AGREEMENT\",\"KeySpec\":\"ECC_NIST_P256\"}")
                .then().statusCode(200).extract().path("KeyMetadata.Arn");
    }

    @Test
    void aDecryptNamingNoKeyIsAuthorizedAgainstTheKeyThatEncryptedTheCiphertextInItsOwnersAccount() {
        // Decrypt's KeyId is optional: "AWS KMS gets the KMS key that was used to encrypt the data from
        // metadata in the ciphertext blob" (Decrypt API reference), and kms:Decrypt is authorized on that
        // key. A caller whose policy names only the other account's key must therefore be allowed, not
        // refused as if it had asked for a key of its own account.
        String userName = "decrypter-" + UUID.randomUUID().toString().substring(0, 8);
        String keyArn = customerKey();
        EnforcementFixtures.UserCredentials user = EnforcementFixtures.createUser(
                cleanup, RestAssured.port, auth(GRANTEE, "iam"), userName);
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(GRANTEE, "iam"), userName, "that-key", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Action":["kms:Encrypt","kms:Decrypt"],"Resource":"%s"}]}""".formatted(keyArn));
        grant(keyArn, "arn:aws:iam::" + GRANTEE + ":user/" + userName, "[\"Encrypt\",\"Decrypt\"]");
        String ciphertext = kms(user.accessKeyId(), "Encrypt", "{\"KeyId\":\"" + keyArn + "\",\"Plaintext\":\""
                + plaintext() + "\"}").then().statusCode(200).extract().path("CiphertextBlob");

        kms(user.accessKeyId(), "Decrypt", "{\"CiphertextBlob\":\"" + ciphertext + "\"}")
                .then().statusCode(200).body("KeyId", equalTo(keyArn)).body("Plaintext", equalTo(plaintext()));
    }

    @Test
    void aDecryptNamingNoKeyStaysRefusedWhenThePolicyDoesNotNameTheCiphertextsKey() {
        String userName = "other-key-" + UUID.randomUUID().toString().substring(0, 8);
        String keyArn = customerKey();
        String otherKey = customerKey();
        EnforcementFixtures.UserCredentials user = EnforcementFixtures.createUser(
                cleanup, RestAssured.port, auth(GRANTEE, "iam"), userName);
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(GRANTEE, "iam"), userName, "other-key", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"kms:Encrypt","Resource":"%s"},
                  {"Effect":"Allow","Action":"kms:Decrypt","Resource":"%s"}]}""".formatted(keyArn, otherKey));
        grant(keyArn, "arn:aws:iam::" + GRANTEE + ":user/" + userName, "[\"Encrypt\"]");
        String ciphertext = kms(user.accessKeyId(), "Encrypt", "{\"KeyId\":\"" + keyArn + "\",\"Plaintext\":\""
                + plaintext() + "\"}").then().statusCode(200).extract().path("CiphertextBlob");

        kms(user.accessKeyId(), "Decrypt", "{\"CiphertextBlob\":\"" + ciphertext + "\"}")
                .then().statusCode(400).body("__type", equalTo("AccessDeniedException"));
    }

    /**
     * S3 asks KMS for the session that writes an object or reads it. A policy that names a session is "not limited by
     * the session policy" (IAM User Guide, "Session policies"), and neither is a grant that does, while one that names
     * the role is.
     */
    @Test
    void aGrantToASessionLetsS3UseTheKeyForItPastTheSessionsOwnPolicy() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "session-grants-" + suffix;
        EnforcementFixtures.createBucket(cleanup, RestAssured.port, auth(GRANTEE, "s3"), bucket);
        String role = EnforcementFixtures.createRole(cleanup, RestAssured.port, GRANTEE, "/", "writer-" + suffix,
                OBJECTS_ONLY.replace("s3:*", "*"));
        String sessionArn = "arn:aws:sts::" + GRANTEE + ":assumed-role/writer-" + suffix + "/granted";
        String granted = session(role, "granted", OBJECTS_ONLY);
        String another = session(role, "another", OBJECTS_ONLY);
        String denied = session(role, "granted", OBJECTS_ONLY.replace("\"Statement\":[",
                "\"Statement\":[{\"Effect\":\"Deny\",\"Action\":\"kms:*\",\"Resource\":\"*\"},"));

        for (String owner : List.of(GRANTEE, OWNER)) {
            String keyArn = kms(owner, "CreateKey", "{}").then().statusCode(200).extract().path("KeyMetadata.Arn");
            putEncrypted(granted, bucket, keyArn).then().statusCode(403);
            grantObjects(owner, keyArn, role);
            putEncrypted(granted, bucket, keyArn).then().statusCode(403)
                    .body(containsString("no session policy allows the kms:GenerateDataKey action"));
            grantObjects(owner, keyArn, sessionArn);

            putEncrypted(granted, bucket, keyArn).then().statusCode(200);
            given().header("Authorization", auth(granted, "s3")).when().get("/" + bucket + "/object")
                    .then().statusCode(200).body(equalTo("content"));
            putEncrypted(another, bucket, keyArn).then().statusCode(403);
            putEncrypted(denied, bucket, keyArn).then().statusCode(403)
                    .body(containsString("with an explicit deny in a session policy"));
        }
    }

    /** The access key ID of a session of {@code role} that {@code policy} limits. */
    private static String session(String role, String name, String policy) {
        return EnforcementFixtures.query(RestAssured.port, auth(GRANTEE, "sts"), "AssumeRole", "RoleArn", role,
                        "RoleSessionName", name, "Policy", policy)
                .statusCode(200).extract().xmlPath()
                .getString("AssumeRoleResponse.AssumeRoleResult.Credentials.AccessKeyId");
    }

    private static void grantObjects(String owner, String keyArn, String grantee) {
        kms(owner, "CreateGrant", "{\"KeyId\":\"" + keyArn + "\",\"GranteePrincipal\":\"" + grantee
                + "\",\"Operations\":[\"GenerateDataKey\",\"Decrypt\"]}").then().statusCode(200);
    }

    private static Response putEncrypted(String accessKeyId, String bucket, String keyArn) {
        return given().header("Authorization", auth(accessKeyId, "s3"))
                .header("x-amz-server-side-encryption", "aws:kms")
                .header("x-amz-server-side-encryption-aws-kms-key-id", keyArn)
                .body("content").when().put("/" + bucket + "/object");
    }

    @Test
    void anExplicitDenyOverridesAGrantOnAnotherAccountsKey() {
        String userName = "denied-" + UUID.randomUUID().toString().substring(0, 8);
        EnforcementFixtures.UserCredentials user = granteeUser(userName,
                ",{\"Effect\":\"Deny\",\"Action\":\"kms:Encrypt\",\"Resource\":\"*\"}");
        String keyArn = customerKey();
        grant(keyArn, "arn:aws:iam::" + GRANTEE + ":user/" + userName, "[\"Encrypt\"]");

        kms(user.accessKeyId(), "Encrypt", "{\"KeyId\":\"" + keyArn + "\",\"Plaintext\":\"" + plaintext() + "\"}")
                .then().statusCode(400).body("__type", equalTo("AccessDeniedException"));
    }
}
