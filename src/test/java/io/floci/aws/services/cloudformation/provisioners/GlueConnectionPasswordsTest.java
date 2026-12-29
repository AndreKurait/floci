package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.glue.GlueJsonHandler;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Connection;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What a connection's update snapshot keeps of its passwords. The snapshot is saved with the stack, so it names a
 * password by its digest; the password itself is held in memory for the update alone.
 */
class GlueConnectionPasswordsTest {

    private static final String REGION = "us-east-1";
    private static final String NAME = "db";
    private static final String PASSWORD = "p1-secret";
    private static final String SCRAM_PASSWORD = "k-secret";

    private GlueService glue;
    private GlueDefinitionCfnProvisioner provisioner;

    @BeforeEach
    void setUp() {
        glue = mock(GlueService.class);
        provisioner = new GlueDefinitionCfnProvisioner(glue, mock(GlueJsonHandler.class),
                mock(CfnResourceAccess.class));
        when(glue.getConnection(NAME, false)).thenReturn(connection(PASSWORD, SCRAM_PASSWORD));
    }

    private static Connection connection(String password, String scramPassword) {
        return InPlaceCfnLifecycle.MAPPER.readValue("""
                {"Name": "db", "ConnectionType": "KAFKA", "ConnectionProperties": {
                  "KAFKA_BOOTSTRAP_SERVERS": "db.example:9092", "KAFKA_SASL_SCRAM_USERNAME": "reader",
                  "PASSWORD": "%s", "KAFKA_SASL_SCRAM_PASSWORD": "%s"}}
                """.formatted(password, scramPassword), Connection.class);
    }

    private static StackResource resource() {
        StackResource r = new StackResource();
        r.setLogicalId("Db");
        r.setResourceType("AWS::Glue::Connection");
        r.setPhysicalId(NAME);
        r.setAttributes(new HashMap<>());
        return r;
    }

    private StackResource updated() throws Exception {
        StackResource r = resource();
        provisioner.change(r, null, Map.of(), ProvisionContexts.update(REGION, "000000000000", "stack", NAME, "{}"),
                () -> { });
        return r;
    }

    private Connection restored() {
        ArgumentCaptor<Object> definition = ArgumentCaptor.forClass(Object.class);
        verify(glue).restore(definition.capture(), eq(REGION));
        return (Connection) definition.getValue();
    }

    private static void assertPasswords(Connection connection) {
        Map<String, String> properties = connection.getConnectionProperties();
        assertEquals(PASSWORD, properties.get("PASSWORD"));
        assertEquals(SCRAM_PASSWORD, properties.get("KAFKA_SASL_SCRAM_PASSWORD"));
        assertEquals("db.example:9092", properties.get("KAFKA_BOOTSTRAP_SERVERS"));
        assertEquals("reader", properties.get("KAFKA_SASL_SCRAM_USERNAME"));
    }

    @Test
    void theSnapshotHoldsADigestOfEachPasswordAndNotThePassword() throws Exception {
        StackResource r = updated();

        String saved = String.join("\n", r.getAttributes().values());
        assertFalse(saved.contains(PASSWORD), saved);
        assertFalse(saved.contains(SCRAM_PASSWORD), saved);
        assertTrue(saved.contains(Digests.sha256Hex(PASSWORD)), saved);
        assertTrue(saved.contains(Digests.sha256Hex(SCRAM_PASSWORD)), saved);
        assertTrue(saved.contains("db.example:9092"), saved);
    }

    @Test
    void theRequestARollbackIsAskedForWithHoldsWhatDecidesItAlone() {
        assertEquals(InPlaceCfnLifecycle.MAPPER.readTree("""
                {"Name": "lake", "ConnectionType": "DATABRICKS",
                 "ConnectionProperties": {"CREDENTIAL_VENDING_MODE": "AWS_VENDED", "INSTANCE_URL": "https://lake"},
                 "AuthenticationConfiguration": {"KmsKeyArn": "key", "SecretArn": "secret"}}"""),
                GlueDefinitionCfnProvisioner.decided((ObjectNode) InPlaceCfnLifecycle.MAPPER.readTree("""
                {"Name": "lake", "Description": "orders", "ConnectionType": "DATABRICKS",
                 "ConnectionProperties": {"INSTANCE_URL": "https://lake", "WAREHOUSE_ID": "w", "PASSWORD": "p",
                   "CREDENTIAL_VENDING_MODE": "AWS_VENDED"},
                 "AuthenticationConfiguration": {"AuthenticationType": "OAUTH2", "KmsKeyArn": "key",
                   "SecretArn": "secret", "OAuth2Properties": {"OAuth2GrantType": "CLIENT_CREDENTIALS"}}}""")));
    }

    @Test
    void anUpdateThatFailsPutsTheConnectionBackWithItsPasswords() throws Exception {
        StackResource r = resource();
        ProvisionContext ctx = ProvisionContexts.update(REGION, "000000000000", "stack", NAME, "{}");

        assertThrows(IllegalStateException.class, () -> provisioner.change(r, null, Map.of(), ctx, () -> {
            throw new IllegalStateException("refused");
        }));

        assertPasswords(restored());
        assertNull(r.getAttributes().get(InPlaceCfnLifecycle.SNAPSHOT_ATTR));
    }

    @Test
    void aRollbackAfterTheUpdatePutsTheConnectionBackWithItsPasswords() throws Exception {
        StackResource r = updated();

        provisioner.rollbackUpdate(r);

        assertPasswords(restored());
        assertNull(r.getAttributes().get(InPlaceCfnLifecycle.SNAPSHOT_ATTR));
    }

    @Test
    void aCompletedUpdateLetsGoOfThePasswordsItHeld() throws Exception {
        StackResource r = updated();
        String snapshot = r.getAttributes().get(InPlaceCfnLifecycle.SNAPSHOT_ATTR);
        when(glue.getConnection(NAME, false)).thenReturn(connection("changed", SCRAM_PASSWORD));

        provisioner.completeUpdate(r);
        r.getAttributes().put(InPlaceCfnLifecycle.SNAPSHOT_ATTR, snapshot);

        AwsException refused = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));
        assertTrue(refused.getMessage().contains("PASSWORD of connection db"), refused.getMessage());
        verify(glue, never()).restore(any(), eq(REGION));
    }

    @Test
    void passwordsNoLongerHeldAreTakenFromTheConnectionThatStillHasThem() throws Exception {
        StackResource r = updated();
        String snapshot = r.getAttributes().get(InPlaceCfnLifecycle.SNAPSHOT_ATTR);
        provisioner.clearUpdate(r);
        r.getAttributes().put(InPlaceCfnLifecycle.SNAPSHOT_ATTR, snapshot);

        provisioner.rollbackUpdate(r);

        assertPasswords(restored());
    }

    @Test
    void aSnapshotSavedWithItsPasswordsInPlaceIsPutBackAsItWas() throws Exception {
        StackResource r = resource();
        r.getAttributes().put(InPlaceCfnLifecycle.SNAPSHOT_ATTR, "{\"region\":\"us-east-1\",\"held\":"
                + InPlaceCfnLifecycle.MAPPER.writeValueAsString(connection(PASSWORD, SCRAM_PASSWORD)) + "}");

        provisioner.rollbackUpdate(r);

        assertPasswords(restored());
    }
}
