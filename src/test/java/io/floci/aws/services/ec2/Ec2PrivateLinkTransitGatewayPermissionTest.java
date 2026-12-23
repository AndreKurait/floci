package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.Ec2PrivateLinkService.TypedPermission;
import io.floci.aws.services.ec2.model.VpcEndpointServiceConfiguration;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The principals allowed to create transit gateway attachments to a service are kept apart from those that connect. */
class Ec2PrivateLinkTransitGatewayPermissionTest {
    private static final String OWNER = "123456789012";
    private static final String CONSUMER = "999999999999";
    private static final String REGION = "us-east-1";
    private static final String SERVICE_ID = "vpce-svc-0123456789abcdef0";
    private static final String ROOT = "arn:aws:iam::" + CONSUMER + ":root";
    private static final String OTHER_ROOT = "arn:aws:iam::" + OWNER + ":root";
    private static final String TGW = "transit-gateway-attachment";
    private static final String ENDPOINT = "vpc-endpoint";
    private static final String LB_ARN = "arn:aws:elasticloadbalancing:us-east-1:" + OWNER
            + ":loadbalancer/net/private/0123456789abcdef";
    private final AccountAwareStorageBackend<VpcEndpointServiceConfiguration> store =
            AccountAwareStorageBackend.inMemory(OWNER);

    @Test
    void aTransitGatewayAttachmentPrincipalDoesNotAdmitAConsumer() {
        Ec2PrivateLinkService provider = provider();
        Ec2PrivateLinkService consumer = service(CONSUMER);
        String name = provider.require(REGION, SERVICE_ID).getServiceName();

        provider.modifyPermissionsWithIds(REGION, SERVICE_ID, TGW, List.of(ROOT, "*"), List.of());

        assertThrows(AwsException.class, () -> consumer.visibleService(REGION, name));
        assertThrows(AwsException.class, () -> consumer.admitEndpoint(REGION, name, "Interface"));
        assertTrue(provider.allowedPrincipals(REGION, SERVICE_ID).isEmpty());
    }

    @Test
    void eachKindOfPermissionIsGrantedAndRevokedOnItsOwn() {
        Ec2PrivateLinkService provider = provider();
        Map<String, String> connecting = provider.modifyPermissionsWithIds(REGION, SERVICE_ID, ENDPOINT,
                List.of(ROOT), List.of());
        Map<String, String> attaching = provider.modifyPermissionsWithIds(REGION, SERVICE_ID, TGW,
                List.of(ROOT, OTHER_ROOT), List.of());

        assertEquals(List.of(ROOT), List.copyOf(connecting.keySet()));
        assertEquals(List.of(ROOT, OTHER_ROOT), List.copyOf(attaching.keySet()));
        assertNotEquals(connecting.get(ROOT), attaching.get(ROOT));
        assertEquals(3, provider.describeTypedPermissions(REGION, SERVICE_ID, List.of()).size());

        provider.modifyPermissionsWithIds(REGION, SERVICE_ID, TGW, List.of(), List.of(ROOT));

        assertEquals(List.of(ROOT), List.copyOf(provider.allowedPrincipals(REGION, SERVICE_ID).keySet()));
        assertEquals(List.of(ENDPOINT + ":" + ROOT, TGW + ":" + OTHER_ROOT), described(provider, List.of()));
    }

    @Test
    void describeFiltersApplyToBothKinds() {
        Ec2PrivateLinkService provider = provider();
        provider.modifyPermissionsWithIds(REGION, SERVICE_ID, ENDPOINT, List.of("*"), List.of());
        provider.modifyPermissionsWithIds(REGION, SERVICE_ID, TGW, List.of(ROOT), List.of());

        assertEquals(List.of(TGW + ":" + ROOT), described(provider, List.of(Map.entry("principal-type",
                List.of("Account")))));
        assertEquals(List.of(ENDPOINT + ":*"), described(provider, List.of(Map.entry("principal-type",
                List.of("All")))));
        assertEquals(List.of(TGW + ":" + ROOT), described(provider, List.of(Map.entry("principal", List.of(ROOT)))));
    }

    @Test
    void replacingTheTransitGatewayAttachmentPrincipalsLeavesTheConnectingOnesAlone() {
        Ec2PrivateLinkService provider = provider();
        provider.replacePermissions(REGION, SERVICE_ID, List.of(OTHER_ROOT));
        provider.replaceTransitGatewayAttachmentPermissions(REGION, SERVICE_ID, List.of(ROOT));
        provider.replaceTransitGatewayAttachmentPermissions(REGION, SERVICE_ID, List.of(ROOT, OTHER_ROOT));
        provider.replaceTransitGatewayAttachmentPermissions(REGION, SERVICE_ID, List.of(OTHER_ROOT));

        assertEquals(List.of(ENDPOINT + ":" + OTHER_ROOT, TGW + ":" + OTHER_ROOT), described(provider, List.of()));

        provider.replaceTransitGatewayAttachmentPermissions(REGION, SERVICE_ID, List.of());

        assertEquals(List.of(ENDPOINT + ":" + OTHER_ROOT), described(provider, List.of()));
    }

    @Test
    void aPrincipalEitherListRefusesChangesNeitherList() {
        Ec2PrivateLinkService provider = provider();
        provider.replaceAllPermissions(REGION, SERVICE_ID, List.of(OTHER_ROOT), List.of(ROOT));
        String pathed = "arn:aws:iam::" + CONSUMER + ":role/app/web";

        AwsException attachment = assertThrows(AwsException.class, () -> provider.replaceAllPermissions(REGION,
                SERVICE_ID, List.of("*"), List.of(pathed)));
        AwsException endpoint = assertThrows(AwsException.class, () -> provider.replaceAllPermissions(REGION,
                SERVICE_ID, List.of(pathed), List.of(OTHER_ROOT)));

        assertEquals("InvalidParameterValue", attachment.getErrorCode());
        assertEquals("InvalidParameterValue", endpoint.getErrorCode());
        assertEquals(List.of(ENDPOINT + ":" + OTHER_ROOT, TGW + ":" + ROOT), described(provider, List.of()));
    }

    @Test
    void aPermissionTypeThatIsNeitherKindIsRefused() {
        Ec2PrivateLinkService provider = provider();

        AwsException refused = assertThrows(AwsException.class, () -> provider
                .modifyPermissionsWithIds(REGION, SERVICE_ID, "gateway", List.of(ROOT), List.of()));

        assertEquals("InvalidParameterValue", refused.getErrorCode());
        assertTrue(provider.allowedPrincipals(REGION, SERVICE_ID).isEmpty());
        assertFalse(Ec2PrivateLinkService.isTransitGatewayAttachment(null));
        assertFalse(Ec2PrivateLinkService.isTransitGatewayAttachment(" "));
        assertFalse(Ec2PrivateLinkService.isTransitGatewayAttachment(ENDPOINT));
        assertTrue(Ec2PrivateLinkService.isTransitGatewayAttachment(TGW));
    }

    private static List<String> described(Ec2PrivateLinkService provider,
                                          List<Map.Entry<String, List<String>>> filters) {
        return provider.describeTypedPermissions(REGION, SERVICE_ID, filters).stream()
                .map((TypedPermission typed) -> typed.permissionType() + ":" + typed.permission().getPrincipal())
                .toList();
    }

    private Ec2PrivateLinkService provider() {
        store.putForAccount(OWNER, REGION + "::" + SERVICE_ID, new VpcEndpointServiceConfiguration(SERVICE_ID, true,
                List.of(LB_ARN), List.of(), List.of("ipv4"), List.of(REGION), null, null, null, Map.of(), "service",
                Instant.EPOCH));
        return service(OWNER);
    }

    private Ec2PrivateLinkService service(String account) {
        LoadBalancer balancer = new LoadBalancer();
        balancer.setLoadBalancerArn(LB_ARN);
        balancer.setType("network");
        balancer.setAvailabilityZones(List.of());
        Ec2Service ec2 = mock(Ec2Service.class);
        ec2.regionResolver = new RegionResolver(REGION, account);
        when(ec2.describeAvailabilityZones(REGION, List.of(), List.of(), null))
                .thenReturn(List.of(Map.of("zoneName", REGION + "a")));
        ElbV2Service elb = mock(ElbV2Service.class);
        when(elb.describeLoadBalancers(REGION, List.of(), List.of(), null, null)).thenReturn(List.of(balancer));
        return new Ec2PrivateLinkService(store, ec2, elb);
    }
}
