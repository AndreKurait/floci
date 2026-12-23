package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.model.VpcEndpoint;
import io.floci.aws.services.ec2.model.VpcEndpointServiceConfiguration;
import io.floci.aws.services.ec2.model.VpcEndpointServicePermission;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Ec2PrivateLinkServiceMergeTest {
    private static final String OWNER = "123456789012";
    private static final String CONSUMER = "999999999999";
    private static final String REGION = "us-east-1";
    private static final String SERVICE_ID = "vpce-svc-0123456789abcdef0";
    private static final String ROOT = "arn:aws:iam::" + CONSUMER + ":root";
    private static final String LB_ARN = "arn:aws:elasticloadbalancing:us-east-1:" + OWNER
            + ":loadbalancer/net/private/0123456789abcdef";
    private final AccountAwareStorageBackend<VpcEndpointServiceConfiguration> store =
            AccountAwareStorageBackend.inMemory(OWNER);

    @Test
    void upstreamRecordsRecoverMetadataFromTheirStoredAccountAndRegion() {
        VpcEndpointServiceConfiguration legacy = legacy(Map.of(ROOT, "vpce-svc-perm-original"));
        store.putForAccount(OWNER, key(), legacy);
        Ec2PrivateLinkService provider = service(OWNER);

        VpcEndpointServiceConfiguration loaded = provider.require(REGION, SERVICE_ID);
        assertEquals(OWNER, loaded.getOwnerId());
        assertEquals(REGION, loaded.getRegion());
        assertEquals("com.amazonaws.vpce." + REGION + "." + SERVICE_ID, loaded.getServiceName());
        assertEquals("Interface", loaded.getServiceType());
        assertEquals(List.of(REGION + "a"), loaded.getAvailabilityZones());
        assertEquals(Instant.EPOCH, loaded.creationTime());
        assertEquals("vpce-svc-perm-original", loaded.allowedPrincipals().get(ROOT));
        assertThrows(AwsException.class, () -> service(CONSUMER).require(REGION, SERVICE_ID));
    }

    @Test
    void migratedPermissionsEnforceConsumerAdmissionAndRevocation() {
        store.putForAccount(OWNER, key(), legacy(Map.of(ROOT, "vpce-svc-perm-original")));
        Ec2PrivateLinkService provider = service(OWNER);
        Ec2PrivateLinkService consumer = service(CONSUMER);
        String name = provider.require(REGION, SERVICE_ID).getServiceName();

        assertTrue(consumer.visibleService(REGION, name).isPresent());
        assertEquals(Optional.of(Ec2PrivateLinkService.PENDING_ACCEPTANCE),
                consumer.admitEndpoint(REGION, name, "Interface"));
        provider.modifyPermissions(REGION, SERVICE_ID, List.of(), List.of(ROOT));
        assertThrows(AwsException.class, () -> consumer.visibleService(REGION, name));
        assertThrows(AwsException.class, () -> consumer.admitEndpoint(REGION, name, "Interface"));
        assertFalse(provider.allowedPrincipals(REGION, SERVICE_ID).containsKey(ROOT));
    }

    @Test
    void conflictingOwnerRegionOrStoredIdIsNotSilentlyReassigned() {
        Ec2PrivateLinkService provider = service(OWNER);
        for (String mismatch : List.of("owner", "region", "id")) {
            VpcEndpointServiceConfiguration legacy = legacy(Map.of());
            switch (mismatch) {
                case "owner" -> legacy.setOwnerId(CONSUMER);
                case "region" -> legacy.setRegion("eu-west-1");
                case "id" -> legacy.setServiceId("vpce-svc-different");
                default -> throw new IllegalArgumentException(mismatch);
            }
            store.putForAccount(OWNER, key(), legacy);
            assertThrows(AwsException.class, () -> provider.require(REGION, SERVICE_ID));
            assertTrue(provider.describe(REGION, List.of()).isEmpty());
            assertTrue(provider.visibleServices(REGION).isEmpty());
        }
    }

    @Test
    void permissionIdsSurviveDuplicatesAndChangeOnlyAfterRevocation() {
        store.putForAccount(OWNER, key(), legacy(Map.of(ROOT, "vpce-svc-perm-original")));
        Ec2PrivateLinkService provider = service(OWNER);

        assertTrue(provider.modifyPermissionsWithIds(REGION, SERVICE_ID, List.of(ROOT), List.of()).isEmpty());
        assertEquals("vpce-svc-perm-original", provider.allowedPrincipals(REGION, SERVICE_ID).get(ROOT));
        Map<String, String> replaced = provider.modifyPermissionsWithIds(
                REGION, SERVICE_ID, List.of(ROOT), List.of(ROOT));
        assertTrue(replaced.get(ROOT).matches("vpce-svc-perm-[0-9a-f]{17}"));
        assertNotEquals("vpce-svc-perm-original", replaced.get(ROOT));
        assertEquals(replaced, provider.allowedPrincipals(REGION, SERVICE_ID));
        assertEquals(replaced.get(ROOT), provider.modifyPermissions(
                REGION, SERVICE_ID, List.of(ROOT), List.of()).getFirst().getServicePermissionId());
    }

    /** An endpoint is {@code pending} while its network is made: accepted already, and still the owner's to reject. */
    @Test
    void aPendingConnectionHoldsTheServiceIsAcceptedAlreadyAndCanBeRejected() {
        store.putForAccount(OWNER, key(), legacy(Map.of()));
        VpcEndpoint endpoint = new VpcEndpoint();
        endpoint.setVpcEndpointId("vpce-0123456789abcdef0");
        endpoint.setServiceName("com.amazonaws.vpce." + REGION + "." + SERVICE_ID);
        endpoint.setState("pending");
        Ec2Service ec2 = mock(Ec2Service.class);
        ec2.regionResolver = new RegionResolver(REGION, OWNER);
        when(ec2.endpointsOfServices(REGION, Set.of(endpoint.getServiceName()))).thenReturn(
                List.of(new AccountAwareStorageBackend.OwnedEntry<>(CONSUMER, endpoint)));
        when(ec2.changeEndpointConnectionState(eq(CONSUMER), eq(REGION), eq(endpoint.getVpcEndpointId()),
                eq(endpoint.getServiceName()), any(), any())).thenAnswer(change -> {
                    Set<String> from = change.getArgument(4);
                    if (from.contains(endpoint.getState())) {
                        endpoint.setState(change.getArgument(5));
                    }
                    return Optional.of(endpoint);
                });
        Ec2PrivateLinkService provider = new Ec2PrivateLinkService(store, ec2, mock(ElbV2Service.class));
        List<String> endpoints = List.of(endpoint.getVpcEndpointId());

        assertEquals(List.of(), provider.acceptConnections(REGION, SERVICE_ID, endpoints));
        assertEquals("pending", endpoint.getState(), "its network is still being made");
        assertEquals("ExistingVpcEndpointConnections",
                provider.delete(REGION, List.of(SERVICE_ID)).getFirst().code());
        assertEquals(List.of(), provider.rejectConnections(REGION, SERVICE_ID, endpoints));
        assertEquals("rejected", endpoint.getState());
    }

    @Test
    void upstreamCreateDefaultsAndLegacyExplicitAutoAcceptBothRemainAvailable() {
        Ec2PrivateLinkService provider = service(OWNER);
        VpcEndpointServiceConfiguration pending = provider.create(REGION,
                new Ec2PrivateLinkService.CreateRequest(null, null, List.of(LB_ARN), List.of(),
                        List.of(), List.of("eu-west-1"), "new"), List.of());
        assertTrue(pending.isAcceptanceRequired());
        assertEquals(List.of("eu-west-1"), pending.getSupportedRegions());
        assertTrue(pending.creationTime().isAfter(Instant.EPOCH));
        assertEquals(pending.getServiceId(), provider.create(REGION,
                new Ec2PrivateLinkService.CreateRequest(false, null, List.of(LB_ARN), List.of(),
                        List.of("ipv6"), List.of(), "new"), List.of()).getServiceId());
        assertTrue(pending.isAcceptanceRequired(), "Client-token replay must not mutate the original request");

        VpcEndpointServiceConfiguration automatic = provider.create(REGION,
                new Ec2PrivateLinkService.ServiceSpec(false, List.of(LB_ARN), List.of(), null,
                        List.of(), List.of(), List.of(), "legacy"));
        provider.modifyPermissions(REGION, automatic.getServiceId(), List.of(ROOT), List.of());
        assertEquals(Optional.of(Ec2PrivateLinkService.AVAILABLE),
                service(CONSUMER).admitEndpoint(REGION, automatic.getServiceName(), "Interface"));
    }

    @Test
    void invalidMigratedPrincipalCannotGrantAccessThroughItsStoredTypeLabel() {
        Ec2PrivateLinkService provider = service(OWNER);
        Ec2PrivateLinkService consumer = service(CONSUMER);
        for (String principal : List.of("arn:aws:iam::" + CONSUMER + ":role/team/app",
                "arn:aws:iam::" + CONSUMER + ":group/devs")) {
            VpcEndpointServiceConfiguration migrated = legacy(Map.of());
            migrated.setAllowedPrincipals(List.of(new VpcEndpointServicePermission(principal, "All", "original")));
            store.putForAccount(OWNER, key(), migrated);
            String name = provider.require(REGION, SERVICE_ID).getServiceName();

            assertThrows(AwsException.class, () -> consumer.visibleService(REGION, name));
            assertThrows(AwsException.class, () -> consumer.admitEndpoint(REGION, name, "Interface"));
            assertThrows(AwsException.class, () -> provider.modifyPermissions(
                    REGION, SERVICE_ID, List.of(principal), List.of()));
            assertEquals("original", provider.allowedPrincipals(REGION, SERVICE_ID).get(principal));
        }
    }

    @Test
    void rejectedLoadBalancerSelectorsPreserveTheirWireErrorsAndCreateNothing() {
        String applicationArn = LB_ARN.replace("/net/private/", "/app/web/");
        LoadBalancer application = new LoadBalancer();
        application.setLoadBalancerArn(applicationArn);
        application.setType("application");
        Ec2PrivateLinkService provider = service(OWNER, List.of(application));

        AwsException wrongKind = assertThrows(AwsException.class, () -> provider.create(REGION,
                new Ec2PrivateLinkService.ServiceSpec(false, List.of(applicationArn), List.of(), null,
                        List.of(), List.of(), List.of(), null)));
        assertEquals("InvalidNetworkLoadBalancerArn.Malformed", wrongKind.getErrorCode());
        assertEquals("", wrongKind.getMessage());
        AwsException missingApplication = assertThrows(AwsException.class, () -> provider.create(REGION,
                new Ec2PrivateLinkService.ServiceSpec(false, List.of(applicationArn.replace("/web/", "/absent/")),
                        List.of(), null, List.of(), List.of(), List.of(), null)));
        assertEquals("InvalidParameter", missingApplication.getErrorCode());
        String malformedApplicationArn = applicationArn.replace("0123456789abcdef", "0123");
        AwsException malformedApplication = assertThrows(AwsException.class, () -> provider.create(REGION,
                new Ec2PrivateLinkService.ServiceSpec(false, List.of(malformedApplicationArn), List.of(), null,
                        List.of(), List.of(), List.of(), null)));
        assertEquals("InvalidNetworkLoadBalancerArn.Malformed", malformedApplication.getErrorCode());
        AwsException missingNetwork = assertThrows(AwsException.class, () -> provider.create(REGION,
                new Ec2PrivateLinkService.ServiceSpec(false, List.of(LB_ARN), List.of(), null,
                        List.of(), List.of(), List.of(), null)));
        assertEquals("InvalidNetworkLoadBalancerArn.NotFound", missingNetwork.getErrorCode());
        assertTrue(store.scanAllAccounts().isEmpty());
    }

    private Ec2PrivateLinkService service(String account) {
        LoadBalancer balancer = new LoadBalancer();
        balancer.setLoadBalancerArn(LB_ARN);
        balancer.setType("network");
        balancer.setAvailabilityZones(List.of());
        return service(account, List.of(balancer));
    }

    private Ec2PrivateLinkService service(String account, List<LoadBalancer> balancers) {
        Ec2Service ec2 = mock(Ec2Service.class);
        ec2.regionResolver = new RegionResolver(REGION, account);
        when(ec2.describeAvailabilityZones(REGION, List.of(), List.of(), null))
                .thenReturn(List.of(Map.of("zoneName", REGION + "a")));
        ElbV2Service elb = mock(ElbV2Service.class);
        when(elb.describeLoadBalancers(REGION, List.of(), List.of(), null, null)).thenReturn(balancers);
        return new Ec2PrivateLinkService(store, ec2, elb);
    }

    private VpcEndpointServiceConfiguration legacy(Map<String, String> permissions) {
        return new VpcEndpointServiceConfiguration(SERVICE_ID, true, List.of(LB_ARN), List.of(),
                List.of("ipv4"), List.of(REGION), null, null, null, permissions, "legacy", Instant.EPOCH);
    }

    private String key() {
        return REGION + "::" + SERVICE_ID;
    }
}
