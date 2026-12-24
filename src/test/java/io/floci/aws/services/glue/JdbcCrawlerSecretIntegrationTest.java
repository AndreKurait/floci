package io.floci.aws.services.glue;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.glue.model.Connection;
import io.floci.aws.services.glue.model.Crawler;
import io.floci.aws.services.glue.model.CrawlerTargets;
import io.floci.aws.services.glue.model.JdbcTarget;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.redshift.RedshiftJdbcTargets;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.model.Endpoint;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessService;
import io.floci.aws.services.secretsmanager.RoleSecretReader;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RoleSecretFixture;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AllowingAuthorizers.anyPasswordKey;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static io.floci.aws.testing.RoleSecretFixture.OTHER_ACCOUNT;
import static io.floci.aws.testing.RoleSecretFixture.REGION;
import static io.floci.aws.testing.RoleSecretFixture.principalStatement;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * With IAM enforcement on, a crawler reads the secret of a JDBC connection as its own role, which needs
 * {@code secretsmanager:GetSecretValue} on it. A crawl whose role may not read the secret fails before it signs in to
 * the data store.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class JdbcCrawlerSecretIntegrationTest {

    private static final String GLUE = "glue.amazonaws.com";
    private static final String GET_SECRET_VALUE = "secretsmanager:GetSecretValue";
    private static final String VALUE = "{\"username\":\"crawler\",\"password\":\"from-secret\"}";
    private static final String CRAWLER = "orders";
    private static final String CONNECTION = "warehouse";

    @Inject
    IamService iam;

    @Inject
    SecretsManagerService secretsManager;

    @Inject
    KmsService kms;

    @Inject
    SsmService ssm;

    @Inject
    RoleSecretReader roleSecrets;

    @Inject
    ObjectMapper mapper;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final List<String> sessions = new ArrayList<>();
    private RoleSecretFixture fixture;
    private EmulatorConfig config;
    private GlueService glue;
    private JdbcCrawlRunner runner;

    @BeforeEach
    void setUp() {
        fixture = new RoleSecretFixture(cleanup, iam, secretsManager, ssm);
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        Cluster cluster = mock(Cluster.class);
        when(cluster.getEndpoint()).thenReturn(new Endpoint("localhost", 41234));
        when(cluster.getMasterUsername()).thenReturn("admin");
        RedshiftService redshift = mock(RedshiftService.class);
        when(redshift.describeClustersForAccount(ACCOUNT, "c1")).thenReturn(List.of(cluster));
        glue = mock(GlueService.class);
        runner = new JdbcCrawlRunner(glue, new RedshiftJdbcTargets(redshift, mock(RedshiftServerlessService.class),
                secretsManager, mapper, config, roleSecrets), anyPasswordKey(mock(KmsService.class)),
                new RegionResolver(REGION, ACCOUNT), iam, (url, user, password) -> {
                    sessions.add(user + " " + password);
                    return List.of();
                });
    }

    @Test
    void theCrawlersRoleReadsTheSecretItMayRead() {
        String secret = fixture.secret(ACCOUNT, VALUE);
        String role = fixture.role(GLUE, statement("Allow", GET_SECRET_VALUE, secret));

        assertSignsIn(role, secret);
        assertSignsIn(role.substring(role.lastIndexOf('/') + 1), secret);
    }

    @Test
    void aRoleThatMayNotReadTheSecretFailsTheCrawl() {
        String secret = fixture.secret(ACCOUNT, VALUE);
        String allow = statement("Allow", GET_SECRET_VALUE, "*");

        assertRefused(fixture.role(GLUE), secret);
        assertRefused(fixture.role(GLUE, allow, statement("Deny", GET_SECRET_VALUE, secret)), secret);
        String role = fixture.role(GLUE, allow);
        fixture.secretPolicy(ACCOUNT, secret, principalStatement("Deny", role, GET_SECRET_VALUE));
        assertRefused(role, secret);
    }

    @Test
    void aSecretOfAnotherAccountNeedsItsPolicyToAllowTheRole() {
        String role = fixture.role(GLUE, statement("Allow", GET_SECRET_VALUE, "*"),
                statement("Allow", "kms:Decrypt", "*"));
        String secret = fixture.secret(OTHER_ACCOUNT, VALUE, RoleSecretFixture.sharedKey(kms, role));
        assertRefused(role, secret);

        fixture.secretPolicy(OTHER_ACCOUNT, secret, principalStatement("Allow", role, GET_SECRET_VALUE));
        assertSignsIn(role, secret);
    }

    @Test
    void aRoleThatCannotBeAssumedReadsNothing() {
        String secret = fixture.secret(ACCOUNT, VALUE);
        String missing = uniqueName("missing-");

        assertRefused(missing, secret);
        assertRefused("arn:aws:iam::" + ACCOUNT + ":role/" + missing, secret);
        assertRefused(fixture.role("ec2.amazonaws.com", statement("Allow", GET_SECRET_VALUE, "*")), secret);
    }

    @Test
    void withEnforcementOffNoRoleIsChecked() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);

        assertSignsIn(uniqueName("missing-"), fixture.secret(ACCOUNT, VALUE));
    }

    private void assertSignsIn(String role, String secret) {
        crawlerWith(role, secret);
        runner.read(CRAWLER);
        assertEquals(List.of("crawler from-secret"), sessions);
    }

    private void assertRefused(String role, String secret) {
        crawlerWith(role, secret);
        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> runner.read(CRAWLER));
        assertTrue(refused.getMessage().startsWith("The credentials in secret " + secret + " cannot be read: "),
                refused.getMessage());
        assertEquals(List.of(), sessions);
    }

    private void crawlerWith(String role, String secret) {
        sessions.clear();
        Connection connection = new Connection();
        connection.setName(CONNECTION);
        connection.setConnectionProperties(Map.of("SECRET_ID", secret, "JDBC_CONNECTION_URL",
                "jdbc:redshift://c1.abc.us-east-1.redshift.amazonaws.com:5439/dev"));
        when(glue.getConnection(CONNECTION, false)).thenReturn(connection);
        JdbcTarget target = new JdbcTarget();
        target.setConnectionName(CONNECTION);
        target.setPath("dev/public/%");
        CrawlerTargets targets = new CrawlerTargets();
        targets.setJdbcTargets(List.of(target));
        Crawler crawler = new Crawler();
        crawler.setName(CRAWLER);
        crawler.setRole(role);
        crawler.setTargets(targets);
        when(glue.getCrawler(CRAWLER)).thenReturn(crawler);
    }
}
