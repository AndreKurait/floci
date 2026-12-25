package io.floci.aws.services.cloudfront;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.cloudfront.model.Origin;
import io.floci.aws.services.cloudfront.model.VpcOrigin;
import io.floci.aws.services.cloudfront.model.VpcOriginEndpointConfig;
import io.floci.aws.services.ec2.Ec2InstancePorts;
import io.floci.aws.services.ec2.Ec2ResourceType;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.SecurityGroupPolicy;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.elbv2.ElbV2DataPlane;
import io.floci.aws.services.elbv2.ElbV2DataPlane.VpcOriginListener;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.ElbV2VpcOriginRelay;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.net.InetAddress;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Where the requests for a VPC origin go: to the listener its load balancer has on the VPC origin's port, or to that
 * port of its instance, as far as their security groups admit CloudFront.
 */
@ApplicationScoped
class CloudFrontVpcOriginRoutes {

    private final CloudFrontService cloudFront;
    private final Ec2Service ec2;
    private final Ec2InstancePorts instancePorts;
    private final jakarta.enterprise.inject.Instance<SecurityGroupFirewallManager> firewall;
    private final ElbV2Service loadBalancers;
    private final ElbV2DataPlane listeners;
    private final ElbV2VpcOriginRelay relay;

    @Inject
    CloudFrontVpcOriginRoutes(CloudFrontService cloudFront, Ec2Service ec2, Ec2InstancePorts instancePorts,
                              jakarta.enterprise.inject.Instance<SecurityGroupFirewallManager> firewall,
                              ElbV2Service loadBalancers, ElbV2DataPlane listeners, ElbV2VpcOriginRelay relay) {
        this.cloudFront = cloudFront;
        this.ec2 = ec2;
        this.instancePorts = instancePorts;
        this.firewall = firewall;
        this.loadBalancers = loadBalancers;
        this.listeners = listeners;
        this.relay = relay;
    }

    /**
     * One way to an origin: with a {@code mark}, through Floci's own listener to an Application Load Balancer's; else to
     * {@code port} of {@code address}. A {@code blocked} one is a connection that would never be answered.
     */
    record Route(String scheme, int port, String mark, InetAddress address, boolean blocked) {

        static final Route BLOCKED = new Route(null, 0, null, null, true);
    }

    /**
     * The way of a request with the viewer's {@code viewerScheme}, and its {@code Host} where that is forwarded.
     *
     * @throws IllegalStateException when nothing answers there as the VPC origin asks
     */
    Route find(Distribution distribution, Origin origin, String viewerScheme, String viewerHost) {
        String id = String.valueOf(origin.getVpcOriginConfig().get("VpcOriginId"));
        VpcOrigin vpcOrigin = cloudFront.readViewerConfiguration(distribution, () -> cloudFront.getVpcOrigin(id));
        VpcOriginEndpointConfig endpoint = vpcOrigin.endpointConfig();
        String policy = endpoint.originProtocolPolicy();
        boolean secure = "https-only".equals(policy)
                || "match-viewer".equals(policy) && "https".equalsIgnoreCase(viewerScheme);
        int port = secure ? endpoint.httpsPort() : endpoint.httpPort();
        AwsArnUtils.Arn arn = AwsArnUtils.parse(endpoint.arn());
        return "ec2".equals(arn.service()) ? toInstance(vpcOrigin, arn, secure, port)
                : toLoadBalancer(vpcOrigin, arn, secure, port, origin.getDomainName(), viewerHost);
    }

    private Route toLoadBalancer(VpcOrigin vpcOrigin, AwsArnUtils.Arn arn, boolean secure, int port, String domainName,
                                 String viewerHost) {
        LoadBalancer balancer = loadBalancers.findLoadBalancer(vpcOrigin.endpointConfig().arn())
                .orElseThrow(() -> new IllegalStateException("The load balancer is gone"));
        String source = ec2.cloudFrontOriginAddress(arn.region()).orElse(null);
        if (ec2.isSecurityGroupEnforcementEnabled() && !admits(balancer.getSecurityGroups(), arn, balancer.getVpcId(),
                port, source, vpcOrigin.securityGroupId())) {
            return Route.BLOCKED;
        }
        VpcOriginListener listener = listeners.vpcOriginListener(vpcOrigin.endpointConfig().arn(), port)
                .orElseThrow(() -> new IllegalStateException("No listener has the port"));
        if (!listener.http()) {
            return new Route(scheme(secure), port, null, literal(listener.address()), false);
        }
        if (listener.secure() != secure) {
            throw new IllegalStateException("The listener has another protocol");
        }
        if (secure && !listener.certifies(domainName) && (viewerHost == null || !listener.certifies(viewerHost))) {
            throw new IllegalStateException("The listener has no certificate for the origin");
        }
        return new Route(scheme(secure), port, relay.mark(listener.arn(), source), null, false);
    }

    private boolean admits(List<String> groupIds, AwsArnUtils.Arn arn, String vpcId, int port, String source,
                           String serviceGroupId) {
        if (groupIds == null || groupIds.isEmpty()) {
            return false;
        }
        List<SecurityGroup> groups = RequestScopes.callAs(arn.accountId(), arn.region(), () ->
                ec2.describeSecurityGroups(arn.region(), groupIds, List.of(), Map.of()));
        return SecurityGroupPolicy.allows(groups, false, "tcp", port, -1,
                new SecurityGroupPolicy.Peer(source, arn.accountId(), vpcId, Set.of(serviceGroupId)),
                ec2.policyPrefixLists(arn.accountId(), arn.region(), groups));
    }

    /** An instance is asked at the address a load balancer's targets are, by the rules that name CloudFront's group. */
    private Route toInstance(VpcOrigin vpcOrigin, AwsArnUtils.Arn arn, boolean secure, int port) {
        String id = arn.resource().substring(Ec2ResourceType.INSTANCE.prefix().length());
        Instance instance = ec2.findInstanceById(arn.accountId(), id);
        if (instance == null || instance.getState() == null || !"running".equals(instance.getState().getName())) {
            return Route.BLOCKED;
        }
        String address = instance.getContainerBridgeIp();
        if (address == null || address.isBlank()) {
            throw new IllegalStateException("The instance has no address");
        }
        String admitted = SecurityGroupFirewallManager.emulatorRoute(firewall, arn.accountId(), arn.region(),
                instance.getVpcId(), address, port, Set.of(vpcOrigin.securityGroupId()));
        if (admitted == null) {
            return Route.BLOCKED;
        }
        Ec2InstancePorts.Endpoint reached = instancePorts.find(arn.accountId(), id, port)
                .orElse(new Ec2InstancePorts.Endpoint(admitted, port));
        return new Route(scheme(secure), reached.port(), null, literal(reached.host()), false);
    }

    private static String scheme(boolean secure) {
        return secure ? "https" : "http";
    }

    /** {@code address}, which is Floci's own finding, without a lookup of a name; its own for the wildcard's. */
    private static InetAddress literal(String address) {
        InetAddress found = InetAddress.ofLiteral(address);
        return found.isAnyLocalAddress() ? InetAddress.getLoopbackAddress() : found;
    }
}
