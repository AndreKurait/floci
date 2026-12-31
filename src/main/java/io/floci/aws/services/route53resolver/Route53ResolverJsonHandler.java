package io.floci.aws.services.route53resolver;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonErrorResponseUtils;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequiredMembers;
import io.floci.aws.core.common.SmithyValidationErrors;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Optional;

/**
 * JSON 1.1 handler for Route 53 Resolver operations.
 * Dispatches {@code X-Amz-Target: Route53Resolver.*} actions to {@link Route53ResolverService}.
 *
 * @see <a href="https://docs.aws.amazon.com/Route53/latest/APIReference/API_Operations_Amazon_Route_53_Resolver.html">Route 53 Resolver API</a>
 */
@ApplicationScoped
public class Route53ResolverJsonHandler {

    private static final Logger LOG = Logger.getLogger(Route53ResolverJsonHandler.class);
    private static final RequiredMembers REQUIRED = new RequiredMembers("route53resolver", Route53ResolverService.VALIDATION,
            SmithyValidationErrors.Violations.QUOTED, false);

    private final Route53ResolverService service;
    private final DnsFirewallService firewall;
    private final ResolverQueryLogService queryLogs;
    private final ResolverConfigService resolverConfigs;
    private final ObjectMapper objectMapper;

    @Inject
    public Route53ResolverJsonHandler(Route53ResolverService service, DnsFirewallService firewall,
                                      ResolverQueryLogService queryLogs, ResolverConfigService resolverConfigs,
                                      ObjectMapper objectMapper) {
        this.service = service;
        this.firewall = firewall;
        this.queryLogs = queryLogs;
        this.resolverConfigs = resolverConfigs;
        this.objectMapper = objectMapper;
    }

    public Response handle(String action, JsonNode request, String region, String accountId) {
        LOG.debugv("Route53Resolver action: {0}", action);
        try {
            return switch (action) {
                case "ListFirewallDomainLists" -> handleListFirewallDomainLists(region);
                case "GetFirewallDomainList" -> handleGetFirewallDomainList(request, region);
                case "CreateFirewallDomainList" -> firewallDomainListResponse(
                        service.createFirewallDomainList(REQUIRED.checked(action, request), region, accountId));
                case "DeleteFirewallDomainList" -> firewallDomainListResponse(
                        firewall.deleteDomainList(text(request, "FirewallDomainListId"), region));
                case "ListFirewallDomains" -> Response.ok(firewall.listDomains(request, region)).build();
                case "UpdateFirewallDomains" -> Response.ok(firewall.updateDomains(request, region)).build();
                case "GetFirewallConfig" -> firewallConfigResponse(
                        firewall.getConfig(text(request, "ResourceId"), region, accountId));
                case "UpdateFirewallConfig" -> firewallConfigResponse(
                        firewall.updateConfig(request, region, accountId));
                case "ListFirewallConfigs" -> Response.ok(firewall.listConfigs(request, region)).build();

                case "CreateFirewallRuleGroup" -> response("FirewallRuleGroup",
                        firewall.createRuleGroup(request, region, accountId));
                case "GetFirewallRuleGroup" -> response("FirewallRuleGroup",
                        firewall.getRuleGroup(text(request, "FirewallRuleGroupId"), region));
                case "DeleteFirewallRuleGroup" -> response("FirewallRuleGroup",
                        firewall.deleteRuleGroup(text(request, "FirewallRuleGroupId"), region));
                case "ListFirewallRuleGroups" -> Response.ok(firewall.listRuleGroups(request, region)).build();
                case "CreateFirewallRule" -> response("FirewallRule", firewall.createRule(request, region));
                case "UpdateFirewallRule" -> response("FirewallRule", firewall.updateRule(request, region));
                case "DeleteFirewallRule" -> response("FirewallRule", firewall.deleteRule(request, region));
                case "ListFirewallRules" -> Response.ok(firewall.listRules(request, region)).build();
                case "AssociateFirewallRuleGroup" -> response("FirewallRuleGroupAssociation",
                        firewall.associate(request, region, accountId));
                case "GetFirewallRuleGroupAssociation" -> response("FirewallRuleGroupAssociation",
                        firewall.getAssociation(text(request, "FirewallRuleGroupAssociationId"), region));
                case "UpdateFirewallRuleGroupAssociation" -> response("FirewallRuleGroupAssociation",
                        firewall.updateAssociation(request, region));
                case "DisassociateFirewallRuleGroup" -> response("FirewallRuleGroupAssociation",
                        firewall.disassociate(text(request, "FirewallRuleGroupAssociationId"), region));
                case "ListFirewallRuleGroupAssociations" -> Response.ok(
                        firewall.listAssociations(request, region)).build();

                case "CreateResolverQueryLogConfig" -> response("ResolverQueryLogConfig",
                        queryLogs.createConfig(request, region, accountId));
                case "GetResolverQueryLogConfig" -> response("ResolverQueryLogConfig",
                        queryLogs.getConfig(text(request, "ResolverQueryLogConfigId"), region));
                case "DeleteResolverQueryLogConfig" -> response("ResolverQueryLogConfig",
                        queryLogs.deleteConfig(text(request, "ResolverQueryLogConfigId"), region));
                case "ListResolverQueryLogConfigs" -> Response.ok(queryLogs.listConfigs(request, region)).build();
                case "AssociateResolverQueryLogConfig" -> response("ResolverQueryLogConfigAssociation",
                        queryLogs.associate(request, region));
                case "DisassociateResolverQueryLogConfig" -> response("ResolverQueryLogConfigAssociation",
                        queryLogs.disassociate(request, region));
                case "GetResolverQueryLogConfigAssociation" -> response("ResolverQueryLogConfigAssociation",
                        queryLogs.getAssociation(text(request, "ResolverQueryLogConfigAssociationId"), region));
                case "ListResolverQueryLogConfigAssociations" -> Response.ok(
                        queryLogs.listAssociations(request, region)).build();

                case "GetResolverConfig" -> response("ResolverConfig",
                        resolverConfigs.get(text(request, "ResourceId"), region, accountId));
                case "UpdateResolverConfig" -> response("ResolverConfig",
                        resolverConfigs.update(request, region, accountId));
                case "ListResolverConfigs" -> Response.ok(resolverConfigs.list(request, region)).build();

                case "CreateResolverEndpoint" -> resolverEndpointResponse(
                        service.createResolverEndpoint(request, region, accountId));
                case "DeleteResolverEndpoint" -> resolverEndpointResponse(
                        service.deleteResolverEndpoint(text(request, "ResolverEndpointId"), region));
                case "GetResolverEndpoint" -> resolverEndpointResponse(
                        service.getResolverEndpoint(text(request, "ResolverEndpointId"), region));
                case "ListResolverEndpoints" -> Response.ok(service.listResolverEndpoints(
                        request.get("Filters"), request.get("MaxResults"), text(request, "NextToken"),
                        region)).build();
                case "ListResolverEndpointIpAddresses" -> handleListResolverEndpointIpAddresses(
                        text(request, "ResolverEndpointId"), region);
                case "UpdateResolverEndpoint" -> resolverEndpointResponse(
                        service.updateResolverEndpoint(text(REQUIRED.checked(action, request), "ResolverEndpointId"),
                                request, region));

                case "CreateResolverRule" -> resolverRuleResponse(
                        service.createResolverRule(REQUIRED.checked(action, request), region, accountId));
                case "DeleteResolverRule" -> resolverRuleResponse(
                        service.deleteResolverRule(text(request, "ResolverRuleId"), region));
                case "GetResolverRule" -> resolverRuleResponse(
                        service.getResolverRule(text(request, "ResolverRuleId"), region));
                case "ListResolverRules" -> Response.ok(service.listResolverRules(
                        request.get("Filters"), request.get("MaxResults"), text(request, "NextToken"),
                        region)).build();
                case "UpdateResolverRule" -> resolverRuleResponse(
                        service.updateResolverRule(text(REQUIRED.checked(action, request), "ResolverRuleId"),
                                request.path("Config"), region));

                case "AssociateResolverRule" -> resolverRuleAssociationResponse(
                        service.associateResolverRule(request, region));
                case "DisassociateResolverRule" -> resolverRuleAssociationResponse(
                        service.disassociateResolverRule(request, region));
                case "GetResolverRuleAssociation" -> resolverRuleAssociationResponse(
                        service.getResolverRuleAssociation(text(request, "ResolverRuleAssociationId"), region));
                case "ListResolverRuleAssociations" -> Response.ok(service.listResolverRuleAssociations(
                        request.get("Filters"), request.get("MaxResults"), text(request, "NextToken"),
                        region)).build();

                case "UpdateResolverDnssecConfig" -> dnssecConfigResponse(service.updateResolverDnssecConfig(
                        request, region, accountId));
                case "GetResolverDnssecConfig" -> dnssecConfigResponse(service.getResolverDnssecConfig(
                        text(request, "ResourceId"), region));
                case "ListResolverDnssecConfigs" -> Response.ok(service.listResolverDnssecConfigs(
                        request.get("Filters"), request.get("MaxResults"), text(request, "NextToken"),
                        region)).build();

                case "TagResource" -> {
                    service.tagResource(text(request, "ResourceArn"), request.get("Tags"), region, accountId);
                    yield Response.ok(objectMapper.createObjectNode()).build();
                }
                case "UntagResource" -> {
                    service.untagResource(text(request, "ResourceArn"), request.get("TagKeys"), region, accountId);
                    yield Response.ok(objectMapper.createObjectNode()).build();
                }
                case "ListTagsForResource" -> Response.ok(service.listTagsForResource(
                        text(request, "ResourceArn"), request.get("MaxResults"),
                        text(request, "NextToken"), region, accountId)).build();

                default -> Response.status(400)
                        .entity(new AwsErrorResponse("UnknownOperationException",
                                "Unknown operation: Route53Resolver." + action))
                        .build();
            };
        } catch (AwsException e) {
            if (e.getExtendedData() != null) {
                return JsonErrorResponseUtils.createErrorResponse(e);
            }
            return Response.status(e.getHttpStatus())
                    .entity(new AwsErrorResponse(e.jsonType(), e.getMessage())).build();
        }
    }

    private String text(JsonNode request, String field) {
        JsonNode value = request == null ? null : request.get(field);
        return value == null || value.isNull() ? null : JsonNodes.asText(value);
    }

    private Response response(String member, ObjectNode value) {
        return Response.ok(objectMapper.createObjectNode().set(member, value)).build();
    }

    // ---------- Firewall domain lists ----------

    private Response handleListFirewallDomainLists(String region) {
        ObjectNode result = objectMapper.createObjectNode();
        ArrayNode lists = result.putArray("FirewallDomainLists");
        for (Route53ResolverService.FirewallDomainList list : service.listFirewallDomainLists(region)) {
            ObjectNode node = lists.addObject();
            node.put("Arn", list.arn());
            node.put("CreatorRequestId", "AWSManaged");
            node.put("Id", list.id());
            node.put("ManagedOwnerName", list.managedOwnerName());
            node.put("Name", list.name());
        }
        for (ObjectNode custom : service.listCustomFirewallDomainLists(region)) {
            lists.add(custom);
        }
        return Response.ok(result).build();
    }

    private Response handleGetFirewallDomainList(JsonNode request, String region) {
        String id = text(request, "FirewallDomainListId");
        Optional<ObjectNode> custom = service.getCustomFirewallDomainList(id, region);
        if (custom.isPresent()) {
            return firewallDomainListResponse(custom.get());
        }
        Route53ResolverService.FirewallDomainList list = service.getFirewallDomainList(region, id);

        ObjectNode result = objectMapper.createObjectNode();
        ObjectNode node = result.putObject("FirewallDomainList");
        node.put("Arn", list.arn());
        node.put("CreatorRequestId", "AWSManaged");
        node.put("Id", list.id());
        node.put("ManagedOwnerName", list.managedOwnerName());
        node.put("Name", list.name());

        return Response.ok(result).build();
    }

    private Response firewallDomainListResponse(ObjectNode list) {
        return Response.ok(objectMapper.createObjectNode().set("FirewallDomainList", list)).build();
    }

    private Response firewallConfigResponse(ObjectNode config) {
        return Response.ok(objectMapper.createObjectNode().set("FirewallConfig", config)).build();
    }

    // ---------- Resolver endpoints ----------

    private Response resolverEndpointResponse(ObjectNode endpoint) {
        return Response.ok(objectMapper.createObjectNode().set("ResolverEndpoint", endpoint)).build();
    }

    private Response handleListResolverEndpointIpAddresses(String endpointId, String region) {
        ObjectNode result = objectMapper.createObjectNode();
        result.putArray("IpAddresses").addAll(service.listResolverEndpointIpAddresses(endpointId, region));
        return Response.ok(result).build();
    }

    // ---------- Resolver rules ----------

    private Response resolverRuleResponse(ObjectNode rule) {
        return Response.ok(objectMapper.createObjectNode().set("ResolverRule", rule)).build();
    }

    // ---------- Resolver rule associations ----------

    private Response resolverRuleAssociationResponse(ObjectNode association) {
        return Response.ok(objectMapper.createObjectNode()
                .set("ResolverRuleAssociation", association)).build();
    }

    private Response dnssecConfigResponse(ObjectNode config) {
        return Response.ok(objectMapper.createObjectNode().set("ResolverDNSSECConfig", config)).build();
    }
}
