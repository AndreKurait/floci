package io.floci.aws.services.cloudfront;

import io.floci.aws.services.cloudfront.CloudFrontVpcOriginRoutes.Route;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.cloudfront.model.Origin;
import io.floci.aws.services.cloudfront.model.VpcOrigin;
import io.floci.aws.services.cloudfront.model.VpcOriginEndpointConfig;
import io.floci.aws.services.ec2.Ec2InstancePorts;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.PrefixListId;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.UserIdGroupPair;
import io.floci.aws.services.elbv2.ElbV2DataPlane;
import io.floci.aws.services.elbv2.ElbV2DataPlane.VpcOriginListener;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.ElbV2VpcOriginRelay;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** With security groups enforced, a VPC origin's own groups decide whether CloudFront gets a connection. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class CloudFrontVpcOriginRoutesTest {

    private static final String ACCOUNT = "111122223333";
    private static final String REGION = "us-west-2";
    private static final String VPC = "vpc-1";
    private static final String GROUP = "sg-internal";
    private static final String SERVICE_GROUP = "sg-service";
    private static final String PREFIX_LIST = "pl-3b927c52";
    private static final String CLOUDFRONT = "3.29.57.0";
    private static final String BALANCER =
            "arn:aws:elasticloadbalancing:us-west-2:111122223333:loadbalancer/app/internal/1";
    private static final String INSTANCE = "arn:aws:ec2:us-west-2:111122223333:instance/i-1";

    private final CloudFrontService cloudFront = mock(CloudFrontService.class);
    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final Ec2InstancePorts ports = new Ec2InstancePorts();
    private final SecurityGroupFirewallManager firewall = mock(SecurityGroupFirewallManager.class);
    private final ElbV2Service loadBalancers = mock(ElbV2Service.class);
    private final ElbV2DataPlane listeners = mock(ElbV2DataPlane.class);
    private final Distribution distribution = new Distribution();
    private CloudFrontVpcOriginRoutes routes;

    @BeforeEach
    void setUp() {
        @SuppressWarnings("unchecked")
        jakarta.enterprise.inject.Instance<SecurityGroupFirewallManager> firewalls =
                mock(jakarta.enterprise.inject.Instance.class);
        when(firewalls.isResolvable()).thenReturn(true);
        when(firewalls.get()).thenReturn(firewall);
        when(firewall.enabled()).thenReturn(true);
        when(cloudFront.readViewerConfiguration(any(), any()))
                .thenAnswer(call -> call.<Supplier<?>>getArgument(1).get());
        when(ec2.isSecurityGroupEnforcementEnabled()).thenReturn(true);
        when(ec2.cloudFrontOriginAddress(REGION)).thenReturn(Optional.of(CLOUDFRONT));
        when(ec2.policyPrefixLists(anyString(), anyString(), any())).thenReturn(
                Map.of(PREFIX_LIST, List.of("3.29.57.0/26"), "pl-other", List.of("198.51.100.0/24")));
        LoadBalancer balancer = new LoadBalancer();
        balancer.setVpcId(VPC);
        balancer.setSecurityGroups(List.of(GROUP));
        when(loadBalancers.findLoadBalancer(BALANCER)).thenReturn(Optional.of(balancer));
        when(listeners.vpcOriginListener(anyString(), anyInt())).thenReturn(
                Optional.of(new VpcOriginListener("listener", true, false, null, Set.of())));
        routes = new CloudFrontVpcOriginRoutes(cloudFront, ec2, ports, firewalls, loadBalancers, listeners,
                new ElbV2VpcOriginRelay());
    }

    @Test
    void aLoadBalancersGroupHasToAdmitCloudFrontOnThePort() {
        assertAdmits(true, permission(80, rule -> rule.setPrefixListIds(List.of(prefixList(PREFIX_LIST)))));
        assertAdmits(true, permission(80, rule -> rule.setUserIdGroupPairs(List.of(pair(SERVICE_GROUP)))));
        assertAdmits(true, permission(80, rule -> rule.setIpRanges(List.of(new IpRange("0.0.0.0/0")))));

        assertAdmits(false, permission(80, rule -> rule.setIpRanges(List.of(new IpRange("10.0.0.0/8")))));
        assertAdmits(false, permission(80, rule -> rule.setPrefixListIds(List.of(prefixList("pl-other")))));
        assertAdmits(false, permission(80, rule -> rule.setUserIdGroupPairs(List.of(pair("sg-other")))));
        assertAdmits(false, permission(8080, rule -> rule.setPrefixListIds(List.of(prefixList(PREFIX_LIST)))));
        assertAdmits(false, null);
    }

    @Test
    void whereNoRangesOfCloudFrontAreKnownOnlyItsGroupIsAdmitted() {
        when(ec2.cloudFrontOriginAddress(REGION)).thenReturn(Optional.empty());
        assertAdmits(true, permission(80, rule -> rule.setUserIdGroupPairs(List.of(pair(SERVICE_GROUP)))));
        assertAdmits(false, permission(80, rule -> rule.setPrefixListIds(List.of(prefixList(PREFIX_LIST)))));
    }

    @Test
    void anInstanceIsAskedWhereItsRulesAdmitCloudFrontsGroup() {
        Instance instance = new Instance();
        instance.setVpcId(VPC);
        instance.setContainerBridgeIp("172.18.0.5");
        instance.setState(InstanceState.running());
        when(ec2.findInstanceById(ACCOUNT, "i-1")).thenReturn(instance);
        assertTrue(find(INSTANCE).blocked());

        when(firewall.emulatorRoute(ACCOUNT, REGION, VPC, "172.18.0.5", 80, Set.of(SERVICE_GROUP)))
                .thenReturn("172.18.0.9");
        assertEquals("172.18.0.9", find(INSTANCE).address().getHostAddress());
        ports.bind(ACCOUNT, "i-1", 80, new Ec2InstancePorts.Endpoint("172.18.0.7", 8080));
        assertEquals(8080, find(INSTANCE).port());
        assertEquals("172.18.0.7", find(INSTANCE).address().getHostAddress());

        instance.setState(InstanceState.stopped());
        assertTrue(find(INSTANCE).blocked());
        when(ec2.findInstanceById(ACCOUNT, "i-1")).thenReturn(null);
        assertTrue(find(INSTANCE).blocked());
    }

    @Test
    void aLoadBalancerThatIsGoneIsNotAsked() {
        when(loadBalancers.findLoadBalancer(BALANCER)).thenReturn(Optional.empty());
        assertThrows(IllegalStateException.class, () -> find(BALANCER));
    }

    private void assertAdmits(boolean admitted, IpPermission permission) {
        SecurityGroup group = new SecurityGroup();
        group.setGroupId(GROUP);
        group.setVpcId(VPC);
        group.setIpPermissions(permission == null ? List.of() : List.of(permission));
        when(ec2.describeSecurityGroups(REGION, List.of(GROUP), List.of(), Map.of())).thenReturn(List.of(group));
        Route route = find(BALANCER);
        assertEquals(!admitted, route.blocked());
        if (admitted) {
            assertNotNull(route.mark());
            assertFalse(route.mark().isBlank());
        }
    }

    private Route find(String arn) {
        when(cloudFront.getVpcOrigin("vo_1")).thenReturn(new VpcOrigin("vo_1", "arn", ACCOUNT, "Deployed",
                Instant.EPOCH, Instant.EPOCH, "E1",
                new VpcOriginEndpointConfig("orders", arn, 80, 443, "http-only", null, "ipv4"), VPC, SERVICE_GROUP));
        Origin origin = new Origin();
        origin.setDomainName("internal.example.com");
        origin.setVpcOriginConfig(Map.of("VpcOriginId", "vo_1"));
        return routes.find(distribution, origin, "http", null);
    }

    private static IpPermission permission(int port, Consumer<IpPermission> source) {
        IpPermission permission = new IpPermission();
        permission.setIpProtocol("tcp");
        permission.setFromPort(port);
        permission.setToPort(port);
        source.accept(permission);
        return permission;
    }

    private static UserIdGroupPair pair(String groupId) {
        UserIdGroupPair pair = new UserIdGroupPair();
        pair.setGroupId(groupId);
        pair.setUserId(ACCOUNT);
        return pair;
    }

    private static PrefixListId prefixList(String id) {
        PrefixListId prefixList = new PrefixListId();
        prefixList.setPrefixListId(id);
        return prefixList;
    }
}
