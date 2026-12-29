package io.floci.aws.services.dsql;

import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.KeyCaller;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.regions.Region;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.KeyCaller.onlyWith;
import static io.floci.aws.testing.KeyCaller.unless;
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
    final KeyCaller caller = new KeyCaller("dsql:*");

    private String cluster;

    @BeforeEach
    void open() {
        cluster = send(caller.account(), "/cluster", Map.of("deletionProtectionEnabled", false)).statusCode(200)
                .extract().path("identifier");
    }

    @AfterEach
    void close() {
        send(caller.account(), "/cluster/" + cluster, Map.of("deletionProtectionEnabled", false)).statusCode(200);
        given().header("Authorization", caller.rootAuth("dsql")).delete("/cluster/" + cluster).then()
                .statusCode(200);
    }

    // Catches: a permission DSQL's requests need that is not asked for, one asked for that AWS's handlers don't have,
    // or a cluster that a refused request leaves or changes.
    @ParameterizedTest
    @EnumSource
    void aClusterUnderAKeyNeedsThePermissionsOfItsRequests(Request request) {
        String key = caller.key(Region.US_EAST_1, "alias/clusters");
        for (String missing : NEEDED) {
            caller.allow(statement("Allow", NEEDED.stream().filter(action -> !action.equals(missing)).toList(), key));
            assertRefused(request, key, missing);
        }
        String all = statement("Allow", NEEDED, key);
        caller.allow(all, unless("kms:ViaService", "dsql.us-west-2.amazonaws.com"));
        assertRefused(request, key, NEEDED.getFirst());

        caller.allow(all, unless("kms:ViaService", "dsql.us-east-1.amazonaws.com"));
        assertGiven(request, "alias/clusters", key);
    }

    // Catches: the encryption context the user guide gives not read, or something other than the cluster's identifier
    // taken for it.
    @ParameterizedTest
    @EnumSource
    void aPolicyMayNameTheClusterOfTheEncryptionContext(Request request) {
        String key = caller.key(Region.US_EAST_1, "alias/clusters");
        List<String> encrypting = NEEDED.subList(0, 3);
        String describing = statement("Allow", "kms:DescribeKey", key);
        caller.allow(describing, onlyWith(encrypting, CONTEXT, "arn:*"));
        assertRefused(request, key, NEEDED.getFirst());
        caller.allow(describing, onlyWith(encrypting, "kms:EncryptionContextKeys", "aws:dsql:other"));
        assertRefused(request, key, NEEDED.getFirst());

        caller.allow(describing, onlyWith(encrypting, CONTEXT, request == Request.UPDATE ? cluster : "?".repeat(26)));
        assertGiven(request, key, key);
    }

    // Catches: a condition on what the guide doesn't say of a request taken as met.
    @Test
    void aConditionOnWhatNoPageSaysOfTheRequestRefuses() {
        String key = caller.key(Region.US_EAST_1, "alias/clusters");
        caller.allow(statement("Allow", NEEDED.subList(0, 3), key),
                onlyWith("kms:DescribeKey", "kms:RequestAlias", "*"));
        assertRefused(Request.CREATE, key, "kms:DescribeKey");
    }

    // Catches: a permission asked for on AWS's own key, or for a request that names no key.
    @Test
    void theKeyOfAwsAndAnUpdateWithoutAKeyNeedNoPermission() {
        String key = caller.key(Region.US_EAST_1, "alias/clusters");
        send(caller.account(), "/cluster/" + cluster, Map.of("kmsEncryptionKey", key)).statusCode(200);
        caller.allow();
        send(caller.accessKeyId(), "/cluster/" + cluster, Map.of("deletionProtectionEnabled", true)).statusCode(200);
        read().body("encryptionDetails.kmsKeyArn", equalTo(key)).body("deletionProtectionEnabled", equalTo(true));

        assertGiven(Request.UPDATE, "AWS_OWNED_KMS_KEY", null);
        assertGiven(Request.CREATE, "AWS_OWNED_KMS_KEY", null);
    }

    // Catches: a cluster under a key that isn't there, is disabled, is asymmetric or is one of another Region.
    @ParameterizedTest
    @EnumSource
    void aKeyThatCannotEncryptAClusterIsRefused(Request request) {
        caller.allow(statement("Allow", "kms:*", "*"));
        for (String key : caller.unusableKeys(Region.US_EAST_1)) {
            send(request, key).statusCode(400).body("__type", equalTo("ValidationException"));
        }
        assertNothingChanged();
    }

    private void assertRefused(Request request, String key, String action) {
        send(request, key).statusCode(403).body("__type", equalTo("AccessDeniedException"))
                .body("message", containsString(caller.refusal(action, key)));
        assertNothingChanged();
    }

    private void assertNothingChanged() {
        given().header("Authorization", caller.rootAuth("dsql")).get("/cluster").then().statusCode(200)
                .body("clusters", hasSize(1));
        read().body("encryptionDetails.kmsKeyArn", nullValue()).body("deletionProtectionEnabled", equalTo(false));
    }

    /** Has the caller give a cluster the key {@code named} names, which then has {@code key}. */
    private void assertGiven(Request request, String named, String key) {
        String identifier = send(request, named).statusCode(200).extract().path("identifier");
        given().header("Authorization", caller.rootAuth("dsql")).get("/cluster/" + identifier).then()
                .statusCode(200).body("encryptionDetails.kmsKeyArn", key == null ? nullValue() : equalTo(key));
    }

    private ValidatableResponse send(Request request, String key) {
        return send(caller.accessKeyId(), request == Request.CREATE ? "/cluster" : "/cluster/" + cluster,
                Map.of("kmsEncryptionKey", key, "deletionProtectionEnabled", true));
    }

    private static ValidatableResponse send(String accessKeyId, String path, Map<String, Object> body) {
        return given().contentType("application/json").header("Authorization", auth(accessKeyId, "dsql")).body(body)
                .post(path).then();
    }

    private ValidatableResponse read() {
        return given().header("Authorization", caller.rootAuth("dsql")).get("/cluster/" + cluster).then()
                .statusCode(200);
    }

}
