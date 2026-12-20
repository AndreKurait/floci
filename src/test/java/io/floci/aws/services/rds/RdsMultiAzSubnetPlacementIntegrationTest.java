package io.floci.aws.services.rds;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBInstance;
import software.amazon.awssdk.services.rds.model.DBSubnetGroup;

import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.RdsRequests.rdsClient;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsMultiAzSubnetPlacementIntegrationTest {
    private static final String ACCOUNT = "516234008765";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "us-west-2"})
    void removingAnInUseStandbyRejectsTheChangeAtomically(String region) {
        Fixture fixture = fixture(region);
        String group = group(fixture, fixture.subnets());
        DBInstance instance = instance(fixture, group, true);
        List<String> initialZones = regionZones(region);
        String primary = instance.availabilityZone();
        String oldStandby = standby(initialZones, primary);
        assertPlacement(instance, primary, oldStandby);
        List<String> remaining = initialZones.stream().filter(zone -> !zone.equals(oldStandby)).toList();
        List<String> subnetIds = remaining.stream().map(zone -> subnetInZone(fixture, zone)).toList();

        assertAwsError("SubnetAlreadyInUse", 400, () -> fixture.rds().modifyDBSubnetGroup(
                request -> request.dbSubnetGroupName(group).subnetIds(subnetIds)));

        DBSubnetGroup retained = fixture.rds().describeDBSubnetGroups(request -> request.dbSubnetGroupName(group))
                .dbSubnetGroups().getFirst();
        assertEquals(initialZones, zones(retained));
        DBInstance described = describe(fixture, instance);
        assertPlacement(described, primary, oldStandby);
        assertEquals(zones(retained), zones(described.dbSubnetGroup()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "us-west-2"})
    void movingMultiAzInstanceToOneZoneRejectsTheWholeRequest(String region) {
        Fixture fixture = fixture(region);
        String original = group(fixture, fixture.subnets());
        DBInstance instance = instance(fixture, original, true);
        String single = group(fixture, List.of(subnetInZone(fixture, instance.availabilityZone())));

        assertAwsError("InvalidVPCNetworkStateFault", 400, () -> fixture.rds().modifyDBInstance(
                request -> request.dbInstanceIdentifier(instance.dbInstanceIdentifier()).dbSubnetGroupName(single)
                        .enableIAMDatabaseAuthentication(true).applyImmediately(true)));

        DBInstance retained = describe(fixture, instance);
        assertEquals(original, retained.dbSubnetGroup().dbSubnetGroupName());
        assertFalse(retained.iamDatabaseAuthenticationEnabled());
        assertPlacement(retained, instance.availabilityZone(), standby(regionZones(region), instance.availabilityZone()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "us-west-2"})
    void validMultiAzMovesAndSingleAzMovesToOneZoneRemainAccepted(String region) {
        Fixture fixture = fixture(region);
        String original = group(fixture, fixture.subnets());
        String alternate = group(fixture, fixture.subnets());
        DBInstance multi = instance(fixture, original, true);
        DBInstance standalone = instance(fixture, original, false);
        String single = group(fixture, List.of(subnetInZone(fixture, standalone.availabilityZone())));

        DBInstance moved = fixture.rds().modifyDBInstance(request -> request
                .dbInstanceIdentifier(multi.dbInstanceIdentifier()).dbSubnetGroupName(alternate)
                .applyImmediately(true)).dbInstance();
        assertEquals(alternate, moved.dbSubnetGroup().dbSubnetGroupName());
        assertPlacement(moved, multi.availabilityZone(), standby(regionZones(region), multi.availabilityZone()));
        assertPlacement(describe(fixture, multi), multi.availabilityZone(),
                standby(regionZones(region), multi.availabilityZone()));
        DBInstance singleMoved = fixture.rds().modifyDBInstance(request -> request
                .dbInstanceIdentifier(standalone.dbInstanceIdentifier()).dbSubnetGroupName(single)
                .applyImmediately(true)).dbInstance();
        assertEquals(single, singleMoved.dbSubnetGroup().dbSubnetGroupName());
        assertFalse(singleMoved.multiAZ());
        assertNull(singleMoved.secondaryAvailabilityZone());
    }

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "us-west-2"})
    void collapsingAnInUseGroupToOneZoneKeepsTheGroupAndInstanceUnchanged(String region) {
        Fixture fixture = fixture(region);
        String group = group(fixture, fixture.subnets());
        DBInstance instance = instance(fixture, group, true);

        assertAwsError("SubnetAlreadyInUse", 400, () -> fixture.rds().modifyDBSubnetGroup(
                request -> request.dbSubnetGroupName(group).subnetIds(fixture.subnets().getFirst())));

        assertEquals(List.of(region + "a", region + "b", region + "c"), zones(fixture.rds()
                .describeDBSubnetGroups(request -> request.dbSubnetGroupName(group)).dbSubnetGroups().getFirst()));
        assertPlacement(describe(fixture, instance), instance.availabilityZone(),
                standby(regionZones(region), instance.availabilityZone()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "us-west-2"})
    void rejectingPrimaryRemovalKeepsEveryInstanceAndTheGroupUnchanged(String region) {
        Fixture fixture = fixture(region);
        String group = group(fixture, fixture.subnets());
        DBInstance first = instance(fixture, group, true);
        DBInstance second = instance(fixture, group, true);
        List<String> remaining = regionZones(region).stream()
                .filter(zone -> !zone.equals(first.availabilityZone())).toList();
        List<String> subnetIds = remaining.stream().map(zone -> subnetInZone(fixture, zone)).toList();

        assertAwsError("SubnetAlreadyInUse", 400, () -> fixture.rds().modifyDBSubnetGroup(request -> request
                .dbSubnetGroupName(group).subnetIds(subnetIds)));

        assertEquals(regionZones(region), zones(fixture.rds()
                .describeDBSubnetGroups(request -> request.dbSubnetGroupName(group)).dbSubnetGroups().getFirst()));
        assertPlacement(describe(fixture, first), first.availabilityZone(),
                standby(regionZones(region), first.availabilityZone()));
        assertPlacement(describe(fixture, second), second.availabilityZone(),
                standby(regionZones(region), second.availabilityZone()));
    }

    @ParameterizedTest
    @CsvSource({"111111111111,us-east-1", "516234008765,us-west-2"})
    void editingOneGroupDoesNotChangeAnotherAccountsOrRegionsSameNamedGroup(String otherAccount, String otherRegion) {
        String region = "us-east-1";
        Fixture owner = fixture(region);
        Fixture other = fixture(otherRegion, otherAccount);
        String name = "placement-" + UUID.randomUUID();
        group(owner, owner.subnets(), name);
        group(other, other.subnets(), name);
        DBInstance owned = instance(owner, name, true);
        DBInstance foreign = instance(other, name, true);
        List<String> remaining = regionZones(region).stream()
                .filter(zone -> !zone.equals(standby(regionZones(region), owned.availabilityZone()))).toList();
        List<String> subnetIds = remaining.stream().map(zone -> subnetInZone(owner, zone)).toList();

        assertAwsError("SubnetAlreadyInUse", 400, () -> owner.rds().modifyDBSubnetGroup(
                request -> request.dbSubnetGroupName(name).subnetIds(subnetIds)));

        assertEquals(regionZones(region), zones(owner.rds().describeDBSubnetGroups(
                request -> request.dbSubnetGroupName(name)).dbSubnetGroups().getFirst()));
        assertPlacement(describe(owner, owned), owned.availabilityZone(),
                standby(regionZones(region), owned.availabilityZone()));
        DBInstance retained = describe(other, foreign);
        assertEquals(regionZones(otherRegion), zones(retained.dbSubnetGroup()));
        assertPlacement(retained, foreign.availabilityZone(), standby(regionZones(otherRegion), foreign.availabilityZone()));
    }

    private Fixture fixture(String region) {
        return fixture(region, ACCOUNT);
    }

    private Fixture fixture(String region, String account) {
        Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.of(region));
        RdsClient rds = rdsClient(region, account);
        cleanup.register(ec2::close);
        cleanup.register(rds::close);
        String vpc = ec2.createVpc(request -> request.cidrBlock("10.72.0.0/16")).vpc().vpcId();
        cleanup.register(() -> ec2.deleteVpc(request -> request.vpcId(vpc)));
        List<String> subnets = List.of(subnet(ec2, vpc, region + "a", "10.72.1.0/24"),
                subnet(ec2, vpc, region + "b", "10.72.2.0/24"), subnet(ec2, vpc, region + "c", "10.72.3.0/24"));
        return new Fixture(rds, subnets);
    }

    private String subnet(Ec2Client ec2, String vpc, String zone, String cidr) {
        String subnet = ec2.createSubnet(request -> request.vpcId(vpc).availabilityZone(zone).cidrBlock(cidr))
                .subnet().subnetId();
        cleanup.register(() -> ec2.deleteSubnet(request -> request.subnetId(subnet)));
        return subnet;
    }

    private String group(Fixture fixture, List<String> subnets) {
        return group(fixture, subnets, "placement-" + UUID.randomUUID());
    }

    private String group(Fixture fixture, List<String> subnets, String name) {
        fixture.rds().createDBSubnetGroup(request -> request.dbSubnetGroupName(name)
                .dbSubnetGroupDescription("placement test").subnetIds(subnets));
        cleanup.register(() -> fixture.rds().deleteDBSubnetGroup(request -> request.dbSubnetGroupName(name)));
        return name;
    }

    private DBInstance instance(Fixture fixture, String group, boolean multiAz) {
        String id = "placement-" + UUID.randomUUID();
        DBInstance created = fixture.rds().createDBInstance(request -> request.dbInstanceIdentifier(id)
                .engine("postgres").dbInstanceClass("db.t3.micro").allocatedStorage(20)
                .masterUsername("dbadmin").masterUserPassword("password123")
                .dbSubnetGroupName(group).multiAZ(multiAz)).dbInstance();
        cleanup.register(() -> fixture.rds().deleteDBInstance(request -> request.dbInstanceIdentifier(id)
                .skipFinalSnapshot(true)));
        return created;
    }

    private static DBInstance describe(Fixture fixture, DBInstance instance) {
        return fixture.rds().describeDBInstances(request -> request.dbInstanceIdentifier(instance.dbInstanceIdentifier()))
                .dbInstances().getFirst();
    }

    private static void assertPlacement(DBInstance instance, String primary, String standby) {
        assertEquals(Boolean.TRUE, instance.multiAZ());
        assertEquals(primary, instance.availabilityZone());
        assertEquals(standby, instance.secondaryAvailabilityZone());
    }

    private static List<String> zones(DBSubnetGroup group) {
        return group.subnets().stream().map(subnet -> subnet.subnetAvailabilityZone().name()).distinct().sorted().toList();
    }

    private static List<String> regionZones(String region) {
        return List.of(region + "a", region + "b", region + "c");
    }

    private static String standby(List<String> zones, String primary) {
        assertTrue(zones.contains(primary), "The primary must belong to the subnet group");
        return zones.stream().filter(zone -> !zone.equals(primary)).findFirst().orElseThrow();
    }

    private static String subnetInZone(Fixture fixture, String zone) {
        return fixture.subnets().get("abc".indexOf(zone.charAt(zone.length() - 1)));
    }

    private record Fixture(RdsClient rds, List<String> subnets) {}
}
