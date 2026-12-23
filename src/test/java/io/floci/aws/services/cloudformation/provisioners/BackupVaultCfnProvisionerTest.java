package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.backup.BackupService;
import io.floci.aws.services.backup.model.BackupVault;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The Backup vault CFN provisioner in isolation, against a mocked {@link BackupService}. */
class BackupVaultCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String TYPE = "AWS::Backup::BackupVault";
    private static final String ARN = "arn:aws:backup:us-east-1:000000000000:backup-vault:my-vault";
    private static final String KMS = "arn:aws:kms:us-east-1:000000000000:key/abc";
    private static final AwsException NOT_FOUND =
            new AwsException("ResourceNotFoundException", "Backup vault not found: my-vault", 400);

    private final BackupService backup = mock(BackupService.class);
    private final BackupVaultCfnProvisioner provisioner = new BackupVaultCfnProvisioner(backup);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private ProvisionContext ctx() {
        return ctx(null);
    }

    private ProvisionContext ctx(String priorPhysicalId) {
        return ctx(priorPhysicalId, null);
    }

    private ProvisionContext ctx(String priorPhysicalId, JsonNode priorProps) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null || node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveJsonAttributeStrict(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node.isString() ? node.asText() : node.toString();
        });
        when(engine.resolveStringList(any())).thenAnswer(inv -> {
            List<String> values = new ArrayList<>();
            ((JsonNode) inv.getArgument(0)).forEach(value -> values.add(value.asText()));
            return values;
        });
        return new ProvisionContext(engine, REGION, "000000000000", "my-stack", priorPhysicalId, event -> { },
                priorProps);
    }

    private static StackResource resource(String priorPhysicalId) {
        StackResource r = new StackResource();
        r.setLogicalId("MyVault");
        r.setResourceType(TYPE);
        r.setPhysicalId(priorPhysicalId);
        r.setAttributes(new HashMap<>());
        return r;
    }

    private static BackupVault vault(String name, String encryptionKeyArn, Map<String, String> tags) {
        BackupVault vault = new BackupVault();
        vault.setBackupVaultName(name);
        vault.setBackupVaultArn(ARN);
        vault.setEncryptionKeyArn(encryptionKeyArn);
        vault.setTags(new HashMap<>(tags));
        return vault;
    }

    private ObjectNode props(String name, String encryptionKeyArn, Map<String, String> tags) {
        ObjectNode props = mapper.createObjectNode();
        if (name != null) {
            props.put("BackupVaultName", name);
        }
        if (encryptionKeyArn != null) {
            props.put("EncryptionKeyArn", encryptionKeyArn);
        }
        if (tags != null) {
            ObjectNode node = props.putObject("BackupVaultTags");
            tags.forEach(node::put);
        }
        return props;
    }

    private static final String POLICY = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\","
            + "\"Principal\":\"*\",\"Action\":\"backup:DeleteRecoveryPoint\",\"Resource\":\"*\"}]}";
    private static final String TOPIC = "arn:aws:sns:us-east-1:000000000000:alerts";

    private ObjectNode withSettings(ObjectNode props) {
        props.set("AccessPolicy", mapper.readTree(POLICY));
        ObjectNode notifications = props.putObject("Notifications");
        notifications.put("SNSTopicArn", TOPIC);
        notifications.putArray("BackupVaultEvents").add("BACKUP_JOB_FAILED").add("RESTORE_JOB_COMPLETED");
        ObjectNode lock = props.putObject("LockConfiguration");
        lock.put("MinRetentionDays", 7);
        lock.put("MaxRetentionDays", 90);
        return props;
    }

    private static BackupVault lockedVault(Long min, Long max, Long lockDate) {
        BackupVault vault = vault("my-vault", null, Map.of());
        vault.setLocked(true);
        vault.setMinRetentionDays(min);
        vault.setMaxRetentionDays(max);
        vault.setLockDate(lockDate);
        return vault;
    }

    @Test
    void createSendsNameKeyAndTagsAndRecordsBothAttributes() {
        when(backup.createBackupVault(eq("my-vault"), eq(KMS), anyString(), anyMap(), eq(REGION)))
                .thenReturn(vault("my-vault", KMS, Map.of("env", "prod")));
        StackResource r = resource(null);

        provisioner.provision(r, props("my-vault", KMS, Map.of("env", "prod")), ctx());

        assertEquals("my-vault", r.getPhysicalId());
        assertEquals("my-vault", r.getAttributes().get("BackupVaultName"));
        assertEquals(ARN, r.getAttributes().get("BackupVaultArn"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> tags = ArgumentCaptor.forClass(Map.class);
        verify(backup).createBackupVault(eq("my-vault"), eq(KMS), anyString(), tags.capture(), eq(REGION));
        assertEquals(Map.of("env", "prod"), tags.getValue());
    }

    @Test
    void unnamedVaultGetsAGeneratedName() {
        when(backup.createBackupVault(anyString(), isNull(), anyString(), anyMap(), eq(REGION)))
                .thenReturn(vault("generated", null, Map.of()));

        provisioner.provision(resource(null), mapper.createObjectNode(), ctx());

        ArgumentCaptor<String> name = ArgumentCaptor.forClass(String.class);
        verify(backup).createBackupVault(name.capture(), isNull(), anyString(), eq(Map.of()), eq(REGION));
        assertTrue(name.getValue().startsWith("my-stack-MyVault-"), name.getValue());
        assertTrue(name.getValue().length() <= 50, name.getValue());
    }

    @Test
    void updateKeepsTheVaultAndDrivesTagsToTheTemplate() {
        when(backup.describeBackupVault("my-vault", REGION))
                .thenReturn(vault("my-vault", KMS, Map.of("env", "prod", "stale", "x")));
        StackResource r = resource("my-vault");

        provisioner.provision(r, props("my-vault", KMS, Map.of("env", "dev", "team", "core")), ctx("my-vault"));

        verify(backup, never()).createBackupVault(any(), any(), any(), anyMap(), any());
        verify(backup).untagResource(ARN, List.of("stale"));
        verify(backup).tagResource(ARN, Map.of("env", "dev", "team", "core"));
        assertEquals("my-vault", r.getPhysicalId());
        assertEquals(ARN, r.getAttributes().get("BackupVaultArn"));
    }

    @Test
    void anUnnamedVaultKeepsItsGeneratedNameAcrossAnUpdate() {
        when(backup.describeBackupVault("my-stack-MyVault-abc", REGION))
                .thenReturn(vault("my-stack-MyVault-abc", null, Map.of()));
        StackResource r = resource("my-stack-MyVault-abc");

        provisioner.provision(r, mapper.createObjectNode(), ctx("my-stack-MyVault-abc"));

        verify(backup, never()).createBackupVault(any(), any(), any(), anyMap(), any());
        assertEquals("my-stack-MyVault-abc", r.getPhysicalId());
    }

    @Test
    void anUnchangedUpdateTouchesNothing() {
        when(backup.describeBackupVault("my-vault", REGION)).thenReturn(vault("my-vault", KMS, Map.of("env", "prod")));

        provisioner.provision(resource("my-vault"), props("my-vault", KMS, Map.of("env", "prod")), ctx("my-vault"));

        verify(backup, never()).createBackupVault(any(), any(), any(), anyMap(), any());
        verify(backup, never()).tagResource(any(), anyMap());
        verify(backup, never()).untagResource(any(), anyList());
    }

    @Test
    void aRenameIsRefusedAsReplacementWorthy() {
        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(
                resource("my-vault"), props("other-vault", null, null), ctx("my-vault")));

        assertEquals("ValidationError", e.getErrorCode());
        assertTrue(e.getMessage().contains("BackupVaultName"), e.getMessage());
        verify(backup, never()).describeBackupVault(any(), any());
        verify(backup, never()).createBackupVault(any(), any(), any(), anyMap(), any());
    }

    @Test
    void aChangedEncryptionKeyIsRefusedAsReplacementWorthy() {
        when(backup.describeBackupVault("my-vault", REGION)).thenReturn(vault("my-vault", KMS, Map.of()));

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(
                resource("my-vault"), props("my-vault", "arn:aws:kms:us-east-1:000000000000:key/other", null),
                ctx("my-vault")));

        assertTrue(e.getMessage().contains("EncryptionKeyArn"), e.getMessage());
        verify(backup, never()).tagResource(any(), anyMap());
    }

    @Test
    void aVaultDeletedOutOfBandIsCreatedAgain() {
        when(backup.describeBackupVault("my-vault", REGION)).thenThrow(NOT_FOUND);
        when(backup.createBackupVault(eq("my-vault"), isNull(), anyString(), anyMap(), eq(REGION)))
                .thenReturn(vault("my-vault", null, Map.of()));
        StackResource r = resource("my-vault");

        provisioner.provision(r, props("my-vault", null, null), ctx("my-vault"));

        verify(backup).createBackupVault(eq("my-vault"), isNull(), anyString(), anyMap(), eq(REGION));
        assertEquals(ARN, r.getAttributes().get("BackupVaultArn"));
    }

    @Test
    void deleteDelegatesAndToleratesAMissingVault() {
        provisioner.delete(TYPE, "my-vault", REGION);
        verify(backup).deleteBackupVault("my-vault", REGION);

        doThrow(NOT_FOUND).when(backup).deleteBackupVault("gone", REGION);
        assertDoesNotThrow(() -> provisioner.delete(TYPE, "gone", REGION));
    }

    @Test
    void deleteOfANonEmptyVaultStillFails() {
        doThrow(new AwsException("InvalidRequestException", "Non-empty backup vault cannot be deleted: full", 400))
                .when(backup).deleteBackupVault("full", REGION);

        assertThrows(AwsException.class, () -> provisioner.delete(TYPE, "full", REGION));
    }

    @Test
    void createAppliesThePolicyTheNotificationsAndTheLock() {
        when(backup.createBackupVault(eq("my-vault"), isNull(), anyString(), anyMap(), eq(REGION)))
                .thenReturn(vault("my-vault", null, Map.of()));
        StackResource r = resource(null);

        provisioner.provision(r, withSettings(props("my-vault", null, null)), ctx());

        ArgumentCaptor<String> policy = ArgumentCaptor.forClass(String.class);
        verify(backup).putBackupVaultAccessPolicy(eq("my-vault"), eq(REGION), policy.capture());
        assertEquals(mapper.readTree(POLICY), mapper.readTree(policy.getValue()));
        verify(backup).putBackupVaultNotifications("my-vault", REGION, TOPIC,
                List.of("BACKUP_JOB_FAILED", "RESTORE_JOB_COMPLETED"));
        verify(backup).putBackupVaultLockConfiguration("my-vault", REGION, 7L, 90L, null);
        assertEquals("my-vault", r.getPhysicalId());
    }

    @Test
    void aLockWithChangeableForDaysIsAComplianceLock() {
        when(backup.createBackupVault(eq("my-vault"), isNull(), anyString(), anyMap(), eq(REGION)))
                .thenReturn(vault("my-vault", null, Map.of()));
        ObjectNode props = props("my-vault", null, null);
        ObjectNode lock = props.putObject("LockConfiguration");
        lock.put("MinRetentionDays", 1);
        lock.put("ChangeableForDays", 3);

        provisioner.provision(resource(null), props, ctx());

        verify(backup).putBackupVaultLockConfiguration("my-vault", REGION, 1L, null, 3L);
    }

    @Test
    void updateAppliesThePolicyAndTheNotificationsAgain() {
        when(backup.describeBackupVault("my-vault", REGION)).thenReturn(vault("my-vault", null, Map.of()));

        provisioner.provision(resource("my-vault"), withSettings(props("my-vault", null, null)), ctx("my-vault"));

        verify(backup).putBackupVaultAccessPolicy(eq("my-vault"), eq(REGION), anyString());
        verify(backup).putBackupVaultNotifications("my-vault", REGION, TOPIC,
                List.of("BACKUP_JOB_FAILED", "RESTORE_JOB_COMPLETED"));
        verify(backup).putBackupVaultLockConfiguration("my-vault", REGION, 7L, 90L, null);
    }

    @Test
    void aLockTheVaultAlreadyCarriesIsNotPutAgain() {
        when(backup.describeBackupVault("my-vault", REGION)).thenReturn(lockedVault(7L, 90L, null));

        provisioner.provision(resource("my-vault"), withSettings(props("my-vault", null, null)), ctx("my-vault"));

        verify(backup, never()).putBackupVaultLockConfiguration(any(), any(), any(), any(), any());
        verify(backup).putBackupVaultAccessPolicy(eq("my-vault"), eq(REGION), anyString());
    }

    @Test
    void aLockWithOtherBoundsOrAnotherModeIsPut() {
        when(backup.describeBackupVault("my-vault", REGION))
                .thenReturn(lockedVault(1L, 90L, null), lockedVault(7L, 90L, 1_900_000_000L));

        provisioner.provision(resource("my-vault"), withSettings(props("my-vault", null, null)), ctx("my-vault"));
        provisioner.provision(resource("my-vault"), withSettings(props("my-vault", null, null)), ctx("my-vault"));

        verify(backup, times(2)).putBackupVaultLockConfiguration("my-vault", REGION, 7L, 90L, null);
    }

    @Test
    void aSettingTheServiceRefusesOnCreateRemovesTheNewVault() {
        when(backup.createBackupVault(eq("my-vault"), isNull(), anyString(), anyMap(), eq(REGION)))
                .thenReturn(vault("my-vault", null, Map.of()));
        doThrow(new AwsException("InvalidParameterValueException", "bad lock", 400))
                .when(backup).putBackupVaultLockConfiguration(eq("my-vault"), eq(REGION), anyLong(), anyLong(), isNull());
        StackResource r = resource(null);

        AwsException e = assertThrows(AwsException.class,
                () -> provisioner.provision(r, withSettings(props("my-vault", null, null)), ctx()));

        assertEquals("bad lock", e.getMessage());
        verify(backup).deleteBackupVault("my-vault", REGION);
        assertNull(r.getPhysicalId());
    }

    @Test
    void aSettingTheServiceRefusesOnUpdateLeavesTheVaultAndItsPolicyAsTheyAre() {
        when(backup.describeBackupVault("my-vault", REGION)).thenReturn(vault("my-vault", null, Map.of()));
        doThrow(new AwsException("InvalidParameterValueException", "bad lock", 400))
                .when(backup).putBackupVaultLockConfiguration(eq("my-vault"), eq(REGION), anyLong(), anyLong(), isNull());

        assertThrows(AwsException.class, () -> provisioner.provision(resource("my-vault"),
                withSettings(props("my-vault", null, null)), ctx("my-vault")));

        verify(backup, never()).deleteBackupVault(any(), any());
        verify(backup, never()).putBackupVaultAccessPolicy(any(), any(), any());
    }

    @Test
    void thePolicyIsPutAfterTheNotificationsAndTheLock() {
        when(backup.describeBackupVault("my-vault", REGION)).thenReturn(vault("my-vault", null, Map.of()));

        provisioner.provision(resource("my-vault"), withSettings(props("my-vault", null, null)), ctx("my-vault"));

        InOrder order = inOrder(backup);
        order.verify(backup).putBackupVaultNotifications(eq("my-vault"), eq(REGION), anyString(), anyList());
        order.verify(backup).putBackupVaultLockConfiguration(eq("my-vault"), eq(REGION), anyLong(), anyLong(), isNull());
        order.verify(backup).putBackupVaultAccessPolicy(eq("my-vault"), eq(REGION), anyString());
    }

    @Test
    void aPolicyTheUpdateRemovesIsDeletedFromTheVault() {
        when(backup.describeBackupVault("my-vault", REGION)).thenReturn(vault("my-vault", null, Map.of()));
        ObjectNode previous = props("my-vault", null, null);
        previous.set("AccessPolicy", mapper.readTree(POLICY));

        provisioner.provision(resource("my-vault"), props("my-vault", null, null), ctx("my-vault", previous));

        verify(backup).deleteBackupVaultAccessPolicy("my-vault", REGION);
        verify(backup, never()).putBackupVaultAccessPolicy(any(), any(), any());
    }

    @Test
    void aPolicyTheStackNeverDeclaredIsLeftAlone() {
        when(backup.describeBackupVault("my-vault", REGION)).thenReturn(vault("my-vault", null, Map.of()));

        provisioner.provision(resource("my-vault"), props("my-vault", null, null),
                ctx("my-vault", props("my-vault", null, null)));
        provisioner.provision(resource("my-vault"), props("my-vault", null, null), ctx("my-vault"));

        verify(backup, never()).deleteBackupVaultAccessPolicy(any(), any());
    }

    @Test
    void aRefusedLockLeavesThePolicyTheUpdateRemovesInPlace() {
        when(backup.describeBackupVault("my-vault", REGION)).thenReturn(vault("my-vault", null, Map.of()));
        doThrow(new AwsException("InvalidParameterValueException", "bad lock", 400))
                .when(backup).putBackupVaultLockConfiguration(eq("my-vault"), eq(REGION), anyLong(), anyLong(), isNull());
        ObjectNode previous = props("my-vault", null, null);
        previous.set("AccessPolicy", mapper.readTree(POLICY));
        ObjectNode current = props("my-vault", null, null);
        ObjectNode lock = current.putObject("LockConfiguration");
        lock.put("MinRetentionDays", 7);
        lock.put("MaxRetentionDays", 90);

        assertThrows(AwsException.class,
                () -> provisioner.provision(resource("my-vault"), current, ctx("my-vault", previous)));

        verify(backup, never()).deleteBackupVaultAccessPolicy(any(), any());
    }

    @Test
    void aDeclaredPolicyThatResolvesToBlankIsHandedToTheVaultToBeRefused() {
        when(backup.describeBackupVault("my-vault", REGION)).thenReturn(vault("my-vault", null, Map.of()));
        doThrow(new AwsException("InvalidParameterValueException",
                "Policy must be a non-empty resource policy document", 400))
                .when(backup).putBackupVaultAccessPolicy("my-vault", REGION, "");
        ObjectNode props = props("my-vault", null, null);
        props.put("AccessPolicy", "");
        ObjectNode previous = props("my-vault", null, null);
        previous.set("AccessPolicy", mapper.readTree(POLICY));

        AwsException e = assertThrows(AwsException.class,
                () -> provisioner.provision(resource("my-vault"), props, ctx("my-vault", previous)));

        assertEquals("InvalidParameterValueException", e.getErrorCode());
        verify(backup, never()).deleteBackupVaultAccessPolicy(any(), any());
    }

    @Test
    void aTemplateWithoutTheSettingsTouchesNoneOfThem() {
        when(backup.createBackupVault(eq("my-vault"), isNull(), anyString(), anyMap(), eq(REGION)))
                .thenReturn(vault("my-vault", null, Map.of()));
        when(backup.describeBackupVault("my-vault", REGION)).thenReturn(lockedVault(7L, 90L, null));

        provisioner.provision(resource(null), props("my-vault", null, null), ctx());
        provisioner.provision(resource("my-vault"), props("my-vault", null, null), ctx("my-vault"));

        verify(backup, never()).putBackupVaultAccessPolicy(any(), any(), any());
        verify(backup, never()).putBackupVaultNotifications(any(), any(), any(), any());
        verify(backup, never()).putBackupVaultLockConfiguration(any(), any(), any(), any(), any());
    }

    @Test
    void aMalformedSettingIsRefusedBeforeAVaultIsCreated() {
        ObjectNode props = withSettings(props("my-vault", null, null));
        props.put("Notifications", "not-an-object");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(resource(null), props, ctx()));

        assertEquals("ValidationError", e.getErrorCode());
        assertTrue(e.getMessage().contains("Notifications"), e.getMessage());
        verify(backup, never()).createBackupVault(any(), any(), any(), anyMap(), any());
        verify(backup, never()).putBackupVaultAccessPolicy(any(), any(), any());
    }

    @Test
    void aNotificationsBlockWithoutEventsGoesToTheServiceToBeAnswered() {
        when(backup.createBackupVault(eq("my-vault"), isNull(), anyString(), anyMap(), eq(REGION)))
                .thenReturn(vault("my-vault", null, Map.of()));
        ObjectNode props = props("my-vault", null, null);
        props.putObject("Notifications").put("SNSTopicArn", TOPIC);

        provisioner.provision(resource(null), props, ctx());

        verify(backup).putBackupVaultNotifications("my-vault", REGION, TOPIC, null);
    }
}
