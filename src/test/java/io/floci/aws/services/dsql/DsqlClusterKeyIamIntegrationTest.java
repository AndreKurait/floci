package io.floci.aws.services.dsql;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KeySpec;
import software.amazon.awssdk.services.kms.model.KeyUsageType;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;

/**
 * Aurora DSQL needs the permission to use a cluster's customer managed key "on behalf of the principal who makes the
 * selection" (https://docs.aws.amazon.com/aurora-dsql/latest/userguide/data-encryption.html). With IAM enforcement on,
 * whoever creates a cluster under a key, or gives a cluster one, needs the permissions on it, and a request refused for
 * them changes nothing.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class DsqlClusterKeyIamIntegrationTest {

    private static final List<String> NEEDED =
            List.of("kms:Decrypt", "kms:Encrypt", "kms:GenerateDataKey", "kms:DescribeKey");
    private static final String CONTEXT = "kms:EncryptionContext:aws:dsql:ClusterId";

    /** The requests that give a cluster its key. */
    enum Request {
        CREATE, UPDATE
    }

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(780000000000L, 789999999999L));
    private final String user = uniqueName("dsql-");
    private String caller;
    private String cluster;

    @BeforeEach
    void open() {
        caller = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(account, "iam"), user).accessKeyId();
        cluster = send(account, "/cluster", Map.of("deletionProtectionEnabled", false)).statusCode(200)
                .extract().path("identifier");
    }

    @AfterEach
    void close() {
        send(account, "/cluster/" + cluster, Map.of("deletionProtectionEnabled", false)).statusCode(200);
        given().header("Authorization", auth(account, "dsql")).delete("/cluster/" + cluster).then().statusCode(200);
    }

    // Catches: a permission DSQL's requests need that is not asked for, one asked for that AWS's handlers don't have,
    // or a cluster that a refused request leaves or changes.
    @ParameterizedTest
    @EnumSource
    void aClusterUnderAKeyNeedsThePermissionsOfItsRequests(Request request) {
        String key = key(Region.US_EAST_1);
        for (String missing : NEEDED) {
            allow(statement("Allow", NEEDED.stream().filter(action -> !action.equals(missing)).toList(), key));
            assertRefused(request, key, missing);
        }
        String all = statement("Allow", NEEDED, key);
        allow(all, unless("kms:ViaService", "dsql.us-west-2.amazonaws.com"));
        assertRefused(request, key, NEEDED.getFirst());

        allow(all, unless("kms:ViaService", "dsql.us-east-1.amazonaws.com"));
        assertGiven(request, "alias/clusters", key);
    }

    // Catches: the encryption context the user guide gives not read, or something other than the cluster's identifier
    // taken for it.
    @ParameterizedTest
    @EnumSource
    void aPolicyMayNameTheClusterOfTheEncryptionContext(Request request) {
        String key = key(Region.US_EAST_1);
        List<String> encrypting = NEEDED.subList(0, 3);
        String describing = statement("Allow", "kms:DescribeKey", key);
        allow(describing, onlyWith(encrypting, CONTEXT, "arn:*"));
        assertRefused(request, key, NEEDED.getFirst());
        allow(describing, onlyWith(encrypting, "kms:EncryptionContextKeys", "aws:dsql:other"));
        assertRefused(request, key, NEEDED.getFirst());

        allow(describing, onlyWith(encrypting, CONTEXT, request == Request.UPDATE ? cluster : "?".repeat(26)));
        assertGiven(request, key, key);
    }

    // Catches: a condition on what the guide doesn't say of a request taken as met.
    @Test
    void aConditionOnWhatNoPageSaysOfTheRequestRefuses() {
        String key = key(Region.US_EAST_1);
        allow(statement("Allow", NEEDED.subList(0, 3), key),
                onlyWith(List.of("kms:DescribeKey"), "kms:RequestAlias", "*"));
        assertRefused(Request.CREATE, key, "kms:DescribeKey");
    }

    // Catches: a permission asked for on AWS's own key, or for a request that names no key.
    @Test
    void theKeyOfAwsAndAnUpdateWithoutAKeyNeedNoPermission() {
        String key = key(Region.US_EAST_1);
        send(account, "/cluster/" + cluster, Map.of("kmsEncryptionKey", key)).statusCode(200);
        allow();
        send(caller, "/cluster/" + cluster, Map.of("deletionProtectionEnabled", true)).statusCode(200);
        read().body("encryptionDetails.kmsKeyArn", equalTo(key)).body("deletionProtectionEnabled", equalTo(true));

        assertGiven(Request.UPDATE, "AWS_OWNED_KMS_KEY", null);
        assertGiven(Request.CREATE, "AWS_OWNED_KMS_KEY", null);
    }

    // Catches: a cluster under a key that isn't there, is disabled, is asymmetric or is one of another Region.
    @ParameterizedTest
    @EnumSource
    void aKeyThatCannotEncryptAClusterIsRefused(Request request) {
        String elsewhere = key(Region.US_WEST_2);
        String disabled = key(Region.US_EAST_1);
        allow(statement("Allow", "kms:*", "*"));
        try (KmsClient kms = kms(Region.US_EAST_1)) {
            kms.disableKey(disable -> disable.keyId(disabled));
            String asymmetric = kms.createKey(create -> create.keyUsage(KeyUsageType.ENCRYPT_DECRYPT)
                    .keySpec(KeySpec.RSA_2048)).keyMetadata().arn();
            for (String key : List.of("alias/none", disabled, asymmetric, elsewhere)) {
                send(request, key).statusCode(400).body("__type", equalTo("ValidationException"));
            }
        }
        assertNothingChanged();
    }

    private void assertRefused(Request request, String key, String action) {
        send(request, key).statusCode(403).body("__type", equalTo("AccessDeniedException"))
                .body("message", containsString("user/" + user + " is not authorized to perform: " + action
                        + " on resource: " + key));
        assertNothingChanged();
    }

    private void assertNothingChanged() {
        given().header("Authorization", auth(account, "dsql")).get("/cluster").then().statusCode(200)
                .body("clusters", hasSize(1));
        read().body("encryptionDetails.kmsKeyArn", nullValue()).body("deletionProtectionEnabled", equalTo(false));
    }

    /** Has the caller give a cluster the key {@code named} names, which then has {@code key}. */
    private void assertGiven(Request request, String named, String key) {
        String identifier = send(request, named).statusCode(200).extract().path("identifier");
        given().header("Authorization", auth(account, "dsql")).get("/cluster/" + identifier).then().statusCode(200)
                .body("encryptionDetails.kmsKeyArn", key == null ? nullValue() : equalTo(key));
    }

    private ValidatableResponse send(Request request, String key) {
        return send(caller, request == Request.CREATE ? "/cluster" : "/cluster/" + cluster,
                Map.of("kmsEncryptionKey", key, "deletionProtectionEnabled", true));
    }

    private static ValidatableResponse send(String accessKeyId, String path, Map<String, Object> body) {
        return given().contentType("application/json").header("Authorization", auth(accessKeyId, "dsql")).body(body)
                .post(path).then();
    }

    private ValidatableResponse read() {
        return given().header("Authorization", auth(account, "dsql")).get("/cluster/" + cluster).then()
                .statusCode(200);
    }

    /** A new key of the account, under the alias {@code alias/clusters}. */
    private String key(Region region) {
        try (KmsClient kms = kms(region)) {
            String key = kms.createKey().keyMetadata().arn();
            kms.createAlias(request -> request.aliasName("alias/clusters").targetKeyId(key));
            return key;
        }
    }

    private KmsClient kms(Region region) {
        return AwsTestClients.create(KmsClient.builder(), account, region);
    }

    private static String unless(String conditionKey, String value) {
        return """
                {"Effect":"Deny","Action":"kms:*","Resource":"*","Condition":{"StringNotEquals":{"%s":"%s"}}}"""
                .formatted(conditionKey, value);
    }

    private static String onlyWith(List<String> actions, String conditionKey, String value) {
        String allowed = statement("Allow", actions, "*");
        return allowed.substring(0, allowed.lastIndexOf('}')) + """
                ,"Condition":{"ForAnyValue:StringLike":{"%s":"%s"}}}""".formatted(conditionKey, value);
    }

    /** Gives the calling user DSQL's own permissions and {@code statements}, replacing what it had. */
    private void allow(String... statements) {
        String own = statement("Allow", "dsql:*", "*");
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), user, "dsql",
                policyOf(statements.length == 0 ? own : own + "," + String.join(",", statements)));
    }
}
