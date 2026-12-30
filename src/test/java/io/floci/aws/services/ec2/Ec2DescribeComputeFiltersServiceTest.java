package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.Address;
import io.floci.aws.services.ec2.model.BlockDeviceMapping;
import io.floci.aws.services.ec2.model.CapacityReservation;
import io.floci.aws.services.ec2.model.EbsBlockDevice;
import io.floci.aws.services.ec2.model.Host;
import io.floci.aws.services.ec2.model.Image;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Snapshot;
import io.floci.aws.services.ec2.model.SpotInstanceRequest;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.ec2.model.VolumeAttachment;
import io.floci.aws.services.ec2.model.VolumeModification;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.AbstractMap.SimpleEntry;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Stream;

import static io.floci.aws.services.ec2.Ec2FilteredCall.filters;
import static io.floci.aws.services.ec2.Ec2FilteredCall.within;
import static io.floci.aws.testing.Ec2ServiceFixtures.ACCOUNT;
import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeConfig;
import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * The filters of the describe calls for instances, what they are launched from and their volumes, each answered from
 * what the resource stores or, where Floci has only one possible value, from that value: a filter that does not match a
 * resource must leave it out, not return every one, as a script that filters and then stops or terminates what it found
 * depends on. The names are those of the Filter.N list on the page of each call in the
 * <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_Operations.html">EC2 API reference</a>.
 */
class Ec2DescribeComputeFiltersServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ZONE_A = "us-east-1a";
    private static final String ZONE_B = "us-east-1b";
    private static final String IMAGE = "ami-1234567890abcdef0";
    private static final String NO_SUCH_ACCOUNT = "999999999999";
    // The shape the responses write a timestamp in, which a filter value is compared with.
    private static final DateTimeFormatter RESPONSE_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private final MutableClock clock = new MutableClock();
    private final Ec2Service service = mockModeService(clock);

    private Volume volume(String zone, int size) {
        return service.createVolume(REGION, zone, "gp3", size, false, 0, null, null, List.of());
    }

    private Volume multiAttachVolume() {
        Volume volume = service.createVolume(REGION, ZONE_A, "io2", 8, false, 3000, null, null, List.of());
        setMultiAttach(volume, true);
        return volume;
    }

    private VolumeModification setMultiAttach(Volume volume, boolean enabled) {
        return service.modifyVolume(REGION, volume.getVolumeId(), null, null, null, null, enabled, false);
    }

    @Nested
    class CapacityReservationsHostsAndSpotRequests extends Ec2FilterContract {

        private String subnetId;
        private SecurityGroup group;
        private SpotInstanceRequest cheap;
        private SpotInstanceRequest dear;
        private CapacityReservation open;
        private CapacityReservation targeted;
        private Instant targetedEnd;
        private Host plain;
        private Host autoPlaced;

        private final Ec2FilteredCall<SpotInstanceRequest> spots = call(
                withTag(Ec2Service.DESCRIBE_SPOT_INSTANCE_REQUESTS_FILTER_NAMES),
                filters -> service.describeSpotInstanceRequests(REGION, List.of(), filters),
                SpotInstanceRequest::getSpotInstanceRequestId);
        private final Ec2FilteredCall<CapacityReservation> reservations = call(
                withTag(Ec2Service.DESCRIBE_CAPACITY_RESERVATIONS_FILTER_NAMES),
                filters -> service.describeCapacityReservations(REGION, List.of(), filters),
                CapacityReservation::getCapacityReservationId);
        private final Ec2FilteredCall<Host> hosts = call(withTag(Ec2Service.DESCRIBE_HOSTS_FILTER_NAMES),
                filters -> service.describeHosts(REGION, List.of(), filters), Host::getHostId);

        @BeforeEach
        void createFixtures() {
            String vpcId = service.createVpc(REGION, "10.70.0.0/16", false).getVpcId();
            subnetId = service.createSubnet(REGION, vpcId, "10.70.1.0/24", ZONE_A).getSubnetId();
            group = service.createSecurityGroup(REGION, "spot-filters", "Spot filters", vpcId);
            cheap = service.requestSpotInstances(REGION, "0.05", 1, "one-time", null, "ami-test", "t3.micro", null,
                    subnetId, List.of(group.getGroupId()), null, null, List.of(new Tag("Name", "cheap")), List.of(),
                    null).getFirst();
            dear = service.requestSpotInstances(REGION, "0.07", 1, "persistent", null, "ami-test", "t3.small", null,
                    subnetId, List.of(), null, null, List.of(), List.of(), null).getFirst();
            service.cancelSpotInstanceRequests(REGION, List.of(dear.getSpotInstanceRequestId()), false);

            targetedEnd = Instant.parse("2099-01-01T00:00:00Z");
            open = service.createCapacityReservation(REGION, "t3.micro", "Linux/UNIX", ZONE_A, null, 2, null, null,
                    null, null, null, null, null, null);
            targeted = service.createCapacityReservation(REGION, "t3.small", "Windows", ZONE_B, null, 1, null, null,
                    null, "limited", targetedEnd, "targeted", null, null);

            plain = service.allocateHosts(REGION, ZONE_A, "c5.large", null, 1, null, null, null, null, null)
                    .getFirst();
            autoPlaced = service.allocateHosts(REGION, ZONE_B, "m5.large", null, 1, "on", null, null, null, null)
                    .getFirst();
            service.releaseHost(REGION, autoPlaced.getHostId());
        }

        @Test
        void eachFilterFindsTheSpotRequestsThatHaveTheValue() {
            List<SpotInstanceRequest> both = List.of(cheap, dear);

            spots.filter("type").finds(dear, "persistent").finds(cheap, "one-time");
            spots.filter("spot-price").finds(cheap, "0.05");
            spots.filter("state").finds(cheap, "active").finds(dear, "cancelled");
            spots.filter("instance-id").finds(cheap, cheap.getInstanceId());
            spots.filter("product-description").finds(both, "Linux/UNIX");
            spots.filter("launch.instance-type").finds(dear, "t3.small");
            spots.filter("launch.image-id").finds(both, "ami-test");
            spots.filter("network-interface.subnet-id").finds(both, subnetId);
            spots.filter("launch.group-id").finds(cheap, group.getGroupId());
            spots.filter("launch.group-name").finds(cheap, group.getGroupName());
            spots.filter("status-code").finds(cheap, "fulfilled").finds(dear, "request-canceled-and-instance-running");
            spots.filter("status-message").finds(cheap, "Your Spot Instance request is fulfilled.");
            spots.filter("tag:Name").finds(cheap, "cheap");
            spots.filter("tag-key").finds(cheap, "Name");
            spots.filter("tag-value").finds(cheap, "cheap");
            assertTrue(spots.found("create-time", RESPONSE_TIME.format(cheap.getCreateTime()))
                    .contains(cheap.getSpotInstanceRequestId()));
            spots.filter("create-time").findsNothing("2000-01-01T00:00:00.000Z");
            // The names of what a request does not store.
            for (String name : List.of("availability-zone-group", "fault-code", "fault-message", "launch-group",
                    "launch.kernel-id", "launch.ramdisk-id", "launch.monitoring-enabled",
                    "launched-availability-zone", "network-interface.description", "valid-from", "valid-until")) {
                spots.filter(name).findsNothing("*");
            }
        }

        @Test
        void eachFilterFindsTheReservationsThatHaveTheValue() {
            List<CapacityReservation> both = List.of(open, targeted);

            reservations.filter("instance-match-criteria").finds(targeted, "targeted").finds(open, "open");
            reservations.filter("end-date-type").finds(targeted, "limited").finds(open, "unlimited");
            reservations.filter("end-date").finds(targeted, RESPONSE_TIME.format(targetedEnd));
            assertTrue(reservations.found("start-date", RESPONSE_TIME.format(open.getStartDate()))
                    .contains(open.getCapacityReservationId()));
            reservations.filter("start-date").findsNothing("2000-01-01T00:00:00.000Z");
            reservations.filter("instance-type").finds(open, "t3.micro");
            reservations.filter("instance-platform").finds(targeted, "Windows");
            reservations.filter("availability-zone").finds(targeted, ZONE_B);
            reservations.filter("owner-id").finds(both, open.getOwnerId());
            reservations.filter("tenancy").finds(both, "default");
            reservations.filter("state").finds(both, "active");
            // Neither is on an Outpost or in a placement group.
            reservations.filter("outpost-arn").findsNothing("*");
            reservations.filter("placement-group-arn").findsNothing("*");
        }

        @Test
        void eachFilterFindsTheHostsThatHaveTheValue() {
            hosts.filter("auto-placement").finds(autoPlaced, "on").finds(plain, "off");
            hosts.filter("availability-zone").finds(plain, ZONE_A);
            hosts.filter("instance-type").finds(autoPlaced, "m5.large");
            hosts.filter("state").finds(autoPlaced, "released").finds(plain, "available");
            // The names of what a host does not store.
            hosts.filter("client-token").findsNothing("*");
            hosts.filter("host-reservation-id").findsNothing("*");
        }
    }

    @Nested
    class Images extends Ec2FilterContract {

        private static final String CATALOG_AMAZON_LINUX_2 = "ami-0abcdef1234567890";
        private static final String CATALOG_AMAZON_LINUX_2023 = "ami-0abcdef1234567891";

        // The fixture's catalog is a mock with no images, so the catalog's own images are read through this one.
        private final Ec2Service catalogService = new Ec2Service(mockModeConfig(), mock(Ec2ContainerManager.class),
                mock(Ec2PortForwardManager.class), mock(AmiImageResolver.class), new Ec2ImageCatalog(),
                new Ec2InstanceTypeCatalog(), new InMemoryStorageFactory(ACCOUNT));

        // Three registered images the filters below tell apart. Each lookup is scoped to the caller's own images with
        // Owner.1=self and to these three with an image-id filter, which also joins two filters.
        //   alpha: x86_64, root /dev/xvda; /dev/xvda snap, 8 GiB gp3, deleted on termination, not encrypted;
        //          /dev/sdb 100 GiB io1, kept on termination; tagged Team=blue
        //   beta:  arm64, root /dev/sda1; /dev/sda1 20 GiB gp2, kept on termination, encrypted; no description given
        //   bare:  x86_64, root /dev/sda1 by default; no block device mapping
        private Image alpha;
        private Image beta;
        private Image bare;

        private final Ec2FilteredCall<Image> images = new Ec2FilteredCall<>(Set.of(),
                filters -> service.describeImages(REGION, List.of(), List.of("self"), within(filters, "image-id",
                        alpha.getImageId(), beta.getImageId(), bare.getImageId())), Image::getImageId);
        private final Ec2FilteredCall<String> catalogImages = new Ec2FilteredCall<>(Set.of(),
                filters -> catalogService.describeImages(REGION, List.of(), List.of(), filters).stream()
                        .map(Image::getImageId).toList(), Function.identity());

        Images() {
            // Every image, the catalog's and the registered ones.
            call(withTag(Ec2Service.DESCRIBE_IMAGES_FILTER_NAMES),
                    filters -> Stream.of(service, catalogService)
                            .flatMap(holder -> holder.describeImages(REGION, List.of(), List.of(), filters).stream())
                            .toList(),
                    Image::getImageId, "state-reason", "tags", "block-device-mapping.nothing", "image-watermark",
                    "scan-result");
        }

        @BeforeEach
        void registerImages() {
            alpha = service.registerImage(REGION, "alpha", "alpha image", "x86_64", "/dev/xvda", List.of(
                    mapping("/dev/xvda", "snap-0123456789abcdef0", 8, "gp3", true, false),
                    mapping("/dev/sdb", null, 100, "io1", false, null)));
            beta = service.registerImage(REGION, "beta", null, "arm64", "/dev/sda1", List.of(
                    mapping("/dev/sda1", null, 20, "gp2", false, true)));
            bare = service.registerImage(REGION, "bare", "bare image", "x86_64", null, null);
            service.createTags(REGION, List.of(alpha.getImageId()), List.of(new Tag("Team", "blue")));
        }

        private static BlockDeviceMapping mapping(String deviceName, String snapshotId, Integer volumeSize,
                                                  String volumeType, Boolean deleteOnTermination, Boolean encrypted) {
            EbsBlockDevice ebs = new EbsBlockDevice();
            ebs.setSnapshotId(snapshotId);
            ebs.setVolumeSize(volumeSize);
            ebs.setVolumeType(volumeType);
            ebs.setDeleteOnTermination(deleteOnTermination);
            ebs.setEncrypted(encrypted);
            BlockDeviceMapping mapping = new BlockDeviceMapping();
            mapping.setDeviceName(deviceName);
            mapping.setEbs(ebs);
            return mapping;
        }

        @Test
        void eachFilterFindsTheImagesThatHaveTheValue() {
            List<Image> all = List.of(alpha, beta, bare);

            images.filter("architecture").finds(List.of(alpha, bare), "x86_64", "x86*").finds(beta, "arm64");
            images.filter("hypervisor").finds(all, "xen").findsNothing("kvm");
            images.filter("image-type").finds(all, "machine").findsNothing("kernel");
            images.filter("is-public").finds(all, "false").findsNothing("true");
            images.filter("root-device-type").finds(all, "ebs").findsNothing("instance-store");
            images.filter("state").finds(all, "available").findsNothing("pending");
            images.filter("virtualization-type").finds(all, "hvm").findsNothing("paravirtual");
            images.filter("name").finds(alpha, "alpha").finds(List.of(beta, bare), "b*");
            // An image registered with no description is described by its name.
            images.filter("description").finds(alpha, "alpha image").finds(List.of(alpha, bare), "* image")
                    .finds(beta, "beta");
            images.filter("manifest-location").finds(beta, alpha.getOwnerId() + "/beta")
                    .finds(all, alpha.getOwnerId() + "/*").findsNothing("999999999999/alpha");
            images.filter("owner-id").finds(all, alpha.getOwnerId()).findsNothing(NO_SUCH_ACCOUNT);
            images.filter("owner-alias").findsNothing("amazon");
            images.filter("root-device-name").finds(alpha, "/dev/xvda").finds(List.of(beta, bare), "/dev/sda1");
            images.filter("creation-date").finds(all, alpha.getCreationDate().substring(0, 4) + "*")
                    .findsNothing("1999-*");
            images.filter("tag:Team").finds(alpha, "blue").findsNothing("green");
            images.filter("tag-key").finds(alpha, "Team").findsNothing("Env");
            images.filter("tag-value").finds(alpha, "blue").findsNothing("green");

            images.assertFinds(List.of(alpha), "creation-date=" + alpha.getCreationDate(), "name=alpha");
            images.assertFinds(List.of(alpha), "architecture=x86_64", "tag:Team=blue");
            images.assertFinds(List.of(), "architecture=arm64", "tag:Team=blue");
        }

        @Test
        void blockDeviceMappingFiltersLookAtEveryMappingOfTheImage() {
            // The root device name alone is not a mapping: the image with no mapping has none to match.
            images.filter("block-device-mapping.device-name").finds(alpha, "/dev/sdb").finds(beta, "/dev/sda1");
            images.filter("block-device-mapping.snapshot-id").finds(alpha, "snap-0123456789abcdef0");
            images.filter("block-device-mapping.volume-size").finds(alpha, "100", "8").finds(beta, "20");
            images.filter("block-device-mapping.volume-type").finds(alpha, "io1", "gp3").finds(beta, "gp2");
            images.filter("block-device-mapping.delete-on-termination").finds(alpha, "true")
                    .finds(List.of(alpha, beta), "false");
            images.filter("block-device-mapping.encrypted").finds(beta, "true").finds(alpha, "false");
            for (String name : List.of("device-name", "snapshot-id", "volume-size", "volume-type",
                    "delete-on-termination", "encrypted")) {
                assertFalse(images.found("block-device-mapping." + name, "*").contains(bare.getImageId()), name);
            }
        }

        @Test
        void documentedNamesForValuesNoImageRecordsMatchNothing() {
            for (String name : List.of("boot-mode", "ena-support", "free-tier-eligible", "image-allowed", "kernel-id",
                    "owner-organization-path", "platform", "product-code", "product-code.type",
                    "public-ssm-parameter-name", "ramdisk-id", "sriov-net-support", "state-reason-code",
                    "state-reason-message", "image-watermark.watermark-key",
                    "instance-type-specification.supported-instance-type",
                    "scan-result.highest-finding-severity-label")) {
                images.filter(name).findsNothing("*");
            }
        }

        @Test
        void aCatalogImageAnswersTheFiltersItStores() {
            String imageId = "image-id=" + CATALOG_AMAZON_LINUX_2;
            List<String> found = List.of(CATALOG_AMAZON_LINUX_2);

            catalogImages.assertFinds(found, "description=Amazon Linux 2 AMI");
            catalogImages.assertFinds(found, "creation-date=2023-04-04T00:00:00.000Z");
            catalogImages.assertFinds(found, "image-id=ami-amazonlinux2");
            catalogImages.assertFinds(found, "manifest-location=137112412989/amzn2-ami-hvm-2.0.20230404.0-x86_64-gp2");
            catalogImages.assertFinds(found, "block-device-mapping.volume-type=gp2", imageId);
            catalogImages.assertFinds(found, "block-device-mapping.volume-size=8", imageId);
            catalogImages.assertFinds(found, "block-device-mapping.delete-on-termination=true", imageId);
            catalogImages.assertFinds(List.of(), "block-device-mapping.snapshot-id=snap-*", imageId);
            catalogImages.assertFinds(List.of(), "description=Amazon Linux 2 AMI",
                    "image-id=" + CATALOG_AMAZON_LINUX_2023);
        }
    }

    @Nested
    class Instances extends Ec2FilterContract {

        private Instance micro;
        private Instance small;

        private final Ec2FilteredCall<Instance> instances = call(
                withTag(Ec2Service.DESCRIBE_INSTANCES_FILTER_NAMES),
                filters -> service.describeInstances(REGION, List.of(), filters, true, null, null).items().stream()
                        .flatMap(reservation -> reservation.getInstances().stream()).toList(),
                Instance::getInstanceId);

        @BeforeEach
        void launchTwoInstances() {
            micro = launch("t3.micro", "token-micro");
            small = launch("t3.small", "token-small");
        }

        private Instance launch(String instanceType, String clientToken, Tag... tags) {
            return settled(service.runInstances(REGION, IMAGE, instanceType, 1, 1, null, List.of(), null, clientToken,
                    List.of(tags), null, null).getInstances().getFirst());
        }

        private Instance launchInto(String capacityReservationId) {
            LaunchTemplateData.CapacityReservationSpecification specification =
                    new LaunchTemplateData.CapacityReservationSpecification();
            LaunchTemplateData.CapacityReservationTarget target = new LaunchTemplateData.CapacityReservationTarget();
            target.setCapacityReservationId(capacityReservationId);
            specification.setCapacityReservationTarget(target);
            return settled(service.runInstances(REGION, IMAGE, "t3.medium", 1, 1, null, List.of(), null, null,
                    List.of(), null, null, null, null, 0, null, null, null, null, false, null, null, null,
                    false, null, specification).getInstances().getFirst());
        }

        /** The instance once the mock launch has completed, as the first describe call lets it. */
        private Instance settled(Instance launched) {
            return service.describeInstances(REGION, List.of(launched.getInstanceId()), Map.of()).getFirst()
                    .getInstances().getFirst();
        }

        private List<SpotInstanceRequest> requestSpotInstances(int count) {
            return service.requestSpotInstances(REGION, null, count, null, null, IMAGE, "t3.micro", null, null,
                    List.of(), null, null, List.of(), List.of(), null);
        }

        @Test
        void aNameTheServiceHasNoValueForMatchesNoInstanceEvenForAWildcard() {
            for (String name : Ec2InstanceFilters.NAMES_WITHOUT_VALUES) {
                instances.filter(name).findsNothing("*");
            }
        }

        @Test
        void eachFilterFindsTheInstancesThatHaveTheValue() {
            List<Instance> both = List.of(micro, small);

            instances.assertFinds(both);
            instances.filter("instance-type").finds(micro, "t3.micro").finds(small, "t3.small");
            instances.filter("client-token").finds(small, "token-small");
            instances.filter("instance-id").finds(micro, micro.getInstanceId());
            instances.filter("private-ip-address").finds(micro, micro.getPrivateIpAddress());
            instances.filter("network-interface.private-ip-address").finds(small, small.getPrivateIpAddress());
            instances.filter("image-id").finds(both, IMAGE);
            instances.filter("instance-state-name").finds(both, "running").findsNothing("stopped");
            instances.filter("instance-state-code").finds(both, "16");
            instances.filter("owner-id").finds(both, "000000000000").findsNothing("111111111111");
            instances.filter("platform").findsNothing("windows", "*");
            instances.filter("platform-details").finds(both, "Linux/UNIX").findsNothing("Windows");
            instances.filter("hibernation-options.configured").finds(both, "false").findsNothing("true");
            instances.filter("enclave-options.enabled").finds(both, "false").findsNothing("true");
            instances.filter("maintenance-options.auto-recovery").finds(both, "default").findsNothing("disabled");
            instances.filter("private-dns-name-options.hostname-type").finds(both, "ip-name")
                    .findsNothing("resource-name");
            instances.filter("metadata-options.http-tokens").finds(both, "optional").findsNothing("required");
            instances.filter("operator.managed").finds(both, "false").findsNothing("true");
            instances.filter("network-interface.operator.managed").finds(both, "false").findsNothing("true");
            instances.filter("network-interface.ipv6-native").finds(both, "false").findsNothing("true");
            instances.filter("network-interface.deny-all-igw-traffic").finds(both, "false").findsNothing("true");
        }

        @Test
        void reservationIdFilterFindsTheInstancesOfThatLaunch() {
            String reservationId = service.describeInstances(REGION, List.of(micro.getInstanceId()), Map.of())
                    .getFirst().getReservationId();

            instances.filter("reservation-id").finds(micro, reservationId).findsNothing("r-00000000000000000")
                    .finds(List.of(micro, small), "r-*");
        }

        @Test
        void aSpotRequestIdAndTheSpotLifecycleFindTheInstancesTheRequestsLaunched() {
            List<SpotInstanceRequest> requests = requestSpotInstances(2);
            String firstId = requests.get(0).getSpotInstanceRequestId();
            Instance first = settled(requests.get(0));
            List<Instance> spotInstances = List.of(first, settled(requests.get(1)));

            instances.filter("spot-instance-request-id").finds(first, firstId).finds(spotInstances, "sir-*", "*")
                    .findsNothing("sir-00000000");
            instances.assertFinds(spotInstances, "spot-instance-request-id=" + firstId,
                    "spot-instance-request-id=" + requests.get(1).getSpotInstanceRequestId());
            instances.filter("instance-lifecycle").finds(spotInstances, "spot", "*");

            service.cancelSpotInstanceRequests(REGION, List.of(firstId));

            instances.filter("spot-instance-request-id").finds(first, firstId);
        }

        private Instance settled(SpotInstanceRequest request) {
            return service.describeInstances(REGION, List.of(request.getInstanceId()), Map.of()).getFirst()
                    .getInstances().getFirst();
        }

        @Test
        void valuesAreAlternativesTakeWildcardsAndAreCaseSensitiveAndFiltersAreJoinedWithAnd() {
            Instance first = launch("t3.micro", "token-a");
            Instance second = launch("t3.micro", "token-b");
            Instance third = launch("t3.micro", "token-c");
            String secondAddress = "private-ip-address=" + second.getPrivateIpAddress();

            instances.filter("client-token").finds(List.of(first, second, third), "token-?").finds(second, "*-b")
                    .findsNothing("TOKEN-A", "token-");
            instances.assertFinds(List.of(first, third), "client-token=token-a", "client-token=token-c");
            instances.assertFinds(List.of(second), "client-token=token-a", "client-token=token-b", secondAddress,
                    "private-ip-address=" + third.getPrivateIpAddress());
            instances.assertFinds(List.of(), "client-token=token-a", secondAddress);
        }

        @Test
        void launchTimeFilterFindsTheInstancesLaunchedAtThatTime() {
            clock.advance(Duration.ofHours(1));
            Instance late = launch("t3.micro", null);

            instances.filter("launch-time").finds(micro, RESPONSE_TIME.format(micro.getLaunchTime()))
                    .finds(late, RESPONSE_TIME.format(late.getLaunchTime()), "2026-01-01T01:*")
                    .finds(List.of(micro, small), "2026-01-01T00:*").findsNothing("2026-01-01T02:*");
        }

        @Test
        void tagFiltersFindTheTaggedInstances() {
            Instance alpha = launch("t3.micro", null, new Tag("Name", "alpha"), new Tag("Team", "red"));
            Instance beta = launch("t3.micro", null, new Tag("Name", "beta"));

            instances.filter("tag:Name").finds(alpha, "alpha").finds(List.of(alpha, beta), "*")
                    .findsNothing("gamma");
            instances.filter("tag-key").finds(alpha, "Team");
            instances.filter("tag-value").finds(beta, "beta");
        }

        @Test
        void blockDeviceFiltersFindTheInstanceTheVolumeIsAttachedTo() {
            Volume volume = volume(micro.getPlacement().getAvailabilityZone(), 8);
            VolumeAttachment attachment = service.attachVolume(REGION, volume.getVolumeId(), micro.getInstanceId(),
                    "/dev/sdf");

            instances.filter("block-device-mapping.volume-id").finds(micro, volume.getVolumeId())
                    .findsNothing("vol-00000000000000000");
            instances.filter("block-device-mapping.device-name").finds(micro, "/dev/sdf").findsNothing("/dev/sdz");
            instances.filter("block-device-mapping.attach-time")
                    .finds(micro, RESPONSE_TIME.format(attachment.getAttachTime()))
                    .findsNothing("1999-01-01T00:00:00.000Z");
            instances.filter("block-device-mapping.status").findsNothing("detached");
            assertTrue(instances.found("block-device-mapping.status", "attached").contains(micro.getInstanceId()));
            assertTrue(instances.found("block-device-mapping.delete-on-termination",
                    String.valueOf(attachment.isDeleteOnTermination())).contains(micro.getInstanceId()));
            instances.assertFinds(List.of(), "instance-id=" + small.getInstanceId(),
                    "block-device-mapping.device-name=/dev/sdf");
        }

        @Test
        void elasticAddressFiltersFindTheInstanceTheAddressIsAssociatedWith() {
            Address address = service.allocateAddress(REGION);
            String associationId = service.associateAddress(REGION, address.getAllocationId(), micro.getInstanceId())
                    .getAssociationId();

            instances.filter("network-interface.association.allocation-id").finds(micro, address.getAllocationId())
                    .findsNothing("eipalloc-00000000000000000");
            instances.filter("network-interface.association.public-ip").finds(micro, address.getPublicIp())
                    .findsNothing("198.51.100.1");
            instances.filter("network-interface.association.association-id").finds(micro, associationId);
            instances.filter("network-interface.addresses.association.allocation-id")
                    .finds(micro, address.getAllocationId());
            instances.filter("network-interface.addresses.association.public-ip").finds(micro, address.getPublicIp());
        }

        @Test
        void capacityReservationFiltersFindTheInstanceHoldingASlot() {
            String reservationId = service.createCapacityReservation(REGION, "t3.medium", "Linux/UNIX", ZONE_A, null, 1,
                    null, null, null, null, null, null, null, null).getCapacityReservationId();
            Instance reserved = launchInto(reservationId);
            String specification = "capacity-reservation-specification.capacity-reservation-";

            instances.filter("capacity-reservation-id").finds(reserved, reservationId)
                    .findsNothing("cr-00000000000000000");
            instances.filter(specification + "target.capacity-reservation-id").finds(reserved, reservationId);
            instances.filter(specification + "preference").finds(List.of(micro, small), "open");
        }

        @Test
        void networkInterfaceFiltersFindTheInstanceAnInterfaceIsAttachedTo() {
            NetworkInterface extra = service.createNetworkInterface(REGION, micro.getSubnetId(), "extra interface",
                    null, List.of(), List.of(), List.of(new Tag("Role", "web")));
            service.attachNetworkInterface(REGION, extra.getNetworkInterfaceId(), micro.getInstanceId(), 1);

            instances.filter("network-interface.network-interface-id").finds(micro, extra.getNetworkInterfaceId())
                    .findsNothing("eni-00000000000000000");
            instances.filter("network-interface.description").finds(micro, "extra interface");
            instances.filter("network-interface.attachment.device-index").finds(micro, "1")
                    .finds(List.of(micro, small), "0");
            instances.filter("network-interface.tag-key").finds(micro, "Role").findsNothing("Other");
            instances.filter("network-interface.tag-value").finds(micro, "web");
        }
    }

    /** A documented name the instance type catalog holds no value for matches no instance type. */
    @Nested
    class InstanceTypes {

        // The Filter.N list of the API reference for DescribeInstanceTypes.
        private static final Set<String> DOCUMENTED = Set.of(
                "auto-recovery-supported", "bare-metal", "burstable-performance-supported", "current-generation",
                "dedicated-hosts-supported", "ebs-info.attachment-limit-type", "ebs-info.maximum-ebs-attachments",
                "ebs-info.ebs-optimized-info.baseline-bandwidth-in-mbps", "ebs-info.ebs-optimized-info.baseline-iops",
                "ebs-info.ebs-optimized-info.baseline-throughput-in-mbps",
                "ebs-info.ebs-optimized-info.maximum-bandwidth-in-mbps", "ebs-info.ebs-optimized-info.maximum-iops",
                "ebs-info.ebs-optimized-info.maximum-throughput-in-mbps", "ebs-info.ebs-optimized-support",
                "ebs-info.encryption-support", "ebs-info.nvme-support", "free-tier-eligible", "hibernation-supported",
                "hypervisor", "instance-storage-info.disk.count", "instance-storage-info.disk.size-in-gb",
                "instance-storage-info.disk.type", "instance-storage-info.encryption-support",
                "instance-storage-info.nvme-support", "instance-storage-info.total-size-in-gb",
                "instance-storage-supported", "instance-type", "memory-info.size-in-mib",
                "network-info.bandwidth-weightings", "network-info.efa-info.maximum-efa-interfaces",
                "network-info.efa-supported", "network-info.ena-support", "network-info.flexible-ena-queues-support",
                "network-info.encryption-in-transit-supported", "network-info.ipv4-addresses-per-interface",
                "network-info.ipv6-addresses-per-interface", "network-info.ipv6-supported",
                "network-info.maximum-network-cards", "network-info.maximum-network-interfaces",
                "network-info.network-performance", "nitro-enclaves-support", "nitro-tpm-support",
                "nitro-tpm-info.supported-versions", "processor-info.supported-architecture",
                "processor-info.sustained-clock-speed-in-ghz", "processor-info.supported-features",
                "reboot-migration-support", "supported-boot-mode", "supported-root-device-type",
                "supported-usage-class", "supported-virtualization-type", "vcpu-info.default-cores",
                "vcpu-info.default-threads-per-core", "vcpu-info.default-vcpus", "vcpu-info.valid-cores",
                "vcpu-info.valid-threads-per-core");

        private final Ec2FilteredCall<String> types = new Ec2FilteredCall<>(DOCUMENTED,
                filters -> service.describeInstanceTypes(List.of(), filters).stream()
                        .map(type -> (String) type.get("instanceType")).toList(), Function.identity());
        private final Ec2FilteredCall<String> offered = new Ec2FilteredCall<>(Set.of("instance-type", "location"),
                filters -> service.describeInstanceTypeOfferings(REGION, List.of(), "region", filters, null, null)
                        .items().stream().map(offering -> offering.get("instanceType")).toList(), Function.identity());

        @Test
        void theAcceptedNamesAreExactlyTheOnesTheApiReferenceLists() {
            assertEquals(types.names(), Ec2Service.DESCRIBE_INSTANCE_TYPES_FILTER_NAMES);
            assertEquals(offered.names(), Ec2Service.DESCRIBE_INSTANCE_TYPE_OFFERINGS_FILTER_NAMES);
            types.assertRefuses("not-a-filter", "tag:Name", "tag-key", "family", "vcpu", "location");
            offered.assertRefuses("not-a-filter", "tag:Name", "current-generation", "vcpu-info.default-vcpus");
        }

        @Test
        void aDocumentedNameWithNoStoredValueMatchesNoInstanceTypeAndWithoutValuesNarrowsNothing() {
            List<String> all = types.described().apply(List.of());
            assertFalse(all.isEmpty());
            for (String name : List.of("hypervisor", "bare-metal", "free-tier-eligible", "ebs-info.encryption-support",
                    "network-info.ena-support", "vcpu-info.default-cores", "supported-root-device-type",
                    "processor-info.sustained-clock-speed-in-ghz")) {
                assertEquals(List.of(), types.found(name, "nitro", "true", "supported", "ebs", "2", "2.5"), name);
            }
            assertEquals(Set.copyOf(all), Set.copyOf(types.found("hypervisor")));
            assertEquals(Set.copyOf(all), Set.copyOf(types.found("bare-metal")));
            // Beside one the catalog answers it empties the answer.
            types.assertFinds(List.of(), "instance-type=m8gd.large", "hypervisor=nitro");
        }

        @Test
        void theNamesTheCatalogAnswersNarrowTheTypes() {
            types.filter("instance-type").finds("m8gd.large", "m8gd.large").findsNothing("no-such.type");
            List<String> family = types.found("instance-type", "m8gd.*");
            assertTrue(family.contains("m8gd.large"));
            assertTrue(family.stream().allMatch(type -> type.startsWith("m8gd.")));
            assertTrue(family.size() < types.described().apply(List.of()).size());
            types.filter("vcpu-info.default-vcpus").findsNothing("-1");
            types.filter("memory-info.size-in-mib").findsNothing("-1");
            types.filter("processor-info.supported-architecture").findsNothing("no-such-architecture");
        }

        @Test
        void anOfferingsFilterNarrowsTheOfferings() {
            offered.filter("instance-type").finds("m8gd.large", "m8gd.large");
            offered.filter("location").findsNothing("eu-west-1");
            assertFalse(offered.found("location", REGION).isEmpty());
            offered.filter("location").finds(offered.described().apply(List.of()), REGION);
        }
    }

    @Nested
    class LaunchTemplates extends Ec2FilterContract {

        private LaunchTemplate web;
        private LaunchTemplate batch;

        private final Ec2FilteredCall<LaunchTemplate> templates = call(
                withTag(Ec2Service.DESCRIBE_LAUNCH_TEMPLATES_FILTER_NAMES),
                filters -> service.describeLaunchTemplates(REGION, List.of(), List.of(), filters),
                LaunchTemplate::getLaunchTemplateId);

        @BeforeEach
        void createTemplates() {
            LaunchTemplateData data = new LaunchTemplateData();
            data.setImageId(IMAGE);
            web = service.createLaunchTemplate(REGION, "web-template", data, List.of(new Tag("Name", "web")));
            batch = service.createLaunchTemplate(REGION, "batch-template", data, List.of());
        }

        @Test
        void eachFilterFindsTheTemplatesThatHaveTheValue() {
            List<LaunchTemplate> both = List.of(web, batch);
            String createdAt = RESPONSE_TIME.format(web.getCreateTime());

            templates.filter("launch-template-name").finds(web, "web-template").finds(both, "*-template")
                    .findsNothing("other-template");
            templates.filter("launch-template-id").finds(batch, batch.getLaunchTemplateId())
                    .findsNothing("lt-0123456789abcdef0");
            assertTrue(templates.found("create-time", createdAt).contains(web.getLaunchTemplateId()));
            templates.filter("create-time").finds(both, createdAt.substring(0, 4) + "-*").findsNothing("1999-*");
            templates.filter("tag:Name").finds(web, "web").findsNothing("other");
            templates.filter("tag-key").finds(web, "Name").findsNothing("Owner");
            templates.filter("tag-value").finds(web, "web");
        }
    }

    @Nested
    class LaunchTemplateVersions extends Ec2FilterContract {

        private static final String PROFILE_ARN = "arn:aws:iam::123456789012:instance-profile/web-role";
        private static final String GROUP_ARN = "arn:aws:resource-groups:us-east-1:123456789012:group/hosts";

        private LaunchTemplate web;
        private LaunchTemplate batch;

        // The numbers of web's versions that the filters let through, over every stored version. The names are the
        // Filter.N list of the API reference for DescribeLaunchTemplateVersions.
        private final Ec2FilteredCall<String> webVersions = call(Set.of(
                        "create-time", "ebs-optimized", "http-endpoint", "http-protocol-ipv4",
                        "host-resource-group-arn", "http-tokens", "iam-instance-profile", "image-id", "instance-type",
                        "is-default-version", "kernel-id", "license-configuration-arn", "network-card-index",
                        "ram-disk-id"), this::webVersions, Function.identity(),
                "launch-template-id", "launch-template-name", "tag:env", "tag-key", "version-number", "no-such-filter");

        /** Version 1 of web stores every field a filter reads; version 2 stores an image and a type only. */
        @BeforeEach
        void createTemplates() {
            LaunchTemplateData first = data("ami-0a1b2c3d4e5f60001", "t3.micro");
            first.setEbsOptimized(true);
            first.setKernelId("aki-0123456789abcdef0");
            first.setRamDiskId("ari-0123456789abcdef0");
            LaunchTemplateData.MetadataOptions metadata = new LaunchTemplateData.MetadataOptions();
            metadata.setHttpTokens("required");
            metadata.setHttpEndpoint("enabled");
            first.setMetadataOptions(metadata);
            LaunchTemplateData.Placement placement = new LaunchTemplateData.Placement();
            placement.setHostResourceGroupArn(GROUP_ARN);
            first.setPlacement(placement);
            first.setIamInstanceProfile(new LaunchTemplateData.IamInstanceProfile(PROFILE_ARN, null));
            LaunchTemplateData.NetworkInterface networkInterface = new LaunchTemplateData.NetworkInterface();
            networkInterface.setNetworkCardIndex(1);
            first.setNetworkInterfaces(List.of(networkInterface));
            web = service.createLaunchTemplate(REGION, "web-template", first, List.of());
            service.createLaunchTemplateVersion(REGION, web.getLaunchTemplateId(), null, null,
                    data("ami-0a1b2c3d4e5f60002", "m5.large"));
            batch = service.createLaunchTemplate(REGION, "batch-template", data("ami-0a1b2c3d4e5f60003", "t3.micro"),
                    List.of());
        }

        private static LaunchTemplateData data(String imageId, String instanceType) {
            LaunchTemplateData data = new LaunchTemplateData();
            data.setImageId(imageId);
            data.setInstanceType(instanceType);
            return data;
        }

        private List<String> webVersions(List<Map.Entry<String, List<String>>> filters) {
            return service.describeLaunchTemplateVersions(REGION, web.getLaunchTemplateId(), null, List.of(), null,
                    null, filters).stream().map(LaunchTemplate::getLatestVersionNumber).toList();
        }

        @Test
        void theAcceptedNamesAreExactlyTheOnesTheApiReferenceLists() {
            assertEquals(webVersions.names(), Ec2Service.DESCRIBE_LAUNCH_TEMPLATE_VERSIONS_FILTER_NAMES);
        }

        @Test
        void eachFilterFindsTheVersionsThatHaveTheValue() {
            webVersions.filter("image-id").finds("1", "ami-0a1b2c3d4e5f60001").findsNothing("ami-0ffffffffffffffff");
            webVersions.assertFinds(List.of("2"), "image-id=ami-0a1b2c3d4e5f60001x", "image-id=ami-0a1b2c3d4e5f60002");
            webVersions.filter("instance-type").finds("1", "t3.micro").finds("2", "m5.*").findsNothing("c7g.large");
            webVersions.filter("ebs-optimized").finds("1", "true").findsNothing("false");
            webVersions.filter("kernel-id").finds("1", "aki-0123456789abcdef0").findsNothing("aki-0000000000000000");
            webVersions.filter("ram-disk-id").finds("1", "ari-*");
            webVersions.filter("http-tokens").finds("1", "required").findsNothing("optional");
            webVersions.filter("http-endpoint").finds("1", "enabled").findsNothing("disabled");
            webVersions.filter("host-resource-group-arn").finds("1", GROUP_ARN).findsNothing(GROUP_ARN + "-other");
            webVersions.filter("iam-instance-profile").finds("1", PROFILE_ARN)
                    .findsNothing("arn:aws:iam::123456789012:instance-profile/x");
            webVersions.filter("network-card-index").finds("1", "1").findsNothing("0");
            webVersions.filter("create-time").findsNothing("1999-*");
            // Floci stores no value for these.
            webVersions.filter("http-protocol-ipv4").findsNothing("enabled", "*");
            webVersions.filter("license-configuration-arn").findsNothing("*");

            webVersions.assertFinds(List.of("1"), "image-id=ami-0a1b2c3d4e5f60001", "instance-type=t3.micro");
            webVersions.assertFinds(List.of(), "image-id=ami-0a1b2c3d4e5f60001", "instance-type=m5.large");
        }

        @Test
        void theDefaultVersionFilterFollowsTheDefaultVersionOfTheTemplate() {
            webVersions.filter("is-default-version").finds("1", "true").finds("2", "false");

            service.modifyLaunchTemplate(REGION, web.getLaunchTemplateId(), null, "2");

            webVersions.filter("is-default-version").finds("2", "true").finds("1", "false");
        }

        @Test
        void theVersionsAreListedInOrderWithAndWithoutFilters() {
            String createdAt = RESPONSE_TIME.format(web.getCreateTime());
            List<String> inOrder = List.of("1", "2");

            assertEquals(inOrder, webVersions(null));
            assertEquals(inOrder, webVersions(List.of()));
            assertEquals(inOrder, webVersions(filters("image-id=ami-*")));
            assertEquals(inOrder, webVersions(filters("create-time=" + createdAt)));
            assertEquals(inOrder, webVersions(filters("create-time=" + createdAt.substring(0, 4) + "-*")));
        }

        @Test
        void theLatestVersionOfEveryTemplateIsFilteredAcrossTemplates() {
            assertEquals(List.of(batch.getLaunchTemplateId()), service.describeLaunchTemplateVersions(REGION, null,
                    null, List.of("$Latest"), null, null, filters("instance-type=t3.micro")).stream()
                    .map(LaunchTemplate::getLaunchTemplateId).toList());
        }
    }

    @Nested
    class Snapshots extends Ec2FilterContract {

        // The first is of an encrypted volume and tagged, the second, an hour later, of a volume that is not encrypted.
        private Snapshot encrypted;
        private Snapshot plain;

        private final Ec2FilteredCall<Snapshot> snapshots = call(
                withTag(Ec2Service.DESCRIBE_SNAPSHOTS_FILTER_NAMES),
                filters -> service.describeSnapshots(REGION, List.of(), List.of(), filters), Snapshot::getSnapshotId);

        @BeforeEach
        void createSnapshots() {
            Volume volume = service.createVolume(REGION, ZONE_A, "gp3", 8, true, 0, null, null, List.of());
            encrypted = service.createSnapshot(REGION, volume.getVolumeId(), "tagged",
                    List.of(new Tag("Name", "nightly")), false);
            clock.advance(Duration.ofHours(1));
            plain = service.createSnapshot(REGION, volume(ZONE_A, 8).getVolumeId(), "backup", List.of(), false);
        }

        @Test
        void aFilterWithoutAListOfValuesFindsNothing() {
            for (String name : snapshots.names()) {
                assertEquals(List.of(), snapshots.described().apply(List.of(new SimpleEntry<>(name, null))), name);
            }
        }

        @Test
        void eachFilterFindsTheSnapshotsThatHaveTheValue() {
            List<Snapshot> both = List.of(encrypted, plain);

            snapshots.filter("encrypted").finds(encrypted, "true").finds(plain, "false");
            snapshots.filter("start-time").finds(encrypted, RESPONSE_TIME.format(encrypted.getStartTime()))
                    .finds(plain, RESPONSE_TIME.format(plain.getStartTime()), "2026-01-01T01:*")
                    .findsNothing("2026-01-01T02:*");
            // No snapshot is archived or time-based, and each belongs to the caller's account.
            snapshots.filter("storage-tier").finds(both, "standard").findsNothing("archive");
            snapshots.filter("transfer-type").finds(both, "standard").findsNothing("time-based");
            snapshots.filter("owner-alias").findsNothing("amazon", "*");
            snapshots.filter("tag:Name").finds(encrypted, "nightly").findsNothing("weekly");
            snapshots.filter("tag:Team").findsNothing("nightly");
            snapshots.filter("tag-key").finds(encrypted, "Name").findsNothing("Team");
            snapshots.filter("tag-value").finds(encrypted, "night*").findsNothing("weekly");
        }
    }

    @Nested
    class Volumes {

        private final Ec2FilteredCall<Volume> volumes = new Ec2FilteredCall<>(Set.of(),
                filters -> service.describeVolumes(REGION, List.of(), filters), Volume::getVolumeId);

        @Test
        void snapshotFiltersFindOnlyVolumesCreatedFromThatSnapshot() {
            Volume source = volume(ZONE_A, 8);
            String snapshotId = service.createSnapshot(REGION, source.getVolumeId(), "backup", List.of(), false)
                    .getSnapshotId();
            Volume restored = service.createVolume(REGION, ZONE_A, "gp3", 8, false, 0, null, snapshotId, List.of());

            volumes.filter("snapshot-id").finds(restored, snapshotId, "snap-*")
                    .findsNothing("snap-0000000000000000000");
            // The snapshot had no fast restore.
            volumes.filter("fast-restored").findsNothing("true").finds(List.of(source, restored), "false");
        }

        @Test
        void sizeZoneAndOperatorFiltersFindTheVolumesThatHaveTheValue() {
            Volume small = volume(ZONE_A, 8);
            Volume largeOne = volume(ZONE_A, 16);
            Volume largeTwo = volume(ZONE_B, 16);

            volumes.filter("size").finds(small, "8").finds(List.of(largeOne, largeTwo), "16").findsNothing("9");
            volumes.filter("availability-zone-id").finds(List.of(small, largeOne), "use1-az1")
                    .finds(largeTwo, "use1-az2").findsNothing("use1-az3");
            // No service manages them.
            volumes.filter("operator.managed").finds(List.of(small, largeOne, largeTwo), "false")
                    .findsNothing("true");
            volumes.filter("operator.principal").findsNothing("*", "ebs.amazonaws.com");
        }

        @Test
        void multiAttachEnabledFilterSeparatesVolumesEnabledForMultiAttachFromTheRest() {
            Volume shared = multiAttachVolume();
            Volume plain = volume(ZONE_A, 8);

            volumes.filter("multi-attach-enabled").finds(shared, "true").finds(plain, "false");
        }

        @Test
        void timeFiltersFindTheVolumesCreatedAndAttachedAtThatTime() {
            Instance instance = service.runInstances(REGION, IMAGE, "t3.micro", 1, 1, null, List.of(), null, null,
                    List.of(), null, null).getInstances().getFirst();
            service.describeInstances(REGION, List.of(instance.getInstanceId()), Map.of());
            String zone = instance.getPlacement().getAvailabilityZone();
            Volume early = volume(zone, 8);
            VolumeAttachment earlyAttachment = service.attachVolume(REGION, early.getVolumeId(),
                    instance.getInstanceId(), "/dev/sdf");
            clock.advance(Duration.ofHours(1));
            Volume late = volume(zone, 8);
            VolumeAttachment lateAttachment = service.attachVolume(REGION, late.getVolumeId(),
                    instance.getInstanceId(), "/dev/sdg");
            clock.advance(Duration.ofHours(2));
            volume(zone, 8);

            volumes.filter("create-time").finds(early, RESPONSE_TIME.format(early.getCreateTime()))
                    .finds(late, RESPONSE_TIME.format(late.getCreateTime()), "2026-01-01T01:*")
                    .findsNothing("2026-01-01T02:*");
            volumes.filter("attachment.attach-time")
                    .finds(early, RESPONSE_TIME.format(earlyAttachment.getAttachTime()))
                    .finds(late, RESPONSE_TIME.format(lateAttachment.getAttachTime()), "2026-01-01T01:*")
                    .findsNothing("2026-01-01T02:*");
        }
    }

    @Nested
    class VolumeModifications extends Ec2FilterContract {

        private VolumeModification resized;

        private final Ec2FilteredCall<VolumeModification> modifications = call(
                Ec2Service.DESCRIBE_VOLUMES_MODIFICATIONS_FILTER_NAMES,
                filters -> service.describeVolumesModifications(REGION, List.of(), filters),
                VolumeModification::getVolumeId, "tag:Name", "tag-key");

        @BeforeEach
        void resizeAVolume() {
            resized = resize(volume(ZONE_A, 8));
        }

        private VolumeModification resize(Volume volume) {
            return service.modifyVolume(REGION, volume.getVolumeId(), 16, null, null, null, null, false);
        }

        @Test
        void startTimeFilterFindsOnlyModificationsThatStartedAtThatTime() {
            clock.advance(Duration.ofHours(1));
            VolumeModification late = resize(volume(ZONE_A, 8));

            modifications.filter("start-time").finds(resized, RESPONSE_TIME.format(resized.getStartTime()))
                    .finds(late, RESPONSE_TIME.format(late.getStartTime()), "2026-01-01T01:*")
                    .findsNothing("2026-01-01T02:*");
        }

        @Test
        void multiAttachFiltersFindOnlyModificationsThatSetOrStartedFromTheValue() {
            Volume enabled = multiAttachVolume();
            Volume disabled = multiAttachVolume();
            VolumeModification lastOfDisabled = setMultiAttach(disabled, false);

            modifications.assertFinds(List.of(lastOfDisabled), "targetMultiAttachEnabled=false");
            assertEquals(List.of(enabled.getVolumeId()), modifications.found("targetMultiAttachEnabled", "true"));
            modifications.filter("originalMultiAttachEnabled").finds(lastOfDisabled, "true").findsNothing("false");
        }
    }
}
