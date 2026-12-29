package io.floci.aws.services.verifiedpermissions;

import io.floci.aws.testing.AwsTestClients;
import io.restassured.response.ValidatableResponse;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;

/** Policy stores and the customer managed keys they are encrypted with, for the tests of who may use the keys. */
public final class VerifiedPermissionsKeyFixture {

    /** "At a minimum, Amazon Verified Permissions requires the following permissions on a customer managed key". */
    public static final List<String> NEEDED = List.of("kms:Decrypt", "kms:Encrypt", "kms:ReEncryptTo",
            "kms:ReEncryptFrom", "kms:DescribeKey", "kms:GenerateDataKeyWithoutPlaintext");

    private static final String CONTENT_TYPE = "application/x-amz-json-1.0";

    private VerifiedPermissionsKeyFixture() {
    }

    public static KmsClient kms(String account) {
        return AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1);
    }

    /** A key whose policy lets the account and {@code more} use it. */
    public static String createKey(String account, String... more) {
        try (KmsClient kms = kms(account)) {
            return kms.createKey(create -> create.policy(keyPolicy(account, more))).keyMetadata().arn();
        }
    }

    static String keyPolicy(String account, String... more) {
        String own = """
                {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"kms:*","Resource":"*"}"""
                .formatted(account);
        return policyOf(more.length == 0 ? own : own + "," + String.join(",", more));
    }

    /** The guide's key policy statement for Verified Permissions, for the policy stores of {@code account}. */
    public static String serviceStatement(String account) {
        return withPrincipal(statement("Allow", NEEDED, "*"), """
                "Condition":{"StringEquals":{"aws:SourceAccount":"%s"},
                  "ArnLike":{"aws:SourceArn":"arn:aws:verifiedpermissions::%s:policy-store/*"}}"""
                .formatted(account, account));
    }

    private static String withPrincipal(String statement, String condition) {
        return statement.substring(0, statement.lastIndexOf('}'))
                + ",\"Principal\":{\"Service\":\"verifiedpermissions.amazonaws.com\"}," + condition + "}";
    }

    public static ValidatableResponse call(int port, String authorization, String action, String body) {
        return given().port(port).header("Authorization", authorization).contentType(CONTENT_TYPE)
                .header("X-Amz-Target", "VerifiedPermissions." + action).body(body).post("/").then();
    }

    /** The body of a CreatePolicyStore under {@code key}, {@code context} being the pairs it adds. */
    static String store(String key, String context) {
        return """
                {"validationSettings": {"mode": "OFF"}, "encryptionSettings": {"kmsEncryptionSettings": {
                  "key": "%s", "encryptionContext": {%s}}}}""".formatted(key, context);
    }
}
