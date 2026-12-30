package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InfoCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectExecCmd;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.command.InspectImageCmd;
import com.github.dockerjava.api.command.InspectImageResponse;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.command.StartContainerCmd;
import com.github.dockerjava.api.command.StopContainerCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.Info;
import com.github.dockerjava.api.model.StreamType;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.UserIdGroupPair;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A real firewall manager whose Docker copy and nft exec calls are recorded and checked. */
class SecurityGroupFirewallPeerFixture {

    @TempDir
    Path writerDirectory;
    private final Set<String> createdHelpers = ConcurrentHashMap.newKeySet();
    private final ExecutorService peerRefresh = Executors.newVirtualThreadPerTaskExecutor();
    private PolicyWriterJournal fixtureWriters;

    @BeforeEach
    void prepareWriterJournal() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.storage().persistentPath()).thenReturn(writerDirectory.toString());
        fixtureWriters = new PolicyWriterJournal(config);
    }

    @AfterEach
    void finishPeerRefreshBeforeDeletingWriterJournal() throws InterruptedException {
        peerRefresh.shutdown();
        assertTrue(peerRefresh.awaitTermination(10, TimeUnit.SECONDS),
                "Peer policy work must finish before its writer journal is deleted");
    }
    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String VPC = "vpc-a";
    static final Pattern PEER_ACCEPT = Pattern.compile(
            "add rule inet floci_sg (?:ingress|egress) ip (?:saddr|daddr) (172\\.18\\.\\d+\\.\\d+) .*accept");

    /** Docker networks reported for a container id, such as Floci's own container. */
    final Map<String, Map<String, ContainerNetwork>> containerNetworks = new ConcurrentHashMap<>();

    /** Every nft script installed, in order, and each helper's currently installed script. */
    final List<String[]> installs = Collections.synchronizedList(new ArrayList<>());
    final Map<String, String> installed = new ConcurrentHashMap<>();
    /** Each helper's last exec command, and the helpers in which deleting the interfaces fails. */
    final Map<String, String> lastExec = new ConcurrentHashMap<>();
    /** What {@code ip -j link} prints in each helper. */
    final Map<String, String> links = new ConcurrentHashMap<>();
    final Set<String> keepInterfaces = ConcurrentHashMap.newKeySet();
    final Set<String> stoppedHelpers = ConcurrentHashMap.newKeySet();
    /** Helpers for which Docker cannot say how a command ended. */
    final Set<String> unresolvedHelpers = ConcurrentHashMap.newKeySet();
    /** Helpers whose process has ended, though Docker may still list them as running. */
    final Set<String> deadHelpers = ConcurrentHashMap.newKeySet();
    final Set<String> missingHelpers = ConcurrentHashMap.newKeySet();
    /** The containers Docker lists. */
    final List<Container> listed = new ArrayList<>();
    private final Map<String, String> transportByHelper = new ConcurrentHashMap<>();
    final List<String> violations = Collections.synchronizedList(new ArrayList<>());
    final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
    final ContainerBuilder containers = mock(ContainerBuilder.class);
    BiConsumer<String, String> beforeInstall = (helper, script) -> {};
    /** {@code floci.network.security-group-enforcement.policy-write-concurrency}; 0 is the default. */
    int policyWriteConcurrency;
    /** The API port of the Floci {@link #manager} is in. */
    int apiPort;
    Consumer<String> beforeInspect = helper -> {};
    /** Before Docker answers which of these helpers run. */
    Consumer<Collection<String>> beforeList = helpers -> {};
    Consumer<String> beforeStop = helper -> {};

    void assertFinal(int count) {
        List<SecurityGroupNftCompiler.Endpoint> all = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            all.add(endpoint(index));
        }
        all.sort(Comparator.comparing(SecurityGroupNftCompiler.Endpoint::eniId));
        for (int index = 0; index < count; index++) {
            assertEquals(canonical(SecurityGroupNftCompiler.compile(endpoint(index), all, Map.of(), List.of(), false)),
                    canonical(installed.get(helper(index))), "helper " + index + " does not hold its complete policy");
        }
    }

    /**
     * A policy with each run of adjacent rules sharing a chain and verdict sorted. Reordering such a
     * run never changes which packets a first-match chain accepts, so equal forms are equal policies.
     */
    static List<String> canonical(String script) {
        List<String> result = new ArrayList<>();
        List<String> run = new ArrayList<>();
        String runKey = null;
        for (String line : script == null ? List.<String>of() : script.lines().toList()) {
            String key = line.startsWith("add rule inet floci_sg ")
                    ? line.split(" ")[4] + (line.endsWith(" accept") ? " accept" : line.endsWith(" drop") ? " drop" : " " + line)
                    : line;
            if (!key.equals(runKey)) {
                run.sort(null);
                result.addAll(run);
                run.clear();
                runKey = key;
            }
            run.add(line);
        }
        run.sort(null);
        result.addAll(run);
        return result;
    }

    SecurityGroupFirewallManager manager() {
        return manager(Optional.empty());
    }

    /** A manager in a Floci whose own container address, where its DNS listens, is {@code flociAddress}. */
    SecurityGroupFirewallManager manager(Optional<String> flociAddress) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.storage().persistentPath()).thenReturn(writerDirectory.toString());
        when(config.port()).thenReturn(apiPort);
        when(config.services().ec2().vpcNetworks().isolateAddressSpaces()).thenReturn(false);
        when(config.network().securityGroupEnforcement().enabled()).thenReturn(true);
        when(config.network().securityGroupEnforcement().policyWriteConcurrency()).thenReturn(policyWriteConcurrency);
        EmbeddedDnsServer dns = mock(EmbeddedDnsServer.class);
        when(dns.getServerIp()).thenReturn(flociAddress);
        when(config.network().securityGroupEnforcement().helperImage()).thenReturn("example/network-helper:test");
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.docker().imageRegistryBase()).thenReturn(Optional.empty());
        return new SecurityGroupFirewallManager(docker(), containers,
                lifecycle, config, dns, new PolicyWriterJournal(config), peerRefresh);
    }

    DockerClient docker() {
        DockerClient docker = mock(DockerClient.class);
        when(docker.copyArchiveToContainerCmd(anyString())).thenAnswer(invocation -> {
            String helper = invocation.getArgument(0);
            CopyArchiveToContainerCmd copy = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
            AtomicReference<InputStream> tar = new AtomicReference<>();
            when(copy.withTarInputStream(any())).thenAnswer(call -> {
                tar.set(call.getArgument(0));
                return copy;
            });
            when(copy.exec()).thenAnswer(call -> {
                record(helper, read(tar.get()));
                return null;
            });
            return copy;
        });
        when(docker.execCreateCmd(anyString())).thenAnswer(invocation -> {
            ExecCreateCmd create = mock(ExecCreateCmd.class, RETURNS_SELF);
            when(create.withCmd(any(String[].class))).thenAnswer(call -> {
                lastExec.put(invocation.getArgument(0), Arrays.deepToString(call.getArguments()));
                return create;
            });
            ExecCreateCmdResponse response = mock(ExecCreateCmdResponse.class);
            when(response.getId()).thenReturn("exec-" + invocation.<String>getArgument(0));
            when(create.exec()).thenReturn(response);
            return create;
        });
        Map<String, ExecStartCmd> execStarts = new ConcurrentHashMap<>();
        when(docker.execStartCmd(anyString())).thenAnswer(invocation -> execStarts.computeIfAbsent(
                invocation.getArgument(0), execId -> {
            String helper = execId.replaceFirst("^exec-", "");
            ExecStartCmd start = mock(ExecStartCmd.class);
            when(start.exec(any())).thenAnswer(call -> {
                ResultCallback.Adapter<Frame> callback = call.getArgument(0);
                if (lastExec.getOrDefault(helper, "").contains("ip, -j, link")) {
                    callback.onNext(new Frame(StreamType.STDOUT, links.get(helper).getBytes(StandardCharsets.UTF_8)));
                }
                callback.onComplete();
                return callback;
            });
            return start;
                }));
        Map<String, InspectExecCmd> execInspections = new ConcurrentHashMap<>();
        when(docker.inspectExecCmd(anyString())).thenAnswer(invocation -> execInspections.computeIfAbsent(
                invocation.getArgument(0), execId -> {
            InspectExecCmd inspectExec = mock(InspectExecCmd.class);
            InspectExecResponse exited = mock(InspectExecResponse.class);
            when(exited.getId()).thenReturn(execId);
            when(exited.getContainerID()).thenReturn(execId.substring("exec-".length()));
            String helper = execId.substring("exec-".length());
            when(exited.getExitCodeLong()).thenAnswer(call ->
                    deadHelpers.contains(helper) || stoppedHelpers.contains(helper) || missingHelpers.contains(helper) ? 128L : keepInterfaces.contains(helper) && deletedInterfaces(helper) ? 1L : 0L);
            when(exited.isRunning()).thenReturn(false);
            when(inspectExec.exec()).thenAnswer(call -> {
                if (unresolvedHelpers.contains(helper)) {
                    throw new NotFoundException("No such exec instance: " + execId);
                }
                return exited;
            });
            return inspectExec;
                }));
        when(docker.inspectContainerCmd(anyString())).thenAnswer(invocation -> {
            String helper = invocation.getArgument(0);
            InspectContainerCmd inspect = mock(InspectContainerCmd.class);
            InspectContainerResponse response = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
            when(response.getId()).thenReturn(helper);
            boolean stopped = stoppedHelpers.contains(helper);
            when(response.getState().getRunning()).thenReturn(!stopped);
            when(response.getState().getStatus()).thenReturn(stopped ? "exited" : "running");
            Map<String, ContainerNetwork> networks = containerNetworks.get(helper);
            if (networks != null) {
                when(response.getNetworkSettings().getNetworks()).thenReturn(networks);
            }
            when(inspect.exec()).thenAnswer(call -> {
                beforeInspect.accept(helper);
                if (missingHelpers.contains(helper)) {
                    throw new NotFoundException("No such container: " + helper);
                }
                return response;
            });
            return inspect;
        });
        Info linux = mock(Info.class);
        when(linux.getOsType()).thenReturn("linux");
        when(linux.getArchitecture()).thenReturn("amd64");
        InfoCmd info = mock(InfoCmd.class);
        when(info.exec()).thenReturn(linux);
        when(docker.infoCmd()).thenReturn(info);
        InspectImageResponse image = mock(InspectImageResponse.class);
        when(image.getOs()).thenReturn("linux");
        when(image.getArch()).thenReturn("amd64");
        InspectImageCmd inspectImage = mock(InspectImageCmd.class);
        when(inspectImage.exec()).thenReturn(image);
        when(docker.inspectImageCmd(anyString())).thenReturn(inspectImage);
        ListContainersCmd list = mock(ListContainersCmd.class, RETURNS_SELF);
        when(docker.listContainersCmd()).thenReturn(list);
        when(list.exec()).thenAnswer(ignored -> List.copyOf(listed));
        when(list.withIdFilter(any())).thenAnswer(call -> {
            Collection<String> helpers = call.getArgument(0);
            ListContainersCmd some = mock(ListContainersCmd.class);
            when(some.exec()).thenAnswer(ignored -> running(helpers));
            return some;
        });
        when(docker.startContainerCmd(anyString())).thenAnswer(invocation -> {
            StartContainerCmd start = mock(StartContainerCmd.class);
            when(start.exec()).thenAnswer(call -> {
                stoppedHelpers.remove(invocation.<String>getArgument(0));
                return null;
            });
            return start;
        });
        when(docker.stopContainerCmd(anyString())).thenAnswer(invocation -> {
            String helper = invocation.getArgument(0);
            StopContainerCmd stop = mock(StopContainerCmd.class, RETURNS_SELF);
            when(stop.exec()).thenAnswer(call -> {
                if (missingHelpers.contains(helper)) {
                    throw new NotFoundException("No such container: " + helper);
                }
                beforeStop.accept(helper);
                stoppedHelpers.add(helper);
                return null;
            });
            return stop;
        });
        return docker;
    }

    /** Those of the helpers that run, as Docker lists them. */
    private List<Container> running(Collection<String> helpers) {
        beforeList.accept(helpers);
        List<Container> running = new ArrayList<>();
        for (String helper : helpers) {
            if (!stoppedHelpers.contains(helper) && !missingHelpers.contains(helper)) {
                Container container = mock(Container.class);
                when(container.getId()).thenReturn(helper);
                running.add(container);
            }
        }
        return running;
    }

    /**
     * Records an installation and checks the safety invariant at that instant: a policy that accepts
     * a managed peer's address is installed only when that peer's own installed policy already names
     * this endpoint, so the peer never lets it fall through to broader CIDR rules.
     */
    /** Helpers whose next nft installation fails once, as a Docker exec error would. */
    final Set<String> failNextInstall = ConcurrentHashMap.newKeySet();

    private void record(String helper, String script) {
        beforeInstall.accept(helper, script);
        if (missingHelpers.contains(helper)) {
            throw new NotFoundException("No such container: " + helper);
        }
        if (failNextInstall.remove(helper)) {
            throw new IllegalStateException("injected nft failure for " + helper);
        }
        String self = transportByHelper.get(helper);
        Matcher accept = PEER_ACCEPT.matcher(script);
        while (accept.find()) {
            String peerAddress = accept.group(1);
            transportByHelper.forEach((peerHelper, address) -> {
                if (address.equals(peerAddress) && !peerHelper.equals(helper)) {
                    String peerPolicy = installed.get(peerHelper);
                    if (peerPolicy == null || !peerPolicy.contains(" " + self + " ")) {
                        violations.add(helper + " accepts " + peerHelper + " before that peer enforces "
                                + self);
                    }
                }
            });
        }
        installs.add(new String[]{helper, script});
        installed.put(helper, script);
    }

    private static String read(InputStream input) throws IOException {
        try (TarArchiveInputStream tar = new TarArchiveInputStream(input)) {
            tar.getNextEntry();
            return new String(tar.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** Whether the last command in {@code helper} deleted its network interfaces. */
    boolean deletedInterfaces(String helper) {
        return lastExec.getOrDefault(helper, "").contains("ip link del");
    }

    String helper(int index) {
        return "helper-" + index;
    }

    String freshHelper(String helperId) {
        if (createdHelpers.add(helperId)) {
            fixtureWriters.initialize(helperId);
        }
        return helperId;
    }

    /** A new helper Docker gives {@code transport}, an address a retired helper may have held. */
    String replacementHelper(String helperId, String transport) {
        transportByHelper.values().removeIf(transport::equals);
        transportByHelper.put(helperId, transport);
        return freshHelper(helperId);
    }

    SecurityGroupNftCompiler.Endpoint endpoint(int index) {
        String transport = "172.18.0." + (2 + index);
        transportByHelper.put(helper(index), transport);
        freshHelper(helper(index));
        return new SecurityGroupNftCompiler.Endpoint(ACCOUNT, REGION, VPC, "eni-" + index,
                "10.0.1." + (10 + index), transport, Set.of("sg-a"), List.of(group()));
    }

    /**
     * Members accept each other, and the group also opens SSH to the Docker transport range. That
     * CIDR must never reach a managed peer through its transport address: only its drop stops it.
     */
    private static SecurityGroup group() {
        SecurityGroup group = new SecurityGroup();
        group.setGroupId("sg-a");
        group.setVpcId(VPC);
        group.setOwnerId(ACCOUNT);
        IpPermission members = new IpPermission();
        members.setIpProtocol("-1");
        UserIdGroupPair self = new UserIdGroupPair();
        self.setGroupId("sg-a");
        members.setUserIdGroupPairs(List.of(self));
        IpPermission ssh = new IpPermission();
        ssh.setIpProtocol("tcp");
        ssh.setFromPort(22);
        ssh.setToPort(22);
        ssh.setIpRanges(List.of(new IpRange("172.18.0.0/16")));
        group.setIpPermissions(List.of(members, ssh));
        IpPermission egress = new IpPermission();
        egress.setIpProtocol("-1");
        egress.setIpRanges(List.of(new IpRange("0.0.0.0/0")));
        group.setIpPermissionsEgress(List.of(egress));
        return group;
    }
}
