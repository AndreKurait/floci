package io.floci.aws.services.cloudfront;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.cloudfront.model.VpcOrigin;
import io.floci.aws.services.cloudfront.model.VpcOriginEndpointConfig;
import io.floci.aws.services.ec2.Ec2ResourceType;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.EmulatorOriginSource;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.SecurityGroupNftCompiler;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.elbv2.ElbResourceType;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.iam.IamService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * VPC origins: load balancers and EC2 instances that distributions have as origins without the internet reaching them.
 * While a VPC has one, CloudFront has a security group of its own there, which the group of a load balancer or an
 * instance can name to admit CloudFront and nobody else.
 */
@ApplicationScoped
public class CloudFrontVpcOriginService implements EmulatorOriginSource {

    static final String SECURITY_GROUP_NAME = "CloudFront-VPCOrigins-Service-SG";
    private static final String SECURITY_GROUP_DESCRIPTION = "Managed by CloudFront for the VPC origins of this VPC";
    private static final Set<String> PROTOCOL_POLICIES = Set.of("http-only", "match-viewer", "https-only");
    private static final Set<String> SSL_PROTOCOLS = Set.of("SSLv3", "TLSv1", "TLSv1.1", "TLSv1.2");
    private static final Set<String> ADDRESS_TYPES = Set.of("ipv4", "dualstack");
    private static final Set<String> GONE = Set.of("shutting-down", "terminated");
    private static final Logger LOG = Logger.getLogger(CloudFrontVpcOriginService.class);

    private final CloudFrontService cloudFront;
    private final Ec2Service ec2;
    private final ElbV2Service loadBalancers;
    private final IamService iam;
    private final RegionResolver regions;
    private final jakarta.enterprise.inject.Instance<SecurityGroupFirewallManager> firewall;

    @Inject
    public CloudFrontVpcOriginService(CloudFrontService cloudFront, Ec2Service ec2, ElbV2Service loadBalancers,
                                      IamService iam, RegionResolver regions,
                                      jakarta.enterprise.inject.Instance<SecurityGroupFirewallManager> firewall) {
        this.firewall = firewall;
        this.cloudFront = cloudFront;
        this.ec2 = ec2;
        this.loadBalancers = loadBalancers;
        this.iam = iam;
        this.regions = regions;
    }

    /** The Region and the VPC of the load balancer or instance of a VPC origin. */
    private record Place(String region, String vpcId) {
    }

    public synchronized VpcOrigin create(VpcOriginEndpointConfig requested, Map<String, String> tags) {
        VpcOriginEndpointConfig endpoint = checked(requested);
        cloudFront.requireFreeVpcOriginName(endpoint.name(), null);
        Place place = placeOf(endpoint.arn());
        iam.ensureServiceLinkedRole(ServicePrincipals.of("vpcorigin.cloudfront"), null, null);
        String group = securityGroup(place);
        try {
            VpcOrigin created = cloudFront.addVpcOrigin(endpoint, place.vpcId(), group, tags);
            emulatorOriginsChanged(created);
            return created;
        } catch (RuntimeException failure) {
            removeUnusedGroup(place, group);
            throw failure;
        }
    }

    public synchronized VpcOrigin update(String id, String ifMatch, VpcOriginEndpointConfig requested) {
        VpcOrigin current = cloudFront.requireVpcOriginToChange(id, ifMatch, "CannotUpdateEntityWhileInUse");
        VpcOriginEndpointConfig endpoint = checked(requested);
        cloudFront.requireFreeVpcOriginName(endpoint.name(), id);
        Place place = placeOf(endpoint.arn());
        String group = securityGroup(place);
        try {
            VpcOrigin updated = cloudFront.replaceVpcOrigin(id, ifMatch, endpoint, place.vpcId(), group);
            emulatorOriginsChanged(current, updated);
            return updated;
        } finally {
            removeUnusedGroup(placeOf(current), current.securityGroupId());
            removeUnusedGroup(place, group);
        }
    }

    public synchronized VpcOrigin delete(String id, String ifMatch) {
        VpcOrigin removed = cloudFront.removeVpcOrigin(id, ifMatch);
        emulatorOriginsChanged(removed);
        removeUnusedGroup(placeOf(removed), removed.securityGroupId());
        return removed;
    }

    /**
     * CloudFront's group in each VPC with an instance as a VPC origin, in every account: Floci asks the instance from
     * its own address, so a rule of the instance that admits the group admits that address. A load balancer is asked
     * through its listener, whose groups {@link CloudFrontVpcOriginRoutes} reads.
     */
    @Override
    public List<SecurityGroupNftCompiler.EmulatorOrigin> emulatorOrigins() {
        return cloudFront.allVpcOrigins().stream().filter(CloudFrontVpcOriginService::isInstance)
                .map(origin -> new SecurityGroupNftCompiler.EmulatorOrigin(origin.accountId(),
                        placeOf(origin).region(), origin.vpcId(), Set.of(origin.securityGroupId())))
                .distinct().toList();
    }

    private void emulatorOriginsChanged(VpcOrigin... origins) {
        if (Arrays.stream(origins).anyMatch(CloudFrontVpcOriginService::isInstance) && firewall.isResolvable()) {
            firewall.get().emulatorOriginsChanged();
        }
    }

    private static boolean isInstance(VpcOrigin origin) {
        return "ec2".equals(AwsArnUtils.parse(origin.endpointConfig().arn()).service());
    }

    private static Place placeOf(VpcOrigin origin) {
        return new Place(AwsArnUtils.parse(origin.endpointConfig().arn()).region(), origin.vpcId());
    }

    private static VpcOriginEndpointConfig checked(VpcOriginEndpointConfig endpoint) {
        if (endpoint == null) {
            throw invalid("The parameter VpcOriginEndpointConfig is required.");
        }
        required("Name", endpoint.name());
        required("Arn", endpoint.arn());
        requirePort("HTTPPort", endpoint.httpPort());
        requirePort("HTTPSPort", endpoint.httpsPort());
        required("OriginProtocolPolicy", endpoint.originProtocolPolicy());
        requireOneOf("OriginProtocolPolicy", endpoint.originProtocolPolicy(), PROTOCOL_POLICIES);
        String addressType = endpoint.ipAddressType() == null ? "ipv4" : endpoint.ipAddressType();
        requireOneOf("IpAddressType", addressType, ADDRESS_TYPES);
        if (endpoint.originSslProtocols() != null) {
            endpoint.originSslProtocols().forEach(protocol -> requireOneOf("SslProtocol", protocol, SSL_PROTOCOLS));
        }
        return new VpcOriginEndpointConfig(endpoint.name(), endpoint.arn(), endpoint.httpPort(), endpoint.httpsPort(),
                endpoint.originProtocolPolicy(), endpoint.originSslProtocols(), addressType);
    }

    private static void required(String name, String value) {
        if (value == null || value.isBlank()) {
            throw invalid("The parameter " + name + " is required.");
        }
    }

    private static void requirePort(String name, Integer port) {
        if (port == null) {
            throw invalid("The parameter " + name + " is required.");
        }
        if (port < 1 || port > 65535) {
            throw invalid("The parameter " + name + " must be between 1 and 65535.");
        }
    }

    private static void requireOneOf(String name, String value, Set<String> values) {
        if (!values.contains(value)) {
            throw invalid("The parameter " + name + " must be one of "
                    + String.join(", ", values.stream().sorted().toList()) + ".");
        }
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidArgument", message, 400);
    }

    /**
     * Where the load balancer or instance {@code arn} names is, which has to be the caller's own, ready, with a
     * security group, and in a VPC with an internet gateway.
     */
    private Place placeOf(String arn) {
        AwsArnUtils.Arn parsed = AwsArnUtils.isArn(arn) ? AwsArnUtils.parse(arn) : null;
        String vpcId = null;
        boolean grouped = false;
        if (parsed != null && regions.getPartition().equals(parsed.partition())
                && regions.getAccountId().equals(parsed.accountId())) {
            if ("elasticloadbalancing".equals(parsed.service())
                    && (parsed.resource().startsWith(ElbResourceType.APPLICATION_LOAD_BALANCER.prefix())
                    || parsed.resource().startsWith(ElbResourceType.NETWORK_LOAD_BALANCER.prefix()))) {
                LoadBalancer balancer = loadBalancers.getLoadBalancer(parsed.region(), arn);
                if (balancer != null && "active".equals(balancer.getState())) {
                    vpcId = balancer.getVpcId();
                    grouped = balancer.getSecurityGroups() != null && !balancer.getSecurityGroups().isEmpty();
                }
            } else if ("ec2".equals(parsed.service())
                    && parsed.resource().startsWith(Ec2ResourceType.INSTANCE.prefix())) {
                Instance instance = ec2.findInstanceById(parsed.accountId(),
                        parsed.resource().substring(Ec2ResourceType.INSTANCE.prefix().length()));
                if (instance != null && parsed.region().equals(instance.getRegion())
                        && instance.getState() != null && !GONE.contains(instance.getState().getName())) {
                    vpcId = instance.getVpcId();
                    grouped = instance.getSecurityGroups() != null && !instance.getSecurityGroups().isEmpty();
                }
            }
        }
        if (vpcId == null) {
            throw invalid("The parameter Arn must be that of an active Application Load Balancer, Network Load Balancer"
                    + " or EC2 instance of your account.");
        }
        if (!grouped) {
            throw invalid("The resource " + arn + " must have a security group to be a VPC origin.");
        }
        if (ec2.describeInternetGateways(parsed.region(), List.of(), Map.of("attachment.vpc-id", List.of(vpcId)))
                .isEmpty()) {
            throw invalid("The VPC " + vpcId + " must have an internet gateway to have a VPC origin.");
        }
        return new Place(parsed.region(), vpcId);
    }

    /** The group CloudFront has in the VPC, made with the VPC's first VPC origin. */
    private String securityGroup(Place place) {
        return ec2.describeSecurityGroups(place.region(), List.of(), List.of(),
                        Map.of("vpc-id", List.of(place.vpcId()), "group-name", List.of(SECURITY_GROUP_NAME))).stream()
                .map(SecurityGroup::getGroupId).findFirst()
                .orElseGet(() -> ec2.createSecurityGroup(place.region(), SECURITY_GROUP_NAME,
                        SECURITY_GROUP_DESCRIPTION, place.vpcId()).getGroupId());
    }

    /** Removes the VPC's group once no VPC origin is left there; one that a rule still names stays. */
    private void removeUnusedGroup(Place place, String groupId) {
        if (cloudFront.listVpcOrigins(null, 0).stream()
                .anyMatch(origin -> groupId.equals(origin.securityGroupId()))) {
            return;
        }
        try {
            boolean own = ec2.describeSecurityGroups(place.region(), List.of(groupId), List.of(), Map.of()).stream()
                    .anyMatch(group -> SECURITY_GROUP_DESCRIPTION.equals(group.getDescription()));
            if (own) {
                ec2.deleteSecurityGroup(place.region(), groupId);
            }
        } catch (AwsException kept) {
            LOG.debugv("The security group {0} of a VPC without VPC origins stays: {1}", groupId, kept.getMessage());
        }
    }
}
