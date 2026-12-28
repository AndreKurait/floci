package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Tag;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a launch takes from its launch template is what RunInstances applies, and what its authorization reads, so
 * each rule here is the handler's.
 */
class Ec2LaunchTemplateInputsTest {

    private static LaunchTemplateData template() {
        LaunchTemplateData template = new LaunchTemplateData();
        template.setImageId("ami-template");
        template.setKeyName("kp-template");
        LaunchTemplateData.NetworkInterface primary = new LaunchTemplateData.NetworkInterface();
        primary.setDeviceIndex(0);
        primary.setSubnetId("subnet-template");
        primary.setGroups(new ArrayList<>(List.of("sg-template")));
        LaunchTemplateData.NetworkInterface secondary = new LaunchTemplateData.NetworkInterface();
        secondary.setDeviceIndex(1);
        secondary.setSubnetId("subnet-secondary");
        secondary.setNetworkInterfaceId("eni-secondary");
        template.setNetworkInterfaces(new ArrayList<>(List.of(primary, secondary)));
        LaunchTemplateData.Placement placement = new LaunchTemplateData.Placement();
        placement.setGroupName("pg-template");
        template.setPlacement(placement);
        LaunchTemplateData.CapacityReservationTarget target = new LaunchTemplateData.CapacityReservationTarget();
        target.setCapacityReservationResourceGroupArn("arn:aws:resource-groups:us-east-1:000000000000:group/crg");
        LaunchTemplateData.CapacityReservationSpecification capacity =
                new LaunchTemplateData.CapacityReservationSpecification();
        capacity.setCapacityReservationTarget(target);
        template.setCapacityReservationSpecification(capacity);
        return template;
    }

    private static MultivaluedMap<String, String> request(String... pairs) {
        MultivaluedMap<String, String> request = new MultivaluedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            request.putSingle(pairs[i], pairs[i + 1]);
        }
        return request;
    }

    @Test
    void aTemplatesPlacementGroupIsTakenWhereTheRequestNamesNoneAndTheRestOfItsPlacementIsNot() {
        LaunchTemplateData template = template();
        template.getPlacement().setGroupName(" ");
        template.getPlacement().setGroupId("pg-0123456789abcdef0");
        template.getPlacement().setPartitionNumber(2);
        template.getPlacement().setTenancy("host");
        template.getPlacement().setHostId("h-0123456789abcdef0");
        template.getPlacement().setAffinity("host");
        for (MultivaluedMap<String, String> request : List.of(request(),
                request("Placement.GroupName", "", "Placement.GroupId", " ", "Placement.Tenancy", "dedicated"))) {
            LaunchTemplateData.Placement taken = Ec2LaunchTemplateInputs.taken(template, request).getPlacement();
            assertEquals("pg-0123456789abcdef0", taken.getGroupId());
            assertEquals(2, taken.getPartitionNumber());
            assertNull(taken.getTenancy());
            assertNull(taken.getHostId());
            assertNull(taken.getAffinity());
        }
        for (String own : List.of("Placement.GroupName", "Placement.GroupId")) {
            assertNull(Ec2LaunchTemplateInputs.taken(template, request(own, "pg-own")).getPlacement(), own);
        }
        template.getPlacement().setGroupId(null);
        assertNull(Ec2LaunchTemplateInputs.taken(template, request()).getPlacement());
    }

    @Test
    void aLaunchGivingNothingTakesTheResourcesTheHandlerAppliesAndNoOthers() {
        LaunchTemplateData taken = Ec2LaunchTemplateInputs.taken(template(), request());
        assertEquals("ami-template", taken.getImageId());
        assertEquals("kp-template", taken.getKeyName());
        // The interfaces' groups are the launch's own groups, so they travel there and not on the interface.
        assertEquals(List.of("sg-template"), taken.getSecurityGroupIds());
        assertEquals(2, taken.getNetworkInterfaces().size());
        assertEquals("subnet-template", taken.primaryNetworkInterface().getSubnetId());
        assertTrue(taken.primaryNetworkInterface().getGroups().isEmpty());
        assertEquals("eni-secondary", taken.getNetworkInterfaces().getLast().getNetworkInterfaceId());
        assertEquals("pg-template", taken.getPlacement().getGroupName());
        assertEquals("arn:aws:resource-groups:us-east-1:000000000000:group/crg", taken
                .getCapacityReservationSpecification().getCapacityReservationTarget()
                .getCapacityReservationResourceGroupArn());
    }

    @Test
    void aBlankValueOrAListNumberedPastOneIsNotTheRequestsOwn() {
        LaunchTemplateData taken = Ec2LaunchTemplateInputs.taken(template(),
                request("ImageId", "", "KeyName", " ", "SecurityGroupId.2", "sg-gap"));
        assertEquals("ami-template", taken.getImageId());
        assertEquals("kp-template", taken.getKeyName());
        assertEquals(List.of("sg-template"), taken.getSecurityGroupIds());
        // The SDK's own spelling of the list is not the wire name the handler reads.
        assertEquals(List.of("sg-template"), Ec2LaunchTemplateInputs.taken(template(),
                request("SecurityGroupIds.1", "sg-forged")).getSecurityGroupIds());
    }

    @Test
    void whatTheRequestGivesItselfIsNotTaken() {
        LaunchTemplateData taken = Ec2LaunchTemplateInputs.taken(template(), request("ImageId", "ami-own",
                "KeyName", "kp-own", "SecurityGroupId.1", "sg-own",
                "CapacityReservationSpecification.CapacityReservationPreference", "none"));
        assertNull(taken.getImageId());
        assertNull(taken.getKeyName());
        assertTrue(taken.getSecurityGroupIds().isEmpty());
        assertNull(taken.getCapacityReservationSpecification());
        // The primary interface still places the launch; its groups were never taken.
        assertEquals("subnet-template", taken.primaryNetworkInterface().getSubnetId());
    }

    /**
     * The template's mappings are taken as the launch merges them, those of a device the request maps to a snapshot
     * of its own aside: the request's own snapshot is read from the request.
     */
    @Test
    void aLaunchTakesTheTemplatesMappingsSaveThoseItGivesASnapshotOfItsOwn() {
        LaunchTemplateData template = template();
        template.setBlockDeviceMappings(List.of(mapping("/dev/sdf", "snap-f"), mapping("/dev/sdg", "snap-g"),
                mapping("/dev/sdh", "snap-h")));
        assertEquals(List.of("snap-f", "snap-g", "snap-h"),
                snapshots(Ec2LaunchTemplateInputs.taken(template, request())));
        // A size alone keeps the template's snapshot, a snapshot replaces it, and no device drops the volume; a
        // device the template does not map, spelled as the template's ("sdh"), is merged into it.
        LaunchTemplateData taken = Ec2LaunchTemplateInputs.taken(template, request(
                "BlockDeviceMapping.1.DeviceName", "/dev/sdf", "BlockDeviceMapping.1.Ebs.VolumeSize", "20",
                "BlockDeviceMapping.2.DeviceName", "/dev/sdg", "BlockDeviceMapping.2.NoDevice", "",
                "BlockDeviceMapping.3.DeviceName", "sdh", "BlockDeviceMapping.3.Ebs.SnapshotId", "snap-own"));
        assertEquals(Arrays.asList("snap-f", null), snapshots(taken));
        // Mappings the launch refuses, a device named twice, make no volume and give no snapshot.
        assertTrue(Ec2LaunchTemplateInputs.taken(template, request(
                "BlockDeviceMapping.1.DeviceName", "/dev/sdk", "BlockDeviceMapping.1.Ebs.VolumeSize", "8",
                "BlockDeviceMapping.2.DeviceName", "/dev/sdk", "BlockDeviceMapping.2.Ebs.VolumeSize", "9"))
                .getBlockDeviceMappings().isEmpty());
    }

    private static LaunchTemplateData.BlockDeviceMapping mapping(String device, String snapshot) {
        LaunchTemplateData.BlockDeviceMapping mapping = new LaunchTemplateData.BlockDeviceMapping();
        mapping.setDeviceName(device);
        LaunchTemplateData.Ebs ebs = new LaunchTemplateData.Ebs();
        ebs.setSnapshotId(snapshot);
        mapping.setEbs(ebs);
        return mapping;
    }

    private static List<String> snapshots(LaunchTemplateData taken) {
        return taken.getBlockDeviceMappings().stream()
                .map(mapping -> mapping.getEbs() == null ? null : mapping.getEbs().getSnapshotId()).toList();
    }

    @Test
    void anInterfaceOfTheRequestsReplacesTheTemplatesButOnlyThePrimaryGivesGroups() {
        // A secondary interface of the request's, with no groups: the template's interfaces do not place the launch,
        // and its groups are still the launch's.
        LaunchTemplateData secondary = Ec2LaunchTemplateInputs.taken(template(),
                request("NetworkInterface.1.DeviceIndex", "1", "NetworkInterface.1.SubnetId", "subnet-own",
                        "NetworkInterface.1.SecurityGroupId.1", "sg-secondary"));
        assertTrue(secondary.getNetworkInterfaces().isEmpty());
        assertEquals(List.of("sg-template"), secondary.getSecurityGroupIds());
        // A primary interface of the request's with its groups gives the launch those.
        LaunchTemplateData primary = Ec2LaunchTemplateInputs.taken(template(),
                request("NetworkInterface.1.DeviceIndex", "00", "NetworkInterface.1.SecurityGroupId.1", "sg-own"));
        assertTrue(primary.getNetworkInterfaces().isEmpty());
        assertTrue(primary.getSecurityGroupIds().isEmpty());
    }

    /** The groups of an interface are its own: those of another than the primary one are not the launch's. */
    @Test
    void eachInterfaceOfTheTemplateKeepsItsOwnGroups() {
        LaunchTemplateData template = template();
        LaunchTemplateData.NetworkInterface second = template.getNetworkInterfaces().getLast();
        second.setNetworkInterfaceId(null);
        second.setGroups(new ArrayList<>(List.of("sg-secondary")));
        LaunchTemplateData.NetworkInterface withoutAddress = new LaunchTemplateData.NetworkInterface();
        withoutAddress.setDeviceIndex(2);
        withoutAddress.setInterfaceType("efa-only");
        template.setNetworkInterfaces(new ArrayList<>(List.of(second, withoutAddress,
                template.primaryNetworkInterface())));
        for (LaunchTemplateData taken : List.of(Ec2LaunchTemplateInputs.taken(template, request()),
                Ec2LaunchTemplateInputs.fleetTaken(template, Ec2LaunchTemplateInputs.FleetOverride.NONE))) {
            assertEquals(List.of("sg-template"), taken.getSecurityGroupIds());
            assertEquals(List.of("subnet-template", "subnet-secondary"), taken.getNetworkInterfaces().stream()
                    .map(LaunchTemplateData.NetworkInterface::getSubnetId).toList());
            assertEquals(List.of("sg-secondary"), taken.getNetworkInterfaces().getLast().getGroups());
        }
    }

    /** A launch and its authorization find the primary interface at number 1, wherever the request lists it. */
    @Test
    void aRequestsPrimaryInterfaceIsReadFirst() {
        MultivaluedMap<String, String> request = Ec2LaunchTemplateInputs.primaryFirst(request(
                "NetworkInterface.1.DeviceIndex", "1", "NetworkInterface.1.SubnetId", "subnet-second",
                "NetworkInterface.1.SecurityGroupId.1", "sg-second", "NetworkInterface.2.DeviceIndex", "0",
                "NetworkInterface.2.SubnetId", "subnet-first", "NetworkInterface.3.DeviceIndex", "2",
                "NetworkInterface.3.NetworkInterfaceId", "eni-third", "SubnetId", "subnet-own"));
        assertEquals("subnet-first", request.getFirst("NetworkInterface.1.SubnetId"));
        assertEquals("subnet-own", request.getFirst("SubnetId"));
        List<LaunchTemplateData.NetworkInterface> further = Ec2LaunchTemplateInputs.furtherInterfaces(request);
        assertEquals(Arrays.asList("subnet-second", null), further.stream()
                .map(LaunchTemplateData.NetworkInterface::getSubnetId).toList());
        assertEquals(List.of("sg-second"), further.getFirst().getGroups());
        assertEquals("eni-third", further.getLast().getNetworkInterfaceId());
        assertEquals(List.of(1, 2), Ec2LaunchTemplateInputs.furtherNetworkInterfaces(request).stream()
                .map(LaunchTemplateData.NetworkInterface::getDeviceIndex).toList());
        // An interface without an index at number 1 is the primary one.
        assertEquals("subnet-plain", Ec2LaunchTemplateInputs.primaryFirst(request("NetworkInterface.1.SubnetId",
                "subnet-plain", "NetworkInterface.2.DeviceIndex", "1")).getFirst("NetworkInterface.1.SubnetId"));
    }

    /** The authorization reads the interfaces from number 1 to the first missing one, and the launch no others. */
    @Test
    void aRequestsInterfacesEndAtTheFirstMissingNumber() {
        for (String unread : List.of("NetworkInterface.3", "NetworkInterface.member.1", "NetworkInterface.member.2",
                "NetworkInterface.0")) {
            MultivaluedMap<String, String> request = Ec2LaunchTemplateInputs.primaryFirst(request(
                    "NetworkInterface.1.DeviceIndex", "1", "NetworkInterface.1.SubnetId", "subnet-read",
                    unread + ".DeviceIndex", "0", unread + ".SubnetId", "subnet-unread"));
            assertEquals("subnet-read", request.getFirst("NetworkInterface.1.SubnetId"), unread);
            assertEquals(List.of(), Ec2LaunchTemplateInputs.furtherInterfaces(request), unread);
            assertEquals(List.of(), Ec2LaunchTemplateInputs.furtherNetworkInterfaces(request), unread);
        }
        MultivaluedMap<String, String> withoutFirst = Ec2LaunchTemplateInputs.primaryFirst(request(
                "NetworkInterface.2.DeviceIndex", "0", "NetworkInterface.2.SubnetId", "subnet-unread"));
        assertNull(withoutFirst.getFirst("NetworkInterface.1.SubnetId"));
        assertEquals(List.of(), Ec2LaunchTemplateInputs.furtherInterfaces(withoutFirst));
    }

    @Test
    void aLaunchOntoAnExistingInterfaceTakesNoGroupsNorSubnetFromTheTemplate() {
        // The request's existing interface brings its own groups.
        LaunchTemplateData requested = Ec2LaunchTemplateInputs.taken(template(),
                request("NetworkInterface.1.DeviceIndex", "0", "NetworkInterface.1.NetworkInterfaceId", "eni-own"));
        assertTrue(requested.getSecurityGroupIds().isEmpty());
        assertTrue(requested.getNetworkInterfaces().isEmpty());
        // So does the template's, and its subnet is the interface's, not the one the template names beside it.
        LaunchTemplateData template = template();
        template.primaryNetworkInterface().setNetworkInterfaceId("eni-template");
        LaunchTemplateData taken = Ec2LaunchTemplateInputs.taken(template, request());
        assertTrue(taken.getSecurityGroupIds().isEmpty());
        assertEquals("eni-template", taken.primaryNetworkInterface().getNetworkInterfaceId());
        assertNull(taken.primaryNetworkInterface().getSubnetId());
    }

    /** The tags of the template go to what the launch makes, so none to a network interface that is there already. */
    @Test
    void aLaunchTakesTheTagsOfWhatItMakes() {
        LaunchTemplateData template = template();
        template.setTagSpecifications(List.of(tags("instance"), tags("volume"), tags("network-interface")));
        assertEquals(List.of("instance", "volume", "network-interface"),
                tagged(Ec2LaunchTemplateInputs.taken(template, request())));
        assertEquals(List.of("instance", "volume"), tagged(Ec2LaunchTemplateInputs.taken(template,
                request("NetworkInterface.1.NetworkInterfaceId", "eni-own"))));
        assertEquals(List.of("instance", "volume", "network-interface"), tagged(Ec2LaunchTemplateInputs.fleetTaken(
                template, Ec2LaunchTemplateInputs.FleetOverride.NONE)));
        template.primaryNetworkInterface().setNetworkInterfaceId("eni-template");
        assertEquals(List.of("instance", "volume"), tagged(Ec2LaunchTemplateInputs.taken(template, request())));
        assertEquals(List.of("instance", "volume", "network-interface"), tagged(Ec2LaunchTemplateInputs.taken(
                template, request("NetworkInterface.1.SubnetId", "subnet-own"))));
        // An interface made beside the existing one gets them.
        assertEquals(List.of("instance", "volume", "network-interface"), tagged(Ec2LaunchTemplateInputs.taken(
                template, request("NetworkInterface.1.NetworkInterfaceId", "eni-own", "NetworkInterface.2.SubnetId",
                        "subnet-own"))));
        template.getNetworkInterfaces().getLast().setNetworkInterfaceId(null);
        assertEquals(List.of("instance", "volume", "network-interface"),
                tagged(Ec2LaunchTemplateInputs.taken(template, request())));
    }

    private static LaunchTemplateData.TagSpecification tags(String type) {
        return new LaunchTemplateData.TagSpecification(type, List.of(new Tag("team", "blue")));
    }

    private static List<String> tagged(LaunchTemplateData taken) {
        return taken.getTagSpecifications().stream().map(LaunchTemplateData.TagSpecification::getResourceType)
                .toList();
    }

    /**
     * A fleet's launch takes from its config's template what the fleet applies: the image and the primary interface's
     * subnet where the override gives none, its key pair, groups and capacity reservation whatever the override
     * gives, and nothing of an interface the template names to place the launch on.
     */
    @Test
    void aFleetsLaunchTakesWhatTheFleetAppliesFromItsTemplate() {
        LaunchTemplateData taken = Ec2LaunchTemplateInputs.fleetTaken(template(),
                Ec2LaunchTemplateInputs.FleetOverride.NONE);
        assertEquals("ami-template", taken.getImageId());
        assertEquals("kp-template", taken.getKeyName());
        assertEquals(List.of("sg-template"), taken.getSecurityGroupIds());
        assertEquals(1, taken.getNetworkInterfaces().size());
        assertEquals("subnet-template", taken.primaryNetworkInterface().getSubnetId());
        assertNull(taken.primaryNetworkInterface().getNetworkInterfaceId());
        assertNull(taken.getPlacement());
        assertEquals("arn:aws:resource-groups:us-east-1:000000000000:group/crg", taken
                .getCapacityReservationSpecification().getCapacityReservationTarget()
                .getCapacityReservationResourceGroupArn());
        // The template's mappings, as the fleet's launch merges its override's over them, those of a device the
        // override maps to a snapshot of its own aside.
        LaunchTemplateData mapped = template();
        mapped.setBlockDeviceMappings(List.of(mapping("/dev/sdf", "snap-f"), mapping("/dev/sdg", "snap-g")));
        assertEquals(List.of("snap-f", "snap-g"), snapshots(Ec2LaunchTemplateInputs.fleetTaken(mapped,
                Ec2LaunchTemplateInputs.FleetOverride.NONE)));
        LaunchTemplateData.BlockDeviceMapping sized = mapping("/dev/sdf", null);
        sized.getEbs().setVolumeSize(20);
        assertEquals(List.of("snap-f"), snapshots(Ec2LaunchTemplateInputs.fleetTaken(mapped,
                new Ec2LaunchTemplateInputs.FleetOverride(null, null, null, null,
                        List.of(sized, mapping("sdg", "snap-own"))))));

        LaunchTemplateData overridden = Ec2LaunchTemplateInputs.fleetTaken(template(),
                new Ec2LaunchTemplateInputs.FleetOverride("t3.micro", "ami-own", "subnet-own", null));
        assertNull(overridden.getImageId());
        assertTrue(overridden.getNetworkInterfaces().isEmpty());
        assertEquals("kp-template", overridden.getKeyName());
        // A blank override is none.
        assertEquals("ami-template", Ec2LaunchTemplateInputs.fleetTaken(template(),
                new Ec2LaunchTemplateInputs.FleetOverride(null, " ", "", null)).getImageId());
    }

    /**
     * A fleet's configs are read from 1 to the first the request sends nothing of, each with its overrides from 1 to
     * the first giving none of an instance type, an image, a subnet, an availability zone and a block device mapping, as
     * the fleet launches them; a config giving no override launches once, with none.
     */
    @Test
    void aFleetsConfigsAndOverridesAreReadAsTheFleetLaunchesThem() {
        List<Ec2LaunchTemplateInputs.FleetConfig> configs = Ec2LaunchTemplateInputs.fleetConfigs(request(
                "LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId", "lt-1",
                "LaunchTemplateConfigs.1.LaunchTemplateSpecification.Version", "2",
                "LaunchTemplateConfigs.1.Overrides.1.InstanceType", "t3.micro",
                "LaunchTemplateConfigs.1.Overrides.2.SubnetId", "subnet-2",
                "LaunchTemplateConfigs.1.Overrides.3.MaxPrice", "0.1",
                "LaunchTemplateConfigs.1.Overrides.5.ImageId", "ami-past-a-gap",
                "LaunchTemplateConfigs.2.LaunchTemplateSpecification.LaunchTemplateName", "web",
                "LaunchTemplateConfigs.4.LaunchTemplateSpecification.LaunchTemplateId", "lt-past-a-gap"));
        assertEquals(2, configs.size());
        assertEquals("lt-1", configs.getFirst().launchTemplateId());
        assertEquals("2", configs.getFirst().version());
        assertEquals(List.of(new Ec2LaunchTemplateInputs.FleetOverride("t3.micro", null, null, null),
                new Ec2LaunchTemplateInputs.FleetOverride(null, null, "subnet-2", null),
                new Ec2LaunchTemplateInputs.FleetOverride(null, null, null, null, List.of(), null, null, "0.1")),
                configs.getFirst().launches());
        assertEquals("web", configs.getLast().launchTemplateName());
        assertEquals(List.of(Ec2LaunchTemplateInputs.FleetOverride.NONE), configs.getLast().launches());
        // ModifyFleet's name for its list is not CreateFleet's.
        assertTrue(Ec2LaunchTemplateInputs.fleetConfigs(request(
                "LaunchTemplateConfig.1.LaunchTemplateSpecification.LaunchTemplateId", "lt-1")).isEmpty());
    }

    /** An override's block device mappings are read with it, as the fleet merges them over its template's. */
    @Test
    void aFleetOverridesBlockDeviceMappingsAreReadWithIt() {
        List<Ec2LaunchTemplateInputs.FleetOverride> launches = Ec2LaunchTemplateInputs.fleetConfigs(request(
                "LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId", "lt-1",
                "LaunchTemplateConfigs.1.Overrides.1.InstanceType", "t3.micro",
                "LaunchTemplateConfigs.1.Overrides.2.BlockDeviceMapping.1.DeviceName", "/dev/sdf",
                "LaunchTemplateConfigs.1.Overrides.2.BlockDeviceMapping.1.Ebs.VolumeSize", "200"))
                .getFirst().launches();
        // An override giving only mappings is one too.
        assertEquals(2, launches.size());
        assertTrue(launches.getFirst().blockDeviceMappings().isEmpty());
        LaunchTemplateData.BlockDeviceMapping mapping = launches.getLast().blockDeviceMappings().getFirst();
        assertEquals("/dev/sdf", mapping.getDeviceName());
        assertEquals(200, mapping.getEbs().getVolumeSize());
    }

    /** A fleet launches its launches in turn until its capacity, each of its override's type, else its template's. */
    @Test
    void aFleetMakesItsLaunchesInTurnEachOfItsOverridesTypeElseItsTemplates() {
        List<String> launches = List.of("a", "b", "c");
        assertEquals(List.of("a", "b", "c", "a", "b"), IntStream.range(0, 5)
                .mapToObj(instance -> Ec2LaunchTemplateInputs.fleetLaunchAt(launches, instance)).toList());

        LaunchTemplateData template = new LaunchTemplateData();
        template.setInstanceType("m5.large");
        assertEquals("c5.large", Ec2LaunchTemplateInputs.fleetInstanceType(template,
                new Ec2LaunchTemplateInputs.FleetOverride("c5.large", null, null, null)));
        assertEquals("m5.large", Ec2LaunchTemplateInputs.fleetInstanceType(template,
                new Ec2LaunchTemplateInputs.FleetOverride(" ", null, "subnet-1", null)));
        assertEquals("m5.large", Ec2LaunchTemplateInputs.fleetInstanceType(template,
                Ec2LaunchTemplateInputs.FleetOverride.NONE));
    }
}
