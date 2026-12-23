package io.floci.aws.services.kms;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A request a service makes to KMS for its caller, on a key it has found, is decided for a role as for a signer, and
 * for a signer IAM cannot tell it is refused.
 *
 * <p>A CreateGrant whose caller has the permission from a grant alone is decided by its body, as the caller's own is:
 * such a principal "can only create grants that allow some or all of the operations in the parent grant" (KMS
 * developer guide, "Granting CreateGrant permission").
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class KmsForwardedRequestIamEnforcementIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String NO_KMS_ACTION = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ec2:CreateVolume","Resource":"*"}]}""";
    private static final Forwarded CREATE_GRANT = new Forwarded("kms:CreateGrant", "key", "kms:ViaService",
            "dynamodb", false, null, null, null);
    private static final Forwarded DECRYPT = new Forwarded("kms:Decrypt", "key", "kms:ViaService", "dynamodb", false,
            null, null, null);

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    IamEnforcementFilter iamEnforcementFilter;

    @Inject
    RoleResourceAccessAuthorizer roleAccess;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aSignersGrantLetsAServiceCreateAGrantOfItsOperationsAlone() {
        String userName = "forwarded-grant-" + UUID.randomUUID().toString().substring(0, 8);
        String accessKeyId = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), userName)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), userName, "inline", NO_KMS_ACTION);
        String key = customerKey();

        assertOnlyTheGrantedOperationsAreDelegated(key, "arn:aws:iam::" + ACCOUNT + ":user/" + userName,
                request -> iamEnforcementFilter.forwardedRefusal(auth(accessKeyId, "dynamodb"), CREATE_GRANT, key,
                        REGION, request));
    }

    @Test
    void aRolesGrantLetsAServiceCreateAGrantOfItsOperationsAlone() {
        String roleArn = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/",
                "forwarded-grant-" + UUID.randomUUID().toString().substring(0, 8), NO_KMS_ACTION);
        String key = customerKey();

        assertOnlyTheGrantedOperationsAreDelegated(key, roleArn, request -> roleAccess.forwardedRefusal(roleArn,
                CREATE_GRANT, key, REGION, request));
    }

    /** Whom a policy lets a grant be for is its to limit, so a grant for nobody knows whom is not one for nobody. */
    @Test
    void aGrantWhoseGranteeIsUnknownMeetsEachDenyOnItAndNoAllow() {
        Forwarded grant = new Forwarded("kms:CreateGrant", "key", "kms:ViaService", "ec2", false, null, null, null,
                "ec2.amazonaws.com", Map.of("Operations", List.of("Decrypt")), Set.of("Operations"),
                Set.of("GranteePrincipal", "Constraints"));
        String key = customerKey();
        String userName = "unknown-grantee-" + UUID.randomUUID().toString().substring(0, 8);
        String accessKeyId = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), userName)
                .accessKeyId();
        String allow = "{\"Effect\":\"Allow\",\"Action\":\"kms:CreateGrant\",\"Resource\":\"*\"}";
        String other = ",\"Condition\":{\"%s\":{\"%s\":\"arn:aws:iam::" + ACCOUNT + ":role/other\"}}}";
        Map<String, Boolean> refusedByStatements = Map.of(allow, false,
                allow + "," + allow.replace("Allow", "Deny").replaceFirst("}$",
                        other.formatted("StringEquals", "kms:GranteePrincipal")), true,
                allow.replaceFirst("}$", other.formatted("StringNotEquals", "kms:GranteePrincipal")), true,
                allow.replaceFirst("}$", other.formatted("ForAllValues:StringEquals", "kms:EncryptionContextKeys")),
                true);

        refusedByStatements.forEach((statements, refused) -> {
            String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}";
            EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), userName, "inline", policy);
            String roleArn = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/",
                    "unknown-grantee-" + UUID.randomUUID().toString().substring(0, 8), policy);

            assertEquals(refused, decided(request -> iamEnforcementFilter.forwardedRefusal(auth(accessKeyId, "ec2"),
                    grant, key, REGION, request), "{\"Operations\":[\"Decrypt\"]}").isPresent(), policy);
            assertEquals(refused, decided(request -> roleAccess.forwardedRefusal(roleArn, grant, key, REGION, request),
                    "{\"Operations\":[\"Decrypt\"]}").isPresent(), policy);
        });
    }

    /** The guide lists both encryption context keys for CreateGrant, whose constraints alone hold a context. */
    @Test
    void aGrantTheCallerCreatesItselfIsDecidedWithItsConstraintsEncryptionContext() {
        String key = customerKey();
        String userName = "constrained-grant-" + UUID.randomUUID().toString().substring(0, 8);
        String accessKeyId = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), userName)
                .accessKeyId();
        String allow = "{\"Effect\":\"Allow\",\"Action\":\"kms:CreateGrant\",\"Resource\":\"*\"%s}";
        String onTeam = ",\"Condition\":{\"StringEquals\":{\"kms:EncryptionContext:Team\":\"%s\"}}";
        List<String> onlyOpen = List.of(allow.formatted(onTeam.formatted("open")),
                allow.formatted("") + "," + allow.formatted(onTeam.formatted("secret")).replace("Allow", "Deny"),
                allow.formatted("") + "," + allow.formatted(",\"Condition\":{\"ForAnyValue:StringEquals\":"
                        + "{\"kms:EncryptionContextKeys\":\"Project\"}}").replace("Allow", "Deny"));

        for (String statements : onlyOpen) {
            EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), userName, "inline",
                    "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}");
            for (String constraint : List.of("EncryptionContextSubset", "EncryptionContextEquals")) {
                assertEquals(200, createGrant(accessKeyId, key, constraint, "{\"Team\":\"open\"}"), statements);
                assertEquals(400, createGrant(accessKeyId, key, constraint,
                        "{\"Team\":\"secret\",\"Project\":\"x\"}"), statements);
            }
        }
    }

    private static int createGrant(String accessKeyId, String key, String constraint, String context) {
        return given().header("Authorization", auth(accessKeyId, "kms"))
                .header("X-Amz-Target", "TrentService.CreateGrant").contentType("application/x-amz-json-1.1")
                .body("{\"KeyId\":\"" + key + "\",\"GranteePrincipal\":\"arn:aws:iam::" + ACCOUNT
                        + ":root\",\"Operations\":[\"Decrypt\"],\"Constraints\":{\"" + constraint + "\":" + context
                        + "}}")
                .port(baseUri.getPort()).when().post("/").then().extract().statusCode();
    }

    @Test
    void aSignerIamCannotTellIsRefusedAndTheAccountsRootIsNot() {
        String key = customerKey();

        for (String authorization : Arrays.asList(null, "", "Bearer token", auth("AKIAUNKNOWNKEY000000", "dynamodb"),
                "AWS4-HMAC-SHA256 Credential=" + ACCOUNT)) {
            assertEquals(Optional.of("The security token included in the request is invalid."),
                    signerRefusal(authorization, key), String.valueOf(authorization));
        }
        assertEquals(Optional.empty(), signerRefusal(auth(ACCOUNT, "dynamodb"), key));
        assertEquals(Optional.empty(), signerRefusal(auth("test", "dynamodb"), key));
    }

    private Optional<String> signerRefusal(String authorization, String key) {
        return RequestScopes.callAs(ACCOUNT, REGION,
                () -> iamEnforcementFilter.forwardedRefusal(authorization, DECRYPT, key, REGION, null));
    }

    private static void assertOnlyTheGrantedOperationsAreDelegated(String key, String grantee,
                                                                   Function<JsonNode, Optional<String>> refusal) {
        assertTrue(decided(refusal, body(key, "Encrypt")).isPresent());
        kms("CreateGrant", "{\"KeyId\":\"" + key + "\",\"GranteePrincipal\":\"" + grantee
                + "\",\"Operations\":[\"CreateGrant\",\"Encrypt\"]}");

        assertEquals(Optional.empty(), decided(refusal, body(key, "Encrypt")));
        assertTrue(decided(refusal, body(key, "Decrypt")).isPresent());
        // A service that does not say what it sends is refused: the grant is not seen to allow it.
        assertTrue(decided(refusal, null).isPresent());
    }

    private static Optional<String> decided(Function<JsonNode, Optional<String>> refusal, String body) {
        JsonNode request = body == null ? null : JSON.readTree(body);
        return RequestScopes.callAs(ACCOUNT, REGION, () -> refusal.apply(request));
    }

    private static String body(String key, String operation) {
        return "{\"KeyId\":\"" + key + "\",\"GranteePrincipal\":\"arn:aws:iam::" + ACCOUNT
                + ":role/service\",\"Operations\":[\"" + operation + "\"]}";
    }

    private static String customerKey() {
        return given().header("Authorization", auth(ACCOUNT, "kms")).header("X-Amz-Target", "TrentService.CreateKey")
                .contentType("application/x-amz-json-1.1").body("{}").port(baseUri.getPort())
                .when().post("/").then().statusCode(200).extract().path("KeyMetadata.Arn");
    }

    private static void kms(String action, String body) {
        given().header("Authorization", auth(ACCOUNT, "kms")).header("X-Amz-Target", "TrentService." + action)
                .contentType("application/x-amz-json-1.1").body(body).port(baseUri.getPort())
                .when().post("/").then().statusCode(200);
    }
}
