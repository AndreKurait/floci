package io.floci.aws.services.cloudmap;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudmap.model.Instance;
import io.floci.aws.services.cloudmap.model.Service;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudMapServiceTest {

    private static final String REGION = "us-east-1";
    private static final String A_RECORD_DNS_CONFIG =
            "{\"RoutingPolicy\":\"MULTIVALUE\",\"DnsRecords\":[{\"Type\":\"A\",\"TTL\":60}]}";

    @Inject
    CloudMapService cloudMapService;

    @Test
    void updateServiceChangesTheTtlOfTheExistingRecords() {
        Service service = createService(privateDnsNamespace(), "ttl", "original", A_RECORD_DNS_CONFIG);

        cloudMapService.updateService(service.getId(), "original",
                "{\"RoutingPolicy\":\"MULTIVALUE\",\"DnsRecords\":[{\"Type\":\"A\",\"TTL\":30}]}", null);

        assertTrue(cloudMapService.getService(service.getId()).getDnsConfig().contains("\"TTL\":30"));
    }

    @Test
    void updateServiceAcceptsTheSameRecordsInAnotherOrder() {
        Service service = createService(privateDnsNamespace(), "order", "original",
                "{\"RoutingPolicy\":\"MULTIVALUE\",\"DnsRecords\":[{\"Type\":\"A\",\"TTL\":60},"
                        + "{\"Type\":\"AAAA\",\"TTL\":60}]}");

        cloudMapService.updateService(service.getId(), "original",
                "{\"RoutingPolicy\":\"MULTIVALUE\",\"DnsRecords\":[{\"Type\":\"AAAA\",\"TTL\":30},"
                        + "{\"Type\":\"A\",\"TTL\":30}]}", null);

        String stored = cloudMapService.getService(service.getId()).getDnsConfig();
        assertTrue(stored.contains("\"TTL\":30"));
        assertFalse(stored.contains("\"TTL\":60"));
    }

    @Test
    void updateServiceRejectsAChangedRecordType() {
        Service service = createService(privateDnsNamespace(), "type", "original", A_RECORD_DNS_CONFIG);

        AwsException error = assertThrows(AwsException.class, () -> cloudMapService.updateService(
                service.getId(), "changed",
                "{\"RoutingPolicy\":\"MULTIVALUE\",\"DnsRecords\":[{\"Type\":\"AAAA\",\"TTL\":60}]}", null));

        assertEquals("InvalidInput", error.getErrorCode());
        Service stored = cloudMapService.getService(service.getId());
        assertEquals(A_RECORD_DNS_CONFIG, stored.getDnsConfig());
        assertEquals("original", stored.getDescription());
    }

    @Test
    void updateServiceRejectsAChangedRoutingPolicy() {
        Service service = createService(privateDnsNamespace(), "routing", "original", A_RECORD_DNS_CONFIG);

        AwsException error = assertThrows(AwsException.class, () -> cloudMapService.updateService(
                service.getId(), "original",
                "{\"RoutingPolicy\":\"WEIGHTED\",\"DnsRecords\":[{\"Type\":\"A\",\"TTL\":60}]}", null));

        assertEquals("InvalidInput", error.getErrorCode());
        assertEquals(A_RECORD_DNS_CONFIG, cloudMapService.getService(service.getId()).getDnsConfig());
    }

    @Test
    void updateServiceRejectsAnAddedRecord() {
        Service service = createService(privateDnsNamespace(), "added", "original", A_RECORD_DNS_CONFIG);

        AwsException error = assertThrows(AwsException.class, () -> cloudMapService.updateService(
                service.getId(), "original",
                "{\"RoutingPolicy\":\"MULTIVALUE\",\"DnsRecords\":[{\"Type\":\"A\",\"TTL\":60},"
                        + "{\"Type\":\"A\",\"TTL\":60}]}", null));

        assertEquals("InvalidInput", error.getErrorCode());
        assertEquals(A_RECORD_DNS_CONFIG, cloudMapService.getService(service.getId()).getDnsConfig());
    }

    @Test
    void updateServiceRejectsADnsConfigForAServiceWithoutOne() {
        Service service = createService(privateDnsNamespace(), "nodns", null, null);

        AwsException error = assertThrows(AwsException.class, () -> cloudMapService.updateService(
                service.getId(), null, "{\"DnsRecords\":[{\"Type\":\"A\",\"TTL\":60}]}", null));

        assertEquals("InvalidInput", error.getErrorCode());
        assertNull(cloudMapService.getService(service.getId()).getDnsConfig());
    }

    @Test
    void filterInstancesKeepsOnlyInstancesWithEveryRequestedAttribute() {
        Service service = createService(privateDnsNamespace(), "attrs", null, null);
        register(service, "prod", Map.of("AWS_INSTANCE_IPV4", "10.0.0.1", "stage", "prod", "tier", "web"));
        register(service, "dev", Map.of("AWS_INSTANCE_IPV4", "10.0.0.2", "stage", "dev", "tier", "web"));

        assertEquals(List.of("prod"), instanceIds(cloudMapService.filterInstances(
                service.getId(), "ALL", Map.of("stage", "prod", "tier", "web"))));
        assertEquals(List.of(), cloudMapService.filterInstances(service.getId(), "ALL", Map.of("stage", "qa")));
        assertEquals(2, cloudMapService.filterInstances(service.getId(), "ALL", Map.of()).size());
        assertEquals(2, cloudMapService.filterInstances(service.getId(), null, null).size());
    }

    @Test
    void filterInstancesAppliesTheHealthFilter() {
        Service service = createService(privateDnsNamespace(), "health", null, null);
        register(service, "up", Map.of("AWS_INSTANCE_IPV4", "10.0.0.1"));
        register(service, "down", Map.of("AWS_INSTANCE_IPV4", "10.0.0.2"));
        cloudMapService.getInstance(service.getId(), "down", REGION).setHealthStatus("UNHEALTHY");

        assertEquals(List.of("up"), instanceIds(cloudMapService.filterInstances(service.getId(), "HEALTHY", Map.of())));
        assertEquals(List.of("down"), instanceIds(cloudMapService.filterInstances(service.getId(), "UNHEALTHY", Map.of())));
        assertEquals(2, cloudMapService.filterInstances(service.getId(), "ALL", Map.of()).size());
    }

    @Test
    void filterInstancesRejectsAnUnknownService() {
        AwsException error = assertThrows(AwsException.class,
                () -> cloudMapService.filterInstances("srv-missing", "ALL", Map.of()));

        assertEquals("ServiceNotFound", error.getErrorCode());
    }

    @Test
    void updateServiceAttributesAddsNewKeysAndReplacesExistingOnes() {
        Service service = createService(privateDnsNamespace(), "attrset", null, null);

        cloudMapService.updateServiceAttributes(service.getId(), Map.of("a", "1", "b", "2"), REGION);
        cloudMapService.updateServiceAttributes(service.getId(), Map.of("b", "3", "c", "4"), REGION);

        assertEquals(Map.of("a", "1", "b", "3", "c", "4"), cloudMapService.getService(service.getId()).getAttributes());
    }

    @Test
    void updateServiceAttributesRefusesAThirtyFirstKeyAndStoresNothingFromTheRequest() {
        Service service = createService(privateDnsNamespace(), "attrlimit", null, null);
        Map<String, String> thirty = new LinkedHashMap<>();
        for (int i = 0; i < 30; i++) {
            thirty.put("k" + i, "v");
        }
        cloudMapService.updateServiceAttributes(service.getId(), thirty, REGION);

        AwsException error = assertThrows(AwsException.class, () ->
                cloudMapService.updateServiceAttributes(service.getId(), Map.of("k0", "changed", "extra", "v"), REGION));

        assertEquals("ServiceAttributesLimitExceededException", error.getErrorCode());
        Map<String, String> stored = cloudMapService.getService(service.getId()).getAttributes();
        assertEquals(30, stored.size());
        assertEquals("v", stored.get("k0"));
        assertFalse(stored.containsKey("extra"));
    }

    @Test
    void updateServiceAttributesOverwritingExistingKeysAtTheLimitIsAllowed() {
        Service service = createService(privateDnsNamespace(), "attrfull", null, null);
        Map<String, String> thirty = new LinkedHashMap<>();
        for (int i = 0; i < 30; i++) {
            thirty.put("k" + i, "v");
        }
        cloudMapService.updateServiceAttributes(service.getId(), thirty, REGION);

        cloudMapService.updateServiceAttributes(service.getId(), Map.of("k0", "changed"), REGION);

        assertEquals("changed", cloudMapService.getService(service.getId()).getAttributes().get("k0"));
    }

    @Test
    void updateServiceAttributesRequiresAtLeastOneAttribute() {
        Service service = createService(privateDnsNamespace(), "attrnone", null, null);

        AwsException error = assertThrows(AwsException.class,
                () -> cloudMapService.updateServiceAttributes(service.getId(), Map.of(), REGION));

        assertEquals("InvalidInput", error.getErrorCode());
    }

    @Test
    void deleteServiceAttributesRemovesTheNamedKeysAndIgnoresUnknownOnes() {
        Service service = createService(privateDnsNamespace(), "attrdel", null, null);
        cloudMapService.updateServiceAttributes(service.getId(), Map.of("a", "1", "b", "2"), REGION);

        cloudMapService.deleteServiceAttributes(service.getId(), List.of("a", "never-there"), REGION);

        assertEquals(Map.of("b", "2"), cloudMapService.getService(service.getId()).getAttributes());
    }

    @Test
    void deleteServiceAttributesRequiresAtLeastOneKey() {
        Service service = createService(privateDnsNamespace(), "attrdelnone", null, null);

        AwsException error = assertThrows(AwsException.class,
                () -> cloudMapService.deleteServiceAttributes(service.getId(), List.of(), REGION));

        assertEquals("InvalidInput", error.getErrorCode());
    }

    @Test
    void serviceAttributesOfAServiceInAnotherRegionAreNotFound() {
        Service service = createService(privateDnsNamespace(), "attrregion", null, null);

        AwsException error = assertThrows(AwsException.class,
                () -> cloudMapService.updateServiceAttributes(service.getId(), Map.of("a", "1"), "eu-west-1"));

        assertEquals("ServiceNotFound", error.getErrorCode());
    }

    private void register(Service service, String instanceId, Map<String, String> attributes) {
        cloudMapService.registerInstance(service.getId(), instanceId, null, attributes, REGION);
    }

    private static List<String> instanceIds(List<Instance> instances) {
        return instances.stream().map(Instance::getInstanceId).sorted().toList();
    }

    private String privateDnsNamespace() {
        String name = "svctest" + UUID.randomUUID().toString().substring(0, 8) + ".internal";
        return cloudMapService.createPrivateDnsNamespace(name, "vpc-dns", null, null, Map.of(), REGION)
                .getTargets().get("NAMESPACE");
    }

    private Service createService(String namespaceId, String name, String description, String dnsConfig) {
        return cloudMapService.createService(name, namespaceId, null, description,
                dnsConfig, null, null, null, Map.of(), REGION);
    }
    @Test
    void regionalUpdatesAndDiscoveryRejectForeignResourcesWithoutChangingThem() {
        String namespaceId = cloudMapService.createHttpNamespace("regional-" + UUID.randomUUID(), null,
                "original", Map.of("owner", "original"), REGION).getTargets().get("NAMESPACE");
        Service service = cloudMapService.createService("api", namespaceId, null, "original", null,
                null, null, null, Map.of("owner", "original"), REGION);
        try {
            assertEquals("NamespaceNotFound", assertThrows(AwsException.class,
                    () -> cloudMapService.updateNamespace(namespaceId, "foreign", "eu-west-1")).getErrorCode());
            assertEquals("ServiceNotFound", assertThrows(AwsException.class,
                    () -> cloudMapService.updateService(service.getId(), "foreign", null, null, "eu-west-1"))
                    .getErrorCode());
            assertEquals("ServiceNotFound", assertThrows(AwsException.class,
                    () -> cloudMapService.filterInstances(service.getId(), "ALL", Map.of(), "eu-west-1"))
                    .getErrorCode());
            assertEquals("original", cloudMapService.getNamespace(namespaceId, REGION).getDescription());
            assertEquals("original", cloudMapService.getService(service.getId(), REGION).getDescription());
            cloudMapService.updateNamespace(namespaceId, "updated", REGION);
            cloudMapService.updateService(service.getId(), "updated", null, null, REGION);
            assertEquals("updated", cloudMapService.getNamespace(namespaceId, REGION).getDescription());
            assertEquals("updated", cloudMapService.getService(service.getId(), REGION).getDescription());
        } finally {
            cloudMapService.deleteService(service.getId(), REGION);
            cloudMapService.deleteNamespace(namespaceId, REGION);
        }
    }

    @Test
    void deletingALegacyServiceRepairsItsActualNamespaceCount() {
        String namespaceId = cloudMapService.createHttpNamespace("legacy-" + UUID.randomUUID(), null,
                null, Map.of(), REGION).getTargets().get("NAMESPACE");
        Service service = cloudMapService.createService("api", namespaceId, null, null, null,
                null, null, null, Map.of(), REGION);
        // Older callers allowed this relationship. Model that persisted state without allowing new cross-Region creates.
        service.setRegion("eu-west-1");
        assertEquals(1, cloudMapService.getNamespace(namespaceId, REGION).getServiceCount());
        cloudMapService.deleteService(service.getId(), "eu-west-1");
        assertEquals(0, cloudMapService.getNamespace(namespaceId, REGION).getServiceCount());
        cloudMapService.deleteNamespace(namespaceId, REGION);
    }

    @Test
    void legacyRecordsWithoutARegionKeepTheirExistingFallback() {
        String namespaceId = cloudMapService.createHttpNamespace("legacy-" + UUID.randomUUID(), null,
                null, Map.of(), REGION).getTargets().get("NAMESPACE");
        Service service = cloudMapService.createService("api", namespaceId, null, null, null,
                null, null, null, Map.of(), REGION);
        cloudMapService.getNamespace(namespaceId, REGION).setRegion(null);
        service.setRegion(null);
        try {
            cloudMapService.updateNamespace(namespaceId, "legacy namespace", "eu-west-1");
            cloudMapService.updateService(service.getId(), "legacy service", null, null, "eu-west-1");
            assertEquals("legacy namespace", cloudMapService.getNamespace(namespaceId, REGION).getDescription());
            assertEquals("legacy service", cloudMapService.getService(service.getId(), REGION).getDescription());
            assertTrue(cloudMapService.filterInstances(service.getId(), "ALL", Map.of(), "eu-west-1").isEmpty());
        } finally {
            cloudMapService.deleteService(service.getId(), "eu-west-1");
            cloudMapService.deleteNamespace(namespaceId, "eu-west-1");
        }
    }

}
