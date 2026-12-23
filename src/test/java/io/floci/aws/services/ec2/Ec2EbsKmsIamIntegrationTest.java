package io.floci.aws.services.ec2;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.CreateVolumeRequest;
import software.amazon.awssdk.services.ec2.model.CreateVolumeResponse;
import software.amazon.awssdk.services.ec2.model.DefaultTargetCapacityType;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.FleetType;
import software.amazon.awssdk.services.ec2.model.Image;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.ec2.model.MarketType;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.RunInstancesRequest;
import software.amazon.awssdk.services.ec2.model.Snapshot;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.Volume;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.GrantOperation;
import software.amazon.awssdk.services.kms.model.KeySpec;
import software.amazon.awssdk.services.kms.model.KeyUsageType;

import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Whoever makes, attaches or copies an encrypted volume needs AWS KMS permissions on its key: "You must grant users
 * permission to call the following actions in order to use EBS encryption". A Spot Instance's are the Spot
 * service-linked role's. Each request has {@code kms:ViaService} {@code ec2.<Region>.amazonaws.com}, and the ID of the
 * volume, or of a copied snapshot, as its encryption context.
 *
 * <p>AWS checks a key after answering, so what is refused fails later: a volume that no longer exists, an instance that
 * is terminated, a copy whose status message says "Given key ID is not accessible".
 *
 * <p>Runs in its own Region, since encryption by default holds for a Region.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2EbsKmsIamIntegrationTest {

    private static final Region REGION = Region.EU_WEST_3;
    private static final Region ELSEWHERE = Region.EU_NORTH_1;
    private static final String ZONE = "eu-west-3a";
    /** Given so that the SDK does not presign a copy itself, which it cannot for a local endpoint. */
    private static final String PRESIGNED = "https://ec2.eu-west-3.amazonaws.com/";
    private static final String ACCOUNT = "000000000000";
    private static final String IMAGE = "ami-12345678";
    private static final String DATA_KEY = "kms:GenerateDataKeyWithoutPlaintext";
    private static final String EC2 = "{\"Effect\":\"Allow\",\"Action\":\"ec2:*\",\"Resource\":\"*\"}";
    private static final String ALLOWED = policy(EC2, allowed("kms:*", "*"));
    private static final String VIA = "\"kms:ViaService\":\"ec2.eu-west-3.amazonaws.com\","
            + "\"aws:CalledViaLast\":\"ec2.amazonaws.com\"";
    private static final String CONTEXT = "\"kms:EncryptionContext:aws:ebs:id\":";
    private static final String SPOT_ROLE = "arn:aws:iam::" + ACCOUNT
            + ":role/aws-service-role/spot.amazonaws.com/AWSServiceRoleForEC2Spot";

    /** The account holding a key that another account's volume names. */
    private static final String OWNER = "000000004815";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    IamService iam;

    /** "For each volume, Amazon EBS asks AWS KMS to generate a unique data key encrypted under the KMS key". */
    @Test
    void anEmptyVolumeNeedsADataKeyOfItsKey() throws Exception {
        String key = key();
        for (String policy : List.of(policy(EC2), denied(DATA_KEY, key))) {
            asUser(policy, user -> assertRefused(user, empty(key)));
        }
        asUser(policy(EC2, allowed(DATA_KEY, key)), user -> assertEquals(key, made(user, empty(key)).kmsKeyId()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"kms:CreateGrant", DATA_KEY, "kms:Decrypt"})
    void aVolumeEncryptedFromAnUnencryptedSnapshotNeedsEachRequestEc2Sends(String action) throws Exception {
        String key = key();
        String snapshot = snapshot(null);
        asUser(denied(action, key), user -> assertRefused(user, from(snapshot, key)));
        asUser(ALLOWED, user -> assertEquals(key, made(user, from(snapshot, key)).kmsKeyId()));
        // One left unencrypted has no key to use.
        asUser(policy(EC2), user -> made(user, from(snapshot, null)));
    }

    /** AWS doesn't say who that grant is for or what it is constrained to, so a policy limiting either refuses it. */
    @Test
    void aPolicyLimitingWhoAGrantIsForRefusesAVolumeEncryptedFromAnUnencryptedSnapshot() throws Exception {
        String key = key();
        String snapshot = snapshot(null);
        String someone = "\"arn:aws:iam::" + ACCOUNT + ":role/someone\"";
        for (String limited : List.of("\"kms:GranteePrincipal\":" + someone, "\"kms:RetiringPrincipal\":" + someone,
                CONTEXT + "\"vol-1\"")) {
            String denied = conditioned("kms:CreateGrant", key, "\"StringEquals\":{" + limited + "}")
                    .replace("\"Allow\"", "\"Deny\"");
            asUser(policy(EC2, allowed("kms:*", "*"), denied), user -> {
                assertRefused(user, from(snapshot, key));
                made(user, empty(key));
            });
            asUser(policy(EC2, allowed(DATA_KEY, key), allowed("kms:Decrypt", key), conditioned("kms:CreateGrant", key,
                    "\"StringNotEquals\":{" + limited + "}")), user -> assertRefused(user, from(snapshot, key)));
        }
    }

    /**
     * "If you do not specify a KMS key, the volume is encrypted using the same KMS key as the source snapshot", whose
     * data key is decrypted whichever key the volume takes.
     */
    @Test
    void aVolumeFromAnEncryptedSnapshotNeedsTheSnapshotsKeyAndItsOwn() throws Exception {
        String key = key();
        String other = key();
        String snapshot = snapshot(key);
        asUser(ALLOWED, user -> {
            assertEquals(key, made(user, from(snapshot, null)).kmsKeyId());
            assertEquals(other, made(user, from(snapshot, other)).kmsKeyId());
        });
        asUser(denied("kms:Decrypt", key), user -> {
            assertRefused(user, from(snapshot, null));
            assertRefused(user, from(snapshot, other));
        });
        asUser(denied(DATA_KEY, key), user -> {
            assertRefused(user, from(snapshot, null));
            made(user, from(snapshot, other));
        });
        asUser(denied(DATA_KEY, other), user -> assertRefused(user, from(snapshot, other)));
        asUser(denied("kms:*", other), user -> made(user, from(snapshot, null)));
    }

    @Test
    void theRequestsNameTheVolumeAndAmazonEc2() throws Exception {
        String key = key();
        Volume source = asAdmin(admin -> made(admin, empty(key)));
        String snapshot = snapshotOf(source.volumeId());
        String another = snapshot(key);
        asUser(policy(EC2, allowed(DATA_KEY, key, VIA), allowed("kms:Decrypt", key, VIA + "," + CONTEXT + "\""
                + source.volumeId() + "\"")), user -> {
            made(user, from(snapshot, null));
            assertRefused(user, from(another, null));
        });
        asUser(policy(EC2, like(DATA_KEY, key, CONTEXT + "\"vol-*\"")), user -> made(user, empty(key)));
        asUser(policy(EC2, like(DATA_KEY, key, CONTEXT + "\"snap-*\"")), user -> assertRefused(user, empty(key)));
        asUser(policy(EC2, allowed(DATA_KEY, key, "\"kms:ViaService\":\"rds.eu-west-3.amazonaws.com\"")), user ->
                assertRefused(user, empty(key)));
    }

    /**
     * "When you attach the encrypted volume to an instance, Amazon EC2 sends a CreateGrant request to AWS KMS", and "the
     * key grant is issued to the assumed-role session specific to that instance".
     */
    @Test
    void attachingAVolumeNeedsAGrantForItsInstance() throws Exception {
        String key = key();
        String volume = asAdmin(admin -> made(admin, empty(key)).volumeId());
        String instance = asAdmin(admin -> launched(admin, run -> { }).instanceId());
        String other = asAdmin(admin -> launched(admin, run -> { }).instanceId());
        for (String policy : List.of(policy(EC2), denied("kms:CreateGrant", key))) {
            asUser(policy, user -> assertCode("CustomerKeyHasBeenRevoked", () -> attach(user, volume, instance)));
        }
        assertEquals("available", asAdmin(admin -> volume(admin, volume).stateAsString()));
        asUser(policy(EC2, "{\"Effect\":\"Allow\",\"Action\":\"kms:CreateGrant\",\"Resource\":\"" + key
                + "\",\"Condition\":{\"Bool\":{\"kms:GrantIsForAWSResource\":\"true\"},\"StringEquals\":{" + VIA
                + ",\"kms:GrantConstraintType\":\"EncryptionContextSubset\",\"kms:GranteePrincipal\":\"arn:aws:sts::"
                + ACCOUNT + ":assumed-role/aws:ec2-infrastructure/" + instance + "\"}}}"), user -> {
            assertCode("CustomerKeyHasBeenRevoked", () -> attach(user, volume, other));
            attach(user, volume, instance);
        });
        assertEquals("in-use", asAdmin(admin -> volume(admin, volume).stateAsString()));
        // A volume that was never made can't be attached, and one with no key needs no grant.
        asUser(policy(EC2), user -> {
            String failed = assertRefused(user, empty(key));
            assertCode("InvalidVolume.NotFound", () -> attach(user, failed, instance));
            attach(user, made(user, r -> r.availabilityZone(ZONE).size(1)).volumeId(), other);
        });
    }

    /** A launch makes and attaches its volumes, so it "goes from the pending state to the terminated state". */
    @Test
    void aLaunchNeedsTheKeysOfItsVolumes() throws Exception {
        String key = key();
        String snapshot = snapshot(key);
        String image = image(snapshot);
        for (String policy : List.of(policy(EC2), denied(DATA_KEY, key), denied("kms:CreateGrant", key))) {
            asUser(policy, user -> {
                assertLaunchRefused(user, encryptedBy(key));
                assertLaunchRefused(user, run -> run.imageId(image));
            });
        }
        asUser(denied("kms:Decrypt", key), user -> {
            // An empty volume's data key is decrypted by the instance's own role, through the grant.
            launched(user, encryptedBy(key));
            assertLaunchRefused(user, run -> run.imageId(image));
        });
        asUser(policy(EC2, allowed(DATA_KEY, key, VIA), allowed("kms:CreateGrant", key, VIA),
                allowed("kms:Decrypt", key, VIA)), user -> {
            Instance fromImage = launched(user, run -> run.imageId(image));
            assertEquals(List.of(key), volumesOf(user, fromImage).stream().map(Volume::kmsKeyId).toList());
            launched(user, encryptedBy(key));
        });
        // With no encrypted volume there is no key to use.
        asUser(policy(EC2), user -> launched(user, run -> { }));
    }

    /** One instance refused its key leaves a request's answer and the others' volumes as they are. */
    @Test
    void aRefusedLaunchEndsEveryInstanceOfItsRequest() throws Exception {
        String key = key();
        asUser(policy(EC2), user -> {
            List<Instance> answered = user.runInstances(r -> encryptedBy(key).accept(r.imageId(IMAGE)
                    .instanceType(InstanceType.T3_MICRO).minCount(2).maxCount(2))).instances();
            assertEquals(List.of("pending", "pending"), answered.stream().map(i -> i.state().nameAsString()).toList());
            answered.forEach(instance -> assertEnded(user, instance.instanceId()));
        });
    }

    /**
     * "You must grant the AWSServiceRoleForEC2Spot role permission to use the customer managed key so that Amazon EC2 can
     * launch Spot Instances on your behalf", in the key's policy or by a grant.
     */
    @Test
    void aSpotInstanceNeedsItsKeyAsTheSpotRole() throws Exception {
        String key = key();
        String image = image(snapshot(key));
        Consumer<RunInstancesRequest.Builder> spot = run -> run.imageId(image)
                .instanceMarketOptions(m -> m.marketType(MarketType.SPOT));
        asUser(ALLOWED, user -> {
            assertLaunchRefused(user, spot);
            assertEnded(user, user.requestSpotInstances(r -> r.instanceCount(1).launchSpecification(l -> l.imageId(image)
                    .instanceType(InstanceType.T3_MICRO))).spotInstanceRequests().getFirst().instanceId());
            launched(user, run -> run.imageId(image));
        });
        String grant = kms(kms -> kms.createGrant(r -> r.keyId(key).granteePrincipal(SPOT_ROLE).operations(
                GrantOperation.DECRYPT, GrantOperation.GENERATE_DATA_KEY_WITHOUT_PLAINTEXT, GrantOperation.CREATE_GRANT))
                .grantId());
        asUser(policy(EC2), user -> launched(user, spot));
        kms(kms -> kms.revokeGrant(r -> r.keyId(key).grantId(grant)));
        asUser(ALLOWED, user -> assertLaunchRefused(user, spot));
        kms(kms -> kms.putKeyPolicy(r -> r.keyId(key).policy(policy(accountsMayUse(ACCOUNT),
                "{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"" + SPOT_ROLE
                        + "\"},\"Action\":\"kms:*\",\"Resource\":\"*\"}"))));
        asUser(policy(EC2), user -> launched(user, spot));
    }

    /** The attachment's grant lets the instance "decrypt the data key", and a grant can't give what it doesn't have. */
    @Test
    void aSpotRoleWhoseGrantCannotDecryptAttachesNoEncryptedVolume() throws Exception {
        String key = key();
        Consumer<RunInstancesRequest.Builder> spot = encryptedBy(key)
                .andThen(run -> run.instanceMarketOptions(m -> m.marketType(MarketType.SPOT)));
        kms(kms -> kms.createGrant(r -> r.keyId(key).granteePrincipal(SPOT_ROLE).operations(
                GrantOperation.GENERATE_DATA_KEY_WITHOUT_PLAINTEXT, GrantOperation.CREATE_GRANT)));
        asUser(ALLOWED, user -> assertLaunchRefused(user, spot));
        kms(kms -> kms.createGrant(r -> r.keyId(key).granteePrincipal(SPOT_ROLE).operations(GrantOperation.DECRYPT,
                GrantOperation.GENERATE_DATA_KEY_WITHOUT_PLAINTEXT, GrantOperation.CREATE_GRANT)));
        asUser(ALLOWED, user -> launched(user, spot));
    }

    /** "An instant EC2 Fleet does not require this role", so its instances launch with its caller's permissions. */
    @Test
    void anInstantFleetsInstancesNeedTheirKeyAsItsCaller() throws Exception {
        String key = key();
        String template = asAdmin(admin -> admin.createLaunchTemplate(r -> r.launchTemplateName("ebs-kms-"
                + UUID.randomUUID()).launchTemplateData(d -> d.imageId(IMAGE).instanceType(InstanceType.T3_MICRO)
                .blockDeviceMappings(b -> b.deviceName("/dev/sdf").ebs(e -> e.volumeSize(1).encrypted(true)
                        .kmsKeyId(key))))).launchTemplate().launchTemplateId());
        cleanup.register(() -> asAdmin(admin -> admin.deleteLaunchTemplate(r -> r.launchTemplateId(template))));
        asUser(denied(DATA_KEY, key), user -> assertEnded(user, fleet(user, template)));
        asUser(ALLOWED, user -> {
            String instance = fleet(user, template);
            endAtEnd(instance);
            assertNotEquals("terminated", instance(user, instance).state().nameAsString());
        });
    }

    /** "The operation fails silently and the snapshot copy receives the "Given key ID is not accessible" status". */
    @Test
    void copyingASnapshotNeedsItsKeyAndTheCopys() throws Exception {
        String key = key();
        String other = key();
        String snapshot = snapshot(key);
        String instance = asAdmin(admin -> launched(admin, r -> { }).instanceId());
        for (String policy : List.of(policy(EC2), denied("kms:Decrypt", key), denied(DATA_KEY, other))) {
            asUser(policy, user -> {
                Snapshot copy = copied(user, snapshot, other);
                assertEquals("error", copy.stateAsString());
                assertEquals("Given key ID is not accessible", copy.stateMessage());
                assertCode("IncorrectState", () -> user.createVolume(r -> from(copy.snapshotId(), null).accept(r)));
                // Nor can what failed be used otherwise, which would leave the refused key unchecked.
                assertCode("IncorrectState", () -> copied(user, copy.snapshotId(), other));
                assertCode("IncorrectState", () -> user.registerImage(r -> r.name("ebs-kms-" + UUID.randomUUID())
                        .rootDeviceName("/dev/xvda").blockDeviceMappings(b -> b.deviceName("/dev/xvda")
                                .ebs(e -> e.snapshotId(copy.snapshotId())))));
                assertCode("IncorrectState", () -> user.createReplaceRootVolumeTask(r -> r.instanceId(instance)
                        .snapshotId(copy.snapshotId())));
            });
        }
        String[] made = new String[1];
        asUser(ALLOWED, user -> {
            Snapshot copy = copied(user, snapshot, other);
            assertEquals("completed", copy.stateAsString());
            assertEquals(other, copy.kmsKeyId());
            made[0] = copy.snapshotId();
            // One naming no key takes the AWS managed key.
            assertEquals(managedKey(), copied(user, snapshot, null).kmsKeyId());
        });
        // "For encrypted snapshots created with ... CopySnapshot ..., Amazon EBS uses the snapshot ID".
        asUser(policy(EC2, allowed(DATA_KEY, other), allowed("kms:Decrypt", other, CONTEXT + "\"" + made[0] + "\"")),
                user -> made(user, from(made[0], null)));
    }

    /** An image copied to another Region has its snapshots encrypted with that Region's default key. */
    @Test
    void copyingAnImageElsewhereNeedsTheKeysOfItsSnapshots() throws Exception {
        String key = key();
        String image = image(snapshot(key));
        String instance = asAdmin(ELSEWHERE, admin -> run(admin, r -> r.placement(p -> p.availabilityZone("eu-north-1a")),
                "elsewhere").instanceId());
        cleanup.register(() -> asAdmin(ELSEWHERE, admin -> admin.terminateInstances(r -> r.instanceIds(instance))));
        // Describing a launched instance is what shows it running.
        assertEquals("running", asAdmin(ELSEWHERE, admin -> instance(admin, instance)).state().nameAsString());
        for (String policy : List.of(denied("kms:Decrypt", key), ALLOWED)) {
            boolean refused = !policy.equals(ALLOWED);
            asUser(policy, ELSEWHERE, user -> {
                String copy = user.copyImage(r -> r.name("ebs-kms-" + UUID.randomUUID()).sourceImageId(image)
                        .sourceRegion(REGION.id())).imageId();
                Image made = user.describeImages(r -> r.imageIds(copy)).images().getFirst();
                String snapshotId = made.blockDeviceMappings().getFirst().ebs().snapshotId();
                cleanup.register(() -> asAdmin(ELSEWHERE, admin -> {
                    admin.deregisterImage(r -> r.imageId(copy));
                    return admin.deleteSnapshot(r -> r.snapshotId(snapshotId));
                }));
                Snapshot snapshot = user.describeSnapshots(r -> r.snapshotIds(snapshotId)).snapshots().getFirst();
                assertEquals(refused ? "failed" : "available", made.stateAsString());
                assertEquals(refused ? "error" : "completed", snapshot.stateAsString());
                assertEquals(ELSEWHERE.id(), snapshot.kmsKeyId().split(":")[3]);
                if (refused) {
                    assertCode("InvalidAMIID.Unavailable", () -> user.copyImage(r -> r.name("ebs-kms-"
                            + UUID.randomUUID()).sourceImageId(copy).sourceRegion(ELSEWHERE.id())));
                    assertCode("InvalidAMIID.Unavailable", () -> user.runInstances(r -> r.imageId(copy)
                            .instanceType(InstanceType.T3_MICRO).minCount(1).maxCount(1)));
                    assertCode("InvalidAMIID.Unavailable", () -> user.createReplaceRootVolumeTask(r -> r
                            .instanceId(instance).imageId(copy)));
                }
            });
        }
    }

    /** With encryption by default on, what names no key takes the Region's, a snapshot's key notwithstanding. */
    @Test
    void theRegionsDefaultKeyNeedsTheSamePermissions() throws Exception {
        String key = key();
        String byDefault = key();
        String snapshot = snapshot(key);
        asAdmin(admin -> {
            admin.modifyEbsDefaultKmsKeyId(r -> r.kmsKeyId(byDefault));
            return admin.enableEbsEncryptionByDefault(r -> { });
        });
        cleanup.register(() -> asAdmin(admin -> {
            admin.disableEbsEncryptionByDefault(r -> { });
            return admin.resetEbsDefaultKmsKeyId(r -> { });
        }));
        asUser(denied(DATA_KEY, byDefault), user -> {
            assertRefused(user, r -> r.availabilityZone(ZONE).size(1));
            assertRefused(user, from(snapshot, null));
            assertLaunchRefused(user, run -> { });
        });
        asUser(denied(DATA_KEY, key), user -> {
            assertEquals(byDefault, made(user, r -> r.availabilityZone(ZONE).size(1)).kmsKeyId());
            assertEquals(byDefault, made(user, from(snapshot, null)).kmsKeyId());
            assertEquals(byDefault, copied(user, snapshot, null).kmsKeyId());
        });
    }

    @Test
    void anAliasIsKeptAsTheKeyItNames() throws Exception {
        String key = key();
        String later = key();
        String alias = "alias/" + UUID.randomUUID();
        kms(kms -> kms.createAlias(r -> r.aliasName(alias).targetKeyId(key)));
        asUser(denied(DATA_KEY, key), user -> assertRefused(user, empty(alias)));
        String volume = asAdmin(admin -> made(admin, empty(alias)).volumeId());
        String instance = asAdmin(admin -> launched(admin, run -> { }).instanceId());
        kms(kms -> kms.updateAlias(r -> r.aliasName(alias).targetKeyId(later)));
        asUser(denied("kms:CreateGrant", key), user -> assertCode("CustomerKeyHasBeenRevoked",
                () -> attach(user, volume, instance)));
        asUser(denied("kms:CreateGrant", later), user -> attach(user, volume, instance));
    }

    /** A key in another account needs its own policy to allow the caller's account as well as the caller's policies. */
    @Test
    void anotherAccountsKeyNeedsItsPolicyToAllowTheCaller() throws Exception {
        AccessKey owner = SignedIamUsers.createUser(iam, cleanup, OWNER,
                "ebs-kms-owner-" + UUID.randomUUID().toString().substring(0, 8), "p", ALLOWED);
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), owner.getAccessKeyId(),
                owner.getSecretAccessKey(), REGION, endpoint)) {
            String key = kms.createKey(r -> r.policy(policy(accountsMayUse(OWNER)))).keyMetadata().arn();
            asUser(ALLOWED, user -> {
                assertRefused(user, empty(key));
                assertLaunchRefused(user, encryptedBy(key));
            });
            kms.putKeyPolicy(r -> r.keyId(key).policy(policy(accountsMayUse(OWNER, ACCOUNT))));
            asUser(policy(EC2), user -> assertRefused(user, empty(key)));
            asUser(ALLOWED, user -> {
                assertEquals(key, made(user, empty(key)).kmsKeyId());
                launched(user, encryptedBy(key));
            });
        }
    }

    /** The AWS managed key's policy allows "all principals in the account that are authorized to use" EBS. */
    @Test
    void theAwsManagedKeyNeedsNoPolicyAndADenyOnItHolds() throws Exception {
        asUser(policy(EC2), user -> {
            assertEquals(managedKey(), made(user, empty(null)).kmsKeyId());
            launched(user, encryptedBy(null));
        });
        asUser(denied(DATA_KEY, "*"), user -> {
            assertRefused(user, empty(null));
            assertLaunchRefused(user, encryptedBy(null));
        });
    }

    // Catches: a volume left in error where AWS withdraws it, and a client token kept for a volume that isn't there.
    /** "When the KMS key is not usable [...] the volume creation or volume attachment fails." */
    @Test
    void anUnusableKeyFailsAVolumesCreationAndAttachment() throws Exception {
        String key = key();
        String volume = asAdmin(admin -> made(admin, empty(key)).volumeId());
        String snapshot = snapshot(key);
        String instance = asAdmin(admin -> launched(admin, run -> { }).instanceId());
        String asymmetric = kms(kms -> kms.createKey(r -> r.keySpec(KeySpec.RSA_2048)
                .keyUsage(KeyUsageType.ENCRYPT_DECRYPT)).keyMetadata().arn());
        asUser(ALLOWED, user -> {
            String token = UUID.randomUUID().toString();
            kms(kms -> kms.disableKey(r -> r.keyId(key)));
            assertRefused(user, empty(key).andThen(r -> r.clientToken(token)));
            assertRefused(user, from(snapshot, null));
            assertLaunchRefused(user, encryptedBy(key));
            assertCode("CustomerKeyHasBeenRevoked", () -> attach(user, volume, instance));
            for (String unusable : List.of(asymmetric, "alias/" + UUID.randomUUID(),
                    key.substring(0, key.lastIndexOf('/') + 1) + UUID.randomUUID())) {
                assertRefused(user, empty(unusable));
            }
            String elsewhere = kmsKey(ELSEWHERE);
            assertRefused(user, empty(elsewhere));

            kms(kms -> kms.enableKey(r -> r.keyId(key)));
            made(user, empty(key).andThen(r -> r.clientToken(token)));
            attach(user, volume, instance);

            kms(kms -> kms.scheduleKeyDeletion(r -> r.keyId(key).pendingWindowInDays(7)));
            assertRefused(user, empty(key));
        });
    }

    /** A stack operation's caller is checked for none of its resources' requests, only the key for being usable. */
    @Test
    void aStacksInstanceNeedsAUsableKeyAlone() throws Exception {
        String key = key();
        String stack = "ebs-kms-" + UUID.randomUUID();
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", REGION, endpoint)) {
            cfn.createStack(r -> r.stackName(stack).templateBody("""
                    {"Resources":{"Instance":{"Type":"AWS::EC2::Instance","Properties":{"ImageId":"%s",
                    "InstanceType":"t3.micro","BlockDeviceMappings":[{"DeviceName":"/dev/sdf",
                    "Ebs":{"VolumeSize":1,"Encrypted":true,"KmsKeyId":"%s"}}]}}}}
                    """.formatted(IMAGE, key)));
            cleanup.register(() -> deleteStack(stack));
            cfn.waiter().waitUntilStackCreateComplete(r -> r.stackName(stack));
            String instance = cfn.describeStackResources(r -> r.stackName(stack)).stackResources().getFirst()
                    .physicalResourceId();
            asAdmin(admin -> {
                assertEquals(List.of(key), volumesOf(admin, instance(admin, instance)).stream()
                        .map(Volume::kmsKeyId).filter(key::equals).toList());
                return null;
            });
        }
    }

    private void deleteStack(String stack) {
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", REGION, endpoint)) {
            cfn.deleteStack(r -> r.stackName(stack));
        }
    }

    /** An encrypted empty volume, of the Region's default key for null. */
    private static Consumer<CreateVolumeRequest.Builder> empty(String key) {
        return r -> r.availabilityZone(ZONE).size(1).encrypted(true).kmsKeyId(key);
    }

    /** A volume from {@code snapshot}, encrypted with {@code key} if one is given. */
    private static Consumer<CreateVolumeRequest.Builder> from(String snapshot, String key) {
        return r -> r.availabilityZone(ZONE).snapshotId(snapshot).encrypted(key == null ? null : true).kmsKeyId(key);
    }

    private static Consumer<RunInstancesRequest.Builder> encryptedBy(String key) {
        return run -> run.blockDeviceMappings(b -> b.deviceName("/dev/sdf")
                .ebs(e -> e.volumeSize(1).encrypted(true).kmsKeyId(key)));
    }

    private Volume made(Ec2Client user, Consumer<CreateVolumeRequest.Builder> request) {
        String id = user.createVolume(request).volumeId();
        cleanup.register(() -> asAdmin(admin -> admin.deleteVolume(r -> r.volumeId(id))));
        Volume volume = volume(user, id);
        assertEquals("available", volume.stateAsString());
        return volume;
    }

    /** Asserts that the volume is answered as any other, then does not exist; gives its ID. */
    private String assertRefused(Ec2Client user, Consumer<CreateVolumeRequest.Builder> request) {
        CreateVolumeResponse answer = user.createVolume(request);
        assertEquals("creating", answer.stateAsString());
        assertCode("InvalidVolume.NotFound", () -> volume(user, answer.volumeId()));
        return answer.volumeId();
    }

    private static Volume volume(Ec2Client user, String id) {
        return user.describeVolumes(r -> r.volumeIds(id)).volumes().getFirst();
    }

    private void attach(Ec2Client user, String volume, String instance) {
        user.attachVolume(r -> r.volumeId(volume).instanceId(instance).device("/dev/sdh"));
        cleanup.register(() -> asAdmin(admin -> admin.detachVolume(r -> r.volumeId(volume))));
    }

    private static void assertCode(String code, Executable call) {
        assertEquals(code, assertThrows(Ec2Exception.class, call).awsErrorDetails().errorCode());
    }

    private Instance launched(Ec2Client user, Consumer<RunInstancesRequest.Builder> with) {
        String id = run(user, with, "launched").instanceId();
        endAtEnd(id);
        Instance instance = instance(user, id);
        assertNotEquals("terminated", instance.state().nameAsString());
        return instance;
    }

    /** Asserts that the launch is answered as any other, then ends, having made no volume. */
    private static void assertLaunchRefused(Ec2Client user, Consumer<RunInstancesRequest.Builder> with) {
        String mark = "refused-" + UUID.randomUUID();
        Instance answered = run(user, with, mark);
        assertEquals("pending", answered.state().nameAsString());
        assertEnded(user, answered.instanceId());
        assertEquals(List.of(), user.describeVolumes(r -> r.filters(f -> f.name("tag:mark").values(mark))).volumes());
    }

    private static void assertEnded(Ec2Client user, String id) {
        Instance instance = instance(user, id);
        assertEquals("terminated", instance.state().nameAsString());
        assertEquals("Client.InternalError", instance.stateReason().code());
        assertEquals("Client.InternalError: Client error on launch", instance.stateReason().message());
        assertEquals(List.of(), instance.blockDeviceMappings());
    }

    private static Instance run(Ec2Client user, Consumer<RunInstancesRequest.Builder> with, String mark) {
        return user.runInstances(r -> with.accept(r.imageId(IMAGE).instanceType(InstanceType.T3_MICRO).minCount(1)
                .maxCount(1).placement(p -> p.availabilityZone(ZONE)).tagSpecifications(t -> t
                        .resourceType(ResourceType.VOLUME)
                        .tags(Tag.builder().key("mark").value(mark).build())))).instances().getFirst();
    }

    private static Instance instance(Ec2Client user, String id) {
        return user.describeInstances(r -> r.instanceIds(id)).reservations().getFirst().instances().getFirst();
    }

    private static List<Volume> volumesOf(Ec2Client user, Instance instance) {
        return user.describeVolumes(r -> r.filters(f -> f.name("attachment.instance-id").values(instance.instanceId())))
                .volumes();
    }

    private void endAtEnd(String instance) {
        cleanup.register(() -> asAdmin(admin -> admin.terminateInstances(r -> r.instanceIds(instance))));
    }

    private static String fleet(Ec2Client user, String template) {
        return user.createFleet(r -> r.type(FleetType.INSTANT)
                .targetCapacitySpecification(t -> t.totalTargetCapacity(1)
                        .defaultTargetCapacityType(DefaultTargetCapacityType.ON_DEMAND))
                .launchTemplateConfigs(c -> c.launchTemplateSpecification(s -> s.launchTemplateId(template)
                        .version("$Latest")))).instances().getFirst().instanceIds().getFirst();
    }

    /** A snapshot of an empty volume encrypted with {@code key}, or of an unencrypted one for null. */
    private String snapshot(String key) throws Exception {
        return snapshotOf(asAdmin(admin -> made(admin, key == null ? r -> r.availabilityZone(ZONE).size(1) : empty(key))
                .volumeId()));
    }

    private String snapshotOf(String volume) {
        String snapshot = asAdmin(admin -> admin.createSnapshot(r -> r.volumeId(volume)).snapshotId());
        cleanup.register(() -> asAdmin(admin -> admin.deleteSnapshot(r -> r.snapshotId(snapshot))));
        return snapshot;
    }

    private Snapshot copied(Ec2Client user, String snapshot, String key) {
        String copy = user.copySnapshot(r -> r.presignedUrl(PRESIGNED).sourceRegion(REGION.id())
                .sourceSnapshotId(snapshot).encrypted(true).kmsKeyId(key)).snapshotId();
        cleanup.register(() -> asAdmin(admin -> admin.deleteSnapshot(r -> r.snapshotId(copy))));
        return user.describeSnapshots(r -> r.snapshotIds(copy)).snapshots().getFirst();
    }

    /** An image whose root volume is made from {@code snapshot}. */
    private String image(String snapshot) {
        String image = asAdmin(admin -> admin.registerImage(r -> r.name("ebs-kms-" + UUID.randomUUID())
                .rootDeviceName("/dev/xvda").blockDeviceMappings(b -> b.deviceName("/dev/xvda")
                        .ebs(e -> e.snapshotId(snapshot)))).imageId());
        cleanup.register(() -> asAdmin(admin -> admin.deregisterImage(r -> r.imageId(image))));
        return image;
    }

    private static String policy(String... statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
    }

    private static String allowed(String action, String key) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"" + key + "\"}";
    }

    private static String allowed(String action, String key, String equal) {
        return conditioned(action, key, "\"StringEquals\":{" + equal + "}");
    }

    private static String like(String action, String key, String pattern) {
        return conditioned(action, key, "\"StringLike\":{" + pattern + "}");
    }

    private static String conditioned(String action, String key, String condition) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"" + key + "\",\"Condition\":{"
                + condition + "}}";
    }

    /** A policy allowing every EC2 and KMS action, and denying {@code action} on {@code key}. */
    private static String denied(String action, String key) {
        return policy(EC2, allowed("kms:*", "*"), "{\"Effect\":\"Deny\",\"Action\":\"" + action
                + "\",\"Resource\":\"" + key + "\"}");
    }

    /** A key policy statement leaving the key to the IAM policies of these accounts. */
    private static String accountsMayUse(String... accounts) {
        return "{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":[" + String.join(",", Arrays.stream(accounts)
                .map(account -> "\"arn:aws:iam::" + account + ":root\"").toList())
                + "]},\"Action\":\"kms:*\",\"Resource\":\"*\"}";
    }

    private void asUser(String policy, Consumer<Ec2Client> body) throws Exception {
        asUser(policy, REGION, body);
    }

    private void asUser(String policy, Region region, Consumer<Ec2Client> body) throws Exception {
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "ebs-kms-", "p", policy);
                Ec2Client client = AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(),
                        user.secretAccessKey(), region, endpoint)) {
            body.accept(client);
        }
    }

    private <T> T asAdmin(Function<Ec2Client, T> body) {
        return asAdmin(REGION, body);
    }

    private <T> T asAdmin(Region region, Function<Ec2Client, T> body) {
        try (Ec2Client admin = AwsTestClients.create(Ec2Client.builder(), "test", region, endpoint)) {
            return body.apply(admin);
        }
    }

    private <T> T kms(Function<KmsClient, T> body) {
        return kms(REGION, body);
    }

    private <T> T kms(Region region, Function<KmsClient, T> body) {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "test", region, endpoint)) {
            return body.apply(kms);
        }
    }

    private String key() {
        return kmsKey(REGION);
    }

    private String kmsKey(Region region) {
        return kms(region, kms -> kms.createKey(r -> r.policy(policy(accountsMayUse(ACCOUNT)))).keyMetadata().arn());
    }

    /** The ARN of the AWS managed key {@code alias/aws/ebs} of the test's Region. */
    private String managedKey() {
        return kms(kms -> kms.describeKey(r -> r.keyId("alias/aws/ebs")).keyMetadata().arn());
    }
}
