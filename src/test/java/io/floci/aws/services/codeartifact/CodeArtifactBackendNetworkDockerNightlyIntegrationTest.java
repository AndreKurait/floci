package io.floci.aws.services.codeartifact;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.WaitContainerResultCallback;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Ports;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.testing.ClassFixturePort;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.SidecarContainersProfile;
import io.floci.core.docker.ContainerDetector;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * A pypiserver sidecar, which authenticates nothing itself since Floci's proxy checks every client's token in front
 * of it, is on CodeArtifact's own backend network. A read through Floci's proxy starts it and is answered, so Floci
 * reaches it there; a container on Docker's default bridge, where Floci running natively puts the workloads it
 * launches, does not, while the same probe on the backend network does.
 */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class CodeArtifactBackendNetworkDockerNightlyIntegrationTest {

    private static final String AUTH = "AWS4-HMAC-SHA256 Credential=AKID/20260904/us-east-1/codeartifact/aws4_request";
    private static final String DOMAIN = "backend-network-domain";
    private static final String REPO = "backend-network-repo";
    private static final int PYPISERVER_PORT = 8080;

    @Inject
    DockerClient dockerClient;

    @Inject
    BackendNetworks backendNetworks;

    @Inject
    ContainerDetector containerDetector;

    @Inject
    EmulatorConfig config;

    @ConfigProperty(name = "floci.services.codeartifact.pypi-image")
    String image;

    /** RestAssured's port before {@link ClassFixturePort#pin}, put back once the class is done. */
    private int previousPort;

    @TestHTTPResource("/")
    URI baseUri;

    @BeforeAll
    void startTheSidecarThroughFloci() {
        previousPort = ClassFixturePort.pin(baseUri);
        SidecarContainersProfile.requireDockerAndImage("floci.services.codeartifact.pypi-image");
        // In a container the network is internal and publishes nothing; the nightly runner runs Floci natively.
        assumeFalse(containerDetector.isRunningInContainer(), "checks the native layout");
        RestAssuredJsonUtils.configureAwsContentTypes();
        given().contentType("application/json").header("Authorization", AUTH).body("{}")
                .post("/v1/domain?domain=" + DOMAIN).then().statusCode(200);
        given().contentType("application/json").header("Authorization", AUTH).body("{}")
                .post("/v1/repository?domain=" + DOMAIN + "&repository=" + REPO).then().statusCode(200);
        String token = given().header("Authorization", AUTH)
                .post("/v1/authorization-token?domain=" + DOMAIN)
                .then().statusCode(200).extract().jsonPath().getString("authorizationToken");
        // pypiserver's own 404 for a package it does not hold, answered only once Floci has started the sidecar and
        // reached it: over the backend network. One it could not reach would be a 5xx.
        given().header("Authorization", "Bearer " + token)
                .get("/codeartifact/pypi/" + DOMAIN + "/" + REPO + "/simple/absent-package/")
                .then().statusCode(404);
    }

    @AfterAll
    void deleteRepositoryAndDomain() {
        try {
            given().header("Authorization", AUTH).delete("/v1/repository?domain=" + DOMAIN + "&repository=" + REPO);
            given().header("Authorization", AUTH).delete("/v1/domain?domain=" + DOMAIN);
        } finally {
            ClassFixturePort.restore(previousPort);
        }
    }

    @Test
    void everyRegistryIsOnCodeArtifactsBackendNetworkAloneAndPublishedOnLoopback() {
        List<InspectContainerResponse> registries = registries();
        assertFalse(registries.isEmpty(), "the pypiserver sidecar the read started");
        String network = backendNetworks.networkName("codeartifact");
        for (InspectContainerResponse registry : registries) {
            assertEquals(List.of(network), List.copyOf(registry.getNetworkSettings().getNetworks().keySet()),
                    registry.getName());
            for (Ports.Binding[] bindings : registry.getNetworkSettings().getPorts().getBindings().values()) {
                for (Ports.Binding binding : bindings == null ? new Ports.Binding[0] : bindings) {
                    assertEquals("127.0.0.1", binding.getHostIp(), registry.getName());
                }
            }
        }
    }

    @Test
    void aWorkloadOnTheDefaultBridgeCannotReachTheSidecarButTheSameProbeOnItsNetworkCan() throws Exception {
        InspectContainerResponse sidecar = registries().stream()
                .filter(registry -> registry.getName().contains("pypiserver")).findFirst().orElseThrow();
        String network = backendNetworks.networkName("codeartifact");
        String address = sidecar.getNetworkSettings().getNetworks().get(network).getIpAddress();
        String hostPort = sidecar.getNetworkSettings().getPorts().getBindings()
                .get(ExposedPort.tcp(PYPISERVER_PORT))[0].getHostPortSpec();
        String bridgeGateway = dockerClient.inspectNetworkCmd().withNetworkId("bridge").exec()
                .getIpam().getConfig().get(0).getGateway();

        assertNotEquals(0, fetch(address, PYPISERVER_PORT, null), "the sidecar's address, from the default bridge");
        assertNotEquals(0, fetch(bridgeGateway, Integer.parseInt(hostPort), null),
                "its loopback publish, through the default bridge's gateway");
        assertEquals(0, fetch(address, PYPISERVER_PORT, network), "the same probe, once on the backend network");
    }

    /** The registries this Floci started: the containers of its namespace labelled members of the network. */
    private List<InspectContainerResponse> registries() {
        String namespace = ContainerStorageHelper.resourceNamespace(config);
        List<Container> containers = dockerClient.listContainersCmd()
                .withLabelFilter(Map.of(BackendNetworks.MEMBER_LABEL, "codeartifact"))
                .exec();
        return containers.stream()
                .filter(container -> container.getNames() != null
                        && List.of(container.getNames()).stream().anyMatch(name -> name.contains(namespace)))
                .map(container -> dockerClient.inspectContainerCmd(container.getId()).exec())
                .toList();
    }

    /**
     * The exit status of an HTTP GET of {@code host:port} from a container on Docker's default bridge, also joined to
     * {@code alsoOn} straight through Docker, past Floci's refusal, when it is set: 0 when the server answered.
     */
    private int fetch(String host, int port, String alsoOn) throws InterruptedException {
        CreateContainerResponse created = dockerClient.createContainerCmd(image)
                .withEntrypoint("python", "-c",
                        "import sys, urllib.request; urllib.request.urlopen('http://%s:%s/' % (sys.argv[1], sys.argv[2]),"
                                + " timeout=5)")
                .withCmd(host, String.valueOf(port))
                .exec();
        try {
            if (alsoOn != null) {
                dockerClient.connectToNetworkCmd().withNetworkId(alsoOn).withContainerId(created.getId()).exec();
            }
            dockerClient.startContainerCmd(created.getId()).exec();
            return dockerClient.waitContainerCmd(created.getId()).exec(new WaitContainerResultCallback())
                    .awaitStatusCode(60, TimeUnit.SECONDS);
        } finally {
            dockerClient.removeContainerCmd(created.getId()).withForce(true).exec();
        }
    }
}
