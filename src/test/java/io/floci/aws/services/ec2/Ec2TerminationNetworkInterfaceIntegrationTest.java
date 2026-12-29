package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.testing.ContainerBackedEc2Profile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.InstanceNetworkInterface;
import software.amazon.awssdk.services.ec2.model.InstanceNetworkInterfaceSpecification;
import software.amazon.awssdk.services.ec2.model.NetworkInterface;
import software.amazon.awssdk.services.ec2.model.Reservation;
import software.amazon.awssdk.services.ec2.model.RunInstancesResponse;
import software.amazon.awssdk.services.ec2.model.Subnet;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

@QuarkusTest
@TestProfile(ContainerBackedEc2Profile.class)
class Ec2TerminationNetworkInterfaceIntegrationTest {
    @TestHTTPResource("/")
    URI endpoint;

    @InjectMock
    Ec2ContainerManager containerManager;

    @InjectMock
    Ec2VolumeBlockDeviceManager volumeDevices;

    @InjectMock
    AmiImageResolver amiImageResolver;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final Map<String, Runnable> pending = new ConcurrentHashMap<>();
    private final Map<String, Instance> ending = new ConcurrentHashMap<>();

    @BeforeEach
    void holdPhysicalTeardownUntilExplicitlyCompleted() {
        pending.clear();
        when(amiImageResolver.resolveImage(anyString())).thenReturn(ResolvedAmiImage.minimal("floci/base:latest"));
        doAnswer(call -> {
            call.<Instance>getArgument(0).setState(InstanceState.running());
            return null;
        }).when(containerManager).launch(any(), any(), any(), anyString(), any(), any(), any(), any(), any(), any());
        doAnswer(call -> {
            Instance instance = call.getArgument(0);
            Runnable callback = call.getArgument(1);
            if ("terminated".equals(instance.getState().getName())) {
                callback.run();
            } else {
                instance.setState(InstanceState.shuttingDown());
                ending.put(instance.getInstanceId(), instance);
                pending.putIfAbsent(instance.getInstanceId(), () -> {
                    instance.setState(InstanceState.terminated());
                    callback.run();
                });
            }
            return null;
        }).when(containerManager).terminate(any(Instance.class), any());
    }

    @ParameterizedTest
    @CsvSource({
        "us-east-1, true",
        "us-east-1, false",
        "us-gov-west-1, true",
        "us-gov-west-1, false"
    })
    void interfaceStaysAttachedUntilTheGuestHasStopped(String region, boolean deleteOnTermination)
            throws Exception {
        Ec2Client client = client("935000000001", region);
        Ec2Client foreign = client("935000000002", region);
        String vpc = client.createVpc(request -> request.cidrBlock("10.237.0.0/16")).vpc().vpcId();
        cleanup.register(() -> client.deleteVpc(request -> request.vpcId(vpc)));
        String group = client.createSecurityGroup(request -> request.vpcId(vpc)
                .groupName("termination-network-" + UUID.randomUUID()).description("teardown ordering"))
                .groupId();
        cleanup.register(() -> {
            if (client.describeSecurityGroups().securityGroups().stream()
                    .anyMatch(value -> group.equals(value.groupId()))) {
                client.deleteSecurityGroup(request -> request.groupId(group));
            }
        });
        String subnet = client.createSubnet(request -> request.vpcId(vpc).cidrBlock("10.237.0.0/24"))
                .subnet().subnetId();
        cleanup.register(() -> client.deleteSubnet(request -> request.subnetId(subnet)));
        RunInstancesResponse launch = client.runInstances(request -> request.imageId("ami-amazonlinux2023")
                .instanceType("t3.micro").minCount(1).maxCount(1)
                .networkInterfaces(InstanceNetworkInterfaceSpecification.builder().subnetId(subnet).groups(group)
                        .deviceIndex(0).deleteOnTermination(deleteOnTermination).build()));
        String instance = launch.instances().getFirst().instanceId();
        String eni = launch.instances().getFirst().networkInterfaces().getFirst().networkInterfaceId();
        cleanup.register(() -> {
            if (!interfaces(client, eni).isEmpty()) {
                client.deleteNetworkInterface(request -> request.networkInterfaceId(eni));
            }
        });
        cleanup.register(() -> {
            client.terminateInstances(request -> request.instanceIds(instance));
            Runnable callback = pending.remove(instance);
            if (callback != null) {
                callback.run();
            }
        });
        NetworkInterface before = interfaces(client, eni).getFirst();
        assertEquals("in-use", before.statusAsString());
        assertEquals(instance, before.attachment().instanceId());
        assertTrue(interfaces(foreign, eni).isEmpty());

        client.terminateInstances(request -> request.instanceIds(instance));
        client.terminateInstances(request -> request.instanceIds(instance));

        assertEquals("shutting-down", client.describeInstances(request -> request.instanceIds(instance))
                .reservations().getFirst().instances().getFirst().state().nameAsString());
        List<NetworkInterface> during = interfaces(client, eni);
        assertEquals(1, during.size(), "Physical teardown still owns this interface");
        assertEquals(before, during.getFirst(), "An in-flight teardown must preserve the attachment");
        assertDependency(client, group);

        ending.get(instance).setInterfacesFreed(true);
        NetworkInterface stopped = interfaces(client, eni).getFirst();
        List<String> listed = client.describeInstances(request -> request.instanceIds(instance)).reservations().getFirst()
                .instances().getFirst().networkInterfaces().stream()
                .map(InstanceNetworkInterface::networkInterfaceId).toList();
        List<Reservation> byInterface = client.describeInstances(request -> request.filters(Filter.builder()
                .name("network-interface.network-interface-id").values(eni).build())).reservations();
        if (deleteOnTermination) {
            assertEquals("available", stopped.statusAsString());
            assertNull(stopped.attachment());
            assertEquals(List.of(), listed);
            assertEquals(List.of(), byInterface);
        } else {
            assertEquals(before, stopped, "Another instance could take it before its address is free");
            assertEquals(List.of(eni), listed);
            assertEquals(1, byInterface.size());
        }
        assertDependency(client, group);
        Runnable callback = pending.remove(instance);
        assertNotNull(callback);
        // A plain worker has no HTTP request scope: the callback must restore its owner's account.
        try (ExecutorService worker = Executors.newSingleThreadExecutor()) {
            worker.submit(callback).get(10, TimeUnit.SECONDS);
        }

        assertEquals("terminated", client.describeInstances(request -> request.instanceIds(instance))
                .reservations().getFirst().instances().getFirst().state().nameAsString());
        if (deleteOnTermination) {
            assertTrue(interfaces(client, eni).isEmpty());
        } else {
            NetworkInterface retained = interfaces(client, eni).getFirst();
            assertEquals("available", retained.statusAsString());
            assertNull(retained.attachment());
            assertDependency(client, group);
            client.deleteNetworkInterface(request -> request.networkInterfaceId(eni));
        }
        assertTrue(interfaces(foreign, eni).isEmpty());
        client.deleteSecurityGroup(request -> request.groupId(group));
        assertTrue(client.describeSecurityGroups().securityGroups().stream()
                .noneMatch(value -> group.equals(value.groupId())));
        assertTrue(pending.isEmpty());
    }

    /** A client that finds an interface available may delete it, although it would go with its instance anyway. */
    @Test
    void aFreedInterfaceThatWasThereBeforeItsInstanceCanBeDeleted() throws Exception {
        Ec2Client client = client("935000000003", "us-east-1");
        String subnet = client.describeSubnets().subnets().getFirst().subnetId();
        String eni = client.createNetworkInterface(request -> request.subnetId(subnet)).networkInterface()
                .networkInterfaceId();
        String instance = client.runInstances(request -> request.imageId("ami-amazonlinux2023").instanceType("t3.micro")
                .minCount(1).maxCount(1).networkInterfaces(InstanceNetworkInterfaceSpecification.builder()
                        .networkInterfaceId(eni).deviceIndex(0).build())).instances().getFirst().instanceId();
        String attachment = interfaces(client, eni).getFirst().attachment().attachmentId();
        client.modifyNetworkInterfaceAttribute(request -> request.networkInterfaceId(eni)
                .attachment(change -> change.attachmentId(attachment).deleteOnTermination(true)));

        client.terminateInstances(request -> request.instanceIds(instance));
        Ec2Exception inUse = assertThrows(Ec2Exception.class,
                () -> client.deleteNetworkInterface(request -> request.networkInterfaceId(eni)));
        assertEquals("InvalidParameterValue", inUse.awsErrorDetails().errorCode());

        ending.get(instance).setInterfacesFreed(true);
        assertEquals("available", interfaces(client, eni).getFirst().statusAsString());
        client.deleteNetworkInterface(request -> request.networkInterfaceId(eni));
        pending.remove(instance).run();
        assertEquals(List.of(), interfaces(client, eni));
    }

    /**
     * A freed interface still has its security group, so the group is refused. Deleting the interface, as a client does
     * that finds it available, ends that before the instance is terminated.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aFreedInterfaceThatIsDeletedLetsGoOfItsSecurityGroup(boolean madeByTheLaunch) {
        Ec2Client client = client(madeByTheLaunch ? "935000000004" : "935000000005", "us-east-1");
        String vpc = client.createVpc(request -> request.cidrBlock("10.238.0.0/16")).vpc().vpcId();
        String subnet = client.createSubnet(request -> request.vpcId(vpc).cidrBlock("10.238.0.0/24")).subnet().subnetId();
        String group = client.createSecurityGroup(request -> request.vpcId(vpc).groupName("freed").description("freed"))
                .groupId();
        InstanceNetworkInterfaceSpecification.Builder wanted = InstanceNetworkInterfaceSpecification.builder().deviceIndex(0);
        if (madeByTheLaunch) {
            wanted.subnetId(subnet).groups(group);
        } else {
            wanted.networkInterfaceId(client.createNetworkInterface(request -> request.subnetId(subnet).groups(group))
                    .networkInterface().networkInterfaceId());
        }
        software.amazon.awssdk.services.ec2.model.Instance launched = client.runInstances(request -> request
                .imageId("ami-amazonlinux2023").instanceType("t3.micro").minCount(1).maxCount(1)
                .networkInterfaces(wanted.build())).instances().getFirst();
        String instance = launched.instanceId();
        String eni = launched.networkInterfaces().getFirst().networkInterfaceId();
        String attachment = interfaces(client, eni).getFirst().attachment().attachmentId();
        client.modifyNetworkInterfaceAttribute(request -> request.networkInterfaceId(eni)
                .attachment(change -> change.attachmentId(attachment).deleteOnTermination(true)));

        client.terminateInstances(request -> request.instanceIds(instance));
        assertRefused("InvalidParameterValue", () -> client.deleteNetworkInterface(request -> request.networkInterfaceId(eni)));
        assertDependency(client, group);

        ending.get(instance).setInterfacesFreed(true);
        assertEquals("available", interfaces(client, eni).getFirst().statusAsString());
        assertDependency(client, group);
        client.deleteNetworkInterface(request -> request.networkInterfaceId(eni));

        assertEquals(List.of(), interfaces(client, eni));
        assertRefused("InvalidNetworkInterfaceID.NotFound",
                () -> client.deleteNetworkInterface(request -> request.networkInterfaceId(eni)));
        assertRefused("InvalidIPAddress.InUse", () -> client.createNetworkInterface(request -> request.subnetId(subnet)
                .privateIpAddress(launched.privateIpAddress())));
        client.deleteSecurityGroup(request -> request.groupId(group));
        assertEquals("shutting-down", client.describeInstances(request -> request.instanceIds(instance))
                .reservations().getFirst().instances().getFirst().state().nameAsString());

        pending.remove(instance).run();
        assertEquals(List.of(), interfaces(client, eni));
        client.deleteSubnet(request -> request.subnetId(subnet));
        client.deleteVpc(request -> request.vpcId(vpc));
    }

    /** The account whose instance uses another account's interface can't delete that, not even once it is free. */
    @Test
    void onlyItsOwnerDeletesAFreedInterface() {
        Ec2Client owner = client("935000000006", "us-east-1");
        Ec2Client borrower = client("935000000007", "us-east-1");
        Subnet subnet = owner.describeSubnets().subnets().getFirst();
        String eni = owner.createNetworkInterface(request -> request.subnetId(subnet.subnetId())).networkInterface()
                .networkInterfaceId();
        owner.createNetworkInterfacePermission(request -> request.networkInterfaceId(eni).awsAccountId("935000000007")
                .permission("INSTANCE-ATTACH"));
        String instance = borrower.runInstances(request -> request.imageId("ami-amazonlinux2023").instanceType("t3.micro")
                .minCount(1).maxCount(1).placement(place -> place.availabilityZone(subnet.availabilityZone())))
                .instances().getFirst().instanceId();
        String attachment = borrower.attachNetworkInterface(request -> request.networkInterfaceId(eni).instanceId(instance)
                .deviceIndex(1)).attachmentId();
        owner.modifyNetworkInterfaceAttribute(request -> request.networkInterfaceId(eni)
                .attachment(change -> change.attachmentId(attachment).deleteOnTermination(true)));

        borrower.terminateInstances(request -> request.instanceIds(instance));
        assertRefused("InvalidNetworkInterfaceID.NotFound",
                () -> borrower.deleteNetworkInterface(request -> request.networkInterfaceId(eni)));
        ending.get(instance).setInterfacesFreed(true);
        assertRefused("InvalidNetworkInterfaceID.NotFound",
                () -> borrower.deleteNetworkInterface(request -> request.networkInterfaceId(eni)));
        assertEquals(1, interfaces(owner, eni).size());

        owner.deleteNetworkInterface(request -> request.networkInterfaceId(eni));
        assertEquals(List.of(), interfaces(owner, eni));
        pending.remove(instance).run();
        assertEquals(List.of(), interfaces(owner, eni));
    }

    private Ec2Client client(String account, String region) {
        Ec2Client client = Ec2Client.builder().endpointOverride(endpoint).region(Region.of(region))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(account, "test")))
                .httpClientBuilder(UrlConnectionHttpClient.builder()).build();
        cleanup.register(client::close);
        return client;
    }

    private static List<NetworkInterface> interfaces(Ec2Client client, String id) {
        return client.describeNetworkInterfaces().networkInterfaces().stream()
                .filter(value -> id.equals(value.networkInterfaceId())).toList();
    }

    private static void assertDependency(Ec2Client client, String group) {
        assertRefused("DependencyViolation", () -> client.deleteSecurityGroup(request -> request.groupId(group)));
    }

    private static void assertRefused(String code, Executable call) {
        assertEquals(code, assertThrows(Ec2Exception.class, call).awsErrorDetails().errorCode());
    }
}
