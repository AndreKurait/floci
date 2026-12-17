package io.floci.aws.services.eks;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.ContainerNetwork;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.net.Cidr4;
import io.floci.aws.services.eks.model.AccessConfig;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.services.eks.model.ComputeConfig;
import io.floci.aws.services.eks.model.ResourcesVpcConfig;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.InstanceProfile;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.EksRealWorkerProfile;
import io.floci.aws.testing.EksTestNode;
import io.floci.aws.testing.GuestAgentExec;
import io.floci.aws.testing.MutableClock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.retries.StandardRetryStrategy;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.StsException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Auto Mode parity through a guest kubelet, its containerd task, IMDS credentials and real network requests. */
@QuarkusTest
@TestProfile(EksRealWorkerProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
// Its profile needs the private worker harness's properties, which only that harness sets: without them the class is
// skipped, never failed, so the hosted nightly selection stays green.
@EnabledIfSystemProperty(named = "eks.worker.integration.namespace", matches = ".+")
// Each case waits, at most, for a cluster (120 s) and its NodePool (120 s), a pending pod (60 s), a guest kubelet Ready
// (4 min), its pod (120 s) and NodeClaim (60 s), then up to 270 s more: about 17.5 minutes, beyond the build's
// two-minute default for one test.
@Timeout(value = 20, unit = TimeUnit.MINUTES)
class EksAutoModeRealWorkersDockerNightlyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String WORKLOAD_IMAGE_PROPERTY = "eks.worker.integration.workload-image";
    private static final String ROLE_POLICY = "worker-read";
    private static final String IMDS_CREDENTIALS = """
            set -eu
            token=$(curl --noproxy '*' --max-time 10 -fsS -X PUT \
              -H 'X-aws-ec2-metadata-token-ttl-seconds: 60' http://169.254.169.254/latest/api/token)
            curl --noproxy '*' --max-time 10 -fsS -H "X-aws-ec2-metadata-token: $token" \
              "http://169.254.169.254/latest/meta-data/iam/security-credentials/$1"
            """;
    private static final String WORKER_IDENTITY_PACKET = """
            set -eu
            token=$(curl --noproxy '*' --max-time 10 -fsS -X PUT \
              -H 'X-aws-ec2-metadata-token-ttl-seconds: 60' http://169.254.169.254/latest/api/token)
            credentials=$(curl --noproxy '*' --max-time 10 -fsS -H "X-aws-ec2-metadata-token: $token" \
              "http://169.254.169.254/latest/meta-data/iam/security-credentials/$1")
            access=$(printf '%s' "$credentials" | jq -er .AccessKeyId)
            secret=$(printf '%s' "$credentials" | jq -er .SecretAccessKey)
            session=$(printf '%s' "$credentials" | jq -er .Token)
            curl --noproxy '*' --max-time 10 -fsS --aws-sigv4 aws:amz:us-east-1:sts \
              --user "$access:$secret" -H "X-Amz-Security-Token: $session" \
              --data-urlencode Action=GetCallerIdentity --data-urlencode Version=2011-06-15 "$2/"
            """;

    @Inject DockerClient dockerClient;
    @Inject EksClusterManager clusterManager;
    @Inject EksAutoModeCompute compute;
    @Inject Ec2Service ec2;
    @Inject IamService iam;
    @Inject EksService eks;
    @Inject EksAccessEntryService accessEntries;
    @Inject MutableClock clock;
    @Inject EmulatorConfig config;
    @Inject CurrentContainerNetworkResolver currentContainer;
    @Inject ObjectMapper mapper;

    private Cluster cluster;
    private String role;
    private String clusterRole;
    private String subnet;
    private String vpc;

    @BeforeEach
    void requireRealBackendsAndCurrentCredentialTime() {
        assertTrue(DockerAvailability.answers(dockerClient), "The real-worker check requires its owned Docker proxy");
        assertFalse(config.services().ec2().mock());
        assertFalse(config.services().eks().mock());
        assertTrue(config.auth().validateSignatures());
        assertTrue(config.services().iam().enforcementEnabled());
        assertTrue(config.services().iam().issuedSessionVerificationEnabled());
        assertTrue(config.network().vpcRouting().enabled());
        assertTrue(config.network().securityGroupEnforcement().enabled());
        clock.reset();
        alignClock();
    }

    @AfterEach
    void removeOwnedResources() {
        Cluster owned = cluster;
        cluster = null;
        assertAll("real-worker cleanup",
                () -> {
                    if (owned != null) {
                        owned.setComputeConfig(new ComputeConfig(false, List.of(), null));
                        RequestScopes.runAs(ACCOUNT, REGION, () -> compute.removeNodes(owned, REGION));
                    }
                },
                () -> {
                    if (owned != null) {
                        clusterManager.stopCluster(owned);
                    }
                },
                () -> {
                    if (owned != null) {
                        RequestScopes.runAs(ACCOUNT, REGION,
                                () -> {
                                    // What DeleteCluster's Auto Mode cleanup does, which deleteClusterForAccount (the
                                    // stored record only) does not: the instances, then each instance profile with
                                    // its role removed first, as IAM requires.
                                    compute.clusterDeleted(owned, REGION);
                                    eks.deleteClusterForAccount(ACCOUNT, owned.getName());
                                    assertEquals(List.of(), iam.listInstanceProfiles(
                                            "/eks/" + REGION + "/" + owned.getName() + "/"));
                                });
                    }
                },
                () -> RequestScopes.runAs(ACCOUNT, REGION, () -> {
                    if (role != null) {
                        iam.deleteRolePolicy(role, ROLE_POLICY);
                        iam.deleteRole(role);
                    }
                }),
                () -> RequestScopes.runAs(ACCOUNT, REGION, () -> {
                    if (clusterRole != null) {
                        iam.deleteRole(clusterRole);
                    }
                }),
                () -> RequestScopes.runAs(ACCOUNT, REGION, () -> {
                    if (subnet != null) {
                        ec2.deleteSubnet(REGION, subnet);
                    }
                }),
                () -> RequestScopes.runAs(ACCOUNT, REGION, () -> {
                    if (vpc != null) {
                        ec2.deleteVpc(REGION, vpc);
                    }
                }));
    }

    @Test
    void aRealWorkerRunsItsPodAndUsesIssuedCredentialsUntilComputeIsDisabled() {
        EksTestNode node = startClusterWithPendingPod("10.201");
        Instance instance = launchOneWorker(node);
        String claim = assertManagedLaunch(node, instance);
        awaitRealWorkerAndPod(node, instance);
        assertIssuedIdentityAndDenials(instance);
        String workerContainer = instance.getDockerContainerId();

        cluster.setComputeConfig(new ComputeConfig(false, List.of(), null));
        RequestScopes.runAs(ACCOUNT, REGION, () -> compute.removeNodes(cluster, REGION));
        assertEquals(List.of(), liveInstances());
        await("the disabled worker node is removed").atMost(Duration.ofSeconds(90))
                .until(() -> node.kubectl("get", "node", instance.getInstanceId()).exitCode() != 0);
        await("the disabled worker claim is removed").atMost(Duration.ofSeconds(90))
                .until(() -> node.kubectl("get", "nodeclaim", claim).exitCode() != 0);
        await("the disabled worker container is stopped").atMost(Duration.ofSeconds(90))
                .until(() -> dockerClient.listContainersCmd().exec().stream()
                        .noneMatch(container -> container.getId().equals(workerContainer)));
    }

    @Test
    void aRealKubeletRenewsItsLeaseAndItsEmptyWorkerConsolidates() {
        EksTestNode node = startClusterWithPendingPod("10.202");
        Instance instance = launchOneWorker(node);
        assertManagedLaunch(node, instance);
        awaitRealWorkerAndPod(node, instance);
        String name = instance.getInstanceId();
        await("the kubelet creates its lease").atMost(Duration.ofSeconds(45))
                .until(() -> node.kubectl("get", "lease", "-n", "kube-node-lease", name).exitCode() == 0);
        assertEquals(name + " 40 Node " + name, node.kubectlOutput("get", "lease", "-n", "kube-node-lease", name,
                "-o", "jsonpath={.spec.holderIdentity} {.spec.leaseDurationSeconds} "
                        + "{.metadata.ownerReferences[0].kind} {.metadata.ownerReferences[0].name}"));
        String renewal = node.kubectlOutput("get", "lease", "-n", "kube-node-lease", name,
                "-o", "jsonpath={.spec.renewTime}");
        await("the real kubelet renews its own lease").atMost(Duration.ofSeconds(45))
                .until(() -> !renewal.equals(node.kubectlOutput("get", "lease", "-n", "kube-node-lease", name,
                        "-o", "jsonpath={.spec.renewTime}")));
        node.kubectlOutput("patch", "nodepool", "general-purpose", "--type=merge", "-p",
                "{\"spec\":{\"disruption\":{\"consolidateAfter\":\"2s\"}}}");
        reconcile();
        assertEquals(List.of(name), liveInstances().stream().map(Instance::getInstanceId).toList());
        node.kubectlOutput("delete", "pod", "web", "--grace-period=0", "--force");
        await("the worker's workload is deleted").atMost(Duration.ofSeconds(60))
                .until(() -> node.kubectl("get", "pod", "web").exitCode() != 0);
        reconcile();
        clock.advance(Duration.ofSeconds(2));
        await("the empty real worker consolidates").atMost(Duration.ofSeconds(90)).until(() -> {
            reconcile();
            return liveInstances().isEmpty();
        });
        await("the consolidated node disappears").atMost(Duration.ofSeconds(90))
                .until(() -> node.kubectl("get", "node", name).exitCode() != 0);
    }

    private EksTestNode startClusterWithPendingPod(String cidr) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        role = "real-worker-" + suffix;
        clusterRole = "real-cluster-" + suffix;
        cluster = EksTestNode.cluster(ACCOUNT, "real-nodes-" + suffix);
        cluster.setVersion(EksRealWorkerProfile.KUBERNETES_VERSION);
        RequestScopes.runAs(ACCOUNT, REGION, () -> {
            String trust = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                    + "\"Principal\":{\"Service\":\"%s\"},\"Action\":\"sts:AssumeRole\"}]}";
            iam.createRole(role, "/", trust.formatted("ec2.amazonaws.com"), null, 3600, Map.of());
            iam.putRolePolicy(role, ROLE_POLICY, """
                    {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Resource":"*",
                    "Action":["ec2:Describe*","eks:DescribeCluster","sts:GetCallerIdentity"]}]}
                    """);
            cluster.setRoleArn(iam.createRole(clusterRole, "/", trust.formatted("eks.amazonaws.com"),
                    null, 3600, Map.of()).getArn());
            vpc = ec2.createVpc(REGION, cidr + ".0.0/16", false).getVpcId();
            subnet = ec2.createSubnet(REGION, vpc, cidr + ".1.0/24", "us-east-1a").getSubnetId();
        });
        cluster.setComputeConfig(new ComputeConfig(true, List.of("general-purpose"),
                "arn:aws:iam::" + ACCOUNT + ":role/" + role));
        // EKS Auto Mode needs access entries (authentication mode API), and CreateCluster then makes the node role's
        // EC2 entry. Without them the token webhook finds no worker entry for the instance's role, and every kubelet
        // call is refused ("invalid bearer token", q5-kvm-11).
        cluster.setAccessConfig(new AccessConfig("API", false));
        // As CreateCluster records it: the subnets and the VPC they resolve to. Without the VPC the API server takes no
        // address in the cluster's VPC, and the node config names its Docker container, which a guest VM worker, outside
        // Docker's DNS, cannot resolve (q5-kvm-10: "lookup floci-aws-...-real-nodes-...: no such host").
        ResourcesVpcConfig network = new ResourcesVpcConfig();
        network.setSubnetIds(List.of(subnet));
        network.setVpcId(vpc);
        cluster.setResourcesVpcConfig(network);
        EksTestNode node = EksTestNode.start(dockerClient, clusterManager, cluster, Duration.ofSeconds(120));
        assertTrue(cluster.getNodePrivateIp() != null && cluster.getNodePrivateIp().startsWith(cidr + ".1."),
                "the API server takes an address in the cluster's subnet: " + cluster.getNodePrivateIp());
        cluster.setStatus(ClusterStatus.ACTIVE);
        eks.putClusterForAccount(ACCOUNT, cluster);
        String nodeRoleArn = cluster.getComputeConfig().nodeRoleArn();
        RequestScopes.runAs(ACCOUNT, REGION, () -> accessEntries.ensureAutoModeNodeEntry(cluster, nodeRoleArn));
        String nodeRoleId = RequestScopes.callAs(ACCOUNT, REGION, () -> iam.getRole(role).getRoleId());
        assertTrue(accessEntries.workerEntry(cluster, ACCOUNT, nodeRoleArn, nodeRoleId).isPresent(),
                "the node role has its EKS Auto Mode access entry, as CreateCluster makes it");
        JsonNode version = mapper.readTree(node.kubectlOutput("version", "-o", "json"));
        assertTrue(version.path("serverVersion").path("gitVersion").asText().startsWith("v1.36.0"));
        await("the default worker NodeClass and NodePool").atMost(Duration.ofSeconds(120)).until(() ->
                node.kubectl("get", "nodeclass", "default").exitCode() == 0
                        && node.kubectl("get", "nodepool", "general-purpose").exitCode() == 0);
        assertEquals(subnet, node.kubectlOutput("get", "nodeclass", "default", "-o",
                "jsonpath={.spec.subnetSelectorTerms[0].id}"));
        String image = System.getProperty(WORKLOAD_IMAGE_PROPERTY, "");
        assertTrue(image.matches("localhost/kubernetes/pause@sha256:[0-9a-f]{64}"),
                "The workload must use the verified cached pause manifest digest");
        Map<String, Object> pod = Map.of("apiVersion", "v1", "kind", "Pod", "metadata", Map.of("name", "web"),
                "spec", Map.of("restartPolicy", "Never", "nodeSelector",
                        Map.of("karpenter.sh/nodepool", "general-purpose"), "containers", List.of(Map.of("name", "web",
                                "image", image, "imagePullPolicy", "Never", "resources",
                                Map.of("requests", Map.of("cpu", "100m", "memory", "64Mi"))))));
        node.apply(mapper.writeValueAsString(pod));
        await("the workload needs a worker").atMost(Duration.ofSeconds(60)).until(() -> "Unschedulable".equals(
                node.kubectlOutput("get", "pod", "web", "-o",
                        "jsonpath={.status.conditions[?(@.type==\"PodScheduled\")].reason}")));
        return node;
    }

    private Instance launchOneWorker(EksTestNode node) {
        reconcile();
        List<Instance> launched = liveInstances();
        assertEquals(1, launched.size());
        Instance instance = launched.getFirst();
        assertTrue(clusterManager.kubeletRegistersNode(instance));
        assertTrue(node.kubectl("get", "node", instance.getInstanceId()).exitCode() != 0,
                "Registration-window coverage must observe the guest before it registers");
        reconcile();
        assertEquals(List.of(instance.getInstanceId()), liveInstances().stream().map(Instance::getInstanceId).toList());
        return instance;
    }

    private String assertManagedLaunch(EksTestNode node, Instance instance) {
        assertEquals(subnet, instance.getSubnetId());
        Map<String, String> tags = instance.getTags().stream().collect(Collectors.toMap(Tag::getKey, Tag::getValue));
        assertEquals(Map.of("eks:eks-cluster-name", cluster.getName(), "aws:eks:cluster-name", cluster.getName(),
                "eks:kubernetes-node-pool-name", "general-purpose", "eks:kubernetes-node-class-name", "default",
                "kubernetes.io/cluster/" + cluster.getName(), "owned", "aws:ec2:managed-launch", "eks-auto"), tags);
        InstanceProfile profile = RequestScopes.callAs(ACCOUNT, REGION,
                () -> iam.listInstanceProfiles("/eks/" + REGION + "/" + cluster.getName() + "/")).getFirst();
        assertEquals(List.of(role), profile.getRoleNames());
        assertEquals(profile.getArn(), instance.getIamInstanceProfileArn());
        String claim = EksAutoModeNodeClaims.name("general-purpose", instance.getInstanceId());
        assertEquals("True NodePool general-purpose", node.kubectlOutput("get", "nodeclaim", claim, "-o",
                "jsonpath={.status.conditions[?(@.type==\"Launched\")].status} "
                        + "{.metadata.ownerReferences[0].kind} {.metadata.labels.karpenter\\.sh/nodepool}"));
        return claim;
    }

    private void awaitRealWorkerAndPod(EksTestNode node, Instance instance) {
        String name = instance.getInstanceId();
        await("the guest kubelet registers Ready").atMost(Duration.ofMinutes(4)).untilAsserted(() -> {
            reconcile();
            assertEquals("True", node.kubectlOutput("get", "node", name, "-o",
                    "jsonpath={.status.conditions[?(@.type==\"Ready\")].status}"));
        });
        assertEquals(name, clusterManager.deriveInstanceNodeName(instance, REGION));
        assertEquals("general-purpose auto " + instance.getInstanceType() + " " + name,
                node.kubectlOutput("get", "node", name, "-o", "jsonpath={.metadata.labels.karpenter\\.sh/nodepool} "
                        + "{.metadata.labels.eks\\.amazonaws\\.com/compute-type} "
                        + "{.metadata.labels.node\\.kubernetes\\.io/instance-type} "
                        + "{.metadata.labels.kubernetes\\.io/hostname}"));
        assertTrue(node.kubectlOutput("get", "node", name, "-o", "jsonpath={.status.nodeInfo.kubeletVersion}")
                .startsWith("v1.36.5"));
        assertTrue(node.kubectlOutput("get", "node", name, "-o", "jsonpath={.status.nodeInfo.containerRuntimeVersion}")
                .startsWith("containerd://2.3.7"));
        node.awaitPodRunning("web", Duration.ofSeconds(120));
        assertEquals(name, node.kubectlOutput("get", "pod", "web", "-o", "jsonpath={.spec.nodeName}"));
        String task = node.kubectlOutput("get", "pod", "web", "-o",
                "jsonpath={.status.containerStatuses[0].containerID}");
        assertTrue(task.matches("containerd://[0-9a-f]{64}"));
        String id = task.substring("containerd://".length());
        assertTrue(workerOutput(instance, "ctr", "--namespace", "k8s.io", "tasks", "list").lines()
                .anyMatch(line -> line.startsWith(id) && line.contains("RUNNING")));
        String claim = EksAutoModeNodeClaims.name("general-purpose", name);
        await("the real worker NodeClaim is ready").atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
            reconcile();
            assertEquals(name + " True", node.kubectlOutput("get", "nodeclaim", claim, "-o",
                    "jsonpath={.status.nodeName} {.status.conditions[?(@.type==\"Ready\")].status}"));
        });
    }

    private void assertIssuedIdentityAndDenials(Instance instance) {
        alignClock();
        workerOutput(instance, "sh", "-ec", "test -z \"${AWS_ACCESS_KEY_ID-}\" "
                + "&& test -z \"${AWS_SECRET_ACCESS_KEY-}\" && test -z \"${AWS_SESSION_TOKEN-}\"");
        JsonNode delivered;
        try {
            delivered = mapper.readTree(workerOutput(instance, "sh", "-ec", IMDS_CREDENTIALS, "imds", role));
        } catch (JacksonException error) {
            throw new AssertionError("Invalid IMDS credential JSON (response redacted)");
        }
        assertEquals("Success", delivered.path("Code").asText());
        String access = delivered.path("AccessKeyId").asText();
        String secret = delivered.path("SecretAccessKey").asText();
        String token = delivered.path("Token").asText();
        assertTrue(access.startsWith("ASIA") && !secret.isBlank() && !token.isBlank());
        AwsSessionCredentials credentials = AwsSessionCredentials.create(access, secret, token);
        String arn = "arn:aws:sts::" + ACCOUNT + ":assumed-role/" + role + "/" + instance.getInstanceId();
        try (StsClient client = stsClient(credentials)) {
            assertEquals(arn, client.getCallerIdentity().arn());
            assertEquals(ACCOUNT, client.getCallerIdentity().account());
        }
        try (StsClient forged = stsClient(AwsSessionCredentials.create(access, secret, token + "invalid"))) {
            StsException error = assertThrows(StsException.class, forged::getCallerIdentity);
            assertEquals(403, error.statusCode());
            assertEquals("InvalidClientTokenId", error.awsErrorDetails().errorCode());
        }
        try (Ec2Client client = Ec2Client.builder().endpointOverride(URI.create(config.baseUrl()))
                .region(Region.US_EAST_1).credentialsProvider(StaticCredentialsProvider.create(credentials))
                .overrideConfiguration(c -> c.apiCallTimeout(Duration.ofSeconds(10))
                        .apiCallAttemptTimeout(Duration.ofSeconds(5))
                        .retryStrategy(StandardRetryStrategy.builder().maxAttempts(1).build())).build()) {
            assertEquals(instance.getInstanceId(), client.describeInstances(b -> b.instanceIds(instance.getInstanceId()))
                    .reservations().getFirst().instances().getFirst().instanceId());
            Ec2Exception error = assertThrows(Ec2Exception.class,
                    () -> client.terminateInstances(b -> b.instanceIds(instance.getInstanceId())));
            assertEquals(403, error.statusCode());
            assertEquals("UnauthorizedOperation", error.awsErrorDetails().errorCode());
        }
        // From the worker, as an instance reaches AWS endpoints: from its VPC address, through its VPC, to Floci's own
        // address there (the address its security groups govern), not Floci's address on Floci's own network.
        String packet = workerOutput(instance, "sh", "-ec", WORKER_IDENTITY_PACKET,
                "worker-identity", role, flociEndpointInVpc(instance));
        assertEquals(arn, XmlParser.extractFirst(packet, "Arn", null));
        assertEquals(ACCOUNT, XmlParser.extractFirst(packet, "Account", null));
    }

    /**
     * Floci's API on its own address in the instance's VPC network, which Floci joins: the address a worker in that VPC
     * reaches Floci through the VPC, with its instance address as the source. Floci's address on its own network is not
     * one a VPC address can reach and be answered from (q5-kvm-13: the worker's call timed out).
     */
    private String flociEndpointInVpc(Instance instance) {
        String vpcCidr = RequestScopes.callAs(ACCOUNT, REGION,
                () -> ec2.effectiveVpcCidr(ACCOUNT, REGION, instance.getVpcId())).orElseThrow(
                        () -> new AssertionError("VPC " + instance.getVpcId() + " has no Docker network range"));
        Cidr4 range = Cidr4.parse(vpcCidr).orElseThrow();
        String self = currentContainer.resolveContainerId().orElseThrow(
                () -> new AssertionError("A guest VM worker's Floci runs in a container"));
        String address = dockerClient.inspectContainerCmd(self).exec().getNetworkSettings().getNetworks().values()
                .stream().map(ContainerNetwork::getIpAddress)
                .filter(ip -> ip != null && !ip.isBlank() && Cidr4.parse(ip + "/32").map(range::contains).orElse(false))
                .findFirst().orElseThrow(() -> new AssertionError("Floci holds no address in VPC "
                        + instance.getVpcId() + " (" + vpcCidr + ")"));
        return "http://" + address + ":" + URI.create(config.baseUrl()).getPort();
    }

    private StsClient stsClient(AwsSessionCredentials credentials) {
        return StsClient.builder().endpointOverride(URI.create(config.baseUrl())).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(credentials))
                .overrideConfiguration(c -> c.apiCallTimeout(Duration.ofSeconds(10))
                        .apiCallAttemptTimeout(Duration.ofSeconds(5))
                        .retryStrategy(StandardRetryStrategy.builder().maxAttempts(1).build())).build();
    }

    private String workerOutput(Instance instance, String... command) {
        assertNotNull(instance.getDockerContainerId());
        // A guest VM worker runs the command on its own kernel, through its guest agent; any other in its container.
        String[] executed = GuestAgentExec.forWorker(dockerClient, instance.getDockerContainerId(), command, 25);
        ContainerExec.Result result = ContainerExec.run(dockerClient, instance.getDockerContainerId(), executed, 30)
                .throwIfTimedOut(instance.getDockerContainerId());
        assertEquals(0, result.exitCode(), result::summary);
        return result.stdout().trim();
    }

    private List<Instance> liveInstances() {
        return RequestScopes.callAs(ACCOUNT, REGION,
                () -> compute.instancesOf(cluster, REGION, "pending", "running"));
    }

    private void reconcile() {
        alignClock();
        RequestScopes.runAs(ACCOUNT, REGION, () -> compute.reconcile(cluster, REGION));
    }

    private void alignClock() {
        Duration elapsed = Duration.between(clock.instant(), Instant.now());
        if (!elapsed.isNegative() && !elapsed.isZero()) {
            clock.advance(elapsed);
        }
    }
}
