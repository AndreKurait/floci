package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;

import java.util.AbstractMap.SimpleEntry;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DescribeInstanceTypes and DescribeInstanceTypeOfferings refuse a filter name the API reference does not list, and
 * a documented name the instance type catalog holds no value for matches no instance type, instead of leaving the
 * filter out of the match.
 */
class Ec2DescribeInstanceTypesFilterServiceTest {

    private static final String REGION = "us-east-1";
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

    private final Ec2Service service = mockModeService();

    private static List<Map.Entry<String, List<String>>> filter(String name, String... values) {
        return List.of(new SimpleEntry<>(name, List.of(values)));
    }

    private Set<String> types(List<Map.Entry<String, List<String>>> filters) {
        return service.describeInstanceTypes(List.of(), filters).stream()
                .map(type -> (String) type.get("instanceType"))
                .collect(Collectors.toSet());
    }

    private Set<String> offered(List<Map.Entry<String, List<String>>> filters) {
        return service.describeInstanceTypeOfferings(REGION, List.of(), "region", filters, null, null).items().stream()
                .map(offering -> offering.get("instanceType"))
                .collect(Collectors.toSet());
    }

    @Test
    void theAcceptedNamesAreExactlyTheOnesTheApiReferenceLists() {
        assertEquals(DOCUMENTED, Ec2Service.DESCRIBE_INSTANCE_TYPES_FILTER_NAMES);
        assertEquals(Set.of("instance-type", "location"), Ec2Service.DESCRIBE_INSTANCE_TYPE_OFFERINGS_FILTER_NAMES);
    }

    @Test
    void aNameTheApiReferenceDoesNotListIsRefused() {
        for (String name : List.of("not-a-filter", "tag:Name", "tag-key", "family", "vcpu", "location")) {
            AwsException refused = assertThrows(AwsException.class, () -> types(filter(name, "x")), name);
            assertEquals("InvalidParameterValue", refused.getErrorCode());
            assertTrue(refused.getMessage().contains(name), refused.getMessage());
        }
    }

    @Test
    void anOfferingsNameTheApiReferenceDoesNotListIsRefused() {
        for (String name : List.of("not-a-filter", "tag:Name", "current-generation", "vcpu-info.default-vcpus")) {
            AwsException refused = assertThrows(AwsException.class, () -> offered(filter(name, "x")), name);
            assertEquals("InvalidParameterValue", refused.getErrorCode());
            assertTrue(refused.getMessage().contains(name), refused.getMessage());
        }
    }

    @Test
    void aDocumentedNameWithNoStoredValueMatchesNoInstanceType() {
        assertFalse(types(List.of()).isEmpty());
        for (String name : List.of("hypervisor", "bare-metal", "free-tier-eligible", "ebs-info.encryption-support",
                "network-info.ena-support", "vcpu-info.default-cores", "supported-root-device-type",
                "processor-info.sustained-clock-speed-in-ghz")) {
            assertEquals(Set.of(), types(filter(name, "nitro", "true", "supported", "ebs", "2", "2.5")), name);
        }
    }

    @Test
    void aDocumentedNameWithNoStoredValueAndNoValuesNarrowsNothing() {
        assertEquals(types(List.of()), types(filter("hypervisor")));
        assertEquals(types(List.of()), types(filter("bare-metal")));
    }

    @Test
    void aNameWithNoStoredValueEmptiesTheAnswerBesideOneTheCatalogAnswers() {
        assertEquals(Set.of("m8gd.large"), types(filter("instance-type", "m8gd.large")));
        List<Map.Entry<String, List<String>>> both = List.of(
                new SimpleEntry<>("instance-type", List.of("m8gd.large")),
                new SimpleEntry<>("hypervisor", List.of("nitro")));
        assertEquals(Set.of(), types(both));
    }

    @Test
    void theNamesTheCatalogAnswersStillNarrowTheTypes() {
        assertEquals(Set.of("m8gd.large"), types(filter("instance-type", "m8gd.large")));
        Set<String> family = types(filter("instance-type", "m8gd.*"));
        assertTrue(family.contains("m8gd.large"));
        assertTrue(family.stream().allMatch(type -> type.startsWith("m8gd.")));
        assertTrue(family.size() < types(List.of()).size());
        assertEquals(Set.of(), types(filter("instance-type", "no-such.type")));
        assertEquals(Set.of(), types(filter("vcpu-info.default-vcpus", "-1")));
        assertEquals(Set.of(), types(filter("memory-info.size-in-mib", "-1")));
        assertEquals(Set.of(), types(filter("processor-info.supported-architecture", "no-such-architecture")));
    }

    @Test
    void anOfferingsFilterOfAListedNameStillNarrowsTheOfferings() {
        assertEquals(Set.of("m8gd.large"), offered(filter("instance-type", "m8gd.large")));
        assertEquals(Set.of(), offered(filter("location", "eu-west-1")));
        assertFalse(offered(filter("location", REGION)).isEmpty());
        assertEquals(offered(List.of()), offered(filter("location", REGION)));
    }
}
