package io.floci.aws.services.kms;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.kms.model.KmsGrant;
import io.floci.aws.services.kms.model.KmsKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Direct KMS behavior and the explicitly configured emulator-only managed-key grant exception. */
class KmsManagedKeyGrantFlagTest {

    private static final String REGION = "us-east-1";
    private static final String LISTED = "111111111111";
    private static final String UNLISTED = "222222222222";
    private static final String MANAGED = "alias/aws/ebs";
    private static final String MESSAGE_END = "because it is an AWS managed key.";

    private static KmsService kmsOf(String account, boolean blockAwsManagedKeyGrants) {
        return new KmsService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new RegionResolver(REGION, account), new SecureRandom(),
                blockAwsManagedKeyGrants);
    }

    private static String grantee(String account) {
        return "arn:aws:iam::" + account + ":role/customer-client";
    }

    @Test
    void aGrantOnAnAwsManagedKeyIsRefusedByDefault() {
        KmsService kms = kmsOf(LISTED, true);
        AwsException refused = assertThrows(AwsException.class,
                () -> kms.createGrant(MANAGED, grantee(LISTED), List.of("Decrypt", "Encrypt"), REGION));
        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertTrue(refused.getMessage().endsWith(MESSAGE_END), refused.getMessage());
        assertEquals(List.of(), kms.listGrants(MANAGED, REGION, null, null, null, null).get("Grants"));
    }

    @Test
    void disablingTheRestrictionCreatesAGrantOnTheCallersOwnManagedKey() {
        KmsService kms = kmsOf(LISTED, false);
        KmsGrant grant = kms.createGrant(MANAGED, grantee(LISTED), List.of("Decrypt", "Encrypt"), REGION);
        assertNotNull(grant.getGrantId());
        KmsKey key = kms.describeKey(MANAGED, REGION);
        assertEquals("AWS", key.getKeyManager());
        assertEquals(key.getKeyId(), grant.getKeyId());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> listed =
                (List<Map<String, Object>>) kms.listGrants(MANAGED, REGION, null, null, null, null).get("Grants");
        assertEquals(List.of(grant.getGrantId()), listed.stream().map(entry -> entry.get("GrantId")).toList());
    }

    @Test
    void theEnabledRestrictionAppliesToEveryAccount() {
        KmsService kms = kmsOf(UNLISTED, true);
        AwsException refused = assertThrows(AwsException.class,
                () -> kms.createGrant(MANAGED, grantee(UNLISTED), List.of("Decrypt"), REGION));
        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertTrue(refused.getMessage().endsWith(MESSAGE_END), refused.getMessage());
    }

    @Test
    void otherManagedKeyAdministrationStaysRefusedWhenGrantBlockingIsDisabled() {
        KmsService kms = kmsOf(LISTED, false);
        Map<String, Executable> denied = new LinkedHashMap<>();
        denied.put("ScheduleKeyDeletion", () -> kms.scheduleKeyDeletion(MANAGED, 30, REGION));
        denied.put("CancelKeyDeletion", () -> kms.cancelKeyDeletion(MANAGED, REGION));
        denied.put("PutKeyPolicy", () -> kms.putKeyPolicy(MANAGED, "{}", REGION));
        denied.put("UpdateKeyDescription", () -> kms.updateKeyDescription(MANAGED, "mine now", REGION));
        denied.put("EnableKeyRotation", () -> kms.enableKeyRotation(MANAGED, null, REGION));
        denied.put("DisableKeyRotation", () -> kms.disableKeyRotation(MANAGED, REGION));
        denied.put("EnableKey", () -> kms.enableKey(MANAGED, REGION));
        denied.put("DisableKey", () -> kms.disableKey(MANAGED, REGION));
        denied.put("RotateKeyOnDemand", () -> kms.rotateKeyOnDemand(MANAGED, REGION));
        denied.put("TagResource", () -> kms.tagResource(MANAGED, Map.of("a", "b"), REGION));
        denied.put("UntagResource", () -> kms.untagResource(MANAGED, List.of("a"), REGION));
        denied.forEach((operation, call) -> {
            AwsException exception = assertThrows(AwsException.class, call,
                    operation + " was allowed on an AWS managed key");
            assertEquals("AccessDeniedException", exception.getErrorCode(), operation);
        });
        KmsKey key = kms.describeKey(MANAGED, REGION);
        assertEquals("Enabled", key.getKeyState());
        assertTrue(key.getTags().isEmpty());
    }

    @Test
    void aCustomerManagedKeyIsUnaffected() {
        KmsService kms = kmsOf(UNLISTED, true);
        String keyId = kms.createKey("customer key", REGION).getKeyId();
        assertNotNull(kms.createGrant(keyId, grantee(UNLISTED), List.of("Decrypt"), REGION).getGrantId());
    }

    @Test
    void disablingTheRestrictionDoesNotAdmitAnotherOwnersManagedKey() {
        InMemoryStorage<String, KmsKey> keys = new InMemoryStorage<>();
        String keyId = "12345678-1234-1234-1234-123456789abc";
        KmsKey key = new KmsKey();
        key.setKeyId(keyId);
        key.setArn(AwsArnUtils.Arn.of("kms", REGION, LISTED, "key/" + keyId).toString());
        key.setKeyManager("AWS");
        keys.put(REGION + "::" + keyId, key);
        KmsService kms = new KmsService(keys, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new RegionResolver(REGION, UNLISTED), new SecureRandom(), false);
        AwsException denied = assertThrows(AwsException.class,
                () -> kms.createGrant(keyId, grantee(UNLISTED), List.of("Decrypt"), REGION));
        assertEquals("AccessDeniedException", denied.getErrorCode());
        assertEquals(List.of(), kms.listGrants(keyId, REGION, null, null, null, null).get("Grants"));
    }
}
