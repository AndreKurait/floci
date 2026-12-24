package io.floci.aws.services.route53;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KeySpec;
import software.amazon.awssdk.services.kms.model.KeyUsageType;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.ChangeAction;
import software.amazon.awssdk.services.route53.model.GetDnssecResponse;
import software.amazon.awssdk.services.route53.model.KeySigningKey;
import software.amazon.awssdk.services.route53.model.RRType;
import software.amazon.awssdk.services.route53.model.Route53Exception;
import software.amazon.awssdk.services.route53.model.VPCRegion;

import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The DNSSEC signing of a hosted zone through the AWS SDK. */
@QuarkusTest
class Route53DnssecIntegrationTest {

    private static final String ACCOUNT = "741686000120";
    private static final String MISSING = "arn:aws:kms:us-east-1:" + ACCOUNT + ":key/" + UUID.randomUUID();

    private final Route53Client route53 = AwsTestClients.create(Route53Client.builder(), ACCOUNT, Region.US_EAST_1);
    private final KmsClient kms = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1);

    @AfterEach
    void close() {
        route53.close();
        kms.close();
    }

    @Test
    void aZoneIsSignedOnceAKeyIsActiveAndHasTheRecordsOfItsKmsKey() {
        String zone = zone("signed.example.");
        assertEquals("NOT_SIGNING", signing(zone).status().serveSignature());
        assertEquals(List.of(), signing(zone).keySigningKeys());
        assertError("DNSSECNotFound", () -> enable(zone));

        String kmsKey = signingKey(kms);
        KeySigningKey created = createKey(zone, "first", kmsKey, "INACTIVE");
        byte[] publicKey = kms.getPublicKey(request -> request.keyId(kmsKey)).publicKey().asByteArray();
        String point = Base64.getEncoder().encodeToString(
                Arrays.copyOfRange(publicKey, publicKey.length - 64, publicKey.length));
        DnssecRecords records = DnssecRecords.of("signed.example.", point);
        assertEquals(kmsKey, created.kmsArn());
        assertEquals("257 3 13 " + point, created.dnskeyRecord());
        assertEquals(records.keyTag() + " 13 2 " + records.digest(), created.dsRecord());
        assertEquals("INACTIVE", created.status());
        assertNotNull(created.createdDate());
        assertEquals(created, signing(zone).keySigningKeys().getFirst());

        assertError("KeySigningKeyWithActiveStatusNotFound", () -> enable(zone));
        activate(zone, "first");
        assertEquals("ACTIVE", signing(zone).keySigningKeys().getFirst().status());
        enable(zone);
        assertEquals("SIGNING", signing(zone).status().serveSignature());
        assertError("KeySigningKeyInUse", () -> deactivate(zone, "first"));
        assertError("InvalidKeySigningKeyStatus", () -> deleteKey(zone, "first"));
        assertError("HostedZoneNotEmpty", () -> route53.deleteHostedZone(request -> request.id(zone)));

        kms.disableKey(request -> request.keyId(kmsKey));
        assertEquals("ACTION_NEEDED", signing(zone).status().serveSignature());
        assertEquals("ACTION_NEEDED", signing(zone).keySigningKeys().getFirst().status());
        assertNotNull(signing(zone).keySigningKeys().getFirst().statusMessage());
        kms.enableKey(request -> request.keyId(kmsKey));
        assertEquals("SIGNING", signing(zone).status().serveSignature());
        assertNull(signing(zone).keySigningKeys().getFirst().statusMessage());

        createKey(zone, "second", signingKey(kms), "ACTIVE");
        deactivate(zone, "first");
        deleteKey(zone, "first");
        assertEquals(List.of("second"), signing(zone).keySigningKeys().stream().map(KeySigningKey::name).toList());
        route53.disableHostedZoneDNSSEC(request -> request.hostedZoneId(zone));
        assertEquals("NOT_SIGNING", signing(zone).status().serveSignature());
        route53.deleteHostedZone(request -> request.id(zone));
        assertError("NoSuchHostedZone", () -> signing(zone));
    }

    @Test
    void aZoneTakesTwoKeysOfTheirOwnNamesAndKmsKeys() {
        String zone = zone("two.example.");
        String kmsKey = signingKey(kms);
        createKey(zone, "first", kmsKey, "INACTIVE");
        String other = signingKey(kms);
        assertError("KeySigningKeyAlreadyExists", () -> createKey(zone, "first", other, "INACTIVE"));
        assertError("KeySigningKeyAlreadyExists", () -> createKey(zone, "second", kmsKey, "INACTIVE"));
        createKey(zone, "second", other, "INACTIVE");
        assertError("TooManyKeySigningKeys", () -> createKey(zone, "third", signingKey(kms), "INACTIVE"));
        assertEquals(2, signing(zone).keySigningKeys().size());
    }

    @Test
    void aKeyThatTheParentZoneDelegatesToKeepsSigning() {
        String parent = zone("parent.example.");
        String zone = zone("child.parent.example.");
        String ds = createKey(zone, "first", signingKey(kms), "ACTIVE").dsRecord();
        createKey(zone, "second", signingKey(kms), "ACTIVE");
        enable(zone);
        changeDs(parent, ChangeAction.CREATE, ds.toLowerCase());

        assertError("KeySigningKeyInParentDSRecord", () -> deactivate(zone, "first"));
        assertError("KeySigningKeyInParentDSRecord", () ->
                route53.disableHostedZoneDNSSEC(request -> request.hostedZoneId(zone)));
        deactivate(zone, "second");

        changeDs(parent, ChangeAction.DELETE, ds.toLowerCase());
        route53.disableHostedZoneDNSSEC(request -> request.hostedZoneId(zone));
        deactivate(zone, "first");
    }

    @Test
    void onlyAnEnabledSigningKeyInTheSigningRegionIsTaken() {
        String zone = zone("refused.example.");
        String encrypts = kms.createKey().keyMetadata().arn();
        String otherCurve = kms.createKey(request -> request.keySpec(KeySpec.ECC_NIST_P384)
                .keyUsage(KeyUsageType.SIGN_VERIFY)).keyMetadata().arn();
        String disabled = signingKey(kms);
        kms.disableKey(request -> request.keyId(disabled));
        String elsewhere;
        try (KmsClient ireland = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.EU_WEST_1)) {
            elsewhere = signingKey(ireland);
        }
        for (String key : List.of(encrypts, otherCurve, disabled, elsewhere, MISSING, "alias/some-key")) {
            assertError("InvalidKMSArn", () -> createKey(zone, "first", key, "INACTIVE"));
        }
        String kmsKey = signingKey(kms);
        assertError("InvalidKeySigningKeyName", () -> createKey(zone, "a-b", kmsKey, "INACTIVE"));
        assertError("InvalidKeySigningKeyStatus", () -> createKey(zone, "first", kmsKey, "DELETING"));
        assertError("NoSuchHostedZone", () -> createKey("Z0NOSUCHZONE", "first", kmsKey, "INACTIVE"));
        assertError("NoSuchKeySigningKey", () -> activate(zone, "first"));
        assertError("NoSuchKeySigningKey", () -> deleteKey(zone, "first"));
        String inside = zoneId(route53.createHostedZone(request -> request.name("inside.example.")
                .callerReference(UUID.randomUUID().toString()).vpc(vpc -> vpc.vpcId("vpc-12345678")
                        .vpcRegion(VPCRegion.US_EAST_1))).hostedZone().id());
        assertError("InvalidInput", () -> createKey(inside, "first", kmsKey, "INACTIVE"));
        assertEquals(List.of(), signing(zone).keySigningKeys());
    }

    private GetDnssecResponse signing(String zone) {
        return route53.getDNSSEC(request -> request.hostedZoneId(zone));
    }

    private void enable(String zone) {
        route53.enableHostedZoneDNSSEC(request -> request.hostedZoneId(zone));
    }

    private KeySigningKey createKey(String zone, String name, String kmsKey, String status) {
        return route53.createKeySigningKey(request -> request.hostedZoneId(zone).name(name).status(status)
                .keyManagementServiceArn(kmsKey).callerReference(UUID.randomUUID().toString())).keySigningKey();
    }

    private void activate(String zone, String name) {
        route53.activateKeySigningKey(request -> request.hostedZoneId(zone).name(name));
    }

    private void deactivate(String zone, String name) {
        route53.deactivateKeySigningKey(request -> request.hostedZoneId(zone).name(name));
    }

    private void deleteKey(String zone, String name) {
        route53.deleteKeySigningKey(request -> request.hostedZoneId(zone).name(name));
    }

    private void changeDs(String parent, ChangeAction action, String value) {
        route53.changeResourceRecordSets(request -> request.hostedZoneId(parent).changeBatch(batch -> batch
                .changes(change -> change.action(action).resourceRecordSet(record -> record
                        .name("child.parent.example.").type(RRType.DS).ttl(300L)
                        .resourceRecords(each -> each.value(value))))));
    }

    private String zone(String name) {
        return zoneId(route53.createHostedZone(request -> request.name(name)
                .callerReference(UUID.randomUUID().toString())).hostedZone().id());
    }

    private static String zoneId(String id) {
        return id.substring(id.lastIndexOf('/') + 1);
    }

    private static String signingKey(KmsClient kms) {
        return kms.createKey(request -> request.keySpec(KeySpec.ECC_NIST_P256).keyUsage(KeyUsageType.SIGN_VERIFY))
                .keyMetadata().arn();
    }

    private static void assertError(String code, Runnable call) {
        assertEquals(code, assertThrows(Route53Exception.class, call::run).awsErrorDetails().errorCode());
    }
}
