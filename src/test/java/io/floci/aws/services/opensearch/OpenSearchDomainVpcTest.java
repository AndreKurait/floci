package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.VpcResource;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.opensearch.model.AuthorizedPrincipal;
import io.floci.aws.services.opensearch.model.Domain;
import io.floci.aws.services.opensearch.model.OpenSearchVpcEndpoint;
import io.floci.aws.services.opensearch.model.VpcOptions;
import io.floci.aws.testing.NamedVpcs;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The VPCs a domain's listener admits, each by its security groups: its own, and that of each VPC endpoint to it. */
class OpenSearchDomainVpcTest {

    private static final String ACCOUNT = "000000000000";
    private static final String OTHER = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String ARN = "arn:aws:es:us-east-1:000000000000:domain/logs";

    private final AccountAwareStorageBackend<OpenSearchVpcEndpoint> endpoints =
            AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final OpenSearchService domains = mock(OpenSearchService.class);
    private final OpenSearchVpcEndpointService service = new OpenSearchVpcEndpointService(endpoints, domains,
            new RegionResolver(REGION, ACCOUNT), mock(Ec2Service.class));

    OpenSearchDomainVpcTest() {
        service.vpcResources = new NamedVpcs();
    }

    // Catches: an endpoint of an authorized account refused, or an endpoint to another domain or Region admitted.
    @Test
    void aVpcDomainIsReachedInItsOwnVpcAndEachOfItsEndpoints() {
        Domain domain = new Domain();
        domain.setVpcOptions(options("vpc-1", "subnet-1"));
        domain.setAuthorizedPrincipals(List.of(new AuthorizedPrincipal(AuthorizedPrincipal.ACCOUNT, OTHER, null)));
        when(domains.findDomainForAccount(ACCOUNT, ARN)).thenReturn(Optional.of(domain));
        VpcResource own = NamedVpcs.named(ACCOUNT, REGION, "vpc-1", "subnet-1")
                .behind(new VpcResource.Ingress(ARN, ACCOUNT, List.of("sg-vpc-1"), 443));
        assertEquals(own, service.vpcOf(ARN));

        endpoints.putForAccount(OTHER, REGION + "::aos-1", endpoint(ARN, "vpc-2", "subnet-2"));
        endpoints.putForAccount(OTHER, REGION + "::aos-2", endpoint(ARN + "-2", "vpc-3", "subnet-3"));
        endpoints.putForAccount(OTHER, "eu-west-1::aos-3", endpoint(ARN, "vpc-4", "subnet-4"));

        assertEquals(own.and(NamedVpcs.named(OTHER, REGION, "vpc-2", "subnet-2").behind(new VpcResource.Ingress(
                "VPC endpoint aos-of-vpc-2 to " + ARN, OTHER, List.of("sg-vpc-2"), 443))), service.vpcOf(ARN));
    }

    // Catches: the VPCs of an account whose access was revoked, or that a domain created again under the same name
    // never authorized, still admitted; or the owner's own endpoint asked for an authorization.
    @Test
    void anEndpointOfAnAccountThatIsNotAuthorizedLeadsNowhere() {
        Domain domain = new Domain();
        domain.setVpcOptions(options("vpc-1", "subnet-1"));
        domain.setAuthorizedPrincipals(List.of(
                new AuthorizedPrincipal(AuthorizedPrincipal.SERVICE, OTHER, null),
                new AuthorizedPrincipal(AuthorizedPrincipal.ACCOUNT, "333333333333", null)));
        when(domains.findDomainForAccount(ACCOUNT, ARN)).thenReturn(Optional.of(domain));
        endpoints.putForAccount(OTHER, REGION + "::aos-1", endpoint(ARN, "vpc-2", "subnet-2"));
        endpoints.putForAccount(ACCOUNT, REGION + "::aos-2", endpoint(ARN, "vpc-3", "subnet-3"));

        assertEquals(NamedVpcs.named(ACCOUNT, REGION, "vpc-1", "subnet-1")
                .behind(new VpcResource.Ingress(ARN, ACCOUNT, List.of("sg-vpc-1"), 443))
                .and(NamedVpcs.named(ACCOUNT, REGION, "vpc-3", "subnet-3").behind(new VpcResource.Ingress(
                        "VPC endpoint aos-of-vpc-3 to " + ARN, ACCOUNT, List.of("sg-vpc-3"), 443))),
                service.vpcOf(ARN));
    }

    // Catches: a domain looked up in the default account, which a connection without a request falls back to, and so
    // every workload in a VPC refused by the domains of all other accounts.
    @Test
    void aDomainIsFoundInTheAccountItsArnNames() {
        String arn = ARN.replace(ACCOUNT, OTHER);
        Domain domain = new Domain();
        domain.setVpcOptions(options("vpc-1", "subnet-1"));
        when(domains.findDomainForAccount(OTHER, arn)).thenReturn(Optional.of(domain));

        assertEquals(NamedVpcs.named(OTHER, REGION, "vpc-1", "subnet-1")
                .behind(new VpcResource.Ingress(arn, OTHER, List.of("sg-vpc-1"), 443)), service.vpcOf(arn));
    }

    @Test
    void aPublicDomainIsReachedInAnyVpcAndADeletedOneInNone() {
        when(domains.findDomainForAccount(ACCOUNT, ARN)).thenReturn(Optional.of(new Domain()));
        assertNull(service.vpcOf(ARN));

        when(domains.findDomainForAccount(ACCOUNT, ARN)).thenReturn(Optional.empty());
        assertEquals(VpcResource.UNKNOWN, service.vpcOf(ARN));
    }

    private static OpenSearchVpcEndpoint endpoint(String domainArn, String vpcId, String subnetId) {
        OpenSearchVpcEndpoint endpoint = new OpenSearchVpcEndpoint();
        endpoint.setVpcEndpointId("aos-of-" + vpcId);
        endpoint.setDomainArn(domainArn);
        endpoint.setVpcOptions(options(vpcId, subnetId));
        return endpoint;
    }

    private static VpcOptions options(String vpcId, String subnetId) {
        VpcOptions options = new VpcOptions();
        options.setVpcId(vpcId);
        options.setSubnetIds(List.of(subnetId));
        options.setSecurityGroupIds(List.of("sg-" + vpcId));
        return options;
    }
}
