package io.floci.aws.services.firehose;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.firehose.model.RedshiftDestination;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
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
 * With IAM enforcement on, Firehose reads the secret of a Redshift destination as the role of its
 * {@code SecretsManagerConfiguration}, else the destination's, which needs {@code secretsmanager:GetSecretValue} on
 * it. A delivery whose role may not read the secret fails before Firehose signs in to the cluster.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class FirehoseRedshiftSecretIntegrationTest {

    private static final String FIREHOSE = "firehose.amazonaws.com";
    private static final String GET_SECRET_VALUE = "secretsmanager:GetSecretValue";
    private static final String STREAM_ARN = "arn:aws:firehose:" + REGION + ":" + ACCOUNT + ":deliverystream/loads";
    private static final String VALUE = "{\"username\":\"loader\",\"password\":\"from-secret\"}";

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
    ServiceRoleAuthorizer roleAuthorizer;

    @Inject
    ObjectMapper mapper;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final List<String> sessions = new ArrayList<>();
    private RoleSecretFixture fixture;
    private EmulatorConfig config;
    private FirehoseRedshiftDelivery delivery;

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
        delivery = new FirehoseRedshiftDelivery(new RedshiftJdbcTargets(redshift,
                mock(RedshiftServerlessService.class), secretsManager, mapper, config, roleSecrets), roleAuthorizer,
                iam, (url, user, password, sql) -> sessions.add(user + " " + password));
    }

    @Test
    void theDestinationRoleReadsTheSecretItMayRead() {
        String secret = fixture.secret(ACCOUNT, VALUE);
        String role = fixture.role(FIREHOSE, statement("Allow", GET_SECRET_VALUE, secret));

        assertSignsIn(role, null, secret);
    }

    @Test
    void theSecretIsReadAsTheRoleOfItsOwnConfigurationWhenThereIsOne() {
        String secret = fixture.secret(ACCOUNT, VALUE);
        String reader = fixture.role(FIREHOSE, statement("Allow", GET_SECRET_VALUE, secret));
        String other = fixture.role(FIREHOSE);

        assertSignsIn(other, reader, secret);
        assertRefused(reader, other, secret);
    }

    @Test
    void aRoleThatMayNotReadTheSecretFailsTheDelivery() {
        String secret = fixture.secret(ACCOUNT, VALUE);
        String allow = statement("Allow", GET_SECRET_VALUE, "*");

        assertRefused(fixture.role(FIREHOSE), null, secret);
        assertRefused(fixture.role(FIREHOSE, allow, statement("Deny", GET_SECRET_VALUE, secret)), null, secret);
        String role = fixture.role(FIREHOSE, allow);
        fixture.secretPolicy(ACCOUNT, secret, principalStatement("Deny", role, GET_SECRET_VALUE));
        assertRefused(role, null, secret);
    }

    @Test
    void theStreamsAccountIsTheExternalIdTheRolesTrustMayAskFor() {
        String secret = fixture.secret(ACCOUNT, VALUE);
        String role = fixture.role(FIREHOSE, statement("Allow", GET_SECRET_VALUE, secret));

        trustWithExternalId(role, ACCOUNT);
        assertSignsIn(role, null, secret);
        trustWithExternalId(role, OTHER_ACCOUNT);
        assertRefused(role, null, secret);
    }

    private void trustWithExternalId(String role, String externalId) {
        RequestScopes.runAs(ACCOUNT, REGION, () -> iam.updateAssumeRolePolicy(role.substring(role.indexOf('/') + 1), """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"%s"},
                  "Action":"sts:AssumeRole","Condition":{"StringEquals":{"sts:ExternalId":"%s"}}}]}"""
                .formatted(FIREHOSE, externalId)));
    }

    @Test
    void aSecretOfAnotherAccountNeedsItsPolicyToAllowTheRole() {
        String role = fixture.role(FIREHOSE, statement("Allow", GET_SECRET_VALUE, "*"),
                statement("Allow", "kms:Decrypt", "*"));
        String secret = fixture.secret(OTHER_ACCOUNT, VALUE, RoleSecretFixture.sharedKey(kms, role));
        assertRefused(role, null, secret);

        fixture.secretPolicy(OTHER_ACCOUNT, secret, principalStatement("Allow", role, GET_SECRET_VALUE));
        assertSignsIn(role, null, secret);
    }

    @Test
    void aRoleThatCannotBeAssumedReadsNothing() {
        String secret = fixture.secret(ACCOUNT, VALUE);
        String allow = statement("Allow", GET_SECRET_VALUE, "*");

        assertRefused(null, null, secret);
        assertRefused("arn:aws:iam::" + ACCOUNT + ":role/" + uniqueName("missing-"), null, secret);
        assertRefused(fixture.role("ec2.amazonaws.com", allow), null, secret);
    }

    @Test
    void withEnforcementOffNoRoleIsChecked() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        String secret = fixture.secret(ACCOUNT, VALUE);

        assertSignsIn(null, null, secret);
    }

    private void assertSignsIn(String destinationRole, String secretRole, String secret) {
        sessions.clear();
        delivery.copy(STREAM_ARN, REGION, destination(destinationRole, secretRole, secret), "stage", "k");
        assertEquals(List.of("loader from-secret"), sessions);
    }

    private void assertRefused(String destinationRole, String secretRole, String secret) {
        sessions.clear();
        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> delivery.copy(STREAM_ARN,
                REGION, destination(destinationRole, secretRole, secret), "stage", "k"));
        assertTrue(refused.getMessage().startsWith("The credentials in secret " + secret + " cannot be read: "),
                refused.getMessage());
        assertEquals(List.of(), sessions);
    }

    private static RedshiftDestination destination(String role, String secretRole, String secret) {
        RedshiftDestination.SecretsManagerConfiguration secrets =
                new RedshiftDestination.SecretsManagerConfiguration();
        secrets.setEnabled(true);
        secrets.setSecretArn(secret);
        secrets.setRoleArn(secretRole);
        RedshiftDestination.CopyCommand copy = new RedshiftDestination.CopyCommand();
        copy.setDataTableName("events");
        RedshiftDestination destination = new RedshiftDestination();
        destination.setRoleArn(role);
        destination.setClusterJdbcUrl("jdbc:redshift://c1.abc.us-east-1.redshift.amazonaws.com:5439/dev");
        destination.setCopyCommand(copy);
        destination.setSecretsManagerConfiguration(secrets);
        return destination;
    }
}
