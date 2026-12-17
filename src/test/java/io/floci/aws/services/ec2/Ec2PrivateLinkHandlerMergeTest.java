package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.model.VpcEndpointServiceConfiguration;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.AvailabilityZone;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.w3c.dom.Document;
import org.w3c.dom.NodeList;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Ec2PrivateLinkHandlerMergeTest {
    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";
    private static final String ROOT = "arn:aws:iam::999999999999:root";
    private static final String ROLE = "arn:aws:iam::999999999999:role/app";
    private static final String LB = "arn:aws:elasticloadbalancing:us-east-1:" + ACCOUNT
            + ":loadbalancer/net/private/0123456789abcdef";
    private final AccountAwareStorageBackend<VpcEndpointServiceConfiguration> store =
            AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final ElbV2Service elb = mock(ElbV2Service.class);
    private final Ec2PrivateLinkHandler handler;

    Ec2PrivateLinkHandlerMergeTest() {
        ec2.regionResolver = new RegionResolver(REGION, ACCOUNT);
        when(ec2.describeAvailabilityZones(REGION, List.of(), List.of(), null))
                .thenReturn(List.of(Map.of("zoneName", REGION + "a")));
        AvailabilityZone zone = new AvailabilityZone();
        zone.setZoneName(REGION + "a");
        LoadBalancer loadBalancer = new LoadBalancer();
        loadBalancer.setLoadBalancerArn(LB);
        loadBalancer.setType("network");
        loadBalancer.setAvailabilityZones(List.of(zone));
        when(elb.describeLoadBalancers(REGION, List.of(), List.of(), null, null)).thenReturn(List.of(loadBalancer));
        handler = new Ec2PrivateLinkHandler(new Ec2PrivateLinkService(store, ec2, elb), ec2);
    }

    @Test
    void configurationPagesHaveStableCursorsWithoutDuplicates() throws Exception {
        String first = stored(1, Map.of());
        String second = stored(2, Map.of());
        String third = stored(3, Map.of());
        MultivaluedMap<String, String> request = form("MaxResults", "1");
        Document page = xml(handler.describe(request, REGION));
        assertEquals(List.of(first), values(page, "serviceId"));
        request.putSingle("NextToken", values(page, "nextToken").getFirst());
        page = xml(handler.describe(request, REGION));
        assertEquals(List.of(second), values(page, "serviceId"));
        request.putSingle("NextToken", values(page, "nextToken").getFirst());
        page = xml(handler.describe(request, REGION));
        assertEquals(List.of(third), values(page, "serviceId"));
        assertTrue(values(page, "nextToken").isEmpty());
    }

    @Test
    void permissionPagesRetainStoredIdsAndSortBeforePaging() throws Exception {
        String id = stored(1, Map.of(ROOT, "root-original", ROLE, "role-original"));
        MultivaluedMap<String, String> request = form("ServiceId", id, "MaxResults", "1");
        Document first = xml(handler.describePermissions(request, REGION));
        assertEquals(List.of(ROLE), values(first, "principal"));
        assertEquals(List.of("role-original"), values(first, "servicePermissionId"));
        request.putSingle("NextToken", values(first, "nextToken").getFirst());
        Document second = xml(handler.describePermissions(request, REGION));
        assertEquals(List.of(ROOT), values(second, "principal"));
        assertEquals(List.of("root-original"), values(second, "servicePermissionId"));
        assertTrue(values(second, "nextToken").isEmpty());
    }

    @Test
    void permissionModificationReturnsOnlyNewGrantsWithTheirRealIds() throws Exception {
        String id = stored(1, Map.of(ROOT, "root-original"));
        MultivaluedMap<String, String> request = form("ServiceId", id,
                "AddAllowedPrincipals.1", ROOT, "AddAllowedPrincipals.2", ROLE);
        Document modified = xml(handler.modifyPermissions(request, REGION));
        assertEquals(List.of(ROLE), values(modified, "principal"));
        String permissionId = values(modified, "servicePermissionId").getFirst();
        assertTrue(permissionId.matches("vpce-svc-perm-[0-9a-f]{17}"));
        Document described = xml(handler.describePermissions(form("ServiceId", id), REGION));
        assertTrue(values(described, "servicePermissionId").containsAll(List.of("root-original", permissionId)));
        assertTrue(values(xml(handler.modifyPermissions(request, REGION)), "principal").isEmpty());
    }

    @Test
    void createUsesUpstreamDefaultAndReportsZoneIdsAlongsideZoneNames() throws Exception {
        Document created = xml(handler.create(form("NetworkLoadBalancerArn.1", LB), REGION, List.of()));
        assertEquals(List.of("true"), values(created, "acceptanceRequired"));
        assertEquals(List.of(REGION + "a"), values(created, "availabilityZoneSet", "item"));
        assertEquals(1, values(created, "availabilityZoneIdSet", "item").size());
        assertFalse(values(created, "availabilityZoneIdSet", "item").getFirst().isBlank());
        assertEquals(List.of("false"), values(created, "managesVpcEndpoints"));
        assertEquals(1, store.scanForAccount(ACCOUNT, key -> true).size());
    }

    @Test
    void deletedLoadBalancersStopAdvertisingTheirAvailabilityZones() throws Exception {
        stored(1, Map.of());
        when(elb.describeLoadBalancers(REGION, List.of(), List.of(), null, null)).thenReturn(List.of());
        Document response = xml(handler.describe(new MultivaluedHashMap<>(), REGION));
        assertTrue(values(response, "availabilityZoneSet", "item").isEmpty());
        assertTrue(values(response, "availabilityZoneIdSet", "item").isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "1001"})
    void invalidPageSizesFail(String size) {
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> handler.describe(form("MaxResults", size), REGION)).getErrorCode());
    }

    @Test
    void unsupportedFiltersAndMalformedCursorsFail() {
        assertEquals("InvalidFilter", assertThrows(AwsException.class, () -> handler.describe(
                form("Filter.1.Name", "unsupported", "Filter.1.Value.1", "value"), REGION)).getErrorCode());
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> handler.describe(form("NextToken", "invalid-not-base64!"), REGION)).getErrorCode());
    }

    @Test
    void dryRunMutationsDoNotCreateOrModifyAService() {
        MultivaluedMap<String, String> request = form("DryRun", "true", "NetworkLoadBalancerArn.1", LB);
        assertEquals("DryRunOperation", assertThrows(AwsException.class,
                () -> handler.create(request, REGION, List.of())).getErrorCode());
        assertEquals("DryRunOperation", assertThrows(AwsException.class,
                () -> handler.modifyPermissions(request, REGION)).getErrorCode());
        assertEquals("DryRunOperation", assertThrows(AwsException.class,
                () -> handler.delete(request, REGION)).getErrorCode());
        assertTrue(store.scanForAccount(ACCOUNT, key -> true).isEmpty());
    }

    private String stored(int suffix, Map<String, String> permissions) {
        String id = "vpce-svc-" + String.format("%017x", suffix);
        VpcEndpointServiceConfiguration service = new VpcEndpointServiceConfiguration(id, true,
                List.of(LB), List.of(), List.of("ipv4"), List.of(REGION), null, null, null,
                permissions, null, Instant.EPOCH);
        store.putForAccount(ACCOUNT, REGION + "::" + id, service);
        return id;
    }

    private MultivaluedMap<String, String> form(String... pairs) {
        MultivaluedMap<String, String> result = new MultivaluedHashMap<>();
        for (int index = 0; index < pairs.length; index += 2) result.putSingle(pairs[index], pairs[index + 1]);
        return result;
    }

    private Document xml(Response response) throws Exception {
        try (response) {
            assertEquals(200, response.getStatus());
            return XmlParser.parseDocument((String) response.getEntity());
        }
    }

    private List<String> values(Document document, String tag) {
        NodeList nodes = document.getElementsByTagNameNS("*", tag);
        List<String> result = new ArrayList<>();
        for (int index = 0; index < nodes.getLength(); index++) result.add(nodes.item(index).getTextContent());
        return result;
    }

    private List<String> values(Document document, String parent, String child) {
        NodeList nodes = document.getElementsByTagNameNS("*", parent);
        List<String> result = new ArrayList<>();
        for (int index = 0; index < nodes.getLength(); index++) {
            NodeList children = nodes.item(index).getChildNodes();
            for (int item = 0; item < children.getLength(); item++) {
                if (child.equals(children.item(item).getLocalName())) result.add(children.item(item).getTextContent());
            }
        }
        return result;
    }
}
