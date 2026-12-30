package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.DhcpOptions;
import software.amazon.awssdk.services.ec2.model.Tag;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** A stack's DHCP options set and its association with the stack's VPC, as EC2 reports them. */
@QuarkusTest
class Ec2DhcpCfnIntegrationTest {

    private static final String ASSOCIATION = """
            , "Pair": {"Type": "AWS::EC2::VPCDHCPOptionsAssociation", "Properties": {
                "DhcpOptionsId": {"Ref": "Options"}, "VpcId": {"Ref": "Vpc"}}}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-dhcp");
    private Ec2Client ec2;

    @BeforeEach
    void setUp() {
        ec2 = stack.client(Ec2Client.builder());
    }

    @Test
    void aVpcFollowsTheStacksOptionsSet() {
        Stack created = stack.create(template("one.example", "a", ASSOCIATION));
        String vpc = output(created, "Vpc");
        String first = output(created, "Options");
        assertEquals(first, output(created, "Id"));
        assertEquals(first + "|" + vpc, CfnStackTestSupport.physicalId(
                stack.client(CloudFormationClient.builder()), stack.name(), "Pair"));
        assertOptions(vpc, first, "one.example", "a");

        stack.update(template("two.example", "b", ASSOCIATION + CfnStackWaits.failingResourceAfter("Pair")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertOptions(vpc, first, "one.example", "a");

        assertEquals(first, output(stack.update(template("one.example", "b", ASSOCIATION), "UPDATE_COMPLETE"),
                "Options"));
        assertOptions(vpc, first, "one.example", "b");

        String second = output(stack.update(template("two.example", "b", ASSOCIATION), "UPDATE_COMPLETE"), "Options");
        assertNotEquals(first, second);
        assertOptions(vpc, second, "two.example", "b");
        assertGone(first);

        String renamed = ASSOCIATION.replace("Pair", "Renamed");
        stack.update(template("two.example", "b", renamed + CfnStackWaits.failingResourceAfter("Renamed")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(second, optionsOf(vpc));
        stack.update(template("two.example", "b", renamed), "UPDATE_COMPLETE");
        assertEquals(second, optionsOf(vpc));

        stack.update(template("two.example", "b", ""), "UPDATE_COMPLETE");
        assertEquals("default", optionsOf(vpc));

        CfnStackWaits.deleteStack(stack.name());
        assertGone(second);
    }

    private void assertOptions(String vpc, String id, String domain, String stage) {
        assertEquals(id, optionsOf(vpc));
        DhcpOptions options = ec2.describeDhcpOptions(request -> request.dhcpOptionsIds(id)).dhcpOptions().getFirst();
        assertEquals(List.of("domain-name " + domain, "domain-name-servers AmazonProvidedDNS"),
                options.dhcpConfigurations().stream()
                        .map(option -> option.key() + " " + option.values().getFirst().value()).toList());
        assertEquals(List.of(stage), options.tags().stream().filter(tag -> "stage".equals(tag.key()))
                .map(Tag::value).toList());
    }

    private String optionsOf(String vpc) {
        return ec2.describeVpcs(request -> request.vpcIds(vpc)).vpcs().getFirst().dhcpOptionsId();
    }

    private void assertGone(String id) {
        assertEquals(List.of(), ec2.describeDhcpOptions(request -> request.filters(
                filter -> filter.name("dhcp-options-id").values(id))).dhcpOptions());
    }

    private static String template(String domain, String stage, String more) {
        return """
                {"Resources": {
                   "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.0.0.0/16"}},
                   "Options": {"Type": "AWS::EC2::DHCPOptions", "Properties": {
                     "DomainName": "%s", "DomainNameServers": ["AmazonProvidedDNS"],
                     "Tags": [{"Key": "stage", "Value": "%s"}]}}%s},
                 "Outputs": {"Vpc": {"Value": {"Ref": "Vpc"}}, "Options": {"Value": {"Ref": "Options"}},
                   "Id": {"Value": {"Fn::GetAtt": ["Options", "DhcpOptionsId"]}}}}"""
                .formatted(domain, stage, more);
    }
}
