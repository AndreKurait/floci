package io.floci.aws.services.paymentcryptography;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.List;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

/**
 * Payment Cryptography's requests that name what they act on through what the service holds, or inside a structure,
 * are checked on it: the approval team associated with a protected operation, and each key a key translation uses.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class PaymentCryptographyResourceIamIntegrationTest {

    /** An account of the class's own: it has one association with a protected operation in a Region. */
    private static final String ACCOUNT = "000000000491";
    private static final String TEAMS = "arn:aws:mpa:us-east-1:" + ACCOUNT + ":approval-team/";
    private static final String OPERATION = "\"Action\":\"IMPORT_ROOT_PUBLIC_KEY_CERTIFICATE\"";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    /** Reading and ending an association are checked on the team it is with; with none, on any resource. */
    @Test
    void anAssociationIsCheckedOnTheTeamItIsWith() {
        String association = "{" + OPERATION + "}";
        control(ACCOUNT, "AssociateMpaTeam", "{" + OPERATION + ",\"MpaTeamArn\":\"" + TEAMS + "alpha\"}").statusCode(200);
        cleanup.register(() -> control(ACCOUNT, "DisassociateMpaTeam", association));
        String user = uniqueName("payment-team");
        String caller = user(user);

        policy(user, statement("Allow", "payment-cryptography:*", TEAMS + "beta"));
        refused(control(caller, "GetMpaTeamAssociation", association)).body(containsString(TEAMS + "alpha"));
        refused(control(caller, "DisassociateMpaTeam", association)).body(containsString(TEAMS + "alpha"));

        policy(user, statement("Allow", "payment-cryptography:*", "*") + ","
                + statement("Deny", "payment-cryptography:*", TEAMS + "alpha"));
        refused(control(caller, "GetMpaTeamAssociation", association));
        refused(control(caller, "DisassociateMpaTeam", association));

        policy(user, statement("Allow", "payment-cryptography:*", TEAMS + "alpha"));
        control(caller, "GetMpaTeamAssociation", association).statusCode(200);
        control(caller, "DisassociateMpaTeam", association).statusCode(200);
        refused(control(caller, "GetMpaTeamAssociation", association));

        policy(user, statement("Allow", "payment-cryptography:*", "*"));
        control(caller, "GetMpaTeamAssociation", association).statusCode(400)
                .body(containsString("ResourceNotFoundException"));
    }

    /**
     * A key translation is checked on the key pair, the certificate authority's key and the wrapping key it names, the
     * last by its alias too: a grant on two of them does not cover the third, and a deny on one holds. The keys agree
     * on no secret, so a translation whose check passes is refused as invalid.
     */
    @Test
    void aKeyTranslationIsCheckedOnEachKeyItNames() {
        List<String> keys = List.of(key(), key(), key());
        String alias = "alias/" + uniqueName("wrapping");
        control(ACCOUNT, "CreateAlias", "{\"AliasName\":\"" + alias + "\",\"KeyArn\":\"" + keys.getLast() + "\"}")
                .statusCode(200);
        cleanup.register(() -> control(ACCOUNT, "DeleteAlias", "{\"AliasName\":\"" + alias + "\"}"));
        String user = uniqueName("payment-key");
        String caller = user(user);

        for (String wrapping : List.of(keys.getLast(), alias)) {
            for (String missing : keys) {
                policy(user, keys.stream().filter(key -> !key.equals(missing))
                        .map(key -> statement("Allow", "payment-cryptography:TranslateKeyMaterial", key))
                        .collect(Collectors.joining(",")));
                translate(caller, keys, wrapping).statusCode(403).body(containsString(missing));

                policy(user, statement("Allow", "payment-cryptography:TranslateKeyMaterial", "*") + ","
                        + statement("Deny", "payment-cryptography:TranslateKeyMaterial", missing));
                translate(caller, keys, wrapping).statusCode(403);
            }
            policy(user, keys.stream().map(key -> statement("Allow", "payment-cryptography:TranslateKeyMaterial", key))
                    .collect(Collectors.joining(",")));
            translate(caller, keys, wrapping).statusCode(400).body(containsString("ValidationException"));
        }
    }

    /** A refused call of the JSON control plane, which AWS answers with a 400. */
    private static ValidatableResponse refused(ValidatableResponse answer) {
        return answer.statusCode(400).body(containsString("AccessDeniedException"));
    }

    private ValidatableResponse translate(String principal, List<String> keys, String wrapping) {
        return given().port(endpoint.getPort()).contentType("application/json")
                .header("Authorization", EnforcementFixtures.auth(principal, "payment-cryptography"))
                .body("""
                        {"IncomingKeyMaterial":{"DiffieHellmanTr31KeyBlock":{"PrivateKeyIdentifier":"%s",
                         "CertificateAuthorityPublicKeyIdentifier":"%s","PublicKeyCertificate":"LS0tLS1CRUdJTg==",
                         "DeriveKeyAlgorithm":"AES_128","KeyDerivationFunction":"ANSI_X963",
                         "KeyDerivationHashAlgorithm":"SHA_256","DerivationData":{"SharedInformation":"0011"},
                         "WrappedKeyBlock":"%s"}},
                         "OutgoingKeyMaterial":{"Tr31KeyBlock":{"WrappingKeyIdentifier":"%s"}}}
                        """.formatted(keys.getFirst(), keys.get(1), "D0".repeat(40), wrapping))
                .post("/keymaterial/translate").then();
    }

    private String key() {
        String arn = control(ACCOUNT, "CreateKey", """
                {"KeyAttributes":{"KeyAlgorithm":"AES_128","KeyClass":"SYMMETRIC_KEY",
                 "KeyUsage":"TR31_K1_KEY_BLOCK_PROTECTION_KEY",
                 "KeyModesOfUse":{"Encrypt":true,"Decrypt":true,"Wrap":true,"Unwrap":true}},"Exportable":true}
                """).statusCode(200).extract().path("Key.KeyArn");
        cleanup.register(() -> control(ACCOUNT, "DeleteKey", "{\"KeyIdentifier\":\"" + arn + "\"}"));
        return arn;
    }

    private String user(String name) {
        return EnforcementFixtures.createUser(cleanup, endpoint.getPort(), EnforcementFixtures.auth(ACCOUNT, "iam"), name)
                .accessKeyId();
    }

    private void policy(String user, String statements) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), EnforcementFixtures.auth(ACCOUNT, "iam"), user, "payment",
                policyOf(statements));
    }

    private ValidatableResponse control(String principal, String operation, String body) {
        return given().port(endpoint.getPort()).contentType("application/x-amz-json-1.0")
                .header("X-Amz-Target", "PaymentCryptographyControlPlane." + operation)
                .header("Authorization", EnforcementFixtures.auth(principal, "payment-cryptography"))
                .body(body).post("/").then();
    }
}
