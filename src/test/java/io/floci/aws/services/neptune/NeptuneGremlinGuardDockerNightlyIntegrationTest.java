package io.floci.aws.services.neptune;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Container;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.services.neptune.model.NeptuneCluster;
import io.floci.aws.testing.BoundedClose;
import io.floci.aws.testing.DockerAvailability;
import io.floci.core.docker.ContainerDetector;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.apache.tinkerpop.gremlin.driver.Client;
import org.apache.tinkerpop.gremlin.driver.Cluster;
import org.apache.tinkerpop.gremlin.driver.exception.ResponseException;
import org.apache.tinkerpop.gremlin.driver.remote.DriverRemoteConnection;
import org.apache.tinkerpop.gremlin.process.traversal.AnonymousTraversalSource;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource;
import org.apache.tinkerpop.gremlin.util.function.Lambda;
import org.apache.tinkerpop.gremlin.util.message.ResponseStatusCode;
import org.apache.tinkerpop.gremlin.util.ser.GraphBinaryMessageSerializerV1;
import org.apache.tinkerpop.gremlin.util.ser.GraphSONMessageSerializerV3;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Two Gremlin clusters' backends share Neptune's backend network, and Gremlin Server runs a Groovy script, or a lambda,
 * as code: straight to cluster A's backend, past the proxy, the same code opens a connection to cluster B's. Through
 * A's proxy, the endpoint A's clients have, it is refused, as a script and as a lambda in a remote traversal, over
 * WebSocket and over HTTP, while Gremlin itself runs, bindings included, as {@code gremlin-lang}.
 */
@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("docker")
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class NeptuneGremlinGuardDockerNightlyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String AUTH_HEADER = "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20260516/" + REGION
            + "/neptune/aws4_request, SignedHeaders=content-type;host, Signature=test";
    private static final String CLUSTER_A = "it-neptune-guard-a";
    private static final String CLUSTER_B = "it-neptune-guard-b";
    private static final int BACKEND_PORT = 8182;
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10)).build();

    @Inject
    DockerClient dockerClient;

    @Inject
    BackendNetworks backendNetworks;

    @Inject
    ContainerDetector containerDetector;

    @Inject
    NeptuneService neptuneService;

    @ConfigProperty(name = "quarkus.http.test-port", defaultValue = "0")
    int httpPort;

    @BeforeAll
    void createClusters() throws InterruptedException {
        assumeTrue(DockerAvailability.isAvailable(), "Docker daemon must be available");
        // Straight to a backend means through its loopback publish, which Floci running natively makes.
        assumeFalse(containerDetector.isRunningInContainer(), "checks the native layout");
        for (String cluster : List.of(CLUSTER_A, CLUSTER_B)) {
            neptune("CreateDBCluster", Map.of("DBClusterIdentifier", cluster, "Engine", "neptune"))
                    .then().statusCode(200).body(containsString("available"));
        }
    }

    @AfterAll
    void deleteClusters() {
        for (String cluster : List.of(CLUSTER_A, CLUSTER_B)) {
            neptune("DeleteDBCluster", Map.of("DBClusterIdentifier", cluster, "SkipFinalSnapshot", "true"));
        }
    }

    @Test
    void gremlinRunsThroughTheProxyAsGremlinLangWithItsBindings() throws Exception {
        Cluster proxy = Cluster.build("localhost").port(cluster(CLUSTER_A).getPort())
                .serializer(new GraphBinaryMessageSerializerV1()).create();
        try {
            Client client = proxy.connect();
            assertEquals(1L, evaluate(client, "g.addV('person').property('name', name).count()",
                    Map.of("name", "guarded")));
            assertEquals("guarded", evaluate(client, "g.V().has('person', 'name', name).values('name')",
                    Map.of("name", "guarded")));
            GraphTraversalSource g = AnonymousTraversalSource.traversal()
                    .withRemote(DriverRemoteConnection.using(proxy));
            assertEquals(1L, g.with("evaluationTimeout", 30_000L).V().has("person", "name", "guarded").count()
                    .next(), "a remote traversal, its with() options included");
        } finally {
            BoundedClose.close(proxy);
        }
    }

    @Test
    void aClientOfOneClusterCannotRunCodeOnItsBackendToReachAnothersBackend() throws Exception {
        String other = addressOnTheBackendNetwork(CLUSTER_B);
        String reachOther = "new java.net.Socket('" + other + "', " + BACKEND_PORT + ").withCloseable { true }";
        NeptuneCluster a = cluster(CLUSTER_A);
        Cluster direct = Cluster.build(a.getContainerHost()).port(a.getContainerPort())
                .serializer(new GraphSONMessageSerializerV3()).create();
        Cluster proxy = Cluster.build("localhost").port(a.getPort())
                .serializer(new GraphBinaryMessageSerializerV1()).create();
        try {
            // The control, past the proxy: A's backend runs the code, and it reaches B's backend.
            assertEquals(true, evaluate(direct.connect(), reachOther, Map.of()));
            assertEquals(true, AnonymousTraversalSource.traversal().withRemote(DriverRemoteConnection.using(direct))
                    .inject(1).map(Lambda.function(reachOther)).next());

            // Through A's proxy, neither the script nor the lambda reaches A's backend.
            assertRefused(() -> evaluate(proxy.connect(), reachOther, Map.of()), "not gremlin-lang");
            GraphTraversalSource g = AnonymousTraversalSource.traversal()
                    .withRemote(DriverRemoteConnection.using(proxy));
            assertRefused(() -> g.inject(1).map(Lambda.function(reachOther)).next(), "a lambda");
            assertRefused(() -> evaluate(proxy.connect(), "g.io('/etc/passwd').read().iterate()", Map.of()),
                    "io()");

            // Over HTTP, which the backend serves too: the same script runs straight to it, and through the proxy
            // it is refused, by POST and by GET.
            HttpResponse<String> control = post(a.getContainerHost(), a.getContainerPort(), reachOther);
            assertEquals(200, control.statusCode(), control.body());
            assertTrue(control.body().contains("true"), control.body());
            HttpResponse<String> overPost = post("localhost", a.getPort(), reachOther);
            assertEquals(400, overPost.statusCode(), overPost.body());
            assertTrue(overPost.body().contains("Floci refused this Gremlin request"), overPost.body());
            HttpResponse<String> overGet = get("localhost", a.getPort(), reachOther);
            assertEquals(400, overGet.statusCode(), overGet.body());
        } finally {
            BoundedClose.close(direct);
            BoundedClose.close(proxy);
        }
    }

    @Test
    void gremlinRunsOverHttpThroughTheProxyAsGremlinLang() throws Exception {
        int port = cluster(CLUSTER_A).getPort();

        HttpResponse<String> added = post("localhost", port, "g.addV('person').property('name','over-http').count()");
        assertEquals(200, added.statusCode(), added.body());
        HttpResponse<String> found = get("localhost", port, "g.V().has('person','name','over-http').values('name')");
        assertEquals(200, found.statusCode(), found.body());
        assertTrue(found.body().contains("over-http"), found.body());
    }

    private static HttpResponse<String> post(String host, int port, String script) throws Exception {
        String body = JacksonConfig.jsonMapper().writeValueAsString(Map.of("gremlin", script));
        return HTTP.send(HttpRequest.newBuilder(URI.create("http://" + host + ":" + port + "/gremlin"))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body))
                .timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> get(String host, int port, String script) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create("http://" + host + ":" + port + "/gremlin?gremlin="
                        + URLEncoder.encode(script, StandardCharsets.UTF_8)))
                .timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static Object evaluate(Client client, String script, Map<String, Object> bindings) throws Exception {
        return client.submit(script, bindings).all().get(30, TimeUnit.SECONDS).getFirst().getObject();
    }

    private static void assertRefused(Attempt attempt, String reason) {
        Throwable failure = assertThrows(Exception.class, attempt::run);
        while (failure != null && !(failure instanceof ResponseException)) {
            failure = failure.getCause();
        }
        ResponseException refused = assertInstanceOf(ResponseException.class, failure);
        assertEquals(ResponseStatusCode.REQUEST_ERROR_INVALID_REQUEST_ARGUMENTS, refused.getResponseStatusCode());
        assertTrue(refused.getMessage().contains(reason), refused.getMessage());
    }

    @FunctionalInterface
    private interface Attempt {
        void run() throws Exception;
    }

    private NeptuneCluster cluster(String id) {
        return RequestScopes.callAs(ACCOUNT, REGION, () -> neptuneService.getDbCluster(id));
    }

    private String addressOnTheBackendNetwork(String id) {
        List<Container> containers = dockerClient.listContainersCmd()
                .withLabelFilter(Map.of(BackendNetworks.MEMBER_LABEL, "neptune"))
                .withNameFilter(List.of(id))
                .exec();
        assertEquals(1, containers.size(), "the cluster's backend container");
        return dockerClient.inspectContainerCmd(containers.get(0).getId()).exec().getNetworkSettings().getNetworks()
                .get(backendNetworks.networkName("neptune")).getIpAddress();
    }

    private Response neptune(String action, Map<String, String> params) {
        return given().port(httpPort)
                .header("Authorization", AUTH_HEADER)
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", action)
                .formParams(params)
                .when().post("/");
    }
}
