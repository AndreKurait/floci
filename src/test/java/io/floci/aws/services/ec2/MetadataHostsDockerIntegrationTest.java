package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.aws.core.common.docker.ImageCacheService;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.TestImages;
import io.floci.core.docker.ContainerDetector;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.json.JsonObject;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/** Real containers that Floci did not start read the metadata server, each for the role its own label names. */
@QuarkusTest
@TestProfile(MetadataHostsDockerIntegrationTest.Profile.class)
class MetadataHostsDockerIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    /** Floci's metadata server on Docker's bridge, where the containers of this test reach it. */
    public static final class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.ec2.mock", "false",
                    "floci.dns.bridge-listener-enabled", "true",
                    "floci.docker.resource-namespace", "metadata-hosts-it");
        }
    }

    @Inject DockerClient docker;
    @Inject IamService iam;
    @Inject EmulatorConfig config;
    @Inject DockerBridgeAddress bridge;
    @Inject ContainerDetector containerDetector;
    @Inject ImageCacheService images;

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final List<String> roles = new ArrayList<>();
    private final List<String> containers = new ArrayList<>();
    private String labelledImage;

    @BeforeEach
    void makeRoles() {
        DockerAvailability.assumeLinuxDocker(docker);
        assumeFalse(containerDetector.isRunningInContainer(), "The containers reach Floci on the bridge's address");
        images.ensureImageExists(TestImages.BUSYBOX);
        for (String role : List.of("web-" + suffix, "admin-" + suffix)) {
            iam.createRole(role, "/", MetadataHostsFixture.EC2_TRUST, null, 3600, Map.of());
            roles.add(role);
        }
    }

    @AfterEach
    void removeWhatTheTestMade() {
        for (String container : containers) {
            docker.removeContainerCmd(container).withForce(true).exec();
        }
        if (labelledImage != null) {
            docker.removeImageCmd(labelledImage).withForce(true).exec();
        }
        roles.forEach(iam::deleteRole);
    }

    @Test
    void eachContainerGetsTheRoleOfItsOwnLabelWhateverAddressItNames() {
        String web = run(TestImages.BUSYBOX, Map.of(MetadataHosts.LABEL, host("web-" + suffix.substring(0, 6) + "*")));
        String admin = run(TestImages.BUSYBOX, Map.of(MetadataHosts.LABEL, host("admin-" + suffix)));
        String forged = "X-Forwarded-For: " + address(admin);

        assertEquals("web-" + suffix, read(web, forged, ""));
        assertEquals("admin-" + suffix, read(admin, forged, ""));
        JsonObject credentials = new JsonObject(read(web, forged, "web-" + suffix));
        assertEquals("Success", credentials.getString("Code"));
        assertTrue(credentials.getString("AccessKeyId").startsWith("ASIA"));
        assertRefused(web, forged, "admin-" + suffix);
    }

    @Test
    void aContainerWithoutALabelOfItsOwnGetsNothing() {
        String plain = run(TestImages.BUSYBOX, Map.of());
        assertRefused(plain, "Accept: */*", "");

        labelledImage = docker.commitCmd(plain)
                .withLabels(Map.of(MetadataHosts.LABEL, host("web-" + suffix))).exec();
        String fromImage = run(labelledImage, Map.of());
        assertEquals(host("web-" + suffix), inspect(fromImage).getConfig().getLabels().get(MetadataHosts.LABEL));
        assertRefused(fromImage, "Accept: */*", "");

        String ofFloci = run(TestImages.BUSYBOX,
                Map.of(MetadataHosts.LABEL, host("web-" + suffix), "floci", "true"));
        assertRefused(ofFloci, "Accept: */*", "");
    }

    private String host(String role) {
        return """
                {"accountId":"%s","region":"us-east-1","instanceId":"i-0123456789abcdef0","roles":[
                 {"arn":"arn:aws:iam::%s:role/%s","servicePrincipal":"ec2.amazonaws.com"}]}
                """.formatted(ACCOUNT, ACCOUNT, role).strip();
    }

    private String run(String image, Map<String, String> labels) {
        String container = docker.createContainerCmd(image).withLabels(labels).withCmd("sleep", "300").exec().getId();
        containers.add(container);
        docker.startContainerCmd(container).exec();
        return container;
    }

    private InspectContainerResponse inspect(String container) {
        return docker.inspectContainerCmd(container).exec();
    }

    private String address(String container) {
        return inspect(container).getNetworkSettings().getNetworks().values().iterator().next().getIpAddress();
    }

    private ContainerExec.Result get(String container, String header, String role) {
        String url = "http://" + bridge.resolve().orElseThrow() + ":" + config.services().ec2().imdsPort()
                + "/latest/meta-data/iam/security-credentials/" + role;
        return ContainerExec.run(docker, container, new String[] {"wget", "-qO-", "-T", "5", "--header", header, url}, 10);
    }

    private String read(String container, String header, String role) {
        ContainerExec.Result result = get(container, header, role);
        assertEquals(0, result.exitCode(), result.summary());
        return result.stdout();
    }

    private void assertRefused(String container, String header, String role) {
        ContainerExec.Result result = get(container, header, role);
        assertNotEquals(0, result.exitCode(), result.summary());
        assertTrue(result.summary().contains("404"), result.summary());
    }
}
