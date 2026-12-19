package io.floci.aws.services.kms;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import io.floci.aws.services.kms.model.KmsAlias;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.kms.model.KmsKeyLastUse;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Another service reads a key its resource records, and the key's policy, in the account that resource is in, whoever
 * is calling: a shared snapshot's key is the owner's.
 */
class KmsKeyOfAccountTest {

    private static final String OWNER = "111122223333";
    private static final String CALLER = "444455556666";
    private static final String REGION = "us-east-1";

    private KmsService owners;
    private KmsService callers;
    private KmsKey key;

    @BeforeEach
    void setUp() {
        AccountAwareStorageBackend<KmsKey> keys = new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, OWNER);
        AccountAwareStorageBackend<KmsAlias> aliases = new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null,
                OWNER);
        owners = new KmsService(keys, aliases, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, OWNER));
        callers = new KmsService(keys, aliases, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, CALLER));
        key = owners.createKey("snapshot key", REGION);
        owners.createAlias("alias/snapshots", key.getKeyId(), REGION);
    }

    /**
     * One request using keys of two accounts records its request ID on each, with one CloudTrail event ID for each key
     * owner's account, as botocore says of ReEncrypt's two keys; each use is stored in its key's account.
     */
    @Test
    void aRequestUsingKeysOfTwoAccountsRecordsOneEventInEachAccount() {
        AccountAwareStorageBackend<KmsKey> keys = AccountAwareStorageBackend.inMemory(OWNER);
        AccountAwareStorageBackend<KmsKeyLastUse> uses = AccountAwareStorageBackend.inMemory(OWNER);
        KmsService kms = new KmsService(keys, AccountAwareStorageBackend.inMemory(OWNER), new InMemoryStorage<>(), uses,
                new RegionResolver(REGION, OWNER));
        KmsKey first = kms.createKey("first", REGION);
        KmsKey second = kms.createKey("second", REGION);
        KmsKey callers = new KmsKey(kms.createKey("the caller's", REGION));
        callers.setArn(callers.getArn().replace(":" + OWNER + ":", ":" + CALLER + ":"));
        AccountAwareStorageBackend.putInAccount(keys, CALLER, REGION + "::" + callers.getKeyId(), callers);

        kms.recordUses("ReEncrypt", Arrays.asList(first.getArn(), null, second.getArn(), callers.getArn()), "request");

        KmsKeyLastUse firstUse = AccountAwareStorageBackend.getInAccount(uses, OWNER, REGION + "::" + first.getKeyId())
                .orElseThrow();
        KmsKeyLastUse secondUse = AccountAwareStorageBackend.getInAccount(uses, OWNER,
                REGION + "::" + second.getKeyId()).orElseThrow();
        KmsKeyLastUse callersUse = AccountAwareStorageBackend.getInAccount(uses, CALLER,
                REGION + "::" + callers.getKeyId()).orElseThrow();
        for (KmsKeyLastUse use : List.of(firstUse, secondUse, callersUse)) {
            assertEquals("ReEncrypt", use.getOperation());
            assertEquals("request", use.getKmsRequestId());
        }
        assertEquals(firstUse.getCloudTrailEventId(), secondUse.getCloudTrailEventId());
        assertNotEquals(firstUse.getCloudTrailEventId(), callersUse.getCloudTrailEventId());
    }

    @Test
    void aKeyIsFoundByItsIdAliasOrArnInTheAccountItIsIn() {
        String arn = key.getArn();
        assertEquals(Optional.of(arn), callers.findKeyArnOfAccount(key.getKeyId(), OWNER, REGION));
        assertEquals(Optional.of(arn), callers.findKeyArnOfAccount("alias/snapshots", OWNER, REGION));
        assertEquals(Optional.of(arn), callers.findKeyArnOfAccount(arn, CALLER, REGION));
        assertEquals(Optional.of(arn), callers.findKeyArnOfAccount(
                "arn:aws:kms:" + REGION + ":" + OWNER + ":alias/snapshots", CALLER, REGION));
        // Not the caller's key, nor one in another Region, nor AWS's own key, which no account holds.
        assertEquals(Optional.empty(), callers.findKeyArnOfAccount(key.getKeyId(), CALLER, REGION));
        assertEquals(Optional.empty(), callers.findKeyArnOfAccount(key.getKeyId(), OWNER, "eu-west-1"));
        assertEquals(Optional.empty(), callers.findKeyArnOfAccount("AWS_OWNED_KMS_KEY", OWNER, REGION));
        assertEquals(Optional.empty(), callers.findKeyArnOfAccount("alias/none", OWNER, REGION));
    }

    @Test
    void aKeysPolicyIsReadInTheAccountOfItsArn() {
        assertThat(callers.findKeyPolicy(key.getArn()).orElseThrow(), containsString(OWNER));
        assertEquals(Optional.empty(), callers.findKeyPolicy(key.getArn().replace(OWNER, CALLER)));
        assertEquals(Optional.empty(), callers.findKeyPolicy("arn:aws:kms:" + REGION + ":" + OWNER + ":alias/snapshots"));
        assertEquals(Optional.empty(), callers.findKeyPolicy("arn:aws:sqs:" + REGION + ":" + OWNER + ":queue"));
    }

    /**
     * A key's policy is its resource policy, owned by the account in its ARN even when that account holds no such key,
     * so another account's key is judged as cross-account; a missing key has no policy to require a grant from; an alias
     * or a key left open has none.
     */
    @Test
    void theProviderGivesAKeysPolicyAndOwnerAndNothingForAnAliasOrAnOpenKey() {
        KmsResourcePolicyProvider provider = new KmsResourcePolicyProvider(callers);
        List<ResourcePolicy> policies = provider.getResourcePolicies("redshift-serverless", key.getArn());
        assertEquals(1, policies.size());
        assertEquals(OWNER, policies.getFirst().ownerAccountId());
        assertTrue(policies.getFirst().grantRequired());
        assertThat(policies.getFirst().policyDocument(), containsString("kms:*"));
        String missing = "arn:aws:kms:" + REGION + ":777788889999:key/" + key.getKeyId();
        assertEquals(List.of(new ResourcePolicy(null, "777788889999", false)), provider.getResourcePolicies("kms", missing));
        assertTrue(provider.getResourcePolicies("kms", "arn:aws:kms:" + REGION + ":" + OWNER + ":alias/snapshots")
                .isEmpty());
        assertTrue(provider.getResourcePolicies("kms", "arn:aws:kms:" + REGION + ":" + OWNER + ":key/*").isEmpty());
        assertTrue(provider.getResourcePolicies("kms", "*").isEmpty());
    }

    @Test
    void theStoredResourceArnsFindAKeyInTheCallersAccountOrAnother() {
        KmsStoredResourceArns stored = new KmsStoredResourceArns(owners, new RegionResolver(REGION, OWNER));
        assertEquals("kms", stored.namespace());
        assertEquals(Optional.of(key.getArn()), stored.find("key", List.of(key.getKeyId()), REGION));
        assertEquals(Optional.of(key.getArn()), stored.findInAccount("key", List.of("alias/snapshots"), OWNER, REGION));
        assertEquals(Optional.empty(), stored.findInAccount("key", List.of(key.getKeyId()), CALLER, REGION));
        assertEquals(Optional.empty(), stored.find("alias", List.of("alias/snapshots"), REGION));
    }

    /**
     * A request naming an alias, a grant or a ciphertext reaches the key the alias points at, the grant is on or the
     * ciphertext was encrypted under; a value naming none reaches nothing.
     */
    @Test
    void theStoredResourceArnsReachTheKeyOfAnAliasAGrantOrACiphertext() {
        KmsStoredResourceArns stored = new KmsStoredResourceArns(owners, new RegionResolver(REGION, OWNER));
        String grantId = owners.createGrant(key.getKeyId(), "arn:aws:iam::" + OWNER + ":user/grantee",
                List.of("Encrypt"), REGION).getGrantId();
        String ciphertext = Base64.getEncoder().encodeToString(
                owners.encrypt(key.getKeyId(), "plaintext".getBytes(StandardCharsets.UTF_8), REGION));

        assertEquals(List.of(key.getArn()), stored.through("AliasName", "alias/snapshots", REGION));
        assertEquals(List.of(key.getArn()), stored.through("GrantId", grantId, REGION));
        assertEquals(List.of(key.getArn()), stored.through("CiphertextBlob", ciphertext, REGION));
        assertEquals(List.of(), stored.through("AliasName", "alias/none", REGION));
        assertEquals(List.of(), stored.through("CiphertextBlob", "not base64!", REGION));
        assertEquals(List.of(), stored.through("KeyId", key.getKeyId(), REGION));
    }

    /** The tags of the key an ARN names, a tag without a value as an empty one; none for an alias. */
    @Test
    void theStoredResourceArnsGiveTheTagsOfAKey() {
        KmsStoredResourceArns stored = new KmsStoredResourceArns(owners, new RegionResolver(REGION, OWNER));
        KmsKey tagged = owners.createKey("tagged key", null, Map.of("team", "blue"), REGION);
        assertEquals(Map.of("team", "blue"), stored.storedTags(tagged.getArn()));
        assertEquals(Map.of(), stored.storedTags("arn:aws:kms:" + REGION + ":" + OWNER + ":alias/snapshots"));
    }

    /**
     * A key disabled or pending deletion is still the key a request naming it acts on, but none KMS uses for a request
     * another service forwards, which KMS refuses with it.
     */
    @Test
    void theStoredResourceArnsFindAKeyInAnyStateAndUseOnlyAnEnabledOne() {
        KmsStoredResourceArns stored = new KmsStoredResourceArns(owners, new RegionResolver(REGION, OWNER));
        owners.disableKey(key.getKeyId(), REGION);
        assertEquals(Optional.of(key.getArn()), stored.find("key", List.of(key.getKeyId()), REGION));
        assertEquals(Optional.of(key.getArn()), stored.find("key", List.of("alias/snapshots"), REGION));
        assertFalse(stored.usable(key.getArn()));
        owners.enableKey(key.getKeyId(), REGION);
        assertTrue(stored.usable(key.getArn()));
        owners.scheduleKeyDeletion(key.getKeyId(), 7, REGION);
        assertEquals(Optional.of(key.getArn()), stored.find("key", List.of(key.getKeyId()), REGION));
        assertFalse(stored.usable(key.getArn()));
    }

    /**
     * The reserved {@code alias/aws/redshift}, as a default copy grant records it, names AWS's managed key of the
     * account, which is there before anything read KMS, and whose policy, beside the default key policy, holds the
     * statement the developer guide gives an AWS managed key: every principal of the account may use it through
     * Redshift, the service its alias names, by its ViaService name in the key's Region.
     */
    @Test
    void aReservedAliasNamesTheAccountsAwsManagedKeyWhosePolicyLetsItsAccountUseItThroughItsService() {
        AccountAwareStorageBackend<KmsKey> keys = new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, OWNER);
        AccountAwareStorageBackend<KmsAlias> aliases = new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null,
                OWNER);
        KmsService fresh = new KmsService(keys, aliases, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, OWNER));
        KmsStoredResourceArns stored = new KmsStoredResourceArns(fresh, new RegionResolver(REGION, OWNER));
        String managed = stored.find("key", List.of("arn:aws:kms:" + REGION + ":" + OWNER + ":alias/aws/redshift"),
                REGION).orElseThrow();
        assertTrue(fresh.isAwsManagedKey(managed));
        JsonNode statements = JacksonConfig.jsonMapper().readTree(fresh.findKeyPolicy(managed).orElseThrow())
                .path("Statement");
        assertEquals(2, statements.size());
        assertEquals("arn:aws:iam::" + OWNER + ":root", statements.get(0).path("Principal").path("AWS").asString());
        JsonNode through = statements.get(1);
        assertEquals("*", through.path("Principal").path("AWS").asString());
        assertEquals(OWNER, through.path("Condition").path("StringEquals").path("kms:CallerAccount").asString());
        assertEquals("redshift." + REGION + ".amazonaws.com",
                through.path("Condition").path("StringEquals").path("kms:ViaService").asString());
        assertEquals(fresh.findKeyPolicy(managed).orElseThrow(),
                fresh.getKeyPolicy(managed, REGION).get("Policy"));
        // Another account's reserved alias is not seeded for it, so it names no key here.
        assertEquals(Optional.empty(), fresh.findKeyArnOfAccount("alias/aws/redshift", CALLER, REGION));
    }

    /**
     * IAM judges a request on a key by the policy its material gives, and an AWS managed key's there is the one its
     * alias gives it, whatever was stored for the key: one kept from before its policy was written this way is judged
     * as one made now.
     */
    @Test
    void anAwsManagedKeyIsJudgedByThePolicyItsAliasGivesWhateverWasStored() {
        AccountAwareStorageBackend<KmsKey> keys = new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, OWNER);
        AccountAwareStorageBackend<KmsAlias> aliases = new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null,
                OWNER);
        KmsService fresh = new KmsService(keys, aliases, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, OWNER));
        KmsStoredResourceArns stored = new KmsStoredResourceArns(fresh, new RegionResolver(REGION, OWNER));
        String managed = stored.find("key", List.of("arn:aws:kms:" + REGION + ":" + OWNER + ":alias/aws/redshift"),
                REGION).orElseThrow();
        String kept = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
        String storageKey = REGION + "::" + managed.substring(managed.indexOf(":key/") + ":key/".length());
        KmsKey held = keys.get(storageKey).orElseThrow();
        held.setPolicy(kept);
        keys.put(storageKey, held);

        String judgedBy = fresh.findKeyPolicyMaterial(managed).orElseThrow().policy();

        assertEquals(fresh.findKeyPolicy(managed).orElseThrow(), judgedBy);
        assertEquals(fresh.awsManagedKeyPolicy("alias/aws/redshift", OWNER, REGION), judgedBy);
        assertNotEquals(kept, judgedBy);
    }

    /**
     * The key S3 uses for an account holds a narrower policy than the statement the guide gives an AWS managed key
     * beside the default policy: its account may read the key and its grants and revoke them, and nothing else, and
     * S3 is given no {@code kms:CreateGrant}. The key's own policy and the one IAM judges it by are that one.
     */
    @Test
    void theS3ManagedKeyGivesItsAccountItsMetadataAloneAndS3NoGrant() {
        KmsService fresh = new KmsService(new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, OWNER),
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, OWNER), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new RegionResolver(REGION, OWNER));
        KmsStoredResourceArns stored = new KmsStoredResourceArns(fresh, new RegionResolver(REGION, OWNER));
        String managed = stored.find("key", List.of("arn:aws:kms:" + REGION + ":" + OWNER + ":alias/aws/s3"), REGION)
                .orElseThrow();
        String narrower = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"Enable IAM User Permissions\","
                + "\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"arn:aws:iam::" + OWNER + ":root\"},"
                + "\"Action\":[\"kms:DescribeKey\",\"kms:Get*\",\"kms:List*\",\"kms:RevokeGrant\"],\"Resource\":\"*\"},"
                + "{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"*\"},\"Action\":[\"kms:Encrypt\",\"kms:Decrypt\","
                + "\"kms:ReEncrypt*\",\"kms:GenerateDataKey*\",\"kms:DescribeKey\"],\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"kms:CallerAccount\":\"" + OWNER + "\","
                + "\"kms:ViaService\":\"s3." + REGION + ".amazonaws.com\"}}}]}";

        assertEquals(narrower, fresh.awsManagedKeyPolicy("alias/aws/s3", OWNER, REGION));
        assertEquals(narrower, fresh.findKeyPolicy(managed).orElseThrow());
        assertEquals(narrower, fresh.findKeyPolicyMaterial(managed).orElseThrow().policy());
    }
}
