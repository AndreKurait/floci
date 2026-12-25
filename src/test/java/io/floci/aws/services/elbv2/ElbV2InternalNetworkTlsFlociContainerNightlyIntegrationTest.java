package io.floci.aws.services.elbv2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.exception.NotModifiedException;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.github.dockerjava.api.model.Volume;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.TestDockerClients;
import io.floci.aws.testing.TestImages;
import io.floci.aws.testutil.FreePorts;
import io.floci.core.docker.ContainerExec;
import io.floci.core.docker.RetryingTarCopier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.acm.AcmClient;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.DnsEntry;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceStateName;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.ServiceConfiguration;
import software.amazon.awssdk.services.ec2.model.VpcEndpoint;
import software.amazon.awssdk.services.ec2.model.VpcEndpointType;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.Compatibility;
import software.amazon.awssdk.services.ecs.model.LaunchType;
import software.amazon.awssdk.services.ecs.model.NetworkMode;
import software.amazon.awssdk.services.ecs.model.Task;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ActionTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerSchemeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ProtocolEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetHealthStateEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetTypeEnum;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.ChangeAction;
import software.amazon.awssdk.utils.SdkAutoCloseable;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An internal network load balancer that terminates TLS, with security groups enforced and Floci in a container of its
 * own with the Docker socket, as a user's Docker setup runs it. In the load balancer's VPC its name and a Route 53
 * alias of it lead to its own node, which its security group guards. Another account, whose VPC uses the same
 * addresses, reaches it as an endpoint service, through an interface endpoint that the endpoint's group guards. TCP
 * listeners are reached the same way, also of a load balancer without security groups.
 *
 * <p>A nightly check: it runs the image {@code nightly.checks.floci-image} names, which the nightly workflow builds
 * from the pull request's own code.
 */
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
@ResourceLock(ParallelLocks.PORTS)
class ElbV2InternalNetworkTlsFlociContainerNightlyIntegrationTest {

    private static final String PROVIDER = "222222222222";
    private static final String CONSUMER = "111111111111";
    private static final Region REGION = Region.US_EAST_1;
    private static final String VPC_CIDR = "10.90.0.0/16";
    private static final String SUBNET_CIDR = "10.90.1.0/24";
    private static final int FLOCI_PORT = 4566;
    /** Where a target answers with the address it was called from. */
    private static final String CALLER = "/cgi-bin/caller";
    /** curl's exit codes for an end of the stream and a reset. A target that keeps silent gives 28, its time limit. */
    private static final Set<Long> ENDED_WITHOUT_AN_ANSWER = Set.of(52L, 56L);

    private final List<Runnable> cleanup = new ArrayList<>();
    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    /** Floci's resource namespace, which every container and network it makes is named with. */
    private final String namespace = "nlb-tls-" + suffix;
    private final String host = "cell-" + suffix + ".example.test";
    private DockerClient docker;
    private String floci;
    private URI endpoint;

    @BeforeEach
    @Timeout(value = 4, unit = TimeUnit.MINUTES)
    void startFloci() throws InterruptedException, IOException {
        String image = System.getProperty("nightly.checks.floci-image");
        assertNotNull(image, "the nightly check needs -Dnightly.checks.floci-image naming the Floci image to run");
        assertTrue(DockerAvailability.isAvailable(), "the nightly check needs a Docker daemon");
        docker = TestDockerClients.local();
        cleanup.add(this::closeDocker);
        String network = "floci-nightly-" + namespace;
        // With masquerading Docker would put the bridge's address in the place of an instance's public one. Since
        // version 28 it drops what comes to that public address from another VPC, unless the network has this mode.
        Map<String, String> options = new HashMap<>(Map.of("com.docker.network.bridge.enable_ip_masquerade", "false"));
        if (DockerAvailability.isDocker28OrLater(docker)) {
            options.put("com.docker.network.bridge.gateway_mode_ipv4", "nat-unprotected");
        }
        docker.createNetworkCmd().withName(network).withDriver("bridge").withOptions(options).exec();
        cleanup.add(this::removeLeftovers);
        int port = FreePorts.loopbackIpv4Port();
        ExposedPort flociPort = ExposedPort.tcp(FLOCI_PORT);
        URI daemon = DefaultDockerClientConfig.createDefaultConfigBuilder().build().getDockerHost();
        String socket = "unix".equals(daemon.getScheme()) ? daemon.getPath() : "/var/run/docker.sock";
        floci = docker.createContainerCmd(image).withName("floci-nightly-container-" + namespace)
                .withEnv("FLOCI_DOCKER_RESOURCE_NAMESPACE=" + namespace, "FLOCI_DOCKER_NETWORK=" + network,
                        "FLOCI_TLS_ENABLED=true", "FLOCI_SERVICES_EC2_AWS_FAITHFUL_PRIVATE_IP=true",
                        "FLOCI_SERVICES_EC2_VPC_NETWORKS_ISOLATE_ADDRESS_SPACES=true",
                        "FLOCI_SERVICES_EC2_CONTAINER_IPS_ROUTABLE=true",
                        "FLOCI_NETWORK_SECURITY_GROUP_ENFORCEMENT_ENABLED=true",
                        "FLOCI_NETWORK_VPC_ROUTING_ENABLED=true")
                .withExposedPorts(flociPort)
                .withHostConfig(HostConfig.newHostConfig().withNetworkMode(network)
                        .withBinds(new Bind(socket, new Volume("/var/run/docker.sock")))
                        .withPortBindings(new PortBinding(Ports.Binding.bindIpAndPort("127.0.0.1", port), flociPort)))
                .exec().getId();
        cleanup.add(this::stopFloci);
        docker.startContainerCmd(floci).exec();
        endpoint = URI.create("http://127.0.0.1:" + port);
        HttpClient http = HttpClient.newHttpClient();
        await("Floci's container to answer its health check").atMost(Duration.ofMinutes(3))
                .pollInterval(Duration.ofSeconds(1)).ignoreExceptions()
                .until(() -> http.send(HttpRequest.newBuilder(endpoint.resolve("/_floci/health")).build(),
                        HttpResponse.BodyHandlers.discarding()).statusCode() == 200);
    }

    @AfterEach
    void tearDown() {
        List<Executable> actions = new ArrayList<>();
        cleanup.reversed().forEach(action -> actions.add(action::run));
        assertAll("cleanup", actions);
    }

    @Test
    void aClientInItsVpcReachesItsNodeByNameAndByAliasThroughItsGroup() throws Exception {
        Ec2Client ec2 = client(Ec2Client.builder(), PROVIDER);
        Provider provider = provider(ec2);
        ec2.authorizeSecurityGroupIngress(r -> r.groupId(provider.group()).ipPermissions(fromVpc(443)));
        alias(PROVIDER, provider.vpc(), provider.name(), provider.zone());
        String node = ec2.describeNetworkInterfaces(r -> r.filters(f -> f.name("group-id").values(provider.group())))
                .networkInterfaces().getFirst().privateIpAddress();
        String caller = caller(PROVIDER, ec2, provider.vpc(), provider.subnet(), provider.certificate());

        for (String name : List.of(provider.name(), host)) {
            assertAnswered("from the provider at " + node, caller, name);
        }
        ec2.revokeSecurityGroupIngress(r -> r.groupId(provider.group()).ipPermissions(fromVpc(443)));
        for (String name : List.of(provider.name(), host)) {
            assertNotEquals(0, call(caller, name).exitCode(), name + " answers although its group admits nobody");
        }
    }

    @Test
    void aConsumerInAnotherAccountReachesItThroughItsInterfaceEndpoint() throws Exception {
        Ec2Client ec2 = client(Ec2Client.builder(), PROVIDER);
        Provider provider = provider(ec2);
        // The load balancer's group admits nobody: with this off, only the endpoint's group decides who gets in.
        client(ElasticLoadBalancingV2Client.builder(), PROVIDER).setSecurityGroups(r -> r
                .loadBalancerArn(provider.arn()).securityGroups(provider.group())
                .enforceSecurityGroupInboundRulesOnPrivateLinkTraffic("off"));
        ServiceConfiguration service = ec2.createVpcEndpointServiceConfiguration(r -> r
                .networkLoadBalancerArns(provider.arn()).acceptanceRequired(false)).serviceConfiguration();
        ec2.modifyVpcEndpointServicePermissions(r -> r.serviceId(service.serviceId())
                .addAllowedPrincipals("arn:aws:iam::" + CONSUMER + ":root"));

        Ec2Client consumer = client(Ec2Client.builder(), CONSUMER);
        String vpc = vpc(consumer);
        String subnet = subnet(consumer, vpc);
        String group = group(consumer, vpc, "endpoint");
        consumer.authorizeSecurityGroupIngress(r -> r.groupId(group).ipPermissions(fromVpc(443)));
        String id = consumer.createVpcEndpoint(r -> r.vpcId(vpc).vpcEndpointType(VpcEndpointType.INTERFACE)
                .serviceName(service.serviceName()).subnetIds(subnet).securityGroupIds(group)
                .privateDnsEnabled(false)).vpcEndpoint().vpcEndpointId();
        await("the endpoint").atMost(Duration.ofMinutes(1)).pollInterval(Duration.ofSeconds(1))
                .until(() -> "available".equals(endpoint(consumer, id).stateAsString()));
        DnsEntry regional = endpoint(consumer, id).dnsEntries().getFirst();
        alias(CONSUMER, vpc, regional.dnsName(), regional.hostedZoneId());
        String node = consumer.describeNetworkInterfaces(r -> r.filters(f -> f.name("group-id").values(group)))
                .networkInterfaces().getFirst().privateIpAddress();
        String caller = caller(CONSUMER, consumer, vpc, subnet, provider.certificate());

        assertAnswered("from the provider at " + node, caller, host);
        ElasticLoadBalancingV2Client balancers = client(ElasticLoadBalancingV2Client.builder(), PROVIDER);
        String targets = balancers.describeTargetGroups(r -> r.loadBalancerArn(provider.arn())).targetGroups()
                .getFirst().targetGroupArn();
        preserve(balancers, targets, true);
        String own = ec2.describeNetworkInterfaces(r -> r.filters(f -> f.name("group-id").values(provider.group())))
                .networkInterfaces().getFirst().privateIpAddress();
        assertEquals(own + " at " + node, answer(caller, "https://" + host + CALLER),
                "a target sees the load balancer behind an endpoint, whatever its group says");
        consumer.revokeSecurityGroupIngress(r -> r.groupId(group).ipPermissions(fromVpc(443)));
        assertNotEquals(0, call(caller, host).exitCode(), "The endpoint answers although its group admits nobody");
    }

    /**
     * The TCP listeners of two load balancers on one port. On AWS the one without security groups filters nothing, its
     * target sees the addresses of its nodes, and no rule of another group concerns it.
     */
    @Test
    void tcpListenersAnswerInTheirVpcWithAndWithoutSecurityGroups() throws Exception {
        Ec2Client ec2 = client(Ec2Client.builder(), PROVIDER);
        ElasticLoadBalancingV2Client balancers = client(ElasticLoadBalancingV2Client.builder(), PROVIDER);
        String vpc = vpc(ec2);
        String subnet = subnet(ec2, vpc);
        String server = webServer(ec2, vpc, subnet);
        String group = group(ec2, vpc, "balancer");
        ec2.authorizeSecurityGroupIngress(r -> r.groupId(group).ipPermissions(fromVpc(8080)));
        List<String> urls = new ArrayList<>();
        for (List<String> groups : List.of(List.of(group), List.<String>of())) {
            String name = (groups.isEmpty() ? "open-" : "guarded-") + suffix;
            String targets = targets(balancers, name, vpc, TargetTypeEnum.IP, server);
            LoadBalancer balancer = balancers.createLoadBalancer(r -> r.name(name).type(LoadBalancerTypeEnum.NETWORK)
                    .scheme(LoadBalancerSchemeEnum.INTERNAL).subnets(subnet).securityGroups(groups))
                    .loadBalancers().getFirst();
            assertEquals(groups, balancer.securityGroups(), name);
            balancers.createListener(r -> r.loadBalancerArn(balancer.loadBalancerArn()).port(8080)
                    .protocol(ProtocolEnum.TCP)
                    .defaultActions(a -> a.type(ActionTypeEnum.FORWARD).targetGroupArn(targets)));
            awaitHealthy(balancers, targets);
            urls.add("http://" + balancer.dnsName() + ":8080/state");
        }
        String caller = caller(PROVIDER, ec2, vpc, subnet, "");

        for (String url : urls) {
            assertServed(caller, url);
        }
        ec2.revokeSecurityGroupIngress(r -> r.groupId(group).ipPermissions(fromVpc(8080)));
        assertNotEquals(0, get(caller, urls.getFirst()).exitCode(), "it answers although its group admits nobody");
        assertServed(caller, urls.getLast());
    }

    /**
     * Where the target group preserves its clients' addresses, by default for instances, the target sees whoever calls
     * it through the load balancer, itself included, and its security group decides on the caller. Switched off, both
     * are about the load balancer's node, from which the health checks come either way.
     */
    @ParameterizedTest
    @EnumSource(value = TargetTypeEnum.class, names = {"IP", "INSTANCE"})
    void aTargetSeesItsCallersWhereItsGroupPreservesTheirAddresses(TargetTypeEnum type) throws Exception {
        Ec2Client ec2 = client(Ec2Client.builder(), PROVIDER);
        ElasticLoadBalancingV2Client balancers = client(ElasticLoadBalancingV2Client.builder(), PROVIDER);
        String vpc = vpc(ec2);
        String subnet = subnet(ec2, vpc);
        String group = group(ec2, vpc, "target");
        ec2.authorizeSecurityGroupIngress(r -> r.groupId(group).ipPermissions(fromVpc(8080)));
        Server server = type == TargetTypeEnum.IP ? task(subnet, group) : instance(PROVIDER, ec2, subnet, group);
        String address = server.address();
        String targets = targets(balancers, "callers-" + suffix, vpc, type, server.id());
        if (type == TargetTypeEnum.IP) {
            preserve(balancers, targets, true);
        }
        LoadBalancer balancer = balancers.createLoadBalancer(r -> r.name("callers-" + suffix)
                .type(LoadBalancerTypeEnum.NETWORK).scheme(LoadBalancerSchemeEnum.INTERNAL).subnets(subnet))
                .loadBalancers().getFirst();
        balancers.createListener(r -> r.loadBalancerArn(balancer.loadBalancerArn()).port(8080)
                .protocol(ProtocolEnum.TCP)
                .defaultActions(a -> a.type(ActionTypeEnum.FORWARD).targetGroupArn(targets)));
        awaitHealthy(balancers, targets);
        String url = "http://" + balancer.dnsName() + ":8080" + CALLER;
        String caller = caller(PROVIDER, ec2, vpc, subnet, "");
        String own = get(caller, "http://" + address + ":8080" + CALLER).stdout().replace(" at " + address, "");

        String[] seen = answer(caller, url).split(" at ");
        String node = seen[1];
        assertEquals(own, seen[0]);
        assertEquals(address + " at " + node, answer(server.namespace(), url), "a target that calls itself");

        preserve(balancers, targets, false);
        assertEquals(node + " at " + node, answer(caller, url));
        preserve(balancers, targets, true);
        ec2.authorizeSecurityGroupIngress(r -> r.groupId(group).ipPermissions(from(node + "/32")));
        ec2.revokeSecurityGroupIngress(r -> r.groupId(group).ipPermissions(fromVpc(8080)));
        assertNotEquals(0, get(caller, url).exitCode(), "The target's group admits the node, but not the caller");
        ec2.authorizeSecurityGroupIngress(r -> r.groupId(group).ipPermissions(from(own + "/32")));
        assertEquals(own + " at " + node, answer(caller, url));
        awaitHealthy(balancers, targets);

        // At this port of the target no program listens.
        ec2.authorizeSecurityGroupIngress(r -> r.groupId(group).ipPermissions(fromVpc(8081)));
        balancers.deregisterTargets(r -> r.targetGroupArn(targets).targets(t -> t.id(server.id()).port(8080)));
        balancers.registerTargets(r -> r.targetGroupArn(targets).targets(t -> t.id(server.id()).port(8081)));
        ContainerExec.Result refused = get(caller, url);
        assertTrue(ENDED_WITHOUT_AN_ANSWER.contains(refused.exitCode()), "refused at once: " + refused.summary());
        await("Floci's word on the target that refused").atMost(Duration.ofSeconds(10)).until(() -> flociLog()
                .contains("could not connect to its target " + address + ":8081 (caller's address path)"));
    }

    private String flociLog() throws InterruptedException {
        StringBuilder log = new StringBuilder();
        docker.logContainerCmd(floci).withStdOut(true).withStdErr(true).exec(new ResultCallback.Adapter<Frame>() {
            @Override
            public void onNext(Frame frame) {
                log.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
            }
        }).awaitCompletion(20, TimeUnit.SECONDS);
        return log.toString();
    }

    /**
     * A caller in the VPC of another account, which has the same addresses, reaches an internet-facing load balancer
     * from its public address. So this is the one that the target sees, and that its security group decides on.
     */
    @Test
    void aTargetSeesThePublicAddressOfACallerInAnotherVpc() throws Exception {
        Ec2Client ec2 = client(Ec2Client.builder(), PROVIDER);
        ElasticLoadBalancingV2Client balancers = client(ElasticLoadBalancingV2Client.builder(), PROVIDER);
        String vpc = publicVpc(ec2);
        String subnet = subnet(ec2, vpc);
        String group = group(ec2, vpc, "target");
        ec2.authorizeSecurityGroupIngress(r -> r.groupId(group).ipPermissions(fromVpc(8080)));
        String targets = targets(balancers, "public-" + suffix, vpc, TargetTypeEnum.INSTANCE,
                instance(PROVIDER, ec2, subnet, group).id());
        LoadBalancer balancer = balancers.createLoadBalancer(r -> r.name("public-" + suffix)
                .type(LoadBalancerTypeEnum.NETWORK).scheme(LoadBalancerSchemeEnum.INTERNET_FACING).subnets(subnet))
                .loadBalancers().getFirst();
        balancers.createListener(r -> r.loadBalancerArn(balancer.loadBalancerArn()).port(8080)
                .protocol(ProtocolEnum.TCP)
                .defaultActions(a -> a.type(ActionTypeEnum.FORWARD).targetGroupArn(targets)));
        awaitHealthy(balancers, targets);
        alias(PROVIDER, null, balancer.dnsName(), balancer.canonicalHostedZoneId());
        Ec2Client other = client(Ec2Client.builder(), CONSUMER);
        String otherVpc = publicVpc(other);
        Server caller = instance(CONSUMER, other, subnet(other, otherVpc), group(other, otherVpc, "caller"));
        String url = "http://" + host + ":8080" + CALLER;

        assertNotEquals(0, get(caller.namespace(), url).exitCode(), "The target's group admits only its own VPC");
        ec2.authorizeSecurityGroupIngress(r -> r.groupId(group)
                .ipPermissions(from(caller.publicAddress() + "/32")));
        assertEquals(caller.publicAddress(), answer(caller.namespace(), url).split(" at ")[0]);
    }

    /** An internal network load balancer in the provider's account whose TLS listener serves {@link #host}. */
    private record Provider(String vpc, String subnet, String group, String arn, String name, String zone,
                            String certificate) {
    }

    private Provider provider(Ec2Client ec2) throws Exception {
        ElasticLoadBalancingV2Client balancers = client(ElasticLoadBalancingV2Client.builder(), PROVIDER);
        String vpc = vpc(ec2);
        String subnet = subnet(ec2, vpc);
        String targets = targets(balancers, "cell-" + suffix, vpc, TargetTypeEnum.IP, webServer(ec2, vpc, subnet));
        String group = group(ec2, vpc, "balancer");
        LoadBalancer balancer = balancers.createLoadBalancer(r -> r.name("cell-" + suffix)
                .type(LoadBalancerTypeEnum.NETWORK).scheme(LoadBalancerSchemeEnum.INTERNAL).subnets(subnet)
                .securityGroups(group)).loadBalancers().getFirst();
        CertificateGenerator.GeneratedCertificate certificate = new CertificateGenerator()
                .generateSelfSignedCertificate(host, List.of(host, balancer.dnsName()), KeyAlgorithm.EC_prime256v1);
        String certificateArn = client(AcmClient.builder(), PROVIDER).importCertificate(r -> r
                .certificate(SdkBytes.fromUtf8String(certificate.certificatePem()))
                .privateKey(SdkBytes.fromUtf8String(certificate.privateKeyPem()))).certificateArn();
        balancers.createListener(r -> r.loadBalancerArn(balancer.loadBalancerArn()).port(443)
                .protocol(ProtocolEnum.TLS).certificates(c -> c.certificateArn(certificateArn))
                .defaultActions(a -> a.type(ActionTypeEnum.FORWARD).targetGroupArn(targets)));
        awaitHealthy(balancers, targets);
        return new Provider(vpc, subnet, group, balancer.loadBalancerArn(), balancer.dnsName(),
                balancer.canonicalHostedZoneId(), certificate.certificatePem());
    }

    /** The address of a web server in the subnet, whose group admits the VPC, as a load balancer's nodes need it. */
    private String webServer(Ec2Client ec2, String vpc, String subnet) {
        String group = group(ec2, vpc, "target");
        ec2.authorizeSecurityGroupIngress(r -> r.groupId(group).ipPermissions(fromVpc(8080)));
        return task(subnet, group).address();
    }

    /** A target by the ID it is registered with, which names its caller at {@link #CALLER}. */
    private record Server(String id, String address, String namespace, String publicAddress) {
    }

    private Server task(String subnet, String group) {
        Task task = task(PROVIDER, "target", subnet, group,
                "mkdir -p /www/cgi-bin; printf healthy > /www/health; printf 'from the provider' > /www/state;"
                        + " printf '#!/bin/sh\nprintf \"Content-Type: text/plain\\r\\n\\r\\n$REMOTE_ADDR\"\n' > /www"
                        + CALLER + "; chmod 755 /www" + CALLER + "; httpd -p 0.0.0.0:8080 -h /www");
        String address = task.containers().getFirst().networkInterfaces().getFirst().privateIpv4Address();
        return new Server(address, address, namespace(task), null);
    }

    /** An instance, whose server runs beside it in its network namespace, as its image has none. */
    private Server instance(String account, Ec2Client ec2, String subnet, String group) {
        String id = ec2.runInstances(r -> r.imageId("ami-alpine").instanceType(InstanceType.T3_MICRO).minCount(1)
                .maxCount(1).networkInterfaces(n -> n.deviceIndex(0).subnetId(subnet).groups(group)
                        .associatePublicIpAddress(true))).instances().getFirst().instanceId();
        Instance instance = await("the instance").atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofSeconds(1))
                .until(() -> ec2.describeInstances(r -> r.instanceIds(id)).reservations().getFirst().instances()
                        .getFirst(), found -> found.state().name() == InstanceStateName.RUNNING);
        Map<String, String> helper = new HashMap<>(
                ContainerStorageHelper.resourceIdentityLabels("ec2", id, account, REGION.id()));
        helper.put(ContainerStorageHelper.SECURITY_GROUP_HELPER_LABEL, "true");
        String namespace = docker.listContainersCmd().withLabelFilter(helper).exec().getFirst().getId();
        ContainerExec.Result started = ContainerExec.run(docker, namespace, new String[]{"sh", "-c", """
                cat > /tmp/caller.sh <<'END'
                while read -r line && [ ${#line} -gt 1 ]; do :; done
                printf 'HTTP/1.0 200 OK\\r\\n\\r\\n%s' "$SOCAT_PEERADDR"
                END
                setsid socat TCP4-LISTEN:8080,fork,reuseaddr EXEC:'sh /tmp/caller.sh' >/dev/null 2>&1 </dev/null &
                """}, 20);
        assertEquals(0, started.exitCode(), started.summary());
        return new Server(id, instance.privateIpAddress(), namespace, instance.publicIpAddress());
    }

    private static void preserve(ElasticLoadBalancingV2Client balancers, String targets, boolean preserved) {
        balancers.modifyTargetGroupAttributes(r -> r.targetGroupArn(targets).attributes(a -> a
                .key("preserve_client_ip.enabled").value(Boolean.toString(preserved))));
    }

    private static String targets(ElasticLoadBalancingV2Client balancers, String name, String vpc, TargetTypeEnum type,
                                  String target) {
        String targets = balancers.createTargetGroup(r -> r.name(name).protocol(ProtocolEnum.TCP)
                .port(8080).vpcId(vpc).targetType(type).healthCheckProtocol(ProtocolEnum.HTTP)
                .healthCheckPath("/health").healthCheckIntervalSeconds(5)).targetGroups().getFirst().targetGroupArn();
        balancers.registerTargets(r -> r.targetGroupArn(targets).targets(t -> t.id(target).port(8080)));
        return targets;
    }

    private static void awaitHealthy(ElasticLoadBalancingV2Client balancers, String targets) {
        await("the target's health").atMost(Duration.ofMinutes(1)).pollInterval(Duration.ofSeconds(1))
                .until(() -> balancers.describeTargetHealth(r -> r.targetGroupArn(targets)).targetHealthDescriptions()
                        .getFirst().targetHealth().state() == TargetHealthStateEnum.HEALTHY);
    }

    /** A zone for {@link #host}, private in the VPC or public without one, whose apex is an alias of {@code target}. */
    private void alias(String account, String vpc, String target, String targetZone) {
        Route53Client zones = client(Route53Client.builder(), account);
        String zone = zones.createHostedZone(r -> {
            r.name(host).callerReference(suffix);
            if (vpc != null) {
                r.hostedZoneConfig(c -> c.privateZone(true)).vpc(v -> v.vpcId(vpc).vpcRegion(REGION.id()));
            }
        }).hostedZone().id();
        zones.changeResourceRecordSets(r -> r.hostedZoneId(zone).changeBatch(b -> b.changes(c -> c
                .action(ChangeAction.CREATE).resourceRecordSet(s -> s.name(host).type("A").aliasTarget(a -> a
                        .dnsName(target).hostedZoneId(targetZone).evaluateTargetHealth(false))))));
    }

    /** The network namespace of a new task in the subnet, with {@code certificate} in it to trust. */
    private String caller(String account, Ec2Client ec2, String vpc, String subnet, String certificate)
            throws Exception {
        String caller = namespace(task(account, "caller", subnet, group(ec2, vpc, "caller"), "true"));
        RetryingTarCopier.copyBytes(docker, caller, "/tmp", "service-ca.pem",
                certificate.getBytes(StandardCharsets.UTF_8), 0600);
        return caller;
    }

    /** The container that holds a task's network namespace, and has the tools that the task's own lacks. */
    private String namespace(Task task) {
        String mode = docker.inspectContainerCmd(task.containers().getFirst().runtimeId()).exec().getHostConfig()
                .getNetworkMode();
        assertTrue(mode.startsWith("container:"), mode);
        return mode.substring("container:".length());
    }

    /** A running Fargate task of one container, which runs {@code script} and stays until it is stopped. */
    private Task task(String account, String name, String subnet, String group, String script) {
        EcsClient ecs = client(EcsClient.builder(), account);
        ecs.createCluster(r -> r.clusterName(name));
        ecs.registerTaskDefinition(r -> r.family(name).requiresCompatibilities(Compatibility.FARGATE)
                .networkMode(NetworkMode.AWSVPC).cpu("256").memory("512").containerDefinitions(c -> c.name(name)
                        .image(TestImages.BUSYBOX).essential(true).entryPoint("sh", "-c")
                        .command("trap 'exit 0' TERM; " + script + "; while :; do sleep 1; done")));
        String arn = ecs.runTask(r -> r.cluster(name).taskDefinition(name).launchType(LaunchType.FARGATE)
                .networkConfiguration(n -> n.awsvpcConfiguration(v -> v.subnets(subnet).securityGroups(group))))
                .tasks().getFirst().taskArn();
        Task task = await("the " + name + " task").atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofSeconds(1))
                .until(() -> ecs.describeTasks(r -> r.cluster(name).tasks(arn)).tasks().getFirst(),
                        found -> List.of("RUNNING", "STOPPED").contains(found.lastStatus()));
        assertEquals("RUNNING", task.lastStatus(), task.stoppedReason());
        return task;
    }

    private void assertAnswered(String expected, String caller, String name) {
        ContainerExec.Result response = call(caller, name);
        assertEquals(0, response.exitCode(), name + ": " + response.summary());
        assertEquals(expected, response.stdout(), name);
    }

    private void assertServed(String caller, String url) {
        ContainerExec.Result response = get(caller, url);
        assertEquals(0, response.exitCode(), url + ": " + response.summary());
        assertTrue(response.stdout().startsWith("from the provider at 10.90.1."), url + ": " + response.stdout());
    }

    private String answer(String caller, String url) {
        ContainerExec.Result response = get(caller, url);
        assertEquals(0, response.exitCode(), url + ": " + response.summary());
        return response.stdout();
    }

    private ContainerExec.Result call(String caller, String name) {
        return get(caller, "https://" + name + "/state");
    }

    private ContainerExec.Result get(String caller, String url) {
        return ContainerExec.run(docker, caller, new String[]{"curl", "--silent", "--show-error", "--fail",
                "--max-time", "5", "--cacert", "/tmp/service-ca.pem", "--write-out", " at %{remote_ip}", url}, 20)
                .throwIfTimedOut(caller);
    }

    private static VpcEndpoint endpoint(Ec2Client ec2, String id) {
        return ec2.describeVpcEndpoints(r -> r.vpcEndpointIds(id)).vpcEndpoints().getFirst();
    }

    /** A VPC whose subnets route to an internet gateway. */
    private static String publicVpc(Ec2Client ec2) {
        String vpc = vpc(ec2);
        String gateway = ec2.createInternetGateway().internetGateway().internetGatewayId();
        ec2.attachInternetGateway(r -> r.internetGatewayId(gateway).vpcId(vpc));
        String table = ec2.describeRouteTables(r -> r.filters(f -> f.name("vpc-id").values(vpc))).routeTables()
                .getFirst().routeTableId();
        ec2.createRoute(r -> r.routeTableId(table).destinationCidrBlock("0.0.0.0/0").gatewayId(gateway));
        return vpc;
    }

    private static String vpc(Ec2Client ec2) {
        String vpc = ec2.createVpc(r -> r.cidrBlock(VPC_CIDR)).vpc().vpcId();
        ec2.modifyVpcAttribute(r -> r.vpcId(vpc).enableDnsSupport(v -> v.value(true)));
        ec2.modifyVpcAttribute(r -> r.vpcId(vpc).enableDnsHostnames(v -> v.value(true)));
        return vpc;
    }

    private static String subnet(Ec2Client ec2, String vpc) {
        return ec2.createSubnet(r -> r.vpcId(vpc).cidrBlock(SUBNET_CIDR)).subnet().subnetId();
    }

    private static String group(Ec2Client ec2, String vpc, String name) {
        return ec2.createSecurityGroup(r -> r.vpcId(vpc).groupName(name).description(name)).groupId();
    }

    private static IpPermission fromVpc(int port) {
        return IpPermission.builder().ipProtocol("tcp").fromPort(port).toPort(port)
                .ipRanges(range -> range.cidrIp(VPC_CIDR)).build();
    }

    private static IpPermission from(String range) {
        return IpPermission.builder().ipProtocol("tcp").fromPort(8080).toPort(8080)
                .ipRanges(allowed -> allowed.cidrIp(range)).build();
    }

    private <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkAutoCloseable> C client(
            B builder, String account) {
        C client = AwsTestClients.create(builder, account, REGION, endpoint);
        cleanup.add(client::close);
        return client;
    }

    private void closeDocker() {
        try {
            docker.close();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    // Stopped as a user stops it, which removes the containers and networks it made.
    private void stopFloci() {
        try {
            docker.stopContainerCmd(floci).withTimeout(60).exec();
        } catch (NotFoundException | NotModifiedException expected) {
            // Gone, or stopped already: nothing to stop.
        }
    }

    // Floci's own container and network, and what a stop that timed out left.
    private void removeLeftovers() {
        docker.listContainersCmd().withShowAll(true).withNameFilter(List.of(namespace)).exec()
                .forEach(container -> ignoringMissing(() -> docker.removeContainerCmd(container.getId())
                        .withForce(true).withRemoveVolumes(true).exec()));
        docker.listNetworksCmd().withNameFilter(namespace).exec()
                .forEach(network -> ignoringMissing(() -> docker.removeNetworkCmd(network.getId()).exec()));
    }

    private static void ignoringMissing(Runnable removal) {
        try {
            removal.run();
        } catch (NotFoundException expected) {
            // Removed meanwhile.
        }
    }
}
