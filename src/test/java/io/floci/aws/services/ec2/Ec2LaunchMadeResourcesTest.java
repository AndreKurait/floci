package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RecordMembers;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Snapshot;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What a launch makes, as IAM reads it before the launch: its instances, of the type, EBS optimization, tenancy and
 * metadata options it gives them, in the zone it is placed in, of that zone's id, and the network interface it makes,
 * where the launch is placed, and each volume its image and block device mappings give it, a fleet's those its
 * overrides define, read without creating defaults or moving what is held.
 */
class Ec2LaunchMadeResourcesTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String IMAGE = "ami-0abcdef1234567890";

    private final InMemoryStorage<String, Vpc> rawVpcs = new InMemoryStorage<>();
    private final InMemoryStorage<String, Subnet> rawSubnets = new InMemoryStorage<>();
    private final InMemoryStorage<String, Snapshot> rawSnapshots = new InMemoryStorage<>();
    private final Ec2Service service = newService();
    private final Ec2StoredResourceArns reader =
            new Ec2StoredResourceArns(service, new RegionResolver(REGION, ACCOUNT));

    @Test
    void aLaunchMakesItsInterfaceInTheSubnetItIsPlacedIn() {
        // A region not given its defaults yet: the first zone's default subnet, which the launch gives it first.
        JsonNode seeding = onlyInterface(Map.of("ImageId", IMAGE));
        assertEquals(List.of(Ec2Service.defaultSubnetId(REGION, "a", ACCOUNT), Ec2Service.defaultVpcId(REGION, ACCOUNT),
                REGION + "a"), interfacePlacement(seeding));
        assertTrue(rawVpcs.keys().isEmpty() && rawSubnets.keys().isEmpty());

        service.ensureDefaultResources(REGION);
        Vpc other = service.createVpc(REGION, "10.20.0.0/16", false);
        Subnet placed = service.createSubnet(REGION, other.getVpcId(), "10.20.1.0/24", REGION + "b");
        assertEquals(List.of(placed.getSubnetId(), other.getVpcId(), REGION + "b"),
                interfacePlacement(onlyInterface(Map.of("ImageId", IMAGE, "SubnetId", placed.getSubnetId()))));
        JsonNode zoned = onlyInterface(Map.of("ImageId", IMAGE, "Placement.AvailabilityZone", REGION + "b"));
        assertEquals(List.of(Ec2Service.defaultSubnetId(REGION, "b", ACCOUNT), Ec2Service.defaultVpcId(REGION, ACCOUNT),
                REGION + "b"), interfacePlacement(zoned));
        assertNull(text(zoned, "NetworkInterfaceId"));

        // Placed on an existing interface, a launch makes none, nor where the subnet it names holds none; nor does
        // another operation.
        assertEquals(List.of(), reader.made("ec2:RunInstances", "network-interface",
                Map.of("ImageId", IMAGE, "NetworkInterface.1.NetworkInterfaceId", "eni-1"), REGION));
        assertEquals(List.of(), reader.made("ec2:RunInstances", "network-interface",
                Map.of("ImageId", IMAGE, "SubnetId", "subnet-0none"), REGION));
        assertEquals(List.of(), reader.made("ec2:CreateFleet", "network-interface", Map.of("ImageId", IMAGE), REGION));
    }

    @Test
    void aLaunchMakesEachVolumeItsImageAndMappingsGiveIt() {
        service.ensureDefaultResources(REGION);
        Snapshot stored = new Snapshot();
        stored.setSnapshotId("snap-legacy");
        stored.setVolumeSize(20);
        stored.setEncrypted(true);
        // Stored before accounts, under the bare key.
        rawSnapshots.put(REGION + "::snap-legacy", stored);
        String before = String.valueOf(rawSnapshots.keys());

        Volume root = volumes(Map.of("ImageId", IMAGE)).getFirst();
        assertFalse(root.isEncrypted());
        assertNull(root.getVolumeId());
        assertEquals(REGION + "a", root.getAvailabilityZone());

        List<Volume> encrypted = volumes(Map.of("ImageId", IMAGE, "Placement.AvailabilityZone", REGION + "b",
                "BlockDeviceMapping.1.DeviceName", "/dev/xvda", "BlockDeviceMapping.1.Ebs.Encrypted", "true"));
        assertEquals(1, encrypted.size());
        assertTrue(encrypted.getFirst().isEncrypted());
        assertEquals(Ec2EbsEncryptionService.AWS_MANAGED_KEY_ALIAS, encrypted.getFirst().getKmsKeyId());
        assertEquals(REGION + "b", encrypted.getFirst().getAvailabilityZone());

        // A data volume from an encrypted snapshot is encrypted, beside the image's root that is not.
        List<Volume> both = volumes(Map.of("ImageId", IMAGE, "BlockDeviceMapping.1.DeviceName", "/dev/sdf",
                "BlockDeviceMapping.1.Ebs.SnapshotId", "snap-legacy"));
        assertEquals(List.of(false, true), both.stream().map(Volume::isEncrypted).toList());
        assertEquals(20, both.get(1).getSize());
        assertEquals(before, String.valueOf(rawSnapshots.keys()));

        // A snapshot the account holds none of refuses the launch, which makes no volume.
        assertEquals(List.of(), volumes(Map.of("ImageId", IMAGE, "BlockDeviceMapping.1.DeviceName", "/dev/sdf",
                "BlockDeviceMapping.1.Ebs.SnapshotId", "snap-none")));

        // Placed on an existing interface, the volumes are in its subnet's zone; placed on one the caller holds none
        // under, the launch is refused and makes none.
        Vpc other = service.createVpc(REGION, "10.20.0.0/16", false);
        Subnet placed = service.createSubnet(REGION, other.getVpcId(), "10.20.1.0/24", REGION + "b");
        String existing = service.createNetworkInterface(REGION, placed.getSubnetId(), null, null, null, List.of(),
                List.of()).getNetworkInterfaceId();
        assertEquals(REGION + "b", volumes(Map.of("ImageId", IMAGE, "NetworkInterface.1.NetworkInterfaceId",
                existing)).getFirst().getAvailabilityZone());
        assertEquals(List.of(), volumes(Map.of("ImageId", IMAGE, "NetworkInterface.1.NetworkInterfaceId",
                "eni-0none")));
    }

    /**
     * A made volume carries as ec2:VolumeIops the IOPS DescribeVolumes will report for it: those provisioned for an
     * io1, io2 or gp3 volume, and a gp2 volume's baseline for its size. A standard, st1 or sc1 volume has none.
     */
    @Test
    void aMadeVolumeCarriesTheIopsItWillHold() {
        service.ensureDefaultResources(REGION);

        assertEquals(100, volumes(Map.of("ImageId", IMAGE)).getFirst().getIops(), "the image's gp2 root");
        assertEquals(300, dataVolume("gp2", null, "100").getIops());
        assertEquals(0, dataVolume("standard", null, "100").getIops());
        assertEquals(0, dataVolume("st1", null, "500").getIops());
        assertEquals(4000, dataVolume("io1", "4000", "100").getIops());
        assertEquals(5000, dataVolume("io2", "5000", "100").getIops());
        assertEquals(3000, dataVolume("gp3", null, "100").getIops(), "gp3's provisioned default");

        Volume held = service.createVolume(REGION, REGION + "a", "gp2", 8, false, 0, null, null, List.of());
        assertEquals(100, service.describeVolumes(REGION, List.of(held.getVolumeId()), Map.of())
                .getFirst().getIops());
    }

    private Volume dataVolume(String type, String iops, String size) {
        Map<String, String> request = new HashMap<>(Map.of("ImageId", IMAGE,
                "BlockDeviceMapping.1.DeviceName", "/dev/sdf", "BlockDeviceMapping.1.Ebs.VolumeType", type,
                "BlockDeviceMapping.1.Ebs.VolumeSize", size));
        if (iops != null) {
            request.put("BlockDeviceMapping.1.Ebs.Iops", iops);
        }
        List<Volume> made = volumes(request);
        return made.getLast();
    }

    @Test
    void aLaunchMakesInstancesOfTheTypeAndEbsOptimizationItGives() {
        JsonNode plain = onlyInstance(Map.of("ImageId", IMAGE));
        assertEquals(List.of("t2.micro", false, "ebs"), keys(plain));
        assertNull(text(plain, "InstanceId"));
        assertEquals(List.of("t3.large", true, "ebs"), keys(onlyInstance(Map.of("ImageId", IMAGE,
                "InstanceType", "t3.large", "EbsOptimized", "true"))));

        // The template's type and EBS optimization where the request gives none of its own, the request's over them.
        LaunchTemplateData data = new LaunchTemplateData();
        data.setImageId(IMAGE);
        data.setInstanceType("m5.large");
        data.setEbsOptimized(true);
        String template = service.createLaunchTemplate(REGION, "made-instance", data, List.of()).getLaunchTemplateId();
        assertEquals(List.of("m5.large", true, "ebs"), keys(onlyInstance(Map.of(
                "LaunchTemplate.LaunchTemplateId", template))));
        assertEquals(List.of("c5.large", false, "ebs"), keys(onlyInstance(Map.of(
                "LaunchTemplate.LaunchTemplateId", template, "InstanceType", "c5.large", "EbsOptimized", "false"))));

        assertEquals(List.of(), reader.made("ec2:CreateFleet", "volume", Map.of("ImageId", IMAGE), REGION));
    }

    @Test
    void aFleetMakesInstancesOfTheTypeEachLaunchItsCapacityReachesGivesThem() {
        LaunchTemplateData data = new LaunchTemplateData();
        data.setImageId(IMAGE);
        data.setInstanceType("m5.large");
        data.setEbsOptimized(true);
        String template = service.createLaunchTemplate(REGION, "made-fleet", data, List.of()).getLaunchTemplateId();
        Map<String, String> fleet = Map.of("LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId",
                template, "LaunchTemplateConfigs.1.Overrides.1.InstanceType", "c5.large",
                "LaunchTemplateConfigs.1.Overrides.2.SubnetId", "subnet-1");

        // The override's type, else the template's, EBS-optimized as the template is, which no override says.
        assertEquals(List.of(List.of("c5.large", true, "ebs"), List.of("m5.large", true, "ebs")),
                fleetInstances(fleet, "2"));
        assertEquals(List.of(List.of("c5.large", true, "ebs")), fleetInstances(fleet, "1"));
        LaunchTemplateData unset = new LaunchTemplateData();
        unset.setImageId(IMAGE);
        unset.setInstanceType("m5.large");
        String unoptimized = service.createLaunchTemplate(REGION, "made-fleet-unoptimized", unset, List.of())
                .getLaunchTemplateId();
        assertEquals(List.of(List.of("m5.large", false, "ebs")), fleetInstances(Map.of(
                "LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId", unoptimized), "1"));
        // A fleet that launches later may come to every launch.
        Map<String, String> lasting = new HashMap<>(fleet);
        for (String type : List.of("maintain", "request", "")) {
            lasting.put("Type", type);
            assertEquals(List.of(List.of("c5.large", true, "ebs"), List.of("m5.large", true, "ebs")),
                    fleetInstances(lasting, "1"));
        }
        assertEquals(List.of(List.of("c5.large", true, "ebs"), List.of("m5.large", true, "ebs")),
                fleetInstances(fleet, "5"));
        // Read before the fleet's own checks, a capacity past any it launches still reads one round of its launches.
        assertEquals(List.of(List.of("c5.large", true, "ebs"), List.of("m5.large", true, "ebs")),
                fleetInstances(fleet, String.valueOf(Integer.MAX_VALUE)));

        // A fleet launching nothing makes nothing: no capacity, one that is no integer, a template the caller holds
        // none of, or a launch of no type.
        assertEquals(List.of(), fleetInstances(fleet, "0"));
        assertEquals(List.of(), fleetInstances(fleet, "two"));
        assertEquals(List.of(), fleetInstances(Map.of(
                "LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId", "lt-0none"), "1"));
        LaunchTemplateData untyped = new LaunchTemplateData();
        untyped.setImageId(IMAGE);
        String plain = service.createLaunchTemplate(REGION, "made-fleet-untyped", untyped, List.of())
                .getLaunchTemplateId();
        assertEquals(List.of(), fleetInstances(Map.of(
                "LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId", template,
                "LaunchTemplateConfigs.2.LaunchTemplateSpecification.LaunchTemplateId", plain), "1"));
    }

    @Test
    void aLaunchMakesItsInstancesWhereItIsPlacedOfTheTenancyItNames() {
        service.ensureDefaultResources(REGION);
        // In its zone, of the id the zone's subnets report.
        assertEquals(List.of(REGION + "a", zoneId("a"), "default"), placement(onlyInstance(Map.of("ImageId", IMAGE))));
        assertEquals(List.of(REGION + "b", zoneId("b"), "dedicated"), placement(onlyInstance(Map.of("ImageId", IMAGE,
                "Placement.AvailabilityZone", REGION + "b", "Placement.Tenancy", "dedicated"))));
        // A launch onto a host is of host tenancy unless it names its own.
        assertEquals("host", placement(onlyInstance(Map.of("ImageId", IMAGE, "Placement.HostId", "h-0one")))
                .getLast());
        // Placed on an interface the caller holds none under, the launch is refused, placed nowhere.
        assertEquals(Arrays.asList(null, null, "default"), placement(onlyInstance(Map.of("ImageId", IMAGE,
                "NetworkInterface.1.NetworkInterfaceId", "eni-0none"))));
    }

    @Test
    void aLaunchMakesItsInstancesOfTheMetadataOptionsItApplies() {
        service.ensureDefaultResources(REGION);
        // The launch default where neither the request nor its template gives any, else the request's own.
        assertEquals("disabled", metadataTags(onlyInstance(Map.of("ImageId", IMAGE))));
        assertEquals("enabled", metadataTags(onlyInstance(Map.of("ImageId", IMAGE,
                "MetadataOptions.InstanceMetadataTags", "enabled"))));
        // Its template's, else the request's own over them.
        String template = service.createLaunchTemplate(REGION, "made-metadata", taggingMetadata(), List.of())
                .getLaunchTemplateId();
        assertEquals("enabled", metadataTags(onlyInstance(Map.of("LaunchTemplate.LaunchTemplateId", template))));
        assertEquals("disabled", metadataTags(onlyInstance(Map.of("LaunchTemplate.LaunchTemplateId", template,
                "MetadataOptions.InstanceMetadataTags", "disabled"))));
    }

    /** The other metadata options too: the launch defaults, an IMDSv2 of its own or of its template over them. */
    @Test
    void aLaunchMakesItsInstancesOfTheTokensTheEndpointAndTheHopsItApplies() {
        service.ensureDefaultResources(REGION);
        LaunchTemplateData.MetadataOptions defaults = LaunchTemplateData.MetadataOptions.launchDefaults();
        assertEquals(List.of(defaults.getHttpTokens(), defaults.getHttpEndpoint(),
                String.valueOf(defaults.getHttpPutResponseHopLimit())),
                metadata(onlyInstance(Map.of("ImageId", IMAGE))));
        assertEquals(List.of("required", "enabled", "3"), metadata(onlyInstance(Map.of("ImageId", IMAGE,
                "MetadataOptions.HttpTokens", "required", "MetadataOptions.HttpPutResponseHopLimit", "3"))));
        LaunchTemplateData data = taggingMetadata();
        data.getMetadataOptions().setHttpTokens("required");
        String template = service.createLaunchTemplate(REGION, "made-tokens", data, List.of()).getLaunchTemplateId();
        assertEquals("required", metadata(onlyInstance(Map.of("LaunchTemplate.LaunchTemplateId", template)))
                .getFirst());
        assertEquals(List.of("optional", "disabled"), metadata(onlyInstance(Map.of(
                "LaunchTemplate.LaunchTemplateId", template, "MetadataOptions.HttpTokens", "optional",
                "MetadataOptions.HttpEndpoint", "disabled"))).subList(0, 2));
    }

    private static List<String> metadata(JsonNode made) {
        return texts(made, "MetadataOptions.HttpTokens", "MetadataOptions.HttpEndpoint",
                "MetadataOptions.HttpPutResponseHopLimit");
    }

    /**
     * Of the market the request names, an empty one naming none, else of its template's, as the launch applies it:
     * an On-Demand Instance has no lifecycle.
     */
    @Test
    void aLaunchMakesItsInstancesFromTheMarketItNames() {
        service.ensureDefaultResources(REGION);
        assertNull(lifecycle(Map.of("ImageId", IMAGE)));
        assertEquals("spot", lifecycle(Map.of("ImageId", IMAGE, "InstanceMarketOptions.MarketType", "spot")));
        LaunchTemplateData data = taggingMetadata();
        LaunchTemplateData.InstanceMarketOptions market = new LaunchTemplateData.InstanceMarketOptions();
        market.setMarketType("spot");
        data.setInstanceMarketOptions(market);
        String template = service.createLaunchTemplate(REGION, "made-spot", data, List.of()).getLaunchTemplateId();
        assertEquals("spot", lifecycle(Map.of("LaunchTemplate.LaunchTemplateId", template)));
        assertEquals("capacity-block", lifecycle(Map.of("LaunchTemplate.LaunchTemplateId", template,
                "InstanceMarketOptions.MarketType", "capacity-block")));
        assertEquals("", lifecycle(Map.of("LaunchTemplate.LaunchTemplateId", template,
                "InstanceMarketOptions.MarketType", "")));
    }

    private String lifecycle(Map<String, String> request) {
        return text(onlyInstance(request), "InstanceLifecycle");
    }

    /** With the profile the request names, else its template's; none where the launch refuses what it names. */
    @Test
    void aLaunchGivesItsInstancesTheProfileItNames() {
        service.ensureDefaultResources(REGION);
        String own = "arn:aws:iam::" + ACCOUNT + ":instance-profile/own";
        String given = "arn:aws:iam::" + ACCOUNT + ":instance-profile/given";
        assertNull(profile(Map.of("ImageId", IMAGE)));
        assertEquals(own, profile(Map.of("ImageId", IMAGE, "IamInstanceProfile.Arn", own)));
        LaunchTemplateData data = taggingMetadata();
        data.setInstanceType("m5.large");
        LaunchTemplateData.IamInstanceProfile profile = new LaunchTemplateData.IamInstanceProfile();
        profile.setArn(given);
        data.setIamInstanceProfile(profile);
        String template = service.createLaunchTemplate(REGION, "made-profile", data, List.of()).getLaunchTemplateId();
        assertEquals(given, profile(Map.of("LaunchTemplate.LaunchTemplateId", template)));
        assertEquals(own, profile(Map.of("LaunchTemplate.LaunchTemplateId", template, "IamInstanceProfile.Arn",
                own)));
        assertNull(profile(Map.of("ImageId", IMAGE, "IamInstanceProfile.Arn", own, "IamInstanceProfile.Name",
                "own")));
        assertEquals(List.of(given), reader.made("ec2:CreateFleet", "instance", Map.of("Type", "instant",
                "LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId", template,
                "TargetCapacitySpecification.TotalTargetCapacity", "1"), REGION).stream()
                .map(made -> text((JsonNode) made, "IamInstanceProfile.Arn")).toList());
    }

    private String profile(Map<String, String> request) {
        return text(onlyInstance(request), "IamInstanceProfile.Arn");
    }

    /**
     * With what the launch says of its public address, on the primary interface or in the parameter of its own, else
     * its template; none where neither says, which leaves it to the subnet. Each further interface with its own.
     */
    @Test
    void aLaunchMakesItsInterfaceWithThePublicAddressItAsksFor() {
        service.ensureDefaultResources(REGION);
        assertNull(publicAddress(Map.of("ImageId", IMAGE)));
        assertEquals("true", publicAddress(Map.of("ImageId", IMAGE, "AssociatePublicIpAddress", "true")));
        assertEquals("false", publicAddress(Map.of("ImageId", IMAGE, "AssociatePublicIpAddress", "true",
                "NetworkInterface.1.AssociatePublicIpAddress", "false")));
        // The primary one is that of device index 0, wherever the request sends it.
        assertEquals(List.of("true", "false"), publicAddresses(Map.of("ImageId", IMAGE,
                "NetworkInterface.1.DeviceIndex", "1", "NetworkInterface.1.AssociatePublicIpAddress", "false",
                "NetworkInterface.2.DeviceIndex", "0", "NetworkInterface.2.AssociatePublicIpAddress", "true")));
        LaunchTemplateData data = taggingMetadata();
        data.setInstanceType("m5.large");
        LaunchTemplateData.NetworkInterface primary = new LaunchTemplateData.NetworkInterface();
        primary.setDeviceIndex(0);
        primary.setAssociatePublicIpAddress(true);
        data.setNetworkInterfaces(List.of(primary));
        String template = service.createLaunchTemplate(REGION, "made-public", data, List.of()).getLaunchTemplateId();
        assertEquals("true", publicAddress(Map.of("LaunchTemplate.LaunchTemplateId", template)));
        assertEquals("false", publicAddress(Map.of("LaunchTemplate.LaunchTemplateId", template,
                "AssociatePublicIpAddress", "false")));
        assertEquals(List.of("true"), reader.launches("ec2:CreateFleet", "launch-template", Map.of("Type", "instant",
                "LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId", template,
                "TargetCapacitySpecification.TotalTargetCapacity", "1"), REGION).getFirst().made()
                .get("network-interface").stream()
                .map(made -> text((JsonNode) made, "AssociatePublicIpAddress")).toList());
    }

    private String publicAddress(Map<String, String> request) {
        return text(onlyInterface(request), "AssociatePublicIpAddress");
    }

    private List<String> publicAddresses(Map<String, String> request) {
        return reader.made("ec2:RunInstances", "network-interface", request, REGION).stream()
                .map(made -> text((JsonNode) made, "AssociatePublicIpAddress")).toList();
    }

    @Test
    void aFleetMakesItsInstancesWhereEachLaunchIsPlacedAndTheVolumesItsOverridesDefine() {
        service.ensureDefaultResources(REGION);
        LaunchTemplateData data = taggingMetadata();
        data.setInstanceType("m5.large");
        String template = service.createLaunchTemplate(REGION, "made-fleet-placed", data, List.of())
                .getLaunchTemplateId();
        Map<String, String> fleet = new HashMap<>(Map.of("Type", "instant",
                "LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId", template,
                "LaunchTemplateConfigs.1.Overrides.1.SubnetId", Ec2Service.defaultSubnetId(REGION, "b", ACCOUNT),
                "LaunchTemplateConfigs.1.Overrides.2.AvailabilityZone", REGION + "c",
                "LaunchTemplateConfigs.1.Overrides.2.BlockDeviceMapping.1.DeviceName", "/dev/sdf",
                "LaunchTemplateConfigs.1.Overrides.2.BlockDeviceMapping.1.Ebs.VolumeSize", "200",
                "TargetCapacitySpecification.TotalTargetCapacity", "2"));
        // Each launch's instance in its override subnet's zone, else its override's zone, of default tenancy, and of
        // its template's metadata options.
        List<JsonNode> instances = reader.made("ec2:CreateFleet", "instance", fleet, REGION).stream()
                .map(JsonNode.class::cast).toList();
        assertEquals(List.of(List.of(REGION + "b", zoneId("b"), "default"), List.of(REGION + "c", zoneId("c"),
                "default")), instances.stream().map(Ec2LaunchMadeResourcesTest::placement).toList());
        assertEquals(List.of("enabled", "enabled"),
                instances.stream().map(Ec2LaunchMadeResourcesTest::metadataTags).toList());
        // The volume the override defines, not its image's root, in its launch's zone.
        List<Object> volumes = reader.made("ec2:CreateFleet", "volume", fleet, REGION);
        assertEquals(1, volumes.size());
        assertEquals(200, ((Volume) volumes.getFirst()).getSize());
        assertEquals(REGION + "c", ((Volume) volumes.getFirst()).getAvailabilityZone());
        // Used as a resource the fleet makes, which has no id until it is made.
        assertEquals(List.of(StoredResourceArns.Used.made()), reader.used("ec2:CreateFleet", "volume", fleet, REGION));
        // A launch past the fleet's capacity defines none.
        fleet.put("TargetCapacitySpecification.TotalTargetCapacity", "1");
        assertEquals(List.of(), reader.made("ec2:CreateFleet", "volume", fleet, REGION));
        assertEquals(List.of(), reader.used("ec2:CreateFleet", "volume", fleet, REGION));
    }

    /**
     * A volume a fleet's override defines is read as every volume a request makes is: with the IOPS it will hold, a
     * gp2 one's for its size, and with the id of its zone.
     */
    @Test
    void aFleetsVolumeIsReadAsIamReadsAVolume() {
        service.ensureDefaultResources(REGION);
        LaunchTemplateData data = taggingMetadata();
        data.setInstanceType("m5.large");
        String template = service.createLaunchTemplate(REGION, "made-fleet-volume", data, List.of())
                .getLaunchTemplateId();
        Map<String, String> fleet = Map.of(
                "LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId", template,
                "LaunchTemplateConfigs.1.Overrides.1.AvailabilityZone", REGION + "c",
                "LaunchTemplateConfigs.1.Overrides.1.BlockDeviceMapping.1.DeviceName", "/dev/sdf",
                "LaunchTemplateConfigs.1.Overrides.1.BlockDeviceMapping.1.Ebs.VolumeSize", "200",
                "LaunchTemplateConfigs.1.Overrides.1.BlockDeviceMapping.1.Ebs.VolumeType", "gp2",
                "TargetCapacitySpecification.TotalTargetCapacity", "1");

        Object made = reader.made("ec2:CreateFleet", "volume", fleet, REGION).getFirst();

        Ec2Service.IamReadVolume read = assertInstanceOf(Ec2Service.IamReadVolume.class, made);
        assertEquals("gp2", read.getVolumeType());
        assertEquals(600, read.getIops());
        assertEquals(zoneId("c"), read.getAvailabilityZoneId());
    }

    /**
     * The volumes a fleet's launch uses beside those its override defines, its image's and its template's, which it
     * is checked on as a launch of its template is, are read as every volume a request makes is: with the IOPS each
     * will hold, and with the id of its zone.
     */
    @Test
    void theVolumesAFleetsLaunchUsesAreReadAsIamReadsAVolume() {
        service.ensureDefaultResources(REGION);
        LaunchTemplateData data = taggingMetadata();
        data.setInstanceType("m5.large");
        String template = service.createLaunchTemplate(REGION, "used-fleet-volume", data, List.of())
                .getLaunchTemplateId();
        Map<String, String> fleet = Map.of(
                "LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId", template,
                "LaunchTemplateConfigs.1.Overrides.1.AvailabilityZone", REGION + "c",
                "TargetCapacitySpecification.TotalTargetCapacity", "1");

        StoredResourceArns.Launch launch = reader.launches("ec2:CreateFleet", "launch-template", fleet, REGION)
                .getFirst();

        assertEquals(List.of(StoredResourceArns.Used.made()), launch.used().get("volume"));
        List<Object> volumes = launch.made().get("volume");
        assertEquals(1, volumes.size(), "the image's root");
        Ec2Service.IamReadVolume read = assertInstanceOf(Ec2Service.IamReadVolume.class, volumes.getFirst());
        assertEquals("gp2", read.getVolumeType());
        assertEquals(100, read.getIops());
        assertEquals(zoneId("c"), read.getAvailabilityZoneId());
    }

    private static List<String> placement(JsonNode made) {
        return texts(made, "Placement.AvailabilityZone", "Placement.AvailabilityZoneId", "Placement.Tenancy");
    }

    private static List<String> texts(JsonNode made, String... members) {
        return Arrays.stream(members).map(member -> text(made, member)).toList();
    }

    /** What IAM reads of the made resource in the botocore member {@code member}, null for nothing. */
    private static String text(JsonNode made, String member) {
        JsonNode value = RecordMembers.member(made, member);
        return value == null || value.isNull() ? null : value.asString();
    }

    private String zoneId(String letter) {
        return service.requireSubnet(REGION, Ec2Service.defaultSubnetId(REGION, letter, ACCOUNT))
                .getAvailabilityZoneId();
    }

    private static String metadataTags(JsonNode made) {
        return text(made, "MetadataOptions.InstanceMetadataTags");
    }

    /** Launch template data of the test image, whose instances' tags are in their metadata. */
    private static LaunchTemplateData taggingMetadata() {
        LaunchTemplateData data = new LaunchTemplateData();
        data.setImageId(IMAGE);
        LaunchTemplateData.MetadataOptions options = new LaunchTemplateData.MetadataOptions();
        options.setInstanceMetadataTags("enabled");
        data.setMetadataOptions(options);
        return data;
    }

    private List<List<Object>> fleetInstances(Map<String, String> configs, String capacity) {
        Map<String, String> request = new HashMap<>(configs);
        request.putIfAbsent("Type", "instant");
        request.put("TargetCapacitySpecification.TotalTargetCapacity", capacity);
        return reader.made("ec2:CreateFleet", "instance", request, REGION).stream()
                .map(made -> {
                    assertNull(text((JsonNode) made, "InstanceId"));
                    return keys((JsonNode) made);
                }).toList();
    }

    private JsonNode onlyInstance(Map<String, String> request) {
        List<Object> made = reader.made("ec2:RunInstances", "instance", request, REGION);
        assertEquals(1, made.size());
        return (JsonNode) made.getFirst();
    }

    private static List<Object> keys(JsonNode made) {
        return List.of(text(made, "InstanceType"), Boolean.valueOf(text(made, "EbsOptimized")),
                text(made, "RootDeviceType"));
    }

    private JsonNode onlyInterface(Map<String, String> request) {
        List<Object> made = reader.made("ec2:RunInstances", "network-interface", request, REGION);
        assertEquals(1, made.size());
        return (JsonNode) made.getFirst();
    }

    /**
     * A launch uses, beside what its request names, the root volume it makes and the network interface it makes
     * where it is placed on none; another operation, or another type, uses none.
     */
    @Test
    void aLaunchUsesTheVolumeAndTheInterfaceItMakes() {
        List<StoredResourceArns.Used> made = List.of(StoredResourceArns.Used.made());
        assertEquals(made, reader.used("ec2:RunInstances", "volume", Map.of("ImageId", IMAGE), REGION));
        assertEquals(made, reader.used("ec2:RunInstances", "network-interface", Map.of("ImageId", IMAGE), REGION));
        assertEquals(List.of(), reader.used("ec2:RunInstances", "network-interface",
                Map.of("ImageId", IMAGE, "NetworkInterface.1.NetworkInterfaceId", "eni-1"), REGION));
        assertEquals(List.of(), reader.used("ec2:RunInstances", "key-pair", Map.of("ImageId", IMAGE), REGION));
        assertEquals(List.of(), reader.used("ec2:CreateFleet", "volume", Map.of("ImageId", IMAGE), REGION));
    }

    /**
     * A launch naming no subnet uses the one it is placed in: its zone's, else the first zone's default subnet, else
     * that of the interface it is placed on. One its request or its template names is read from there, and a launch
     * placed in none is refused, using none.
     */
    @Test
    void aLaunchNamingNoSubnetUsesTheOneItIsPlacedIn() {
        String first = Ec2Service.defaultSubnetId(REGION, "a", ACCOUNT);
        // A region not given its defaults yet: the subnet the launch gives it first.
        assertEquals(List.of(new StoredResourceArns.Used(first)), subnets(Map.of("ImageId", IMAGE)));
        assertTrue(rawVpcs.keys().isEmpty() && rawSubnets.keys().isEmpty());

        service.ensureDefaultResources(REGION);
        Vpc other = service.createVpc(REGION, "10.20.0.0/16", false);
        String own = service.createSubnet(REGION, other.getVpcId(), "10.20.1.0/24", REGION + "b").getSubnetId();
        String existing = service.createNetworkInterface(REGION, own, null, null, null, List.of(), List.of())
                .getNetworkInterfaceId();
        assertEquals(List.of(new StoredResourceArns.Used(first)), subnets(Map.of("ImageId", IMAGE)));
        assertEquals(List.of(new StoredResourceArns.Used(Ec2Service.defaultSubnetId(REGION, "b", ACCOUNT))),
                subnets(Map.of("ImageId", IMAGE, "Placement.AvailabilityZone", REGION + "b")));
        assertEquals(List.of(new StoredResourceArns.Used(own)),
                subnets(Map.of("ImageId", IMAGE, "NetworkInterface.1.NetworkInterfaceId", existing)));

        LaunchTemplateData data = new LaunchTemplateData();
        data.setImageId(IMAGE);
        LaunchTemplateData.NetworkInterface placed = new LaunchTemplateData.NetworkInterface();
        placed.setDeviceIndex(0);
        placed.setSubnetId(own);
        data.setNetworkInterfaces(List.of(placed));
        String template = service.createLaunchTemplate(REGION, "placed", data, List.of()).getLaunchTemplateId();
        for (Map<String, String> none : List.of(Map.of("ImageId", IMAGE, "SubnetId", own),
                Map.of("ImageId", IMAGE, "NetworkInterface.1.SubnetId", own),
                Map.of("LaunchTemplate.LaunchTemplateId", template),
                Map.of("ImageId", IMAGE, "Placement.AvailabilityZone", REGION + "z"),
                Map.of("ImageId", IMAGE, "NetworkInterface.1.NetworkInterfaceId", "eni-0none"))) {
            assertEquals(List.of(), subnets(none), String.valueOf(none));
        }
        assertEquals(List.of(), reader.used("ec2:CreateFleet", "subnet", Map.of("ImageId", IMAGE), REGION));
    }

    private List<StoredResourceArns.Used> subnets(Map<String, String> request) {
        return reader.used("ec2:RunInstances", "subnet", request, REGION);
    }

    private static List<String> interfacePlacement(JsonNode made) {
        return texts(made, "SubnetId", "VpcId", "AvailabilityZone");
    }

    private List<Volume> volumes(Map<String, String> request) {
        return reader.made("ec2:RunInstances", "volume", request, REGION).stream().map(Volume.class::cast).toList();
    }

    private Ec2Service newService() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.Ec2ServiceConfig ec2 = mock(EmulatorConfig.Ec2ServiceConfig.class);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.services()).thenReturn(services);
        when(services.iam()).thenReturn(mock(EmulatorConfig.IamServiceConfig.class));
        when(services.ec2()).thenReturn(ec2);
        when(ec2.mock()).thenReturn(true);
        when(ec2.mockPublicAddresses()).thenReturn(EmulatorConfig.Ec2ServiceConfig.MockPublicAddresses.NONE);
        Ec2ImageCatalog imageCatalog = new Ec2ImageCatalog();
        return new Ec2Service(config, null, mock(Ec2PortForwardManager.class),
                new AmiImageResolver(imageCatalog), imageCatalog,
                new Ec2InstanceTypeCatalog(),
                new AccountAwareStorageBackend<>(rawVpcs, null, ACCOUNT),
                new AccountAwareStorageBackend<>(rawSubnets, null, ACCOUNT), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new AccountAwareStorageBackend<>(rawSnapshots, null, ACCOUNT), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
    }
}
