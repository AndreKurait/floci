package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.BlockDeviceMapping;
import io.floci.aws.services.ec2.model.EbsBlockDevice;
import io.floci.aws.services.ec2.model.Image;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;

import java.util.AbstractMap.SimpleEntry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static io.floci.aws.testing.Ec2ServiceFixtures.ACCOUNT;
import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeConfig;
import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * The DescribeImages filters whose names the service accepts, each answered from what the image stores: a filter
 * that does not match an image must leave it out, not return every image. The names are those of the Filter.N list on
 * the DescribeImages page of the EC2 API reference.
 */
class Ec2DescribeImagesFilterServiceTest {

    private static final String REGION = "us-east-1";
    // A value that no image has for any filter.
    private static final String NO_SUCH_VALUE = "floci-no-such-value";
    private static final String CATALOG_AMAZON_LINUX_2 = "ami-0abcdef1234567890";
    private static final String CATALOG_AMAZON_LINUX_2023 = "ami-0abcdef1234567891";

    private final Ec2Service service = mockModeService();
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

    private void registerImages() {
        alpha = service.registerImage(REGION, "alpha", "alpha image", "x86_64", "/dev/xvda", List.of(
                mapping("/dev/xvda", "snap-0123456789abcdef0", 8, "gp3", true, false),
                mapping("/dev/sdb", null, 100, "io1", false, null)));
        beta = service.registerImage(REGION, "beta", null, "arm64", "/dev/sda1", List.of(
                mapping("/dev/sda1", null, 20, "gp2", false, true)));
        bare = service.registerImage(REGION, "bare", "bare image", "x86_64", null, null);
        service.createTags(REGION, List.of(alpha.getImageId()), List.of(new Tag("Team", "blue")));
    }

    @Test
    void architectureAndTheOtherSingleValuedFiltersLookAtTheStoredImage() {
        registerImages();

        assertEquals(ids(alpha, bare), described("architecture", "x86_64"));
        assertEquals(ids(beta), described("architecture", "arm64"));
        assertEquals(ids(alpha, bare), described("architecture", "x86*"));
        assertEquals(allOfThem(), described("hypervisor", "xen"));
        assertEquals(Set.of(), described("hypervisor", "kvm"));
        assertEquals(allOfThem(), described("image-type", "machine"));
        assertEquals(Set.of(), described("image-type", "kernel"));
        assertEquals(allOfThem(), described("is-public", "false"));
        assertEquals(Set.of(), described("is-public", "true"));
        assertEquals(allOfThem(), described("root-device-type", "ebs"));
        assertEquals(Set.of(), described("root-device-type", "instance-store"));
        assertEquals(allOfThem(), described("state", "available"));
        assertEquals(Set.of(), described("state", "pending"));
        assertEquals(allOfThem(), described("virtualization-type", "hvm"));
        assertEquals(Set.of(), described("virtualization-type", "paravirtual"));
    }

    @Test
    void nameDescriptionAndManifestLocationLookAtTheStoredText() {
        registerImages();

        assertEquals(ids(alpha), described("name", "alpha"));
        assertEquals(ids(beta, bare), described("name", "b*"));
        assertEquals(ids(alpha), described("description", "alpha image"));
        assertEquals(ids(alpha, bare), described("description", "* image"));
        // An image registered with no description is described by its name.
        assertEquals(ids(beta), described("description", "beta"));
        assertEquals(ids(beta), described("manifest-location", alpha.getOwnerId() + "/beta"));
        assertEquals(allOfThem(), described("manifest-location", alpha.getOwnerId() + "/*"));
        assertEquals(Set.of(), described("manifest-location", "999999999999/alpha"));
    }

    @Test
    void ownerRootDeviceNameAndCreationDateLookAtTheStoredImage() {
        registerImages();

        assertEquals(allOfThem(), described("owner-id", alpha.getOwnerId()));
        assertEquals(Set.of(), described("owner-id", "999999999999"));
        assertEquals(Set.of(), described("owner-alias", "amazon"));
        assertEquals(ids(alpha), described("root-device-name", "/dev/xvda"));
        assertEquals(ids(beta, bare), described("root-device-name", "/dev/sda1"));
        assertEquals(allOfThem(), described("creation-date", alpha.getCreationDate().substring(0, 4) + "*"));
        assertEquals(Set.of(), described("creation-date", "1999-*"));
        assertEquals(ids(alpha), describedBy(entry("creation-date", alpha.getCreationDate()),
                entry("name", "alpha")));
    }

    @Test
    void blockDeviceMappingFiltersLookAtEveryMappingOfTheImage() {
        registerImages();

        assertEquals(ids(alpha), described("block-device-mapping.device-name", "/dev/sdb"));
        // The root device name alone is not a mapping: the image with no mapping has none to match.
        assertEquals(ids(beta), described("block-device-mapping.device-name", "/dev/sda1"));
        assertEquals(ids(alpha), described("block-device-mapping.snapshot-id", "snap-0123456789abcdef0"));
        assertEquals(ids(alpha), described("block-device-mapping.volume-size", "100"));
        assertEquals(ids(alpha), described("block-device-mapping.volume-size", "8"));
        assertEquals(ids(beta), described("block-device-mapping.volume-size", "20"));
        assertEquals(ids(alpha), described("block-device-mapping.volume-type", "io1"));
        assertEquals(ids(alpha), described("block-device-mapping.volume-type", "gp3"));
        assertEquals(ids(beta), described("block-device-mapping.volume-type", "gp2"));
        assertEquals(ids(alpha), described("block-device-mapping.delete-on-termination", "true"));
        assertEquals(ids(alpha, beta), described("block-device-mapping.delete-on-termination", "false"));
        assertEquals(ids(beta), described("block-device-mapping.encrypted", "true"));
        assertEquals(ids(alpha), described("block-device-mapping.encrypted", "false"));
    }

    @Test
    void theImageWithNoMappingMatchesNoBlockDeviceMappingFilter() {
        registerImages();

        for (String name : List.of("device-name", "snapshot-id", "volume-size", "volume-type",
                "delete-on-termination", "encrypted")) {
            assertFalse(described("block-device-mapping." + name, "*").contains(bare.getImageId()), name);
        }
    }

    @Test
    void tagFiltersAndTagValueLookAtTheImagesTags() {
        registerImages();

        assertEquals(ids(alpha), described("tag:Team", "blue"));
        assertEquals(Set.of(), described("tag:Team", "green"));
        assertEquals(ids(alpha), described("tag-key", "Team"));
        assertEquals(Set.of(), described("tag-key", "Env"));
        assertEquals(ids(alpha), described("tag-value", "blue"));
        assertEquals(Set.of(), described("tag-value", "green"));
    }

    @Test
    void aTwoFilterRequestMustSatisfyBoth() {
        registerImages();

        assertEquals(ids(alpha), describedBy(entry("architecture", "x86_64"), entry("tag:Team", "blue")));
        assertEquals(Set.of(), describedBy(entry("architecture", "arm64"), entry("tag:Team", "blue")));
    }

    @Test
    void documentedNamesForValuesNoImageRecordsMatchNothing() {
        registerImages();

        for (String name : List.of("boot-mode", "ena-support", "free-tier-eligible", "image-allowed", "kernel-id",
                "owner-organization-path", "platform", "product-code", "product-code.type",
                "public-ssm-parameter-name", "ramdisk-id", "sriov-net-support", "state-reason-code",
                "state-reason-message", "image-watermark.watermark-key",
                "instance-type-specification.supported-instance-type",
                "scan-result.highest-finding-severity-label")) {
            assertEquals(Set.of(), described(name, "*"), name);
        }
    }

    @Test
    void aCatalogImageAnswersTheFiltersItStores() {
        assertEquals(Set.of(CATALOG_AMAZON_LINUX_2),
                catalogDescribed(entry("description", "Amazon Linux 2 AMI")));
        assertEquals(Set.of(CATALOG_AMAZON_LINUX_2),
                catalogDescribed(entry("creation-date", "2023-04-04T00:00:00.000Z")));
        assertEquals(Set.of(CATALOG_AMAZON_LINUX_2),
                catalogDescribed(entry("image-id", "ami-amazonlinux2")));
        assertEquals(Set.of(CATALOG_AMAZON_LINUX_2),
                catalogDescribed(entry("manifest-location", "137112412989/amzn2-ami-hvm-2.0.20230404.0-x86_64-gp2")));
        assertEquals(Set.of(CATALOG_AMAZON_LINUX_2),
                catalogDescribed(entry("block-device-mapping.volume-type", "gp2"),
                        entry("image-id", CATALOG_AMAZON_LINUX_2)));
        assertEquals(Set.of(CATALOG_AMAZON_LINUX_2),
                catalogDescribed(entry("block-device-mapping.volume-size", "8"),
                        entry("image-id", CATALOG_AMAZON_LINUX_2)));
        assertEquals(Set.of(CATALOG_AMAZON_LINUX_2),
                catalogDescribed(entry("block-device-mapping.delete-on-termination", "true"),
                        entry("image-id", CATALOG_AMAZON_LINUX_2)));
        assertEquals(Set.of(), catalogDescribed(entry("block-device-mapping.snapshot-id", "snap-*"),
                entry("image-id", CATALOG_AMAZON_LINUX_2)));
        assertEquals(Set.of(), catalogDescribed(entry("description", "Amazon Linux 2 AMI"),
                entry("image-id", CATALOG_AMAZON_LINUX_2023)));
    }

    @Test
    void noAcceptedFilterNameMatchesAnImageForAValueNoImageHas() {
        registerImages();
        Set<String> names = new TreeSet<>(Ec2Service.DESCRIBE_IMAGES_FILTER_NAMES);
        names.add("tag:Name");

        List<String> matchingSome = new ArrayList<>();
        for (String name : names) {
            if (!everyImageFor(name, List.of(NO_SUCH_VALUE)).isEmpty()) {
                matchingSome.add(name);
            }
        }

        assertEquals(List.of(), matchingSome);
    }

    @Test
    void aFilterWithoutValuesMatchesNoImageWhateverItsName() {
        registerImages();
        Set<String> names = new TreeSet<>(Ec2Service.DESCRIBE_IMAGES_FILTER_NAMES);
        names.add("tag:Name");

        List<String> matchingSome = new ArrayList<>();
        for (String name : names) {
            if (!everyImageFor(name, List.of()).isEmpty()) {
                matchingSome.add(name);
            }
        }

        assertEquals(List.of(), matchingSome);
    }

    @Test
    void aFilterNameDescribeImagesDoesNotTakeIsRefused() {
        registerImages();

        for (String name : List.of("not-a-filter", "state-reason", "tags", "block-device-mapping.nothing",
                "image-watermark", "scan-result")) {
            AwsException refused = assertThrows(AwsException.class, () -> described(name, "anything"), name);

            assertEquals("InvalidParameterValue", refused.getErrorCode(), name);
            assertTrue(refused.getMessage().contains(name), name);
        }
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

    private Set<String> ids(Image... images) {
        return List.of(images).stream().map(Image::getImageId).collect(Collectors.toSet());
    }

    private Set<String> allOfThem() {
        return ids(alpha, beta, bare);
    }

    private Set<String> described(String filterName, String... values) {
        return describedBy(new SimpleEntry<>(filterName, List.of(values)));
    }

    @SafeVarargs
    private Set<String> describedBy(Map.Entry<String, List<String>>... filters) {
        List<Map.Entry<String, List<String>>> all = new ArrayList<>();
        all.add(new SimpleEntry<>("image-id", List.of(alpha.getImageId(), beta.getImageId(), bare.getImageId())));
        all.addAll(List.of(filters));
        return service.describeImages(REGION, List.of(), List.of("self"), all).stream()
                .map(Image::getImageId).collect(Collectors.toSet());
    }

    @SafeVarargs
    private Set<String> catalogDescribed(Map.Entry<String, List<String>>... filters) {
        return catalogService.describeImages(REGION, List.of(), List.of(), List.of(filters)).stream()
                .map(Image::getImageId).collect(Collectors.toSet());
    }

    /** Every image, the catalog's and the registered ones, that the one filter lets through. */
    private List<String> everyImageFor(String filterName, List<String> values) {
        List<Map.Entry<String, List<String>>> filters = List.of(new SimpleEntry<>(filterName, values));
        List<String> imageIds = new ArrayList<>();
        for (Ec2Service holder : List.of(service, catalogService)) {
            holder.describeImages(REGION, List.of(), List.of(), filters)
                    .forEach(image -> imageIds.add(image.getImageId()));
        }
        return imageIds;
    }

    private static Map.Entry<String, List<String>> entry(String name, String value) {
        return new SimpleEntry<>(name, List.of(value));
    }
}
