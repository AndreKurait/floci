package io.floci.aws.services.ec2.model;

/**
 * The members of {@code CreateVpcEndpoint} that an endpoint keeps only to report them back: the
 * Region its service is hosted in, the VPC Lattice resource configuration or service network it
 * reaches, and its DNS options; and the token by which a repeated request finds the endpoint of
 * the first one. Any of them may be null, as the request leaves them out.
 */
public record VpcEndpointExtras(String serviceRegion, String resourceConfigurationArn,
                                String serviceNetworkArn, VpcEndpointDnsOptions dnsOptions, String clientToken) {

    public static final VpcEndpointExtras NONE = new VpcEndpointExtras(null, null, null, null);

    public VpcEndpointExtras(String serviceRegion, String resourceConfigurationArn, String serviceNetworkArn,
                             VpcEndpointDnsOptions dnsOptions) {
        this(serviceRegion, resourceConfigurationArn, serviceNetworkArn, dnsOptions, null);
    }
}
