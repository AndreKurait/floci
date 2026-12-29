package io.floci.aws.services.ec2.net;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.NetworkNamespaceLease;
import io.floci.aws.services.ec2.AmiImageResolver;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.ResolvedAmiImage;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.SecurityGroupNftCompiler;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.testing.DockerAvailability;
import io.floci.core.docker.ContainerExec;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.UserIdGroupPair;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * Real packets through a hot-attached interface of another, overlapping VPC in a protected namespace:
 * the attached interface's own security groups admit and deny on its device, replies leave through it,
 * and the instance reaches that VPC only through it, while its primary interface's rules stay as they were.
 */
@QuarkusTest
@TestProfile(VpcHotAttachAcrossAddressSpacesPacketIntegrationTest.IsolatedHotAttach.class)
@Timeout(300)
class VpcHotAttachAcrossAddressSpacesPacketIntegrationTest {
    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String SERVICE = "hot-attach-packet-test";

    public static class IsolatedHotAttach implements QuarkusTestProfile {
        private static final String NAMESPACE = "hot-attach-" + UUID.randomUUID();

        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(Map.of(
                    "floci.services.ec2.mock", "false",
                    "floci.services.ec2.vpc-networks.enabled", "true",
                    "floci.services.ec2.vpc-networks.isolate-address-spaces", "true",
                    "floci.services.ec2.vpc-networks.hot-attach-across-address-spaces", "true",
                    "floci.services.ec2.aws-faithful-private-ip", "true",
                    "floci.network.security-group-enforcement.enabled", "true",
                    "floci.network.vpc-routing.enabled", "true",
                    "floci.docker.resource-namespace", NAMESPACE));
            String dnsAddress = System.getenv("FLOCI_TEST_HOST_DNS_ADDRESS");
            if (dnsAddress != null && !dnsAddress.isBlank()) {
                overrides.put("floci.dns.listen-address", dnsAddress);
            }
            return overrides;
        }
    }

    @InjectMock AmiImageResolver imageResolver;
    @Inject EmulatorConfig config;
    @Inject DockerClient docker;
    @Inject ContainerLifecycleManager lifecycle;
    @Inject Ec2Service service;
    @Inject VpcNetworkManager networks;
    @Inject SecurityGroupFirewallManager firewall;
    @Inject VpcRoutingManager routing;
    @TestHTTPResource URI endpoint;
    private final Deque<Executable> cleanup = new ArrayDeque<>();

    @BeforeEach
    void prepare() throws InterruptedException {
        assumeTrue(DockerAvailability.isAvailable(), "Docker is required for hot-attach packets");
    }

    @AfterEach
    void retireOwnedResources() {
        assertAll("Hot-attach packet resources", cleanup);
        assertTrue(docker.listContainersCmd().withShowAll(true).withLabelFilter(Map.of(
                ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config),
                ContainerStorageHelper.SERVICE_LABEL, SERVICE)).exec().isEmpty());
    }

    private record Vpc(String account, Ec2Client client, String vpcId, String subnetId) {}

    private record Member(String helper, String eni, String address, String transport) {}

    private Vpc vpc(String account, String cidr, String subnetCidr) {
        Ec2Client ec2 = Ec2Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(account, "test")))
                .httpClientBuilder(UrlConnectionHttpClient.builder()).build();
        cleanup.addFirst(ec2::close);
        String vpc = ec2.createVpc(request -> request.cidrBlock(cidr)).vpc().vpcId();
        cleanup.addFirst(() -> ec2.deleteVpc(request -> request.vpcId(vpc)));
        String subnet = ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock(subnetCidr)
                .availabilityZone("us-east-1a")).subnet().subnetId();
        cleanup.addFirst(() -> ec2.deleteSubnet(request -> request.subnetId(subnet)));
        return new Vpc(account, ec2, vpc, subnet);
    }

    /** A group whose members accept each other; every group keeps the default all-egress rule. */
    private String group(Vpc vpc, String name) {
        Ec2Client ec2 = vpc.client();
        String group = ec2.createSecurityGroup(request -> request.vpcId(vpc.vpcId()).groupName(name)
                .description("Hot-attach packet test")).groupId();
        cleanup.addFirst(() -> ec2.deleteSecurityGroup(request -> request.groupId(group)));
        ec2.authorizeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(IpPermission.builder()
                .ipProtocol("-1").userIdGroupPairs(UserIdGroupPair.builder().groupId(group).build()).build()));
        return group;
    }

    private String eni(Vpc vpc, String group, String address) {
        Ec2Client ec2 = vpc.client();
        String eni = ec2.createNetworkInterface(request -> request.subnetId(vpc.subnetId()).groups(group)
                .privateIpAddress(address)).networkInterface().networkInterfaceId();
        cleanup.addFirst(() -> ec2.deleteNetworkInterface(request -> request.networkInterfaceId(eni)));
        RequestScopes.runAs(vpc.account(), REGION, () -> service.holdNetworkInterfaceForService(REGION, eni));
        cleanup.addFirst(() -> RequestScopes.runAs(vpc.account(), REGION,
                () -> service.releaseNetworkInterfaceFromService(REGION, eni)));
        return eni;
    }

    private NetworkInterface describe(Vpc vpc, String eni) {
        return RequestScopes.callAs(vpc.account(), REGION, () -> service.describeNetworkInterfaces(REGION, List.of(eni),
                Map.of()).networkInterfaces().getFirst());
    }

    private List<SecurityGroup> groups(Vpc vpc, String group) {
        return RequestScopes.callAs(vpc.account(), REGION,
                () -> service.describeSecurityGroups(REGION, List.of(group), List.of(), Map.of()));
    }

    /** A protected namespace whose only interface is {@code eni} in {@code vpc}. */
    private Member member(Vpc vpc, String group, String address) {
        String eni = eni(vpc, group, address);
        SecurityGroupFirewallManager.Namespace namespace = RequestScopes.callAs(vpc.account(), REGION,
                () -> firewall.createNamespace(SERVICE, UUID.randomUUID().toString(), vpc.account(), REGION,
                        Optional.empty(), Map.of()));
        String helper = namespace.helperId();
        NetworkNamespaceLease lease = new NetworkNamespaceLease(helper, docker.inspectContainerCmd(helper).exec().getName());
        cleanup.addFirst(() -> RequestScopes.runAs(vpc.account(), REGION, () -> {
            lease.requireUnused(docker);
            firewall.unregister(eni);
            lifecycle.removeIfExistsStrict(helper);
            routing.unregister(vpc.account(), REGION, eni);
        }));
        RequestScopes.runAs(vpc.account(), REGION, () -> {
            assertTrue(networks.attach(REGION, vpc.vpcId(), vpc.subnetId(), helper, address).isPresent());
            firewall.register(new SecurityGroupNftCompiler.Endpoint(vpc.account(), REGION, vpc.vpcId(), eni, address,
                    namespace.transportAddress(), Set.of(group), groups(vpc, group), List.of(), false, Set.of(address)),
                    helper, Map.of());
        });
        return new Member(helper, eni, address, namespace.transportAddress());
    }

    @ParameterizedTest
    @ValueSource(strings = {ACCOUNT, "222222222222"})
    void sdkAttachAndInterfaceOwnerDetachChangeTheRunningGuest(String interfaceOwner) {
        when(imageResolver.resolveImage(any())).thenReturn(ResolvedAmiImage.minimal("alpine:3.21"));
        Vpc home = vpc(ACCOUNT, "10.88.0.0/16", "10.88.1.0/24");
        Vpc customer = vpc(interfaceOwner, "10.88.0.0/16", "10.88.2.0/24");
        String homeGroup = group(home, "sdk-home");
        String customerGroup = group(customer, "sdk-customer");
        String eni = customer.client().createNetworkInterface(request -> request.subnetId(customer.subnetId())
                .groups(customerGroup).privateIpAddress("10.88.2.10")).networkInterface().networkInterfaceId();
        cleanup.addFirst(() -> customer.client().deleteNetworkInterface(request -> request.networkInterfaceId(eni)));
        if (!ACCOUNT.equals(interfaceOwner)) {
            String permission = customer.client().createNetworkInterfacePermission(request ->
                    request.networkInterfaceId(eni).awsAccountId(ACCOUNT).permission("INSTANCE-ATTACH"))
                    .interfacePermission().networkInterfacePermissionId();
            cleanup.addFirst(() -> customer.client().deleteNetworkInterfacePermission(request ->
                    request.networkInterfacePermissionId(permission).force(true)));
        }
        String instanceId = home.client().runInstances(request -> request.imageId("ami-1234567890abcdef0")
                .instanceType("t3.micro").minCount(1).maxCount(1).subnetId(home.subnetId())
                .securityGroupIds(homeGroup)).instances().getFirst().instanceId();
        cleanup.addFirst(() -> {
            home.client().terminateInstances(request -> request.instanceIds(instanceId));
            await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> assertEquals("terminated",
                    home.client().describeInstances(request -> request.instanceIds(instanceId))
                            .reservations().getFirst().instances().getFirst().state().nameAsString()));
        });
        await().atMost(Duration.ofSeconds(120)).untilAsserted(() -> assertEquals("running",
                home.client().describeInstances(request -> request.instanceIds(instanceId))
                        .reservations().getFirst().instances().getFirst().state().nameAsString()));
        String guest = service.findInstanceForAccount(ACCOUNT, REGION, instanceId).orElseThrow().getDockerContainerId();
        String helper = docker.inspectContainerCmd(guest).exec().getHostConfig().getNetworkMode()
                .substring("container:".length());
        String own = home.client().describeInstances(request -> request.instanceIds(instanceId))
                .reservations().getFirst().instances().getFirst().privateIpAddress();
        String primary = execute(guest, "ip", "-o", "-4", "address", "show", "dev", "eth0").stdout();
        assertTrue(primary.contains(" " + own + "/24 "), "the primary interface is eth0, as on EC2: " + primary);
        String metadata = execute(guest, "ip", "-4", "route", "get", "169.254.169.254").stdout();
        assertTrue(metadata.contains(" dev eth1 "), "the way to the metadata is the control network's: " + metadata);
        String attachment = home.client().attachNetworkInterface(request -> request.networkInterfaceId(eni)
                .instanceId(instanceId).deviceIndex(1)).attachmentId();
        boolean[] detached = {false};
        cleanup.addFirst(() -> {
            if (!detached[0]) {
                customer.client().detachNetworkInterface(request -> request.attachmentId(attachment).force(true));
            }
        });
        // The call does not wait for the device.
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> assertEquals("attached",
                customer.client().describeNetworkInterfaces(request -> request.networkInterfaceIds(eni))
                        .networkInterfaces().getFirst().attachment().statusAsString()));
        String mac = customer.client().describeNetworkInterfaces(request -> request.networkInterfaceIds(eni))
                .networkInterfaces().getFirst().macAddress();
        String addresses = execute(helper, "ip", "-o", "address").stdout();
        assertTrue(addresses.contains("10.88.2.10/24"), addresses);
        String links = execute(helper, "ip", "-o", "link").stdout();
        assertTrue(links.toLowerCase().contains(mac.toLowerCase()), links);
        assertEquals(instanceId, customer.client().describeNetworkInterfaces(request -> request.networkInterfaceIds(eni))
                .networkInterfaces().getFirst().attachment().instanceId());
        customer.client().detachNetworkInterface(request -> request.attachmentId(attachment).force(true));
        detached[0] = true;
        assertEquals("available", customer.client().describeNetworkInterfaces(request -> request.networkInterfaceIds(eni))
                .networkInterfaces().getFirst().statusAsString());
        assertFalse(execute(helper, "ip", "-o", "address").stdout().contains("10.88.2.10/24"));
        assertFalse(execute(helper, "ip", "-o", "link").stdout().toLowerCase().contains(mac.toLowerCase()));
        assertTrue(execute(helper, "ip", "-o", "address").stdout().contains("10.88.1."));
    }

    @ParameterizedTest
    @ValueSource(strings = {ACCOUNT, "222222222222"})
    void anAttachedInterfaceOfAnOverlappingVpcIsItsOwnDeviceWithItsOwnGroups(String customerAccount) {
        Vpc home = vpc(ACCOUNT, "10.87.0.0/16", "10.87.1.0/24");
        Vpc customer = vpc(customerAccount, "10.87.0.0/16", "10.87.2.0/24");
        String homeGroup = group(home, "home");
        String customerGroup = group(customer, "customer");
        String strangerGroup = group(customer, "stranger");
        Member instance = member(home, homeGroup, "10.87.1.10");
        Member client = member(customer, customerGroup, "10.87.2.20");
        Member stranger = member(customer, strangerGroup, "10.87.2.30");
        String attachedEni = eni(customer, customerGroup, "10.87.2.10");
        NetworkInterface attached = describe(customer, attachedEni);
        // The peers that joined after the instance changed none of its verdicts, so its policy was not written for them.
        // The device's policy is written in full: compare it with a full one, which names them too.
        firewall.reconcileAll();
        String primaryRules = execute(instance.helper(), "nft", "list", "chain", "inet", "floci_sg", "ingress").stdout();

        String device = attach(instance, customer, customerGroup, attached, "10.87.2.10");

        assertEquals(Optional.of(device), RequestScopes.callAs(ACCOUNT, REGION,
                () -> networks.restoreInterfaceAcrossAddressSpaces(REGION, customer.vpcId(), customer.subnetId(),
                        instance.helper(), "10.87.2.10", attached.getMacAddress(), customerAccount)));

        // The device carries the interface's own MAC and address.
        String link = execute(instance.helper(), "ip", "-o", "address", "show", "dev", device).stdout();
        assertTrue(link.contains("inet 10.87.2.10/24"), link);
        assertTrue(execute(instance.helper(), "cat", "/sys/class/net/" + device + "/address").stdout().trim()
                .equalsIgnoreCase(attached.getMacAddress()));

        listen(instance.helper(), "10.87.2.10", 8080);
        listen(client.helper(), "10.87.2.20", 9090);
        // The attached interface's group admits its member and nobody else of its VPC.
        assertEquals("ok", request(client.helper(), null, "10.87.2.10", 8080).stdout());
        assertNotEquals(0, request(stranger.helper(), null, "10.87.2.10", 8080).exitCode());
        // Replies to the attached address leave through its device; the overlapping range stays the home VPC's.
        assertTrue(execute(instance.helper(), "ip", "-4", "route", "get", "10.87.2.20", "from", "10.87.2.10").stdout()
                .contains(" dev " + device + " "));
        assertFalse(execute(instance.helper(), "ip", "-4", "route", "get", "10.87.2.20").stdout()
                .contains(" dev " + device + " "));
        // The instance reaches the customer VPC from its attached address only.
        assertEquals("ok", request(instance.helper(), "10.87.2.10", "10.87.2.20", 9090).stdout());
        assertNotEquals(0, request(instance.helper(), null, "10.87.2.20", 9090).exitCode());
        // The primary interface's own rules are the ones it had, entered after the device's jump.
        String withDevice = execute(instance.helper(), "nft", "list", "chain", "inet", "floci_sg", "ingress").stdout();
        assertEquals(strip(primaryRules), strip(withDevice.lines()
                .filter(line -> !line.contains("\"" + device + "\"") && !line.contains("10.87.2.10")).toList()));

        detach();

        assertNotEquals(0, request(client.helper(), null, "10.87.2.10", 8080).exitCode());
        assertFalse(execute(instance.helper(), "ip", "-o", "link").stdout().toLowerCase()
                .contains(attached.getMacAddress().toLowerCase()));
        assertTrue(execute(instance.helper(), "ip", "-4", "rule").stdout().lines()
                .noneMatch(line -> line.contains("10.87.2.10")));
    }

    /** A range that the primary interface's route table does not keep: the attached interface's own one decides. */
    @Test
    void anAttachedInterfaceAnswersInAVpcOfAnotherRange() {
        Vpc home = vpc(ACCOUNT, "10.89.0.0/16", "10.89.1.0/24");
        Vpc customer = vpc("222222222222", "10.97.0.0/16", "10.97.2.0/24");
        String customerGroup = group(customer, "customer");
        Member instance = member(home, group(home, "home"), "10.89.1.10");
        Member client = member(customer, customerGroup, "10.97.2.20");
        NetworkInterface attached = describe(customer, eni(customer, customerGroup, "10.97.2.10"));
        String device = attach(instance, customer, customerGroup, attached, "10.97.2.10");
        listen(instance.helper(), "10.97.2.10", 8080);
        listen(client.helper(), "10.97.2.20", 9090);

        assertEquals("ok", request(client.helper(), null, "10.97.2.10", 8080).stdout());
        assertEquals("ok", request(instance.helper(), "10.97.2.10", "10.97.2.20", 9090).stdout());
        String rule = "oifname \"" + device + "\" ip daddr 10.97.0.0/16";
        assertTrue(execute(instance.helper(), "nft", "list", "chain", "inet", "floci_vpc_routes", "egress").stdout()
                .contains(rule));

        detach();

        assertFalse(execute(instance.helper(), "nft", "list", "chain", "inet", "floci_vpc_routes", "egress").stdout()
                .contains(rule));
    }

    /**
     * A subnet that the attached interface's route table sends to an appliance, in a VPC of the instance's own range:
     * nothing goes straight to it by the device, though the local routes of both VPCs hold it.
     */
    @Test
    void aSubnetRoutedToAnApplianceIsNotReachedDirectlyByTheAttachedDevice() {
        Vpc home = vpc(ACCOUNT, "10.86.0.0/16", "10.86.1.0/24");
        Vpc customer = vpc("222222222222", "10.86.0.0/16", "10.86.2.0/24");
        String customerGroup = group(customer, "customer");
        String inspected = customer.client().createSubnet(request -> request.vpcId(customer.vpcId())
                .cidrBlock("10.86.3.0/24").availabilityZone("us-east-1a")).subnet().subnetId();
        cleanup.addFirst(() -> customer.client().deleteSubnet(request -> request.subnetId(inspected)));
        Member instance = member(home, group(home, "home"), "10.86.1.10");
        Member neighbor = member(customer, customerGroup, "10.86.2.20");
        Member server = member(new Vpc(customer.account(), customer.client(), customer.vpcId(), inspected),
                customerGroup, "10.86.3.20");
        NetworkInterface attached = describe(customer, eni(customer, customerGroup, "10.86.2.10"));
        attach(instance, customer, customerGroup, attached, "10.86.2.10");
        listen(neighbor.helper(), "10.86.2.20", 9090);
        listen(server.helper(), "10.86.3.20", 9090);
        assertEquals("ok", request(instance.helper(), "10.86.2.10", "10.86.3.20", 9090).stdout());
        String table = customer.client().describeRouteTables(request -> request.filters(filter ->
                filter.name("vpc-id").values(customer.vpcId()))).routeTables().getFirst().routeTableId();

        customer.client().createRoute(request -> request.routeTableId(table).destinationCidrBlock("10.86.3.0/24")
                .networkInterfaceId(neighbor.eni()));
        cleanup.addFirst(() -> customer.client().deleteRoute(request -> request.routeTableId(table)
                .destinationCidrBlock("10.86.3.0/24")));

        assertNotEquals(0, request(instance.helper(), "10.86.2.10", "10.86.3.20", 9090).exitCode());
        assertEquals("ok", request(instance.helper(), "10.86.2.10", "10.86.2.20", 9090).stdout());
    }

    /**
     * The device while Docker has added it and no policy names it yet, and again once its policy is withdrawn. All that
     * the primary interface's rules know lets it out: its group sends anywhere, and its VPC has the same range.
     */
    @Test
    void nothingPassesByADeviceThatNoPolicyNames() {
        Vpc home = vpc(ACCOUNT, "10.85.0.0/16", "10.85.1.0/24");
        Vpc customer = vpc("222222222222", "10.85.0.0/16", "10.85.2.0/24");
        String customerGroup = group(customer, "customer");
        customer.client().authorizeSecurityGroupIngress(request -> request.groupId(customerGroup)
                .ipPermissions(anyAddress()));
        Member instance = member(home, group(home, "home"), "10.85.1.10");
        Member neighbor = member(customer, customerGroup, "10.85.2.20");
        NetworkInterface attached = describe(customer, eni(customer, customerGroup, "10.85.2.10"));
        listen(neighbor.helper(), "10.85.2.20", 9090);

        String device = connect(instance, customer, attached, "10.85.2.10");
        assertNotEquals(0, request(instance.helper(), "10.85.2.10", "10.85.2.20", 9090).exitCode());

        protect(instance, customer, customerGroup, attached, "10.85.2.10", device);
        assertEquals("ok", request(instance.helper(), "10.85.2.10", "10.85.2.20", 9090).stdout());

        RequestScopes.runAs(ACCOUNT, REGION,
                () -> firewall.detachDevice(instance.eni(), attached.getNetworkInterfaceId()));
        assertNotEquals(0, request(instance.helper(), "10.85.2.10", "10.85.2.20", 9090).exitCode());
    }

    /**
     * A connection open since the groups of an attached interface accepted it, once the address is attached again with a
     * group that lets nothing out. It carries nothing more, though both of its ends keep it open.
     */
    @Test
    void aConnectionDoesNotOutliveTheAttachmentThatOpenedIt() {
        Vpc home = vpc(ACCOUNT, "10.84.0.0/16", "10.84.1.0/24");
        Vpc customer = vpc("222222222222", "10.84.0.0/16", "10.84.2.0/24");
        String customerGroup = group(customer, "customer");
        customer.client().authorizeSecurityGroupIngress(request -> request.groupId(customerGroup)
                .ipPermissions(anyAddress()));
        String silent = group(customer, "silent");
        customer.client().revokeSecurityGroupEgress(request -> request.groupId(silent).ipPermissions(anyAddress()));
        Member instance = member(home, group(home, "home"), "10.84.1.10");
        Member neighbor = member(customer, customerGroup, "10.84.2.20");
        NetworkInterface attached = describe(customer, eni(customer, customerGroup, "10.84.2.10"));
        attach(instance, customer, customerGroup, attached, "10.84.2.10");
        assertEquals(0, execute(neighbor.helper(), "sh", "-c",
                "socat TCP4-LISTEN:9091,bind=10.84.2.20,reuseaddr,fork EXEC:cat >/dev/null 2>&1 &").exitCode());
        await().atMost(Duration.ofSeconds(5)).until(() ->
                execute(neighbor.helper(), "ss", "-H", "-lnt").stdout().contains("10.84.2.20:9091 "));
        // The sleep holds the pipe open, and with it the connection, from one line to the next.
        assertEquals(0, execute(instance.helper(), "sh", "-c", "mkfifo /tmp/sent; sleep 240 >/tmp/sent 2>/dev/null &"
                + " socat - TCP4:10.84.2.20:9091,bind=10.84.2.10 </tmp/sent >/tmp/echoed 2>/dev/null &").exitCode());
        send(instance, "before");
        await().atMost(Duration.ofSeconds(10)).until(() -> echoed(instance).contains("before"));

        detach();
        attach(instance, customer, silent, attached, "10.84.2.10");
        send(instance, "after");

        await().during(Duration.ofSeconds(5)).atMost(Duration.ofSeconds(15))
                .until(() -> !echoed(instance).contains("after"));
    }

    private void send(Member member, String line) {
        assertEquals(0, execute(member.helper(), "sh", "-c", "echo " + line + " >/tmp/sent").exitCode());
    }

    private String echoed(Member member) {
        return execute(member.helper(), "cat", "/tmp/echoed").stdout();
    }

    private static IpPermission anyAddress() {
        return IpPermission.builder().ipProtocol("-1").ipRanges(range -> range.cidrIp("0.0.0.0/0")).build();
    }

    /** Attaches the interface of {@code customer} to {@code instance} and returns its device; {@link #detach} ends it. */
    private String attach(Member instance, Vpc customer, String group, NetworkInterface attached, String address) {
        String device = connect(instance, customer, attached, address);
        protect(instance, customer, group, attached, address, device);
        return device;
    }

    private String connect(Member instance, Vpc customer, NetworkInterface attached, String address) {
        String eni = attached.getNetworkInterfaceId();
        RequestScopes.runAs(ACCOUNT, REGION, () -> firewall.expectDevice(instance.eni(), eni));
        String device = RequestScopes.callAs(ACCOUNT, REGION, () -> networks.attachInterfaceAcrossAddressSpaces(REGION,
                customer.vpcId(), customer.subnetId(), instance.helper(), ACCOUNT, address,
                attached.getMacAddress(), customer.account()).orElseThrow());
        cleanup.addFirst(() -> RequestScopes.runAs(customer.account(), REGION, () -> {
            firewall.detachDevice(instance.eni(), eni);
            networks.detachInterfaceAcrossAddressSpaces(REGION, customer.vpcId(), instance.helper(), address,
                    attached.getMacAddress(), customer.account());
            firewall.settleDevices(instance.eni(), eni);
        }));
        return device;
    }

    private void protect(Member instance, Vpc customer, String group, NetworkInterface attached, String address,
                         String device) {
        RequestScopes.runAs(ACCOUNT, REGION, () -> firewall.attachDevice(instance.eni(),
                new SecurityGroupNftCompiler.Endpoint(customer.account(), REGION, customer.vpcId(),
                        attached.getNetworkInterfaceId(), address, address, Set.of(group), groups(customer, group),
                        List.of(), false, Set.of(address), List.of(), Map.of()), device, Map.of()));
    }

    /** Runs what {@link #attach} left last for the clean-up. */
    private void detach() {
        assertDoesNotThrow(cleanup.removeFirst());
    }

    private static List<String> strip(String rules) {
        return strip(rules.lines().toList());
    }

    /** nft's listing, without its handles and counters, which change with every install. */
    private static List<String> strip(List<String> lines) {
        return lines.stream().map(line -> line.replaceAll(" # handle \\d+", "")
                        .replaceAll("counter packets \\d+ bytes \\d+", "counter").strip())
                .filter(line -> !line.isEmpty()).toList();
    }

    private void listen(String helper, String address, int port) {
        assertEquals(0, execute(helper, "sh", "-c", "socat TCP4-LISTEN:$2,bind=$1,reuseaddr,fork"
                + " SYSTEM:'read request; printf ok' >/tmp/listen-$2.log 2>&1 &", "listen", address, String.valueOf(port)).exitCode());
        await().atMost(Duration.ofSeconds(5)).until(() ->
                execute(helper, "ss", "-H", "-lnt").stdout().contains(address + ":" + port + " "));
    }

    /** One line-delimited TCP exchange; listeners consume the request before closing their reply. */
    private ContainerExec.Result request(String helper, String source, String address, int port) {
        String bind = source == null ? "" : ",bind=" + source;
        return execute(helper, "sh", "-c", "printf 'hello\\n' | socat -T 3 - TCP4:$1:$2,connect-timeout=2$3",
                "connect", address, String.valueOf(port), bind);
    }

    private ContainerExec.Result execute(String helper, String... command) {
        return ContainerExec.run(docker, helper, command, 8).throwIfTimedOut(helper);
    }
}
