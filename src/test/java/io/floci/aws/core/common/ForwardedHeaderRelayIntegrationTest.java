package io.floci.aws.core.common;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.services.apigatewayv2.HttpProxyApiFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.vertx.ext.web.Router;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The relay's route in the running application. */
@QuarkusTest
class ForwardedHeaderRelayIntegrationTest {

    @Inject
    Router router;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /**
     * A route ahead of it sees the relay's header in place of the ones it carries. This one only answers 400 or passes
     * the request on.
     */
    @Test
    void onlyTheCheckOfTheTargetRunsAheadOfIt() {
        List<String> flocis = router.getRoutes().stream().map(Object::toString)
                .filter(route -> route.contains("io.floci.")).toList();

        assertTrue(flocis.size() > 2, () -> "routes of Floci: " + flocis);
        assertTrue(flocis.get(0).contains(RequestTargets.class.getName()), () -> flocis.get(0));
        assertTrue(flocis.get(1).contains(ForwardedHeaderRelay.class.getName()), () -> flocis.get(1));
    }

    @Test
    void aCallersOwnHeaderReachesNobody() throws IOException {
        AtomicReference<Headers> received = new AtomicReference<>();
        HttpServer backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.createContext("/", exchange -> {
            received.set(exchange.getRequestHeaders());
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        backend.start();
        cleanup.register(() -> backend.stop(0));
        String api = HttpProxyApiFixtures.createProxyApi("relay", "", "prod", backend.getAddress().getPort(), "/orders");
        cleanup.register(() -> given().when().delete("/v2/apis/" + api).then().statusCode(204));

        given().header(ForwardedHeaderRelay.HEADER, "0 X-Front:forged").header("X-Own", "kept")
                .when().get("/execute-api/" + api + "/prod/orders").then().statusCode(200);

        assertEquals("kept", received.get().getFirst("X-Own"));
        assertFalse(received.get().containsKey("X-Front"));
        assertFalse(received.get().containsKey(ForwardedHeaderRelay.HEADER));
    }
}
