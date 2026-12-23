package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.VpcEndpoint;
import io.floci.aws.services.ec2.model.VpcEndpointDnsOptions;
import io.floci.aws.services.ec2.model.VpcEndpointExtras;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * CloudFormation provisioning for {@code AWS::EC2::VPCEndpoint}.
 *
 * <p>Updates are handled as replacement: a new endpoint is created and the previous one is
 * deleted, so re-deploys do not accumulate orphaned endpoints. {@code Ec2Service} has no
 * modify operation, so mutable-property updates also replace; this matches how the other
 * EC2 networking types behave here while still cleaning up the prior endpoint.
 */
@ApplicationScoped
public class Ec2VpcEndpointCfnProvisioner implements CfnResourceProvisioner {

    /** Same rendering DescribeVpcEndpoints uses, so the attribute reads as the API reports it. */
    private static final DateTimeFormatter ISO_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private final Ec2Service ec2Service;

    @Inject
    public Ec2VpcEndpointCfnProvisioner(Ec2Service ec2Service) {
        this.ec2Service = ec2Service;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::EC2::VPCEndpoint");
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        Map<String, String> attributesBefore = Map.copyOf(r.getAttributes());
        String vpcId = ctx.resolveOptional(props, "VpcId");
        String serviceName = ctx.resolveOptional(props, "ServiceName");
        String endpointType = ctx.resolveOptional(props, "VpcEndpointType");
        // Resolve through the engine so Refs/parameters work, not just literal booleans. When the
        // property is absent, pass null and let Ec2Service apply its own default (true for an
        // Interface endpoint of a service with a private DNS name), matching the AWS default.
        String privateDns = ctx.resolveOptional(props, "PrivateDnsEnabled");
        Boolean privateDnsEnabled = privateDns != null && !privateDns.isBlank()
                ? Boolean.parseBoolean(privateDns)
                : null;
        JsonNode addressTypeNode = ctx.engine().resolveNodeOmittingNoValue(props.get("IpAddressType"));
        String ipAddressType = addressTypeNode == null || addressTypeNode.isNull() || addressTypeNode.isMissingNode()
                ? null : JsonNodes.asText(addressTypeNode);
        if ("not-specified".equals(ipAddressType)) {
            ipAddressType = null;
        }
        VpcEndpoint endpoint = ec2Service.createVpcEndpoint(ctx.region(), vpcId, serviceName,
                endpointType != null ? endpointType : "Gateway",
                resolveIdList(props, "RouteTableIds", ctx),
                resolveIdList(props, "SubnetIds", ctx),
                resolveIdList(props, "SecurityGroupIds", ctx),
                privateDnsEnabled,
                policyDocument(props, ctx),
                Ec2Tags.validatedTags(ctx.resolveTags(props, "Tags")), List.of(), ipAddressType, false,
                new VpcEndpointExtras(ctx.resolveOptional(props, "ServiceRegion"),
                        ctx.resolveOptional(props, "ResourceConfigurationArn"),
                        ctx.resolveOptional(props, "ServiceNetworkArn"), dnsOptions(props, ctx)));
        r.setPhysicalId(endpoint.getVpcEndpointId());
        r.getAttributes().put("Id", endpoint.getVpcEndpointId());
        // An unset attribute resolves to the literal "LogicalId.CreationTimestamp" rather than
        // failing, so leaving it out hands the template a wrong value quietly.
        if (endpoint.getCreationTimestamp() != null) {
            r.getAttributes().put("CreationTimestamp", ISO_FMT.format(endpoint.getCreationTimestamp()));
        }
        r.getAttributes().put("DnsEntries", ec2Service.endpointDnsEntries(endpoint).stream()
                .map(entry -> entry.hostedZoneId() + ":" + entry.dnsName())
                .collect(Collectors.joining(",")));
        // The displaced endpoint is deleted once the update commits, and kept if a later resource fails it.
        ReplacementCleanup.record(r, ctx, attributesBefore);
    }

    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return ReplacementCleanup.rollback(resource, this::delete);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        ec2Service.deleteVpcEndpoints(region, List.of(physicalId));
    }

    /**
     * {@code PolicyDocument} is declared as JSON in the template, so it arrives as an object node
     * whose fields may still carry intrinsics ({@code Ref}, {@code Fn::Sub}, {@code Fn::Join}).
     * Serialising the raw node would store literal template syntax and DescribeVpcEndpoints would
     * report it verbatim, so it goes through
     * {@link io.floci.aws.services.cloudformation.CloudFormationTemplateEngine#resolveJsonAttribute},
     * the engine helper for JSON-valued attributes (policy documents, RedrivePolicy,
     * FilterPolicy, Step Functions definitions). That helper also avoids the double-encoding
     * trap a naive {@code resolveNode(...).toString()} hits: resolveNode collapses an intrinsic
     * to a TextNode holding already-serialized JSON, which {@code toString()} then re-quotes.
     *
     * <p>It returns null for a null or missing node, so no {@code has}/{@code isNull} guard is
     * needed here beyond the null-props check.
     *
     * @see <a href="https://github.com/floci-io/floci/issues/2317">#2317</a>
     */
    private String policyDocument(JsonNode props, ProvisionContext ctx) {
        if (props == null) {
            return null;
        }
        return ctx.engine().resolveJsonAttribute(props.path("PolicyDocument"));
    }

    /**
     * {@code DnsOptions} as the endpoint stores it, or null when the template names none. A member left at its
     * not-specified value is left unset, as the service treats an absent one; the template's inbound-resolver setting,
     * a three-way string, becomes the boolean the EC2 API takes.
     */
    private VpcEndpointDnsOptions dnsOptions(JsonNode props, ProvisionContext ctx) {
        JsonNode node = ctx.engine().resolveNodeOmittingNoValue(props.get("DnsOptions"));
        if (node == null || !node.isObject()) {
            return null;
        }
        VpcEndpointDnsOptions options = new VpcEndpointDnsOptions();
        String recordIpType = member(node, "DnsRecordIpType");
        options.setDnsRecordIpType("not-specified".equals(recordIpType) ? null : recordIpType);
        options.setPrivateDnsOnlyForInboundResolverEndpoint(
                inboundResolverOnly(member(node, "PrivateDnsOnlyForInboundResolverEndpoint")));
        options.setPrivateDnsPreference(member(node, "PrivateDnsPreference"));
        JsonNode domains = node.path("PrivateDnsSpecifiedDomains");
        if (domains.isArray()) {
            for (JsonNode domain : domains) {
                String name = JsonNodes.asText(domain, null);
                if (name != null && !name.isBlank()) {
                    options.getPrivateDnsSpecifiedDomains().add(name);
                }
            }
        }
        return options.isEmpty() ? null : options;
    }

    private static String member(JsonNode node, String name) {
        String value = JsonNodes.asText(node.path(name), null);
        return value == null || value.isBlank() ? null : value;
    }

    private static Boolean inboundResolverOnly(String setting) {
        if (setting == null || "NotSpecified".equals(setting)) {
            return null;
        }
        return switch (setting) {
            case "OnlyInboundResolver" -> Boolean.TRUE;
            case "AllResolvers" -> Boolean.FALSE;
            default -> throw new AwsException("ValidationError",
                    "Value of property PrivateDnsOnlyForInboundResolverEndpoint must be one of: "
                            + "OnlyInboundResolver, AllResolvers, NotSpecified", 400);
        };
    }

    /** Resolve an array property of Ref/GetAtt entries into plain id strings. */
    private List<String> resolveIdList(JsonNode props, String field, ProvisionContext ctx) {
        List<String> ids = new ArrayList<>();
        if (props != null && props.has(field) && props.get(field).isArray()) {
            for (JsonNode entry : props.get(field)) {
                String id = ctx.engine().resolve(entry);
                if (id != null && !id.isBlank()) ids.add(id);
            }
        }
        return ids;
    }

}
