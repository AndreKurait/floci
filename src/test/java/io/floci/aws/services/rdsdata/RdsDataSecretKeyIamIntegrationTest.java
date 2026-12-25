package io.floci.aws.services.rdsdata;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.StubbedMocks;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.TestCallers.SIGNER;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * The RDS Data API reads the secret a request names as its caller, "Data API transparently calls Secrets Manager, which
 * allows (or denies) the user's request for the secret", so the caller needs the secret's KMS key as one reading the
 * secret itself does.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class RdsDataSecretKeyIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String CLUSTER = "arn:aws:rds:us-east-1:" + ACCOUNT + ":cluster:orders";
    /** What connecting answers, once the secret is read: no database is behind this test. */
    private static final String CONNECTED = "Could not resolve backend endpoint for RDS runtime orders";

    @TestHTTPResource("/")
    URI endpoint;

    @InjectMock
    RdsDataResourceResolver resolver;

    @Inject
    RdsDataService service;

    @Inject
    ObjectMapper mapper;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private String key;
    private String secret;
    private String request;

    @BeforeEach
    void setUp() {
        resolver = StubbedMocks.install(RdsDataResourceResolver.class,
                mock -> when(mock.resolve(any(), any())).thenReturn(new RdsDataResourceResolver.DatabaseTarget(CLUSTER,
                        "orders", DatabaseEngine.POSTGRES, "admin", "password", "app")));
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "test", Region.US_EAST_1, endpoint);
                SecretsManagerClient secrets = AwsTestClients.create(SecretsManagerClient.builder(), "test",
                        Region.US_EAST_1, endpoint)) {
            key = kms.createKey().keyMetadata().arn();
            secret = secrets.createSecret(r -> r.name("rds-data-" + UUID.randomUUID()).kmsKeyId(key)
                    .secretString("{\"username\":\"app\",\"password\":\"pw\"}")).arn();
            cleanup.register(() -> {
                try (SecretsManagerClient admin = AwsTestClients.create(SecretsManagerClient.builder(), "test",
                        Region.US_EAST_1, endpoint)) {
                    admin.deleteSecret(r -> r.secretId(secret).forceDeleteWithoutRecovery(true));
                }
            });
            request = request(secret);
        }
    }

    @Test
    void aSignerNeedsTheKeyOfTheSecretItNames() {
        String allowed = statement("Allow", "rds-data:*", "*") + "," + statement("Allow", "secretsmanager:*", "*");

        for (String operation : new String[] {"Execute", "BeginTransaction"}) {
            send(user(allowed), operation).statusCode(400).body("__type", equalTo("SecretsErrorException"))
                    .body("message", containsString("kms:Decrypt on resource: " + key));
            send(user(allowed + "," + statement("Allow", "kms:*", "*") + "," + statement("Deny", "kms:Decrypt", key)),
                    operation).body("__type", equalTo("SecretsErrorException"));
            send(user(allowed + "," + statement("Allow", "kms:Decrypt", key)), operation)
                    .body(containsString(CONNECTED)).body(not(containsString("SecretsErrorException")));
        }
    }

    /**
     * The secret is found first and its full ARN checked: a name or an ARN without the random suffix reaches the same
     * secret, so it takes the same permission and meets the same Deny, for a signer and for a role.
     */
    @Test
    void aSecretIsCheckedOnItsFullArnHoweverTheRequestNamesIt() {
        String decrypt = statement("Allow", "kms:Decrypt", key);
        String denied = statement("Deny", "secretsmanager:GetSecretValue", secret);
        String partial = secret.substring(0, secret.length() - "-AbCdEf".length());
        String read = statement("Allow", "secretsmanager:GetSecretValue", partial + "-??????");

        for (String named : List.of(secret, partial, partial.substring(partial.lastIndexOf(':') + 1))) {
            request = request(named);
            for (String statements : List.of(decrypt, decrypt + "," + read + "," + denied)) {
                send(user(statement("Allow", "rds-data:*", "*") + "," + statements), "Execute")
                        .body(containsString("secretsmanager:GetSecretValue"));
                String refused = execute(Caller.role(role(statements)));
                assertTrue(refused.startsWith("SecretsErrorException")
                        && refused.contains("secretsmanager:GetSecretValue on resource: " + secret), refused);
            }
            send(user(statement("Allow", "rds-data:*", "*") + "," + decrypt + "," + read), "Execute")
                    .body(containsString(CONNECTED));
            assertTrue(execute(Caller.role(role(decrypt + "," + read))).contains(CONNECTED));
        }
    }

    @Test
    void aDenyInTheSecretsPolicyRefusesTheSignerAndTheRole() {
        String statements = statement("Allow", "rds-data:*", "*") + "," + statement("Allow", "secretsmanager:*", "*")
                + "," + statement("Allow", "kms:Decrypt", key);
        String user = user(statements);
        Caller role = Caller.role(role(statements));
        String partial = secret.substring(0, secret.length() - "-AbCdEf".length());
        request = request(partial);
        send(user, "Execute").body(containsString(CONNECTED));
        assertTrue(execute(role).contains(CONNECTED));

        try (SecretsManagerClient secrets = AwsTestClients.create(SecretsManagerClient.builder(), "test",
                Region.US_EAST_1, endpoint)) {
            secrets.putResourcePolicy(r -> r.secretId(secret).resourcePolicy("""
                    {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*",
                      "Action":"secretsmanager:GetSecretValue","Resource":"*"}]}"""));
        }

        send(user, "Execute").statusCode(403).body(containsString("secretsmanager:GetSecretValue"))
                .body(containsString(secret));
        String refused = execute(role);
        assertTrue(refused.startsWith("SecretsErrorException")
                && refused.contains("secretsmanager:GetSecretValue"), refused);

        // A name is no ARN to check before the request runs: the read alone decides it.
        request = request(partial.substring(partial.lastIndexOf(':') + 1));
        send(user, "Execute").statusCode(400).body("__type", equalTo("SecretsErrorException"))
                .body("message", containsString("secretsmanager:GetSecretValue"));
    }

    /** A service acting on its own behalf has no policies of its own. */
    @Test
    void aServiceNeedsTheSecretsPolicyToAllowIt() {
        String refused = execute(Caller.service("apigateway.amazonaws.com", null, null));
        assertTrue(refused.startsWith("SecretsErrorException")
                && refused.contains("secretsmanager:GetSecretValue"), refused);
    }

    @Test
    void aMissingSecretIsReportedToARoleAllowedToReadItAlone() {
        request = request("missing-" + UUID.randomUUID());
        String refused = execute(Caller.role(role(statement("Allow", "kms:Decrypt", key))));
        assertTrue(refused.contains("secretsmanager:GetSecretValue"), refused);
        String missing = execute(Caller.role(role(statement("Allow", "secretsmanager:GetSecretValue", "*"))));
        assertTrue(missing.contains("can't find the specified secret"), missing);
    }

    /** AppSync and Step Functions call the Data API as a role. */
    @Test
    void aRoleNeedsTheKeyOfTheSecretItNames() {
        String refused = execute(Caller.role(role(statement("Allow", "secretsmanager:*", "*"))));
        assertTrue(refused.startsWith("SecretsErrorException") && refused.contains("kms:Decrypt"), refused);
        assertTrue(execute(Caller.role(null)).startsWith("SecretsErrorException"));

        String connected = execute(Caller.role(role(statement("Allow", "secretsmanager:GetSecretValue", secret) + ","
                + statement("Allow", "kms:Decrypt", key))));
        assertTrue(connected.contains(CONNECTED), connected);
        assertEquals(connected, execute(SIGNER));
    }

    private static String request(String secret) {
        return "{\"resourceArn\":\"" + CLUSTER + "\",\"secretArn\":\"" + secret + "\",\"database\":\"app\","
                + "\"sql\":\"select 1\"}";
    }

    private String execute(Caller caller) {
        AwsException error = assertThrows(AwsException.class,
                () -> service.executeStatement(mapper.readTree(request), "us-east-1", caller));
        return error.getErrorCode() + " " + error.getMessage();
    }

    private ValidatableResponse send(String accessKeyId, String operation) {
        return given().header("Authorization", auth(accessKeyId, "rds-data")).contentType("application/json")
                .body(request).post("/" + operation).then();
    }

    private String user(String statements) {
        String name = "rds-data-" + UUID.randomUUID();
        String authorization = auth(ACCOUNT, "iam");
        String accessKeyId = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "p", policyOf(statements));
        return accessKeyId;
    }

    private String role(String statements) {
        return EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", "rds-data-"
                + UUID.randomUUID(), policyOf(statements));
    }
}
