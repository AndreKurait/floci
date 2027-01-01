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
import io.floci.aws.services.ec2.model.InternetGateway;
import io.floci.aws.services.ec2.model.InternetGatewayAttachment;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.NetworkInterfaceListResult;
import io.floci.aws.services.ec2.model.Route;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.RouteTableAssociation;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.model.VpcIpv6CidrBlockAssociation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The IPv6 rules of a namespace in a subnet whose IPv6 default route leads to the VPC's internet gateway. */
class VpcGuestWithoutIpv6RouteTest {
    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String HELPER = "helper";
    private static final String ADDRESS = "10.0.2.10";
    private static final String BLOCK = "2600:1f18:0:a600::/56";
    private static final List<String> IPV6 = List.of("2600:1f18:0:a600::10");
    private static final String ARRIVING = "add rule inet floci_vpc_routes ingress ";
    private static final String LEAVING = "add rule inet floci_vpc_routes egress ";

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final VpcNetworkManager vpcs = mock(VpcNetworkManager.class);
    private final DockerClient docker = ListedContainers.of(mock(DockerClient.class, RETURNS_DEEP_STUBS));
    private final VpcRoutingManager manager = new VpcRoutingManager(config, ec2, vpcs, docker,
            mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class), JacksonConfig.jsonMapper());
    private final List<String> scripts = new ArrayList<>();

    @BeforeEach
    void aSubnetWithAWayOut() {
        when(config.network().vpcRouting().enabled()).thenReturn(true);
        when(config.network().securityGroupEnforcement().enabled()).thenReturn(true);
        when(config.services().ec2().awsFaithfulPrivateIp()).thenReturn(true);
        when(config.services().ec2().guestIpv6()).thenReturn(true);
        when(vpcs.enabled()).thenReturn(true);
        when(vpcs.effectiveVpcCidr(ACCOUNT, REGION, "vpc")).thenReturn(Optional.of("10.0.0.0/16"));
        VpcIpv6CidrBlockAssociation block = new VpcIpv6CidrBlockAssociation("vpc-cidr-assoc-1", BLOCK, REGION);
        Vpc vpc = new Vpc();
        vpc.setVpcId("vpc");
        vpc.getIpv6CidrBlockAssociationSet().add(block);
        when(ec2.describeVpcs(REGION, List.of("vpc"), Map.of())).thenReturn(List.of(vpc));
        when(ec2.ipv6BlocksOfEachVpc()).thenReturn(List.of(block));
        InternetGateway gateway = new InternetGateway();
        gateway.setInternetGatewayId("igw-1");
        gateway.setAttachments(List.of(new InternetGatewayAttachment("vpc", "available")));
        when(ec2.describeInternetGateways(REGION, List.of(), Map.of())).thenReturn(List.of(gateway));
        when(ec2.describeRouteTables(REGION, List.of(), Map.of())).thenReturn(List.of(mainTable()));
        NetworkInterface eni = new NetworkInterface();
        eni.setVpcId("vpc");
        eni.setSubnetId("subnet");
        eni.setPrivateIpAddress(ADDRESS);
        when(ec2.describeNetworkInterfaces(ACCOUNT, REGION, List.of("eni"), Map.of()))
                .thenReturn(new NetworkInterfaceListResult(List.of(eni), null));
        ExecCreateCmd create = mock(ExecCreateCmd.class, RETURNS_SELF);
        ExecCreateCmdResponse created = mock(ExecCreateCmdResponse.class);
        when(created.getId()).thenReturn("exec");
        when(create.exec()).thenReturn(created);
        when(docker.execCreateCmd(HELPER)).thenReturn(create);
        doAnswer(call -> {
            String[] command = (String[]) call.getRawArguments()[0];
            if ("sh".equals(command[0])) {
                scripts.add(command[command.length - 1]);
            }
            return create;
        }).when(create).withCmd(any(String[].class));
        when(docker.inspectExecCmd("exec").exec().getExitCodeLong()).thenReturn(0L);
        when(docker.execStartCmd("exec").exec(any())).thenAnswer(call -> {
            ResultCallback.Adapter<Frame> callback = call.getArgument(0);
            callback.onNext(new Frame(StreamType.STDOUT, ("[{\"ifname\":\"eth1\",\"addr_info\":[{\"local\":\"" + ADDRESS
                    + "\"}]}]").getBytes(StandardCharsets.UTF_8)));
            callback.onComplete();
            return callback;
        });
    }

    @Test
    void aGuestWithIpv6IsReachedByItsRoutes() {
        List<String> rules = rules(true, IPV6, true);

        assertEquals(List.of("iifname \"eth1\" ip6 saddr ::/0 ip6 daddr { " + BLOCK + " } counter accept"),
                arriving(rules).stream().filter(rule -> rule.contains(" ::/0 ")).toList());
    }

    /** It may still hold its address, and the router carries its block as soon as another guest of its VPC has joined. */
    @Test
    void aGuestThatGoesOnWithoutIpv6IsReachedFromItsVpcAlone() {
        List<String> rules = rules(true, IPV6, false);

        assertEquals(List.of("iifname \"eth1\" ip6 hoplimit 255 icmpv6 type { nd-neighbor-solicit, nd-neighbor-advert }"
                                + " counter accept",
                        "iifname \"eth1\" ip6 saddr fe80::/10 counter accept",
                        "iifname \"eth1\" ip6 saddr { " + BLOCK + " } counter accept",
                        "iifname \"eth1\" meta nfproto ipv6 ct direction reply counter accept",
                        "iifname \"eth1\" meta nfproto ipv6 ct state related counter accept",
                        "iifname \"eth1\" ip6 saddr != 2000::/3 counter drop",
                        "iifname \"eth1\" meta nfproto ipv6 counter drop",
                        "counter accept"),
                arriving(rules));
        assertEquals(List.of("oifname \"eth1\" ip6 daddr " + BLOCK + " counter accept"),
                rules.stream().filter(rule -> rule.startsWith(LEAVING) && rule.contains(" ip6 daddr ")
                                && rule.endsWith(" accept"))
                        .map(rule -> rule.substring(LEAVING.length())).toList());
    }

    /** Another service's namespace has no address of its own in the VPC's block, nor has a guest without IPv6. */
    @Test
    void aNamespaceThatNeverHadIpv6InItsVpcKeepsItsRules() {
        assertEquals(List.of("counter accept"), arriving(rules(false, IPV6, false)));
        assertEquals(List.of("counter accept"), arriving(rules(true, List.of(), false)));
    }

    @Test
    void withoutGuestIpv6NothingChanges() {
        when(config.services().ec2().guestIpv6()).thenReturn(false);

        assertEquals(List.of("counter accept"), arriving(rules(true, IPV6, false)));
    }

    private static List<String> arriving(List<String> rules) {
        return rules.stream().filter(rule -> rule.startsWith(ARRIVING)).map(rule -> rule.substring(ARRIVING.length()))
                .toList();
    }

    /** The rules written for the namespace; an EC2 guest, and no other, has the instance {@code metadata}. */
    private List<String> rules(boolean metadata, List<String> ipv6, boolean ipv6InVpc) {
        manager.register(new SecurityGroupNftCompiler.Endpoint(ACCOUNT, REGION, "vpc", "eni", ADDRESS, ipv6, "172.18.0.2",
                null, Set.of("sg"), List.of(), List.of(), metadata, Set.of(ADDRESS), List.of(), Map.of(), false, ipv6InVpc),
                HELPER, List.of());
        return scripts.getLast().lines().filter(line -> line.startsWith("add rule inet floci_vpc_routes ")).toList();
    }

    private static RouteTable mainTable() {
        Route local = new Route();
        local.setDestinationCidrBlock("10.0.0.0/16");
        local.setGatewayId("local");
        local.setState("active");
        Route internet = new Route();
        internet.setDestinationIpv6CidrBlock("::/0");
        internet.setGatewayId("igw-1");
        internet.setState("active");
        RouteTableAssociation main = new RouteTableAssociation();
        main.setMain(true);
        main.setAssociationState("associated");
        RouteTable table = new RouteTable();
        table.setVpcId("vpc");
        table.setRoutes(List.of(local, internet));
        table.setAssociations(List.of(main));
        return table;
    }
}
