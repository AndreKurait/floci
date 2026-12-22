package io.floci.aws.testing;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Container;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.net.VpcRoutes;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Filter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Stand-in workloads on Docker-backed VPC networks, for the nightlies of the routers between VPCs and of the
 * addresses served in a VPC: each is a container on its VPC's network serving its client's address over HTTP, given
 * its subnet's routes as an EC2 instance is ({@link VpcRoutes#resolve}, then {@link VpcRoutes#script} in its
 * namespace). One per test; {@link #removeAll} in its {@code finally}.
 */
public final class VpcWorkloads {

    /** A stand-in workload: its container, and where it is. */
    public record Workload(String containerId, String accountId, String region, String vpcId, String subnetId,
                    String address) {}

    /** What a busybox container run with {@code sh -c} serves: its client's address, on port 8080. */
    public static final String SERVE_CLIENT_ADDRESS = "mkdir -p /www/cgi-bin"
            + " && printf '#!/bin/sh\\necho Content-Type: text/plain\\necho\\necho $REMOTE_ADDR\\n'"
            + " > /www/cgi-bin/addr && chmod +x /www/cgi-bin/addr && exec httpd -f -p 8080 -h /www";

    private final Ec2Service ec2;
    private final VpcNetworkManager networks;
    private final SecurityGroupFirewallManager firewall;
    private final ContainerLifecycleManager lifecycle;
    private final ContainerBuilder builder;
    private final DockerClient docker;
    private final String namePrefix;
    private final String namespace;
    private final List<Workload> workloads = new ArrayList<>();

    /**
     * Workloads named {@code namePrefix} and a name of the test's, in the test profile's Docker resource namespace
     * {@code namespace}.
     */
    public VpcWorkloads(Ec2Service ec2, VpcNetworkManager networks, SecurityGroupFirewallManager firewall,
                 ContainerLifecycleManager lifecycle, ContainerBuilder builder, DockerClient docker,
                 String namePrefix, String namespace) {
        this.ec2 = ec2;
        this.networks = networks;
        this.firewall = firewall;
        this.lifecycle = lifecycle;
        this.builder = builder;
        this.docker = docker;
        this.namePrefix = namePrefix;
        this.namespace = namespace;
    }

    /** A container on {@code vpcId}'s network serving, at {@code /cgi-bin/addr} on port 8080, its client's address. */
    public Workload start(String name, String accountId, String region, String vpcId, String subnetId) {
        String containerId = lifecycle.createAndStart(builder.newContainer(TestImages.BUSYBOX)
                .withName(namePrefix + name)
                .withEntrypoint(List.of("sh", "-c"))
                .withCmd(List.of(SERVE_CLIENT_ADDRESS))
                .build()).containerId();
        String address = null;
        try {
            assertEquals(true, networks.attachContainer(accountId, region, vpcId, containerId));
            String network = networks.networkNameFor(accountId, region, vpcId).orElseThrow();
            address = docker.inspectContainerCmd(containerId).exec().getNetworkSettings().getNetworks().get(network)
                    .getIpAddress();
        } finally {
            workloads.add(new Workload(containerId, accountId, region, vpcId, subnetId, address));
        }
        ContainerExec.Result ready = ContainerExec.run(docker, containerId, new String[]{"sh", "-c",
                "attempt=0; until wget -q -T 1 -O /dev/null http://127.0.0.1:8080/cgi-bin/addr; do "
                        + "attempt=$((attempt + 1)); [ $attempt -lt 20 ] || exit 1; sleep 0.2; done"}, 30);
        assertEquals(false, ready.timedOut(), ready.summary());
        assertEquals(0, ready.exitCode(), ready.summary());
        return workloads.getLast();
    }

    /** Gives {@code workload} its subnet's routes, as an EC2 instance gets them. */
    public void program(Workload workload) {
        List<VpcRoutes.Entry> routes = RequestScopes.callAs(workload.accountId(), workload.region(),
                () -> VpcRoutes.resolve("test workload", workload.accountId(), workload.region(),
                        VpcRoutes.applicableTables(workload.vpcId(), List.of(workload.subnetId()),
                                ec2.describeRouteTables(workload.accountId(), workload.region(), List.of(),
                                        Map.of("vpc-id", List.of(workload.vpcId())))),
                        ec2, true));
        ContainerExec.Result result = firewall.runInNamespace(workload.containerId(),
                VpcRoutes.script(routes, List.of()), 60);
        assertEquals(0, result.exitCode(), result.summary());
    }

    public ContainerExec.Result fetch(Workload from, Workload to) {
        return run(from, "wget -q -T 5 -O - http://" + to.address() + ":8080/cgi-bin/addr");
    }

    /** The client address a workload answered with; its {@code httpd} writes an IPv4 one as IPv6-mapped. */
    public static String seen(ContainerExec.Result fetched) {
        assertEquals(0, fetched.exitCode(), fetched.summary());
        return seen(fetched.stdout());
    }

    /** The client address in {@code answer}, a workload's. */
    public static String seen(String answer) {
        return answer.trim().replaceAll("^\\[(::ffff:)?|]$", "");
    }

    /** Leaves {@code workload} on its VPC's network alone, so that it dials every address from its own there. */
    public void leaveSharedNetworks(Workload workload) {
        String network = networks.networkNameFor(workload.accountId(), workload.region(), workload.vpcId())
                .orElseThrow();
        docker.inspectContainerCmd(workload.containerId()).exec().getNetworkSettings().getNetworks().keySet().stream()
                .filter(name -> !name.equals(network))
                .forEach(name -> docker.disconnectFromNetworkCmd().withNetworkId(name)
                        .withContainerId(workload.containerId()).exec());
    }

    /** The address {@code workload} dials {@code address} from. */
    public String dialsFrom(Workload workload, String address) {
        ContainerExec.Result route = run(workload, "ip -4 route get " + address);
        assertEquals(0, route.exitCode(), route.summary());
        return route.stdout().replaceAll("(?s)^.*\\bsrc (\\S+).*$", "$1");
    }

    public ContainerExec.Result run(Workload workload, String command) {
        return ContainerExec.run(docker, workload.containerId(), new String[]{"sh", "-c", command}, 30);
    }

    /** Removes every workload started. */
    public void removeAll() {
        workloads.forEach(workload -> lifecycle.removeIfExists(workload.containerId()));
    }

    /** What the routers of {@code component} in this namespace serve, by their {@code resourceLabel}. */
    public List<String> routers(String component, String resourceLabel) {
        return docker.listContainersCmd().withShowAll(true)
                .withLabelFilter(Map.of(ContainerStorageHelper.COMPONENT_LABEL, component))
                .exec().stream()
                .map(Container::getLabels)
                .filter(labels -> labels.get(resourceLabel) != null
                        && namespace.equals(labels.get("floci_namespace")))
                .map(labels -> labels.get(resourceLabel))
                .sorted()
                .toList();
    }

    /** The main route table of {@code vpcId}. */
    public static String mainTable(Ec2Client client, String vpcId) {
        return client.describeRouteTables(r -> r.filters(Filter.builder().name("vpc-id").values(vpcId).build(),
                        Filter.builder().name("association.main").values("true").build()))
                .routeTables().getFirst().routeTableId();
    }
}
