package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.AccountVpcEncryptionControl;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.ModifyVpcEncryptionControlRequest;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.Vpc;
import software.amazon.awssdk.services.ec2.model.VpcEncryptionControl;
import software.amazon.awssdk.services.ec2.model.VpcEncryptionControlConfiguration;
import software.amazon.awssdk.services.ec2.model.VpcEncryptionNonCompliantResource;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The encryption controls of VPCs and of an account, driven by the AWS SDK. Each test uses its own account. */
@QuarkusTest
class Ec2VpcEncryptionControlIntegrationTest {

    private static final String INVALID = "InvalidParameterValue";
    private static final String NOT_FOUND = "InvalidVpcEncryptionControlId.NotFound";
    private static final String NOT_A_MODE = "Mode must be one of: [enforce, monitor]";
    private static final String NOT_AN_EXCLUSION = "Exclusions must be one of: [enable, disable]";
    private static final String NOT_IN_MONITOR_MODE = "Exclusions cannot be enabled in monitor mode.";

    @Test
    void aControlMonitorsFromItsCreationAndGoesWithItsVpc() {
        try (Ec2Client ec2 = ec2("555566668194")) {
            String vpc = vpc(ec2, "10.0.0.0/16");
            assertNull(described(ec2, vpc).encryptionControl());
            assertError("DryRunOperation", null, () -> ec2.createVpcEncryptionControl(r -> r.vpcId(vpc).dryRun(true)));
            VpcEncryptionControl created = ec2.createVpcEncryptionControl(r -> r.vpcId(vpc).tagSpecifications(
                    t -> t.resourceType(ResourceType.VPC_ENCRYPTION_CONTROL).tags(tag("team", "red"))))
                    .vpcEncryptionControl();
            String id = created.vpcEncryptionControlId();
            assertTrue(id.matches("vpcec-[0-9a-f]{17}"), id);
            assertState(created, "monitor", "creating", "creating");
            assertEquals(List.of(tag("team", "red")), created.tags());

            VpcEncryptionControl control = control(ec2, id);
            assertState(control, "monitor", "available", "succeeded");
            assertEquals(vpc, control.vpcId());
            assertEquals(List.of(tag("team", "red")), control.tags());
            assertNull(control.resourceExclusions());
            assertEquals(id, described(ec2, vpc).encryptionControl().vpcEncryptionControlId());
            ec2.createTags(r -> r.resources(id).tags(tag("stage", "test")));
            assertEquals(List.of(id), found(ec2, "tag:stage", "test"));
            assertEquals(List.of(), found(ec2, "mode", "enforce"));
            assertError(INVALID, null, () -> found(ec2, "colour", "red"));

            assertError(INVALID, "Vpc Encryption Control resource already exists for this VPC.",
                    () -> ec2.createVpcEncryptionControl(r -> r.vpcId(vpc)));
            assertEquals(List.of(id), ec2.describeVpcEncryptionControls(r -> r.vpcIds(vpc)).vpcEncryptionControls()
                    .stream().map(VpcEncryptionControl::vpcEncryptionControlId).toList());

            assertEquals("deleting", ec2.deleteVpcEncryptionControl(r -> r.vpcEncryptionControlId(id))
                    .vpcEncryptionControl().stateAsString());
            assertError(NOT_FOUND, "The vpc-encryption-control ID '" + id + "' does not exist",
                    () -> ec2.deleteVpcEncryptionControl(r -> r.vpcEncryptionControlId(id)));
            assertNull(described(ec2, vpc).encryptionControl());

            String second = ec2.createVpcEncryptionControl(r -> r.vpcId(vpc)).vpcEncryptionControl()
                    .vpcEncryptionControlId();
            ec2.deleteVpc(r -> r.vpcId(vpc));
            assertError(NOT_FOUND, "One or more of the VpcEncryptionControlIds provided do not exist",
                    () -> control(ec2, second));
            assertError("InvalidVpcID.NotFound", "The vpc ID '" + vpc + "' does not exist",
                    () -> ec2.describeVpcEncryptionControls(r -> r.vpcIds(vpc)));
            assertError("InvalidVpcID.NotFound", null, () -> ec2.createVpcEncryptionControl(r -> r.vpcId(vpc)));
            assertError(NOT_FOUND, null, () -> ec2.createTags(r -> r.resources(second).tags(tag("a", "b"))));
        }
    }

    @Test
    void aValueAwsDoesNotKnowIsRefusedBeforeTheRuleOfMonitorMode() {
        try (Ec2Client ec2 = ec2("555566668195")) {
            String id = ec2.createVpcEncryptionControl(r -> r.vpcId(vpc(ec2, "10.0.0.0/16"))).vpcEncryptionControl()
                    .vpcEncryptionControlId();
            assertError(INVALID, NOT_AN_EXCLUSION, () -> modify(ec2, id, r -> r.vpcPeeringExclusion("enabled")));
            assertError(INVALID, NOT_AN_EXCLUSION, () -> modify(ec2, id, r -> r.lambdaExclusion("Enable")));
            assertError(INVALID, NOT_AN_EXCLUSION,
                    () -> modify(ec2, id, r -> r.mode("enforce").internetGatewayExclusion("allow")));
            assertError(INVALID, NOT_A_MODE, () -> modify(ec2, id, r -> r.mode("audit")));
            assertError(INVALID, NOT_IN_MONITOR_MODE, () -> modify(ec2, id, r -> r.vpcLatticeExclusion("enable")));
            assertError("DryRunOperation", null,
                    () -> modify(ec2, id, r -> r.vpcLatticeExclusion("exclude").dryRun(true)));
            VpcEncryptionControl unchanged = modify(ec2, id, r -> r.vpcPeeringExclusion("disable"));
            assertState(unchanged, "monitor", "available", "succeeded");
            assertFalse(unchanged.hasTags());
            assertState(control(ec2, id), "monitor", "available", "succeeded");
        }
    }

    @Test
    void aNewVpcHasTheControlItsRequestAsksForWithItsTags() {
        try (Ec2Client ec2 = ec2("555566668196")) {
            assertNoVpc(ec2, NOT_AN_EXCLUSION, c -> c.mode("enforce").egressOnlyInternetGatewayExclusion("true"));
            assertNoVpc(ec2, NOT_A_MODE, c -> c.mode("monitoring").virtualPrivateGatewayExclusion("enable"));
            assertNoVpc(ec2, NOT_IN_MONITOR_MODE, c -> c.mode("monitor").globalAcceleratorExclusion("enable"));
            assertError("DryRunOperation", null, () -> ec2.createVpc(r -> r.cidrBlock("10.42.0.0/16").dryRun(true)
                    .vpcEncryptionControl(c -> c.mode("monitor").vpcPeeringExclusion("exclude"))));

            Vpc made = ec2.createVpc(r -> r.cidrBlock("10.42.0.0/16")
                    .tagSpecifications(t -> t.resourceType(ResourceType.VPC).tags(tag("team", "red")))
                    .vpcEncryptionControl(c -> c.mode("enforce").internetGatewayExclusion("enable"))).vpc();
            assertState(made.encryptionControl(), "enforce", "available", "succeeded");
            VpcEncryptionControl control = control(ec2, made.encryptionControl().vpcEncryptionControlId());
            assertEquals(made.vpcId(), control.vpcId());
            assertEquals(List.of(tag("team", "red")), control.tags());
            assertEquals("enabled", control.resourceExclusions().internetGateway().stateAsString());
            assertEquals("disabled", control.resourceExclusions().natGateway().stateAsString());
        }
    }

    @Test
    void enforceModeWaitsForWhatIsNeitherExcludedNorRemoved() {
        try (Ec2Client ec2 = ec2("555566668197")) {
            String vpc = vpc(ec2, "10.0.0.0/16");
            String id = ec2.createVpcEncryptionControl(r -> r.vpcId(vpc)).vpcEncryptionControl()
                    .vpcEncryptionControlId();
            String gateway = ec2.createInternetGateway().internetGateway().internetGatewayId();
            ec2.attachInternetGateway(r -> r.vpcId(vpc).internetGatewayId(gateway));
            assertEquals(Map.of(gateway, true), blockers(ec2, vpc));

            VpcEncryptionControl failed = modify(ec2, id, r -> r.mode("enforce").natGatewayExclusion("enable"));
            assertEquals("monitor", failed.modeAsString());
            assertEquals("enforce-failed", failed.stateAsString());
            assertTrue(failed.stateMessage().contains(gateway), failed.stateMessage());

            VpcEncryptionControl enforced = modify(ec2, id, r -> r.mode("enforce").internetGatewayExclusion("enable"));
            assertState(enforced, "enforce", "available", "succeeded");
            assertEquals("disabled", enforced.resourceExclusions().natGateway().stateAsString());
            assertEquals(Map.of(), blockers(ec2, vpc));

            VpcEncryptionControl kept = modify(ec2, id, r -> r.internetGatewayExclusion("disable"));
            assertEquals("enforce", kept.modeAsString());
            assertEquals("enforce-failed", kept.stateAsString());
            assertEquals("enabled", kept.resourceExclusions().internetGateway().stateAsString());
            ec2.detachInternetGateway(r -> r.vpcId(vpc).internetGatewayId(gateway));
            enforced = modify(ec2, id, r -> r.internetGatewayExclusion("disable"));
            assertState(enforced, "enforce", "available", "succeeded");
            assertEquals("disabled", enforced.resourceExclusions().internetGateway().stateAsString());

            assertState(modify(ec2, id, r -> r.mode("monitor")), "monitor", "available", "succeeded");
        }
    }

    @Test
    void theResourcesInTheWayAreListedAndOnlySomeOfThemCanBeExcluded() {
        try (Ec2Client ec2 = ec2("555566668198")) {
            String vpc = vpc(ec2, "10.0.0.0/16");
            String subnet = ec2.createSubnet(r -> r.vpcId(vpc).cidrBlock("10.0.0.0/24")).subnet().subnetId();
            String egress = ec2.createEgressOnlyInternetGateway(r -> r.vpcId(vpc)).egressOnlyInternetGateway()
                    .egressOnlyInternetGatewayId();
            String nat = ec2.createNatGateway(r -> r.subnetId(subnet).connectivityType("private")).natGateway()
                    .natGatewayId();
            String vpn = ec2.createVpnGateway(r -> r.type("ipsec.1")).vpnGateway().vpnGatewayId();
            ec2.attachVpnGateway(r -> r.vpcId(vpc).vpnGatewayId(vpn));
            String older = instance(ec2, subnet, "t2.micro");
            String newer = instance(ec2, subnet, "m6i.large");
            assertEquals(Map.of(egress, true, nat, true, vpn, true, older, false), blockers(ec2, vpc));

            assertError(INVALID, "Value (4) for parameter MaxResults is invalid",
                    () -> ec2.getVpcResourcesBlockingEncryptionEnforcement(r -> r.vpcId(vpc).maxResults(4)));
            assertError(INVALID, "Value (1001) for parameter MaxResults is invalid",
                    () -> ec2.getVpcResourcesBlockingEncryptionEnforcement(r -> r.vpcId(vpc).maxResults(1001)));
            String token = ec2.getVpcResourcesBlockingEncryptionEnforcement(r -> r.vpcId(vpc).maxResults(5))
                    .nextToken();
            assertNotNull(token);
            assertEquals(List.of(), ec2.getVpcResourcesBlockingEncryptionEnforcement(
                    r -> r.vpcId(vpc).maxResults(5).nextToken(token)).nonCompliantResources());
            assertError("InvalidVpcID.NotFound", null,
                    () -> ec2.getVpcResourcesBlockingEncryptionEnforcement(r -> r.vpcId("vpc-00000000")));
            ec2.terminateInstances(r -> r.instanceIds(older, newer));
            assertEquals(Map.of(egress, true, nat, true, vpn, true), blockers(ec2, vpc));
        }
    }

    @Test
    void aPeeringNeedsAnExclusionUntilBothVpcsEnforceEncryption() {
        try (Ec2Client ec2 = ec2("555566668199")) {
            String one = enforcing(ec2, "10.1.0.0/16");
            String two = vpc(ec2, "10.2.0.0/16");
            String peering = ec2.createVpcPeeringConnection(r -> r.vpcId(one).peerVpcId(two)).vpcPeeringConnection()
                    .vpcPeeringConnectionId();
            ec2.acceptVpcPeeringConnection(r -> r.vpcPeeringConnectionId(peering));
            assertEquals(Map.of(peering, true), blockers(ec2, one));

            String id = ec2.createVpcEncryptionControl(r -> r.vpcId(two)).vpcEncryptionControl()
                    .vpcEncryptionControlId();
            assertState(modify(ec2, id, r -> r.mode("enforce")), "enforce", "available", "succeeded");
            assertEquals(Map.of(), blockers(ec2, one));

            VpcEncryptionControl kept = modify(ec2, id, r -> r.mode("monitor"));
            assertEquals("enforce", kept.modeAsString());
            assertEquals("monitor-failed", kept.stateAsString());
            assertTrue(kept.stateMessage().contains(one), kept.stateMessage());
            modify(ec2, id, r -> r.vpcPeeringExclusion("enable"));
            assertState(modify(ec2, id, r -> r.mode("monitor")), "monitor", "available", "succeeded");
        }
    }

    @Test
    void anAccountAsksForAModeInAllItsVpcs() {
        try (Ec2Client ec2 = ec2("555566668200")) {
            AccountVpcEncryptionControl unset = account(ec2);
            assertEquals("unmanaged", unset.modeAsString());
            assertEquals("default-state", unset.stateAsString());
            assertEquals("account", unset.managedByAsString());
            assertEquals("disabled", unset.exclusions().vpcLatticeAsString());
            assertError(INVALID, "Value (exclude) for parameter vpcLattice is invalid. Must be one of: enable, disable",
                    () -> ec2.modifyAccountVpcEncryptionControl(r -> r.vpcLattice("exclude")));
            assertError("DryRunOperation", null,
                    () -> ec2.modifyAccountVpcEncryptionControl(r -> r.vpcLattice("exclude").dryRun(true)));
            assertEquals(unset, account(ec2));

            String vpc = vpc(ec2, "10.0.0.0/16");
            AccountVpcEncryptionControl monitoring = ec2.modifyAccountVpcEncryptionControl(
                    r -> r.mode("attempt-monitor")).accountVpcEncryptionControl();
            assertEquals("transitions-successful", monitoring.stateAsString());
            assertEquals(monitoring, account(ec2));
            assertNotNull(monitoring.lastUpdateTimestamp());
            assertState(described(ec2, vpc).encryptionControl(), "monitor", "available", "succeeded");

            // The default VPC has an internet gateway, which is not excluded.
            assertEquals("transitions-partially-successful", ec2.modifyAccountVpcEncryptionControl(
                    r -> r.mode("attempt-enforce")).accountVpcEncryptionControl().stateAsString());
            assertState(described(ec2, vpc).encryptionControl(), "enforce", "available", "succeeded");
            AccountVpcEncryptionControl enforcing = ec2.modifyAccountVpcEncryptionControl(
                    r -> r.internetGateway("enable")).accountVpcEncryptionControl();
            assertEquals("attempt-enforce", enforcing.modeAsString());
            assertEquals("transitions-successful", enforcing.stateAsString());
            assertEquals("enabled", enforcing.exclusions().internetGatewayAsString());
            String later = vpc(ec2, "10.3.0.0/16");
            assertEquals("enabled", control(ec2, described(ec2, later).encryptionControl().vpcEncryptionControlId())
                    .resourceExclusions().internetGateway().stateAsString());

            assertEquals("default-state", ec2.modifyAccountVpcEncryptionControl(r -> r.mode("unmanaged"))
                    .accountVpcEncryptionControl().stateAsString());
            assertEquals("enforce", described(ec2, vpc).encryptionControl().modeAsString());
            assertNull(described(ec2, vpc(ec2, "10.4.0.0/16")).encryptionControl());
        }
    }

    private static Ec2Client ec2(String account) {
        return AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1);
    }

    private static String vpc(Ec2Client ec2, String block) {
        return ec2.createVpc(r -> r.cidrBlock(block)).vpc().vpcId();
    }

    private static String enforcing(Ec2Client ec2, String block) {
        return ec2.createVpc(r -> r.cidrBlock(block).vpcEncryptionControl(c -> c.mode("enforce"))).vpc().vpcId();
    }

    private static Vpc described(Ec2Client ec2, String vpc) {
        return ec2.describeVpcs(r -> r.vpcIds(vpc)).vpcs().getFirst();
    }

    private static String instance(Ec2Client ec2, String subnet, String type) {
        return ec2.runInstances(r -> r.imageId("ami-0abcdef1234567890").instanceType(type).subnetId(subnet)
                .minCount(1).maxCount(1)).instances().getFirst().instanceId();
    }

    private static VpcEncryptionControl control(Ec2Client ec2, String id) {
        return ec2.describeVpcEncryptionControls(r -> r.vpcEncryptionControlIds(id)).vpcEncryptionControls().getFirst();
    }

    private static List<String> found(Ec2Client ec2, String filter, String value) {
        return ec2.describeVpcEncryptionControls(r -> r.filters(Filter.builder().name(filter).values(value).build()))
                .vpcEncryptionControls().stream().map(VpcEncryptionControl::vpcEncryptionControlId).toList();
    }

    private static VpcEncryptionControl modify(Ec2Client ec2, String id,
                                               Consumer<ModifyVpcEncryptionControlRequest.Builder> change) {
        return ec2.modifyVpcEncryptionControl(r -> change.accept(r.vpcEncryptionControlId(id)))
                .vpcEncryptionControl();
    }

    private static AccountVpcEncryptionControl account(Ec2Client ec2) {
        return ec2.describeAccountVpcEncryptionControl(r -> { }).accountVpcEncryptionControl();
    }

    /** The IDs of what is in the way, each with whether it can be excluded. */
    private static Map<String, Boolean> blockers(Ec2Client ec2, String vpc) {
        return ec2.getVpcResourcesBlockingEncryptionEnforcement(r -> r.vpcId(vpc)).nonCompliantResources().stream()
                .collect(Collectors.toMap(VpcEncryptionNonCompliantResource::id,
                        VpcEncryptionNonCompliantResource::isExcludable));
    }

    private static void assertNoVpc(Ec2Client ec2, String message,
                                    Consumer<VpcEncryptionControlConfiguration.Builder> encryption) {
        assertError(INVALID, message,
                () -> ec2.createVpc(r -> r.cidrBlock("10.42.0.0/16").vpcEncryptionControl(encryption)));
        assertEquals(List.of(), ec2.describeVpcs(r -> r.filters(Filter.builder().name("cidr").values("10.42.0.0/16")
                .build())).vpcs());
    }

    private static void assertState(VpcEncryptionControl control, String mode, String state, String message) {
        assertEquals(List.of(mode, state, message),
                List.of(control.modeAsString(), control.stateAsString(), control.stateMessage()));
    }

    /** With {@code message} null, the code alone is looked at. */
    private static void assertError(String code, String message, Executable call) {
        Ec2Exception refused = assertThrows(Ec2Exception.class, call);
        assertEquals(code, refused.awsErrorDetails().errorCode());
        if (message != null) {
            assertEquals(message, refused.awsErrorDetails().errorMessage());
        }
    }

    private static Tag tag(String key, String value) {
        return Tag.builder().key(key).value(value).build();
    }
}
