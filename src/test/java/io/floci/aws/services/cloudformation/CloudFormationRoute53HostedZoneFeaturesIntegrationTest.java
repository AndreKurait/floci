package io.floci.aws.services.cloudformation;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.ChangeGuardrail;
import software.amazon.awssdk.services.route53.model.ChangeGuardrailStatus;
import software.amazon.awssdk.services.route53.model.HostedZone;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The tier and the features a stack gives a hosted zone, and who may have it give them. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationRoute53HostedZoneFeaturesIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String CREATE = "route53:CreateHostedZone";
    private static final String COMMENT = "route53:UpdateHostedZoneComment";
    private static final String FEATURES = "route53:UpdateHostedZoneFeatures";
    private static final String TIER = "route53:UpdateHostedZoneTier";
    private static final String DELETE = "route53:DeleteHostedZone";
    private static final String ADVANCED = "\"HostedZoneTier\":\"ADVANCED\"";
    private static final String RECOVERY = "\"EnableAcceleratedRecovery\":true";
    private static final Set<String> ALWAYS_ON = Set.of("NS_FORMAT_CHECK", "NS_DELEGATION_AUTHORITY_CHECK");

    private Route53Client route53;

    @BeforeEach
    void open() {
        route53 = AwsTestClients.create(Route53Client.builder(), account, Region.US_EAST_1);
    }

    @AfterEach
    void close() {
        route53.close();
    }

    @Test
    void aStackMovesAZoneBetweenTiersWithTheFeaturesOfEach() {
        deploy("CreateStack", root, zone(ADVANCED, RECOVERY + "," + guardrails("NS_FORMAT_CHECK",
                "ACTIVE_RECORD_CHECK")), "CREATE_COMPLETE");
        HostedZone made = zone();
        assertEquals("ADVANCED", made.config().hostedZoneTierAsString());
        assertEquals("ENABLED", made.features().acceleratedRecoveryStatusAsString());
        assertEquals(alwaysAnd("ACTIVE_RECORD_CHECK"), guardrailsOf(made));

        deploy("UpdateStack", caller(STACKS_ONLY, allow(COMMENT, TIER, FEATURES)), failingAfter("Resource",
                zone("", guardrails("NS_OCCLUSION_CHECK"))), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(made.features(), zone().features());
        assertEquals("ADVANCED", zone().config().hostedZoneTierAsString());

        deploy("UpdateStack", root, zone("", guardrails("NS_OCCLUSION_CHECK")), "UPDATE_COMPLETE");
        assertEquals(made.id(), zone().id());
        assertEquals("STANDARD", zone().config().hostedZoneTierAsString());
        assertEquals("DISABLED", zone().features().acceleratedRecoveryStatusAsString());
        assertEquals(alwaysAnd("NS_OCCLUSION_CHECK"), guardrailsOf(zone()));

        deploy("UpdateStack", root, zone(ADVANCED, guardrails("ALIAS_TARGET_CHECK", "ACTIVE_DELEGATION_CHECK")),
                "UPDATE_COMPLETE");
        assertEquals("ADVANCED", zone().config().hostedZoneTierAsString());
        assertEquals(alwaysAnd("ALIAS_TARGET_CHECK", "ACTIVE_DELEGATION_CHECK"), guardrailsOf(zone()));
        deleteStack(root);
    }

    @Test
    void aPrivateZoneFallsBackToPublicDnsInTheAdvancedTierAlone() {
        String vpcs = "\"VPCs\":[{\"VPCId\":\"" + Ec2Service.defaultVpcId("us-east-1", account)
                + "\",\"VPCRegion\":\"us-east-1\"}]";
        String fallback = "\"EnablePublicDNSFallback\":\"true\"";
        deploy("CreateStack", root, zone("", fallback, vpcs), "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), containsString("ADVANCED"));
        assertEquals(List.of(), route53.listHostedZones().hostedZones());
        deleteStack(root);

        deploy("CreateStack", root, zone(ADVANCED, fallback, vpcs), "CREATE_COMPLETE");
        assertEquals("ENABLED", zone().features().publicDNSFallbackStatusAsString());
        deploy("UpdateStack", root, zone("", "", vpcs), "UPDATE_COMPLETE");
        assertEquals("DISABLED", zone().features().publicDNSFallbackStatusAsString());
        assertEquals("STANDARD", zone().config().hostedZoneTierAsString());
        deleteStack(root);
    }

    @Test
    void eachChangeAsksItsOwnRight() {
        assertCreateRefused(caller(STACKS_ONLY, allow(CREATE, DELETE)), zone("", RECOVERY), FEATURES, "hostedzone");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow(CREATE)), zone(ADVANCED, ""), "CREATE_COMPLETE");
        String id = zone().id().replace("/hostedzone/", "");

        Map<String, String> commenter = caller(STACKS_ONLY, allow(COMMENT, FEATURES));
        deploy("UpdateStack", commenter, zone("", ""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + TIER));
        assertEquals("ADVANCED", zone().config().hostedZoneTierAsString());
        deploy("UpdateStack", commenter, zone(ADVANCED + ",\"Comment\":\"ours\"", RECOVERY), "UPDATE_COMPLETE");
        deploy("UpdateStack", caller(STACKS_ONLY, allow(TIER)), zone("\"Comment\":\"ours\"", RECOVERY),
                "UPDATE_COMPLETE");
        assertEquals("STANDARD", zone().config().hostedZoneTierAsString());
        assertEquals("ours", zone().config().comment());

        deploy("UpdateStack", caller(STACKS_ONLY, allow(FEATURES)), failingAfter("Resource",
                zone("\"Comment\":\"ours\"", guardrails("NS_OCCLUSION_CHECK"))), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("ENABLED", zone().features().acceleratedRecoveryStatusAsString());
        assertEquals(ALWAYS_ON, guardrailsOf(zone()));
        assertEquals(id, zone().id().replace("/hostedzone/", ""));
    }

    @Test
    void aZoneWithAcceleratedRecoveryIsDeletedByWhoMayTurnThatOff() {
        deploy("CreateStack", root, zone("", RECOVERY), "CREATE_COMPLETE");
        cfn("DeleteStack", caller(STACKS_ONLY, allow(DELETE))).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));
        assertThat(stackEvents(), containsString("is not authorized to perform: " + FEATURES));
        assertEquals("ENABLED", zone().features().acceleratedRecoveryStatusAsString());
        deleteStack(caller(STACKS_ONLY, allow(DELETE, FEATURES)));
        assertEquals(List.of(), route53.listHostedZones().hostedZones());
    }

    private HostedZone zone() {
        List<HostedZone> zones = route53.listHostedZones().hostedZones();
        assertEquals(1, zones.size());
        return zones.getFirst();
    }

    private String zone(String config, String features, String... more) {
        return resource("AWS::Route53::HostedZone", "\"Name\":\"zone-" + suffix + ".example\""
                + (config.isEmpty() ? "" : ",\"HostedZoneConfig\":{" + config + "}")
                + (features.isEmpty() ? "" : ",\"HostedZoneFeatures\":{" + features + "}")
                + Arrays.stream(more).map(property -> "," + property).collect(Collectors.joining()));
    }

    private static String guardrails(String... names) {
        return "\"ChangeGuardrails\":[" + Arrays.stream(names).map(name -> "{\"Name\":\"" + name
                + "\",\"Status\":\"ENABLED\"}").collect(Collectors.joining(",")) + "]";
    }

    private static Set<String> alwaysAnd(String... names) {
        return Stream.concat(ALWAYS_ON.stream(), Arrays.stream(names)).collect(Collectors.toSet());
    }

    private static Set<String> guardrailsOf(HostedZone zone) {
        return zone.features().changeGuardrails().stream()
                .filter(guardrail -> guardrail.status() == ChangeGuardrailStatus.ENABLED)
                .map(ChangeGuardrail::nameAsString).collect(Collectors.toSet());
    }
}
