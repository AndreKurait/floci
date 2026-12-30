package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.AwsQueryLists;
import io.floci.aws.core.common.AwsQueryLists.IndexedMember;
import io.floci.aws.core.common.AwsQueryResponse;
import io.floci.aws.core.common.AwsRequestIds;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.services.elbv2.model.Action;
import io.floci.aws.services.elbv2.model.AvailabilityZone;
import io.floci.aws.services.elbv2.model.ClientCertificateIdentityFilter;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.MutualAuthentication;
import io.floci.aws.services.elbv2.model.Rule;
import io.floci.aws.services.elbv2.model.RuleCondition;
import io.floci.aws.services.elbv2.model.RuleTransform;
import io.floci.aws.services.elbv2.model.SubnetAddresses;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.floci.aws.services.elbv2.model.TargetHealth;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

@ApplicationScoped
public class ElbV2QueryHandler {

    private static final int MAX_PAGE_SIZE = 400;
    private static final String PRIVATE_LINK_RULES = "EnforceSecurityGroupInboundRulesOnPrivateLinkTraffic";
    private static final Logger LOG = Logger.getLogger(ElbV2QueryHandler.class);
    private static final DateTimeFormatter ISO_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(ZoneOffset.UTC);

    private static final Map<String, String> ACCOUNT_LIMITS = new LinkedHashMap<>();

    static {
        ACCOUNT_LIMITS.put("application-load-balancers", "50");
        ACCOUNT_LIMITS.put("network-load-balancers", "50");
        ACCOUNT_LIMITS.put("gateway-load-balancers", "100");
        ACCOUNT_LIMITS.put("target-groups", "3000");
        ACCOUNT_LIMITS.put("listeners-per-application-load-balancer",
                String.valueOf(ElbV2Service.LISTENERS_PER_LOAD_BALANCER));
        ACCOUNT_LIMITS.put("rules-per-application-load-balancer", "100");
        ACCOUNT_LIMITS.put("target-groups-per-application-load-balancer", "100");
        ACCOUNT_LIMITS.put("targets-per-application-load-balancer", "1000");
        ACCOUNT_LIMITS.put("certificates-per-application-load-balancer",
                String.valueOf(ElbV2Service.CERTIFICATES_PER_LOAD_BALANCER));
        ACCOUNT_LIMITS.put("condition-values-per-alb-rule", "5");
        ACCOUNT_LIMITS.put("condition-wildcards-per-alb-rule", "5");
    }

    private final ElbV2Service service;

    /** Null in unit tests, which run none of its operations. */
    @Inject
    ElbV2TrustStoreHandler trustStores;

    @Inject
    public ElbV2QueryHandler(ElbV2Service service) {
        this.service = service;
    }

    public Response handle(String action, MultivaluedMap<String, String> params, String region) {
        LOG.debugv("ELBv2 action: {0}", action);
        try {
            AwsQueryLists.requireIndexes(params);
            ElbV2RequestShapes.check(action, params);
            ElbV2RequestedResources.check(action, params, region);
            return switch (action) {
                // Load Balancers
                case "CreateLoadBalancer"            -> handleCreateLoadBalancer(params, region);
                case "DescribeLoadBalancers"         -> handleDescribeLoadBalancers(params, region);
                case "DeleteLoadBalancer"            -> handleDeleteLoadBalancer(params, region);
                case "ModifyLoadBalancerAttributes"  -> handleModifyLoadBalancerAttributes(params, region);
                case "DescribeLoadBalancerAttributes"-> handleDescribeLoadBalancerAttributes(params, region);
                case "DescribeCapacityReservation"   -> handleDescribeCapacityReservation(params, region);
                case "ModifyCapacityReservation"     -> handleModifyCapacityReservation(params, region);
                case "DescribeProvisionedCapacity"   -> handleDescribeProvisionedCapacity(params, region);
                case "ModifyProvisionedCapacity"     -> handleModifyProvisionedCapacity(params, region);
                case "ModifyIpPools"                 -> handleModifyIpPools(params, region);
                case "SetSecurityGroups"             -> handleSetSecurityGroups(params, region);
                case "SetSubnets"                    -> handleSetSubnets(params, region);
                case "SetIpAddressType"              -> handleSetIpAddressType(params, region);
                // Target Groups
                case "CreateTargetGroup"             -> handleCreateTargetGroup(params, region);
                case "DescribeTargetGroups"          -> handleDescribeTargetGroups(params, region);
                case "DeleteTargetGroup"             -> handleDeleteTargetGroup(params, region);
                case "ModifyTargetGroup"             -> handleModifyTargetGroup(params, region);
                case "ModifyTargetGroupAttributes"   -> handleModifyTargetGroupAttributes(params, region);
                case "DescribeTargetGroupAttributes" -> handleDescribeTargetGroupAttributes(params, region);
                // Listeners
                case "CreateListener"                -> handleCreateListener(params, region);
                case "DescribeListeners"             -> handleDescribeListeners(params, region);
                case "DeleteListener"                -> handleDeleteListener(params, region);
                case "ModifyListener"                -> handleModifyListener(params, region);
                case "ModifyListenerAttributes"      -> handleModifyListenerAttributes(params, region);
                case "DescribeListenerAttributes"    -> handleDescribeListenerAttributes(params, region);
                // Rules
                case "CreateRule"                    -> handleCreateRule(params, region);
                case "DescribeRules"                 -> handleDescribeRules(params, region);
                case "DeleteRule"                    -> handleDeleteRule(params, region);
                case "ModifyRule"                    -> handleModifyRule(params, region);
                case "SetRulePriorities"             -> handleSetRulePriorities(params, region);
                // Targets
                case "RegisterTargets"               -> handleRegisterTargets(params, region);
                case "DeregisterTargets"             -> handleDeregisterTargets(params, region);
                case "DescribeTargetHealth"          -> handleDescribeTargetHealth(params, region);
                // Tags
                case "AddTags"                       -> handleAddTags(params);
                case "RemoveTags"                    -> handleRemoveTags(params);
                case "DescribeTags"                  -> handleDescribeTags(params);
                // Meta
                case "DescribeAccountLimits"         -> handleDescribeAccountLimits();
                case "DescribeSSLPolicies"           -> handleDescribeSSLPolicies(params);
                // Listener certs
                case "AddListenerCertificates"       -> handleAddListenerCertificates(params, region);
                case "RemoveListenerCertificates"    -> handleRemoveListenerCertificates(params, region);
                case "DescribeListenerCertificates"  -> handleDescribeListenerCertificates(params, region);
                // Trust stores
                case "CreateTrustStore"              -> trustStores.create(params, parseTags(params), region);
                case "DescribeTrustStores"           -> trustStores.describe(params, region);
                case "DeleteTrustStore"              -> trustStores.delete(params, region);
                case "ModifyTrustStore"              -> trustStores.modify(params, region);
                case "AddTrustStoreRevocations"      -> trustStores.addRevocations(params, region);
                case "RemoveTrustStoreRevocations"   -> trustStores.removeRevocations(params, region);
                case "DescribeTrustStoreRevocations" -> trustStores.describeRevocations(params, region);
                case "DescribeTrustStoreAssociations"-> trustStores.describeAssociations(params, region);
                case "DeleteSharedTrustStoreAssociation" -> trustStores.deleteSharedAssociation(params, region);
                case "GetTrustStoreCaCertificatesBundle" -> trustStores.bundleLink(params, region);
                case "GetTrustStoreRevocationContent"    -> trustStores.revocationLink(params, region);
                default -> xmlError("UnsupportedOperation",
                        "Action " + action + " is not supported.", 400);
            };
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    // ── Load Balancers ────────────────────────────────────────────────────────

    private Response handleCreateLoadBalancer(MultivaluedMap<String, String> p, String region) {
        String name = p.getFirst("Name");
        String scheme = p.getFirst("Scheme");
        String type = p.getFirst("Type");
        String ipAddressType = p.getFirst("IpAddressType");
        List<String> subnets = ElbV2Service.requestedSubnets(memberList(p, "Subnets"), subnetMappingSubnetIds(p));
        List<String> securityGroups = memberList(p, "SecurityGroups");
        Map<String, String> tags = parseTags(p);
        String enablePrefix = p.getFirst("EnablePrefixForIpv6SourceNat");

        LoadBalancer lb = service.createLoadBalancerRequest(region, name, scheme, type, ipAddressType,
                subnets, securityGroups, tags, enablePrefix, subnetMappingAddresses(p),
                p.getFirst("IpamPools.Ipv4IpamPoolId"));

        // return provisioning state in create response only
        LoadBalancer provisioning = shallowCopy(lb);
        provisioning.setState("provisioning");

        String xml = new XmlBuilder()
                .start("CreateLoadBalancerResponse", AwsNamespaces.ELB_V2)
                .start("CreateLoadBalancerResult")
                  .start("LoadBalancers")
                    .start("member").raw(loadBalancerXml(provisioning)).end("member")
                  .end("LoadBalancers")
                .end("CreateLoadBalancerResult")
                .raw(AwsQueryResponse.responseMetadata())
                .end("CreateLoadBalancerResponse")
                .build();
        return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
    }

    private Response handleDescribeLoadBalancers(MultivaluedMap<String, String> p, String region) {
        List<String> arns = memberList(p, "LoadBalancerArns");
        List<String> names = memberList(p, "Names");

        PaginatedResult<LoadBalancer> page = page(p, service.describeLoadBalancers(region, arns, names, null, null),
                LoadBalancer::getLoadBalancerArn);

        XmlBuilder xml = new XmlBuilder()
                .start("DescribeLoadBalancersResponse", AwsNamespaces.ELB_V2)
                .start("DescribeLoadBalancersResult")
                  .start("LoadBalancers");
        for (LoadBalancer lb : page.items()) {
            xml.start("member").raw(loadBalancerXml(lb)).end("member");
        }
        xml.end("LoadBalancers")
           .elem("NextMarker", page.nextToken())
           .end("DescribeLoadBalancersResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("DescribeLoadBalancersResponse");
        return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
    }

    private Response handleDeleteLoadBalancer(MultivaluedMap<String, String> p, String region) {
        String arn = p.getFirst("LoadBalancerArn");
        service.startLoadBalancerDeletion(region, arn);
        return voidResponse("DeleteLoadBalancerResponse");
    }

    private Response handleModifyLoadBalancerAttributes(MultivaluedMap<String, String> p, String region) {
        String arn = p.getFirst("LoadBalancerArn");
        Map<String, String> attrs = AwsQueryLists.keyValues(p, "Attributes");
        service.modifyLoadBalancerAttributes(region, arn, attrs);

        XmlBuilder xml = new XmlBuilder()
                .start("ModifyLoadBalancerAttributesResponse", AwsNamespaces.ELB_V2)
                .start("ModifyLoadBalancerAttributesResult")
                  .start("Attributes");
        for (Map.Entry<String, String> e : attrs.entrySet()) {
            xml.start("member").elem("Key", e.getKey()).elem("Value", e.getValue()).end("member");
        }
        xml.end("Attributes")
           .end("ModifyLoadBalancerAttributesResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("ModifyLoadBalancerAttributesResponse");
        return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
    }

    private Response handleDescribeLoadBalancerAttributes(MultivaluedMap<String, String> p, String region) {
        String arn = p.getFirst("LoadBalancerArn");
        Map<String, String> attrs = service.describeLoadBalancerAttributes(region, arn);

        XmlBuilder xml = new XmlBuilder()
                .start("DescribeLoadBalancerAttributesResponse", AwsNamespaces.ELB_V2)
                .start("DescribeLoadBalancerAttributesResult")
                  .start("Attributes");
        for (Map.Entry<String, String> e : attrs.entrySet()) {
            xml.start("member").elem("Key", e.getKey()).elem("Value", e.getValue()).end("member");
        }
        xml.end("Attributes")
           .end("DescribeLoadBalancerAttributesResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("DescribeLoadBalancerAttributesResponse");
        return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
    }

    private Response handleDescribeCapacityReservation(MultivaluedMap<String, String> p, String region) {
        return capacityReservation("DescribeCapacityReservation",
                service.describeCapacityReservation(region, p.getFirst("LoadBalancerArn")));
    }

    private Response handleModifyCapacityReservation(MultivaluedMap<String, String> p, String region) {
        return capacityReservation("ModifyCapacityReservation", service.modifyCapacityReservation(region,
                p.getFirst("LoadBalancerArn"), parseIntOrNull(p.getFirst("MinimumLoadBalancerCapacity.CapacityUnits")),
                Boolean.parseBoolean(p.getFirst("ResetCapacityReservation"))));
    }

    /** Both actions answer the reservation, whose units each zone has provisioned at once. */
    private static Response capacityReservation(String action, ElbV2Service.CapacityReservation cr) {
        XmlBuilder xml = new XmlBuilder()
                .start(action + "Response", AwsNamespaces.ELB_V2)
                .start(action + "Result");
        if (cr.lastModifiedTime() != null) {
            xml.elem("LastModifiedTime", ISO_FMT.format(cr.lastModifiedTime()));
        }
        if (cr.decreaseRequestsRemaining() != null) {
            xml.elem("DecreaseRequestsRemaining", cr.decreaseRequestsRemaining());
        }
        if (cr.minimumCapacityUnits() != null) {
            xml.start("MinimumLoadBalancerCapacity")
                 .elem("CapacityUnits", cr.minimumCapacityUnits())
               .end("MinimumLoadBalancerCapacity");
        }
        xml.start("CapacityReservationState");
        for (String zone : cr.zones()) {
            xml.start("member")
                 .start("State").elem("Code", "provisioned").end("State")
                 .elem("AvailabilityZone", zone)
                 .elem("EffectiveCapacityUnits", String.valueOf(cr.unitsPerZone()))
               .end("member");
        }
        xml.end("CapacityReservationState")
           .end(action + "Result")
           .raw(AwsQueryResponse.responseMetadata())
           .end(action + "Response");
        return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
    }

    private Response handleDescribeProvisionedCapacity(MultivaluedMap<String, String> p, String region) {
        String arn = provisionedCapacityArn(p);
        return provisionedCapacityResponse("DescribeProvisionedCapacity",
                service.describeProvisionedCapacity(region, arn));
    }

    private Response handleModifyProvisionedCapacity(MultivaluedMap<String, String> p, String region) {
        String arn = provisionedCapacityArn(p);
        List<String> units = p.get("MinimumLBCapacityUnits");
        if (units == null || units.size() != 1) {
            throw new AwsException("ValidationError", "Exactly one MinimumLBCapacityUnits must be specified.", 400);
        }
        int minimum;
        try {
            minimum = Integer.parseInt(units.get(0));
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError", "MinimumLBCapacityUnits must be an integer.", 400);
        }
        return provisionedCapacityResponse("ModifyProvisionedCapacity",
                service.modifyProvisionedCapacity(region, arn, minimum));
    }

    // The ELB extension actions take only the 2015-12-01 version and exactly one load balancer.
    private static String provisionedCapacityArn(MultivaluedMap<String, String> p) {
        List<String> versions = p.get("Version");
        if (versions == null || versions.size() != 1 || !"2015-12-01".equals(versions.get(0))) {
            throw new AwsException("ValidationError", "Version must be 2015-12-01.", 400);
        }
        List<String> arns = p.get("LoadBalancerArn");
        if (arns == null || arns.size() != 1) {
            throw new AwsException("ValidationError", "Exactly one LoadBalancerArn must be specified.", 400);
        }
        return arns.get(0);
    }

    private static Response provisionedCapacityResponse(String action, ElbV2Service.ProvisionedCapacity capacity) {
        String xml = new XmlBuilder()
                .start(action + "Response", AwsNamespaces.ELB_V2)
                .start(action + "Result")
                  .start("ProvisionedCapacity")
                    .elem("MinimumLBCapacityUnits", capacity.minimumLBCapacityUnits())
                    .elem("Status", capacity.status())
                    .elem("DecreasesRemaining", capacity.decreasesRemaining())
                  .end("ProvisionedCapacity")
                .end(action + "Result")
                .raw(AwsQueryResponse.responseMetadata())
                .end(action + "Response")
                .build();
        return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
    }

    private Response handleModifyIpPools(MultivaluedMap<String, String> p, String region) {
        String arn = p.getFirst("LoadBalancerArn");
        String pool = p.getFirst("IpamPools.Ipv4IpamPoolId");
        List<String> removed = memberList(p, "RemoveIpamPools");
        for (String family : removed) {
            if (!"ipv4".equals(family)) {
                throw SmithyValidationErrors.validationError(SmithyValidationErrors.notInEnum(family,
                        "removeIpamPools", List.of("ipv4")));
            }
        }
        if (pool != null || !removed.isEmpty()) {
            service.setIpv4IpamPool(region, arn, pool);
        }
        String xml = new XmlBuilder()
                .start("ModifyIpPoolsResponse", AwsNamespaces.ELB_V2)
                .start("ModifyIpPoolsResult")
                  .raw(ipamPoolsXml(service.ipv4IpamPool(region, arn)))
                .end("ModifyIpPoolsResult")
                .raw(AwsQueryResponse.responseMetadata())
                .end("ModifyIpPoolsResponse")
                .build();
        return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
    }

    private static String ipamPoolsXml(String ipv4IpamPoolId) {
        return ipv4IpamPoolId == null ? "" : new XmlBuilder()
                .start("IpamPools").elem("Ipv4IpamPoolId", ipv4IpamPoolId).end("IpamPools").build();
    }

    private Response handleSetSecurityGroups(MultivaluedMap<String, String> p, String region) {
        String arn = p.getFirst("LoadBalancerArn");
        List<String> sgs = memberList(p, "SecurityGroups");
        service.setSecurityGroups(region, arn, sgs, p.getFirst(PRIVATE_LINK_RULES));

        XmlBuilder xml = new XmlBuilder()
                .start("SetSecurityGroupsResponse", AwsNamespaces.ELB_V2)
                .start("SetSecurityGroupsResult")
                  .start("SecurityGroupIds");
        for (String sg : sgs) {
            xml.elem("member", sg);
        }
        xml.end("SecurityGroupIds");
        String onPrivateLink = service.inboundRulesOnPrivateLink(region, arn);
        if (onPrivateLink != null) {
            xml.elem(PRIVATE_LINK_RULES, onPrivateLink);
        }
        xml.end("SetSecurityGroupsResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("SetSecurityGroupsResponse");
        return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
    }

    private Response handleSetSubnets(MultivaluedMap<String, String> p, String region) {
        String arn = p.getFirst("LoadBalancerArn");
        List<String> subnets = ElbV2Service.requestedSubnets(memberList(p, "Subnets"), subnetMappingSubnetIds(p));
        LoadBalancer lb = service.setSubnetsFromRequest(region, arn, subnets, subnetMappingAddresses(p),
                new ElbV2Service.IpSettings(p.getFirst("IpAddressType"), p.getFirst("EnablePrefixForIpv6SourceNat")));
        XmlBuilder xml = new XmlBuilder()
                .start("SetSubnetsResponse", AwsNamespaces.ELB_V2)
                .start("SetSubnetsResult")
                .raw(availabilityZonesXml(lb))
                .elem("IpAddressType", safe(lb.getIpAddressType()));
        if (lb.getEnablePrefixForIpv6SourceNat() != null) {
            xml.elem("EnablePrefixForIpv6SourceNat", lb.getEnablePrefixForIpv6SourceNat());
        }
        xml.end("SetSubnetsResult")
                .raw(AwsQueryResponse.responseMetadata())
                .end("SetSubnetsResponse");
        return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
    }

    private Response handleSetIpAddressType(MultivaluedMap<String, String> p, String region) {
        String arn = p.getFirst("LoadBalancerArn");
        String ipAddressType = p.getFirst("IpAddressType");
        String enablePrefix = p.getFirst("EnablePrefixForIpv6SourceNat");
        service.setIpAddressType(region, arn, ipAddressType, enablePrefix);
        XmlBuilder result = new XmlBuilder().elem("IpAddressType", ipAddressType);
        String storedPrefix = service.enablePrefixForIpv6SourceNat(region, arn);
        if (storedPrefix != null) {
            result.elem("EnablePrefixForIpv6SourceNat", storedPrefix);
        }

        String xml = new XmlBuilder()
                .start("SetIpAddressTypeResponse", AwsNamespaces.ELB_V2)
                .start("SetIpAddressTypeResult")
                  .raw(result.build())
                .end("SetIpAddressTypeResult")
                .raw(AwsQueryResponse.responseMetadata())
                .end("SetIpAddressTypeResponse")
                .build();
        return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
    }

    // ── Target Groups ─────────────────────────────────────────────────────────

    private Response handleCreateTargetGroup(MultivaluedMap<String, String> p, String region) {
        String name = p.getFirst("Name");
        String protocol = p.getFirst("Protocol");
        String protocolVersion = p.getFirst("ProtocolVersion");
        Integer port = parseIntOrNull(p.getFirst("Port"));
        String vpcId = p.getFirst("VpcId");
        String targetType = p.getFirst("TargetType");
        String hcProtocol = p.getFirst("HealthCheckProtocol");
        String hcPort = p.getFirst("HealthCheckPort");
        Boolean hcEnabled = parseBoolOrNull(p.getFirst("HealthCheckEnabled"));
        String hcPath = p.getFirst("HealthCheckPath");
        Integer hcInterval = parseIntOrNull(p.getFirst("HealthCheckIntervalSeconds"));
        Integer hcTimeout = parseIntOrNull(p.getFirst("HealthCheckTimeoutSeconds"));
        Integer healthyThreshold = parseIntOrNull(p.getFirst("HealthyThresholdCount"));
        Integer unhealthyThreshold = parseIntOrNull(p.getFirst("UnhealthyThresholdCount"));
        String matcher = p.getFirst("Matcher.HttpCode");
        String ipAddressType = p.getFirst("IpAddressType");
        Map<String, String> tags = parseTags(p);

        Integer targetControlPort = parseIntOrNull(p.getFirst("TargetControlPort"));

        TargetGroup tg = service.createTargetGroupRequest(region, name, protocol, protocolVersion, port, vpcId,
                targetType, hcProtocol, hcPort, hcEnabled, hcPath, hcInterval, hcTimeout,
                healthyThreshold, unhealthyThreshold, matcher, p.getFirst("Matcher.GrpcCode"),
                ipAddressType, tags, targetControlPort);

        String xml = new XmlBuilder()
                .start("CreateTargetGroupResponse", AwsNamespaces.ELB_V2)
                .start("CreateTargetGroupResult")
                  .start("TargetGroups")
                    .start("member").raw(targetGroupXml(tg)).end("member")
                  .end("TargetGroups")
                .end("CreateTargetGroupResult")
                .raw(AwsQueryResponse.responseMetadata())
                .end("CreateTargetGroupResponse")
                .build();
        return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
    }

    private Response handleDescribeTargetGroups(MultivaluedMap<String, String> p, String region) {
        String lbArn = p.getFirst("LoadBalancerArn");
        List<String> tgArns = memberList(p, "TargetGroupArns");
        List<String> names = memberList(p, "Names");

        PaginatedResult<TargetGroup> page = page(p, service.describeTargetGroups(region, lbArn, tgArns, names),
                TargetGroup::getTargetGroupArn);

        XmlBuilder xml = new XmlBuilder()
                .start("DescribeTargetGroupsResponse", AwsNamespaces.ELB_V2)
                .start("DescribeTargetGroupsResult")
                  .start("TargetGroups");
        for (TargetGroup tg : page.items()) {
            xml.start("member").raw(targetGroupXml(tg)).end("member");
        }
        xml.end("TargetGroups")
           .elem("NextMarker", page.nextToken())
           .end("DescribeTargetGroupsResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("DescribeTargetGroupsResponse");
        return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
    }

    private Response handleDeleteTargetGroup(MultivaluedMap<String, String> p, String region) {
        String arn = p.getFirst("TargetGroupArn");
        service.deleteTargetGroup(region, arn);
        String xml = AwsQueryResponse.envelopeEmptyResult("DeleteTargetGroup", AwsNamespaces.ELB_V2);
        return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
    }

    private Response handleModifyTargetGroup(MultivaluedMap<String, String> p, String region) {
        String arn = p.getFirst("TargetGroupArn");
        String hcProtocol = p.getFirst("HealthCheckProtocol");
        String hcPort = p.getFirst("HealthCheckPort");
        Boolean hcEnabled = parseBoolOrNull(p.getFirst("HealthCheckEnabled"));
        String hcPath = p.getFirst("HealthCheckPath");
        Integer hcInterval = parseIntOrNull(p.getFirst("HealthCheckIntervalSeconds"));
        Integer hcTimeout = parseIntOrNull(p.getFirst("HealthCheckTimeoutSeconds"));
        Integer healthyThreshold = parseIntOrNull(p.getFirst("HealthyThresholdCount"));
        Integer unhealthyThreshold = parseIntOrNull(p.getFirst("UnhealthyThresholdCount"));
        String matcher = p.getFirst("Matcher.HttpCode");

        service.modifyTargetGroup(region, arn, hcProtocol, hcPort, hcEnabled, hcPath,
                hcInterval, hcTimeout, healthyThreshold, unhealthyThreshold, matcher, p.getFirst("Matcher.GrpcCode"));

        TargetGroup tg = service.describeTargetGroups(region, null, List.of(arn), null).get(0);
        String xml = new XmlBuilder()
                .start("ModifyTargetGroupResponse", AwsNamespaces.ELB_V2)
                .start("ModifyTargetGroupResult")
                  .start("TargetGroups")
                    .start("member").raw(targetGroupXml(tg)).end("member")
                  .end("TargetGroups")
                .end("ModifyTargetGroupResult")
                .raw(AwsQueryResponse.responseMetadata())
                .end("ModifyTargetGroupResponse")
                .build();
        return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
    }

    private Response handleModifyTargetGroupAttributes(MultivaluedMap<String, String> p, String region) {
        String arn = p.getFirst("TargetGroupArn");
        Map<String, String> attrs = AwsQueryLists.keyValues(p, "Attributes");
        service.modifyTargetGroupAttributes(region, arn, attrs);

        XmlBuilder xml = new XmlBuilder()
                .start("ModifyTargetGroupAttributesResponse", AwsNamespaces.ELB_V2)
                .start("ModifyTargetGroupAttributesResult")
                  .start("Attributes");
        for (Map.Entry<String, String> e : attrs.entrySet()) {
            xml.start("member").elem("Key", e.getKey()).elem("Value", e.getValue()).end("member");
        }
        xml.end("Attributes")
           .end("ModifyTargetGroupAttributesResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("ModifyTargetGroupAttributesResponse");
        return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
    }

    private Response handleDescribeTargetGroupAttributes(MultivaluedMap<String, String> p, String region) {
        String arn = p.getFirst("TargetGroupArn");
        Map<String, String> attrs = service.describeTargetGroupAttributes(region, arn);

        XmlBuilder xml = new XmlBuilder()
                .start("DescribeTargetGroupAttributesResponse", AwsNamespaces.ELB_V2)
                .start("DescribeTargetGroupAttributesResult")
                  .start("Attributes");
        for (Map.Entry<String, String> e : attrs.entrySet()) {
            xml.start("member").elem("Key", e.getKey()).elem("Value", e.getValue()).end("member");
        }
        xml.end("Attributes")
           .end("DescribeTargetGroupAttributesResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("DescribeTargetGroupAttributesResponse");
        return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
    }

    // ── Listeners ─────────────────────────────────────────────────────────────

    private Response handleCreateListener(MultivaluedMap<String, String> p, String region) {
        String lbArn = p.getFirst("LoadBalancerArn");
        String protocol = p.getFirst("Protocol");
        Integer port = parseIntOrNull(p.getFirst("Port"));
        String sslPolicy = p.getFirst("SslPolicy");
        List<String> certs = parseCertificateList(p, "Certificates");
        List<Action> defaultActions = parseActions(p, "DefaultActions");
        List<String> alpnPolicy = memberList(p, "AlpnPolicy");
        Map<String, String> tags = parseTags(p);

        Listener listener = service.createListenerRequest(region, lbArn, protocol, port, sslPolicy,
                certs, defaultActions, alpnPolicy, parseMutualAuthentication(p), tags);

        String xml = new XmlBuilder()
                .start("CreateListenerResponse", AwsNamespaces.ELB_V2)
                .start("CreateListenerResult")
                  .start("Listeners")
                    .start("member").raw(listenerXml(listener)).end("member")
                  .end("Listeners")
                .end("CreateListenerResult")
                .raw(AwsQueryResponse.responseMetadata())
                .end("CreateListenerResponse")
                .build();
        return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
    }

    private Response handleDescribeListeners(MultivaluedMap<String, String> p, String region) {
        String lbArn = p.getFirst("LoadBalancerArn");
        List<String> listenerArns = memberList(p, "ListenerArns");

        PaginatedResult<Listener> page = page(p, service.describeListeners(region, lbArn, listenerArns),
                Listener::getListenerArn);

        XmlBuilder xml = new XmlBuilder()
                .start("DescribeListenersResponse", AwsNamespaces.ELB_V2)
                .start("DescribeListenersResult")
                  .start("Listeners");
        for (Listener l : page.items()) {
            xml.start("member").raw(listenerXml(l)).end("member");
        }
        xml.end("Listeners")
           .elem("NextMarker", page.nextToken())
           .end("DescribeListenersResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("DescribeListenersResponse");
        return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
    }

    private Response handleDeleteListener(MultivaluedMap<String, String> p, String region) {
        String arn = p.getFirst("ListenerArn");
        if (!service.deleteListener(region, arn)) {
            throw ElbV2NotFound.listener(arn);
        }
        return voidResponse("DeleteListenerResponse");
    }

    private Response handleModifyListener(MultivaluedMap<String, String> p, String region) {
        String listenerArn = p.getFirst("ListenerArn");
        String protocol = p.getFirst("Protocol");
        Integer port = parseIntOrNull(p.getFirst("Port"));
        ElbV2Service.validatePort(port, "port");
        String sslPolicy = p.getFirst("SslPolicy");
        List<String> certs = parseCertificateList(p, "Certificates");
        List<Action> defaultActions = parseActions(p, "DefaultActions", false);
        ElbV2AuthenticateActions.keepExistingClientSecrets(defaultActions,
                service.requireListener(region, listenerArn).getDefaultActions());
        List<String> alpnPolicy = memberList(p, "AlpnPolicy");

        Listener listener = service.modifyListener(region, listenerArn, protocol, port, sslPolicy,
                certs.isEmpty() ? null : certs,
                defaultActions.isEmpty() ? null : defaultActions,
                alpnPolicy.isEmpty() ? null : alpnPolicy, parseMutualAuthentication(p));

        String xml = new XmlBuilder()
                .start("ModifyListenerResponse", AwsNamespaces.ELB_V2)
                .start("ModifyListenerResult")
                  .start("Listeners")
                    .start("member").raw(listenerXml(listener)).end("member")
                  .end("Listeners")
                .end("ModifyListenerResult")
                .raw(AwsQueryResponse.responseMetadata())
                .end("ModifyListenerResponse")
                .build();
        return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
    }

    private Response handleModifyListenerAttributes(MultivaluedMap<String, String> p, String region) {
        String arn = p.getFirst("ListenerArn");
        Map<String, String> attrs = AwsQueryLists.keyValues(p, "Attributes");
        service.modifyListenerAttributes(region, arn, attrs);

        XmlBuilder xml = new XmlBuilder()
                .start("ModifyListenerAttributesResponse", AwsNamespaces.ELB_V2)
                .start("ModifyListenerAttributesResult")
                  .start("Attributes");
        for (Map.Entry<String, String> e : attrs.entrySet()) {
            xml.start("member").elem("Key", e.getKey()).elem("Value", e.getValue()).end("member");
        }
        xml.end("Attributes")
           .end("ModifyListenerAttributesResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("ModifyListenerAttributesResponse");
        return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
    }

    private Response handleDescribeListenerAttributes(MultivaluedMap<String, String> p, String region) {
        String arn = p.getFirst("ListenerArn");
        Map<String, String> attrs = service.describeListenerAttributes(region, arn);

        XmlBuilder xml = new XmlBuilder()
                .start("DescribeListenerAttributesResponse", AwsNamespaces.ELB_V2)
                .start("DescribeListenerAttributesResult")
                  .start("Attributes");
        for (Map.Entry<String, String> e : attrs.entrySet()) {
            xml.start("member").elem("Key", e.getKey()).elem("Value", e.getValue()).end("member");
        }
        xml.end("Attributes")
           .end("DescribeListenerAttributesResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("DescribeListenerAttributesResponse");
        return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
    }

    // ── Rules ─────────────────────────────────────────────────────────────────

    private Response handleCreateRule(MultivaluedMap<String, String> p, String region) {
        String listenerArn = p.getFirst("ListenerArn");
        Integer priority = parseIntOrNull(p.getFirst("Priority"));
        if (priority == null) {
            throw SmithyValidationErrors.validationError(SmithyValidationErrors.notNull("priority"));
        }
        List<RuleCondition> conditions = parseConditions(p);
        List<Action> actions = parseActions(p, "Actions");
        Map<String, String> tags = parseTags(p);

        List<RuleTransform> transforms = parseTransforms(p);

        Rule rule = service.createRule(region, listenerArn, conditions, priority, actions, transforms, tags);

        String xml = new XmlBuilder()
                .start("CreateRuleResponse", AwsNamespaces.ELB_V2)
                .start("CreateRuleResult")
                  .start("Rules")
                    .start("member").raw(ruleXml(rule, region)).end("member")
                  .end("Rules")
                .end("CreateRuleResult")
                .raw(AwsQueryResponse.responseMetadata())
                .end("CreateRuleResponse")
                .build();
        return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
    }

    private Response handleDescribeRules(MultivaluedMap<String, String> p, String region) {
        String listenerArn = p.getFirst("ListenerArn");
        List<String> ruleArns = memberList(p, "RuleArns");

        PaginatedResult<Rule> page = page(p, service.describeRules(region, listenerArn, ruleArns), ElbV2Service::ruleOrderKey);

        XmlBuilder xml = new XmlBuilder()
                .start("DescribeRulesResponse", AwsNamespaces.ELB_V2)
                .start("DescribeRulesResult")
                  .start("Rules");
        for (Rule r : page.items()) {
            xml.start("member").raw(ruleXml(r, region)).end("member");
        }
        xml.end("Rules")
           .elem("NextMarker", page.nextToken())
           .end("DescribeRulesResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("DescribeRulesResponse");
        return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
    }

    private Response handleDeleteRule(MultivaluedMap<String, String> p, String region) {
        String arn = p.getFirst("RuleArn");
        service.deleteRule(region, arn);
        return voidResponse("DeleteRuleResponse");
    }

    private Response handleModifyRule(MultivaluedMap<String, String> p, String region) {
        String ruleArn = p.getFirst("RuleArn");
        List<RuleCondition> conditions = parseConditions(p);
        List<Action> actions = parseActions(p, "Actions", false);
        List<RuleTransform> transforms = parseTransforms(p);
        boolean reset = Boolean.parseBoolean(p.getFirst("ResetTransforms"));
        if (reset && !transforms.isEmpty()) {
            throw new AwsException("ValidationError",
                    "You cannot specify both 'ResetTransforms' and 'Transforms'", 400);
        }
        ElbV2AuthenticateActions.keepExistingClientSecrets(actions,
                service.requireRule(region, ruleArn).getActions());

        Rule rule = service.modifyRule(region, ruleArn,
                conditions.isEmpty() ? null : conditions,
                actions.isEmpty() ? null : actions, transforms.isEmpty() && !reset ? null : transforms);

        String xml = new XmlBuilder()
                .start("ModifyRuleResponse", AwsNamespaces.ELB_V2)
                .start("ModifyRuleResult")
                  .start("Rules")
                    .start("member").raw(ruleXml(rule, region)).end("member")
                  .end("Rules")
                .end("ModifyRuleResult")
                .raw(AwsQueryResponse.responseMetadata())
                .end("ModifyRuleResponse")
                .build();
        return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
    }

    private Response handleSetRulePriorities(MultivaluedMap<String, String> p, String region) {
        Map<String, Integer> arnToPriority = new LinkedHashMap<>();
        for (IndexedMember rule : AwsQueryLists.members(p, "RulePriorities", null)) {
            String arn = p.getFirst(rule.prefix() + ".RuleArn");
            if (arn == null) {
                continue;
            }
            String priority = p.getFirst(rule.prefix() + ".Priority");
            if (priority == null) {
                throw new AwsException("ValidationError", rule.prefix() + ".Priority is required.", 400);
            }
            arnToPriority.put(arn, parseInt(priority));
        }
        service.setRulePriorities(region, arnToPriority);

        // return the updated rules
        List<Rule> updated = service.describeRules(region, null, new ArrayList<>(arnToPriority.keySet()));

        XmlBuilder xml = new XmlBuilder()
                .start("SetRulePrioritiesResponse", AwsNamespaces.ELB_V2)
                .start("SetRulePrioritiesResult")
                  .start("Rules");
        for (Rule r : updated) {
            xml.start("member").raw(ruleXml(r, region)).end("member");
        }
        xml.end("Rules")
           .end("SetRulePrioritiesResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("SetRulePrioritiesResponse");
        return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
    }

    // ── Targets ───────────────────────────────────────────────────────────────

    private Response handleRegisterTargets(MultivaluedMap<String, String> p, String region) {
        String tgArn = p.getFirst("TargetGroupArn");
        List<TargetDescription> targets = parseTargets(p);
        service.requireAllowedTargets(region, tgArn, targets);
        service.registerTargets(region, tgArn, targets);
        return voidResponse("RegisterTargetsResponse");
    }

    private Response handleDeregisterTargets(MultivaluedMap<String, String> p, String region) {
        String tgArn = p.getFirst("TargetGroupArn");
        List<TargetDescription> targets = parseTargets(p);
        service.deregisterTargets(region, tgArn, targets);
        return voidResponse("DeregisterTargetsResponse");
    }

    private Response handleDescribeTargetHealth(MultivaluedMap<String, String> p, String region) {
        String tgArn = p.getFirst("TargetGroupArn");
        List<TargetDescription> filterTargets = parseTargets(p);

        List<TargetHealth> healthList = service.describeTargetHealth(region, tgArn, filterTargets);

        XmlBuilder xml = new XmlBuilder()
                .start("DescribeTargetHealthResponse", AwsNamespaces.ELB_V2)
                .start("DescribeTargetHealthResult")
                  .start("TargetHealthDescriptions");
        for (TargetHealth th : healthList) {
            xml.start("member");
            xml.start("Target");
            xml.elem("Id", th.getTarget().getId());
            if (th.getTarget().getPort() != null) xml.elem("Port", String.valueOf(th.getTarget().getPort()));
            if (th.getTarget().getAvailabilityZone() != null) xml.elem("AvailabilityZone", th.getTarget().getAvailabilityZone());
            xml.end("Target");
            xml.elem("HealthCheckPort", th.getHealthCheckPort());
            xml.start("TargetHealth");
            xml.elem("State", th.getState());
            if (th.getReason() != null) xml.elem("Reason", th.getReason());
            if (th.getDescription() != null) xml.elem("Description", th.getDescription());
            xml.end("TargetHealth");
            xml.end("member");
        }
        xml.end("TargetHealthDescriptions")
           .end("DescribeTargetHealthResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("DescribeTargetHealthResponse");
        return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
    }

    // ── Tags ──────────────────────────────────────────────────────────────────

    private Response handleAddTags(MultivaluedMap<String, String> p) {
        List<String> arns = memberList(p, "ResourceArns");
        Map<String, String> tags = parseTags(p);
        arns.forEach(service::requireTaggable);
        service.addTags(arns, tags);
        return voidResponse("AddTagsResponse");
    }

    private Response handleRemoveTags(MultivaluedMap<String, String> p) {
        List<String> arns = memberList(p, "ResourceArns");
        List<String> keys = memberList(p, "TagKeys");
        arns.forEach(service::requireTaggable);
        service.removeTags(arns, keys);
        return voidResponse("RemoveTagsResponse");
    }

    private Response handleDescribeTags(MultivaluedMap<String, String> p) {
        List<String> arns = memberList(p, "ResourceArns");
        arns.forEach(service::requireTaggable);
        Map<String, Map<String, String>> result = service.describeTags(arns);

        XmlBuilder xml = new XmlBuilder()
                .start("DescribeTagsResponse", AwsNamespaces.ELB_V2)
                .start("DescribeTagsResult")
                  .start("TagDescriptions");
        for (Map.Entry<String, Map<String, String>> e : result.entrySet()) {
            xml.start("member");
            xml.elem("ResourceArn", e.getKey());
            xml.start("Tags");
            for (Map.Entry<String, String> tag : e.getValue().entrySet()) {
                xml.start("member").elem("Key", tag.getKey()).elem("Value", tag.getValue()).end("member");
            }
            xml.end("Tags");
            xml.end("member");
        }
        xml.end("TagDescriptions")
           .end("DescribeTagsResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("DescribeTagsResponse");
        return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
    }

    // ── Meta ──────────────────────────────────────────────────────────────────

    private Response handleDescribeAccountLimits() {
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeAccountLimitsResponse", AwsNamespaces.ELB_V2)
                .start("DescribeAccountLimitsResult")
                  .start("Limits");
        for (Map.Entry<String, String> e : ACCOUNT_LIMITS.entrySet()) {
            xml.start("member").elem("Name", e.getKey()).elem("Max", e.getValue()).end("member");
        }
        xml.end("Limits")
           .end("DescribeAccountLimitsResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("DescribeAccountLimitsResponse");
        return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
    }

    private Response handleDescribeSSLPolicies(MultivaluedMap<String, String> p) {
        PaginatedResult<ElbV2SslPolicies.SslPolicy> page = page(p,
                ElbV2SslPolicies.find(memberList(p, "Names"), p.getFirst("LoadBalancerType")),
                ElbV2SslPolicies.SslPolicy::place);

        XmlBuilder xml = new XmlBuilder()
                .start("DescribeSSLPoliciesResponse", AwsNamespaces.ELB_V2)
                .start("DescribeSSLPoliciesResult")
                  .start("SslPolicies");
        for (ElbV2SslPolicies.SslPolicy policy : page.items()) {
            xml.start("member")
               .elem("Name", policy.name());
            appendValues(xml, "SslProtocols", policy.protocols());
            xml.start("Ciphers");
            for (int i = 0; i < policy.ciphers().size(); i++) {
                xml.start("member")
                   .elem("Name", policy.ciphers().get(i))
                   .elem("Priority", String.valueOf(i + 1))
                   .end("member");
            }
            xml.end("Ciphers");
            appendValues(xml, "SupportedLoadBalancerTypes", ElbV2SslPolicies.LOAD_BALANCER_TYPES);
            xml.end("member");
        }
        xml.end("SslPolicies")
           .elem("NextMarker", page.nextToken())
           .end("DescribeSSLPoliciesResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("DescribeSSLPoliciesResponse");
        return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
    }

    // ── Listener Certificates ─────────────────────────────────────────────────

    private Response handleAddListenerCertificates(MultivaluedMap<String, String> p, String region) {
        String listenerArn = p.getFirst("ListenerArn");
        List<String> certs = oneCertificate(p);
        List<String> certificateList = service.addListenerCertificates(region, listenerArn, certs);

        XmlBuilder xml = new XmlBuilder()
                .start("AddListenerCertificatesResponse", AwsNamespaces.ELB_V2)
                .start("AddListenerCertificatesResult")
                  .start("Certificates");
        for (String c : certificateList) {
            xml.start("member").elem("CertificateArn", c).end("member");
        }
        xml.end("Certificates")
           .end("AddListenerCertificatesResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("AddListenerCertificatesResponse");
        return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
    }

    /** The certificate to add or to remove, one in each call. */
    private static List<String> oneCertificate(MultivaluedMap<String, String> p) {
        List<String> certificates = parseCertificateList(p, "Certificates");
        if (certificates.size() > 1) {
            throw new AwsException("ValidationError", ElbV2Service.tooManyCertificates(certificates), 400);
        }
        return certificates;
    }

    private Response handleRemoveListenerCertificates(MultivaluedMap<String, String> p, String region) {
        String listenerArn = p.getFirst("ListenerArn");
        List<String> certs = oneCertificate(p);
        service.removeListenerCertificates(region, listenerArn, certs);
        return voidResponse("RemoveListenerCertificatesResponse");
    }

    private Response handleDescribeListenerCertificates(MultivaluedMap<String, String> p, String region) {
        String listenerArn = p.getFirst("ListenerArn");
        List<ElbV2Service.ListenerCertificate> certs =
                service.describeListenerCertificates(region, listenerArn);

        XmlBuilder xml = new XmlBuilder()
                .start("DescribeListenerCertificatesResponse", AwsNamespaces.ELB_V2)
                .start("DescribeListenerCertificatesResult");
        if (!certs.isEmpty()) {
            xml.start("Certificates");
            for (ElbV2Service.ListenerCertificate certificate : certs) {
                xml.start("member")
                     .elem("CertificateArn", certificate.certificateArn())
                     .elem("IsDefault", String.valueOf(certificate.isDefault()))
                   .end("member");
            }
            xml.end("Certificates");
        }
        xml.end("DescribeListenerCertificatesResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("DescribeListenerCertificatesResponse");
        return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
    }

    // ── XML builders ─────────────────────────────────────────────────────────

    private String loadBalancerXml(LoadBalancer lb) {
        XmlBuilder xml = new XmlBuilder();
        xml.elem("LoadBalancerArn", lb.getLoadBalancerArn());
        xml.elem("DNSName", lb.getDnsName());
        xml.elem("CanonicalHostedZoneId", lb.getCanonicalHostedZoneId());
        if (lb.getCreatedTime() != null) {
            xml.elem("CreatedTime", ISO_FMT.format(lb.getCreatedTime()));
        }
        xml.elem("LoadBalancerName", lb.getLoadBalancerName());
        xml.elem("Scheme", lb.getScheme());
        xml.elem("VpcId", safe(lb.getVpcId()));
        xml.start("State").elem("Code", safe(lb.getState())).end("State");
        xml.elem("Type", safe(lb.getType()));
        xml.raw(availabilityZonesXml(lb));
        xml.start("SecurityGroups");
        for (String sg : lb.getSecurityGroups()) {
            xml.start("member").raw(sg).end("member");
        }
        xml.end("SecurityGroups");
        xml.elem("IpAddressType", safe(lb.getIpAddressType()));
        String onPrivateLink = ElbV2Service.inboundRulesOnPrivateLink(lb);
        if (onPrivateLink != null) {
            xml.elem(PRIVATE_LINK_RULES, onPrivateLink);
        }
        if (lb.getEnablePrefixForIpv6SourceNat() != null) {
            xml.elem("EnablePrefixForIpv6SourceNat", lb.getEnablePrefixForIpv6SourceNat());
        }
        return xml.raw(ipamPoolsXml(lb.getIpv4IpamPoolId())).build();
    }

    private String targetGroupXml(TargetGroup tg) {
        XmlBuilder xml = new XmlBuilder();
        xml.elem("TargetGroupArn", tg.getTargetGroupArn());
        xml.elem("TargetGroupName", tg.getTargetGroupName());
        xml.elem("Protocol", safe(tg.getProtocol()));
        if (ElbV2Service.isHttpProtocol(tg.getProtocol())) {
            xml.elem("ProtocolVersion", safe(tg.getProtocolVersion()));
        }
        if (tg.getPort() != null) xml.elem("Port", String.valueOf(tg.getPort()));
        xml.elem("VpcId", safe(tg.getVpcId()));
        xml.elem("HealthCheckProtocol", safe(tg.getHealthCheckProtocol()));
        xml.elem("HealthCheckPort", safe(tg.getHealthCheckPort()));
        xml.elem("HealthCheckEnabled", String.valueOf(tg.getHealthCheckEnabled() != null ? tg.getHealthCheckEnabled() : true));
        if (tg.getHealthCheckIntervalSeconds() != null) xml.elem("HealthCheckIntervalSeconds", String.valueOf(tg.getHealthCheckIntervalSeconds()));
        if (tg.getHealthCheckTimeoutSeconds() != null) xml.elem("HealthCheckTimeoutSeconds", String.valueOf(tg.getHealthCheckTimeoutSeconds()));
        if (tg.getHealthyThresholdCount() != null) xml.elem("HealthyThresholdCount", String.valueOf(tg.getHealthyThresholdCount()));
        if (tg.getUnhealthyThresholdCount() != null) xml.elem("UnhealthyThresholdCount", String.valueOf(tg.getUnhealthyThresholdCount()));
        if (ElbV2Service.isHttpProtocol(tg.getHealthCheckProtocol())) {
            xml.elem("HealthCheckPath", safe(tg.getHealthCheckPath()));
            xml.start("Matcher");
            if (ElbV2ProtocolVersions.servesGrpc(tg)) {
                xml.elem("GrpcCode", ElbV2Service.effectiveGrpcMatcher(tg));
            } else {
                xml.elem("HttpCode", safe(tg.getMatcher()));
            }
            xml.end("Matcher");
        }
        xml.start("LoadBalancerArns");
        for (String lbArn : tg.getLoadBalancerArns()) {
            xml.start("member").raw(lbArn).end("member");
        }
        xml.end("LoadBalancerArns");
        xml.elem("TargetType", safe(tg.getTargetType()));
        xml.elem("IpAddressType", safe(tg.getIpAddressType()));
        if (tg.getTargetControlPort() != null) {
            xml.elem("TargetControlPort", String.valueOf(tg.getTargetControlPort()));
        }
        return xml.build();
    }

    private String listenerXml(Listener l) {
        XmlBuilder xml = new XmlBuilder();
        xml.elem("ListenerArn", l.getListenerArn());
        xml.elem("LoadBalancerArn", l.getLoadBalancerArn());
        if (l.getPort() != null) xml.elem("Port", String.valueOf(l.getPort()));
        xml.elem("Protocol", safe(l.getProtocol()));
        xml.elem("SslPolicy", l.getSslPolicy());
        appendCertificates(xml, l.getDefaultCertificate() == null ? List.of()
                : List.of(l.getDefaultCertificate()));
        xml.start("DefaultActions");
        for (Action a : l.getDefaultActions()) {
            xml.start("member").raw(actionXml(a, "GENEVE".equals(l.getProtocol()))).end("member");
        }
        xml.end("DefaultActions");
        xml.start("AlpnPolicy");
        for (String ap : l.getAlpnPolicy()) {
            xml.start("member").raw(ap).end("member");
        }
        xml.end("AlpnPolicy");
        appendMutualAuthentication(xml, l);
        return xml.build();
    }

    /** A listener with a certificate has a mode, {@code off} where it was given none; another one has nothing of it. */
    /** The request's {@code MutualAuthentication}, null for a request with none. */
    private static MutualAuthentication parseMutualAuthentication(MultivaluedMap<String, String> p) {
        String prefix = "MutualAuthentication.";
        if (p.keySet().stream().noneMatch(name -> name.startsWith(prefix))) {
            return null;
        }
        List<ClientCertificateIdentityFilter> filters = new ArrayList<>();
        for (IndexedMember member : AwsQueryLists.members(p, prefix + "ClientCertificateIdentityFilters", null)) {
            String filter = member.prefix() + ".";
            filters.add(new ClientCertificateIdentityFilter(p.getFirst(filter + "Field"), p.getFirst(filter + "Action"),
                    p.getFirst(filter + "MatchType"), p.getFirst(filter + "Value")));
        }
        return new MutualAuthentication(p.getFirst(prefix + "Mode"), p.getFirst(prefix + "TrustStoreArn"),
                parseBoolOrNull(p.getFirst(prefix + "IgnoreClientCertificateExpiry")),
                p.getFirst(prefix + "AdvertiseTrustStoreCaNames"), filters);
    }

    private static void appendMutualAuthentication(XmlBuilder xml, Listener listener) {
        MutualAuthentication settings = listener.getMutualAuthentication();
        if (settings == null) {
            if (!ElbV2Service.servesCertificates(listener.getProtocol())) {
                return;
            }
            settings = MutualAuthentication.of(MutualAuthentication.OFF);
        }
        xml.start("MutualAuthentication").elem("Mode", settings.mode()).elem("TrustStoreArn", settings.trustStoreArn());
        if (settings.ignoreClientCertificateExpiry() != null) {
            xml.elem("IgnoreClientCertificateExpiry", String.valueOf(settings.ignoreClientCertificateExpiry()));
        }
        xml.elem("AdvertiseTrustStoreCaNames", settings.advertiseTrustStoreCaNames());
        if (settings.clientCertificateIdentityFilters() != null) {
            xml.start("ClientCertificateIdentityFilters");
            for (ClientCertificateIdentityFilter filter : settings.clientCertificateIdentityFilters()) {
                xml.start("member").elem("Field", filter.field()).elem("Action", filter.action())
                        .elem("MatchType", filter.matchType()).elem("Value", filter.value()).end("member");
            }
            xml.end("ClientCertificateIdentityFilters");
        }
        xml.end("MutualAuthentication");
    }

    /** The {@code Certificates} a listener carries, which is its default certificate alone. */
    private static void appendCertificates(XmlBuilder xml, List<String> certificates) {
        if (!certificates.isEmpty()) {
            xml.start("Certificates");
            for (String certificate : certificates) {
                xml.start("member").elem("CertificateArn", certificate).end("member");
            }
            xml.end("Certificates");
        }
    }

    private String ruleXml(Rule r, String region) {
        XmlBuilder xml = new XmlBuilder();
        Listener listener = service.getListener(region, r.getListenerArn());
        boolean gatewayListener = listener != null && "GENEVE".equals(listener.getProtocol());
        xml.elem("RuleArn", r.getRuleArn());
        xml.elem("Priority", r.getPriority());
        xml.start("Conditions");
        for (RuleCondition c : r.getConditions()) {
            xml.start("member").raw(conditionXml(c)).end("member");
        }
        xml.end("Conditions");
        xml.start("Actions");
        for (Action a : r.getActions()) {
            xml.start("member").raw(actionXml(a, gatewayListener)).end("member");
        }
        xml.end("Actions");
        xml.elem("IsDefault", String.valueOf(r.isDefault()));
        appendTransforms(xml, r.getTransforms());
        return xml.build();
    }

    private static void appendTransforms(XmlBuilder xml, List<RuleTransform> transforms) {
        if (transforms.isEmpty()) {
            return;
        }
        xml.start("Transforms");
        for (RuleTransform transform : transforms) {
            String config = RuleTransform.URL.equals(transform.type()) ? "UrlRewriteConfig" : "HostHeaderRewriteConfig";
            xml.start("member").elem("Type", transform.type()).start(config).start("Rewrites");
            for (RuleTransform.Rewrite rewrite : transform.rewrites()) {
                xml.start("member").elem("Regex", rewrite.regex()).elem("Replace", rewrite.replace()).end("member");
            }
            xml.end("Rewrites").end(config).end("member");
        }
        xml.end("Transforms");
    }

    private String actionXml(Action a, boolean gatewayListener) {
        XmlBuilder xml = new XmlBuilder();
        xml.elem("Type", safe(a.getType()));
        if (a.getOrder() != null) xml.elem("Order", String.valueOf(a.getOrder()));
        String targetGroup = a.getTargetGroupArn() == null && a.getTargetGroups().size() == 1
                ? a.getTargetGroups().getFirst().getTargetGroupArn() : a.getTargetGroupArn();
        if (targetGroup != null) xml.elem("TargetGroupArn", targetGroup);
        boolean shortFormForward = "forward".equals(a.getType())
                && a.getTargetGroupArn() != null && a.getTargetGroups().isEmpty();
        if (!a.getTargetGroups().isEmpty() || "forward".equals(a.getType())) {
            xml.start("ForwardConfig");
            xml.start("TargetGroups");
            if (shortFormForward) {
                xml.start("member").elem("TargetGroupArn", a.getTargetGroupArn());
                if (!gatewayListener) xml.elem("Weight", "1");
                xml.end("member");
            }
            for (Action.TargetGroupTuple t : a.getTargetGroups()) {
                xml.start("member");
                xml.elem("TargetGroupArn", safe(t.getTargetGroupArn()));
                if (t.getWeight() != null || !gatewayListener) {
                    xml.elem("Weight", String.valueOf(Objects.requireNonNullElse(t.getWeight(), 1)));
                }
                xml.end("member");
            }
            xml.end("TargetGroups");
            if (a.getStickinessEnabled() != null || !gatewayListener) {
                xml.start("TargetGroupStickinessConfig")
                   .elem("Enabled", String.valueOf(Boolean.TRUE.equals(a.getStickinessEnabled())));
                if (a.getStickinessDurationSeconds() != null) {
                    xml.elem("DurationSeconds", String.valueOf(a.getStickinessDurationSeconds()));
                }
                xml.end("TargetGroupStickinessConfig");
            }
            xml.end("ForwardConfig");
        }
        if ("redirect".equals(a.getType())) {
            xml.start("RedirectConfig");
            xml.elem("Protocol", Objects.requireNonNullElse(a.getRedirectProtocol(), "#{protocol}"));
            xml.elem("Port", Objects.requireNonNullElse(a.getRedirectPort(), "#{port}"));
            xml.elem("Host", Objects.requireNonNullElse(a.getRedirectHost(), "#{host}"));
            xml.elem("Path", Objects.requireNonNullElse(a.getRedirectPath(), "/#{path}"));
            xml.elem("Query", Objects.requireNonNullElse(a.getRedirectQuery(), "#{query}"));
            xml.elem("StatusCode", safe(a.getRedirectStatusCode()));
            xml.end("RedirectConfig");
        }
        if ("fixed-response".equals(a.getType())) {
            xml.start("FixedResponseConfig");
            xml.elem("StatusCode", safe(a.getFixedResponseStatusCode()));
            xml.elem("ContentType", Objects.requireNonNullElse(a.getFixedResponseContentType(), "text/plain"));
            if (a.getFixedResponseMessageBody() != null) xml.elem("MessageBody", a.getFixedResponseMessageBody());
            xml.end("FixedResponseConfig");
        }
        if ("authenticate-oidc".equals(a.getType())) {
            xml.start("AuthenticateOidcConfig");
            xml.elem("Issuer", safe(a.getOidcIssuer()));
            xml.elem("AuthorizationEndpoint", safe(a.getOidcAuthorizationEndpoint()));
            xml.elem("TokenEndpoint", safe(a.getOidcTokenEndpoint()));
            xml.elem("UserInfoEndpoint", safe(a.getOidcUserInfoEndpoint()));
            xml.elem("ClientId", safe(a.getOidcClientId()));
            // ClientSecret is deliberately absent. Real AWS never returns it, so a client that
            // read it back here would compare it against a value AWS would not have sent.
            if (a.getOidcSessionCookieName() != null) {
                xml.elem("SessionCookieName", a.getOidcSessionCookieName());
            }
            if (a.getOidcScope() != null) xml.elem("Scope", a.getOidcScope());
            if (a.getOidcSessionTimeout() != null) {
                xml.elem("SessionTimeout", String.valueOf(a.getOidcSessionTimeout()));
            }
            if (a.getOidcOnUnauthenticatedRequest() != null) {
                xml.elem("OnUnauthenticatedRequest", a.getOidcOnUnauthenticatedRequest());
            }
            xml.raw(authExtraParamsXml(a.getOidcAuthenticationRequestExtraParams()));
            xml.end("AuthenticateOidcConfig");
        }
        if ("authenticate-cognito".equals(a.getType())) {
            xml.start("AuthenticateCognitoConfig");
            xml.elem("UserPoolArn", safe(a.getCognitoUserPoolArn()));
            xml.elem("UserPoolClientId", safe(a.getCognitoUserPoolClientId()));
            xml.elem("UserPoolDomain", safe(a.getCognitoUserPoolDomain()));
            if (a.getCognitoSessionCookieName() != null) {
                xml.elem("SessionCookieName", a.getCognitoSessionCookieName());
            }
            if (a.getCognitoScope() != null) xml.elem("Scope", a.getCognitoScope());
            if (a.getCognitoSessionTimeout() != null) {
                xml.elem("SessionTimeout", String.valueOf(a.getCognitoSessionTimeout()));
            }
            if (a.getCognitoOnUnauthenticatedRequest() != null) {
                xml.elem("OnUnauthenticatedRequest", a.getCognitoOnUnauthenticatedRequest());
            }
            xml.raw(authExtraParamsXml(a.getCognitoAuthenticationRequestExtraParams()));
            xml.end("AuthenticateCognitoConfig");
        }
        return xml.build();
    }

    private String authExtraParamsXml(Map<String, String> params) {
        if (params == null || params.isEmpty()) {
            return "";
        }
        XmlBuilder xml = new XmlBuilder().start("AuthenticationRequestExtraParams");
        params.forEach((k, v) -> xml.start("entry").elem("key", k).elem("value", safe(v)).end("entry"));
        return xml.end("AuthenticationRequestExtraParams").build();
    }

    private String conditionXml(RuleCondition c) {
        XmlBuilder xml = new XmlBuilder();
        xml.elem("Field", safe(c.getField()));
        xml.start("Values");
        for (String v : c.getValues()) xml.elem("member", v);
        xml.end("Values");
        if (!c.getHostHeaderValues().isEmpty() || !c.getHostHeaderRegexValues().isEmpty()) {
            xml.start("HostHeaderConfig");
            appendValues(xml, "Values", c.getHostHeaderValues());
            appendValues(xml, "RegexValues", c.getHostHeaderRegexValues());
            xml.end("HostHeaderConfig");
        }
        if (!c.getPathPatternValues().isEmpty() || !c.getPathPatternRegexValues().isEmpty()) {
            xml.start("PathPatternConfig");
            appendValues(xml, "Values", c.getPathPatternValues());
            appendValues(xml, "RegexValues", c.getPathPatternRegexValues());
            xml.end("PathPatternConfig");
        }
        if (c.getHttpHeaderName() != null) {
            xml.start("HttpHeaderConfig").elem("HttpHeaderName", c.getHttpHeaderName());
            appendValues(xml, "Values", c.getHttpHeaderValues());
            appendValues(xml, "RegexValues", c.getHttpHeaderRegexValues());
            xml.end("HttpHeaderConfig");
        }
        if (!c.getHttpMethodValues().isEmpty()) {
            xml.start("HttpRequestMethodConfig").start("Values");
            for (String v : c.getHttpMethodValues()) xml.elem("member", v);
            xml.end("Values").end("HttpRequestMethodConfig");
        }
        if (!c.getSourceIpValues().isEmpty()) {
            xml.start("SourceIpConfig").start("Values");
            for (String v : c.getSourceIpValues()) xml.elem("member", v);
            xml.end("Values").end("SourceIpConfig");
        }
        if (!c.getQueryStringValues().isEmpty()) {
            xml.start("QueryStringConfig").start("Values");
            for (RuleCondition.QueryStringPair kv : c.getQueryStringValues()) {
                xml.start("member");
                if (kv.getKey() != null) xml.elem("Key", kv.getKey());
                xml.elem("Value", safe(kv.getValue()));
                xml.end("member");
            }
            xml.end("Values").end("QueryStringConfig");
        }
        return xml.build();
    }

    private static void appendValues(XmlBuilder xml, String name, List<String> values) {
        if (values.isEmpty()) {
            return;
        }
        xml.start(name);
        values.forEach(value -> xml.elem("member", value));
        xml.end(name);
    }

    // ── Parsing helpers ───────────────────────────────────────────────────────

    static <T> PaginatedResult<T> page(MultivaluedMap<String, String> p, List<T> all,
                                       Function<T, String> keyOf) {
        String raw = p.getFirst("PageSize");
        Integer pageSize = null;
        if (raw != null) {
            try {
                pageSize = Integer.valueOf(raw);
            } catch (NumberFormatException e) {
                throw new AwsException("ValidationError", "PageSize must be an integer.", 400);
            }
            ElbV2Service.validateMemberRange(pageSize, "pageSize", 1, MAX_PAGE_SIZE);
        }
        return Pagination.paginate(all, keyOf, pageSize == null ? Integer.MAX_VALUE : pageSize, p.getFirst("Marker"),
                "elbv2", marker -> new AwsException("ValidationError", "Invalid Marker Id: " + marker, 400));
    }

    /** The values of a list of the request: every one it numbers, past a gap, as IAM reads the list. */
    private static List<String> memberList(MultivaluedMap<String, String> p, String list) {
        return AwsQueryLists.sentValues(p, list, null);
    }

    /** As {@link #memberList(MultivaluedMap, String)}, a list nested in a member whose own keys are {@code keys}. */
    private static List<String> memberList(MultivaluedMap<String, String> p, List<String> keys, String list) {
        return AwsQueryLists.sentValues(p, keys, list, null);
    }

    private static String availabilityZonesXml(LoadBalancer lb) {
        XmlBuilder xml = new XmlBuilder().start("AvailabilityZones");
        for (AvailabilityZone az : lb.getAvailabilityZones()) {
            xml.start("member")
                    .elem("SubnetId", safe(az.getSubnetId()))
                    .elem("ZoneName", safe(az.getZoneName()));
            // An address of a type the load balancer no longer has is not one of its addresses.
            String ipv6 = "dualstack".equals(lb.getIpAddressType()) ? az.getIpv6Address() : null;
            if (az.getAllocationId() != null || az.getPrivateIpv4Address() != null || ipv6 != null) {
                xml.start("LoadBalancerAddresses").start("member")
                        .elem("IpAddress", az.getIpAddress())
                        .elem("AllocationId", az.getAllocationId())
                        .elem("PrivateIPv4Address", az.getPrivateIpv4Address())
                        .elem("IPv6Address", ipv6)
                        .end("member").end("LoadBalancerAddresses");
            }
            xml.end("member");
        }
        return xml.end("AvailabilityZones").build();
    }

    /** The addresses each mapping gives its subnet, without the mappings that name a subnet alone. */
    private static Map<String, SubnetAddresses> subnetMappingAddresses(MultivaluedMap<String, String> p) {
        Map<String, SubnetAddresses> result = new LinkedHashMap<>();
        for (IndexedMember mapping : AwsQueryLists.members(p, "SubnetMappings", null)) {
            SubnetAddresses addresses = new SubnetAddresses(p.getFirst(mapping.prefix() + ".AllocationId"),
                    p.getFirst(mapping.prefix() + ".PrivateIPv4Address"),
                    p.getFirst(mapping.prefix() + ".IPv6Address"));
            if (!addresses.isEmpty()) {
                result.put(p.getFirst(mapping.prefix() + ".SubnetId"), addresses);
            }
        }
        return result;
    }

    private static List<String> subnetMappingSubnetIds(MultivaluedMap<String, String> p) {
        List<String> result = new ArrayList<>();
        for (IndexedMember mapping : AwsQueryLists.members(p, "SubnetMappings", null)) {
            String subnetId = p.getFirst(mapping.prefix() + ".SubnetId");
            if (subnetId == null) {
                throw new AwsException("ValidationError",
                        "You must specify a subnet ID for each subnet mapping.", 400);
            }
            result.add(subnetId);
        }
        return result;
    }

    private static Map<String, String> parseTags(MultivaluedMap<String, String> p) {
        AwsQueryLists.requireField(p, "Tags", "Key");
        return AwsQueryLists.keyValues(p, "Tags");
    }

    private static List<String> parseCertificateList(MultivaluedMap<String, String> p, String list) {
        return AwsQueryLists.members(p, list, null).stream()
                .map(certificate -> p.getFirst(certificate.prefix() + ".CertificateArn"))
                .filter(Objects::nonNull)
                .toList();
    }

    private List<Action> parseActions(MultivaluedMap<String, String> p, String prefix) {
        return parseActions(p, prefix, true);
    }

    /**
     * @param creating true for CreateListener and CreateRule, false for the two modify operations.
     *     AuthenticateOidcActionConfig.ClientSecret is required on a create and may be omitted on a
     *     modify only when UseExistingClientSecret is true, so the two paths cannot share one rule.
     */
    private List<Action> parseActions(MultivaluedMap<String, String> p, String prefix,
                                      boolean creating) {
        AwsQueryLists.requireField(p, prefix, "Type");
        List<Action> result = new ArrayList<>();
        for (Map.Entry<String, List<String>> member : AwsQueryLists.keysByMember(p.keySet(), prefix).entrySet()) {
            String action = member.getKey();
            String type = p.getFirst(action + ".Type");
            Action a = new Action();
            a.setType(type);
            String orderStr = p.getFirst(action + ".Order");
            if (orderStr != null) a.setOrder(parseInt(orderStr));

            switch (type) {
                case "forward" -> {
                    String tgArn = p.getFirst(action + ".TargetGroupArn");
                    a.setTargetGroupArn(tgArn);
                    // weighted forward via ForwardConfig
                    List<Action.TargetGroupTuple> tuples = new ArrayList<>();
                    String targetGroups = action + ".ForwardConfig.TargetGroups";
                    for (IndexedMember group : AwsQueryLists.members(member.getValue(), targetGroups, null)) {
                        String weightedArn = p.getFirst(group.prefix() + ".TargetGroupArn");
                        if (weightedArn == null) {
                            continue;
                        }
                        Action.TargetGroupTuple t = new Action.TargetGroupTuple();
                        t.setTargetGroupArn(weightedArn);
                        String weight = p.getFirst(group.prefix() + ".Weight");
                        if (weight != null) {
                            t.setWeight(parseInt(weight));
                        }
                        tuples.add(t);
                    }
                    a.setTargetGroups(tuples);
                    String stickiness = action + ".ForwardConfig.TargetGroupStickinessConfig";
                    String stickyEnabled = p.getFirst(stickiness + ".Enabled");
                    if (stickyEnabled != null) a.setStickinessEnabled(Boolean.parseBoolean(stickyEnabled));
                    String stickyDuration = p.getFirst(stickiness + ".DurationSeconds");
                    if (stickyDuration != null) a.setStickinessDurationSeconds(parseInt(stickyDuration));
                }
                case "redirect" -> {
                    a.setRedirectProtocol(p.getFirst(action + ".RedirectConfig.Protocol"));
                    a.setRedirectPort(p.getFirst(action + ".RedirectConfig.Port"));
                    a.setRedirectHost(p.getFirst(action + ".RedirectConfig.Host"));
                    a.setRedirectPath(p.getFirst(action + ".RedirectConfig.Path"));
                    a.setRedirectQuery(p.getFirst(action + ".RedirectConfig.Query"));
                    a.setRedirectStatusCode(p.getFirst(action + ".RedirectConfig.StatusCode"));
                }
                case "fixed-response" -> {
                    a.setFixedResponseStatusCode(p.getFirst(action + ".FixedResponseConfig.StatusCode"));
                    a.setFixedResponseContentType(p.getFirst(action + ".FixedResponseConfig.ContentType"));
                    a.setFixedResponseMessageBody(p.getFirst(action + ".FixedResponseConfig.MessageBody"));
                }
                case ElbV2AuthenticateActions.OIDC -> {
                    String base = action + ".AuthenticateOidcConfig.";
                    ElbV2AuthenticateActions.setOidc(a, name -> p.getFirst(base + name),
                            parseAuthExtraParams(p, base), creating);
                }
                case ElbV2AuthenticateActions.COGNITO -> {
                    String base = action + ".AuthenticateCognitoConfig.";
                    ElbV2AuthenticateActions.setCognito(a, name -> p.getFirst(base + name),
                            parseAuthExtraParams(p, base));
                }
            }
            result.add(a);
        }
        return result;
    }

    // AuthenticationRequestExtraParams is a map on the wire, so it arrives as
    // <base>.AuthenticationRequestExtraParams.entry.N.key / .value.
    private Map<String, String> parseAuthExtraParams(MultivaluedMap<String, String> p, String base) {
        Map<String, String> params = new LinkedHashMap<>();
        int n = 1;
        while (true) {
            String key = p.getFirst(base + "AuthenticationRequestExtraParams.entry." + n + ".key");
            if (key == null) {
                break;
            }
            params.put(key, safe(p.getFirst(base + "AuthenticationRequestExtraParams.entry." + n + ".value")));
            n++;
        }
        return params;
    }

    private List<RuleCondition> parseConditions(MultivaluedMap<String, String> p) {
        List<RuleCondition> result = new ArrayList<>();
        for (Map.Entry<String, List<String>> member : AwsQueryLists.keysByMember(p.keySet(), "Conditions").entrySet()) {
            String condition = member.getKey();
            List<String> keys = member.getValue();
            RuleCondition c = new RuleCondition();
            c.setField(p.getFirst(condition + ".Field"));

            // legacy flat values
            List<String> legacyValues = memberList(p, keys, condition + ".Values");
            c.setValues(legacyValues);
            List<String> regexValues = memberList(p, keys, condition + ".RegexValues");
            c.setPathPatternRegexValues(memberList(p, keys, condition + ".PathPatternConfig.RegexValues"));
            c.setHostHeaderRegexValues(memberList(p, keys, condition + ".HostHeaderConfig.RegexValues"));
            c.setHttpHeaderRegexValues(memberList(p, keys, condition + ".HttpHeaderConfig.RegexValues"));
            PathPatternRegexValues.useShortForm(c, regexValues);

            switch (c.getField()) {
                case "host-header" -> {
                    List<String> vals = memberList(p, keys, condition + ".HostHeaderConfig.Values");
                    c.setHostHeaderValues(vals.isEmpty() ? legacyValues : vals);
                }
                case "path-pattern" -> {
                    List<String> vals = memberList(p, keys, condition + ".PathPatternConfig.Values");
                    c.setPathPatternValues(vals.isEmpty() ? legacyValues : vals);
                }
                case "http-header" -> {
                    c.setHttpHeaderName(p.getFirst(condition + ".HttpHeaderConfig.HttpHeaderName"));
                    c.setHttpHeaderValues(memberList(p, keys, condition + ".HttpHeaderConfig.Values"));
                }
                case "http-request-method" ->
                        c.setHttpMethodValues(memberList(p, keys, condition + ".HttpRequestMethodConfig.Values"));
                case "source-ip" -> c.setSourceIpValues(memberList(p, keys, condition + ".SourceIpConfig.Values"));
                case "query-string" -> {
                    List<RuleCondition.QueryStringPair> pairs = new ArrayList<>();
                    String values = condition + ".QueryStringConfig.Values";
                    for (IndexedMember value : AwsQueryLists.members(keys, values, null)) {
                        String qKey = p.getFirst(value.prefix() + ".Key");
                        String qVal = p.getFirst(value.prefix() + ".Value");
                        if (qKey == null && qVal == null) {
                            continue;
                        }
                        RuleCondition.QueryStringPair pair = new RuleCondition.QueryStringPair();
                        pair.setKey(qKey);
                        pair.setValue(qVal);
                        pairs.add(pair);
                    }
                    c.setQueryStringValues(pairs);
                }
                // The service refuses the condition.
                case null, default -> { }
            }
            result.add(c);
        }
        PathPatternRegexValues.validateConditions(result);
        return result;
    }

    private static List<RuleTransform> parseTransforms(MultivaluedMap<String, String> p) {
        AwsQueryLists.requireField(p, "Transforms", "Type");
        List<RuleTransform> result = new ArrayList<>();
        for (IndexedMember transform : AwsQueryLists.members(p, "Transforms", null)) {
            result.add(ElbV2RuleTransforms.of(p.getFirst(transform.prefix() + ".Type"),
                    parseRewrites(p, transform.prefix() + ".HostHeaderRewriteConfig"),
                    parseRewrites(p, transform.prefix() + ".UrlRewriteConfig")));
        }
        return result;
    }

    /** The rewrites of the transform configuration {@code config}, or null when the request does not have it. */
    private static List<RuleTransform.Rewrite> parseRewrites(MultivaluedMap<String, String> p, String config) {
        if (p.keySet().stream().noneMatch(key -> key.startsWith(config))) {
            return null;
        }
        List<RuleTransform.Rewrite> rewrites = new ArrayList<>();
        for (IndexedMember rewrite : AwsQueryLists.members(p, config + ".Rewrites", null)) {
            rewrites.add(new RuleTransform.Rewrite(p.getFirst(rewrite.prefix() + ".Regex"),
                    p.getFirst(rewrite.prefix() + ".Replace")));
        }
        return rewrites;
    }

    private List<TargetDescription> parseTargets(MultivaluedMap<String, String> p) {
        AwsQueryLists.requireField(p, "Targets", "Id");
        List<TargetDescription> result = new ArrayList<>();
        for (IndexedMember target : AwsQueryLists.members(p, "Targets", null)) {
            TargetDescription t = new TargetDescription();
            t.setId(p.getFirst(target.prefix() + ".Id"));
            String port = p.getFirst(target.prefix() + ".Port");
            if (port != null) {
                t.setPort(parseInt(port));
            }
            t.setAvailabilityZone(p.getFirst(target.prefix() + ".AvailabilityZone"));
            result.add(t);
        }
        return result;
    }

    // ── Misc helpers ─────────────────────────────────────────────────────────

    private Response voidResponse(String responseName) {
        String actionName = responseName.substring(0, responseName.length() - "Response".length());
        String resultName = actionName + "Result";
        String xml = new XmlBuilder()
                .start(responseName, AwsNamespaces.ELB_V2)
                .start(resultName)
                .end(resultName)
                .raw(AwsQueryResponse.responseMetadata())
                .end(responseName)
                .build();
        return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
    }

    private Response xmlError(String code, String message, int status) {
        String xml = new XmlBuilder()
                .start("ErrorResponse")
                  .start("Error")
                    .elem("Type", "Sender")
                    .elem("Code", code)
                    .elem("Message", message)
                  .end("Error")
                  .elem("RequestId", AwsRequestIds.current())
                .end("ErrorResponse")
                .build();
        return Response.status(status).entity(xml).type(MediaType.APPLICATION_XML).build();
    }

    private static String safe(String s) { return s != null ? s : ""; }

    private static Integer parseIntOrNull(String s) {
        if (s == null || s.isEmpty()) return null;
        return parseInt(s);
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError", "'" + s + "' is not a valid integer.", 400);
        }
    }

    private static Boolean parseBoolOrNull(String s) {
        if (s == null || s.isEmpty()) return null;
        return Boolean.parseBoolean(s);
    }

    private static LoadBalancer shallowCopy(LoadBalancer lb) {
        LoadBalancer copy = new LoadBalancer();
        copy.setLoadBalancerArn(lb.getLoadBalancerArn());
        copy.setDnsName(lb.getDnsName());
        copy.setCanonicalHostedZoneId(lb.getCanonicalHostedZoneId());
        copy.setCreatedTime(lb.getCreatedTime());
        copy.setLoadBalancerName(lb.getLoadBalancerName());
        copy.setScheme(lb.getScheme());
        copy.setVpcId(lb.getVpcId());
        copy.setState(lb.getState());
        copy.setType(lb.getType());
        copy.setAvailabilityZones(new ArrayList<>(lb.getAvailabilityZones()));
        copy.setSecurityGroups(new ArrayList<>(lb.getSecurityGroups()));
        copy.setIpAddressType(lb.getIpAddressType());
        copy.setEnablePrefixForIpv6SourceNat(lb.getEnablePrefixForIpv6SourceNat());
        copy.setEnforceSecurityGroupInboundRulesOnPrivateLinkTraffic(
                lb.getEnforceSecurityGroupInboundRulesOnPrivateLinkTraffic());
        copy.setIpv4IpamPoolId(lb.getIpv4IpamPoolId());
        copy.setReservedCapacity(lb.getReservedCapacity());
        copy.setRegion(lb.getRegion());
        return copy;
    }
}
