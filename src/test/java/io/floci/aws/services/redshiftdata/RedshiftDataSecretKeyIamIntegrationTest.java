package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.services.redshift.model.Endpoint;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessRuntime;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.h2.Driver;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.redshiftserverless.RedshiftServerlessClient;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.when;

/**
 * The Redshift Data API reads the secret a request names as its caller, who needs
 * {@code secretsmanager:GetSecretValue} on it (the managed policy {@code AmazonRedshiftDataFullAccess} "only allows the
 * action secretsmanager:GetSecretValue for secrets tagged with the key RedshiftDataFullAccess") and the secret's KMS
 * key, as one reading the secret itself does.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class RedshiftDataSecretKeyIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @TestHTTPResource("/")
    URI endpoint;

    @InjectMock
    RedshiftServerlessRuntime runtime;

    @InjectMock
    RedshiftDataConnectionFactory factory;

    @Inject
    RedshiftDataService service;

    @Inject
    ObjectMapper mapper;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private String key;
    private String secret;
    private String target;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void setUp() throws Exception {
        Driver.load();
        String url = "jdbc:h2:mem:" + UUID.randomUUID();
        when(factory.open(any())).thenAnswer(invocation -> JdbcConnections.open(url));
        when(runtime.start(any(String.class), any(String.class), any(String.class), any(String.class),
                any(String.class), any(String.class), any(Endpoint.class), anyBoolean(), any()))
                .thenReturn(new RedshiftServerlessRuntime.Backend("127.0.0.1", 55432));
        RedshiftServerlessClient redshift = AwsTestClients.create(RedshiftServerlessClient.builder(), "test",
                Region.US_EAST_1, endpoint);
        cleanup.register(redshift::close);
        SecretsManagerClient secrets = AwsTestClients.create(SecretsManagerClient.builder(), "test",
                Region.US_EAST_1, endpoint);
        cleanup.register(secrets::close);
        cleanup.register(service::clear);
        String name = "data-key-" + UUID.randomUUID().toString().substring(0, 8);
        redshift.createNamespace(r -> r.namespaceName(name).adminUsername("warehouse_admin")
                .adminUserPassword("AdminPassword123").dbName("analytics"));
        cleanup.register(() -> redshift.deleteNamespace(r -> r.namespaceName(name)));
        redshift.createWorkgroup(r -> r.workgroupName(name).namespaceName(name));
        cleanup.register(() -> redshift.deleteWorkgroup(r -> r.workgroupName(name)));
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "test", Region.US_EAST_1, endpoint)) {
            key = kms.createKey().keyMetadata().arn();
        }
        secret = secrets.createSecret(r -> r.name(name).kmsKeyId(key)
                .secretString("{\"username\":\"app\",\"password\":\"pw\"}")).arn();
        cleanup.register(() -> secrets.deleteSecret(r -> r.secretId(secret).forceDeleteWithoutRecovery(true)));
        target = target(name, secret);
    }

    @Test
    void aSignerNeedsTheSecretItNamesAndItsKey() {
        String data = statement("Allow", "redshift-data:*", "*");
        String read = statement("Allow", "secretsmanager:GetSecretValue", "*");
        String decrypt = statement("Allow", "kms:Decrypt", key);
        String withoutSecret = user(data + "," + decrypt);
        String withoutKey = user(data + "," + read);
        String deniedKey = user(data + "," + read + "," + decrypt + "," + statement("Deny", "kms:Decrypt", key));
        String allowed = user(data + "," + read + "," + decrypt);

        for (String operation : List.of("ExecuteStatement", "BatchExecuteStatement", "ListSchemas")) {
            send(withoutSecret, operation).statusCode(400).body("__type", containsString("AccessDeniedException"))
                    .body("message", containsString("secretsmanager:GetSecretValue"));
            for (String refused : List.of(withoutKey, deniedKey)) {
                send(refused, operation).statusCode(400).body("__type", containsString("AccessDeniedException"))
                        .body("message", containsString("kms:Decrypt on resource: " + key));
            }
            send(allowed, operation).statusCode(200);
        }
    }

    /** A request naming the secret without its random suffix reads the same secret, so it meets the same Deny. */
    @Test
    void aDenyOnTheSecretRefusesARequestNamingItByAPartialArn() {
        String allow = statement("Allow", "redshift-data:*", "*") + "," + statement("Allow", "secretsmanager:*", "*")
                + "," + statement("Allow", "kms:Decrypt", key);
        String deny = allow + "," + statement("Deny", "secretsmanager:GetSecretValue", secret);
        target = target.replace(secret, secret.substring(0, secret.length() - "-AbCdEf".length()));

        send(user(allow), "ExecuteStatement").statusCode(200);
        send(user(deny), "ExecuteStatement").statusCode(400).body("__type", containsString("AccessDeniedException"))
                .body("message", containsString("secretsmanager:GetSecretValue"))
                .body("message", containsString(secret));
        deliver(role(allow));
        assertSecretRefused(role(deny));
    }

    @Test
    void aDenyInTheSecretsPolicyRefusesADeliverysRole() {
        String role = role(statement("Allow", "secretsmanager:*", "*") + "," + statement("Allow", "kms:Decrypt", key));
        deliver(role);
        try (SecretsManagerClient secrets = AwsTestClients.create(SecretsManagerClient.builder(), "test",
                Region.US_EAST_1, endpoint)) {
            secrets.putResourcePolicy(r -> r.secretId(secret).resourcePolicy("""
                    {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*",
                      "Action":"secretsmanager:GetSecretValue","Resource":"*"}]}"""));
        }

        assertSecretRefused(role);
    }

    private void assertSecretRefused(String role) {
        AwsException refused = assertThrows(AwsException.class, () -> deliver(role));
        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("secretsmanager:GetSecretValue"), refused.getMessage());
    }

    /** EventBridge, Pipes and Scheduler deliver as a target's role. */
    @Test
    void aDeliverysRoleNeedsTheKeyOfTheSecretItNames() {
        AwsException refused = assertThrows(AwsException.class,
                () -> deliver(role(statement("Allow", "secretsmanager:*", "*"))));
        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("kms:Decrypt"), refused.getMessage());

        deliver(role(statement("Allow", "secretsmanager:GetSecretValue", secret) + ","
                + statement("Allow", "kms:Decrypt", key)));
    }

    private static String target(String workgroup, String secret) {
        return "\"WorkgroupName\":\"" + workgroup + "\",\"Database\":\"analytics\",\"SecretArn\":\"" + secret + "\"";
    }

    private void deliver(String role) {
        service.executeStatement(mapper.readTree(request("ExecuteStatement")), "us-east-1", role);
    }

    private String request(String operation) {
        return "{" + target + switch (operation) {
            case "ExecuteStatement" -> ",\"Sql\":\"SELECT 1\"}";
            case "BatchExecuteStatement" -> ",\"Sqls\":[\"SELECT 1\"]}";
            default -> "}";
        };
    }

    private ValidatableResponse send(String accessKeyId, String operation) {
        return given().header("Authorization", auth(accessKeyId, "redshift-data"))
                .header("X-Amz-Target", "RedshiftData." + operation).contentType("application/x-amz-json-1.1")
                .body(request(operation)).post("/").then();
    }

    private String user(String statements) {
        String name = "data-key-" + UUID.randomUUID();
        String authorization = auth(ACCOUNT, "iam");
        String accessKeyId = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "p", policyOf(statements));
        return accessKeyId;
    }

    private String role(String statements) {
        return EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", "data-key-"
                + UUID.randomUUID(), policyOf(statements));
    }
}
