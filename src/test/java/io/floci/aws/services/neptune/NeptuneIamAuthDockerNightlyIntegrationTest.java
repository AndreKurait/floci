package io.floci.aws.services.neptune;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.neptune.model.NeptuneCluster;
import io.floci.aws.services.neptune.proxy.NeptuneTestSigner;
import io.floci.aws.testing.BoundedClose;
import io.floci.aws.testing.DockerAvailability;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.apache.tinkerpop.gremlin.driver.Cluster;
import org.apache.tinkerpop.gremlin.util.ser.GraphBinaryMessageSerializerV1;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A Gremlin cluster with IAM database authentication on lets in only signed connections, through its proxy, over
 * WebSocket and HTTP, as Neptune does; a cluster without it is open as before. Before the proxy checked anything, an
 * unsigned client ran queries on either.
 */
@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("docker")
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class NeptuneIamAuthDockerNightlyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String AUTH_HEADER = "AWS4-HMAC-SHA256 Credential=test/20260516/us-east-1/neptune/"
            + "aws4_request, SignedHeaders=content-type;host, Signature=test";
    private static final String IAM_CLUSTER = "it-neptune-iam";
    private static final String OPEN_CLUSTER = "it-neptune-open";

    @Inject
    NeptuneService neptuneService;

    @ConfigProperty(name = "quarkus.http.test-port", defaultValue = "0")
    int httpPort;

    @BeforeAll
    void createClusters() throws InterruptedException {
        assumeTrue(DockerAvailability.isAvailable(), "Docker daemon must be available");
        neptune("CreateDBCluster", Map.of("DBClusterIdentifier", IAM_CLUSTER, "Engine", "neptune",
                "EnableIAMDatabaseAuthentication", "true")).then().statusCode(200).body(containsString("available"));
        neptune("CreateDBCluster", Map.of("DBClusterIdentifier", OPEN_CLUSTER, "Engine", "neptune"))
                .then().statusCode(200).body(containsString("available"));
    }

    @AfterAll
    void deleteClusters() {
        for (String cluster : List.of(IAM_CLUSTER, OPEN_CLUSTER)) {
            neptune("DeleteDBCluster", Map.of("DBClusterIdentifier", cluster, "SkipFinalSnapshot", "true"));
        }
    }

    @Test
    void anUnsignedWebSocketClientIsRefusedAndASignedOneRunsQueries() throws Exception {
        int port = cluster(IAM_CLUSTER).getPort();

        Cluster unsigned = gremlin(port, false);
        try {
            assertThrows(Exception.class, () -> unsigned.connect().submit("g.V().count()").all()
                    .get(30, TimeUnit.SECONDS), "an unsigned upgrade is refused");
        } finally {
            BoundedClose.close(unsigned);
        }
        Cluster signed = gremlin(port, true);
        try {
            assertEquals(1L, signed.connect().submit("g.addV('person').count()").all().get(30, TimeUnit.SECONDS)
                    .getFirst().getLong());
        } finally {
            BoundedClose.close(signed);
        }
    }

    @Test
    void overHttpAnUnsignedRequestGets403AndASignedOneRuns() throws Exception {
        int port = cluster(IAM_CLUSTER).getPort();
        byte[] body = JacksonConfig.jsonMapper().writeValueAsBytes(Map.of("gremlin", "g.V().count()"));

        String unsigned = post(port, Map.of("Host", "localhost:" + port), body);
        assertTrue(unsigned.startsWith("HTTP/1.1 403 "), unsigned);
        assertTrue(unsigned.contains("AccessDeniedException"), unsigned);
        String signed = post(port, new NeptuneTestSigner().sign("POST", "localhost:" + port, "/gremlin", body), body);
        assertTrue(signed.startsWith("HTTP/1.1 200 "), signed);
    }

    @Test
    void aClusterWithoutIamAuthenticationIsOpenAsBefore() throws Exception {
        Cluster unsigned = gremlin(cluster(OPEN_CLUSTER).getPort(), false);
        try {
            assertEquals(0L, unsigned.connect().submit("g.V().count()").all().get(30, TimeUnit.SECONDS)
                    .getFirst().getLong());
        } finally {
            BoundedClose.close(unsigned);
        }
    }

    private static Cluster gremlin(int port, boolean signed) {
        Cluster.Builder builder = Cluster.build("localhost").port(port)
                .serializer(new GraphBinaryMessageSerializerV1());
        if (signed) {
            builder.handshakeInterceptor(request -> {
                String host = "localhost:" + port;
                new NeptuneTestSigner().sign("GET", host, request.uri(), null)
                        .forEach((name, value) -> request.headers().set(name, value));
                return request;
            });
        }
        return builder.create();
    }

    private static String post(int port, Map<String, String> headers, byte[] body) throws IOException {
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(30_000);
            StringBuilder head = new StringBuilder("POST /gremlin HTTP/1.1\r\n");
            headers.forEach((name, value) -> head.append(name).append(": ").append(value).append("\r\n"));
            head.append("Content-Type: application/json\r\nContent-Length: ").append(body.length).append("\r\n\r\n");
            OutputStream out = socket.getOutputStream();
            out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.write(body);
            out.flush();
            InputStream in = socket.getInputStream();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private NeptuneCluster cluster(String id) {
        return RequestScopes.callAs(ACCOUNT, REGION, () -> neptuneService.getDbCluster(id));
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
