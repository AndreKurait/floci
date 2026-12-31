package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.XmlBuilder;
import jakarta.ws.rs.core.MultivaluedMap;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static io.floci.aws.services.ec2.Ec2QueryProtocol.getList;

/**
 * The page a describe or get action's {@code MaxResults} and {@code NextToken} ask for. EC2 answers the page sizes it
 * doesn't take, a token it didn't issue and a list of IDs together with {@code MaxResults} differently per action, so
 * what is known of each action is in {@link #LIMITS} and {@link #IDS_WITHOUT_MAX_RESULTS}. A request with neither
 * parameter is answered whole, in the order the caller's list has; a page is in the order of the IDs, or of what else
 * tells the items apart, so it goes on where the last one ended although resources come and go in between.
 */
final class Ec2DescribePage {

    private static final String INVALID_VALUE = "InvalidParameterValue";
    private static final String INVALID_SIZE = "Value (%d) for parameter MaxResults is invalid.";

    /** The limits of the actions that name the parameter {@code MaxResults} in their errors. */
    private static final Limits FROM_5_TO_1000 = new Limits(5, 1000, INVALID_VALUE,
            "Value ( %d ) for parameter MaxResults is invalid. Expecting a value greater than or equal to 5.",
            "Value ( %d ) for parameter MaxResults is invalid. Expecting a value smaller than or equal to 1000.");
    private static final Limits FROM_5_TO_100 = new Limits(5, 100, INVALID_VALUE, FROM_5_TO_1000.tooSmall(),
            "Value ( %d ) for parameter MaxResults is invalid. Expecting a value smaller than or equal to 100.");
    private static final Limits OF_SECURITY_GROUPS = new Limits(5, 1000, INVALID_VALUE,
            "Value ( %d ) for parameter maxResults is invalid. Expecting a value greater than or equal to 5.",
            "Value ( %d ) for parameter maxResults is invalid. Expecting a value smaller than 1000.");
    /** A larger page is answered with 1,000 items. */
    private static final Limits FROM_5_CAPPED = new Limits(5, 1000, INVALID_VALUE,
            "Value ( %d ) for parameter maxResults is invalid. Expecting a value greater than 5.", null);
    private static final Limits OF_NAT_GATEWAYS = new Limits(5, 1000, "InvalidParameter",
            "1 validation error detected: Value '%d' at 'maxResults' failed to satisfy constraint: "
                    + "Member must have value greater than or equal to 5",
            "1 validation error detected: Value '%d' at 'maxResults' failed to satisfy constraint: "
                    + "Member must have value less than or equal to 1000");
    private static final Limits OF_LAUNCH_TEMPLATES = new Limits(1, 200, INVALID_VALUE,
            "Maximum results allowed are between 1 and 200", "Maximum results allowed are between 1 and 200");
    private static final Limits OF_VOLUME_MODIFICATIONS = new Limits(5, 500, INVALID_VALUE,
            "Value ( %d ) for parameter MaxResults is invalid. Expecting a value greater than 5.", null);
    private static final Limits OF_ADDRESSES = new Limits(1, 100, "InvalidMaxResults",
            "The specified maximum results (%d) must be greater than 0 and less than or equal to 100.",
            "The specified maximum results (%d) must be greater than 0 and less than or equal to 100.");
    private static final Limits OF_INSTANCE_TYPES = new Limits(5, 100, "InvalidMaxResults",
            "Value ( %d ) for parameter maxResults is invalid. Expecting a value from ( 5 ) to  ( 100 ).",
            "Value ( %d ) for parameter maxResults is invalid. Expecting a value from ( 5 ) to  ( 100 ).");
    private static final Limits OF_SECURITY_GROUPS_FOR_VPC = new Limits(5, 1000, INVALID_VALUE,
            OF_SECURITY_GROUPS.tooSmall(),
            "Value ( %d ) for parameter maxResults is invalid. Expecting a value less than or equal to 1000.");
    private static final Limits OF_IPAM = ipam(1, 1000);
    /** AWS documents no lower limit, or takes a value below the documented one; below 1 counts as none given. */
    private static final Limits CAPPED = new Limits(1, 1000, INVALID_VALUE, null, null);
    /** AWS's answer ends in a space here. */
    private static final Limits UP_TO_1000 = new Limits(1, 1000, INVALID_VALUE, null, INVALID_SIZE + " ");

    private static final Map<String, Limits> LIMITS = Map.ofEntries(
            Map.entry("DescribeAddressesAttribute", OF_ADDRESSES),
            Map.entry("DescribeCapacityReservations", documented(1, 1000)),
            Map.entry("DescribeClientVpnAuthorizationRules", documented(5, 1000)),
            Map.entry("DescribeClientVpnEndpoints", documented(5, 1000)),
            Map.entry("DescribeClientVpnRoutes", documented(5, 1000)),
            Map.entry("DescribeClientVpnTargetNetworks", documented(5, 1000)),
            Map.entry("DescribeFlowLogs", CAPPED),
            Map.entry("DescribeHosts", documented(5, 500)),
            Map.entry("DescribeIamInstanceProfileAssociations", CAPPED),
            Map.entry("DescribeImages", CAPPED),
            Map.entry("DescribeInstanceStatus", FROM_5_CAPPED),
            Map.entry("DescribeInstanceTypes", OF_INSTANCE_TYPES),
            Map.entry("DescribeInternetGateways", FROM_5_TO_1000),
            Map.entry("DescribeIpamByoasn", ipam(1, 100)),
            Map.entry("DescribeIpamPools", OF_IPAM),
            Map.entry("DescribeIpamScopes", OF_IPAM),
            Map.entry("DescribeIpams", OF_IPAM),
            Map.entry("DescribeLaunchTemplateVersions", OF_LAUNCH_TEMPLATES),
            Map.entry("DescribeLaunchTemplates", OF_LAUNCH_TEMPLATES),
            Map.entry("DescribeManagedPrefixLists", prefixLists(100)),
            Map.entry("DescribeNatGateways", OF_NAT_GATEWAYS),
            Map.entry("DescribeNetworkAcls", FROM_5_TO_1000),
            Map.entry("DescribePrefixLists", CAPPED),
            Map.entry("DescribeRouteTables", FROM_5_TO_100),
            Map.entry("DescribeSecurityGroupRules", OF_SECURITY_GROUPS),
            Map.entry("DescribeSecurityGroups", OF_SECURITY_GROUPS),
            Map.entry("DescribeSnapshots", FROM_5_CAPPED),
            Map.entry("DescribeSpotInstanceRequests", documented(5, 1000)),
            Map.entry("DescribeSubnets", FROM_5_TO_1000),
            Map.entry("DescribeTransitGatewayAttachments", UP_TO_1000),
            Map.entry("DescribeTransitGatewayConnects", UP_TO_1000),
            Map.entry("DescribeTransitGatewayPeeringAttachments", UP_TO_1000),
            Map.entry("DescribeTransitGatewayRouteTables", UP_TO_1000),
            Map.entry("DescribeTransitGatewayVpcAttachments", UP_TO_1000),
            Map.entry("DescribeTransitGateways", UP_TO_1000),
            Map.entry("DescribeVolumesModifications", OF_VOLUME_MODIFICATIONS),
            Map.entry("DescribeVpcEndpointConnections", FROM_5_CAPPED),
            Map.entry("DescribeVpcEndpointServices", CAPPED),
            Map.entry("DescribeVpcEndpoints", CAPPED),
            Map.entry("DescribeVpcPeeringConnections", FROM_5_TO_1000),
            Map.entry("DescribeVpcs", FROM_5_TO_1000),
            Map.entry("GetIpamPoolAllocations", ipam(1000, 100_000)),
            Map.entry("GetIpamPoolCidrs", OF_IPAM),
            Map.entry("GetManagedPrefixListEntries", prefixLists(1000)),
            Map.entry("GetSecurityGroupsForVpc", OF_SECURITY_GROUPS_FOR_VPC),
            Map.entry("GetTransitGatewayRouteTableAssociations", UP_TO_1000),
            Map.entry("GetTransitGatewayRouteTablePropagations", UP_TO_1000),
            Map.entry("SearchTransitGatewayRoutes", UP_TO_1000));

    /** AWS goes on in pages of the largest size here when a request with a token has no {@code MaxResults}. */
    private static final Set<String> CONTINUED_IN_PAGES = Set.of("DescribeInstanceTypes");

    /**
     * The actions AWS is known to refuse a list of IDs together with {@code MaxResults} for. The EC2 API Reference says
     * it of every describe action, but AWS answers some given both (DescribeLaunchTemplates among them), so the others
     * are answered here.
     */
    private static final Map<String, IdList> IDS_WITHOUT_MAX_RESULTS = Map.ofEntries(
            Map.entry("DescribeFleets", new IdList("FleetId",
                    "Parameter: FleetId and Parameter: MaxResults can not be specified together.")),
            Map.entry("DescribeInstanceStatus", new IdList("InstanceId",
                    "The parameter instanceIdsSet cannot be used with the parameter maxResults")),
            Map.entry("DescribeRouteTables", new IdList("RouteTableId",
                    "The parameter RouteTableIds cannot be used with the parameter MaxResults")),
            Map.entry("DescribeSecurityGroups", new IdList("GroupId",
                    "The parameter securityGroupIdSet cannot be used with the parameter maxResults")),
            Map.entry("DescribeSubnets", new IdList("SubnetId",
                    "The parameter SubnetIds cannot be used with the parameter MaxResults")),
            Map.entry("DescribeVpcs", new IdList("VpcId",
                    "The parameter VpcIds cannot be used with the parameter MaxResults")));

    private final String action;
    private final Integer size;
    private final String token;

    private Ec2DescribePage(String action, Integer size, String token) {
        this.action = action;
        this.size = size;
        this.token = token;
    }

    /**
     * What {@code p} asks {@code action} for, refused before any resource is looked up: AWS refuses a list of IDs with
     * {@code MaxResults} also when an ID in it doesn't exist.
     */
    static Ec2DescribePage of(String action, MultivaluedMap<String, String> p, Integer maxResults) {
        refuseIdsWithMaxResults(action, p, maxResults);
        String token = p.getFirst("NextToken");
        return new Ec2DescribePage(action, LIMITS.get(action).size(maxResults),
                token == null || token.isEmpty() ? null : token);
    }

    static void refuseIdsWithMaxResults(String action, MultivaluedMap<String, String> p, Integer maxResults) {
        IdList ids = IDS_WITHOUT_MAX_RESULTS.get(action);
        if (maxResults != null && ids != null && !getList(p, ids.parameter()).isEmpty()) {
            throw new AwsException("InvalidParameterCombination", ids.refusal(), 400);
        }
    }

    /** The page of {@code all}, whose items are told apart by {@code id}. */
    <T> PaginatedResult<T> of(List<T> all, Function<T, String> id) {
        if (size == null && token == null) {
            return new PaginatedResult<>(all, null);
        }
        return Pagination.paginate(all, id, size == null ? unasked() : size, token, "ec2-" + action,
                this::invalidToken);
    }

    private int unasked() {
        return CONTINUED_IN_PAGES.contains(action) ? LIMITS.get(action).most() : Integer.MAX_VALUE;
    }

    private AwsException invalidToken(String sent) {
        return switch (action) {
            case "DescribeFlowLogs" -> new AwsException("InvalidParameter", "NextToken is not valid.", 400);
            case "DescribeLaunchTemplateVersions", "DescribeLaunchTemplates" -> new AwsException(
                    "InvalidPaginationToken", "Invalid pagination token specified in the request.", 400);
            default -> new AwsException(INVALID_VALUE, "Value ( " + XmlBuilder.cleaned(sent)
                    + " ) for parameter NextToken is invalid. The token is invalid.", 400);
        };
    }

    /** Limits AWS documents without showing the answer to a value outside them. */
    private static Limits documented(int least, int most) {
        return new Limits(least, most, INVALID_VALUE, INVALID_SIZE, INVALID_SIZE);
    }

    private static Limits ipam(int least, int most) {
        String refusal = "The number of requested max results must be between " + least + " and " + most + ".";
        return new Limits(least, most, "InvalidMaxResults", refusal, refusal);
    }

    private static Limits prefixLists(int most) {
        String refusal = "The requested max results (%d) is larger than limit (" + most + ").";
        return new Limits(1, most, "InvalidMaxResults", refusal, refusal);
    }

    /**
     * The page sizes an action takes. {@code tooSmall} and {@code tooLarge} are its answers to one outside them;
     * without the first such a size counts as none given, without the second it is answered with {@code most} items.
     */
    private record Limits(int least, int most, String code, String tooSmall, String tooLarge) {

        Integer size(Integer asked) {
            if (asked == null) {
                return null;
            }
            if (asked < least) {
                return refuseOr(tooSmall, asked, null);
            }
            return asked > most ? refuseOr(tooLarge, asked, most) : asked;
        }

        private Integer refuseOr(String refusal, int asked, Integer otherwise) {
            if (refusal == null) {
                return otherwise;
            }
            throw new AwsException(code, refusal.formatted(asked), 400);
        }
    }

    /** The parameter with the IDs, and what AWS answers it together with {@code MaxResults}. */
    private record IdList(String parameter, String refusal) {
    }
}
