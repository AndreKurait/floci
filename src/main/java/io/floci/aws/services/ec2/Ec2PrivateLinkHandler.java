package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AvailabilityZoneIds;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.services.ec2.Ec2PrivateLinkService.TypedPermission;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.VpcEndpoint;
import io.floci.aws.services.ec2.model.VpcEndpointServiceConfiguration;
import io.floci.aws.services.ec2.model.VpcEndpointServicePermission;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;

import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** XML projection of the VPC endpoint service (PrivateLink provider) operations. */
final class Ec2PrivateLinkHandler {

    private static final DateTimeFormatter ISO_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(ZoneOffset.UTC);

    private static final int MAX_PAGE = 1000;

    private final Ec2PrivateLinkService service;
    private final Ec2Service ec2Service;

    Ec2PrivateLinkHandler(Ec2PrivateLinkService service, Ec2Service ec2Service) {
        this.service = service;
        this.ec2Service = ec2Service;
    }

    Response create(MultivaluedMap<String, String> p, String region, List<Tag> tags) {
        checkDryRun(p);
        Ec2PrivateLinkService.CreateRequest request = new Ec2PrivateLinkService.CreateRequest(
                Ec2QueryProtocol.boolParam(p, "AcceptanceRequired"), p.getFirst("PrivateDnsName"),
                Ec2QueryProtocol.getList(p, "NetworkLoadBalancerArn"),
                Ec2QueryProtocol.getList(p, "GatewayLoadBalancerArn"),
                Ec2QueryProtocol.getList(p, "SupportedIpAddressType"),
                Ec2QueryProtocol.getList(p, "SupportedRegion"), p.getFirst("ClientToken"));
        VpcEndpointServiceConfiguration created = service.create(region, request, tags);
        XmlBuilder xml = Ec2QueryProtocol.startResponse("CreateVpcEndpointServiceConfiguration");
        appendConfiguration(xml, "serviceConfiguration", created, region);
        if (created.getClientToken() != null) {
            xml.elem("clientToken", created.getClientToken());
        }
        return Ec2QueryProtocol.endResponse(xml, "CreateVpcEndpointServiceConfiguration");
    }

    Response describe(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        List<VpcEndpointServiceConfiguration> found = service.describe(region,
                Ec2QueryProtocol.getList(p, "ServiceId"), Ec2QueryProtocol.getFiltersList(p));
        PaginatedResult<VpcEndpointServiceConfiguration> page = page(p, found,
                VpcEndpointServiceConfiguration::getServiceId);
        XmlBuilder xml = Ec2QueryProtocol.startResponse("DescribeVpcEndpointServiceConfigurations")
                .start("serviceConfigurationSet");
        for (VpcEndpointServiceConfiguration configuration : page.items()) {
            appendConfiguration(xml, "item", configuration, region);
        }
        xml.end("serviceConfigurationSet");
        if (page.nextToken() != null) {
            xml.elem("nextToken", page.nextToken());
        }
        return Ec2QueryProtocol.endResponse(xml, "DescribeVpcEndpointServiceConfigurations");
    }

    Response modify(MultivaluedMap<String, String> p, String region) {
        Ec2PrivateLinkService.ServiceChange change = new Ec2PrivateLinkService.ServiceChange(
                Ec2QueryProtocol.boolParam(p, "AcceptanceRequired"),
                Ec2QueryProtocol.getList(p, "AddNetworkLoadBalancerArn"),
                Ec2QueryProtocol.getList(p, "RemoveNetworkLoadBalancerArn"),
                Ec2QueryProtocol.getList(p, "AddGatewayLoadBalancerArn"),
                Ec2QueryProtocol.getList(p, "RemoveGatewayLoadBalancerArn"),
                p.getFirst("PrivateDnsName"),
                Boolean.TRUE.equals(Ec2QueryProtocol.boolParam(p, "RemovePrivateDnsName")),
                Ec2QueryProtocol.getList(p, "AddSupportedIpAddressType"),
                Ec2QueryProtocol.getList(p, "RemoveSupportedIpAddressType"),
                Ec2QueryProtocol.getList(p, "AddSupportedRegion"),
                Ec2QueryProtocol.getList(p, "RemoveSupportedRegion"));
        checkDryRun(p);
        service.modify(region, p.getFirst("ServiceId"), change);
        return Ec2QueryProtocol.booleanResponse("ModifyVpcEndpointServiceConfiguration");
    }

    Response modifyPayerResponsibility(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        service.modifyPayerResponsibility(region, p.getFirst("ServiceId"), p.getFirst("PayerResponsibility"));
        return Ec2QueryProtocol.booleanResponse("ModifyVpcEndpointServicePayerResponsibility");
    }

    Response delete(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        return unsuccessfulResponse("DeleteVpcEndpointServiceConfigurations",
                service.delete(region, Ec2QueryProtocol.getList(p, "ServiceId")));
    }

    Response describePermissions(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        String serviceId = p.getFirst("ServiceId");
        List<TypedPermission> permissions = service.describeTypedPermissions(
                region, serviceId, Ec2QueryProtocol.getFiltersList(p)).stream()
                .sorted(Comparator.comparing((TypedPermission typed) -> typed.permission().getPrincipal())
                        .thenComparing(TypedPermission::permissionType)).toList();
        PaginatedResult<TypedPermission> page = page(p, permissions,
                typed -> typed.permission().getPrincipal() + "|" + typed.permissionType());
        XmlBuilder xml = Ec2QueryProtocol.startResponse("DescribeVpcEndpointServicePermissions")
                .start("allowedPrincipals");
        for (TypedPermission typed : page.items()) {
            appendPrincipal(xml, typed.permission(), typed.permissionType(), serviceId);
        }
        xml.end("allowedPrincipals");
        if (page.nextToken() != null) {
            xml.elem("nextToken", page.nextToken());
        }
        return Ec2QueryProtocol.endResponse(xml, "DescribeVpcEndpointServicePermissions");
    }

    Response modifyPermissions(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        String serviceId = p.getFirst("ServiceId");
        String permissionType = p.getFirst("PermissionType");
        Map<String, String> added = service.modifyPermissionsWithIds(region, serviceId, permissionType,
                Ec2QueryProtocol.getList(p, "AddAllowedPrincipals"),
                Ec2QueryProtocol.getList(p, "RemoveAllowedPrincipals"));
        XmlBuilder xml = Ec2QueryProtocol.startResponse("ModifyVpcEndpointServicePermissions");
        if (!added.isEmpty()) {
            xml.start("addedPrincipalSet");
            String type = Ec2PrivateLinkService.isTransitGatewayAttachment(permissionType)
                    ? Ec2PrivateLinkService.PERMISSION_TRANSIT_GATEWAY_ATTACHMENT
                    : Ec2PrivateLinkService.PERMISSION_VPC_ENDPOINT;
            added.forEach((principal, id) -> appendPrincipal(xml,
                    new VpcEndpointServicePermission(principal, Ec2PrivateLinkService.principalType(principal), id),
                    type, serviceId));
            xml.end("addedPrincipalSet");
        }
        xml.elem("return", "true");
        return Ec2QueryProtocol.endResponse(xml, "ModifyVpcEndpointServicePermissions");
    }

    Response describeConnections(MultivaluedMap<String, String> p, String region) {
        Integer maxResults = Ec2QueryHandler.optionalMaxResults(p);
        List<Ec2PrivateLinkService.Connection> connections =
                service.describeConnections(region, Ec2QueryProtocol.getFiltersList(p));
        checkDryRun(p);
        PaginatedResult<Ec2PrivateLinkService.Connection> shown = Ec2DescribePage.of("DescribeVpcEndpointConnections",
                p, maxResults).of(connections, connection -> connection.service().getServiceId() + " "
                + connection.endpoint().getVpcEndpointId());
        XmlBuilder xml = Ec2QueryProtocol.startResponse("DescribeVpcEndpointConnections")
                .start("vpcEndpointConnectionSet");
        for (Ec2PrivateLinkService.Connection connection : shown.items()) {
            VpcEndpoint endpoint = connection.endpoint();
            xml.start("item")
                    .elem("serviceId", connection.service().getServiceId())
                    .elem("vpcEndpointId", endpoint.getVpcEndpointId())
                    .elem("vpcEndpointOwner", connection.ownerId())
                    .elem("vpcEndpointState", endpoint.getState())
                    .elem("vpcEndpointRegion", endpoint.getRegion())
                    .elem("ipAddressType", endpoint.getIpAddressType());
            if (endpoint.getCreationTimestamp() != null) {
                xml.elem("creationTimestamp", ISO_FMT.format(endpoint.getCreationTimestamp()));
            }
            appendStrings(xml, "networkLoadBalancerArnSet", connection.service().getNetworkLoadBalancerArns());
            appendStrings(xml, "gatewayLoadBalancerArnSet", connection.service().getGatewayLoadBalancerArns());
            xml.end("item");
        }
        return Ec2QueryProtocol.endResponse(Ec2QueryHandler.nextToken(xml.end("vpcEndpointConnectionSet"), shown),
                "DescribeVpcEndpointConnections");
    }

    Response acceptConnections(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        return unsuccessfulResponse("AcceptVpcEndpointConnections", service.acceptConnections(region,
                p.getFirst("ServiceId"), Ec2QueryProtocol.getList(p, "VpcEndpointId")));
    }

    Response rejectConnections(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        return unsuccessfulResponse("RejectVpcEndpointConnections", service.rejectConnections(region,
                p.getFirst("ServiceId"), Ec2QueryProtocol.getList(p, "VpcEndpointId")));
    }

    private void appendConfiguration(XmlBuilder xml, String element, VpcEndpointServiceConfiguration configuration,
                                     String region) {
        xml.start(element)
                .elem("serviceId", configuration.getServiceId())
                .elem("serviceName", configuration.getServiceName())
                .elem("serviceState", configuration.getServiceState())
                .start("serviceType").start("item").elem("serviceType", configuration.getServiceType())
                .end("item").end("serviceType")
                .elem("acceptanceRequired", String.valueOf(configuration.isAcceptanceRequired()))
                .elem("managesVpcEndpoints", "false");
        List<String> zones = service.availabilityZones(region, configuration);
        appendStrings(xml, "availabilityZoneSet", zones);
        appendStrings(xml, "availabilityZoneIdSet",
                zones.stream().map(zone -> AvailabilityZoneIds.forZoneName(region, zone)).toList());
        appendStrings(xml, "baseEndpointDnsNameSet", List.of(Ec2PrivateLinkService.baseEndpointDnsName(configuration)));
        appendStrings(xml, "networkLoadBalancerArnSet", configuration.getNetworkLoadBalancerArns());
        appendStrings(xml, "gatewayLoadBalancerArnSet", configuration.getGatewayLoadBalancerArns());
        appendStrings(xml, "supportedIpAddressTypeSet", configuration.getSupportedIpAddressTypes());
        xml.start("supportedRegionSet");
        for (String supported : configuration.getSupportedRegions()) {
            xml.start("item").elem("region", supported).elem("serviceState", "Available").end("item");
        }
        xml.end("supportedRegionSet");
        if (configuration.getPrivateDnsName() != null) {
            xml.elem("privateDnsName", configuration.getPrivateDnsName())
                    .start("privateDnsNameConfiguration")
                    .elem("state", Ec2PrivateLinkService.privateDnsVerificationState(configuration))
                    .elem("type", "TXT")
                    .elem("value", configuration.getPrivateDnsVerificationValue())
                    .elem("name", configuration.getPrivateDnsVerificationName())
                    .end("privateDnsNameConfiguration");
        }
        if (configuration.getPayerResponsibility() != null) {
            xml.elem("payerResponsibility", configuration.getPayerResponsibility());
        }
        xml.raw(Ec2QueryProtocol.tagSetXml(ec2Service.resourceTags(region, configuration.getServiceId())))
                .end(element);
    }

    private static void appendPrincipal(XmlBuilder xml, VpcEndpointServicePermission permission,
                                        String permissionType, String serviceId) {
        xml.start("item")
                .elem("principal", permission.getPrincipal())
                .elem("principalType", permission.getPrincipalType())
                .elem("servicePermissionId", permission.permissionId(serviceId))
                .elem("serviceId", serviceId)
                .elem("permissionType", permissionType)
                .end("item");
    }

    private static void appendStrings(XmlBuilder xml, String element, List<String> values) {
        if (values.isEmpty()) {
            return;
        }
        xml.start(element);
        for (String value : values) {
            xml.elem("item", value);
        }
        xml.end(element);
    }

    private static Response unsuccessfulResponse(String action, List<Ec2PrivateLinkService.Unsuccessful> failed) {
        XmlBuilder xml = Ec2QueryProtocol.startResponse(action).start("unsuccessful");
        for (Ec2PrivateLinkService.Unsuccessful item : failed) {
            xml.start("item")
                    .start("error").elem("code", item.code()).elem("message", item.message()).end("error")
                    .elem("resourceId", item.resourceId())
                    .end("item");
        }
        xml.end("unsuccessful");
        return Ec2QueryProtocol.endResponse(xml, action);
    }

    private static <T> PaginatedResult<T> page(MultivaluedMap<String, String> parameters, List<T> items,
                                               Function<T, String> cursorOf) {
        return Pagination.paginate(items, cursorOf, Ec2QueryProtocol.intParam(parameters, "MaxResults"),
                parameters.getFirst("NextToken"), MAX_PAGE, "InvalidParameterValue");
    }

    private static void checkDryRun(MultivaluedMap<String, String> p) {
        if (Boolean.parseBoolean(p.getFirst("DryRun"))) {
            throw new AwsException("DryRunOperation", "Request would have succeeded, but DryRun flag is set.", 412);
        }
    }
}
