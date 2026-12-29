package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.backup.BackupService;
import io.floci.aws.services.backup.model.BackupVault;
import io.floci.aws.services.backup.model.BackupVaultNotifications;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
import static org.mockito.Mockito.clearInvocations;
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
    private final BackupVaultCfnProvisioner provisioner = new BackupVaultCfnProvisioner(backup,
            mock(CfnOperationCaller.class));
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
        when(backup.createBackupVault(eq("my-vault"), eq(KMS), anyString(), anyMap(), eq(REGION), any()))
                .thenReturn(vault("my-vault", KMS, Map.of("env", "prod")));
        StackResource r = resource(null);

        provisioner.provision(r, props("my-vault", KMS, Map.of("env", "prod")), ctx());

        assertEquals("my-vault", r.getPhysicalId());
        assertEquals("my-vault", r.getAttributes().get("BackupVaultName"));
        assertEquals(ARN, r.getAttributes().get("BackupVaultArn"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> tags = ArgumentCaptor.forClass(Map.class);
        verify(backup).createBackupVault(eq("my-vault"), eq(KMS), anyString(), tags.capture(), eq(REGION), any());
        assertEquals(Map.of("env", "prod"), tags.getValue());
    }

    @Test
    void unnamedVaultGetsAGeneratedName() {
        when(backup.createBackupVault(anyString(), isNull(), anyString(), anyMap(), eq(REGION), any()))
                .thenReturn(vault("generated", null, Map.of()));

        provisioner.provision(resource(null), mapper.createObjectNode(), ctx());

        ArgumentCaptor<String> name = ArgumentCaptor.forClass(String.class);
        verify(backup).createBackupVault(name.capture(), isNull(), anyString(), eq(Map.of()), eq(REGION), any());
        assertTrue(name.getValue().startsWith("my-stack-MyVault-"), name.getValue());
        assertTrue(name.getValue().length() <= 50, name.getValue());
    }

    @Test
    void updateKeepsTheVaultAndDrivesTagsToTheTemplate() {
        when(backup.describeBackupVault("my-vault", REGION))
                .thenReturn(vault("my-vault", KMS, Map.of("env", "prod", "stale", "x")));
        when(backup.listTags(ARN)).thenReturn(Map.of("env", "prod", "stale", "x"));
        StackResource r = resource("my-vault");

        TagFixtures.gave(r, "stale");
        provisioner.provision(r, props("my-vault", KMS, Map.of("env", "dev", "team", "core")), ctx("my-vault"));

        verify(backup, never()).createBackupVault(any(), any(), any(), anyMap(), any(), any());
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

        verify(backup, never()).createBackupVault(any(), any(), any(), anyMap(), any(), any());
        assertEquals("my-stack-MyVault-abc", r.getPhysicalId());
    }

    @Test
    void anUnchangedUpdateTouchesNothing() {
        when(backup.describeBackupVault("my-vault", REGION)).thenReturn(vault("my-vault", KMS, Map.of("env", "prod")));
        when(backup.listTags(ARN)).thenReturn(Map.of("env", "prod"));

        provisioner.provision(resource("my-vault"), props("my-vault", KMS, Map.of("env", "prod")), ctx("my-vault"));

        verify(backup, never()).createBackupVault(any(), any(), any(), anyMap(), any(), any());
        verify(backup, never()).tagResource(any(), anyMap());
        verify(backup, never()).untagResource(any(), anyList());
    }

    @Test
    void anotherNameMakesAnotherVaultAndTheOldOneIsDeletedOnceTheUpdateIsDone() {
        ObjectNode before = props("my-vault", KMS, Map.of("env", "prod"));
        when(backup.createBackupVault(eq("other-vault"), eq(KMS), anyString(), anyMap(), eq(REGION), any()))
                .thenReturn(vault("other-vault", KMS, Map.of("env", "prod")));

        StackResource updated = ProvisionContexts.provisionUpdate(provisioner, resource("my-vault"),
                withSettings(props("other-vault", KMS, Map.of("env", "prod"))),
                ProvisionContexts.standalone("my-vault", before));

        assertEquals("other-vault", updated.getPhysicalId());
        verify(backup).createBackupVault(eq("other-vault"), eq(KMS), anyString(), eq(Map.of("env", "prod")),
                eq(REGION), any());
        verify(backup).putBackupVaultAccessPolicy(eq("other-vault"), eq(REGION), anyString());
        verify(backup, never()).deleteBackupVault(any(), any());

        provisioner.completeUpdate(updated);
        verify(backup).deleteBackupVault("my-vault", REGION);
    }

    @Test
    void aRollbackDeletesTheVaultThatReplacedTheOldOne() {
        when(backup.createBackupVault(eq("other-vault"), isNull(), anyString(), anyMap(), eq(REGION), any()))
                .thenReturn(vault("other-vault", null, Map.of()));
        StackResource updated = ProvisionContexts.provisionUpdate(provisioner, resource("my-vault"),
                props("other-vault", null, null),
                ProvisionContexts.standalone("my-vault", props("my-vault", null, null)));

        assertTrue(provisioner.rollbackUpdate(updated));

        assertEquals("my-vault", updated.getPhysicalId());
        verify(backup).deleteBackupVault("other-vault", REGION);
        verify(backup, never()).deleteBackupVault("my-vault", REGION);
    }

    @Test
    void anotherEncryptionKeyNeedsAnotherVault() {
        String other = "arn:aws:kms:us-east-1:000000000000:key/other";
        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(
                resource("my-vault"), props("my-vault", other, null),
                ProvisionContexts.standalone("my-vault", props("my-vault", KMS, null))));
        assertTrue(e.getMessage().contains("my-vault"), e.getMessage());
        verify(backup, never()).createBackupVault(any(), any(), any(), anyMap(), any(), any());

        when(backup.createBackupVault(anyString(), eq(other), anyString(), anyMap(), eq(REGION), any()))
                .thenAnswer(call -> vault(call.getArgument(0), other, Map.of()));
        StackResource unnamed = resource("my-stack-MyVault-abc");
        provisioner.provision(unnamed, props(null, other, null),
                ProvisionContexts.standalone("my-stack-MyVault-abc", props(null, KMS, null)));
        assertNotEquals("my-stack-MyVault-abc", unnamed.getPhysicalId());
        assertTrue(unnamed.getPhysicalId().startsWith("my-stack-MyVault-"), unnamed.getPhysicalId());
    }

    @Test
    void aVaultDeletedOutOfBandIsCreatedAgain() {
        when(backup.describeBackupVault("my-vault", REGION)).thenThrow(NOT_FOUND);
        when(backup.createBackupVault(eq("my-vault"), isNull(), anyString(), anyMap(), eq(REGION), any()))
                .thenReturn(vault("my-vault", null, Map.of()));
        StackResource r = resource("my-vault");

        provisioner.provision(r, props("my-vault", null, null), ctx("my-vault"));

        verify(backup).createBackupVault(eq("my-vault"), isNull(), anyString(), anyMap(), eq(REGION), any());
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
        when(backup.createBackupVault(eq("my-vault"), isNull(), anyString(), anyMap(), eq(REGION), any()))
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
        when(backup.createBackupVault(eq("my-vault"), isNull(), anyString(), anyMap(), eq(REGION), any()))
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
        when(backup.createBackupVault(eq("my-vault"), isNull(), anyString(), anyMap(), eq(REGION), any()))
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
    void aNewVaultThatCannotBeRemovedAgainStaysWithTheResource() {
        when(backup.createBackupVault(eq("my-vault"), isNull(), anyString(), anyMap(), eq(REGION), any()))
                .thenReturn(vault("my-vault", null, Map.of()));
        doThrow(new AwsException("InvalidParameterValueException", "bad lock", 400))
                .when(backup).putBackupVaultLockConfiguration(eq("my-vault"), eq(REGION), anyLong(), anyLong(), isNull());
        doThrow(new AwsException("ServiceUnavailableException", "busy", 500))
                .when(backup).deleteBackupVault("my-vault", REGION);
        StackResource r = resource(null);

        AwsException e = assertThrows(AwsException.class,
                () -> provisioner.provision(r, withSettings(props("my-vault", null, null)), ctx()));

        assertEquals("bad lock", e.getMessage());
        assertEquals("my-vault", r.getPhysicalId());
        assertEquals("true", r.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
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
        when(backup.createBackupVault(eq("my-vault"), isNull(), anyString(), anyMap(), eq(REGION), any()))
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
        verify(backup, never()).createBackupVault(any(), any(), any(), anyMap(), any(), any());
        verify(backup, never()).putBackupVaultAccessPolicy(any(), any(), any());
    }

    @Test
    void aNotificationsBlockWithoutEventsGoesToTheServiceToBeAnswered() {
        when(backup.createBackupVault(eq("my-vault"), isNull(), anyString(), anyMap(), eq(REGION), any()))
                .thenReturn(vault("my-vault", null, Map.of()));
        ObjectNode props = props("my-vault", null, null);
        props.putObject("Notifications").put("SNSTopicArn", TOPIC);

        provisioner.provision(resource(null), props, ctx());

        verify(backup).putBackupVaultNotifications("my-vault", REGION, TOPIC, null);
    }

    private static final String OLD_POLICY = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Principal\":\"*\",\"Action\":\"backup:DescribeBackupVault\",\"Resource\":\"*\"}]}";
    private static final String OLD_TOPIC = "arn:aws:sns:us-east-1:000000000000:before";

    private void vaultHolding(Map<String, String> tags, String policy, BackupVaultNotifications notifications) {
        when(backup.describeBackupVault("my-vault", REGION)).thenReturn(vault("my-vault", null, tags));
        when(backup.listTags(ARN)).thenReturn(tags);
        if (policy == null) {
            when(backup.getBackupVaultAccessPolicy("my-vault", REGION)).thenThrow(NOT_FOUND);
        } else {
            when(backup.getBackupVaultAccessPolicy("my-vault", REGION)).thenReturn(policy);
        }
        if (notifications == null) {
            when(backup.getBackupVaultNotifications("my-vault", REGION)).thenThrow(NOT_FOUND);
        } else {
            when(backup.getBackupVaultNotifications("my-vault", REGION)).thenReturn(notifications);
        }
    }

    @Test
    void aFailedUpdatePutsBackThePolicyTheNotificationsAndTheTagsInThatOrder() {
        vaultHolding(Map.of("env", "prod", "stale", "x"), OLD_POLICY,
                new BackupVaultNotifications(OLD_TOPIC, List.of("BACKUP_JOB_COMPLETED")));
        StackResource r = resource("my-vault");
        TagFixtures.gave(r, "stale");
        provisioner.provision(r, withSettings(props("my-vault", null, Map.of("env", "dev", "team", "core"))),
                ctx("my-vault"));
        assertTrue(provisioner.retainsFailedUpdateState(r));
        clearInvocations(backup);
        when(backup.listTags(ARN)).thenReturn(Map.of("env", "dev", "team", "core"));

        assertTrue(provisioner.rollbackUpdate(r));

        InOrder order = inOrder(backup);
        order.verify(backup).putBackupVaultAccessPolicy("my-vault", REGION, OLD_POLICY);
        order.verify(backup).putBackupVaultNotifications("my-vault", REGION, OLD_TOPIC, List.of("BACKUP_JOB_COMPLETED"));
        order.verify(backup).untagResource(ARN, List.of("team"));
        order.verify(backup).tagResource(ARN, Map.of("env", "prod", "stale", "x"));
        verify(backup, never()).putBackupVaultLockConfiguration(any(), any(), any(), any(), any());
        assertFalse(provisioner.retainsFailedUpdateState(r));
    }

    @Test
    void aFailedUpdateRemovesAPolicyAndNotificationsTheVaultDidNotHave() {
        vaultHolding(Map.of(), null, null);
        StackResource r = resource("my-vault");
        provisioner.provision(r, withSettings(props("my-vault", null, null)), ctx("my-vault"));
        clearInvocations(backup);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(backup).deleteBackupVaultAccessPolicy("my-vault", REGION);
        verify(backup).deleteBackupVaultNotifications("my-vault", REGION);
        verify(backup, never()).putBackupVaultAccessPolicy(any(), any(), any());
        verify(backup, never()).putBackupVaultNotifications(any(), any(), any(), any());
    }

    @Test
    void anUpdateThatWritesNeitherSettingPutsBackTheTagsOnly() {
        vaultHolding(Map.of("env", "prod"), OLD_POLICY,
                new BackupVaultNotifications(OLD_TOPIC, List.of("BACKUP_JOB_COMPLETED")));
        StackResource r = resource("my-vault");
        provisioner.provision(r, props("my-vault", null, Map.of("env", "dev")), ctx("my-vault"));
        clearInvocations(backup);
        when(backup.listTags(ARN)).thenReturn(Map.of("env", "dev"));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(backup).tagResource(ARN, Map.of("env", "prod"));
        verify(backup, never()).getBackupVaultAccessPolicy(any(), any());
        verify(backup, never()).getBackupVaultNotifications(any(), any());
        verify(backup, never()).putBackupVaultAccessPolicy(any(), any(), any());
        verify(backup, never()).deleteBackupVaultAccessPolicy(any(), any());
        verify(backup, never()).putBackupVaultNotifications(any(), any(), any(), any());
        verify(backup, never()).deleteBackupVaultNotifications(any(), any());
    }

    @Test
    void aRefusedLockKeepsTheSnapshotSoTheEarlierSettingsAreStillPutBack() {
        vaultHolding(Map.of(), OLD_POLICY, new BackupVaultNotifications(OLD_TOPIC, List.of("BACKUP_JOB_COMPLETED")));
        doThrow(new AwsException("InvalidParameterValueException", "bad lock", 400))
                .when(backup).putBackupVaultLockConfiguration(eq("my-vault"), eq(REGION), anyLong(), anyLong(), isNull());
        StackResource r = resource("my-vault");

        assertThrows(AwsException.class, () -> provisioner.provision(r,
                withSettings(props("my-vault", null, null)), ctx("my-vault")));

        assertTrue(provisioner.retainsFailedUpdateState(r));
        clearInvocations(backup);
        assertTrue(provisioner.rollbackUpdate(r));
        verify(backup).putBackupVaultNotifications("my-vault", REGION, OLD_TOPIC, List.of("BACKUP_JOB_COMPLETED"));
        verify(backup).putBackupVaultAccessPolicy("my-vault", REGION, OLD_POLICY);
    }

    @Test
    void aRefusedUpdateBeforeAnyChangeLeavesNothingToPutBack() {
        when(backup.describeBackupVault("my-vault", REGION)).thenReturn(vault("my-vault", KMS, Map.of()));
        StackResource r = resource("my-vault");

        assertThrows(AwsException.class, () -> provisioner.provision(r,
                withSettings(props("my-vault", "arn:aws:kms:us-east-1:000000000000:key/other", null)),
                ctx("my-vault", props("my-vault", KMS, null))));

        assertFalse(provisioner.retainsFailedUpdateState(r));
        assertTrue(provisioner.rollbackUpdate(r));
        verify(backup, never()).putBackupVaultAccessPolicy(any(), any(), any());
        verify(backup, never()).deleteBackupVaultAccessPolicy(any(), any());
    }

    @Test
    void aPolicyTheUpdateRemovesIsPutBackByTheRollback() {
        vaultHolding(Map.of(), OLD_POLICY, null);
        ObjectNode previous = props("my-vault", null, null);
        previous.set("AccessPolicy", mapper.readTree(OLD_POLICY));
        StackResource r = resource("my-vault");
        provisioner.provision(r, props("my-vault", null, null), ctx("my-vault", previous));
        clearInvocations(backup);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(backup).putBackupVaultAccessPolicy("my-vault", REGION, OLD_POLICY);
        verify(backup, never()).getBackupVaultNotifications(any(), any());
    }

    @Test
    void aFinishedUpdateSpendsTheSnapshot() {
        vaultHolding(Map.of(), OLD_POLICY, null);
        StackResource completed = resource("my-vault");
        provisioner.provision(completed, withSettings(props("my-vault", null, null)), ctx("my-vault"));
        StackResource cleared = resource("my-vault");
        provisioner.provision(cleared, withSettings(props("my-vault", null, null)), ctx("my-vault"));
        assertTrue(provisioner.retainsFailedUpdateState(completed));
        assertTrue(provisioner.retainsFailedUpdateState(cleared));

        provisioner.completeUpdate(completed);
        provisioner.clearUpdate(cleared);

        assertFalse(provisioner.retainsFailedUpdateState(completed));
        assertFalse(provisioner.retainsFailedUpdateState(cleared));
    }

    @Test
    void aRollbackWithNoSnapshotTouchesNothing() {
        StackResource r = resource("my-vault");

        assertTrue(provisioner.rollbackUpdate(r));

        verify(backup, never()).putBackupVaultAccessPolicy(any(), any(), any());
        verify(backup, never()).tagResource(any(), anyMap());
        verify(backup, never()).untagResource(any(), anyList());
    }

    @Test
    void aRestoreStepThatFailsKeepsTheSnapshotForARetry() {
        vaultHolding(Map.of("env", "prod"), OLD_POLICY, null);
        StackResource r = resource("my-vault");
        provisioner.provision(r, withSettings(props("my-vault", null, Map.of("env", "dev"))), ctx("my-vault"));
        doThrow(new AwsException("InvalidParameterValueException", "no", 400))
                .when(backup).putBackupVaultAccessPolicy("my-vault", REGION, OLD_POLICY);

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertTrue(provisioner.retainsFailedUpdateState(r));
        verify(backup, never()).tagResource(ARN, Map.of("env", "prod"));
    }

    @Test
    void aSecondProvisionOfTheSameResourceStartsWithoutTheEarlierSnapshot() {
        vaultHolding(Map.of(), OLD_POLICY, null);
        StackResource r = resource("my-vault");
        provisioner.provision(r, withSettings(props("my-vault", null, null)), ctx("my-vault"));
        assertTrue(provisioner.retainsFailedUpdateState(r));

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("my-vault", KMS, null),
                ctx("my-vault", props("my-vault", null, null))));

        assertFalse(provisioner.retainsFailedUpdateState(r));
    }

    private void vaultGone() {
        when(backup.describeBackupVault("my-vault", REGION)).thenThrow(NOT_FOUND);
        when(backup.createBackupVault(eq("my-vault"), isNull(), anyString(), anyMap(), eq(REGION), any()))
                .thenReturn(vault("my-vault", null, Map.of()));
    }

    @Test
    void aVaultTheUpdateHadToCreateAgainIsDeletedAgainByTheRollback() {
        vaultGone();
        StackResource r = resource("my-vault");
        provisioner.provision(r, withSettings(props("my-vault", null, Map.of("env", "dev"))), ctx("my-vault"));
        assertTrue(provisioner.retainsFailedUpdateState(r));
        clearInvocations(backup);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(backup).deleteBackupVault("my-vault", REGION);
        verify(backup, never()).putBackupVaultAccessPolicy(any(), any(), any());
        verify(backup, never()).deleteBackupVaultAccessPolicy(any(), any());
        verify(backup, never()).tagResource(any(), anyMap());
        assertEquals("my-vault", r.getPhysicalId());
        assertEquals("my-vault", r.getAttributes().get("BackupVaultName"));
        assertFalse(provisioner.retainsFailedUpdateState(r));
    }

    @Test
    void aFailedDeleteOfTheVaultCreatedAgainKeepsTheSnapshotForARetry() {
        vaultGone();
        StackResource r = resource("my-vault");
        provisioner.provision(r, props("my-vault", null, null), ctx("my-vault"));
        doThrow(new AwsException("InvalidRequestException", "has recovery points", 400))
                .when(backup).deleteBackupVault("my-vault", REGION);

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertTrue(provisioner.retainsFailedUpdateState(r));
    }

    // Catches: a rollback that fails with ResourceNotFoundException because the vault it created again was
    // deleted a second time before it ran, leaving the stack in UPDATE_ROLLBACK_FAILED over nothing.
    @Test
    void aVaultTheUpdateCreatedAgainThatIsGoneByTheRollbackIsTakenAsDeleted() {
        vaultGone();
        StackResource r = resource("my-vault");
        provisioner.provision(r, props("my-vault", null, null), ctx("my-vault"));
        doThrow(NOT_FOUND).when(backup).deleteBackupVault("my-vault", REGION);

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals("my-vault", r.getPhysicalId());
        assertEquals("my-vault", r.getAttributes().get("BackupVaultName"));
        assertFalse(provisioner.retainsFailedUpdateState(r));
    }

    @Test
    void aVaultCreatedByTheStackLeavesNoSnapshotToUndo() {
        when(backup.createBackupVault(eq("my-vault"), isNull(), anyString(), anyMap(), eq(REGION), any()))
                .thenReturn(vault("my-vault", null, Map.of()));
        StackResource r = resource(null);

        provisioner.provision(r, withSettings(props("my-vault", null, null)), ctx());

        assertFalse(provisioner.retainsFailedUpdateState(r));
    }

    @Test
    void aSettingRefusedWhileTheUpdateCreatesTheVaultAgainRemovesItAndLeavesNoSnapshot() {
        vaultGone();
        doThrow(new AwsException("InvalidParameterValueException", "bad lock", 400))
                .when(backup).putBackupVaultLockConfiguration(eq("my-vault"), eq(REGION), anyLong(), anyLong(), isNull());
        StackResource r = resource("my-vault");

        assertThrows(AwsException.class,
                () -> provisioner.provision(r, withSettings(props("my-vault", null, null)), ctx("my-vault")));

        verify(backup).deleteBackupVault("my-vault", REGION);
        assertFalse(provisioner.retainsFailedUpdateState(r));
    }

    private void lockIs(BackupVault before, BackupVault after) {
        vaultHolding(Map.of(), null, null);
        when(backup.describeBackupVault("my-vault", REGION)).thenReturn(before, after);
    }

    private ObjectNode locked(int min, Integer changeableForDays) {
        ObjectNode props = props("my-vault", null, null);
        ObjectNode lock = props.putObject("LockConfiguration").put("MinRetentionDays", min);
        if (changeableForDays != null) {
            lock.put("ChangeableForDays", changeableForDays);
        }
        return props;
    }

    private static long inDays(int days) {
        return Instant.now().plus(days, ChronoUnit.DAYS).getEpochSecond();
    }

    @Test
    void theLockAndTheNotificationsThatTheTemplateDropsAreDeletedTheLockFirst() {
        when(backup.describeBackupVault("my-vault", REGION)).thenReturn(lockedVault(7L, 90L, null));

        provisioner.provision(resource("my-vault"), props("my-vault", null, Map.of("env", "dev")),
                ctx("my-vault", withSettings(props("my-vault", null, null))));

        InOrder order = inOrder(backup);
        order.verify(backup).deleteBackupVaultLockConfiguration("my-vault", REGION);
        order.verify(backup).tagResource(ARN, Map.of("env", "dev"));
        order.verify(backup).deleteBackupVaultNotifications("my-vault", REGION);
        order.verify(backup).deleteBackupVaultAccessPolicy("my-vault", REGION);
    }

    @Test
    void aLockThatCannotBeDeletedAnyMoreFailsTheUpdateBeforeItChangesAnything() {
        BackupVault vault = lockedVault(7L, null, inDays(-1));
        lockIs(vault, vault);
        AwsException immutable = new AwsException("InvalidRequestException", "Backup vault lock is immutable", 400);
        doThrow(immutable).when(backup).deleteBackupVaultLockConfiguration("my-vault", REGION);
        StackResource r = resource("my-vault");

        assertEquals(immutable, assertThrows(AwsException.class, () -> provisioner.provision(r,
                props("my-vault", null, Map.of("env", "dev")), ctx("my-vault", locked(7, 3)))));
        verify(backup, never()).tagResource(any(), anyMap());

        assertTrue(provisioner.rollbackUpdate(r));
        verify(backup, never()).putBackupVaultLockConfiguration(any(), any(), any(), any(), any());
    }

    @Test
    void theDaysUntilTheLockDateArePutWhereTheTemplateChangesThem() {
        when(backup.describeBackupVault("my-vault", REGION)).thenReturn(lockedVault(7L, null, inDays(2)));

        provisioner.provision(resource("my-vault"), locked(7, 3), ctx("my-vault", locked(7, 3)));
        provisioner.provision(resource("my-vault"), locked(7, 3), ctx("my-vault"));
        verify(backup, never()).putBackupVaultLockConfiguration(any(), any(), any(), any(), any());

        provisioner.provision(resource("my-vault"), locked(7, 30), ctx("my-vault", locked(7, 3)));
        verify(backup).putBackupVaultLockConfiguration("my-vault", REGION, 7L, null, 30L);
    }

    @Test
    void aFailedUpdatePutsBackTheLockThatItDropped() {
        lockIs(lockedVault(7L, 90L, null), vault("my-vault", null, Map.of()));
        StackResource r = resource("my-vault");
        provisioner.provision(r, props("my-vault", null, null), ctx("my-vault", locked(7, null)));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(backup).putBackupVaultLockConfiguration("my-vault", REGION, 7L, 90L, null);
    }

    /** With the days that are left until its lock date, or the three that the service asks for at least. */
    @ParameterizedTest
    @CsvSource({"10, 10", "1, 3"})
    void aFailedUpdatePutsBackTheLockThatItChangedWithNoEarlierDate(int left, long days) {
        lockIs(lockedVault(7L, null, inDays(left)), lockedVault(8L, null, inDays(30)));
        StackResource r = resource("my-vault");
        provisioner.provision(r, locked(8, 30), ctx("my-vault", locked(7, 14)));
        clearInvocations(backup);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(backup).putBackupVaultLockConfiguration("my-vault", REGION, 7L, null, days);
        verify(backup, never()).deleteBackupVaultLockConfiguration(any(), any());
    }

    @Test
    void aFailedUpdateDeletesTheLockThatItGave() {
        lockIs(vault("my-vault", null, Map.of()), lockedVault(7L, null, inDays(3)));
        StackResource r = resource("my-vault");
        provisioner.provision(r, locked(7, 3), ctx("my-vault", props("my-vault", null, null)));
        verify(backup).putBackupVaultLockConfiguration("my-vault", REGION, 7L, null, 3L);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(backup).deleteBackupVaultLockConfiguration("my-vault", REGION);
    }
}
