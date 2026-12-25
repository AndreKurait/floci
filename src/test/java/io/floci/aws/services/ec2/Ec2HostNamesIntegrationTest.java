package io.floci.aws.services.ec2;

import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.core.common.dns.DnsRecord;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.DefaultTargetCapacityType;
import software.amazon.awssdk.services.ec2.model.FleetType;
import software.amazon.awssdk.services.ec2.model.HostnameType;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.ec2.model.ModifyPrivateDnsNameOptionsRequest;
import software.amazon.awssdk.services.ec2.model.RunInstancesRequest;

import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An instance's private host names, after its address and after its ID, and what the second resolves to. */
@QuarkusTest
class Ec2HostNamesIntegrationTest {

    private static final String ACCOUNT = "555566668175";
    private static final String OTHER_ACCOUNT = "555566668176";
    private static final Region REGION = Region.US_WEST_2;
    private static final String DOMAIN = ".us-west-2.compute.internal";
    private static final int A = 1;
    private static final int AAAA = 28;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    Ec2ResourceNameDnsRecordSource names;

    private Ec2Client ec2;
    private String vpc;
    private String subnet;

    @BeforeEach
    void network() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, REGION);
        cleanup.register(ec2::close);
        vpc = ec2.createVpc(request -> request.cidrBlock("10.175.0.0/16").amazonProvidedIpv6CidrBlock(true))
                .vpc().vpcId();
        cleanup.register(() -> ec2.deleteVpc(request -> request.vpcId(vpc)));
        String vpcBlock = ec2.describeVpcs(request -> request.vpcIds(vpc)).vpcs().getFirst()
                .ipv6CidrBlockAssociationSet().getFirst().ipv6CidrBlock();
        subnet = ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock("10.175.0.0/24")
                .ipv6CidrBlock(IpamCidrs.firstBlock(vpcBlock, 64))).subnet().subnetId();
        cleanup.register(() -> ec2.deleteSubnet(request -> request.subnetId(subnet)));
    }

    @Test
    void anInstanceIsNamedAfterItsAddressUnlessTheLaunchSaysItsId() {
        Instance byAddress = run(request -> { });
        assertEquals("ip-" + byAddress.privateIpAddress().replace('.', '-') + DOMAIN, byAddress.privateDnsName());
        assertOptions("ip-name", false, false, byAddress);

        Instance byId = run(request -> request.privateDnsNameOptions(options -> options
                .hostnameType(HostnameType.RESOURCE_NAME).enableResourceNameDnsARecord(true)));
        assertEquals(byId.instanceId() + DOMAIN, byId.privateDnsName());
        assertOptions("resource-name", true, false, byId);
        // The interface is still named after its address.
        assertEquals("ip-" + byId.privateIpAddress().replace('.', '-') + DOMAIN,
                byId.networkInterfaces().getFirst().privateDnsName());

        assertEquals(List.of(byId.instanceId()), found("private-dns-name", byId.privateDnsName()));
        assertEquals(List.of(byId.instanceId()), found("private-dns-name-options.hostname-type", "resource-name"));
        assertEquals(List.of(byAddress.instanceId()),
                found("private-dns-name-options.enable-resource-name-dns-a-record", "false"));
        assertAwsError("InvalidParameterValue", 400, () -> run(request -> request.privateDnsNameOptions(
                options -> options.hostnameType("host-name"))));
    }

    @Test
    void whatTheLaunchLeavesOutComesFromItsTemplateAndThenFromTheSubnet() {
        ec2.modifySubnetAttribute(request -> request.subnetId(subnet)
                .privateDnsHostnameTypeOnLaunch(HostnameType.RESOURCE_NAME));
        ec2.modifySubnetAttribute(request -> request.subnetId(subnet)
                .enableResourceNameDnsARecordOnLaunch(value -> value.value(true)));
        Instance bySubnet = run(request -> { });
        assertOptions("resource-name", true, false, bySubnet);
        assertEquals(bySubnet.instanceId() + DOMAIN, bySubnet.privateDnsName());

        String template = ec2.createLaunchTemplate(request -> request.launchTemplateName("host-names")
                .launchTemplateData(data -> data.imageId("ami-amazonlinux2023").instanceType(InstanceType.T3_SMALL)
                        .privateDnsNameOptions(options -> options.enableResourceNameDnsAAAARecord(true)
                                .hostnameType(HostnameType.IP_NAME))))
                .launchTemplate().launchTemplateId();
        cleanup.register(() -> ec2.deleteLaunchTemplate(request -> request.launchTemplateId(template)));
        assertOptions("ip-name", true, true, run(request -> request
                .launchTemplate(from -> from.launchTemplateId(template))));
        assertOptions("resource-name", true, true, run(request -> request
                .launchTemplate(from -> from.launchTemplateId(template))
                .privateDnsNameOptions(options -> options.hostnameType(HostnameType.RESOURCE_NAME))));

        String launched = ec2.createFleet(request -> request.type(FleetType.INSTANT)
                .targetCapacitySpecification(capacity -> capacity.totalTargetCapacity(1)
                        .defaultTargetCapacityType(DefaultTargetCapacityType.ON_DEMAND))
                .launchTemplateConfigs(config -> config
                        .launchTemplateSpecification(from -> from.launchTemplateId(template).version("1"))
                        .overrides(override -> override.subnetId(subnet))))
                .instances().getFirst().instanceIds().getFirst();
        cleanup.register(() -> ec2.terminateInstances(request -> request.instanceIds(launched)));
        assertOptions("ip-name", true, true, described(launched));

        // "Changing the subnet settings doesn't change the configuration of EC2 instances that are already launched".
        ec2.modifySubnetAttribute(request -> request.subnetId(subnet)
                .privateDnsHostnameTypeOnLaunch(HostnameType.IP_NAME));
        assertOptions("resource-name", true, false, described(bySubnet.instanceId()));
    }

    @Test
    void theHostnameTypeChangesOnlyWhileTheInstanceIsStopped() {
        Instance launched = run(request -> { });
        String id = launched.instanceId();

        assertAwsError("IncorrectInstanceState", 400,
                () -> modify(id, options -> options.privateDnsHostnameType(HostnameType.RESOURCE_NAME)
                        .enableResourceNameDnsARecord(true)));
        assertOptions("ip-name", false, false, described(id));
        modify(id, options -> options.privateDnsHostnameType(HostnameType.IP_NAME).enableResourceNameDnsARecord(true));
        assertOptions("ip-name", true, false, described(id));
        modify(id, options -> options.enableResourceNameDnsAAAARecord(true));
        assertOptions("ip-name", true, true, described(id));

        ec2.stopInstances(request -> request.instanceIds(id));
        assertAwsError("DryRunOperation", 412, () -> modify(id, options -> options
                .privateDnsHostnameType(HostnameType.RESOURCE_NAME).dryRun(true)));
        assertAwsError("InvalidParameterValue", 400,
                () -> modify(id, options -> options.privateDnsHostnameType("host-name")));
        assertEquals(launched.privateDnsName(), described(id).privateDnsName());
        modify(id, options -> options.privateDnsHostnameType(HostnameType.RESOURCE_NAME)
                .enableResourceNameDnsAAAARecord(false));
        assertOptions("resource-name", true, false, described(id));
        assertEquals(id + DOMAIN, described(id).privateDnsName());

        assertAwsError("InvalidInstanceID.NotFound", 400, () -> modify("i-0123456789abcdef0",
                options -> options.enableResourceNameDnsARecord(true)));
    }

    @Test
    void theNameAfterTheIdResolvesInTheVpcToWhatTheOptionsSay() {
        Instance launched = run(request -> request.ipv6AddressCount(1));
        String name = launched.instanceId() + DOMAIN;
        assertEquals(List.of(), answered(name, A, vpc));
        assertEquals(List.of(), answered(name, AAAA, vpc));

        modify(launched.instanceId(), options -> options.enableResourceNameDnsARecord(true));
        assertEquals(List.of(launched.privateIpAddress()), answered(name, A, vpc));
        assertEquals(List.of(), answered(name, AAAA, vpc));
        modify(launched.instanceId(), options -> options.enableResourceNameDnsAAAARecord(true));
        assertEquals(List.of(launched.networkInterfaces().getFirst().ipv6Addresses().getFirst().ipv6Address()),
                answered(name.toUpperCase(), AAAA, vpc));
        assertEquals(List.of(), answered(name, 16, vpc));

        // Its VPC's participants see it too; nobody else does.
        assertTrue(names.resolve(name, A, new ClientVpc(OTHER_ACCOUNT, REGION.id(), vpc)).isPresent());
        assertEquals(Optional.empty(), names.resolve(name, A, new ClientVpc(ACCOUNT, REGION.id(), "vpc-other")));
        assertEquals(Optional.empty(), names.resolve(name, A, null));
        assertEquals(Optional.empty(), names.resolve(launched.instanceId() + ".ec2.internal", A,
                new ClientVpc(ACCOUNT, REGION.id(), vpc)));
        assertEquals(Optional.empty(), names.resolve(launched.privateDnsName(), A,
                new ClientVpc(ACCOUNT, REGION.id(), vpc)));

        ec2.terminateInstances(request -> request.instanceIds(launched.instanceId()));
        assertEquals(Optional.empty(), names.resolve(name, A, new ClientVpc(ACCOUNT, REGION.id(), vpc)));
    }

    private List<String> answered(String name, int type, String from) {
        DnsAnswer answer = names.resolve(name, type, new ClientVpc(ACCOUNT, REGION.id(), from)).orElseThrow();
        assertTrue(answer.nameExists());
        return answer.records().stream().map(record -> ((DnsRecord.Address) record).value()).toList();
    }

    private void modify(String instanceId, Consumer<ModifyPrivateDnsNameOptionsRequest.Builder> change) {
        ec2.modifyPrivateDnsNameOptions(request -> {
            request.instanceId(instanceId);
            change.accept(request);
        });
    }

    private static void assertOptions(String hostnameType, boolean aRecord, boolean aaaaRecord, Instance instance) {
        assertEquals(hostnameType, instance.privateDnsNameOptions().hostnameTypeAsString());
        assertEquals(aRecord, instance.privateDnsNameOptions().enableResourceNameDnsARecord());
        assertEquals(aaaaRecord, instance.privateDnsNameOptions().enableResourceNameDnsAAAARecord());
    }

    private Instance run(Consumer<RunInstancesRequest.Builder> specific) {
        String id = ec2.runInstances(request -> {
            request.imageId("ami-amazonlinux2023").instanceType(InstanceType.T3_SMALL).minCount(1).maxCount(1)
                    .subnetId(subnet);
            specific.accept(request);
        }).instances().getFirst().instanceId();
        cleanup.register(() -> ec2.terminateInstances(request -> request.instanceIds(id)));
        return described(id);
    }

    private Instance described(String instanceId) {
        return ec2.describeInstances(request -> request.instanceIds(instanceId)).reservations().getFirst().instances()
                .getFirst();
    }

    /** The IDs of the instances of this test's subnet that the filter lets through. */
    private List<String> found(String filter, String value) {
        return ec2.describeInstances(request -> request.filters(each -> each.name(filter).values(value),
                        each -> each.name("subnet-id").values(subnet))).reservations().stream()
                .flatMap(reservation -> reservation.instances().stream()).map(Instance::instanceId).toList();
    }
}
