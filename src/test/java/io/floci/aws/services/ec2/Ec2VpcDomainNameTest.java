package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.DhcpConfiguration;
import io.floci.aws.services.ec2.model.Instance;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The domain name an instance completes short names with is the one of its VPC's DHCP options. */
class Ec2VpcDomainNameTest {

    private static final String REGION = "eu-west-1";

    private final Ec2Service service = mockModeService();

    @Test
    void aVpcWithTheDefaultOptionsGivesTheRegionsPrivateDomain() {
        assertEquals("eu-west-1.compute.internal", service.vpcDomainName(instanceOf(vpc())));
    }

    @Test
    void aVpcGivesTheDomainNameOfTheOptionsAssociatedWithIt() {
        String vpc = vpc();
        associate(vpc, new DhcpConfiguration("domain-name", List.of("corp.example")));

        assertEquals("corp.example", service.vpcDomainName(instanceOf(vpc)));
    }

    @Test
    void aVpcWithoutOptionsOrWithoutThatNameGivesNone() {
        String vpc = vpc();
        associate(vpc, new DhcpConfiguration("domain-name-servers", List.of("AmazonProvidedDNS")));

        assertNull(service.vpcDomainName(instanceOf(vpc)));

        service.associateDhcpOptions(REGION, "default", vpc);

        assertNull(service.vpcDomainName(instanceOf(vpc)));
    }

    private String vpc() {
        return service.createVpc(REGION, "10.80.0.0/16", false).getVpcId();
    }

    private void associate(String vpc, DhcpConfiguration configuration) {
        String options = service.createDhcpOptions(REGION, List.of(configuration)).getDhcpOptionsId();
        service.associateDhcpOptions(REGION, options, vpc);
    }

    private static Instance instanceOf(String vpc) {
        Instance instance = new Instance();
        instance.setInstanceId("i-0123456789abcdef0");
        instance.setRegion(REGION);
        instance.setVpcId(vpc);
        return instance;
    }
}
