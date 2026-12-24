package io.floci.aws.services.lightsail;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An instance or static IP has an address no other one of its account and Region has. */
class LightsailAddressesTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    /** Names with one hash, from which an address is looked for. */
    private static final List<String> ALIKE = List.of("AaAa", "AaBB", "BBAa", "BBBB");

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final AccountAwareStorageBackend<ObjectNode> resources = AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final LightsailService service = service();

    @Test
    void namesWithOneHashGetDifferentAddresses() {
        assertEquals(1, ALIKE.stream().map(String::hashCode).distinct().count());
        ALIKE.parallelStream().forEach(name -> {
            createInstances(REGION, name);
            service.allocateStaticIp(REGION, name);
        });
        assertEquals(2 * ALIKE.size(), publicAddresses().size());
        assertEquals(ALIKE.size(), new HashSet<>(ALIKE.stream().map(name -> address(name, "privateIpAddress")).toList())
                .size());
    }

    @Test
    void anotherRegionHasAddressesOfItsOwn() {
        createInstances(REGION, "AaAa");
        createInstances("eu-west-1", "AaBB");
        assertEquals(address("AaAa", "publicIpAddress"),
                service.getInstance("eu-west-1", "AaBB").at("/instance/publicIpAddress").stringValue());
    }

    @Test
    void anInstanceGetsAFreeAddressWhenItsStaticIpIsTaken() {
        createInstances(REGION, "AaAa");
        String first = address("AaAa", "publicIpAddress");
        service.allocateStaticIp(REGION, "AaBB");
        attach("AaBB", "AaAa");
        String fixed = staticIp("AaBB");
        assertEquals(fixed, address("AaAa", "publicIpAddress"));
        createInstances(REGION, "BBAa");
        assertEquals(first, address("BBAa", "publicIpAddress"));

        service.detachStaticIp(REGION, "AaBB");
        assertTrue(Set.of(first, fixed).stream().noneMatch(address("AaAa", "publicIpAddress")::equals));
        assertEquals(fixed, staticIp("AaBB"));
        assertEquals(3, publicAddresses().size());

        attach("AaBB", "AaAa");
        service.releaseStaticIp(REGION, "AaBB");
        assertTrue(Set.of(first, fixed).stream().noneMatch(address("AaAa", "publicIpAddress")::equals));
        assertEquals(2, publicAddresses().size());
    }

    @Test
    void addressesGoOnInAnotherRangeOnceTheFirstIsHeld() {
        createInstances(REGION, IntStream.range(0, 450).mapToObj(number -> "web-" + number).toArray(String[]::new));
        Set<String> given = publicAddresses();
        assertEquals(450, given.size());
        assertEquals(200, given.stream().filter(address -> address.startsWith("203.0.113.")).count());
        assertEquals(250, given.stream().filter(address -> address.startsWith("100.64.")).count());
    }

    @Test
    void aStoredAddressStaysAsItIs() {
        createInstances(REGION, "AaAa");
        String shared = address("AaAa", "publicIpAddress");
        resources.put(REGION + ":Instance:old", mapper.createObjectNode().put("name", "old")
                .put("resourceType", "Instance").put("publicIpAddress", shared));
        createInstances(REGION, "AaBB");
        assertEquals(shared, address("old", "publicIpAddress"));
        assertEquals(shared, address("AaAa", "publicIpAddress"));
        assertNotEquals(shared, address("AaBB", "publicIpAddress"));
    }

    private void createInstances(String region, String... names) {
        ArrayNode given = mapper.createArrayNode();
        List.of(names).forEach(given::add);
        service.createInstances(region, mapper.createObjectNode().put("availabilityZone", region + "a")
                .put("blueprintId", "ubuntu_24_04").put("bundleId", "nano_3_0").set("instanceNames", given));
    }

    private void attach(String staticIp, String instance) {
        service.attachStaticIp(REGION, mapper.createObjectNode().put("staticIpName", staticIp)
                .put("instanceName", instance));
    }

    private String address(String instance, String member) {
        return service.getInstance(REGION, instance).at("/instance/" + member).stringValue();
    }

    private String staticIp(String name) {
        return service.getStaticIp(REGION, name).at("/staticIp/ipAddress").stringValue();
    }

    /** The public addresses the instances and static IPs of the Region have. */
    private Set<String> publicAddresses() {
        Set<String> addresses = new HashSet<>();
        service.getInstances(REGION).path("instances")
                .forEach(instance -> addresses.add(instance.path("publicIpAddress").stringValue()));
        service.getStaticIps(REGION).path("staticIps").forEach(ip -> addresses.add(ip.path("ipAddress").stringValue()));
        return addresses;
    }

    private LightsailService service() {
        StorageFactory storageFactory = new StorageFactory(null, null) {
            @Override
            @SuppressWarnings("unchecked")
            public synchronized <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                    TypeReference<Map<String, V>> typeReference) {
                return "lightsail-resources.json".equals(fileName)
                        ? (AccountAwareStorageBackend<V>) resources : AccountAwareStorageBackend.inMemory(ACCOUNT);
            }
        };
        return new LightsailService(storageFactory, mapper, new RegionResolver(REGION, ACCOUNT));
    }
}
