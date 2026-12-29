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
import static org.junit.jupiter.api.Assertions.assertSame;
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
     * account, which is there before anything read KMS, and whose policy is the one AWS writes: the statement the
     * developer guide gives an AWS managed key, by which every principal of the account may use it through Redshift,
     * the service its alias names, by its ViaService name in the key's Region; and the statement on the account the EFS
     * user guide's whole policy of one holds, which lets the account read the key's metadata and revoke its grants,
     * and nothing more.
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
        JsonNode through = statements.get(0);
        assertEquals("*", through.path("Principal").path("AWS").asString());
        assertEquals(OWNER, through.path("Condition").path("StringEquals").path("kms:CallerAccount").asString());
        assertEquals("redshift." + REGION + ".amazonaws.com",
                through.path("Condition").path("StringEquals").path("kms:ViaService").asString());
        JsonNode account = statements.get(1);
        assertEquals("Allow direct access to key metadata to the account", account.path("Sid").asString());
        assertEquals("arn:aws:iam::" + OWNER + ":root", account.path("Principal").path("AWS").asString());
        assertEquals(List.of("kms:Describe*", "kms:Get*", "kms:List*", "kms:RevokeGrant"),
                account.path("Action").valueStream().map(JsonNode::asString).toList());
        assertTrue(account.path("Condition").isMissingNode());
        assertEquals(fresh.findKeyPolicy(managed).orElseThrow(),
                fresh.getKeyPolicy(managed, REGION).get("Policy"));
        // Another account's reserved alias names that account's own AWS managed key, there though no request of it
        // read KMS before, kept in that account, and admitting that account's principals, not this one's.
        String others = fresh.findKeyArnOfAccount("alias/aws/redshift", CALLER, REGION).orElseThrow();
        assertNotEquals(managed, others);
        assertThat(others, containsString(":" + CALLER + ":key/"));
        assertTrue(fresh.isAwsManagedKey(others));
        assertEquals(List.of(true, false, false), List.of(fresh.isAwsManagedKeyOf(managed, "redshift", OWNER),
                fresh.isAwsManagedKeyOf(managed, "rds", OWNER), fresh.isAwsManagedKeyOf(others, "redshift", OWNER)));
        assertTrue(AccountAwareStorageBackend.getInAccount(keys, CALLER,
                REGION + "::" + others.substring(others.indexOf(":key/") + ":key/".length())).isPresent());
        JsonNode othersThrough = JacksonConfig.jsonMapper().readTree(fresh.findKeyPolicy(others).orElseThrow())
                .path("Statement").get(0);
        assertEquals(CALLER, othersThrough.path("Condition").path("StringEquals").path("kms:CallerAccount").asString());
        assertEquals(Optional.of(others), fresh.findKeyArnOfAccount("alias/aws/redshift", CALLER, REGION));
    }

    /**
     * The policy of an AWS managed key in another partition's Region names its account and its service's endpoint in
     * that partition, the one the key's ARN is minted in, whatever the partition of the deployment's default Region.
     */
    @Test
    void anAwsManagedKeysPolicyNamesItsAccountAndItsServiceInTheKeysPartition() {
        KmsService fresh = new KmsService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new RegionResolver(REGION, OWNER));
        JsonNode statements = JacksonConfig.jsonMapper()
                .readTree(fresh.awsManagedKeyPolicy("alias/aws/ebs", OWNER, "cn-north-1")).path("Statement");

        assertEquals("ec2.cn-north-1.amazonaws.com.cn",
                statements.get(0).path("Condition").path("StringEquals").path("kms:ViaService").asString());
        assertEquals("arn:aws-cn:iam::" + OWNER + ":root", statements.get(1).path("Principal").path("AWS").asString());
    }

    /**
     * An AWS managed key of a service the guide's table of ViaService names does not list, {@code alias/aws/acm}, has
     * the statement on the account alone: the account reads its metadata, and nothing uses it, as no request a
     * service forwards names a ViaService name its policy gives.
     */
    @Test
    void anAwsManagedKeyOfAServiceWithNoViaServiceNameHasTheStatementOnTheAccountAlone() {
        AccountAwareStorageBackend<KmsKey> keys = new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, OWNER);
        AccountAwareStorageBackend<KmsAlias> aliases = new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null,
                OWNER);
        KmsService fresh = new KmsService(keys, aliases, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, OWNER));
        KmsStoredResourceArns stored = new KmsStoredResourceArns(fresh, new RegionResolver(REGION, OWNER));
        String managed = stored.find("key", List.of("arn:aws:kms:" + REGION + ":" + OWNER + ":alias/aws/acm"),
                REGION).orElseThrow();
        JsonNode statements = JacksonConfig.jsonMapper().readTree(fresh.findKeyPolicy(managed).orElseThrow())
                .path("Statement");
        assertEquals(1, statements.size());
        assertEquals("arn:aws:iam::" + OWNER + ":root", statements.get(0).path("Principal").path("AWS").asString());
        assertEquals(List.of("kms:Describe*", "kms:Get*", "kms:List*", "kms:RevokeGrant"),
                statements.get(0).path("Action").valueStream().map(JsonNode::asString).toList());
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

    /** Every request of a service with such a key asks for its policy, so it is written once for each account and Region. */
    @Test
    void anAwsManagedKeysPolicyIsWrittenOnceForEachAccountAndRegion() {
        KmsService fresh = new KmsService(new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, OWNER),
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, OWNER), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new RegionResolver(REGION, OWNER));
        String policy = fresh.awsManagedKeyPolicy("alias/aws/dynamodb", OWNER, REGION);

        assertSame(policy, fresh.awsManagedKeyPolicy("alias/aws/dynamodb", OWNER, REGION));
        assertNotEquals(policy, fresh.awsManagedKeyPolicy("alias/aws/s3", OWNER, REGION));
        assertNotEquals(policy, fresh.awsManagedKeyPolicy("alias/aws/dynamodb", "999988887777", REGION));
        assertNotEquals(policy, fresh.awsManagedKeyPolicy("alias/aws/dynamodb", OWNER, "ap-south-1"));
    }

    /**
     * The key S3 uses for an account holds the policy AWS writes for it: S3 may use it for the account's principals
     * but is given no {@code kms:CreateGrant}, and the account may read the key and its grants and revoke them, and
     * nothing else. The key's own policy and the one IAM judges it by are that one.
     */
    @Test
    void theS3ManagedKeyGivesItsAccountItsMetadataAloneAndS3NoGrant() {
        KmsService fresh = new KmsService(new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, OWNER),
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, OWNER), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new RegionResolver(REGION, OWNER));
        KmsStoredResourceArns stored = new KmsStoredResourceArns(fresh, new RegionResolver(REGION, OWNER));
        String managed = stored.find("key", List.of("arn:aws:kms:" + REGION + ":" + OWNER + ":alias/aws/s3"), REGION)
                .orElseThrow();
        String policy = fresh.awsManagedKeyPolicy("alias/aws/s3", OWNER, REGION);
        JsonNode statements = JacksonConfig.jsonMapper().readTree(policy).path("Statement");

        assertEquals(2, statements.size());
        JsonNode through = statements.get(0);
        assertEquals("*", through.path("Principal").path("AWS").asString());
        assertEquals(List.of("kms:Encrypt", "kms:Decrypt", "kms:ReEncrypt*", "kms:GenerateDataKey*", "kms:DescribeKey"),
                through.path("Action").valueStream().map(JsonNode::asString).toList());
        assertEquals(OWNER, through.path("Condition").path("StringEquals").path("kms:CallerAccount").asString());
        assertEquals("s3." + REGION + ".amazonaws.com",
                through.path("Condition").path("StringEquals").path("kms:ViaService").asString());
        JsonNode account = statements.get(1);
        assertEquals("Allow direct access to key metadata to the account", account.path("Sid").asString());
        assertEquals("arn:aws:iam::" + OWNER + ":root", account.path("Principal").path("AWS").asString());
        assertEquals(List.of("kms:Describe*", "kms:Get*", "kms:List*", "kms:RevokeGrant"),
                account.path("Action").valueStream().map(JsonNode::asString).toList());
        assertEquals(policy, fresh.findKeyPolicy(managed).orElseThrow());
        assertEquals(policy, fresh.findKeyPolicyMaterial(managed).orElseThrow().policy());
    }

    /** The aws/s3 key of another partition's Region names its account and S3's endpoint in that partition. */
    @Test
    void theS3ManagedKeysPolicyNamesItsAccountAndS3InTheKeysPartition() {
        KmsService fresh = new KmsService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new RegionResolver(REGION, OWNER));
        JsonNode statements = JacksonConfig.jsonMapper()
                .readTree(fresh.awsManagedKeyPolicy("alias/aws/s3", OWNER, "cn-north-1")).path("Statement");

        assertEquals("s3.cn-north-1.amazonaws.com.cn",
                statements.get(0).path("Condition").path("StringEquals").path("kms:ViaService").asString());
        assertEquals("arn:aws-cn:iam::" + OWNER + ":root", statements.get(1).path("Principal").path("AWS").asString());
    }
}
