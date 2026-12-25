package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2ClientVpnService;
import io.floci.aws.services.ec2.Ec2ClientVpnService.EndpointChange;
import io.floci.aws.services.ec2.Ec2ClientVpnService.EndpointRequest;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.ClientVpnEndpoint;
import io.floci.aws.services.ec2.model.ClientVpnEndpoint.Authentication;
import io.floci.aws.services.ec2.model.Tag;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Client VPN endpoints and what belongs to one. A target network association is
 * {@code <endpoint ID>|<association ID>} and its {@code Ref} the association ID; a route is
 * {@code <endpoint ID>|<subnet ID>|<CIDR>}, and an authorization rule {@code <endpoint ID>|<CIDR>} for all groups, with
 * {@code |<group ID>} for one.
 */
@ApplicationScoped
public class Ec2ClientVpnCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String ENDPOINT = "AWS::EC2::ClientVpnEndpoint";
    private static final String ASSOCIATION = "AWS::EC2::ClientVpnTargetNetworkAssociation";
    private static final String ROUTE = "AWS::EC2::ClientVpnRoute";
    private static final String RULE = "AWS::EC2::ClientVpnAuthorizationRule";
    private static final String ASSOCIATION_ID = "cvpn-assoc-";
    private static final String SEPARATOR = "|";
    private static final String[] NOT_FOUND = {"InvalidClientVpnEndpointId.NotFound",
            "InvalidClientVpnAssociationId.NotFound", "InvalidClientVpnRouteNotFound",
            "InvalidClientVpnEndpointAuthorizationRuleNotFound"};

    private final Ec2ClientVpnService clientVpn;
    private final Ec2Service ec2;

    @Inject
    public Ec2ClientVpnCfnProvisioner(Ec2ClientVpnService clientVpn, Ec2Service ec2) {
        this.clientVpn = clientVpn;
        this.ec2 = ec2;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(ENDPOINT, ASSOCIATION, ROUTE, RULE);
    }

    @Override
    public String referenceValue(String physicalId) {
        String last = physicalId.substring(physicalId.lastIndexOf('|') + 1);
        return last.startsWith(ASSOCIATION_ID) ? last : physicalId;
    }

    @Override
    public String publicPhysicalId(String physicalId) {
        return physicalId == null ? null : referenceValue(physicalId);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub
                || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = Ec2Tags.specified(props.get("TagSpecifications"), "client-vpn-endpoint", ctx);
        switch (r.getResourceType()) {
            case ENDPOINT -> endpoint(r, props, values, tags, creates, ctx);
            case ASSOCIATION -> association(r, values, creates, ctx.region());
            case ROUTE -> route(r, values, creates, ctx.region());
            case RULE -> rule(r, values, creates, ctx.region());
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void endpoint(StackResource r, JsonNode props, JsonNode values, Map<String, String> tags, boolean creates,
                          ProvisionContext ctx) {
        String region = ctx.region();
        // What an update leaves is not written again: it may have been changed outside the stack since.
        JsonNode written = creates ? values : ctx.written(ENDPOINT, props, values);
        JsonNode log = written.path("ConnectionLogOptions");
        JsonNode connect = written.path("ClientConnectOptions");
        JsonNode banner = written.path("ClientLoginBannerOptions");
        Boolean enforced = flag(written.path("ClientRouteEnforcementOptions"), "Enforced");
        List<String> dnsServers = texts(written, "DnsServers");
        List<String> securityGroups = texts(values, "SecurityGroupIds");
        if (creates) {
            List<Tag> newTags = Ec2Tags.validatedTags(tags);
            Ec2Service.validateNewResourceTags(newTags);
            r.setPhysicalId(clientVpn.createEndpoint(region, new EndpointRequest(text(values, "ClientCidrBlock"),
                    text(values, "ServerCertificateArn"), authentication(values), flag(log, "Enabled"),
                    text(log, "CloudwatchLogGroup"), text(log, "CloudwatchLogStream"), dnsServers,
                    text(values, "TransportProtocol"), number(values, "VpnPort"), text(values, "Description"),
                    flag(values, "SplitTunnel"), securityGroups, text(values, "VpcId"),
                    text(values, "SelfServicePortal"), flag(connect, "Enabled"), text(connect, "LambdaFunctionArn"),
                    number(values, "SessionTimeoutHours"), flag(banner, "Enabled"), text(banner, "BannerText"),
                    enforced, flag(values, "DisconnectOnSessionTimeout"), null), newTags)
                    .getClientVpnEndpointId());
        } else {
            // What a template drops goes back to the default its page names, where the create gives it that one too.
            Integer port = number(written, "VpnPort");
            Integer hours = number(written, "SessionTimeoutHours");
            // A request that names the VPC without the groups gives the endpoint the VPC's default group.
            boolean leavesGroups = ctx.leaves(ENDPOINT, props, "VpcId", "SecurityGroupIds");
            EndpointChange change = new EndpointChange(text(written, "ServerCertificateArn"), flag(log, "Enabled"),
                    text(log, "CloudwatchLogGroup"), text(log, "CloudwatchLogStream"),
                    ctx.leaves(ENDPOINT, props, "DnsServers") ? null : dnsServers != null, dnsServers,
                    port == null && !ctx.leaves(ENDPOINT, props, "VpnPort") ? Integer.valueOf(443) : port,
                    text(written, "Description"),
                    ctx.leaves(ENDPOINT, props, "SplitTunnel") ? null
                            : Boolean.valueOf(Boolean.TRUE.equals(flag(written, "SplitTunnel"))),
                    leavesGroups ? null : securityGroups, leavesGroups ? null : text(values, "VpcId"),
                    text(written, "SelfServicePortal"), flag(connect, "Enabled"), text(connect, "LambdaFunctionArn"),
                    hours == null && !ctx.leaves(ENDPOINT, props, "SessionTimeoutHours")
                            ? Integer.valueOf(24) : hours,
                    flag(banner, "Enabled"), text(banner, "BannerText"),
                    enforced, flag(written, "DisconnectOnSessionTimeout"));
            change(r, null, Map.of(), ctx, () -> clientVpn.modifyEndpoint(region, r.getPhysicalId(), change, false));
        }
        r.getAttributes().put("Id", r.getPhysicalId());
    }

    private static List<Authentication> authentication(JsonNode values) {
        return values.path("AuthenticationOptions").valueStream().map(option -> {
            Authentication authentication = new Authentication();
            authentication.setType(text(option, "Type"));
            authentication.setDirectoryId(text(option.path("ActiveDirectory"), "DirectoryId"));
            authentication.setClientRootCertificateChain(
                    text(option.path("MutualAuthentication"), "ClientRootCertificateChainArn"));
            JsonNode federated = option.path("FederatedAuthentication");
            authentication.setSamlProviderArn(text(federated, "SAMLProviderArn"));
            authentication.setSelfServiceSamlProviderArn(text(federated, "SelfServiceSAMLProviderArn"));
            return authentication;
        }).toList();
    }

    private void association(StackResource r, JsonNode values, boolean creates, String region) {
        String endpoint = text(values, "ClientVpnEndpointId");
        if (creates) {
            r.setPhysicalId(endpoint + SEPARATOR
                    + clientVpn.associate(region, endpoint, text(values, "SubnetId"), null).getAssociationId());
        }
        r.getAttributes().put("AssociationId", referenceValue(r.getPhysicalId()));
    }

    private void route(StackResource r, JsonNode values, boolean creates, String region) {
        String endpoint = text(values, "ClientVpnEndpointId");
        String subnet = text(values, "TargetVpcSubnetId");
        String cidr = text(values, "DestinationCidrBlock");
        if (creates) {
            String id = String.join(SEPARATOR, endpoint, subnet, cidr);
            create(ROUTE, id, "InvalidClientVpnDuplicateRoute",
                    () -> clientVpn.createRoute(region, endpoint, cidr, subnet, text(values, "Description")));
            r.setPhysicalId(id);
        }
        r.getAttributes().put("Id", r.getPhysicalId());
    }

    private void rule(StackResource r, JsonNode values, boolean creates, String region) {
        String endpoint = text(values, "ClientVpnEndpointId");
        String cidr = text(values, "TargetNetworkCidr");
        String group = text(values, "AccessGroupId");
        if (creates) {
            clientVpn.authorize(region, endpoint, cidr, group, flag(values, "AuthorizeAllGroups"),
                    text(values, "Description"), false);
            r.setPhysicalId(endpoint + SEPARATOR + cidr + (group == null ? "" : SEPARATOR + group));
        }
        r.getAttributes().put("Id", r.getPhysicalId());
    }

    /** What belongs to an endpoint is replaced by every change. */
    @Override
    Object held(String resourceType, String physicalId, String region) {
        return ENDPOINT.equals(resourceType) ? clientVpn.require(region, physicalId) : null;
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (ENDPOINT.equals(resourceType)) {
            clientVpn.restoreSettings(region, MAPPER.convertValue(held, ClientVpnEndpoint.class));
        }
    }

    /** The tags are given to a new endpoint and don't change in place. */
    @Override
    Map<String, String> heldTags(String id, String region) {
        return Ec2Tags.current(ec2, region, id);
    }

    @Override
    void tag(String id, Map<String, String> tags, String region) {
        ec2.createTags(region, List.of(id), Ec2Tags.validatedTags(tags));
    }

    @Override
    void untag(String id, List<String> keys, String region) {
        ec2.deleteTags(region, List.of(id), keys.stream().map(key -> new Tag(key, null)).toList());
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        String[] parts = physicalId.split("\\|", 3);
        String endpoint = parts[0];
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case ENDPOINT -> clientVpn.deleteEndpoint(region, endpoint, false);
                case ASSOCIATION -> clientVpn.disassociate(region, endpoint, parts[1], false);
                case ROUTE -> clientVpn.deleteRoute(region, endpoint, parts[2], parts[1], false);
                default -> clientVpn.revoke(region, endpoint, parts[1], parts.length > 2 ? parts[2] : null,
                        parts.length == 2);
            }
        }, NOT_FOUND);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
