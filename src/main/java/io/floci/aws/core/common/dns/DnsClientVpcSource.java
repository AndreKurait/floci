package io.floci.aws.core.common.dns;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Tells {@link EmbeddedDnsServer} which VPC a query came from, so rules associated with that VPC
 * can be applied and rules that are not can be ignored.
 *
 * <p>The DNS wire protocol carries no VPC identifier, but the query's source address identifies the
 * container that sent it, and a service that launches containers for an AWS resource knows the VPC
 * that resource sits in. Implemented by those services and discovered through CDI.
 */
public interface DnsClientVpcSource {

    /**
     * Where a query came from. The account is part of it because a VPC id alone is not an identity:
     * any account can associate a resolver rule with any VPC id it cares to name, so a rule may only
     * steer queries from a resource its own account owns. The region is part of it because Route 53
     * Resolver is regional, so a rule only governs queries from the region it was created in.
     */
    record ClientVpc(String accountId, String region, String vpcId) {
    }

    /**
     * The account, region and VPC of the resource reachable at {@code clientAddress}, or empty when
     * this source launched nothing there. Empty is not an error: a query no one claims has no VPC, so
     * no rules apply to it.
     */
    Optional<ClientVpc> vpcForClient(String clientAddress);

    /**
     * The name of the Availability Zone of the resource at {@code clientAddress}, such as {@code us-east-1a}, when this
     * source launched it and knows the zone. AWS's resolver tells Route 53 the zone a query comes from.
     */
    default Optional<String> availabilityZoneForClient(String clientAddress) {
        return Optional.empty();
    }

    /**
     * False when VPC routing programs no routes in the network namespace at {@code clientAddress}. A client can be in
     * a VPC without them: a bridge-mode ECS task resolves names as its container instance does, in that instance's
     * VPC, but its containers sit on Floci's Docker network. The addresses AWS services are answered at inside a VPC
     * lead nowhere from there.
     */
    default boolean hasVpcRoutes(String clientAddress) {
        return true;
    }

    /**
     * A deployment-owned control dependency explicitly admitted for this exact live namespace.
     * Empty preserves normal DNS for unrelated callers and names; it never trusts request headers.
     */
    default Optional<DnsAnswer> controlDependency(String name, int type, String clientAddress) {
        return Optional.empty();
    }

    /**
     * The Gateway endpoint services ({@code s3}, {@code dynamodb}) whose endpoint serves the subnet of the
     * live namespace at {@code clientAddress}, as its route table association stands now. Empty keeps the
     * ordinary routed public API address for those names.
     */
    default Set<String> gatewayEndpointServices(String clientAddress) {
        return Set.of();
    }

    /**
     * The addresses of the {@code available} Interface endpoints with private DNS enabled in the VPC of the live
     * namespace at {@code clientAddress}, by private DNS name, lower case and possibly {@code *.}-prefixed. Empty
     * keeps the ordinary routed public API address for those names.
     */
    default Map<String, List<String>> interfaceEndpoints(String clientAddress) {
        return Map.of();
    }
}
