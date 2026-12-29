package io.floci.aws.services.glue;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.redshift.RedshiftJdbcTargets;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.ServiceKeyTestSupport;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.glue.GlueClient;
import software.amazon.awssdk.services.glue.model.ConnectionInput;
import software.amazon.awssdk.services.glue.model.ConnectionPropertyKey;
import software.amazon.awssdk.services.glue.model.ConnectionType;
import software.amazon.awssdk.services.glue.model.EntityNotFoundException;
import software.amazon.awssdk.services.glue.model.GlueEncryptionException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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
class GlueConnectionPasswordKeyIntegrationTest extends ServiceKeyTestSupport<GlueClient> {

    private static final String CLOUDFORMATION = "cloudformation.amazonaws.com";
    private static final String GLUE = "glue.amazonaws.com";
    private static final String ENCRYPT = "kms:Encrypt";
    private static final String DECRYPT = "kms:Decrypt";
    private static final String ALLOW_ALL = statement("Allow", "*", "*");

    @Inject
    IamService iam;

    @Inject
    GlueService glueService;

    @Inject
    ConnectionPasswordKey passwordKey;

    private final List<String> sessions = new ArrayList<>();
    private String key;

    GlueConnectionPasswordKeyIntegrationTest() {
        super(GlueClient::builder, "glue:*");
    }

    @BeforeEach
    void encryptPasswords() {
        key = key();
        admin.putDataCatalogEncryptionSettings(request -> request.dataCatalogEncryptionSettings(settings ->
                settings.connectionPasswordEncryption(passwords -> passwords.returnConnectionPasswordEncrypted(true)
                        .awsKmsKeyId(key))));
    }

    @Test
    void aConnectionWithAPasswordIsCreatedOnlyByACallerWhoMayEncryptWithTheKey() {
        String name = connectionName();

        for (String policy : List.of(service(),
                policyOf(ALLOW_ALL + "," + statement("Deny", ENCRYPT, key)))) {
            asUser(policy, glue -> {
                GlueEncryptionException refused = assertThrows(GlueEncryptionException.class,
                        () -> glue.createConnection(request -> request.connectionInput(connection(name, "first"))));
                assertThat(refused.getMessage(), containsString(ENCRYPT));
            });
            assertThrows(EntityNotFoundException.class,
                    () -> admin.getConnection(request -> request.name(name)));
        }

        asUser(service(allowed(ENCRYPT, key, equal("kms:ViaService", "glue.us-east-1.amazonaws.com"))),
                glue -> glue.createConnection(request -> request.connectionInput(connection(name, "first"))));
        assertFalse(properties(name).containsKey(ConnectionPropertyKey.PASSWORD));
        assertThat(properties(name).toString(), containsString("ENCRYPTED_PASSWORD"));
    }

    @Test
    void aConnectionWithoutAPasswordNeedsNothingOnTheKey() {
        String name = connectionName();

        asUser(service(), glue -> glue.createConnection(
                request -> request.connectionInput(connection(name, null))));

        assertEquals("crawler", properties(name).get(ConnectionPropertyKey.USERNAME));
    }

    @Test
    void anUpdateGivesAPasswordOnlyFromACallerWhoMayEncryptWithTheKey() {
        String name = connectionName();
        admin.createConnection(request -> request.connectionInput(connection(name, "first")));
        String first = properties(name).get(ConnectionPropertyKey.ENCRYPTED_PASSWORD);

        asUser(service(), glue -> assertThrows(GlueEncryptionException.class,
                () -> glue.updateConnection(request -> request.name(name)
                        .connectionInput(connection(name, "second")))));
        assertEquals(first, properties(name).get(ConnectionPropertyKey.ENCRYPTED_PASSWORD));

        asUser(service(allowed(ENCRYPT, key)),
                glue -> glue.updateConnection(request -> request.name(name)
                        .connectionInput(connection(name, "second"))));
        assertNotEquals(first, properties(name).get(ConnectionPropertyKey.ENCRYPTED_PASSWORD));
    }

    @Test
    void aStacksConnectionIsEncryptedAsTheCallerOfTheStackOperation() {
        String refused = connectionName();
        deploy(policyOf(ALLOW_ALL + "," + statement("Deny", ENCRYPT, key)), refused, null, "ROLLBACK_COMPLETE");
        assertThrows(EntityNotFoundException.class,
                () -> admin.getConnection(request -> request.name(refused)));

        String allowed = connectionName();
        deploy(policyOf(ALLOW_ALL), allowed, null, "CREATE_COMPLETE");
        assertThat(properties(allowed).toString(), containsString("ENCRYPTED_PASSWORD"));
    }

    @Test
    void aStacksConnectionIsEncryptedAsTheStacksRoleWhateverItsCallerMayDo() {
        String refused = connectionName();
        deploy(policyOf(ALLOW_ALL), refused, role(CLOUDFORMATION, statement("Allow", "glue:*", "*")),
                "ROLLBACK_COMPLETE");
        assertThrows(EntityNotFoundException.class,
                () -> admin.getConnection(request -> request.name(refused)));

        String allowed = connectionName();
        deploy(policyOf(ALLOW_ALL + "," + statement("Deny", ENCRYPT, key)), allowed, role(CLOUDFORMATION, ALLOW_ALL),
                "CREATE_COMPLETE");
        assertThat(properties(allowed).toString(), containsString("ENCRYPTED_PASSWORD"));
    }

    @Test
    void aCrawlerSignsInWithTheEncryptedPasswordItsRoleMayDecrypt() {
        String name = connectionName();
        admin.createConnection(request -> request.connectionInput(connection(name, "Secret123")));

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
        admin.createConnection(request -> request.connectionInput(connection(name, "Secret123")));

        assertCrawlRefused(name, role(GLUE, decryptThrough("s3.us-east-1.amazonaws.com")));
        assertCrawlRefused(name, role(GLUE, decryptThrough("glue.eu-west-1.amazonaws.com")));
        assertEquals(List.of(), sessions);

        crawl(name, role(GLUE, decryptThrough("glue.us-east-1.amazonaws.com")));
        assertEquals(List.of("crawler Secret123"), sessions);
    }

    private String decryptThrough(String service) {
        return allowed(DECRYPT, key, equal("kms:ViaService", service));
    }

    private void assertCrawlRefused(String connection, String role) {
        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> crawl(connection, role));
        assertThat(refused.getMessage(), containsString("The password of connection " + connection
                + " cannot be decrypted: "));
    }

    /** Runs a crawler of {@code connection} as {@code role}, against a data store that keeps who signs in. */
    private void crawl(String connection, String role) {
        String crawler = uniqueName("crawler-");
        admin.createCrawler(request -> request.name(crawler).role(role).targets(targets ->
                targets.jdbcTargets(target -> target.connectionName(connection).path("dev/public/%"))));
        RedshiftJdbcTargets targets = mock(RedshiftJdbcTargets.class);
        when(targets.resolve(anyString(), anyString(), any())).thenReturn(
                new RedshiftJdbcTargets.Backend("cluster c1", "localhost", 41234, "dev", "admin"));
        JdbcCrawlRunner runner = new JdbcCrawlRunner(glueService, targets, passwordKey,
                new RegionResolver("us-east-1", account.id()), iam, (url, user, password) -> {
                    sessions.add(user + " " + password);
                    return List.of();
                });
        RequestScopes.runAs(account.id(), "us-east-1", () -> runner.read(crawler));
    }

    private void deploy(String policy, String connection, String role, String status) {
        String stack = uniqueName("glue-password-");
        String template = """
                {"Resources": {"Warehouse": {"Type": "AWS::Glue::Connection", "Properties": {
                  "CatalogId": "%s", "ConnectionInput": {"Name": "%s", "ConnectionType": "JDBC",
                    "ConnectionProperties": {"JDBC_CONNECTION_URL": "jdbc:redshift://c1.example:5439/dev",
                      "USERNAME": "crawler", "PASSWORD": "from-stack"}}}}}}
                """.formatted(account.id(), connection);
        account.userClient(CloudFormationClient.builder(), policy)
                .createStack(request -> request.stackName(stack).roleARN(role).templateBody(template));
        CloudFormationClient stacks = account.client(CloudFormationClient.builder());
        CfnStackWaits.awaitStatus(stacks, stack, status);
        if (!"CREATE_COMPLETE".equals(status)) {
            assertThat(CfnStackWaits.failedResourceReason(stack, auth(account.id(), "cloudformation")),
                    containsString(ENCRYPT));
        }
    }

    private static String connectionName() {
        return uniqueName("warehouse-");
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
        return admin.getConnection(request -> request.name(name)).connection().connectionProperties();
    }

    /** A role {@code service} may assume, with {@code statements}. */
    private String role(String service, String... statements) {
        return account.role(EnforcementFixtures.serviceTrust(service), policyOf(String.join(",", statements))).arn();
    }
}
