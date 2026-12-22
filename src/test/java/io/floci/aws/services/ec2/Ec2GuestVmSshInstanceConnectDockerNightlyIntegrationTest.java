package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2instanceconnect.InstanceConnectKeys;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.EksRealWorkerProfile;
import io.floci.aws.testing.GuestAgentExec;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.config.EncoderConfig;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SSH and EC2 Instance Connect into a guest VM, as on EC2: the guest's own sshd, reached on its private IP through its
 * security group, with the key pair cloud-init installed, a host key the serial console printed, and keys pushed with
 * SendSSHPublicKey that the guest's unmodified EC2 Instance Connect agent verifies up to Floci's CA, which reached the
 * guest on a read-only config disk. The client is a second guest VM in the same subnet; every command runs in a guest
 * through its guest agent, never in an emulator's container.
 */
@QuarkusTest
@TestProfile(EksRealWorkerProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
// Its profile needs the private worker harness's properties, which only that harness sets: without them the class is
// skipped, never failed, so the hosted nightly selection stays green.
@EnabledIfSystemProperty(named = "eks.worker.integration.namespace", matches = ".+")
class Ec2GuestVmSshInstanceConnectDockerNightlyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String IMAGE_PROPERTY = "eks.worker.integration.guest-vm-image";
    private static final String DEFAULT_IMAGE = "ami-0f10c1e0a12023364";
    private static final String SUBNET_CIDR = "10.204.1.0/24";
    private static final String KEYS_BEGIN = "-----BEGIN SSH HOST KEY KEYS-----";
    private static final String KEYS_END = "-----END SSH HOST KEY KEYS-----";
    /**
     * The root key every enforcement check signs as. The profile runs with signature validation and IAM enforcement on,
     * so a request carries a real SigV4 signature over its exact bytes, as the SDK would send it.
     */
    private static final AwsRequestSigner ROOT = AwsRequestSigner.signedAs("test", "test", "ec2-instance-connect");
    private static final String JSON_1_1 = "application/x-amz-json-1.1";
    /** AWS: a key pushed with SendSSHPublicKey is usable for 60 seconds. */
    private static final Duration PUSHED_KEY_LIFETIME = Duration.ofSeconds(60);

    /**
     * Ready once systemd finished booting, running or degraded: a guest launched without EKS user data has nodeadm's
     * units failed (no NodeConfig to read), as an EKS AMI does on EC2, which leaves it degraded, not unready.
     */
    private static final String GUEST_BOOTED = "state=$(systemctl is-system-running --wait 2>/dev/null || true);"
            + " case \"$state\" in running|degraded) echo ready;; *) echo \"$state\";; esac";

    @Inject DockerClient dockerClient;
    @Inject Ec2Service ec2;
    @Inject EmulatorConfig config;
    @Inject InstanceConnectKeys instanceConnectKeys;

    private final List<String> instances = new ArrayList<>();
    private final List<String> groups = new ArrayList<>();
    private String keyName;
    private String vpc;
    private String subnet;

    @BeforeEach
    void requireRealBackends() {
        assertTrue(DockerAvailability.answers(dockerClient), "The guest VM check requires its owned Docker proxy");
        assertFalse(config.services().ec2().mock());
        assertTrue(config.network().securityGroupEnforcement().enabled());
    }

    @AfterEach
    void removeOwnedResources() {
        assertAll("guest VM cleanup",
                () -> RequestScopes.runAs(ACCOUNT, REGION, () -> {
                    if (!instances.isEmpty()) {
                        ec2.terminateInstances(REGION, instances);
                    }
                }),
                () -> RequestScopes.runAs(ACCOUNT, REGION, () -> {
                    if (keyName != null) {
                        ec2.deleteKeyPair(REGION, keyName, null);
                    }
                }),
                () -> RequestScopes.runAs(ACCOUNT, REGION, () -> {
                    for (String group : groups) {
                        await("the guest VMs release their security group").atMost(Duration.ofMinutes(3))
                                .ignoreExceptions().until(() -> {
                                    ec2.deleteSecurityGroup(REGION, group);
                                    return true;
                                });
                    }
                }),
                () -> RequestScopes.runAs(ACCOUNT, REGION, () -> {
                    if (subnet != null) {
                        await("the guest VMs release their subnet").atMost(Duration.ofMinutes(3)).ignoreExceptions()
                                .until(() -> {
                                    ec2.deleteSubnet(REGION, subnet);
                                    return true;
                                });
                    }
                }),
                () -> RequestScopes.runAs(ACCOUNT, REGION, () -> {
                    if (vpc != null) {
                        ec2.deleteVpc(REGION, vpc);
                    }
                }));
    }

    @Test
    void theGuestsOwnSshdTakesTheKeyPairAndInstanceConnectKeysThroughItsSecurityGroup() {
        String privateKey = RequestScopes.callAs(ACCOUNT, REGION, () -> {
            vpc = ec2.createVpc(REGION, "10.204.0.0/16", false).getVpcId();
            subnet = ec2.createSubnet(REGION, vpc, SUBNET_CIDR, "us-east-1a").getSubnetId();
            keyName = "guest-vm-ssh-" + UUID.randomUUID();
            return ec2.createKeyPair(REGION, keyName).getKeyMaterial();
        });
        String clientGroup = securityGroup("guest-vm-ssh-client");
        String serverGroup = securityGroup("guest-vm-ssh-server");
        IpPermission ssh = sshFromSubnet();
        RequestScopes.runAs(ACCOUNT, REGION,
                () -> ec2.authorizeSecurityGroupIngress(REGION, serverGroup, List.of(ssh)));
        String server = launch(serverGroup);
        String client = launch(clientGroup);
        awaitGuest(server);
        awaitGuest(client);
        String address = current(server).getPrivateIpAddress();

        // (e) The trust anchor came through the read-only config disk: it is Floci's CA, in the guest's own trust store,
        // and the guest's sshd asks the EC2 Instance Connect agent for keys.
        String stem = instanceConnectKeys.trustAnchorFileStem();
        // The config disk is the second virtio disk, read-only, the root staying /dev/vda.
        assertEquals("vdb 1 /dev/vda", guest(server, "d=$(grep -lx floci-config /sys/block/vd*/serial); d=${d%/serial};"
                + " echo \"${d##*/} $(cat $d/ro) $(findmnt -n -o SOURCE /)\""));
        assertEquals("active", guest(server, "systemctl is-active floci-eic-trust-anchor sshd | sort -u"));
        String anchorSha256 = sha256(instanceConnectKeys.trustAnchorPem().strip() + "\n");
        for (String installed : List.of("/etc/pki/ca-trust/source/anchors/", "/etc/pki/tls/certs/")) {
            assertEquals(anchorSha256, guest(server, "sha256sum < " + installed + stem + ".pem | cut -d' ' -f1"),
                    installed);
        }
        assertTrue(guest(server, "trust list --filter=ca-anchors").contains(stem.replace('_', ' ')),
                "Floci's CA is a trust anchor of the guest");
        // The agent runs only on what it sees as EC2: on Nitro, the board's asset tag is the instance ID.
        assertEquals(server, guest(server, "cat /sys/devices/virtual/dmi/id/board_asset_tag"));
        // As its sshd runs it: AL2023 may set the command in sshd's configuration or on its unit's command line.
        assertTrue(guest(server, "{ sshd -T; systemctl cat sshd; } | grep -i authorizedkeyscommand")
                .contains("/opt/aws/bin/eic_run_authorized_keys"));

        // (a) The key pair, with the host key the guest's console printed and nothing else trusted.
        String console = await("cloud-init prints the guest's host keys").atMost(Duration.ofMinutes(3))
                .until(() -> RequestScopes.callAs(ACCOUNT, REGION, () -> ec2.getConsoleOutput(REGION, server)),
                        output -> output.contains(KEYS_END));
        String hostKeys = hostKeys(console);
        assertFalse(hostKeys.isBlank(), console);
        guest(client, "umask 077; cat > /root/floci-kp <<'KEY'\n" + privateKey.strip() + "\nKEY\n"
                + "cat > /root/floci-known-hosts <<'HOSTS'\n" + knownHosts(address, hostKeys) + "\nHOSTS\n");
        assertEquals("ec2-user", ssh(client, address, "/root/floci-kp").stdout().trim());

        // (b) A key pushed with SendSSHPublicKey works for its lifetime and not after; one pushed for another
        // instance never does.
        String pushed = guest(client, "ssh-keygen -q -t ed25519 -N '' -C pushed -f /root/floci-eic && cat /root/floci-eic.pub");
        String other = guest(client, "ssh-keygen -q -t ed25519 -N '' -C other -f /root/floci-other && cat /root/floci-other.pub");
        // A signature made with the wrong secret is refused, and pushes nothing.
        assertEquals(403, sendSshPublicKeyAs(ROOT.withSecret("not-the-secret"), server, pushed).statusCode());
        sendSshPublicKey(client, other);
        long sent = System.nanoTime();
        sendSshPublicKey(server, pushed);
        assertEquals("ec2-user", ssh(client, address, "/root/floci-eic").stdout().trim());
        assertNotEquals(0, ssh(client, address, "/root/floci-other").exitCode());
        await("the pushed key expires").atMost(PUSHED_KEY_LIFETIME.plusSeconds(60))
                .pollInterval(Duration.ofSeconds(5))
                .until(() -> ssh(client, address, "/root/floci-eic").exitCode() != 0);
        assertTrue(Duration.ofNanos(System.nanoTime() - sent).compareTo(PUSHED_KEY_LIFETIME.minusSeconds(5)) >= 0,
                "The pushed key stopped working before its lifetime");
        assertEquals("ec2-user", ssh(client, address, "/root/floci-kp").stdout().trim());

        // (d) Without its port-22 ingress the server's security group drops the connection.
        RequestScopes.runAs(ACCOUNT, REGION, () -> ec2.revokeSecurityGroupIngress(REGION, serverGroup, List.of(ssh)));
        await("the revoked ingress applies").atMost(Duration.ofMinutes(1)).pollInterval(Duration.ofSeconds(3))
                .until(() -> ssh(client, address, "/root/floci-kp").exitCode() != 0);
    }

    private String securityGroup(String name) {
        String id = RequestScopes.callAs(ACCOUNT, REGION, () -> ec2.createSecurityGroup(REGION,
                name + "-" + UUID.randomUUID(), name, vpc).getGroupId());
        groups.add(id);
        return id;
    }

    private static IpPermission sshFromSubnet() {
        IpPermission permission = new IpPermission();
        permission.setIpProtocol("tcp");
        permission.setFromPort(22);
        permission.setToPort(22);
        permission.setIpRanges(List.of(new IpRange(SUBNET_CIDR)));
        return permission;
    }

    private String launch(String group) {
        String id = RequestScopes.callAs(ACCOUNT, REGION, () -> ec2.runInstances(REGION,
                System.getProperty(IMAGE_PROPERTY, DEFAULT_IMAGE), "t3.small", 1, 1, keyName, List.of(group), subnet,
                null, List.of(), null, null).getInstances().getFirst().getInstanceId());
        instances.add(id);
        return id;
    }

    private void awaitGuest(String instanceId) {
        await("the guest VM runs").atMost(Duration.ofMinutes(2))
                .until(() -> "running".equals(current(instanceId).getState().getName()));
        await("the guest's agent answers").atMost(Duration.ofMinutes(5)).ignoreExceptions()
                .until(() -> "ready".equals(guest(instanceId,
                        GUEST_BOOTED)));
        assertTrue(GuestAgentExec.addressesGuest(dockerClient, current(instanceId).getDockerContainerId()));
    }

    private void sendSshPublicKey(String instanceId, String publicKey) {
        Response response = sendSshPublicKeyAs(ROOT, instanceId, publicKey);
        response.then().statusCode(200);
        assertTrue(JacksonConfig.jsonMapper().readTree(response.asString()).path("Success").asBoolean(false),
                response.asString());
    }

    /**
     * SendSSHPublicKey signed by {@code signer} over the exact bytes and Content-Type sent: the body goes as bytes,
     * RestAssured having no encoder for the AWS JSON content type, and no charset is appended to the Content-Type,
     * which the signature covers.
     */
    private static Response sendSshPublicKeyAs(AwsRequestSigner signer, String instanceId, String publicKey) {
        return given()
                .config(RestAssured.config().encoderConfig(
                        EncoderConfig.encoderConfig().appendDefaultContentCharsetToContentTypeIfUndefined(false)))
                .filter(signer.signingContentType())
                .header("X-Amz-Target", "AWSEC2InstanceConnectService.SendSSHPublicKey")
                .contentType(JSON_1_1)
                .body(("{\"InstanceId\":\"" + instanceId + "\",\"InstanceOSUser\":\"ec2-user\",\"SSHPublicKey\":\""
                        + publicKey.strip() + "\"}").getBytes(StandardCharsets.UTF_8))
                .post("/");
    }

    /** The key lines between the markers cloud-init printed to the serial console. */
    static String hostKeys(String console) {
        int begin = console.lastIndexOf(KEYS_BEGIN);
        int end = console.lastIndexOf(KEYS_END);
        if (begin < 0 || end < begin) {
            return "";
        }
        return console.substring(begin + KEYS_BEGIN.length(), end).strip().replace("\r", "");
    }

    /** A known_hosts naming {@code address} with exactly the console's host keys. */
    static String knownHosts(String address, String hostKeys) {
        StringBuilder known = new StringBuilder();
        for (String line : hostKeys.split("\n")) {
            String[] fields = line.trim().split("\\s+");
            if (fields.length >= 2) {
                known.append(known.isEmpty() ? "" : "\n").append(address).append(' ').append(fields[0]).append(' ')
                        .append(fields[1]);
            }
        }
        return known.toString();
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private ContainerExec.Result ssh(String fromInstance, String address, String identity) {
        return run(fromInstance, "ssh -i " + identity + " -o IdentitiesOnly=yes -o BatchMode=yes -o ConnectTimeout=10"
                + " -o StrictHostKeyChecking=yes -o UserKnownHostsFile=/root/floci-known-hosts ec2-user@" + address
                + " id -un");
    }

    private Instance current(String instanceId) {
        return RequestScopes.callAs(ACCOUNT, REGION,
                () -> ec2.findInstanceForAccount(ACCOUNT, REGION, instanceId).orElseThrow());
    }

    private String guest(String instanceId, String script) {
        ContainerExec.Result result = run(instanceId, script);
        assertEquals(0, result.exitCode(), result::summary);
        return result.stdout().trim();
    }

    private ContainerExec.Result run(String instanceId, String script) {
        String container = current(instanceId).getDockerContainerId();
        return ContainerExec.run(dockerClient, container,
                GuestAgentExec.inGuest(new String[]{"sh", "-ec", script}, 60), 70).throwIfTimedOut(container);
    }
}
