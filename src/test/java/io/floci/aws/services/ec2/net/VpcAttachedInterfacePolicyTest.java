package io.floci.aws.services.ec2.net;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.StreamType;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.ListedContainers;
import io.floci.aws.services.ec2.SecurityGroupNftCompiler;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.NetworkInterfaceListResult;
import io.floci.aws.services.ec2.model.Route;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.RouteTableAssociation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What an instance's namespace lets out by eth1, its primary interface in the VPC "home", and by eth3, an attached
 * interface of the VPC "customer", by the first rule that decides on a packet.
 */
class VpcAttachedInterfacePolicyTest {
    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String HELPER = "instance-helper";
    private static final String PRIMARY = "10.87.1.10";
    private static final String ATTACHED = "10.87.2.10";
    /** A rule of the egress chain that decides by device and destination alone. */
    private static final Pattern RULE = Pattern.compile("add rule inet floci_vpc_routes egress"
            + "(?: oifname \"?(?<device>[\\w*]+)\"?)?(?: oifname != \\{ (?<open>[^}]*) })?(?: ip daddr (?<range>[0-9./]+))? counter (?<verdict>accept|drop)");

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final VpcNetworkManager vpcs = mock(VpcNetworkManager.class);
    private final DockerClient docker = ListedContainers.of(mock(DockerClient.class, RETURNS_DEEP_STUBS));
    private final VpcRoutingManager manager = new VpcRoutingManager(config, ec2, vpcs, docker,
            mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class), JacksonConfig.jsonMapper());
    private final List<String> scripts = new ArrayList<>();
    private RouteTable customer;
    /** Whether the last command writes routes. */
    private boolean routes;

    @BeforeEach
    void anInstanceOfHome() {
        when(config.network().vpcRouting().enabled()).thenReturn(true);
        when(config.network().securityGroupEnforcement().enabled()).thenReturn(true);
        when(config.network().securityGroupEnforcement().policyWriteConcurrency()).thenReturn(1);
        when(config.services().ec2().awsFaithfulPrivateIp()).thenReturn(true);
        when(vpcs.enabled()).thenReturn(true);
        when(ec2.natGatewaysAsStored(REGION)).thenReturn(List.of());
        when(ec2.describeInternetGateways(REGION, List.of(), Map.of())).thenReturn(List.of());
        when(ec2.describeVpcEndpoints(REGION, List.of(), Map.of())).thenReturn(List.of());
        ExecCreateCmd create = mock(ExecCreateCmd.class, RETURNS_SELF);
        ExecCreateCmdResponse created = mock(ExecCreateCmdResponse.class);
        when(created.getId()).thenReturn("exec");
        when(create.exec()).thenReturn(created);
        when(docker.execCreateCmd(HELPER)).thenReturn(create);
        doAnswer(call -> {
            String[] command = (String[]) call.getRawArguments()[0];
            String script = command[command.length - 1];
            routes = script.contains("ip -4 route show");
            if ("sh".equals(command[0])) {
                scripts.add(script);
            }
            return create;
        }).when(create).withCmd(any(String[].class));
        when(docker.inspectExecCmd("exec").exec().getExitCodeLong()).thenReturn(0L);
        when(docker.execStartCmd("exec").exec(any())).thenAnswer(call -> {
            ResultCallback.Adapter<Frame> callback = call.getArgument(0);
            callback.onNext(new Frame(StreamType.STDOUT, ("[{\"ifname\":\"eth1\",\"addr_info\":[{\"local\":\"" + PRIMARY
                    + "\"}]}]").getBytes(StandardCharsets.UTF_8)));
            callback.onComplete();
            return callback;
        });
    }

    // Catches: a subnet sent to an appliance's interface, or into a blackhole, reached directly by the attached device.
    @ParameterizedTest
    @ValueSource(strings = {"active", "blackhole"})
    void aMoreSpecificRouteOfTheAttachedSubnetIsNotOverruledByItsLocalRoute(String state) {
        attach("172.30.0.0/16", "10.87.0.0/16");
        assertEquals("accept", leaving("eth3", "10.87.3.20"));

        customer.getRoutes().add(route("10.87.3.0/24", null, "eni-appliance", state));
        manager.reconcile();

        assertEquals("drop", leaving("eth3", "10.87.3.20"));
        assertEquals("accept", leaving("eth3", "10.87.2.20"));
    }

    // Catches: what the attached subnet's routes drop let out by the primary interface's rules, which name no device.
    @Test
    void aVpcOfTheSameRangeOpensNothingByTheAttachedDevice() {
        attach("10.87.0.0/16", "10.87.0.0/16");
        customer.getRoutes().add(route("10.87.3.0/24", null, "eni-appliance", "active"));
        manager.reconcile();

        assertEquals("drop", leaving("eth3", "10.87.3.20"));
        assertEquals("accept", leaving("eth3", "10.87.2.20"));
        // The primary interface's subnet has no such route.
        assertEquals("accept", leaving("eth1", "10.87.3.20"));
    }

    @Test
    void whatTheAttachedVpcDoesNotHoldIsDroppedThoughThePrimaryInterfacesVpcHoldsIt() {
        attach("10.87.0.0/16", "10.87.0.0/20");

        assertEquals("accept", leaving("eth3", "10.87.2.20"));
        assertEquals("drop", leaving("eth3", "10.87.200.20"));
        assertEquals("accept", leaving("eth1", "10.87.200.20"));
        assertEquals("drop", leaving("eth3", "192.0.2.1"));
    }

    @Test
    void aRouteOfTheAttachedSubnetThatLeadsNobodyKnowsWhereClosesTheAttachedDeviceAlone() {
        attach("172.30.0.0/16", "10.87.0.0/16");
        customer.getRoutes().add(route("10.87.3.0/33", null, "eni-appliance", "active"));

        manager.reconcile();

        assertEquals("drop", leaving("eth3", "10.87.2.20"));
        assertEquals("accept", leaving("eth1", "172.30.2.20"));
    }

    @Test
    void aDetachedInterfacesRulesGoWithItAndItsDeviceIsClosed() {
        attach("172.30.0.0/16", "10.87.0.0/16");

        manager.detachInterface(primary(), "eni-attached", new ClosedDevices(Set.of("eth3"), Set.of()));

        assertEquals("drop", leaving("eth3", "10.87.2.20"));
        assertEquals("drop", leaving("eth3", "172.30.2.20"));
        assertEquals("accept", leaving("eth1", "172.30.2.20"));
    }

    // Catches: a device that stays in the instance because its closed namespace does not take the routes without it.
    @Test
    void anInterfaceLeavesANamespaceThatRefusesItsRoutes() {
        manager.others = repeat -> { }; // the test looks at what the failed pass leaves
        attach("172.30.0.0/16", "10.87.0.0/16");
        when(docker.inspectExecCmd("exec").exec().getExitCodeLong())
                .thenAnswer(call -> routes ? 1L : 0L);

        assertDoesNotThrow(() -> manager.detachInterface(primary(), "eni-attached",
                new ClosedDevices(Set.of("eth3"), Set.of())));

        assertEquals(VpcRoutingCommands.endpointGuard(), scripts.getLast());
        assertThrows(IllegalStateException.class, () -> manager.attachInterface(primary(),
                endpoint("customer", "eni-attached", ATTACHED), "eth3", ClosedDevices.NONE));
    }

    // Catches: a device that nothing has restored let out by the primary interface's rules, which name no device.
    @Test
    void theFirstPolicyAfterARestartLetsNothingOutByADeviceItDoesNotName() {
        vpcs("10.87.0.0/16", "10.87.0.0/16");
        manager.closeDevices(HELPER, new ClosedDevices(Set.of("eth3"), Set.of()));

        manager.register(primary(), HELPER, List.of());

        assertEquals("drop", leaving("eth3", "10.87.2.20"));
        assertEquals("accept", leaving("eth1", "10.87.2.20"));
        manager.attachInterface(primary(), endpoint("customer", "eni-attached", ATTACHED), "eth3", ClosedDevices.NONE);
        assertEquals("accept", leaving("eth3", "10.87.2.20"));
    }

    @Test
    void thePolicyWrittenBeforeAnAttachLetsNothingOutByTheDeviceThatFollows() {
        vpcs("10.87.0.0/16", "10.87.0.0/16");
        manager.register(primary(), HELPER, List.of());
        assertEquals("accept", leaving("eth3", "10.87.2.20"));

        manager.closeDevices(HELPER, new ClosedDevices(Set.of(), Set.of("eth0", "eth1")));

        assertEquals("drop", leaving("eth3", "10.87.2.20"));
        assertEquals("accept", leaving("eth1", "10.87.2.20"));
        manager.attachInterface(primary(), endpoint("customer", "eni-attached", ATTACHED), "eth3",
                new ClosedDevices(Set.of(), Set.of("eth0", "eth1")));
        assertEquals("accept", leaving("eth3", "10.87.2.20"));
        assertEquals("drop", leaving("eth4", "10.87.2.20"));
    }

    private void attach(String homeRange, String customerRange) {
        vpcs(homeRange, customerRange);
        manager.register(primary(), HELPER, List.of());
        manager.attachInterface(primary(), endpoint("customer", "eni-attached", ATTACHED), "eth3", ClosedDevices.NONE);
    }

    private void vpcs(String homeRange, String customerRange) {
        when(vpcs.effectiveVpcCidr(ACCOUNT, REGION, "home")).thenReturn(Optional.of(homeRange));
        when(vpcs.effectiveVpcCidr(ACCOUNT, REGION, "customer")).thenReturn(Optional.of(customerRange));
        customer = table("customer", customerRange);
        when(ec2.describeRouteTables(REGION, List.of(), Map.of())).thenReturn(List.of(table("home", homeRange), customer));
        recorded("eni-primary", "home", PRIMARY);
        recorded("eni-attached", "customer", ATTACHED);
    }

    private static SecurityGroupNftCompiler.Endpoint primary() {
        return endpoint("home", "eni-primary", PRIMARY);
    }

    private static SecurityGroupNftCompiler.Endpoint endpoint(String vpc, String eni, String address) {
        return new SecurityGroupNftCompiler.Endpoint(ACCOUNT, REGION, vpc, eni, address, "172.18.0.2", Set.of("sg"),
                List.of(), List.of(), false, Set.of(address));
    }

    private void recorded(String eniId, String vpc, String address) {
        NetworkInterface eni = new NetworkInterface();
        eni.setNetworkInterfaceId(eniId);
        eni.setVpcId(vpc);
        eni.setSubnetId("subnet-" + vpc);
        eni.setPrivateIpAddress(address);
        when(ec2.describeNetworkInterfaces(ACCOUNT, REGION, List.of(eniId), Map.of()))
                .thenReturn(new NetworkInterfaceListResult(List.of(eni), null));
        when(ec2.attachedInterfaceAsStored(ACCOUNT, REGION, eniId)).thenReturn(eni);
    }

    private static RouteTable table(String vpc, String range) {
        RouteTableAssociation main = new RouteTableAssociation();
        main.setMain(true);
        main.setAssociationState("associated");
        RouteTable table = new RouteTable();
        table.setRouteTableId("rtb-" + vpc);
        table.setVpcId(vpc);
        table.setAssociations(List.of(main));
        table.setRoutes(new ArrayList<>(List.of(route(range, "local", null, "active"))));
        return table;
    }

    private static Route route(String range, String gateway, String eni, String state) {
        Route route = new Route();
        route.setDestinationCidrBlock(range);
        route.setGatewayId(gateway);
        route.setNetworkInterfaceId(eni);
        route.setState(state);
        return route;
    }

    /** What the last policy written does with a new connection's packet to {@code address} that leaves by {@code device}. */
    private String leaving(String device, String address) {
        long destination = VpcRouteSelection.cidr(address + "/32").network();
        return scripts.getLast().lines().map(RULE::matcher).filter(Matcher::matches)
                .filter(rule -> rule.group("device") == null || rule.group("device").equals(device)
                        || rule.group("device").equals("eth*"))
                .filter(rule -> rule.group("open") == null || !rule.group("open").contains("\"" + device + "\""))
                .filter(rule -> rule.group("range") == null || VpcRouteSelection.cidr(rule.group("range").contains("/")
                        ? rule.group("range") : rule.group("range") + "/32").containsAddress(destination))
                .findFirst().orElseThrow().group("verdict");
    }
}
