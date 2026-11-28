package io.floci.aws.services.kms;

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

/**
 * {@code floci.services.kms.service-grant-accounts}: a listed account's own CreateGrant on one of its AWS managed
 * keys stands for the owning service's forward access session, which the key policy's {@code kms:ViaService}
 * statement allows. Nothing else about AWS managed keys changes.
 */
class KmsServiceGrantAccountsTest {

    private static final String REGION = "us-east-1";
    private static final String LISTED = "111111111111";
    private static final String UNLISTED = "222222222222";
    private static final String MANAGED = "alias/aws/es";
    private static final String MESSAGE_END = "because it is an AWS managed key.";

    private static KmsService kmsOf(String account, List<String> serviceGrantAccounts) {
        return new KmsService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, account), new SecureRandom(),
                new KmsServiceGrantAccounts(serviceGrantAccounts));
    }

    private static String grantee(String account) {
        return "arn:aws:iam::" + account + ":role/es-service";
    }

    @Test
    void aGrantOnAnAwsManagedKeyIsRefusedByDefault() {
        KmsService kms = kmsOf(LISTED, List.of());
        AwsException refused = assertThrows(AwsException.class,
                () -> kms.createGrant(MANAGED, grantee(LISTED), List.of("Decrypt", "Encrypt"), REGION));
        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertTrue(refused.getMessage().endsWith(MESSAGE_END), refused.getMessage());
        assertEquals(List.of(), kms.listGrants(MANAGED, REGION, null, null, null, null).get("Grants"));
    }

    @Test
    void aListedAccountCreatesAGrantOnItsOwnAwsManagedKey() {
        KmsService kms = kmsOf(LISTED, List.of(LISTED));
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
    void anUnlistedAccountKeepsTheRefusal() {
        KmsService kms = kmsOf(UNLISTED, List.of(LISTED));
        AwsException refused = assertThrows(AwsException.class,
                () -> kms.createGrant(MANAGED, grantee(UNLISTED), List.of("Decrypt"), REGION));
        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertTrue(refused.getMessage().endsWith(MESSAGE_END), refused.getMessage());
    }

    @Test
    void everyOtherAdministrationOfAnAwsManagedKeyStaysRefusedForAListedAccount() {
        KmsService kms = kmsOf(LISTED, List.of(LISTED));
        Map<String, Executable> denied = new LinkedHashMap<>();
        denied.put("ScheduleKeyDeletion", () -> kms.scheduleKeyDeletion(MANAGED, 30, REGION));
        denied.put("CancelKeyDeletion", () -> kms.cancelKeyDeletion(MANAGED, REGION));
        denied.put("PutKeyPolicy", () -> kms.putKeyPolicy(MANAGED, "{}", REGION));
        denied.put("UpdateKeyDescription", () -> kms.updateKeyDescription(MANAGED, "mine now", REGION));
        denied.put("EnableKeyRotation", () -> kms.enableKeyRotation(MANAGED, REGION));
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
        KmsService kms = kmsOf(UNLISTED, List.of(LISTED));
        String keyId = kms.createKey("customer key", REGION).getKeyId();
        assertNotNull(kms.createGrant(keyId, grantee(UNLISTED), List.of("Decrypt"), REGION).getGrantId());
    }

    @Test
    void theSettingTakesTwelveDigitAccountIdsAndSkipsBlankEntries() {
        KmsServiceGrantAccounts accounts = new KmsServiceGrantAccounts(List.of(" " + LISTED + " ", ""));
        assertTrue(accounts.admits(LISTED));
        assertEquals(false, accounts.admits(UNLISTED));
        assertEquals(false, accounts.admits(null));
        assertEquals(false, KmsServiceGrantAccounts.none().admits(LISTED));
        for (String invalid : List.of("12345", "1111111111111", "arn:aws:iam::111111111111:root", "abcdefghijkl")) {
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                    () -> new KmsServiceGrantAccounts(List.of(invalid)), invalid);
            assertTrue(refused.getMessage().startsWith("floci.services.kms.service-grant-accounts"), invalid);
        }
    }
}
