package io.floci.aws.services.ec2.model;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VpcEndpointServiceConfigurationPersistenceTest {
    private static final String SERVICE_ID = "vpce-svc-0123456789abcdef0";
    private static final String PRINCIPAL = "arn:aws:iam::123456789012:root";
    private static final String PERMISSION_ID = "vpce-svc-perm-fedcba98765432100";
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @Test
    void forkTypedPermissionListsAndAllNativeMetadataSurviveReload() {
        String stored = """
                {"serviceId":"vpce-svc-0123456789abcdef0","serviceName":"com.amazonaws.vpce.us-east-1.service",
                 "serviceType":"Interface","serviceState":"Available","region":"us-east-1","ownerId":"123456789012",
                 "acceptanceRequired":true,"networkLoadBalancerArns":["nlb"],"gatewayLoadBalancerArns":[],
                 "availabilityZones":["us-east-1a"],"supportedIpAddressTypes":["ipv4","ipv6"],
                 "supportedRegions":["us-east-1","eu-west-1"],"privateDnsName":"private.example.test",
                 "privateDnsVerificationName":"_verify","privateDnsVerificationValue":"vpce:value",
                 "allowedPrincipals":[{"principal":"arn:aws:iam::123456789012:root","principalType":"Account"}],
                 "clientToken":"replay","futureField":"ignored"}
                """;
        VpcEndpointServiceConfiguration loaded = mapper.readValue(stored, VpcEndpointServiceConfiguration.class);
        assertEquals("Account", loaded.getAllowedPrincipals().getFirst().getPrincipalType());
        assertNull(loaded.getAllowedPrincipals().getFirst().getServicePermissionId());
        String derived = loaded.allowedPrincipals().get(PRINCIPAL);
        assertTrue(derived.matches("vpce-svc-perm-[0-9a-f]{17}"));

        VpcEndpointServiceConfiguration reloaded = mapper.readValue(
                mapper.writeValueAsBytes(loaded), VpcEndpointServiceConfiguration.class);
        assertEquals(derived, reloaded.allowedPrincipals().get(PRINCIPAL));
        assertEquals(loaded.getServiceId(), reloaded.getServiceId());
        assertEquals(loaded.getServiceName(), reloaded.getServiceName());
        assertEquals(loaded.getServiceType(), reloaded.getServiceType());
        assertEquals(loaded.getServiceState(), reloaded.getServiceState());
        assertEquals(loaded.getRegion(), reloaded.getRegion());
        assertEquals(loaded.getOwnerId(), reloaded.getOwnerId());
        assertEquals(loaded.isAcceptanceRequired(), reloaded.isAcceptanceRequired());
        assertEquals(loaded.getNetworkLoadBalancerArns(), reloaded.getNetworkLoadBalancerArns());
        assertEquals(loaded.getGatewayLoadBalancerArns(), reloaded.getGatewayLoadBalancerArns());
        assertEquals(loaded.getAvailabilityZones(), reloaded.getAvailabilityZones());
        assertEquals(loaded.getSupportedIpAddressTypes(), reloaded.getSupportedIpAddressTypes());
        assertEquals(loaded.getSupportedRegions(), reloaded.getSupportedRegions());
        assertEquals(loaded.getPrivateDnsName(), reloaded.getPrivateDnsName());
        assertEquals(loaded.getPrivateDnsVerificationName(), reloaded.getPrivateDnsVerificationName());
        assertEquals(loaded.getPrivateDnsVerificationValue(), reloaded.getPrivateDnsVerificationValue());
        assertEquals(loaded.getClientToken(), reloaded.getClientToken());
    }

    @Test
    void upstreamPrincipalMapsKeepOriginalPermissionIdsAndCreationTimeAcrossMigration() {
        String stored = """
                {"serviceId":"vpce-svc-0123456789abcdef0","acceptanceRequired":false,
                 "networkLoadBalancerArns":["nlb"],"gatewayLoadBalancerArns":[],
                 "supportedIpAddressTypes":["ipv4"],"supportedRegions":["us-east-1"],
                 "privateDnsName":null,"privateDnsVerificationName":null,"privateDnsVerificationValue":null,
                 "allowedPrincipals":{"arn:aws:iam::123456789012:root":"vpce-svc-perm-fedcba98765432100"},
                 "clientToken":"upstream-replay","creationTime":"2026-12-01T00:00:00Z"}
                """;
        VpcEndpointServiceConfiguration loaded = mapper.readValue(stored, VpcEndpointServiceConfiguration.class);
        assertEquals(Map.of(PRINCIPAL, PERMISSION_ID), loaded.allowedPrincipals());
        assertEquals("Account", loaded.getAllowedPrincipals().getFirst().getPrincipalType());
        assertEquals(PERMISSION_ID, loaded.getAllowedPrincipals().getFirst().getServicePermissionId());
        assertEquals(Instant.parse("2026-12-01T00:00:00Z"), loaded.creationTime());
        assertFalse(loaded.acceptanceRequired());

        VpcEndpointServiceConfiguration reloaded = mapper.readValue(
                mapper.writeValueAsBytes(loaded), VpcEndpointServiceConfiguration.class);
        assertEquals(loaded.allowedPrincipals(), reloaded.allowedPrincipals());
        assertEquals(loaded.creationTime(), reloaded.creationTime());
        assertEquals(loaded.clientToken(), reloaded.clientToken());
    }

    @Test
    void upstreamConstructorAndRecordAccessorsRetainEveryComponent() {
        List<String> networkArns = new ArrayList<>(List.of("nlb"));
        Instant created = Instant.parse("2026-12-01T00:00:00Z");
        VpcEndpointServiceConfiguration service = new VpcEndpointServiceConfiguration(SERVICE_ID, true,
                networkArns, List.of(), List.of("ipv4"), List.of("us-east-1"), "private.example.test",
                "_verify", "vpce:value", Map.of(PRINCIPAL, PERMISSION_ID), "replay", created);
        networkArns.clear();

        assertEquals(SERVICE_ID, service.serviceId());
        assertTrue(service.acceptanceRequired());
        assertEquals(List.of("nlb"), service.networkLoadBalancerArns());
        assertEquals(List.of(), service.gatewayLoadBalancerArns());
        assertEquals(List.of("ipv4"), service.supportedIpAddressTypes());
        assertEquals(List.of("us-east-1"), service.supportedRegions());
        assertEquals("private.example.test", service.privateDnsName());
        assertEquals("_verify", service.privateDnsVerificationName());
        assertEquals("vpce:value", service.privateDnsVerificationValue());
        assertEquals(Map.of(PRINCIPAL, PERMISSION_ID), service.allowedPrincipals());
        assertEquals("replay", service.clientToken());
        assertEquals(created, service.creationTime());
        assertThrows(UnsupportedOperationException.class, () -> service.networkLoadBalancerArns().clear());
        assertThrows(UnsupportedOperationException.class, () -> service.allowedPrincipals().clear());
    }

    @ParameterizedTest
    @ValueSource(strings = {"42", "\"invalid\"", "[42]", "{\"principal\":42}", "{\"\":\"permission\"}",
            "[{\"principal\":null}]", "[{\"principal\":\"*\",\"servicePermissionId\":42}]"})
    void corruptStoredPermissionsFailInsteadOfBeingSilentlyDiscarded(String permissions) {
        String stored = "{\"serviceId\":\"" + SERVICE_ID + "\",\"allowedPrincipals\":" + permissions + "}";
        assertThrows(RuntimeException.class,
                () -> mapper.readValue(stored, VpcEndpointServiceConfiguration.class));
    }

    @Test
    void principalTypesArePreservedForWildcardIamPathsAndOrganizationUnits() {
        String role = "arn:aws:iam::123456789012:role/team/role";
        String unit = "arn:aws:organizations::123456789012:ou/o-example/ou-example";
        VpcEndpointServiceConfiguration service = new VpcEndpointServiceConfiguration(SERVICE_ID, true,
                List.of("nlb"), List.of(), List.of("ipv4"), List.of("us-east-1"), null, null, null,
                Map.of("*", "all", role, "role", unit, "unit"), null, Instant.EPOCH);
        Map<String, String> types = service.getAllowedPrincipals().stream().collect(
                Collectors.toMap(VpcEndpointServicePermission::getPrincipal,
                        VpcEndpointServicePermission::getPrincipalType));

        assertEquals("All", types.get("*"));
        assertEquals("Role", types.get(role));
        assertEquals("OrganizationUnit", types.get(unit));
        assertNull(service.getOwnerId(), "The model must not invent ownership absent from an upstream record");
        assertNull(service.getRegion(), "The service must recover Region from its account-scoped storage key");
    }
}
