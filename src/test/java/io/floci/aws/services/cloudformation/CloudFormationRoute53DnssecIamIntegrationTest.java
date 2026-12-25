package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KeySpec;
import software.amazon.awssdk.services.kms.model.KeyUsageType;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.Route53Exception;

import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Who may have a hosted zone signed with a KMS key, and what the key's policy has to allow Route 53. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationRoute53DnssecIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String CREATE = "route53:CreateKeySigningKey";
    private static final String ACTIVATE = "route53:ActivateKeySigningKey";
    private static final String DEACTIVATE = "route53:DeactivateKeySigningKey";
    private static final String DELETE = "route53:DeleteKeySigningKey";
    private static final String[] KEY = {"kms:DescribeKey", "kms:Sign"};

    private Route53Client route53;
    private KmsClient kms;
    private String zone;
    private String key;

    @BeforeEach
    void aZoneAndAKmsKey() {
        route53 = AwsTestClients.create(Route53Client.builder(), account, Region.US_EAST_1);
        kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1);
        zone = zone("one");
        key = kms.createKey(request -> request.keySpec(KeySpec.ECC_NIST_P256).keyUsage(KeyUsageType.SIGN_VERIFY)
                .policy(keyPolicy(""))).keyMetadata().arn();
    }

    @AfterEach
    void close() {
        route53.close();
        kms.close();
    }

    @Test
    void aStacksKeyNeedsTheKmsKeyForTheCallerAndForRoute53() {
        String active = signingKey("ACTIVE");
        assertCreateRefused(caller(STACKS_ONLY, allow(KEY)), active, CREATE, "hostedzone/" + zone);
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, allow(CREATE)), active, KEY[0], key);
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, allow(CREATE, KEY[0])), active, KEY[1], key);
        deleteStack(root);
        Map<String, String> creates = caller(STACKS_ONLY, allow(CREATE), allow(KEY));
        for (String policy : new String[] {keyPolicy(""), keyPolicy(forRoute53(zone("two")))}) {
            kms.putKeyPolicy(request -> request.keyId(key).policy(policy));
            createAs(creates, active, null);
            assertEquals("ROLLBACK_COMPLETE", terminal());
            assertReason("doesn't let Route 53 use it");
            deleteStack(root);
        }
        kms.putKeyPolicy(request -> request.keyId(key).policy(keyPolicy(forRoute53(zone))));
        deploy("CreateStack", creates, active, "CREATE_COMPLETE");

        String inactive = signingKey("INACTIVE");
        deploy("UpdateStack", caller(STACKS_ONLY, allow(ACTIVATE), allow(KEY)), inactive, "UPDATE_ROLLBACK_COMPLETE");
        assertReason(DEACTIVATE);
        deploy("UpdateStack", caller(STACKS_ONLY, allow(DEACTIVATE)), inactive, "UPDATE_COMPLETE");
        deploy("UpdateStack", caller(STACKS_ONLY, allow(DEACTIVATE), allow(KEY)), active, "UPDATE_ROLLBACK_COMPLETE");
        assertReason(ACTIVATE);
        deploy("UpdateStack", caller(STACKS_ONLY, allow(ACTIVATE)), active, "UPDATE_ROLLBACK_COMPLETE");
        assertReason(KEY[0]);
        deploy("UpdateStack", caller(STACKS_ONLY, allow(ACTIVATE), allow(KEY)), active, "UPDATE_COMPLETE");

        cfn("DeleteStack", caller(STACKS_ONLY, allow(DELETE))).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));
        assertThat(stackEvents(), containsString("is not authorized to perform: " + DEACTIVATE));
        deleteStack(caller(STACKS_ONLY, allow(DELETE, DEACTIVATE)));
        assertEquals(0, route53.getDNSSEC(request -> request.hostedZoneId(zone)).keySigningKeys().size());
    }

    @Test
    void aStackThatSignsAZoneNeedsTheKmsKeyOfTheZonesKey() {
        kms.putKeyPolicy(request -> request.keyId(key).policy(keyPolicy(forRoute53(zone))));
        create(route53, zone, "ACTIVE");
        String signs = resource("AWS::Route53::DNSSEC", "\"HostedZoneId\":\"" + zone + "\"");
        String enable = "route53:EnableHostedZoneDNSSEC";
        assertCreateRefused(caller(STACKS_ONLY, allow(KEY)), signs, enable, "hostedzone/" + zone);
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, allow(enable)), signs, KEY[0], key);
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow(enable), allow(KEY)), signs, "CREATE_COMPLETE");
        deleteStack(caller(STACKS_ONLY, allow("route53:DisableHostedZoneDNSSEC")));
        assertEquals("NOT_SIGNING", route53.getDNSSEC(request -> request.hostedZoneId(zone)).status()
                .serveSignature());
    }

    @Test
    void theApiAsksForTheSameOnTheHostedZone() {
        kms.putKeyPolicy(request -> request.keyId(key).policy(keyPolicy(forRoute53(zone))));
        assertRefused(KEY[0], caller(allow("route53:*")), client -> create(client, zone, "INACTIVE"));
        String here = statement("Allow", "route53:*", "arn:aws:route53:::hostedzone/" + zone);
        Map<String, String> signs = caller(here, allow(KEY));
        String other = zone("two");
        assertRefused(CREATE, signs, client -> create(client, other, "INACTIVE"));
        try (Route53Client client = client(signs)) {
            create(client, zone, "INACTIVE");
            client.activateKeySigningKey(request -> request.hostedZoneId(zone).name("main"));
            client.enableHostedZoneDNSSEC(request -> request.hostedZoneId(zone));
        }
        assertRefused(KEY[0], caller(here), client ->
                client.enableHostedZoneDNSSEC(request -> request.hostedZoneId(zone)));
        assertRefused(KEY[0], caller(here), client ->
                client.activateKeySigningKey(request -> request.hostedZoneId(zone).name("main")));
        Map<String, String> elsewhere = caller(statement("Allow", "route53:*",
                "arn:aws:route53:::hostedzone/" + other), allow(KEY));
        assertRefused("route53:DisableHostedZoneDNSSEC", elsewhere, client ->
                client.disableHostedZoneDNSSEC(request -> request.hostedZoneId(zone)));
        assertRefused(DEACTIVATE, elsewhere, client ->
                client.deactivateKeySigningKey(request -> request.hostedZoneId(zone).name("main")));
        assertRefused(DELETE, elsewhere, client ->
                client.deleteKeySigningKey(request -> request.hostedZoneId(zone).name("main")));

        kms.putKeyPolicy(request -> request.keyId(key).policy(keyPolicy("")));
        assertEquals("ACTION_NEEDED", route53.getDNSSEC(request -> request.hostedZoneId(zone)).status()
                .serveSignature());
        try (Route53Client client = client(caller(here))) {
            client.disableHostedZoneDNSSEC(request -> request.hostedZoneId(zone));
            client.deactivateKeySigningKey(request -> request.hostedZoneId(zone).name("main"));
            client.deleteKeySigningKey(request -> request.hostedZoneId(zone).name("main"));
        }
    }

    @Test
    void aRollbackTurnsAKeyBackOnlyByWhoMayTurnItThatWay() {
        kms.putKeyPolicy(request -> request.keyId(key).policy(keyPolicy(forRoute53(zone))));
        deploy("CreateStack", root, signingKey("ACTIVE"), "CREATE_COMPLETE");
        assertUndoRefused(caller(STACKS_ONLY, allow(DEACTIVATE)), signingKey("INACTIVE"), ACTIVATE);
        assertEquals("INACTIVE", keyStatus());
        continueRollback(caller(STACKS_ONLY, allow(ACTIVATE)), "UPDATE_ROLLBACK_FAILED");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + KEY[0]));
        continueRollback(caller(STACKS_ONLY, allow(ACTIVATE, KEY[0])), "UPDATE_ROLLBACK_FAILED");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + KEY[1]));
        assertEquals("INACTIVE", keyStatus());
        continueRollback(caller(STACKS_ONLY, allow(ACTIVATE), allow(KEY)), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("ACTIVE", keyStatus());

        deploy("UpdateStack", root, signingKey("INACTIVE"), "UPDATE_COMPLETE");
        assertUndoRefused(caller(STACKS_ONLY, allow(ACTIVATE), allow(KEY)), signingKey("ACTIVE"), DEACTIVATE);
        assertEquals("ACTIVE", keyStatus());
        continueRollback(caller(STACKS_ONLY, allow(DEACTIVATE)), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("INACTIVE", keyStatus());
    }

    private String keyStatus() {
        return route53.getDNSSEC(request -> request.hostedZoneId(zone)).keySigningKeys().getFirst().status();
    }

    private void create(Route53Client client, String zone, String status) {
        client.createKeySigningKey(request -> request.hostedZoneId(zone).name("main").status(status)
                .keyManagementServiceArn(key).callerReference(UUID.randomUUID().toString()));
    }

    private static void assertRefused(String action, Map<String, String> caller, Consumer<Route53Client> call) {
        try (Route53Client client = client(caller)) {
            Route53Exception refused = assertThrows(Route53Exception.class, () -> call.accept(client));
            assertEquals("AccessDenied", refused.awsErrorDetails().errorCode());
            assertThat(refused.getMessage(), containsString("is not authorized to perform: " + action));
        }
    }

    private static Route53Client client(Map<String, String> caller) {
        String signed = caller.get("Authorization");
        String id = signed.substring(signed.indexOf("Credential=") + "Credential=".length(), signed.indexOf('/'));
        return AwsTestClients.create(Route53Client.builder(), id, Region.US_EAST_1);
    }

    private void assertReason(String part) {
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), containsString(part));
    }

    private String zone(String name) {
        String id = route53.createHostedZone(request -> request.name(name + "." + suffix + ".example.")
                .callerReference(UUID.randomUUID().toString())).hostedZone().id();
        return id.substring(id.lastIndexOf('/') + 1);
    }

    private String signingKey(String status) {
        return resource("AWS::Route53::KeySigningKey", "\"HostedZoneId\":\"" + zone
                + "\",\"Name\":\"main\",\"Status\":\"" + status + "\",\"KeyManagementServiceArn\":\"" + key + "\"");
    }

    private String keyPolicy(String more) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"arn:aws:iam::"
                + account + ":root\"},\"Action\":\"kms:*\",\"Resource\":\"*\"}" + more + "]}";
    }

    /** The statement the guide gives the key of a hosted zone, for {@code zone} alone. */
    private String forRoute53(String zone) {
        return ",{\"Effect\":\"Allow\",\"Principal\":{\"Service\":\"dnssec-route53.amazonaws.com\"},"
                + "\"Action\":[\"kms:DescribeKey\",\"kms:GetPublicKey\",\"kms:Sign\"],\"Resource\":\"*\",\"Condition\":"
                + "{\"StringEquals\":{\"aws:SourceAccount\":\"" + account + "\"},\"ArnEquals\":{\"aws:SourceArn\":"
                + "\"arn:aws:route53:::hostedzone/" + zone + "\"}}}";
    }
}
