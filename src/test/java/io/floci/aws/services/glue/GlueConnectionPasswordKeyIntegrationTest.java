package io.floci.aws.services.glue;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.redshift.RedshiftJdbcTargets;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.glue.GlueClient;
import software.amazon.awssdk.services.glue.model.ConnectionInput;
import software.amazon.awssdk.services.glue.model.ConnectionPropertyKey;
import software.amazon.awssdk.services.glue.model.ConnectionType;
import software.amazon.awssdk.services.glue.model.EntityNotFoundException;
import software.amazon.awssdk.services.glue.model.GlueEncryptionException;
import software.amazon.awssdk.services.kms.KmsClient;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * With IAM enforcement on and a catalog that encrypts connection passwords, whoever creates or updates a connection
 * with a password needs {@code kms:Encrypt} on the catalog's key, a stack's role or caller included, and a crawler's
 * role needs {@code kms:Decrypt} on it to sign in with the password. A refusal stores nothing and signs in nowhere.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class GlueConnectionPasswordKeyIntegrationTest {

    private static final String ACCOUNT = "417093852266";
    private static final Region REGION = Region.US_EAST_1;
    private static final String CLOUDFORMATION = "cloudformation.amazonaws.com";
    private static final String GLUE = "glue.amazonaws.com";
    private static final String ENCRYPT = "kms:Encrypt";
    private static final String DECRYPT = "kms:Decrypt";
    private static final String ALLOW_ALL = statement("Allow", "*", "*");

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    IamService iam;

    @Inject
    GlueService glueService;

    @Inject
    ConnectionPasswordKey passwordKey;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final List<String> sessions = new ArrayList<>();
    private String key;

    @BeforeEach
    void encryptPasswords() {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), ACCOUNT, REGION, endpoint)) {
            key = kms.createKey(request -> request.description("connection passwords")).keyMetadata().arn();
        }
        asRoot(glue -> encryption(glue, true));
        cleanup.register(() -> asRoot(glue -> encryption(glue, false)));
    }

    @Test
    void aConnectionWithAPasswordIsCreatedOnlyByACallerWhoMayEncryptWithTheKey() {
        String name = connectionName();

        for (String policy : List.of(policyOf(statement("Allow", "glue:*", "*")),
                policyOf(ALLOW_ALL + "," + statement("Deny", ENCRYPT, key)))) {
            asUser(policy, glue -> {
                GlueEncryptionException refused = assertThrows(GlueEncryptionException.class,
                        () -> glue.createConnection(request -> request.connectionInput(connection(name, "first"))));
                assertThat(refused.getMessage(), containsString(ENCRYPT));
            });
            asRoot(glue -> assertThrows(EntityNotFoundException.class,
                    () -> glue.getConnection(request -> request.name(name))));
        }

        asUser(policyOf(statement("Allow", "glue:*", "*") + """
                ,{"Effect":"Allow","Action":"kms:Encrypt","Resource":"%s",
                  "Condition":{"StringEquals":{"kms:ViaService":"glue.us-east-1.amazonaws.com"}}}""".formatted(key)),
                glue -> glue.createConnection(request -> request.connectionInput(connection(name, "first"))));
        assertFalse(properties(name).containsKey(ConnectionPropertyKey.PASSWORD));
        assertThat(properties(name).toString(), containsString("ENCRYPTED_PASSWORD"));
    }

    @Test
    void aConnectionWithoutAPasswordNeedsNothingOnTheKey() {
        String name = connectionName();

        asUser(policyOf(statement("Allow", "glue:*", "*")), glue -> glue.createConnection(
                request -> request.connectionInput(connection(name, null))));

        assertEquals("crawler", properties(name).get(ConnectionPropertyKey.USERNAME));
    }

    @Test
    void anUpdateGivesAPasswordOnlyFromACallerWhoMayEncryptWithTheKey() {
        String name = connectionName();
        asRoot(glue -> glue.createConnection(request -> request.connectionInput(connection(name, "first"))));
        String first = properties(name).get(ConnectionPropertyKey.ENCRYPTED_PASSWORD);

        asUser(policyOf(statement("Allow", "glue:*", "*")), glue -> assertThrows(GlueEncryptionException.class,
                () -> glue.updateConnection(request -> request.name(name)
                        .connectionInput(connection(name, "second")))));
        assertEquals(first, properties(name).get(ConnectionPropertyKey.ENCRYPTED_PASSWORD));

        asUser(policyOf(statement("Allow", "glue:*", "*") + "," + statement("Allow", ENCRYPT, key)),
                glue -> glue.updateConnection(request -> request.name(name)
                        .connectionInput(connection(name, "second"))));
        assertNotEquals(first, properties(name).get(ConnectionPropertyKey.ENCRYPTED_PASSWORD));
    }

    @Test
    void aStacksConnectionIsEncryptedAsTheCallerOfTheStackOperation() {
        String refused = connectionName();
        deploy(policyOf(ALLOW_ALL + "," + statement("Deny", ENCRYPT, key)), refused, null, "ROLLBACK_COMPLETE");
        asRoot(glue -> assertThrows(EntityNotFoundException.class,
                () -> glue.getConnection(request -> request.name(refused))));

        String allowed = connectionName();
        deploy(policyOf(ALLOW_ALL), allowed, null, "CREATE_COMPLETE");
        assertThat(properties(allowed).toString(), containsString("ENCRYPTED_PASSWORD"));
    }

    @Test
    void aStacksConnectionIsEncryptedAsTheStacksRoleWhateverItsCallerMayDo() {
        String refused = connectionName();
        deploy(policyOf(ALLOW_ALL), refused, role(CLOUDFORMATION, statement("Allow", "glue:*", "*")),
                "ROLLBACK_COMPLETE");
        asRoot(glue -> assertThrows(EntityNotFoundException.class,
                () -> glue.getConnection(request -> request.name(refused))));

        String allowed = connectionName();
        deploy(policyOf(ALLOW_ALL + "," + statement("Deny", ENCRYPT, key)), allowed, role(CLOUDFORMATION, ALLOW_ALL),
                "CREATE_COMPLETE");
        assertThat(properties(allowed).toString(), containsString("ENCRYPTED_PASSWORD"));
    }

    @Test
    void aCrawlerSignsInWithTheEncryptedPasswordItsRoleMayDecrypt() {
        String name = connectionName();
        asRoot(glue -> glue.createConnection(request -> request.connectionInput(connection(name, "Secret123"))));

        assertCrawlRefused(name, role(GLUE, statement("Allow", "glue:*", "*")));
        assertCrawlRefused(name, role(GLUE, ALLOW_ALL, statement("Deny", DECRYPT, key)));
        assertCrawlRefused(name, role(CLOUDFORMATION, ALLOW_ALL));
        assertEquals(List.of(), sessions);

        crawl(name, role(GLUE, statement("Allow", DECRYPT, key)));
        assertEquals(List.of("crawler Secret123"), sessions);
    }

    @Test
    void aCrawlersRoleMayBeAllowedTheKeyThroughGlueAlone() {
        String name = connectionName();
        asRoot(glue -> glue.createConnection(request -> request.connectionInput(connection(name, "Secret123"))));

        assertCrawlRefused(name, role(GLUE, decryptThrough("s3.us-east-1.amazonaws.com")));
        assertCrawlRefused(name, role(GLUE, decryptThrough("glue.eu-west-1.amazonaws.com")));
        assertEquals(List.of(), sessions);

        crawl(name, role(GLUE, decryptThrough("glue.us-east-1.amazonaws.com")));
        assertEquals(List.of("crawler Secret123"), sessions);
    }

    private String decryptThrough(String service) {
        return """
                {"Effect":"Allow","Action":"kms:Decrypt","Resource":"%s",
                  "Condition":{"StringEquals":{"kms:ViaService":"%s"}}}""".formatted(key, service);
    }

    private void assertCrawlRefused(String connection, String role) {
        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> crawl(connection, role));
        assertThat(refused.getMessage(), containsString("The password of connection " + connection
                + " cannot be decrypted: "));
    }

    /** Runs a crawler of {@code connection} as {@code role}, against a data store that keeps who signs in. */
    private void crawl(String connection, String role) {
        String crawler = uniqueName("crawler-");
        asRoot(glue -> glue.createCrawler(request -> request.name(crawler).role(role).targets(targets ->
                targets.jdbcTargets(target -> target.connectionName(connection).path("dev/public/%")))));
        cleanup.register(() -> asRoot(glue -> glue.deleteCrawler(request -> request.name(crawler))));
        RedshiftJdbcTargets targets = mock(RedshiftJdbcTargets.class);
        when(targets.resolve(anyString(), anyString(), any())).thenReturn(
                new RedshiftJdbcTargets.Backend("cluster c1", "localhost", 41234, "dev", "admin"));
        JdbcCrawlRunner runner = new JdbcCrawlRunner(glueService, targets, passwordKey,
                new RegionResolver(REGION.id(), ACCOUNT), iam, (url, user, password) -> {
                    sessions.add(user + " " + password);
                    return List.of();
                });
        RequestScopes.runAs(ACCOUNT, REGION.id(), () -> runner.read(crawler));
    }

    private void deploy(String policy, String connection, String role, String status) {
        String stack = uniqueName("glue-password-");
        String template = """
                {"Resources": {"Warehouse": {"Type": "AWS::Glue::Connection", "Properties": {
                  "CatalogId": "%s", "ConnectionInput": {"Name": "%s", "ConnectionType": "JDBC",
                    "ConnectionProperties": {"JDBC_CONNECTION_URL": "jdbc:redshift://c1.example:5439/dev",
                      "USERNAME": "crawler", "PASSWORD": "from-stack"}}}}}}
                """.formatted(ACCOUNT, connection);
        UserCredentials user = user(policy);
        try (CloudFormationClient client = AwsTestClients.create(CloudFormationClient.builder(), user.accessKeyId(),
                user.secretAccessKey(), REGION, endpoint)) {
            client.createStack(request -> request.stackName(stack).roleARN(role).templateBody(template));
        }
        String authorization = auth(ACCOUNT, REGION.id(), "cloudformation");
        cleanup.register(() -> CfnStackWaits.deleteStack(stack, authorization));
        CfnStackWaits.awaitStatus(stack, status, authorization);
        if (!"CREATE_COMPLETE".equals(status)) {
            assertThat(CfnStackWaits.failedResourceReason(stack, authorization), containsString(ENCRYPT));
        }
    }

    private void encryption(GlueClient glue, boolean encrypted) {
        glue.putDataCatalogEncryptionSettings(request -> request.dataCatalogEncryptionSettings(settings ->
                settings.connectionPasswordEncryption(passwords -> passwords
                        .returnConnectionPasswordEncrypted(encrypted).awsKmsKeyId(encrypted ? key : null))));
    }

    /** A connection's name, whose connection the test's end deletes where it exists. */
    private String connectionName() {
        String name = uniqueName("warehouse-");
        cleanup.register(() -> asRoot(glue -> glue.batchDeleteConnection(
                request -> request.connectionNameList(name))));
        return name;
    }

    private static ConnectionInput connection(String name, String password) {
        Map<ConnectionPropertyKey, String> properties = new HashMap<>(Map.of(
                ConnectionPropertyKey.JDBC_CONNECTION_URL,
                "jdbc:redshift://c1.abc.us-east-1.redshift.amazonaws.com:5439/dev",
                ConnectionPropertyKey.USERNAME, "crawler"));
        if (password != null) {
            properties.put(ConnectionPropertyKey.PASSWORD, password);
        }
        return ConnectionInput.builder().name(name).connectionType(ConnectionType.JDBC)
                .connectionProperties(properties).build();
    }

    private Map<ConnectionPropertyKey, String> properties(String name) {
        try (GlueClient glue = AwsTestClients.create(GlueClient.builder(), ACCOUNT, REGION, endpoint)) {
            return glue.getConnection(request -> request.name(name)).connection().connectionProperties();
        }
    }

    private void asRoot(Consumer<GlueClient> body) {
        try (GlueClient glue = AwsTestClients.create(GlueClient.builder(), ACCOUNT, REGION, endpoint)) {
            body.accept(glue);
        }
    }

    private void asUser(String policy, Consumer<GlueClient> body) {
        UserCredentials user = user(policy);
        try (GlueClient glue = AwsTestClients.create(GlueClient.builder(), user.accessKeyId(),
                user.secretAccessKey(), REGION, endpoint)) {
            body.accept(glue);
        }
    }

    private UserCredentials user(String policy) {
        String name = uniqueName("glue-password-");
        String authorization = auth(ACCOUNT, REGION.id(), "iam");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "p", policy);
        return credentials;
    }

    /** A role {@code service} may assume, with {@code statements}. */
    private String role(String service, String... statements) {
        return EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", uniqueName("glue-password-"),
                """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"%s"},
                  "Action":"sts:AssumeRole"}]}""".formatted(service), policyOf(String.join(",", statements)));
    }
}
