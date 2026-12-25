package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.CreateNetworkInterfaceRequest;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceIpv6Address;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.ec2.model.NetworkInterfaceIpv6Address;
import software.amazon.awssdk.services.ec2.model.RunInstancesRequest;

import java.util.List;
import java.util.function.Consumer;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The primary IPv6 address of a network interface. */
@QuarkusTest
class Ec2PrimaryIpv6IntegrationTest {
    private static final String ACCOUNT = "555566668179";
    private static final Region REGION = Region.US_WEST_2;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private Ec2Client ec2;
    private String subnet;

    @BeforeEach
    void network() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, REGION);
        cleanup.register(ec2::close);
        String vpc = ec2.createVpc(request -> request.cidrBlock("10.179.0.0/16").amazonProvidedIpv6CidrBlock(true))
                .vpc().vpcId();
        cleanup.register(() -> ec2.deleteVpc(request -> request.vpcId(vpc)));
        String block = IpamCidrs.firstBlock(ec2.describeVpcs(request -> request.vpcIds(vpc)).vpcs().getFirst()
                .ipv6CidrBlockAssociationSet().getFirst().ipv6CidrBlock(), 64);
        subnet = ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock("10.179.0.0/24").ipv6CidrBlock(block))
                .subnet().subnetId();
        cleanup.register(() -> ec2.deleteSubnet(request -> request.subnetId(subnet)));
    }

    @Test
    void theFirstAddressIsThePrimaryOneAndStays() {
        String eni = create(request -> request.ipv6AddressCount(2));
        List<String> addresses = addresses(eni);
        assertEquals(List.of(false, false), primary(eni));
        enable(eni, false);
        assertEquals(List.of(false, false), primary(eni));
        enable(eni, true);
        assertEquals(List.of(true, false), primary(eni));

        assertAwsError("InvalidParameterValue", 400, () -> enable(eni, false));
        assertAwsError("InvalidParameterValue", 400, () -> ec2.unassignIpv6Addresses(request -> request
                .networkInterfaceId(eni).ipv6Addresses(addresses)));
        assertEquals(addresses, addresses(eni));
        ec2.unassignIpv6Addresses(request -> request.networkInterfaceId(eni).ipv6Addresses(addresses.getLast()));
        assertEquals(addresses.subList(0, 1), addresses(eni));
        assertEquals(List.of(true), primary(eni));

        String without = create(request -> request.enablePrimaryIpv6(true));
        ec2.assignIpv6Addresses(request -> request.networkInterfaceId(without).ipv6AddressCount(2));
        assertEquals(List.of(true, false), primary(without));
        assertEquals(List.of(true), primary(create(request -> request.ipv6AddressCount(1).enablePrimaryIpv6(true))));
    }

    @Test
    void aLaunchGivesItsInterfacesAPrimaryAddress() {
        Instance plain = launch(request -> request.subnetId(subnet).ipv6AddressCount(1).enablePrimaryIpv6(true));
        assertEquals(List.of(List.of(true)), primaries(plain));
        assertEquals(List.of(true), primary(plain.networkInterfaces().getFirst().networkInterfaceId()));
        assertTrue(ec2.describeInstances(request -> request.filters(filter("instance-id", plain.instanceId()),
                filter("network-interface.ipv6-addresses.is-primary-ipv6", "true"))).hasReservations());

        String existing = create(request -> request.ipv6AddressCount(1));
        assertEquals(List.of(List.of(true, false), List.of(true)), primaries(launch(request -> request
                .networkInterfaces(first -> first.deviceIndex(0).subnetId(subnet).ipv6AddressCount(2).primaryIpv6(true),
                        second -> second.deviceIndex(1).networkInterfaceId(existing).primaryIpv6(true)))));
        assertEquals(List.of(true), primary(existing));

        String template = ec2.createLaunchTemplate(request -> request.launchTemplateName("primary-ipv6")
                .launchTemplateData(data -> data.networkInterfaces(
                        first -> first.deviceIndex(0).subnetId(subnet).ipv6AddressCount(1).primaryIpv6(true),
                        second -> second.deviceIndex(1).subnetId(subnet).ipv6AddressCount(1).primaryIpv6(false))))
                .launchTemplate().launchTemplateId();
        cleanup.register(() -> ec2.deleteLaunchTemplate(request -> request.launchTemplateId(template)));
        assertEquals(List.of(true, false), ec2.describeLaunchTemplateVersions(request -> request
                .launchTemplateId(template)).launchTemplateVersions().getFirst().launchTemplateData()
                .networkInterfaces().stream().map(each -> each.primaryIpv6()).toList());
        assertEquals(List.of(List.of(true), List.of(false)), primaries(launch(request -> request
                .launchTemplate(launch -> launch.launchTemplateId(template)))));
    }

    @Test
    void theAddressIsPrimaryUntilTheInterfaceIsDetachedOrTheInstanceTerminated() {
        String eni = create(request -> request.ipv6AddressCount(1).enablePrimaryIpv6(true));
        Instance launched = launch(request -> request.subnetId(subnet));
        assertEquals(List.of(List.of()), primaries(launched));
        String attachment = ec2.attachNetworkInterface(request -> request.networkInterfaceId(eni)
                .instanceId(launched.instanceId()).deviceIndex(1)).attachmentId();
        assertEquals(List.of(List.of(), List.of(true)), primaries(launched));
        ec2.detachNetworkInterface(request -> request.attachmentId(attachment));
        assertEquals(List.of(false), primary(eni));

        Instance other = launch(request -> request.networkInterfaces(primary -> primary.deviceIndex(0)
                .networkInterfaceId(eni)));
        enable(eni, true);
        assertEquals(List.of(List.of(true)), primaries(other));
        ec2.terminateInstances(request -> request.instanceIds(other.instanceId()));
        assertEquals(List.of(false), primary(eni));
    }

    private Instance launch(Consumer<RunInstancesRequest.Builder> extra) {
        Instance launched = ec2.runInstances(request -> extra.accept(request.imageId("ami-amazonlinux2023")
                .instanceType(InstanceType.T3_MICRO).minCount(1).maxCount(1))).instances().getFirst();
        cleanup.register(() -> ec2.terminateInstances(request -> request.instanceIds(launched.instanceId())));
        return launched;
    }

    private List<List<Boolean>> primaries(Instance launched) {
        return ec2.describeInstances(request -> request.instanceIds(launched.instanceId())).reservations().getFirst()
                .instances().getFirst().networkInterfaces().stream().map(each -> each.ipv6Addresses().stream()
                        .map(InstanceIpv6Address::isPrimaryIpv6).toList()).toList();
    }

    private static Filter filter(String name, String value) {
        return Filter.builder().name(name).values(value).build();
    }

    private void enable(String eni, boolean value) {
        ec2.modifyNetworkInterfaceAttribute(request -> request.networkInterfaceId(eni).enablePrimaryIpv6(value));
    }

    private String create(Consumer<CreateNetworkInterfaceRequest.Builder> extra) {
        String eni = ec2.createNetworkInterface(request -> extra.accept(request.subnetId(subnet)))
                .networkInterface().networkInterfaceId();
        cleanup.register(() -> ec2.deleteNetworkInterface(request -> request.networkInterfaceId(eni)));
        return eni;
    }

    private List<String> addresses(String eni) {
        return ipv6(eni).stream().map(NetworkInterfaceIpv6Address::ipv6Address).toList();
    }

    private List<Boolean> primary(String eni) {
        return ipv6(eni).stream().map(NetworkInterfaceIpv6Address::isPrimaryIpv6).toList();
    }

    private List<NetworkInterfaceIpv6Address> ipv6(String eni) {
        return ec2.describeNetworkInterfaces(request -> request.networkInterfaceIds(eni)).networkInterfaces()
                .getFirst().ipv6Addresses();
    }
}
