package io.floci.aws.services.cloudformation;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Address;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.AvailabilityZone;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerAddress;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The static addresses a template gives a Network Load Balancer in its {@code SubnetMappings}. The
 * <a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-elasticloadbalancingv2-loadbalancer-subnetmapping.html">
 * property reference</a> gives each as updated without interruption, so the balancer keeps its ARN.
 */
@QuarkusTest
class CloudFormationElbV2SubnetMappingAddressIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String A = Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT);
    private static final String B = Ec2Service.defaultSubnetId("us-east-1", "b", ACCOUNT);

    private final String stack = "lb-addresses-" + Long.toString(System.nanoTime(), 36);
    /** Deletes what a test made beside the stack and the stack uses. */
    private Runnable afterTheStack = () -> { };
    private CloudFormationClient stacks;
    private ElasticLoadBalancingV2Client balancers;
    private Ec2Client ec2;

    @BeforeEach
    void connect() {
        stacks = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        balancers = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), "test", Region.US_EAST_1);
        ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1);
    }

    @AfterEach
    void deleteTheStack() {
        try {
            CfnStackWaits.deleteStack(stacks, stack);
            assertEquals(Set.of(), stackElasticIps());
            afterTheStack.run();
        } finally {
            stacks.close();
            balancers.close();
            ec2.close();
        }
    }

    /** The balancer leaves the dropped address before the cleanup releases it, which EC2 refuses for one in use. */
    @Test
    void anUpdateGivesTheLoadBalancerTheElasticIpsOfTheTemplate() {
        String arn = created(template("internet-facing", List.of("First"), elastic(A, "First")));
        assertEquals(Map.of(A, "First"), elasticIps());

        assertEquals(arn, updated(template("internet-facing", List.of("First", "Second"),
                elastic(A, "First") + ", " + elastic(B, "Second")), "UPDATE_COMPLETE"));
        assertEquals(Map.of(A, "First", B, "Second"), elasticIps());

        assertEquals(arn, updated(template("internet-facing", List.of("Second", "Third"),
                elastic(A, "Third") + ", " + elastic(B, "Second")), "UPDATE_COMPLETE"));
        assertEquals(Map.of(A, "Third", B, "Second"), elasticIps());
        assertEquals(Set.of("Second", "Third"), stackElasticIps());
    }

    @Test
    void aFailedUpdateGivesTheElasticIpsBack() {
        created(template("internet-facing", List.of("First"), elastic(A, "First")));

        updated(failing(template("internet-facing", List.of("First", "Second"), elastic(A, "Second"))),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(Map.of(A, "First"), elasticIps());
        assertEquals(Set.of("First"), stackElasticIps());
    }

    /** SetSubnets leaves a subnet named without an address the one it has, but the rollback has to take it. */
    @Test
    void aFailedUpdateTakesTheElasticIpFromALoadBalancerThatHadNone() {
        created(template("internet-facing", List.of(), "{\"SubnetId\": \"" + A + "\"}"));

        updated(failing(template("internet-facing", List.of("First"), elastic(A, "First"))),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(Map.of(), elasticIps());
        assertEquals(Set.of(), stackElasticIps());
    }

    /** The later update made the second address after the balancer, so the order of creation does not help. */
    @Test
    void anUpdateThatRemovesTheLoadBalancerAndItsElasticIpDeletesTheLoadBalancerFirst() {
        created(template("internet-facing", List.of("First"), elastic(A, "First")));
        updated(template("internet-facing", List.of("First", "Second"), elastic(A, "Second")), "UPDATE_COMPLETE");

        CfnStackWaits.updateStack(stacks, stack, "{\"Resources\": {" + elasticIp("First") + "}}", "UPDATE_COMPLETE");

        assertEquals(List.of("Balancer DELETE_IN_PROGRESS", "Balancer DELETE_COMPLETE",
                        "Second DELETE_IN_PROGRESS", "Second DELETE_COMPLETE"),
                stacks.describeStackEvents(request -> request.stackName(stack)).stackEvents().reversed().stream()
                        .map(event -> event.logicalResourceId() + " " + event.resourceStatusAsString())
                        .filter(event -> event.contains(" DELETE_")).toList());
        assertEquals(Set.of("First"), stackElasticIps());
    }

    @Test
    void anUpdateChangesThePrivateAddressAndAFailedOneChangesItBack() {
        String network = ec2.describeSubnets(request -> request.subnetIds(A)).subnets().getFirst().cidrBlock()
                .replaceAll("\\.0/\\d+$", ".");
        Map<String, String> first = Map.of(A, network + "201");
        Map<String, String> second = Map.of(A, network + "202");
        String arn = created(template("internal", List.of(), internal(A, network + "201")));
        assertEquals(first, addresses(LoadBalancerAddress::privateIPv4Address));

        updated(failing(template("internal", List.of(), internal(A, network + "202"))), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(first, addresses(LoadBalancerAddress::privateIPv4Address));

        assertEquals(arn, updated(template("internal", List.of(), internal(A, network + "202")), "UPDATE_COMPLETE"));
        assertEquals(second, addresses(LoadBalancerAddress::privateIPv4Address));

        assertEquals(arn, updated(template("internal", List.of(), "{\"SubnetId\": \"" + A + "\"}"),
                "UPDATE_COMPLETE"));
        assertEquals(second, addresses(LoadBalancerAddress::privateIPv4Address));
    }

    /** An IPv6 address needs a dualstack load balancer, so the update has to change the type first. */
    @Test
    void anUpdateMakesTheLoadBalancerDualstackWithAnIpv6AddressAndAFailedOneTakesBothBack() {
        String vpc = ipv6Vpc();
        String subnet = subnet(vpc, "10.95.1.0/24", true);
        String address = ipv6Block(vpc).replace("::/64", "::1234");
        String alone = template("internet-facing", List.of(), "{\"SubnetId\": \"" + subnet + "\"}");
        String dualstack = template("internet-facing", List.of(), "{\"SubnetId\": \"" + subnet
                + "\", \"IPv6Address\": \"" + address + "\"}", "dualstack");

        String arn = created(alone);

        updated(failing(dualstack), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Map.of(), addresses(LoadBalancerAddress::iPv6Address));
        balancers.setIpAddressType(request -> request.loadBalancerArn(arn).ipAddressType("dualstack"));
        assertEquals(Map.of(), addresses(LoadBalancerAddress::iPv6Address));
        balancers.setIpAddressType(request -> request.loadBalancerArn(arn).ipAddressType("ipv4"));

        assertEquals(arn, updated(dualstack, "UPDATE_COMPLETE"));
        assertEquals(Map.of(subnet, address), addresses(LoadBalancerAddress::iPv6Address));
    }

    /** The subnet that the load balancer leaves has no block for the new type, so the type changes with the subnets. */
    @Test
    void anUpdateMovesTheLoadBalancerToASubnetWithAnIpv6BlockAndMakesItDualstack() {
        String vpc = ipv6Vpc();
        String ipv4Only = subnet(vpc, "10.95.2.0/24", false);
        String subnet = subnet(vpc, "10.95.1.0/24", true);
        String before = template("internet-facing", List.of(), "{\"SubnetId\": \"" + ipv4Only + "\"}", "ipv4");
        String after = template("internet-facing", List.of(), "{\"SubnetId\": \"" + subnet + "\"}", "dualstack");
        String arn = created(before);

        updated(failing(after), "UPDATE_ROLLBACK_COMPLETE");
        assertIsIn(arn, ipv4Only, "ipv4");
        assertEquals(arn, updated(after, "UPDATE_COMPLETE"));
        assertIsIn(arn, subnet, "dualstack");

        updated(failing(before), "UPDATE_ROLLBACK_COMPLETE");
        assertIsIn(arn, subnet, "dualstack");
        assertEquals(arn, updated(before, "UPDATE_COMPLETE"));
        assertIsIn(arn, ipv4Only, "ipv4");

        updated(before.replace("\"ipv4\"", "\"dualstack\""), "UPDATE_ROLLBACK_COMPLETE");
        assertBalancerFailed("You must specify subnets with an associated IPv6 CIDR block.");
        assertIsIn(arn, ipv4Only, "ipv4");
    }

    private void assertIsIn(String arn, String subnet, String ipAddressType) {
        LoadBalancer balancer = balancers.describeLoadBalancers(request -> request.loadBalancerArns(arn))
                .loadBalancers().getFirst();
        assertEquals(List.of(subnet), balancer.availabilityZones().stream().map(AvailabilityZone::subnetId).toList());
        assertEquals(ipAddressType, balancer.ipAddressTypeAsString());
    }

    private String ipv6Vpc() {
        String vpc = ec2.createVpc(request -> request.cidrBlock("10.95.0.0/16").amazonProvidedIpv6CidrBlock(true))
                .vpc().vpcId();
        afterTheStack = () -> ec2.deleteVpc(request -> request.vpcId(vpc));
        return vpc;
    }

    /** The first /64 of the VPC's block. */
    private String ipv6Block(String vpc) {
        return ec2.describeVpcs(request -> request.vpcIds(vpc)).vpcs().getFirst().ipv6CidrBlockAssociationSet()
                .getFirst().ipv6CidrBlock().replace("/56", "/64");
    }

    private String subnet(String vpc, String cidr, boolean ipv6) {
        String subnet = ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock(cidr)
                .ipv6CidrBlock(ipv6 ? ipv6Block(vpc) : null)).subnet().subnetId();
        Runnable later = afterTheStack;
        afterTheStack = () -> {
            ec2.deleteSubnet(request -> request.subnetId(subnet));
            later.run();
        };
        return subnet;
    }

    @Test
    void anAddressThatElbRefusesFailsTheStack() {
        CfnStackWaits.createStack(stacks, stack, template("internal", List.of("First"), elastic(A, "First")),
                "ROLLBACK_COMPLETE");
        assertBalancerFailed("Elastic IPs are not supported for load balancers with scheme 'internal'");
        CfnStackWaits.deleteStack(stacks, stack);

        created(template("internet-facing", List.of("First"), elastic(A, "First")));
        updated(template("internet-facing", List.of("First"), "{\"SubnetId\": \"" + A
                + "\", \"AllocationId\": \"eipalloc-0123456789abcdef0\"}"), "UPDATE_ROLLBACK_COMPLETE");
        assertBalancerFailed("The allocation ID 'eipalloc-0123456789abcdef0' does not exist");
        assertEquals(Map.of(A, "First"), elasticIps());
    }

    private void assertBalancerFailed(String reason) {
        assertTrue(stacks.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                .anyMatch(event -> "Balancer".equals(event.logicalResourceId())
                        && String.valueOf(event.resourceStatusReason()).contains(reason)), reason);
    }

    /** A Network Load Balancer with {@code mappings}, in a stack that also makes the named Elastic IPs. */
    private String template(String scheme, List<String> made, String mappings) {
        return """
                {"Resources": {%s
                "Balancer": {"Type": "AWS::ElasticLoadBalancingV2::LoadBalancer", "Properties": {
                  "Name": "%s", "Type": "network", "Scheme": "%s", "SubnetMappings": [%s]}}},
                "Outputs": {"Arn": {"Value": {"Ref": "Balancer"}}}}""".formatted(
                made.stream().map(name -> elasticIp(name) + ",").collect(Collectors.joining()), stack, scheme,
                mappings);
    }

    private String template(String scheme, List<String> made, String mappings, String ipAddressType) {
        return template(scheme, made, mappings).replace("\"Type\": \"network\"",
                "\"Type\": \"network\", \"IpAddressType\": \"" + ipAddressType + "\"");
    }

    private String elasticIp(String name) {
        return """
                "%s": {"Type": "AWS::EC2::EIP", "Properties": {"Domain": "vpc",
                  "Tags": [{"Key": "Name", "Value": "%s-%s"}]}}""".formatted(name, stack, name);
    }

    private static String elastic(String subnet, String name) {
        return """
                {"SubnetId": "%s", "AllocationId": {"Fn::GetAtt": ["%s", "AllocationId"]}}""".formatted(subnet, name);
    }

    private static String internal(String subnet, String address) {
        return "{\"SubnetId\": \"" + subnet + "\", \"PrivateIPv4Address\": \"" + address + "\"}";
    }

    private static String failing(String template) {
        return template.replace("}}},\n\"Outputs\"",
                "}}" + CfnStackWaits.failingResourceAfter("Balancer") + "},\n\"Outputs\"");
    }

    private String created(String template) {
        return arn(CfnStackWaits.createStack(stacks, stack, template, "CREATE_COMPLETE"));
    }

    private String updated(String template, String status) {
        return arn(CfnStackWaits.updateStack(stacks, stack, template, status));
    }

    private static String arn(Stack stack) {
        return CfnStackWaits.output(stack, "Arn");
    }

    /** The logical name of the Elastic IP the balancer has in each subnet. */
    private Map<String, String> elasticIps() {
        return addresses(address -> logicalName(ec2.describeAddresses(request -> request
                .allocationIds(address.allocationId())).addresses().getFirst()));
    }

    private Map<String, String> addresses(Function<LoadBalancerAddress, String> value) {
        return balancers.describeLoadBalancers(request -> request.names(stack)).loadBalancers().getFirst()
                .availabilityZones().stream().filter(AvailabilityZone::hasLoadBalancerAddresses)
                .collect(Collectors.toMap(AvailabilityZone::subnetId,
                        zone -> value.apply(zone.loadBalancerAddresses().getFirst())));
    }

    /** The logical names of the Elastic IPs the stack has. */
    private Set<String> stackElasticIps() {
        return ec2.describeAddresses(request -> request.filters(
                filter -> filter.name("tag:Name").values(stack + "-*"))).addresses().stream()
                .map(this::logicalName).collect(Collectors.toSet());
    }

    private String logicalName(Address address) {
        return address.tags().stream().filter(tag -> "Name".equals(tag.key())).findFirst().orElseThrow().value()
                .substring(stack.length() + 1);
    }
}
