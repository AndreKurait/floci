package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.DomainType;
import software.amazon.awssdk.services.ec2.model.NetworkInterface;
import software.amazon.awssdk.services.ec2.model.NetworkInterfacePrivateIpAddress;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.Ec2Ipv6Fixtures.subnetPrefix;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** A stack takes addresses from an interface only for someone who may take them. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationEc2InterfaceAddressAccessIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String EVERYTHING = allow("ec2:*");

    private Ec2Client ec2;
    private String subnet;
    private String ipv6;

    @BeforeEach
    void network() throws Exception {
        ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1, baseUri);
        cleanup.register(ec2::close);
        String vpc = ec2.createVpc(request -> request.cidrBlock("10.0.0.0/16").amazonProvidedIpv6CidrBlock(true))
                .vpc().vpcId();
        ipv6 = subnetPrefix(ec2.describeVpcs(request -> request.vpcIds(vpc)).vpcs().getFirst()
                .ipv6CidrBlockAssociationSet().getFirst().ipv6CidrBlock());
        subnet = ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock("10.0.1.0/24")
                .ipv6CidrBlock(ipv6 + "::/64")).subnet().subnetId();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            PrivateIpAddresses | "SecondaryPrivateIpAddressCount":2 | "SecondaryPrivateIpAddressCount":1
            PrivateIpAddresses | "SecondaryPrivateIpAddressCount":2 | "SecondaryPrivateIpAddressCount":0
            PrivateIpAddresses | "Ipv4PrefixCount":2 | "Ipv4PrefixCount":1
            Ipv6Addresses | "Ipv6AddressCount":2 | "Ipv6AddressCount":0
            Ipv6Addresses | "Ipv6PrefixCount":2 | "Ipv6PrefixCount":1
            """)
    void aLowerNumberTakesAddressesAndItsUndoGivesThem(String kind, String many, String few) {
        String assign = "ec2:Assign" + kind;
        String unassign = "ec2:Unassign" + kind;
        String id = made(many);
        String before = held(id);
        assertNotTaken(few, unassign, before, id);

        deploy("UpdateStack", deployer(allow(assign, unassign)), port(few), "UPDATE_COMPLETE");
        String after = held(id);
        assertNotEquals(before, after);

        assertUndoRefused(deployer(allow(assign)), port(many), unassign);
        continueRollback(deployer(allow(assign, unassign)), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(after, held(id));
        deploy("UpdateStack", deployer(allow(assign)), port(many), "UPDATE_COMPLETE");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            PrivateIpAddresses | "PrivateIpAddresses":[{"PrivateIpAddress":"10.0.1.%s"}] | 21 | 22
            PrivateIpAddresses | "Ipv4Prefixes":[{"Ipv4Prefix":"10.0.1.%s/28"}] | 64 | 80
            Ipv6Addresses | "Ipv6Addresses":[{"Ipv6Address":"@::%s"}] | 21 | 22
            Ipv6Addresses | "Ipv6Prefixes":[{"Ipv6Prefix":"@:%s::/80"}] | 5 | 6
            """)
    void anotherAddressTakesTheFormerOne(String kind, String property, String one, String other) {
        String address = property.replace("@", ipv6);
        String id = made(address.formatted(one));
        assertNotTaken(address.formatted(other), "ec2:Unassign" + kind, held(id), id);
        deploy("UpdateStack", deployer(allow("ec2:Assign" + kind, "ec2:Unassign" + kind)),
                port(address.formatted(other)), "UPDATE_COMPLETE");
        assertThat(held(id), containsString(address.formatted(other).replaceAll(".*:\"|\".*", "")));
    }

    @Test
    void whatTheInterfaceGotOutsideTheStackStays() {
        String counts = "\"SecondaryPrivateIpAddressCount\":1,\"Ipv6AddressCount\":1,\"Description\":\"%s\"";
        String id = made(counts.formatted("one"));
        String added = ec2.assignPrivateIpAddresses(request -> request.networkInterfaceId(id)
                .secondaryPrivateIpAddressCount(1)).assignedPrivateIpAddresses().getFirst().privateIpAddress();
        ec2.assignIpv6Addresses(request -> request.networkInterfaceId(id).ipv6AddressCount(1));
        String allocation = ec2.allocateAddress(request -> request.domain(DomainType.VPC)).allocationId();
        ec2.associateAddress(request -> request.allocationId(allocation).networkInterfaceId(id)
                .privateIpAddress(added));
        String before = held(id);
        assertThat(before, containsString(allocation));

        deploy("UpdateStack", deployer(allow("ec2:ModifyNetworkInterfaceAttribute")), port(counts.formatted("two")),
                "UPDATE_COMPLETE");
        assertEquals("two", networkInterface(id).description());
        assertEquals(before, held(id));
    }

    @Test
    void anUndoTakesNothingWhereTheUpdateGaveNothing() {
        String properties = "\"SecondaryPrivateIpAddressCount\":%s,\"Tags\":[{\"Key\":\"stage\",\"Value\":\"%s\"}]";
        String id = made(properties.formatted(2, "one"));
        List<String> before = privateAddresses(id);
        // The update takes the tag away with which its caller may give addresses.
        assertUndoRefused(deployer(allow("ec2:UnassignPrivateIpAddresses", "ec2:CreateTags"), """
                {"Effect": "Allow", "Action": "ec2:AssignPrivateIpAddresses", "Resource": "*",
                 "Condition": {"StringEquals": {"aws:ResourceTag/stage": "one"}}}"""),
                port(properties.formatted(1, "two")), "ec2:AssignPrivateIpAddresses");
        ec2.assignPrivateIpAddresses(request -> request.networkInterfaceId(id).privateIpAddresses("10.0.1.99"));
        ec2.assignIpv6Addresses(request -> request.networkInterfaceId(id).ipv6AddressCount(1));

        continueRollback(deployer(allow("ec2:AssignPrivateIpAddresses", "ec2:CreateTags")),
                "UPDATE_ROLLBACK_COMPLETE");
        List<String> after = privateAddresses(id);
        assertThat(after, hasItems(before.toArray(String[]::new)));
        assertThat(after, hasItem("10.0.1.99"));
        assertEquals(before.size() + 1, after.size());
        assertEquals(1, networkInterface(id).ipv6Addresses().size());
    }

    @Test
    void anUndoGivesNothingWhereTheUpdateTookNothing() {
        String counts = "\"SecondaryPrivateIpAddressCount\":%s,\"Ipv6AddressCount\":1";
        String id = made(counts.formatted(1));
        String former = privateAddresses(id).getLast();
        assertUndoRefused(deployer(allow("ec2:AssignPrivateIpAddresses")), port(counts.formatted(2)),
                "ec2:UnassignPrivateIpAddresses");
        String formerIpv6 = networkInterface(id).ipv6Addresses().getFirst().ipv6Address();
        ec2.unassignPrivateIpAddresses(request -> request.networkInterfaceId(id).privateIpAddresses(former));
        ec2.unassignIpv6Addresses(request -> request.networkInterfaceId(id).ipv6Addresses(formerIpv6));

        continueRollback(deployer(allow("ec2:UnassignPrivateIpAddresses")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(networkInterface(id).privateIpAddress()), privateAddresses(id));
        assertEquals(List.of(), networkInterface(id).ipv6Addresses());
    }

    /** An interface keeps its primary private address, so another one takes the right to make an interface. */
    @Test
    void anotherPrimaryAddressMakesAnInterfaceOnlyForWhoMayMakeOne() {
        String primary = "\"PrivateIpAddresses\":[{\"PrivateIpAddress\":\"10.0.1.%s\",\"Primary\":true}]";
        String id = made(primary.formatted(21));

        deploy("UpdateStack", deployer(EVERYTHING, statement("Deny", "ec2:CreateNetworkInterface", "*")),
                port(primary.formatted(22)), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: ec2:CreateNetworkInterface"));
        assertEquals("10.0.1.21", networkInterface(id).privateIpAddress());

        deploy("UpdateStack", deployer(allow("ec2:CreateNetworkInterface", "ec2:DeleteNetworkInterface",
                "ec2:AssignPrivateIpAddresses")), port(primary.formatted(22)), "UPDATE_COMPLETE");
        assertEquals(List.of("10.0.1.22"), ec2.describeNetworkInterfaces().networkInterfaces().stream()
                .map(NetworkInterface::privateIpAddress).toList());
    }

    /** Neither someone who may only give addresses nor one who may not take them takes them. */
    private void assertNotTaken(String properties, String unassign, String before, String id) {
        for (String[] rights : List.of(new String[] {allow(unassign.replace("Unassign", "Assign"))},
                new String[] {EVERYTHING, statement("Deny", unassign, "*")})) {
            deploy("UpdateStack", deployer(rights), port(properties), "UPDATE_ROLLBACK_COMPLETE");
            assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                    containsString("is not authorized to perform: " + unassign));
            assertEquals(before, held(id));
        }
    }

    private String made(String properties) {
        deploy("CreateStack", root, port(properties), "CREATE_COMPLETE");
        return ec2.describeNetworkInterfaces().networkInterfaces().getFirst().networkInterfaceId();
    }

    private String port(String properties) {
        return resource("AWS::EC2::NetworkInterface", "\"SubnetId\":\"" + subnet + "\"," + properties);
    }

    private Map<String, String> deployer(String... statements) {
        return caller(STACKS_ONLY, String.join(",", statements));
    }

    private List<String> privateAddresses(String id) {
        return networkInterface(id).privateIpAddresses().stream()
                .map(NetworkInterfacePrivateIpAddress::privateIpAddress).toList();
    }

    private NetworkInterface networkInterface(String id) {
        return ec2.describeNetworkInterfaces(request -> request.networkInterfaceIds(id)).networkInterfaces()
                .getFirst();
    }

    /** The addresses and prefixes of the interface, and the Elastic IPs on them. */
    private String held(String id) {
        NetworkInterface face = networkInterface(id);
        return List.of(face.privateIpAddresses().stream().filter(address -> !address.primary())
                        .map(NetworkInterfacePrivateIpAddress::toString).sorted().toList(), face.ipv4Prefixes(),
                face.ipv6Addresses(), face.ipv6Prefixes()).toString();
    }
}
